// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The analysis of each capture in testdata/pidin, with and without threads-v.txt, against its EXPECTED.md. */
class TestdataVerdictTest {
    @Test
    fun everyScenarioHasAnExpectedResult() {
        val dirs = Files.list(TESTDATA).use { list ->
            list.filter { Files.isDirectory(it) }.map { "${it.fileName}" }.toList()
        }
        assertEquals(OPEN.keys, dirs.toSet())
    }

    @Test
    fun resultsMatchExpectedMd() {
        for (scenario in OPEN.keys) {
            val expected = expected(scenario)
            for (verbose in listOf(true, false)) {
                val label = "$scenario, preferVerbose $verbose"
                val analysis = analyze(scenario, verbose)
                assertEquals(expected.verdict, if (analysis.cycles.isEmpty()) "OK" else "DEADLOCK", label)
                assertEquals(expected.cycle, analysis.cycles.flatMap { it.threads }.map(::named).toSet(), label)
                assertEquals(expected.victims, analysis.cycles.flatMap { it.victims }.map(::named).toSet(), label)
            }
        }
    }

    @Test
    fun openWaits() {
        for ((scenario, open) in OPEN) {
            for (verbose in listOf(true, false)) {
                val waits = analyze(scenario, verbose).waits.filter { it.open != null }
                assertEquals(open, waits.map { "${it.pid}/${it.tid} ${it.open}" }.toSet(), "$scenario, $verbose")
            }
        }
    }

    @Test
    fun theSameWithAndWithoutVerboseThreads() {
        for (scenario in OPEN.keys) {
            val (verbose, plain) = listOf(true, false).map { analyze(scenario, it) }
            assertEquals(ids(verbose.waits), ids(plain.waits), scenario)
            assertEquals(verbose.cycles.map { ids(it.threads) }, plain.cycles.map { ids(it.threads) }, scenario)
            assertEquals(verbose.cycles.map { ids(it.victims) }, plain.cycles.map { ids(it.victims) }, scenario)
            assertEquals(verbose.waits.map { it.open }, plain.waits.map { it.open }, scenario)
        }
    }

    @Test
    fun theSameWithoutExplanations() {
        for (scenario in OPEN.keys) {
            for (verbose in listOf(true, false)) {
                val snapshot = SnapshotBuilder.build(CaptureDir.read(TESTDATA.resolve(scenario), verbose))
                val full = DeadlockAnalyzer.analyze(snapshot)
                val bare = DeadlockAnalyzer.analyze(snapshot, explain = false)
                val expected = full.copy(cycles = full.cycles.map { it.copy(explanation = emptyList()) })
                assertEquals(expected, bare, "$scenario, $verbose")
            }
        }
    }

    @Test
    fun msgDeadlock() {
        for (verbose in listOf(true, false)) {
            val analysis = analyze("msg-deadlock", verbose)
            assertEquals(
                listOf(
                    "audio-srv thread 1 waits for a reply from config-srv. " +
                        "Threads of config-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (SEND).",
                    "config-srv thread 1 sends to audio-srv on channel 1, and no thread of audio-srv is in RECEIVE " +
                        "on it. Threads of audio-srv in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).",
                    "These threads stay blocked until one of the processes is stopped.",
                ),
                analysis.cycles.single().explanation,
                "$verbose",
            )
            val send = analysis.waits.single { it.pid == 6524951 && it.tid == 1 }
            assertEquals("SEND", send.state)
            val on = Target(6508566, "audio-srv", chid = 1, sendQ = 1, receiveQ = 0, replyQ = 1)
            assertEquals(on, send.on, "$verbose")
        }
    }

    @Test
    fun receiveInMixedDeadlockIsNotListed() {
        for (verbose in listOf(true, false)) {
            val analysis = analyze("mixed-deadlock", verbose)
            val listed = analysis.waits + analysis.cycles.flatMap { it.threads + it.victims }
            assertTrue(listed.none { it.pid == 7450646 && it.tid == 2 }, "$verbose")
        }
    }

    @Test
    fun repeatedThreadMakesItsProcessPartial(@TempDir dir: Path) {
        val source = TESTDATA.resolve("mutex-deadlock")
        for (file in listOf("threads-v.txt", "channels.txt", "fds.txt")) {
            Files.copy(source.resolve(file), dir.resolve(file))
        }
        // Thread 2 again, as RUNNING: the first line is kept, and the process is partial.
        val again = " 7000086   2 mutex-demo         worker-ab            RUNNING\n"
        Files.writeString(dir.resolve("threads-v.txt"), again, StandardOpenOption.APPEND)
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir, true))
        assertTrue(snapshot.processes.single { it.pid == 7000086 }.partial)
        val analysis = DeadlockAnalyzer.analyze(snapshot)
        assertEquals(emptyList(), analysis.cycles)
        assertEquals(
            setOf("7000086/1 process-partial", "7000086/2 process-partial", "7000086/3 process-partial"),
            analysis.waits.filter { it.open != null }.map { "${it.pid}/${it.tid} ${it.open}" }.toSet(),
        )
    }

    @Test
    fun pidinIsNeverInTheWaits() {
        for (scenario in OPEN.keys) {
            for (verbose in listOf(true, false)) {
                assertTrue(analyze(scenario, verbose).waits.none { it.process == "pidin" }, "$scenario, $verbose")
            }
        }
    }

    private data class Expected(val verdict: String, val cycle: Set<String>, val victims: Set<String>)

    private fun analyze(scenario: String, verbose: Boolean): Analysis =
        DeadlockAnalyzer.analyze(SnapshotBuilder.build(CaptureDir.read(TESTDATA.resolve(scenario), verbose)))

    private fun named(wait: BlockedWait) = "${wait.process} ${wait.pid} tid ${wait.tid}"

    private fun ids(waits: List<BlockedWait>) = waits.map { "${it.pid}/${it.tid}" }

    // Verdict, and the `- <name> <pid> tid <n>` lines under Cycle: and Victims: up to the first blank line.
    private fun expected(scenario: String): Expected {
        val lines = Files.readAllLines(TESTDATA.resolve(scenario).resolve("EXPECTED.md"))
        val verdict = lines.single { it.startsWith("Verdict: ") }.removePrefix("Verdict: ")
        fun section(title: String): Set<String> {
            val start = lines.indexOf(title)
            if (start < 0) return emptySet()
            return lines.drop(start + 1).takeWhile { it.isNotBlank() }
                .mapNotNull { THREAD_LINE.find(it)?.groupValues?.get(1) }.toSet()
        }
        return Expected(verdict, section("Cycle:"), section("Victims:"))
    }

    private companion object {
        val TESTDATA: Path = Path.of(System.getProperty("ipcd.testdata", "testdata/pidin"))
        val THREAD_LINE = Regex("""^- (\S+ \d+ tid \d+)""")

        // Open waits by pid/tid, from the table of the expected results.
        val OPEN = mapOf(
            "baseline-idle" to setOf("57351/1 no-blocked-server-thread", "798738/1 no-blocked-server-thread"),
            "ok-idle" to emptySet(),
            "slow-chain" to setOf("6000662/2 no-blocked-server-thread", "6033432/1 resolver-live"),
            "msg-deadlock" to emptySet(),
            "mutex-deadlock" to emptySet(),
            "mixed-deadlock" to emptySet(),
            "mutex-deadlock-long-pid" to setOf("57351/1 no-blocked-server-thread"),
            "msg-deadlock-long-pid" to emptySet(),
            "mixed-deadlock-long-pid" to emptySet(),
        )
    }
}
