// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import io.github.matteopratesi.ipcdoctor.collect.CaptureDirSource
import io.github.matteopratesi.ipcdoctor.collect.runCheck
import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.graph.DeadlockTracker
import io.github.matteopratesi.ipcdoctor.graph.Explainer
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.mutex
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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

    private companion object {
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val SCENARIOS = listOf(
            "baseline-idle", "ok-idle", "slow-chain", "msg-deadlock", "mutex-deadlock", "mixed-deadlock",
            "mutex-deadlock-long-pid",
        )
        const val TEXT_OK = "OK: no deadlock in 1 sample\nBlocking waits: none"
    }
}
