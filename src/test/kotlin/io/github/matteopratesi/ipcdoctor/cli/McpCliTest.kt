// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.mcp.Feed
import io.github.matteopratesi.ipcdoctor.mcp.Lines
import io.github.matteopratesi.ipcdoctor.mcp.Stalled
import io.github.matteopratesi.ipcdoctor.mcp.WAIT_SECONDS
import io.github.matteopratesi.ipcdoctor.mcp.assertWire
import io.github.matteopratesi.ipcdoctor.mcp.bounded
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class McpCliTest {
    @TempDir
    lateinit var dir: Path

    private val pauses = CopyOnWriteArrayList<Long>()
    private val hooks = CopyOnWriteArrayList<() -> Unit>()

    @Test
    fun usageErrorsAreThoseOfCheck() {
        val dirs = (0..CheckSource.MAX_DIRS).flatMap { listOf("--from", "$TESTDATA/ok-idle") }
        val cases = listOf(
            emptyList(),
            listOf("--from", "$TESTDATA/ok-idle", "qnx-target"),
            listOf("--from", "$TESTDATA/ok-idle", "--ssh-command", "/bin/true"),
            dirs,
            listOf("--ssh-command", "/bin/true", "-p", "22"),
            listOf("--from", "$TESTDATA/ok-idle", "--samples", "2"),
            listOf("--from", "$TESTDATA/ok-idle", "--interval-ms", "0"),
            listOf("--from", "$TESTDATA/ok-idle", "--timeout", "5"),
            listOf("--from", "$TESTDATA/ok-idle", "--no-fds"),
            listOf("--ssh-command", "/bin/true", "--samples", "0"),
            listOf("--ssh-command", "/bin/true", "--samples", "101"),
            listOf("--ssh-command", "/bin/true", "--interval-ms", "60001"),
            listOf("--ssh-command", "/bin/true", "--timeout", "4"),
            listOf("--from", ""),
        )
        for (args in cases) {
            val mcp = mcp(args, PING)
            val check = check(args)
            assertEquals(2, mcp.status, "$args")
            assertEquals("", mcp.out.decodeToString(), "$args")
            assertEquals(2, check.status, "$args")
            // The same reason, after the usage of each command.
            val reason = check.err.lines().last { it.isNotEmpty() }
            assertEquals(reason, mcp.err.lines().last { it.isNotEmpty() }, "$args")
            assertTrue(mcp.err.startsWith("Usage: ipcdoctor mcp "), mcp.err)
        }
        for (option in listOf(listOf("--format", "json"), listOf("--report", "$dir/r.json"))) {
            val mcp = mcp(listOf("--from", "$TESTDATA/ok-idle") + option, PING)
            assertEquals(2, mcp.status)
            assertEquals("", mcp.out.decodeToString())
            assertTrue("\nError: no such option ${option[0]}" in mcp.err, mcp.err)
        }
        assertFalse(Files.exists(dir.resolve("r.json")))
    }

    @Test
    fun help() {
        val help = mcp(listOf("--help"), PING)
        assertEquals(0, help.status)
        val text = help.out.decodeToString()
        assertTrue(text.startsWith("Usage: ipcdoctor mcp [<options>] [<destination>]\n"), text)
        assertTrue("Serves the check to a Model Context Protocol client on standard input and output." in text)
        assertFalse("--format" in text || "--report" in text, text)
        assertEquals("", help.err)
    }

    @Test
    fun textOfCheckFromCaptures() {
        for (scenario in SCENARIOS) {
            val mcp = mcp(listOf("--from", "$TESTDATA/$scenario"), INIT, CALL)
            assertEquals(0, mcp.status, scenario)
            assertEquals("", mcp.err, scenario)
            val check = check(listOf("--from", "$TESTDATA/$scenario"))
            assertEquals(check.out.decodeToString().removeSuffix("\n"), mcp.result(2).text(), scenario)
            assertEquals(JsonPrimitive(false), mcp.result(2)["isError"], scenario)
        }
    }

    @Test
    fun directoryMissingThenThere() {
        val capture = dir.resolve("capture")
        running(listOf("--from", "$capture")).use { mcp ->
            mcp.send(INIT, CALL)
            assertEquals(JsonPrimitive(1), mcp.next()["id"])
            val missing = mcp.next().result()
            assertEquals("ERROR: $capture: no such directory", missing.text())
            assertEquals(JsonPrimitive(true), missing["isError"])
            // Read again at each call.
            Files.createDirectory(capture)
            for (file in listOf("threads-v.txt", "channels.txt", "fds.txt")) {
                Files.copy(Path.of(TESTDATA, "ok-idle", file), capture.resolve(file))
            }
            mcp.send(CALL)
            assertEquals(TEXT_OK, mcp.next().result().text())
            assertEquals(0, mcp.end())
            assertEquals("", mcp.err())
        }
    }

    @Test
    fun samplesOfEachCall() {
        val replay = replay("ok-idle")
        running(listOf("--ssh-command", "$replay", "--samples", "3", "--interval-ms", "7")).use { mcp ->
            mcp.send(INIT, CALL)
            mcp.next()
            assertEquals(TEXT_OK.replace("1 sample", "3 samples"), mcp.next().result().text())
            assertEquals(3, runs())
            mcp.send(CALL)
            assertEquals(TEXT_OK.replace("1 sample", "3 samples"), mcp.next().result().text())
            assertEquals(6, runs())
            assertEquals(0, mcp.end())
        }
        assertEquals(listOf(7L, 7L, 7L, 7L), pauses)
        assertEquals(1, hooks.size)
    }

    @Test
    fun requestsDoNotReachTheTarget() {
        val ssh = fakeSsh()
        val requests = listOf(
            INIT.replace("\"t\"", "\"$MARK\""),
            """{"jsonrpc":"2.0","id":"$MARK","method":"$MARK","params":{"$MARK":"$MARK","_meta":{"$MARK":1}}}""",
            """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"$MARK"}}""",
            """{"jsonrpc":"2.0","id":4,"method":"tools/call",""" +
                """"params":{"name":"ipc_check","arguments":{"$MARK":"/"}}}""",
            """{"jsonrpc":"2.0","id":5,"method":"tools/call","params":{"name":"ipc_check","arguments":{},""" +
                """"_meta":{"progressToken":"$MARK","$MARK":"$MARK"},"task":{"$MARK":1},"$MARK":"$MARK"}}""",
        )
        val cases = listOf(
            listOf("--ssh-command", "$ssh", "--samples", "1"),
            listOf("-p", "2222", "-o", "ConnectTimeout=5", "--timeout", "9", "--no-fds", "qnx-target"),
        )
        for (args in cases) {
            assertEquals(2, check(args, sshProgram = "$ssh").status)
            val expected = argv()
            Files.delete(dir.resolve("args"))
            val mcp = mcp(args, *requests.toTypedArray(), sshProgram = "$ssh")
            assertEquals(0, mcp.status)
            assertEquals(listOf("1", "\"$MARK\"", "3", "4", "5"), mcp.messages.map { it["id"].toString() })
            assertEquals(expected, argv(), "$args")
            assertFalse(MARK in Files.readString(dir.resolve("args")))
            val failed = mcp.result(5).text()
            assertTrue(failed.startsWith("ERROR: ssh exited with status 255"), failed)
        }
    }

    @Test
    fun oneHookAndNoChildAfterIt() {
        assumeTrue(System.getProperty("os.name") == "Linux", "a FIFO tells when the fake command runs")
        val started = fifo(dir.resolve("started"))
        val hold = script(
            dir.resolve("hold"),
            "echo run >> '$dir/runs'",
            "echo \$\$ > '$started'",
            "exec sleep 4242",
        )
        var pid = -1L
        try {
            running(listOf("--ssh-command", "$hold", "--samples", "1")).use { mcp ->
                mcp.send(INIT)
                mcp.next()
                mcp.send(CALL)
                pid = readLine(started).trim().toLong()
                assertTrue(ProcessHandle.of(pid).isPresent)
                assertEquals(1, hooks.size)
                // As the JVM does on a signal: no write starts, and the child is stopped.
                hooks.single()()
                assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the child is still there")
                // Answered no more: a call does not start the fake command.
                mcp.send(CALL, PING)
                assertEquals(0, mcp.end())
                assertEquals(1, runs())
                assertEquals(listOf("1"), mcp.lines.messages().map { it["id"].toString() })
                assertEquals(1, hooks.size)
            }
        } finally {
            if (pid > 0) ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
        }
    }

    @Test
    fun sampleThatTimesOut() {
        // The limit of the check leaves room for the timeout of the sample: the client gets its cause.
        val hold = script(dir.resolve("hold"), "exec sleep 4242")
        running(listOf("--ssh-command", "$hold", "--samples", "1", "--timeout", "5")).use { mcp ->
            mcp.send(INIT, CALL)
            mcp.next()
            val result = mcp.next().result()
            assertEquals("ERROR: hold timed out (--timeout 5)", result.text().lines().first())
            assertEquals(JsonPrimitive(true), result["isError"])
            mcp.send(PING)
            assertEquals(JsonPrimitive(9), mcp.next()["id"])
            assertEquals(0, mcp.end())
            assertEquals("", mcp.err())
        }
    }

    @Test
    fun noChildAfterTheHookBetweenCalls() {
        // No check in progress when the JVM shuts down: its result is in, so the next call finds
        // the place of the check free, and must start no child all the same.
        val replay = replay("ok-idle")
        running(listOf("--ssh-command", "$replay", "--samples", "1")).use { mcp ->
            mcp.send(INIT, CALL)
            mcp.next()
            assertEquals(TEXT_OK, mcp.next().result().text())
            assertEquals(1, runs())
            hooks.single()()
            mcp.send(CALL, PING)
            assertEquals(0, mcp.end())
            assertEquals(1, runs())
            assertEquals(listOf("1", "2"), mcp.lines.messages().map { it["id"].toString() })
        }
    }

    @Test
    fun checkThatDoesNotStop() {
        // A pause between two samples that an interrupt does not end, as a read of a capture on a
        // mount that does not answer. The check has the value of --timeout for each sample: past
        // that its call gets an error, and the server exits once the check has had the value of
        // --timeout more to stop.
        val release = CountDownLatch(1)
        val host = Host(
            sshProgram = NO_SSH,
            pause = { awaitUninterruptibly(release) },
            onShutdown = { hooks += it },
            input = Feed(),
        )
        val replay = replay("ok-idle")
        val args = listOf("--ssh-command", "$replay", "--samples", "2", "--interval-ms", "0", "--timeout", "5")
        Running(args, host).use { mcp ->
            mcp.start()
            try {
                mcp.send(INIT, CALL)
                assertEquals(JsonPrimitive(1), mcp.next()["id"])
                val result = mcp.next().result()
                assertEquals("ERROR: the check did not end within its limit", result.text())
                assertEquals(JsonPrimitive(true), result["isError"])
                assertEquals(2, mcp.status())
                assertEquals("ipcdoctor: the check did not stop when interrupted\n", mcp.err())
                assertEquals(1, runs())
            } finally {
                release.countDown()
            }
        }
    }

    @Test
    fun hookOnceForManyCalls() {
        running(listOf("--from", "$TESTDATA/ok-idle")).use { mcp ->
            mcp.send(INIT)
            mcp.next()
            repeat(3) {
                mcp.send(CALL)
                assertEquals(TEXT_OK, mcp.next().result().text())
            }
            assertEquals(0, mcp.end())
        }
        assertEquals(1, hooks.size)
    }

    @Test
    fun inputThatFails() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("input/output error")
        }
        val result = mcp(listOf("--from", "$TESTDATA/ok-idle"), input = failing)
        assertEquals(2, result.status)
        assertEquals("", result.out.decodeToString())
        assertEquals("ipcdoctor: cannot read standard input\n", result.err)
    }

    @Test
    fun outputThatFails() {
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("no space left on device")
        }
        val err = ByteArrayOutputStream()
        val input = ByteArrayInputStream("$INIT\n$PING\n".toByteArray())
        val args = arrayOf("mcp", "--from", "$TESTDATA/ok-idle")
        val status = bounded {
            PrintStream(failing, true, Charsets.UTF_8).use { o ->
                PrintStream(err, true, Charsets.UTF_8).use { e -> run(args, o, e, host(input)) }
            }
        }
        assertEquals(2, status)
        assertEquals("ipcdoctor: cannot write to standard output\n", err.toString(Charsets.UTF_8))
    }

    @Test
    fun standardErrorThatBlocks() {
        // A client that reads no standard error, in a session of revision 2025-06-18: each line
        // whose id cannot be read gets no answer, only a line on standard error.
        val stalled = Stalled()
        val feed = Feed()
        val lines = Lines()
        // Not closed: a write that waits holds the lock of the stream.
        val err = PrintStream(stalled, true, Charsets.UTF_8)
        val args = arrayOf("mcp", "--ssh-command", "/bin/true", "--timeout", "5")
        val task = FutureTask { PrintStream(lines, true, Charsets.UTF_8).use { o -> run(args, o, err, host(feed)) } }
        thread(isDaemon = true, name = "test-mcp") { task.run() }
        try {
            feed.send(INIT.replace("2025-11-25", "2025-06-18"))
            assertEquals(JsonPrimitive(1), lines.message()["id"])
            repeat(100) { feed.send("not json") }
            feed.send(PING)
            assertEquals(JsonPrimitive(9), lines.message()["id"])
            // Standard error still takes nothing, and the server exits with 0 all the same.
            feed.end()
            assertEquals(0, task.get(WAIT_SECONDS, TimeUnit.SECONDS))
        } finally {
            stalled.release.countDown()
            feed.end()
        }
    }

    @Test
    fun versionOfTheBuild() {
        assertEquals(System.getProperty("ipcd.version"), VERSION)
    }

    // The mcp command on a thread of its own, with [lines] as standard input: the wait for it has a
    // bound.
    private fun mcp(
        args: List<String>,
        vararg lines: String,
        sshProgram: String = NO_SSH,
        input: InputStream? = null,
    ): Served {
        val stdin = input ?: ByteArrayInputStream(lines.joinToString("") { "$it\n" }.toByteArray())
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = bounded {
            PrintStream(out, true, Charsets.UTF_8).use { o ->
                PrintStream(err, true, Charsets.UTF_8).use { e ->
                    run((listOf("mcp") + args).toTypedArray(), o, e, host(stdin, sshProgram))
                }
            }
        }
        return Served(status, out.toByteArray(), err.toString(Charsets.UTF_8))
    }

    private fun check(args: List<String>, sshProgram: String = NO_SSH): Served {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e ->
                run((listOf("check") + args).toTypedArray(), o, e, host(ByteArrayInputStream(EMPTY), sshProgram))
            }
        }
        return Served(status, out.toByteArray(), err.toString(Charsets.UTF_8))
    }

    private fun running(args: List<String>): Running = Running(args, host(Feed(), NO_SSH)).also { it.start() }

    private fun host(input: InputStream, sshProgram: String = NO_SSH): Host =
        Host(sshProgram = sshProgram, pause = { pauses += it }, onShutdown = { hooks += it }, input = input)

    private class Served(val status: Int, val out: ByteArray, val err: String) {
        val messages: List<JsonObject> by lazy { assertWire(out) }

        fun result(id: Int): JsonObject = messages.single { it["id"] == JsonPrimitive(id) }.result()
    }

    // The mcp command on a thread of its own, fed a line at a time. Closing ends its input.
    private class Running(args: List<String>, host: Host) : AutoCloseable {
        private val feed = host.input as Feed
        val lines = Lines()
        private val err = ByteArrayOutputStream()
        private val task = FutureTask {
            val command = (listOf("mcp") + args).toTypedArray()
            PrintStream(lines, true, Charsets.UTF_8).use { o ->
                PrintStream(err, true, Charsets.UTF_8).use { e -> run(command, o, e, host) }
            }
        }

        fun start() = thread(isDaemon = true, name = "test-mcp") { task.run() }

        fun send(vararg lines: String) = lines.forEach(feed::send)

        fun next(): JsonObject = lines.message()

        /** Ends the input, then waits for the exit status. */
        fun end(): Int {
            feed.end()
            return status()
        }

        /** Waits for the exit status. */
        fun status(): Int = task.get(WAIT_SECONDS, TimeUnit.SECONDS)

        fun err(): String = synchronized(err) { err.toString(Charsets.UTF_8) }

        override fun close() = feed.end()
    }

    // The arguments of the last run of the fake ssh, with the nonce left out.
    private fun argv(): List<String> =
        Files.readAllLines(dir.resolve("args")).map { it.replace(Regex("IPCD-[0-9a-f]+"), "IPCD-") }

    // Writes its arguments to the file args, one a line, and fails as ssh does without a connection.
    private fun fakeSsh(): Path = script(
        dir.resolve("ssh"),
        "for a in \"\$@\"; do printf '%s\\n' \"\$a\"; done > '$dir/args'",
        "echo 'ssh: connect to host qnx-target: fake' >&2",
        "exit 255",
    )

    // Prints the capture of [scenario] as the remote command would, with the nonce taken from its
    // only argument, and adds a line to the file runs.
    private fun replay(scenario: String): Path {
        val capture = Path.of(TESTDATA, scenario).toAbsolutePath()
        return script(
            dir.resolve("replay-$scenario"),
            "echo run >> '$dir/runs'",
            "m=\${1%%;*}; m=\${m#m=}",
            "for s in threads channels fds; do",
            "  f=\$s; [ \$s = threads ] && f=threads-v",
            "  echo \"\$m B \$s\"; cat '$capture'/\$f.txt; echo; echo \"\$m E \$s 0\"",
            "done",
            "echo \"\$m DONE\"",
        )
    }

    private fun script(file: Path, vararg lines: String): Path {
        Files.writeString(file, lines.joinToString("\n", "#!/bin/sh\n", "\n"))
        assertTrue(file.toFile().setExecutable(true))
        return file
    }

    private fun fifo(path: Path): Path {
        val mkfifo = ProcessBuilder("mkfifo", "$path").inheritIO().start()
        assertTrue(mkfifo.waitFor(WAIT_SECONDS, TimeUnit.SECONDS) && mkfifo.exitValue() == 0, "mkfifo failed")
        return path
    }

    // The first line written to [fifo]. The read runs on a thread of its own, to bound the wait.
    private fun readLine(fifo: Path): String {
        val read = FutureTask { Files.newBufferedReader(fifo).use { it.readLine() } }
        thread(isDaemon = true, name = "test-fifo") { read.run() }
        return read.get(WAIT_SECONDS, TimeUnit.SECONDS)
    }

    private fun runs(): Int = Files.readAllLines(dir.resolve("runs")).size

    // Waits for [latch] whatever the interrupts, within the bound of a test, then sets the
    // interrupt flag again if there was one.
    private fun awaitUninterruptibly(latch: CountDownLatch) {
        var waited = false
        var interrupted = false
        while (!waited) {
            try {
                latch.await(WAIT_SECONDS, TimeUnit.SECONDS)
                waited = true
            } catch (ignored: InterruptedException) {
                interrupted = true
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
    }

    private companion object {
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val EMPTY = ByteArray(0)
        val SCENARIOS = listOf(
            "baseline-idle", "ok-idle", "slow-chain", "msg-deadlock", "mutex-deadlock", "mixed-deadlock",
            "mutex-deadlock-long-pid", "msg-deadlock-long-pid", "mixed-deadlock-long-pid",
        )
        const val NO_SSH = "/nonexistent/x"
        const val MARK = "MARK7f3a"
        const val TEXT_OK = "OK: no deadlock in 1 sample\nBlocking waits: none"
        const val INIT = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",""" +
            """"capabilities":{},"clientInfo":{"name":"t","version":"0"}}}"""
        const val CALL =
            """{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"ipc_check","arguments":{}}}"""
        const val PING = """{"jsonrpc":"2.0","id":9,"method":"ping"}"""
    }
}

private fun JsonObject.result(): JsonObject = this["result"]?.jsonObject ?: fail("no result: $this")

private fun JsonObject.text(): String = this["content"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
