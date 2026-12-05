// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.graph.Explainer
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import io.github.matteopratesi.ipcdoctor.graph.reportJson
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The check command in a JVM of its own with a small heap, on a thread list as large as a sample
 * can be: two processes, each of whose threads waits for a reply from the other process.
 */
class LargeCheckTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun captureDirectory() {
        val threads = writeCapture(CaptureDir.MAX_BYTES)
        val result = ipcdoctor("--from", "$dir")
        assertEquals(1, result.status, result.err)
        assertEquals(warnings(1), result.err)
        assertTrue(result.out.startsWith("DEADLOCK: 1 cycle\n\nCycle 1, in 1 sample:\n"), result.out)
        assertTrue("  ... and ${threads - Explainer.MAX_LISTED} more\n" in result.out, result.out)
    }

    @Test
    fun liveTarget() {
        // Room for the marker lines: the whole output of a sample is within the limit.
        val threads = writeCapture(CaptureDir.MAX_BYTES - MARKER_ROOM)
        val replay = script(
            "replay",
            "m=\${1%%;*}; m=\${m#m=}",
            "for s in threads channels fds; do",
            "  echo \"\$m B \$s\"; cat '$dir'/\$s.txt; echo; echo \"\$m E \$s 0\"",
            "done",
            "echo \"\$m DONE\"",
        )
        val result = ipcdoctor("--ssh-command", "$replay", "--interval-ms", "0")
        assertEquals(1, result.status, result.err)
        assertEquals(warnings(1) + warnings(2), result.err)
        assertTrue(result.out.startsWith("DEADLOCK: 1 cycle\n\nCycle 1, in 2 consecutive samples:\n"), result.out)
        assertTrue("  ... and ${threads - Explainer.MAX_LISTED} more\n" in result.out, result.out)
    }

    @Test
    fun outputWithoutEnd() {
        val endless = script(
            "endless",
            "m=\${1%%;*}; m=\${m#m=}",
            "echo \"\$m B threads\"",
            "exec yes '${line(SERVER, 1, "server", CLIENT)}'",
        )
        val result = ipcdoctor("--ssh-command", "$endless")
        assertEquals(Exit(2, "", "ipcdoctor: output of endless larger than ${CaptureDir.MAX_BYTES} bytes\n"), result)
    }

    @Test
    fun outOfMemory() {
        writeCapture(CaptureDir.MAX_BYTES)
        val file = Files.writeString(dir.resolve("report.json"), "{\"verdict\": \"DEADLOCK\"}\n")
        val result = java(SMALL_HEAP, "--from", "$dir", "--report", "$file")
        // The old report would read as the result of this check.
        assertEquals(Exit(2, "", "ipcdoctor: out of memory\n"), result)
        val report = reportJson.decodeFromString(Report.serializer(), Files.readString(file))
        val error = Report(verdict = Verdict.ERROR, samples = report.samples, confirmAfter = 1, error = "out of memory")
        assertEquals(error, report)
        assertTrue(report.samples in 0..1, "${report.samples}")
    }

    // [size] bytes of thread list: the header, the threads of the server up to half of it, those of
    // the client, then blank lines. The other two files have only their header. Returns the threads.
    private fun writeCapture(size: Int): Int {
        val bytes = ByteArrayOutputStream(size)
        bytes.write(head(CaptureDir.THREADS))
        val server = fill(bytes, size / 2) { line(SERVER, it, "server", CLIENT) }
        val client = fill(bytes, size) { line(CLIENT, it, "client", SERVER) }
        bytes.write(ByteArray(size - bytes.size()) { '\n'.code.toByte() })
        Files.write(dir.resolve(CaptureDir.THREADS), bytes.toByteArray())
        Files.write(dir.resolve(CaptureDir.CHANNELS), head(CaptureDir.CHANNELS))
        Files.write(dir.resolve(CaptureDir.FDS), head(CaptureDir.FDS))
        return server + client
    }

    // The lines of tids from 1, while they fit in [limit] bytes. Returns how many.
    private fun fill(bytes: ByteArrayOutputStream, limit: Int, line: (Int) -> String): Int {
        var tid = 1
        var next = "${line(tid)}\n".toByteArray(Charsets.ISO_8859_1)
        while (bytes.size() + next.size <= limit) {
            bytes.write(next)
            next = "${line(++tid)}\n".toByteArray(Charsets.ISO_8859_1)
        }
        return tid - 1
    }

    // A thread in REPLY on process [on], in the columns of the header: a tid over three digits
    // shifts the columns after it, as in pidin.
    private fun line(pid: Int, tid: Int, name: String, on: Int): String =
        String.format(Locale.ROOT, "%8d %3d %-18s %-20s %-14s %-28d", pid, tid, name, "t$tid", "REPLY", on)

    private fun head(file: String): ByteArray {
        val first = Files.readAllLines(Path.of(TESTDATA, "ok-idle", file), Charsets.ISO_8859_1).first()
        return "$first\n".toByteArray(Charsets.ISO_8859_1)
    }

    private fun warnings(sample: Int): String =
        listOf(CaptureDir.CHANNELS, CaptureDir.FDS).joinToString("") {
            "ipcdoctor: warning: sample $sample: $it: no data rows\n"
        }

    private fun script(name: String, vararg lines: String): Path {
        val file = dir.resolve(name)
        Files.writeString(file, lines.joinToString("\n", "#!/bin/sh\n", "\n"))
        assertTrue(file.toFile().setExecutable(true))
        return file
    }

    private fun ipcdoctor(vararg args: String): Exit = java(HEAP, *args)

    // Standard output and error go to files: the wait has a bound and needs no reader.
    private fun java(heap: String, vararg args: String): Exit {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("java.class.path")
        val out = dir.resolve("out.txt")
        val err = dir.resolve("err.txt")
        val builder = ProcessBuilder(listOf(java, heap, "-cp", classpath, MAIN, "check") + args)
            .redirectOutput(out.toFile())
            .redirectError(err.toFile())
        // They would add lines to stderr.
        builder.environment().keys.removeAll(listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"))
        val process = builder.start()
        if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the check did not end")
        }
        return Exit(process.exitValue(), Files.readString(out), Files.readString(err))
    }

    private data class Exit(val status: Int, val out: String, val err: String)

    private companion object {
        const val HEAP = "-Xmx256m"
        const val SMALL_HEAP = "-Xmx16m"
        const val MAIN = "io.github.matteopratesi.ipcdoctor.cli.MainKt"
        const val WAIT_SECONDS = 120L
        const val MARKER_ROOM = 8192
        const val SERVER = 100
        const val CLIENT = 200
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
    }
}
