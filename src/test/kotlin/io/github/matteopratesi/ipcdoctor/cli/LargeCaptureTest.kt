// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.fail

/** The command in a JVM of its own with a small heap, on files as large as [CaptureDir] reads. */
class LargeCaptureTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun shortLinesLeftOutOrSkipped() {
        writeShortLines()
        val result = ipcdoctor(HEAP)
        assertEquals(0, result.status, result.err)
    }

    @Test
    fun shortestLinesThatAreRead() {
        // A process for each line of fds.txt: a pid under the pid of the header.
        Files.writeString(dir.resolve(CaptureDir.THREADS), head(CaptureDir.THREADS, 2))
        write(CaptureDir.FDS, head(CaptureDir.FDS, 1)) { "${(it + 1).toString().padStart(PID_WIDTH)}\n" }
        assertEquals(Exit(0, ""), ipcdoctor(HEAP))
    }

    @Test
    fun outOfMemoryIsOneLine() {
        writeShortLines()
        assertEquals(Exit(2, "ipcdoctor: out of memory\n"), ipcdoctor("-Xmx16m"))
    }

    // One-char lines, left out, and blank lines, skipped, after the header and one thread.
    private fun writeShortLines() {
        val lines = { i: Int -> if (i % 2 == 0) "x\n" else "\n" }
        write(CaptureDir.THREADS, head(CaptureDir.THREADS, 2), lines)
        write(CaptureDir.CHANNELS, head(CaptureDir.CHANNELS, 1), lines)
        write(CaptureDir.FDS, head(CaptureDir.FDS, 1), lines)
    }

    // [CaptureDir.MAX_BYTES] bytes: [head], then lines from [next], then blank lines to fill up.
    private fun write(file: String, head: String, next: (Int) -> String) {
        val bytes = ByteArrayOutputStream(CaptureDir.MAX_BYTES)
        bytes.write(head.toByteArray(Charsets.ISO_8859_1))
        var i = 0
        var line = next(i).toByteArray(Charsets.ISO_8859_1)
        while (bytes.size() + line.size <= CaptureDir.MAX_BYTES) {
            bytes.write(line)
            line = next(++i).toByteArray(Charsets.ISO_8859_1)
        }
        bytes.write(ByteArray(CaptureDir.MAX_BYTES - bytes.size()) { '\n'.code.toByte() })
        Files.write(dir.resolve(file), bytes.toByteArray())
    }

    private fun head(file: String, lines: Int): String {
        val text = Files.readAllLines(Path.of(TESTDATA, "ok-idle", file), Charsets.ISO_8859_1)
        return text.take(lines).joinToString("") { "$it\n" }
    }

    // Standard error goes to a file: the wait has a bound and needs no reader.
    private fun ipcdoctor(heap: String): Exit {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val classpath = System.getProperty("java.class.path")
        val err = dir.resolve("err.txt")
        val builder = ProcessBuilder(java, heap, "-cp", classpath, MAIN, "snapshot", "--from", dir.toString())
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(err.toFile())
        // They would add lines to stderr.
        builder.environment().keys.removeAll(listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"))
        val process = builder.start()
        if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the command did not end")
        }
        return Exit(process.exitValue(), Files.readString(err))
    }

    private data class Exit(val status: Int, val err: String)

    private companion object {
        const val HEAP = "-Xmx256m"
        const val PID_WIDTH = 8
        const val MAIN = "io.github.matteopratesi.ipcdoctor.cli.MainKt"
        const val WAIT_SECONDS = 120L
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
    }
}
