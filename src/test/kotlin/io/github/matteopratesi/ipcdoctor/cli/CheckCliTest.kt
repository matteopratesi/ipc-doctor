// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import io.github.matteopratesi.ipcdoctor.graph.reportJson
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CheckCliTest {
    private val pauses = mutableListOf<Long>()
    private val hooks = mutableListOf<() -> Unit>()
    private val host = Host(sshProgram = "/nonexistent/x", pause = { pauses += it }, onShutdown = { hooks += it })

    @Test
    fun eachScenario() {
        val expected = mapOf(
            "baseline-idle" to 0,
            "ok-idle" to 0,
            "slow-chain" to 0,
            "msg-deadlock" to 1,
            "mutex-deadlock" to 1,
            "mixed-deadlock" to 1,
            "mutex-deadlock-long-pid" to 1,
        )
        for ((scenario, status) in expected) {
            val text = ipcdoctor("check", "--from", "$TESTDATA/$scenario")
            assertEquals(status, text.status, scenario)
            val first = if (status == 1) "DEADLOCK: 1 cycle" else "OK: no deadlock in 1 sample"
            assertEquals(first, text.out.lines().first(), scenario)
            assertEquals("", text.err, scenario)
            val json = ipcdoctor("check", "--from", "$TESTDATA/$scenario", "--format", "json")
            assertEquals(status, json.status, scenario)
            assertEquals(if (status == 1) Verdict.DEADLOCK else Verdict.OK, report(json.out).verdict, scenario)
        }
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun severalDirectories() {
        val msg = "$TESTDATA/msg-deadlock"
        val idle = "$TESTDATA/ok-idle"
        val twice = ipcdoctor("check", "--from", msg, "--from", msg, "--format", "json")
        assertEquals(1, twice.status)
        val confirmed = report(twice.out)
        assertEquals(2, confirmed.samples)
        assertEquals(2, confirmed.confirmAfter)
        assertEquals(listOf(2), confirmed.deadlocks.map { it.confirmedInSamples })
        val gone = ipcdoctor("check", "--from", msg, "--from", idle)
        assertEquals(0, gone.status)
        assertEquals(
            "ipcdoctor: warning: sample 2: a cycle was not seen again: " +
                "audio-srv 6508566 thread 1, config-srv 6524951 thread 1\n",
            gone.err,
        )
        val late = ipcdoctor("check", "--from", idle, "--from", msg, "--format", "json")
        assertEquals(0, late.status)
        assertEquals(listOf(1), report(late.out).unconfirmed.map { it.confirmedInSamples })
        val text = ipcdoctor("check", "--from", idle, "--from", msg).out
        assertTrue(text.startsWith("OK: no deadlock in 2 samples\n\nUnconfirmed cycle 1, in 1 of 2 samples:\n"), text)
        assertTrue(text.endsWith("\n\nOther blocking waits: none\n\nRun the check again to confirm.\n"), text)
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun usageErrors() {
        val cases = listOf(
            listOf("check"),
            listOf("check", "--from"),
            listOf("check", "--from", ""),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--format", "xml"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--report", ""),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--bogus"),
            listOf("check") + List(101) { listOf("--from", "$TESTDATA/ok-idle") }.flatten(),
        )
        for (args in cases) {
            val result = ipcdoctor(args)
            assertEquals(2, result.status, "$args")
            assertEquals("", result.out, "$args")
            assertTrue("Error: " in result.err, "$args: ${result.err}")
        }
        val hundred = listOf("check") + List(100) { listOf("--from", "$TESTDATA/ok-idle") }.flatten()
        assertEquals(0, ipcdoctor(hundred).status)
    }

    @Test
    fun directoriesThatCannotBeRead(@TempDir dir: Path) {
        Files.writeString(dir.resolve("channels.txt"), Files.readString(Path.of(TESTDATA, "ok-idle/channels.txt")))
        val cases = listOf(
            "/nonexistent/x" to "no such directory",
            "$TESTDATA/README.md" to "not a directory",
            "$dir" to "no threads.txt or threads-v.txt",
        )
        for ((path, reason) in cases) {
            assertEquals(Result(2, "", "ipcdoctor: $path: $reason\n"), ipcdoctor("check", "--from", path))
            // A failure in the second sample stops the check.
            val second = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--from", path, "--format", "json")
            assertEquals(2, second.status)
            val error = Report(verdict = Verdict.ERROR, samples = 1, confirmAfter = 2, error = "$path: $reason")
            assertEquals(error, report(second.out))
        }
    }

    @Test
    fun serverWithAnUnreadableLine(@TempDir dir: Path) {
        copy("msg-deadlock", dir)
        val threads = dir.resolve("threads-v.txt")
        val text = Files.readString(threads, Charsets.ISO_8859_1)
        val line = text.lines().single { it.startsWith(" 6508566 ") }
        Files.writeString(threads, text.replace(line, line.replaceFirst("REPLY ", "REPLY\t")), Charsets.ISO_8859_1)
        val result = ipcdoctor("check", "--from", "$dir", "--format", "json")
        assertEquals(0, result.status)
        assertTrue(result.err.startsWith("ipcdoctor: warning: sample 1: threads-v.txt:"), result.err)
        val report = report(result.out)
        val warnings = result.err.lines().filter { it.isNotEmpty() }.map { it.removePrefix("ipcdoctor: warning: ") }
        assertEquals(warnings, report.warnings)
        assertEquals(listOf("process-partial", "process-partial"), report.waits.map { it.open })
    }

    @Test
    fun reportFile(@TempDir dir: Path) {
        val file = dir.resolve("report.json")
        val json = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--format", "json", "--report", "$file")
        assertEquals(1, json.status)
        assertEquals(json.out, Files.readString(file))
        // Replaced, also from the text output.
        Files.writeString(file, "old")
        val text = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--report", "$file")
        assertEquals(0, text.status)
        assertEquals(ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--format", "json").out, Files.readString(file))
        // A failed sample is written too.
        assertEquals(2, ipcdoctor("check", "--from", "/nonexistent/x", "--report", "$file").status)
        assertEquals(Verdict.ERROR, report(Files.readString(file)).verdict)
        // A usage error writes nothing.
        val unused = dir.resolve("unused.json")
        val usage = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--format", "xml", "--report", "$unused")
        assertEquals(2, usage.status)
        assertFalse(Files.exists(unused))
        assertEquals(listOf("report.json"), names(dir))
    }

    @Test
    fun reportFileThatIsNotReplaced(@TempDir dir: Path) {
        val target = Files.writeString(dir.resolve("target"), "kept")
        val link = Files.createSymbolicLink(dir.resolve("link.json"), target)
        val folder = Files.createDirectory(dir.resolve("folder"))
        val cases = listOf(
            "$link" to "is a symbolic link",
            "$folder" to "is a directory",
            "$dir/missing/report.json" to "no such directory",
            "/dev/null" to "is a device",
        )
        for ((path, reason) in cases) {
            val result = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--report", path)
            assertEquals(2, result.status, path)
            assertTrue(result.out.startsWith("DEADLOCK: 1 cycle\n"), path)
            assertEquals("ipcdoctor: $path: $reason\n", result.err, path)
        }
        assertEquals("kept", Files.readString(target))
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(listOf("folder", "link.json", "target"), names(dir))
        assertEquals(emptyList(), names(folder))
    }

    @Test
    fun reportFileInADirectoryWithoutWritePermission(@TempDir dir: Path) {
        assumeTrue(System.getProperty("user.name") != "root", "root can write anywhere")
        val locked = Files.createDirectory(dir.resolve("locked"))
        assertTrue(locked.toFile().setWritable(false))
        try {
            val file = locked.resolve("report.json")
            val result = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--report", "$file")
            assertEquals(2, result.status)
            assertEquals("ipcdoctor: $file: permission denied\n", result.err)
            assertEquals(emptyList(), names(locked))
        } finally {
            locked.toFile().setWritable(true)
        }
    }

    @Test
    fun jsonOfAFailedSample() {
        val result = ipcdoctor("check", "--from", "/nonexistent/x", "--format", "json")
        assertEquals(2, result.status)
        assertEquals("ipcdoctor: /nonexistent/x: no such directory\n", result.err)
        val reason = "/nonexistent/x: no such directory"
        assertEquals(Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 1, error = reason), report(result.out))
    }

    @Test
    fun stdoutThatFailsIsAnError() {
        for (scenario in listOf("msg-deadlock", "ok-idle")) {
            val err = ByteArrayOutputStream()
            val args = arrayOf("check", "--from", "$TESTDATA/$scenario")
            val status = PrintStream(Failing(), true, Charsets.UTF_8).use { out ->
                PrintStream(err, true, Charsets.UTF_8).use { run(args, out, it, host) }
            }
            assertEquals(2, status, scenario)
            assertEquals("ipcdoctor: cannot write to standard output\n", err.toString(Charsets.UTF_8))
        }
    }

    @Test
    fun nothingIsWrittenOnceTheJvmShutsDown(@TempDir dir: Path) {
        val file = dir.resolve("report.json")
        val closing = Host(onShutdown = { hook -> hook() })
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val args = arrayOf("check", "--from", "$TESTDATA/msg-deadlock", "--report", "$file")
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args, o, e, closing) }
        }
        assertEquals(2, status)
        assertEquals("", out.toString(Charsets.UTF_8))
        assertEquals(emptyList(), names(dir))
    }

    @Test
    fun sameOutputEveryTime() {
        val args = listOf("check", "--from", "$TESTDATA/mixed-deadlock", "--from", "$TESTDATA/mixed-deadlock")
        assertEquals(ipcdoctor(args), ipcdoctor(args))
        assertEquals(ipcdoctor(args + listOf("--format", "json")), ipcdoctor(args + listOf("--format", "json")))
    }

    private fun ipcdoctor(vararg args: String): Result = ipcdoctor(args.toList())

    private fun ipcdoctor(args: List<String>): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args.toTypedArray(), o, e, host) }
        }
        return Result(status, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun report(json: String): Report = reportJson.decodeFromString(Report.serializer(), json)

    private fun copy(scenario: String, dir: Path) {
        val files = Files.list(Path.of(TESTDATA, scenario)).use { it.toList() }
        for (file in files.filter { "${it.fileName}".endsWith(".txt") }) Files.copy(file, dir.resolve(file.fileName))
    }

    private fun names(dir: Path): List<String> =
        Files.list(dir).use { files -> files.map { "${it.fileName}" }.sorted().toList() }

    private data class Result(val status: Int, val out: String, val err: String)

    private class Failing : OutputStream() {
        override fun write(b: Int): Unit = throw IOException("no space left on device")
    }

    private companion object {
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
    }
}
