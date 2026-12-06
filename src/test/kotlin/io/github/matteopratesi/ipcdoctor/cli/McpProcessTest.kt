// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.mcp.WAIT_SECONDS
import io.github.matteopratesi.ipcdoctor.mcp.assertWire
import io.github.matteopratesi.ipcdoctor.mcp.parseMessage
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The mcp command in a JVM of its own, on pipes: the end of the input, signals, cancellation, a
 * closed output and an output not read, as a client sees them.
 */
class McpProcessTest {
    @TempDir
    lateinit var dir: Path

    // Pids of fake commands, stopped at the end if still there.
    private val children = mutableListOf<Long>()

    @AfterEach
    fun stopChildren() {
        for (pid in children) ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
    }

    @Test
    fun legacySession() {
        Server(listOf("--from", "$TESTDATA/msg-deadlock")).use { server ->
            server.send(INIT, INITIALIZED, LIST, CALL)
            server.closeInput()
            assertEquals(0, server.exit())
            val messages = server.messages()
            assertEquals(listOf("1", "5", "2"), messages.map { it["id"].toString() })
            assertTrue(messages[2].text().startsWith("DEADLOCK: 1 cycle\n\nCycle 1, in 1 sample:\n"))
            assertEquals("", server.err())
        }
    }

    @Test
    fun asciiInTheCLocale() {
        // An id out of ASCII, as UTF-8 bytes whatever the locale of the server.
        val id = "\"\u00e9\u20ac\uD83D\uDE00\u2028\""
        Server(listOf("--from", "$TESTDATA/mixed-deadlock"), locale = "C").use { server ->
            server.send("""{"jsonrpc":"2.0","id":$id,"method":"ping"}""", INIT, CALL)
            server.closeInput()
            assertEquals(0, server.exit())
            val output = server.output()
            assertTrue(output.all { it in 0x20..0x7e || it == '\n'.code.toByte() })
            assertTrue("\"id\":\"\\u00e9\\u20ac\\ud83d\\ude00\\u2028\"" in output.decodeToString())
            assertEquals(3, server.messages().size)
            assertEquals("", server.err())
        }
    }

    @Test
    fun signalDuringACheck() {
        assumeTrue(System.getProperty("os.name") == "Linux", "a signal and the exit status it gives")
        val started = fifo("started")
        Server(listOf("--ssh-command", "${hold(started)}", "--samples", "1")).use { server ->
            server.send(INIT)
            assertEquals("1", server.next()["id"].toString())
            server.send(CALL)
            val child = pid(started)
            assertTrue(ProcessHandle.of(child).isPresent)
            server.process.destroy()
            assertEquals(SIGTERM_STATUS, server.exit())
            assertGone(child)
            // Nothing after the answer to initialize.
            assertEquals(listOf("1"), server.messages().map { it["id"].toString() })
        }
    }

    @Test
    fun cancelDuringACheck() {
        val started = fifo("started")
        Server(listOf("--ssh-command", "${hold(started)}", "--samples", "1")).use { server ->
            server.send(INIT, CALL)
            val child = pid(started)
            server.send("""{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":2}}""")
            assertGone(child)
            server.send(PING)
            server.closeInput()
            assertEquals(0, server.exit())
            assertEquals(listOf("1", "9"), server.messages().map { it["id"].toString() })
        }
    }

    @Test
    fun inputEndsDuringACheck() {
        assumeTrue(System.getProperty("os.name") == "Linux", "the threads of the server, in /proc")
        val started = fifo("started")
        val go = fifo("go")
        val capture = Path.of(TESTDATA, "ok-idle").toAbsolutePath()
        val held = script(
            "held",
            "m=\${1%%;*}; m=\${m#m=}",
            "echo \$\$ > '$started'",
            "read go < '$go'",
            "for s in threads channels fds; do",
            "  f=\$s; [ \$s = threads ] && f=threads-v",
            "  echo \"\$m B \$s\"; cat '$capture'/\$f.txt; echo; echo \"\$m E \$s 0\"",
            "done",
            "echo \"\$m DONE\"",
        )
        Server(listOf("--ssh-command", "$held", "--samples", "1")).use { server ->
            server.send(INIT, CALL)
            pid(started)
            assertTrue(READER in threads(server.process), "no thread $READER in mcp")
            server.closeInput()
            // The reader puts the end on the queue of the server, then ends: the end is queued
            // before the result of the check, which comes after the release. This test does not
            // show that the server has served the end by then: McpServerTest.inputEndsDuringACheck
            // does, with the check held until then.
            assertTrue(poll { READER !in threads(server.process) }, "the end of the input was not read")
            release(go)
            assertEquals(0, server.exit())
            val messages = server.messages()
            assertEquals(listOf("1", "2"), messages.map { it["id"].toString() })
            assertEquals("OK: no deadlock in 1 sample\nBlocking waits: none", messages[1].text())
        }
    }

    @Test
    fun outputClosed() {
        Server(listOf("--from", "$TESTDATA/ok-idle"), readOutput = false).use { server ->
            server.process.inputStream.close()
            server.send(INIT)
            assertEquals(2, server.exit())
            assertEquals("ipcdoctor: cannot write to standard output\n", server.err())
        }
    }

    @Test
    fun outputNotRead() {
        val started = fifo("started")
        val args = listOf("--ssh-command", "${hold(started)}", "--samples", "1", "--timeout", "5")
        Server(args, readOutput = false).use { server ->
            server.send(INIT, CALL)
            val child = pid(started)
            // Pings until standard output is full, then until the server has gone.
            thread(isDaemon = true, name = "test-pings") {
                try {
                    while (true) server.send(PING)
                } catch (ignored: IOException) {
                    // The input of the server is closed.
                }
            }
            assertEquals(2, server.exit())
            assertEquals("ipcdoctor: standard output blocked\n", server.err())
            // No child is left. It may have gone at the limit of its sample, which is the same
            // --timeout and starts first, before the output is found blocked: this test does not
            // show which way. McpServerTest.outputThatBlocks shows that a blocked output interrupts
            // a check still running, and ProcessTransportTest.interruptDoesNotCutTheStopShort that
            // an interrupt stops the child.
            assertGone(child)
        }
    }

    @Test
    fun inputAlreadyEnded() {
        Server(listOf("--from", "$TESTDATA/ok-idle"), input = File("/dev/null")).use { server ->
            assertEquals(0, server.exit())
            assertEquals(0, server.output().size)
            assertEquals("", server.err())
        }
    }

    // The mcp command in a JVM of its own, with its standard error in a file.
    private inner class Server(
        args: List<String>,
        locale: String? = null,
        readOutput: Boolean = true,
        input: File? = null,
    ) : AutoCloseable {
        private val err = Files.createTempFile(dir, "err", ".txt")
        private val lines = LinkedBlockingQueue<String>()
        private val output = ByteArrayOutputStream()
        private val reader: Thread?
        val process: Process

        init {
            val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
            val command = listOf(java, "-cp", System.getProperty("java.class.path"), MAIN, "mcp") + args
            val builder = ProcessBuilder(command).redirectError(err.toFile())
            if (input != null) builder.redirectInput(input)
            val environment = builder.environment()
            // They would add lines to standard error.
            environment.keys.removeAll(listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"))
            if (locale != null) environment["LC_ALL"] = locale
            process = builder.start()
            reader = if (readOutput) thread(isDaemon = true, name = "test-output") { read() } else null
        }

        fun send(vararg messages: String) {
            for (message in messages) process.outputStream.write("$message\n".toByteArray())
            process.outputStream.flush()
        }

        fun closeInput() = process.outputStream.close()

        /** The message on the next line of standard output. */
        fun next(): JsonObject = parseMessage(lines.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("no line from mcp"))

        /** The exit status, once the JVM has ended. */
        fun exit(): Int {
            if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) fail("mcp did not exit")
            return process.exitValue()
        }

        /** All of standard output, once the JVM has ended. */
        fun output(): ByteArray {
            reader?.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
            assertFalse(reader?.isAlive ?: false, "standard output did not end")
            return synchronized(output) { output.toByteArray() }
        }

        fun messages(): List<JsonObject> = assertWire(output())

        fun err(): String = Files.readString(err)

        override fun close() {
            process.destroyForcibly()
            process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)
        }

        // Keeps every byte, and gives each line as it comes.
        private fun read() {
            val line = ByteArrayOutputStream()
            process.inputStream.use { stream ->
                while (true) {
                    val b = stream.read()
                    if (b < 0) break
                    synchronized(output) { output.write(b) }
                    if (b == '\n'.code) {
                        lines.put(line.toString(Charsets.ISO_8859_1))
                        line.reset()
                    } else {
                        line.write(b)
                    }
                }
            }
        }
    }

    // Writes its pid to [started], then becomes a sleep that the test never ends.
    private fun hold(started: Path): Path = script("hold", "echo \$\$ > '$started'", "exec sleep 4242")

    // The pid that a fake command writes to the FIFO [started]. The read runs on a thread of its own,
    // to bound the wait.
    private fun pid(started: Path): Long {
        val read = FutureTask { Files.newBufferedReader(started).use { it.readLine() } }
        thread(isDaemon = true, name = "test-fifo") { read.run() }
        return read.get(WAIT_SECONDS, TimeUnit.SECONDS).trim().toLong().also { children += it }
    }

    // Lets a fake command that reads the FIFO [go] go on.
    private fun release(go: Path) {
        val write = FutureTask { Files.writeString(go, "go\n") }
        thread(isDaemon = true, name = "test-fifo") { write.run() }
        write.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun assertGone(pid: Long) {
        ProcessHandle.of(pid).ifPresent { it.onExit().get(WAIT_SECONDS, TimeUnit.SECONDS) }
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "process $pid is still there")
    }

    // The names of the threads of [process]: Linux gives each thread of a JVM the name of its Java
    // thread, cut to 15 bytes.
    private fun threads(process: Process): List<String> =
        Files.list(Path.of("/proc/${process.pid()}/task")).use { tasks ->
            tasks.toList().mapNotNull { task ->
                try {
                    Files.readString(task.resolve("comm")).trim()
                } catch (ignored: IOException) {
                    // The thread has ended meanwhile.
                    null
                }
            }
        }

    // True once [condition] holds. Polls within a bound.
    private fun poll(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        var met = condition()
        while (!met && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            met = condition()
        }
        return met
    }

    private fun fifo(name: String): Path {
        val path = dir.resolve(name)
        val mkfifo = ProcessBuilder("mkfifo", "$path").inheritIO().start()
        assertTrue(mkfifo.waitFor(WAIT_SECONDS, TimeUnit.SECONDS) && mkfifo.exitValue() == 0, "mkfifo failed")
        return path
    }

    private fun script(name: String, vararg lines: String): Path {
        val file = dir.resolve(name)
        Files.writeString(file, lines.joinToString("\n", "#!/bin/sh\n", "\n"))
        assertTrue(file.toFile().setExecutable(true))
        return file
    }

    private fun JsonObject.text(): String =
        this["result"]!!.jsonObject["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content

    private companion object {
        const val MAIN = "io.github.matteopratesi.ipcdoctor.cli.MainKt"
        const val SIGTERM_STATUS = 143

        // The thread of the server that reads standard input.
        const val READER = "mcp-input"
        const val POLL_MILLIS = 20L
        val TESTDATA: String =
            Path.of(System.getProperty("ipcd.testdata", "testdata/pidin")).toAbsolutePath().toString()
        const val INIT = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",""" +
            """"capabilities":{},"clientInfo":{"name":"t","version":"0"}}}"""
        const val INITIALIZED = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
        const val LIST = """{"jsonrpc":"2.0","id":5,"method":"tools/list"}"""
        const val CALL =
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"ipc_check","arguments":{}}}"""
        const val PING = """{"jsonrpc":"2.0","id":9,"method":"ping"}"""
    }
}
