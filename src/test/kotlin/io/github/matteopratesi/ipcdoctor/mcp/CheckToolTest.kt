// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import io.github.matteopratesi.ipcdoctor.collect.CaptureDirSource
import io.github.matteopratesi.ipcdoctor.collect.runCheck
import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.graph.DeadlockTracker
import io.github.matteopratesi.ipcdoctor.graph.Explainer
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.mutex
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.other
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import io.github.matteopratesi.ipcdoctor.graph.reportJson
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CheckToolTest {
    @Test
    fun nameAndSchema() {
        assertEquals("ipc_check", CheckTool.NAME)
        assertEquals("ipc_check", (CheckTool.definition["name"] as JsonPrimitive).content)
        val schema = CheckTool.definition["inputSchema"] as JsonObject
        assertEquals("""{"type":"object","additionalProperties":false}""", schema.toString())
        assertEquals(
            setOf("name", "title", "description", "inputSchema", "annotations"),
            CheckTool.definition.keys,
        )
        assertFalse("properties" in schema)
    }

    @Test
    fun textOfEachScenario() {
        for (scenario in SCENARIOS) {
            val report = check(scenario)
            val text = CheckTool.text(report)
            assertEquals(Explainer.text(report).removeSuffix("\n"), text.text, scenario)
            assertFalse(text.isError, scenario)
            assertTrue(report.warnings.isEmpty(), scenario)
            assertClean(text.text)
        }
        // The text of check for msg-deadlock is 756 bytes, with its last newline.
        val deadlock = CheckTool.text(check("msg-deadlock")).text
        assertEquals(755, deadlock.length)
        assertTrue(deadlock.startsWith("DEADLOCK: 1 cycle\n\nCycle 1, in 1 sample:\n  audio-srv 6508566 thread 1"))
        assertEquals("OK: no deadlock in 1 sample\nBlocking waits: none", CheckTool.text(check("ok-idle")).text)
    }

    @Test
    fun failedCheck() {
        val missing = check("nope")
        assertEquals(Verdict.ERROR, missing.verdict)
        val text = CheckTool.text(missing)
        assertEquals("ERROR: ${Path.of(TESTDATA, "nope")}: no such directory", text.text)
        assertTrue(text.isError)
        val report = Report(verdict = Verdict.ERROR, samples = 1, confirmAfter = 2, error = "ssh exited with 255")
        assertEquals("ERROR: ssh exited with 255", CheckTool.text(report).text)
        assertEquals("ERROR: ", CheckTool.text(report.copy(error = null)).text)
    }

    @Test
    fun warnings() {
        val ok = check("ok-idle")
        assertEquals(TEXT_OK, CheckTool.text(ok.copy(warnings = emptyList())).text)
        assertEquals("$TEXT_OK\nWarnings:\n  w1", CheckTool.text(ok.copy(warnings = warnings(1))).text)
        val ten = (1..10).joinToString("") { "\n  w$it" }
        assertEquals("$TEXT_OK\nWarnings:$ten", CheckTool.text(ok.copy(warnings = warnings(10))).text)
        assertEquals("$TEXT_OK\nWarnings:$ten\n  ... and 1 more", CheckTool.text(ok.copy(warnings = warnings(11))).text)
        val hundred = CheckTool.text(ok.copy(warnings = warnings(100))).text
        assertEquals("$TEXT_OK\nWarnings:$ten\n  ... and 90 more", hundred)
        // With a deadlock, and with an error: the warnings come after the text.
        val deadlock = check("msg-deadlock")
        val text = CheckTool.text(deadlock.copy(warnings = warnings(2)))
        assertEquals(Explainer.text(deadlock) + "Warnings:\n  w1\n  w2", text.text)
        assertFalse(text.isError)
        val error = Report(verdict = Verdict.ERROR, samples = 1, confirmAfter = 2, error = "x")
            .copy(warnings = warnings(12))
        assertEquals("ERROR: x\nWarnings:$ten\n  ... and 2 more", CheckTool.text(error).text)
    }

    @Test
    fun warningsThatTheReportLeavesOut() {
        // The notes of a sample are its warnings: the report lists the first 100, then counts the others.
        val ends = mapOf(
            9 to "",
            10 to "",
            11 to "\n  ... and 1 more",
            100 to "\n  ... and 90 more",
            101 to "\n  ... and 91 more",
            150 to "\n  ... and 140 more",
        )
        for ((count, end) in ends) {
            val report = DeadlockTracker(1).add(DeadlockAnalyzer.analyze(IDLE), List(count) { "note $it" })
            assertEquals(minOf(count, Report.MAX_WARNINGS + 1), report.warnings.size, "$count")
            val listed = (0 until minOf(count, CheckTool.MAX_WARNINGS)).joinToString("") { "\n  sample 1: note $it" }
            assertEquals(Explainer.text(report) + "Warnings:" + listed + end, CheckTool.text(report).text, "$count")
        }
        // After the first ten cycles not seen again the report only counts them, with fewer than 100 listed.
        val tracker = DeadlockTracker(2)
        repeat(15) {
            tracker.add(DeadlockAnalyzer.analyze(CYCLE))
            tracker.add(DeadlockAnalyzer.analyze(IDLE))
        }
        val cycles = tracker.add(DeadlockAnalyzer.analyze(IDLE))
        assertEquals(11, cycles.warnings.size)
        assertEquals("5 more warnings not shown", cycles.warnings.last())
        val lines = CheckTool.text(cycles).text.split('\n')
        assertEquals(cycles.warnings.take(10).map { "  $it" }, lines.dropLast(1).takeLast(10))
        assertEquals("  ... and 5 more", lines.last())
        // The count stays out of the JSON report, which keeps its own line.
        val report = DeadlockTracker(1).add(DeadlockAnalyzer.analyze(IDLE), List(150) { "note $it" })
        assertEquals(50, report.warningsNotShown)
        val json = reportJson.encodeToJsonElement(Report.serializer(), report).jsonObject
        assertFalse("warningsNotShown" in json)
        assertEquals("50 more warnings not shown", json["warnings"]!!.jsonArray.last().jsonPrimitive.content)
        assertEquals(report.copy(warningsNotShown = 0), reportJson.decodeFromJsonElement(Report.serializer(), json))
    }

    @Test
    fun nonPrintableChars() {
        val nasty = "a\u0000b\u001b[31mc\u007fdée f\n\r\tg😀"
        val error = Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 2, error = nasty)
            .copy(warnings = listOf(nasty))
        val text = CheckTool.text(error).text
        assertEquals("ERROR: a?b?[31mc?d?e?f???g??\nWarnings:\n  a?b?[31mc?d?e?f???g??", text)
        assertClean(text)
    }

    @Test
    fun manyCycles() {
        // Two threads of each process wait for a mutex that the other holds: a cycle each.
        val processes = (1..300).map { i ->
            process(1000 + i, "p$i", mutex(1, 1000 + i, 2, "0x1"), mutex(2, 1000 + i, 1, "0x2"))
        }
        val report = DeadlockTracker(1).add(DeadlockAnalyzer.analyze(snapshot(*processes.toTypedArray())))
        assertEquals(300, report.deadlocks.size)
        val all = Explainer.text(report).removeSuffix("\n").split('\n')
        assertTrue(all.sumOf { it.length + 1 } > CheckTool.MAX_TEXT_CHARS)
        val text = CheckTool.text(report)
        assertFalse(text.isError)
        assertClean(text.text)
        assertTrue(text.text.length <= CheckTool.MAX_TEXT_CHARS, "${text.text.length}")
        val lines = text.text.split('\n')
        val shown = lines.dropLast(1)
        assertEquals(all.subList(0, shown.size), shown)
        assertEquals("... ${all.size - shown.size} more lines not shown", lines.last())
        // The next line would not fit, with room for a count of as many digits as the number of lines.
        val reserve = "\n... ${all.size} more lines not shown".length
        assertTrue(shown.sumOf { it.length + 1 } + all[shown.size].length + reserve > CheckTool.MAX_TEXT_CHARS)
        // The warnings are among the lines counted.
        val warned = CheckTool.text(report.copy(warnings = warnings(3))).text.split('\n')
        assertEquals("... ${all.size + 4 - shown.size} more lines not shown", warned.last())
    }

    @Test
    fun linesOfTheText() {
        val error = Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 2, error = NASTY)
        val unconfirmed = DeadlockTracker(2).add(DeadlockAnalyzer.analyze(CYCLE))
        for (report in SCENARIOS.map(::check) + listOf(error, unconfirmed, nasty(1), nasty(300))) {
            val text = Explainer.text(report).removeSuffix("\n").split('\n')
            assertEquals(text, Explainer.lines(report).map(PidinText::printable))
        }
    }

    @Test
    fun namesFromTheTarget() {
        val one = nasty(1)
        val text = CheckTool.text(one).text
        assertClean(text)
        assertEquals(Explainer.text(one).removeSuffix("\n"), text)
        // Over the limit.
        val many = nasty(300)
        val all = Explainer.text(many).removeSuffix("\n").split('\n')
        val cut = CheckTool.text(many).text
        assertClean(cut)
        assertTrue(cut.length <= CheckTool.MAX_TEXT_CHARS)
        val lines = cut.split('\n')
        val shown = lines.dropLast(1)
        assertEquals(all.subList(0, shown.size), shown)
        assertEquals("... ${all.size - shown.size} more lines not shown", lines.last())
        // A first line over the limit.
        val long = Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 2, error = NASTY.repeat(5000))
        val first = CheckTool.text(long).text
        assertClean(first)
        assertTrue(first.length <= CheckTool.MAX_TEXT_CHARS)
        assertEquals(Explainer.text(long).take(first.length - 3) + "...", first)
    }

    @Test
    fun manyCyclesOfOneThread() {
        val count = 20_000
        val processes = Array(count) { process(1000 + it, "p$it", mutex(1, 1000 + it, 1)) }
        val report = DeadlockTracker(1).add(DeadlockAnalyzer.analyze(snapshot(*processes)))
        val all = Explainer.lines(report)
        // The verdict, then for each cycle a blank line, its title, its thread, "Why:", why and the closing line.
        assertEquals(6 * count + 1, all.size)
        val lines = CheckTool.text(report).text.split('\n')
        assertEquals(all.subList(0, lines.size - 1), lines.dropLast(1))
        assertEquals("... ${all.size - lines.size + 1} more lines not shown", lines.last())
    }

    @Test
    fun linesUpToTheLimit() {
        val ok = check("ok-idle")
        // OK, the title of the waits, "Warnings:", then one line of each warning.
        val room = CheckTool.MAX_TEXT_CHARS - TEXT_OK.length - "\nWarnings:".length - 2 * "\n  ".length
        val fits = listOf("a".repeat(room / 2), "b".repeat(room - room / 2))
        assertEquals("$TEXT_OK\nWarnings:\n  ${fits[0]}\n  ${fits[1]}", CheckTool.text(ok.copy(warnings = fits)).text)
        assertEquals(CheckTool.MAX_TEXT_CHARS, CheckTool.text(ok.copy(warnings = fits)).text.length)
        val over = listOf(fits[0], fits[1] + "c")
        val cut = CheckTool.text(ok.copy(warnings = over)).text
        assertEquals("$TEXT_OK\nWarnings:\n  ${fits[0]}\n... 1 more line not shown", cut)
    }

    @Test
    fun firstLineOverTheLimit() {
        val long = "x".repeat(CheckTool.MAX_TEXT_CHARS * 2)
        val single = CheckTool.text(alone(long))
        assertTrue(single.isError)
        assertTrue(single.text.length <= CheckTool.MAX_TEXT_CHARS)
        assertTrue(single.text.startsWith("ERROR: xxx"))
        assertTrue(single.text.endsWith("x..."))
        assertFalse('\n' in single.text)
        val report = alone(long).copy(warnings = warnings(2))
        val lines = CheckTool.text(report).text.split('\n')
        assertEquals(2, lines.size)
        assertTrue(lines[0].endsWith("x..."))
        assertEquals("... 3 more lines not shown", lines[1])
        assertTrue(lines.sumOf { it.length + 1 } - 1 <= CheckTool.MAX_TEXT_CHARS)
    }

    @Test
    fun fixedTexts() {
        assertEquals("ERROR: ipc_check takes no arguments", CheckTool.ARGUMENTS.text)
        assertEquals("ERROR: a check is already running", CheckTool.BUSY.text)
        assertEquals("ERROR: out of memory", CheckTool.OUT_OF_MEMORY.text)
        for (text in listOf(CheckTool.ARGUMENTS, CheckTool.BUSY, CheckTool.OUT_OF_MEMORY)) assertTrue(text.isError)
    }

    // Only printable ASCII and newlines, and no newline at the end.
    private fun assertClean(text: String) {
        assertTrue(text.all { it in ' '..'~' || it == '\n' }, text)
        assertFalse(text.endsWith("\n"), text)
    }

    // The report of check on a single capture directory.
    private fun check(scenario: String): Report =
        runCheck(CaptureDirSource(listOf(Path.of(TESTDATA, scenario))), 1, 0) {}

    private fun warnings(count: Int): List<String> = (1..count).map { "w$it" }

    // A failed check with no warnings.
    private fun alone(error: String): Report =
        Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 1, error = error)

    // [count] processes whose name and first thread end with NASTY, each with two threads that wait
    // for the mutex that the other holds.
    private fun nasty(count: Int): Report {
        val processes = Array(count) {
            val pid = 1000 + it
            val first = ThreadInfo(1, "t1$NASTY", "MUTEX", "(0x1)", Wait.OnMutex("0x1", pid, 2))
            process(pid, "p$it$NASTY", first, mutex(2, pid, 1, "0x2"))
        }
        return DeadlockTracker(1).add(DeadlockAnalyzer.analyze(snapshot(*processes)))
    }

    private companion object {
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val SCENARIOS = listOf(
            "baseline-idle", "ok-idle", "slow-chain", "msg-deadlock", "mutex-deadlock", "mixed-deadlock",
            "mutex-deadlock-long-pid", "msg-deadlock-long-pid", "mixed-deadlock-long-pid",
        )
        const val TEXT_OK = "OK: no deadlock in 1 sample\nBlocking waits: none"

        // An escape sequence, a newline and chars past ASCII, as names from the target may have.
        const val NASTY = "\u001b[31m\né€😀"

        // A process whose two threads wait for the mutex that the other holds, and the same process idle.
        val CYCLE = snapshot(process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1)))
        val IDLE = snapshot(process(10, "a", other(1, "NANOSLEEP"), other(2, "NANOSLEEP")))
    }
}
