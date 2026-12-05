// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.graph.Synthetic.join
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.mutex
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.reply
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ReportTest {
    @Test
    fun jsonKeysOfMsgDeadlock() {
        val json = Json.parseToJsonElement(encode(report("msg-deadlock")))
        val root = json as JsonObject
        assertEquals(REPORT_KEYS, root.keys.toList())
        val deadlock = (root.getValue("deadlocks") as JsonArray).single() as JsonObject
        assertEquals(listOf("confirmedInSamples", "cycle", "victims", "explanation"), deadlock.keys.toList())
        val waits = (deadlock.getValue("cycle") as JsonArray) + (deadlock.getValue("victims") as JsonArray)
        for (wait in waits.map { it as JsonObject }) {
            assertEquals(listOf("pid", "process", "tid", "thread", "state", "on"), wait.keys.toList())
            val on = wait.getValue("on") as JsonObject
            assertEquals(listOf("pid", "process", "chid", "sendQ", "receiveQ", "replyQ"), on.keys.toList())
        }
        assertEquals(listOf("threads", "channels", "fds"), (root.getValue("sources") as JsonObject).keys.toList())
    }

    @Test
    fun jsonKeysOfMutexDeadlock() {
        val json = Json.parseToJsonElement(encode(report("mutex-deadlock")))
        val deadlock = ((json as JsonObject).getValue("deadlocks") as JsonArray).single() as JsonObject
        for (wait in deadlock.getValue("cycle") as JsonArray) {
            val on = (wait as JsonObject).getValue("on") as JsonObject
            assertEquals(listOf("pid", "process", "tid", "thread", "mutex"), on.keys.toList())
        }
        val victim = (deadlock.getValue("victims") as JsonArray).single() as JsonObject
        assertEquals(listOf("pid", "process", "tid", "thread"), (victim.getValue("on") as JsonObject).keys.toList())
    }

    @Test
    fun decodedAndEncodedAgain() {
        for (scenario in listOf("msg-deadlock", "mutex-deadlock", "slow-chain")) {
            val text = encode(report(scenario))
            assertEquals(text, encode(decode(text)), scenario)
        }
        val error = DeadlockTracker(2).error("no pidin output")
        val text = encode(error)
        assertFalse("threadsVerbose" in text)
        assertEquals(error, decode(text))
    }

    @Test
    fun textOfMsgDeadlock() {
        val expected = listOf(
            "DEADLOCK: 1 cycle",
            "",
            "Cycle 1, in 1 sample:",
            "  audio-srv 6508566 thread 1 \"rx-0\": REPLY on config-srv 6524951, channel 1 " +
                "(SendQ 0, ReceiveQ 0, ReplyQ 1)",
            "  config-srv 6524951 thread 1 \"rx-0\": SEND on audio-srv 6508566, channel 1 " +
                "(SendQ 1, ReceiveQ 0, ReplyQ 1)",
            "Blocked behind it:",
            "  demo-client 6541336 thread 1 \"main\": REPLY on audio-srv 6508566, channel 1 " +
                "(SendQ 1, ReceiveQ 0, ReplyQ 1)",
            "Why:",
            "  audio-srv thread 1 waits for a reply from config-srv. " +
                "Threads of config-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (SEND).",
            "  config-srv thread 1 sends to audio-srv on channel 1, and no thread of audio-srv is in RECEIVE on it. " +
                "Threads of audio-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).",
            "  These threads stay blocked until one of the processes is stopped.",
        )
        for (verbose in listOf(true, false)) {
            assertEquals(expected.joinToString("\n", postfix = "\n"), Explainer.text(report("msg-deadlock", verbose)))
        }
    }

    @Test
    fun textOfSlowChain() {
        val expected = listOf(
            "OK: no deadlock in 1 sample",
            "Blocking waits: 2, all open:",
            "  audio-srv 6000662 thread 2 \"rx-1\": REPLY on config-srv 6017047, channel 1 " +
                "(SendQ 0, ReceiveQ 0, ReplyQ 1): open, no thread of config-srv is in SEND, REPLY, MUTEX or JOIN",
            "  demo-client 6033432 thread 1 \"main\": REPLY on audio-srv 6000662, channel 1 " +
                "(SendQ 0, ReceiveQ 1, ReplyQ 1): open, a thread it waits for is not blocked",
        )
        for (verbose in listOf(true, false)) {
            assertEquals(expected.joinToString("\n", postfix = "\n"), Explainer.text(report("slow-chain", verbose)))
        }
        assertEquals("OK: no deadlock in 1 sample\nBlocking waits: none\n", Explainer.text(report("ok-idle")))
    }

    @Test
    fun explanationOfMixedDeadlock() {
        val deadlock = report("mixed-deadlock").deadlocks.single()
        assertEquals(
            "audio-srv thread 1 waits for mutex 0x330b4be008, held by thread 3 (REPLY).",
            deadlock.explanation.first(),
        )
        assertEquals(
            "  audio-srv 7450646 thread 1 \"rx-0\": MUTEX on mutex 0x330b4be008 held by thread 3 \"rx-2\"",
            Explainer.text(report("mixed-deadlock")).lines().first { "MUTEX on" in it },
        )
    }

    @Test
    fun joinInMutexDeadlock() {
        val text = Explainer.text(report("mutex-deadlock"))
        assertTrue("  mutex-demo 7000086 thread 1 \"main\": JOIN on thread 2 \"worker-ab\"\n" in text, text)
        assertTrue("mutex-demo thread 2 waits for mutex 0x560d0cb010, held by thread 3 (MUTEX)." in text, text)
    }

    @Test
    fun namesFromTheTarget() {
        val name = "t\u001b[2J\"é"
        val threads = arrayOf(
            ThreadInfo(1, name, "MUTEX", "", Wait.OnMutex("0x10", 10, 2)),
            ThreadInfo(2, "t2", "MUTEX", "", Wait.OnMutex("0x20", 10, 1)),
        )
        val report = report(snapshot(process(10, "a\u001bb", *threads)))
        val text = Explainer.text(report)
        assertTrue("  a?b 10 thread 1 \"t?[2J\"?\": MUTEX on mutex 0x10 held by thread 2 \"t2\"\n" in text, text)
        assertTrue(text.all { it == '\n' || it in ' '..'~' }, text)
        val decoded = decode(encode(report))
        assertEquals(name, decoded.waits.first().thread)
        assertEquals("a\u001bb", decoded.waits.first().process)
    }

    @Test
    fun longListsAreCut() {
        val victims = Array(30) { join(it + 3, 1) }
        val text = Explainer.text(report(snapshot(process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1), *victims))))
        val lines = text.lines()
        val behind = lines.indexOf("Blocked behind it:")
        val shown = (3..22).map { "  a 10 thread $it \"t$it\": JOIN on thread 1 \"t1\"" }
        assertEquals(shown, lines.subList(behind + 1, behind + 21))
        assertEquals("  ... and 10 more", lines[behind + 21])
        assertEquals("Why:", lines[behind + 22])
        val server = process(20, "server", *Array(8) { mutex(it + 1, 30, 1) })
        val cycle = report(snapshot(process(30, "owner", reply(1, 20)), server)).deadlocks.single()
        assertEquals(
            "owner thread 1 waits for a reply from server. Threads of server in SEND, REPLY, MUTEX or JOIN: " +
                "thread 1 (MUTEX), thread 2 (MUTEX), thread 3 (MUTEX), thread 4 (MUTEX), thread 5 (MUTEX) and 3 more.",
            cycle.explanation.first { it.startsWith("owner") },
        )
    }

    @Test
    fun noInstant() {
        val instant = Regex("""\d{4}-\d{2}-\d{2}|\d{2}:\d{2}""")
        for (scenario in listOf("msg-deadlock", "mixed-deadlock", "slow-chain", "baseline-idle")) {
            val report = report(scenario)
            val texts = listOf(Explainer.text(report), encode(report))
            for (text in texts) assertFalse(instant.containsMatchIn(text), text)
            assertFalse("takenAt" in texts.last())
        }
    }

    private fun report(scenario: String, verbose: Boolean = true): Report =
        report(SnapshotBuilder.build(CaptureDir.read(TESTDATA.resolve(scenario), verbose)))

    private fun report(snapshot: Snapshot): Report = DeadlockTracker(1).add(DeadlockAnalyzer.analyze(snapshot))

    private fun encode(report: Report): String = reportJson.encodeToString(Report.serializer(), report)

    private fun decode(text: String): Report = reportJson.decodeFromString(Report.serializer(), text)

    private companion object {
        val TESTDATA: Path = Path.of(System.getProperty("ipcd.testdata", "testdata/pidin"))
        val REPORT_KEYS = listOf(
            "schema",
            "verdict",
            "samples",
            "confirmAfter",
            "threadsVerbose",
            "sources",
            "deadlocks",
            "unconfirmed",
            "waits",
            "warnings",
        )
    }
}
