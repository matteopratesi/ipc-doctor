// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.web.Status
import io.github.matteopratesi.ipcdoctor.web.ViewState
import io.github.matteopratesi.ipcdoctor.web.viewJson
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class WatchCliTest {
    private val pauses = mutableListOf<Long>()
    private val hooks = mutableListOf<() -> Unit>()
    private val states = mutableListOf<ViewState>()
    private val out = ByteArrayOutputStream()
    private val host = Host(sshProgram = "/nonexistent/x", pause = { pauses += it }, onShutdown = { hooks += it })

    @AfterTest
    fun clearTheInterrupt() {
        // The tests interrupt the pause; the flag stays on the thread of the test.
        Thread.interrupted()
    }

    @Test
    fun usageErrors() {
        val cases = mapOf(
            listOf<String>() to "give --replay <dir>, a destination or --ssh-command <executable>",
            listOf("--loop") to "give --replay <dir>, a destination or --ssh-command <executable>",
            listOf("--replay", MSG, "qnx-target") to "give only one of --replay, a destination and --ssh-command",
            listOf("--replay", MSG, "--ssh-command", "/bin/true") to
                "give only one of --replay, a destination and --ssh-command",
            listOf("--ssh-command", "/bin/true", "qnx-target") to
                "give only one of --replay, a destination and --ssh-command",
            List(MAX_DIRS + 1) { listOf("--replay", MSG) }.flatten() to "at most 100 directories with --replay",
            listOf("-p", "2222", "--ssh-command", "/bin/true") to "-p, -i and -o go only with a destination",
            listOf("-i", "/nonexistent/key", "--replay", MSG) to "-p, -i and -o go only with a destination",
            listOf("-o", "ConnectTimeout=5", "--replay", MSG) to "-p, -i and -o go only with a destination",
            listOf("--timeout", "10", "--replay", MSG) to "--timeout and --no-fds do not go with --replay",
            listOf("--no-fds", "--replay", MSG) to "--timeout and --no-fds do not go with --replay",
            listOf("--loop", "qnx-target") to "--loop goes only with --replay",
            listOf("--loop", "--ssh-command", "/bin/true") to "--loop goes only with --replay",
        )
        for ((args, message) in cases) {
            val result = watch(listOf("watch") + args)
            assertEquals(2, result.status, "$args")
            assertEquals("", result.out, "$args")
            assertTrue(result.err.startsWith("Usage: ipcdoctor watch "), result.err)
            assertTrue("Error: $message\n" in result.err, "$args: ${result.err}")
        }
        // Values that Clikt and the converters refuse.
        val values = listOf(
            listOf("--replay", MSG, "--http-port", "80"),
            listOf("--replay", MSG, "--http-port", "1023"),
            listOf("--replay", MSG, "--http-port", "65536"),
            listOf("--replay", MSG, "--http-port", "-1"),
            listOf("--replay", MSG, "--http-port", "x"),
            listOf("--replay", MSG, "--interval-ms", "99"),
            listOf("--replay", MSG, "--interval-ms", "60001"),
            listOf("--replay", MSG, "--confirm-after", "0"),
            listOf("--replay", MSG, "--confirm-after", "101"),
            listOf("--replay", ""),
            listOf("qnx target"),
            listOf("--ssh-command", ""),
            listOf("-p", "0", "qnx-target"),
        )
        for (args in values) {
            val result = watch(listOf("watch") + args)
            assertEquals(2, result.status, "$args")
            assertEquals("", result.out, "$args")
            assertTrue("Error: " in result.err, "$args: ${result.err}")
        }
        assertEquals(emptyList(), hooks)
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun replayDirectoryThatIsMissing() {
        val result = watch("--replay", MSG, "--replay", "/nonexistent/x", "--http-port", "0")
        assertEquals(Result(2, "", "ipcdoctor: /nonexistent/x: no such directory\n"), result)
        assertEquals(emptyList(), hooks)
    }

    @Test
    fun replayDirectoryThatCannotBeRead(@TempDir dir: Path) {
        assumeTrue(System.getProperty("user.name") != "root", "root can read anywhere")
        val closed = Files.createDirectory(dir.resolve("closed"))
        val locked = Files.createDirectory(dir.resolve("locked"))
        copy(MSG, closed)
        copy(MSG, locked)
        Files.setPosixFilePermissions(locked.resolve("threads-v.txt"), emptySet())
        Files.setPosixFilePermissions(closed, emptySet())
        try {
            for (bad in listOf(closed, locked)) {
                // Read once before the port is opened, as a sample reads it: nothing on standard output.
                val args = listOf("watch", "--replay", MSG, "--replay", "$bad", "--http-port", "0")
                val result = watch(args, sampling(1))
                assertEquals(Result(2, "", "ipcdoctor: $bad: cannot read the thread list: permission denied\n"), result)
            }
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(emptyList(), hooks)
    }

    @Test
    fun replayDirectoryWithAThreadListThatCannotBeRead(@TempDir dir: Path) {
        copy(MSG, dir)
        Files.writeString(dir.resolve("threads-v.txt"), "garbage line\n")
        val result = watch(listOf("watch", "--replay", "$dir", "--http-port", "0"), sampling(1))
        val why = "cannot read the thread list: threads-v.txt:1: unexpected header: 'garbage line'"
        assertEquals(Result(2, "", "ipcdoctor: $dir: $why\n"), result)
        assertEquals(emptyList(), hooks)
    }

    @Test
    fun replayDirectoryThatCannotBeReadAfterTheStart(@TempDir dir: Path) {
        assumeTrue(System.getProperty("user.name") != "root", "root can read anywhere")
        val later = Files.createDirectory(dir.resolve("later"))
        copy(MSG, later)
        // Closed after the first sample: the second one fails, and watch goes on.
        val closing = Host(
            sshProgram = "/nonexistent/x",
            pause = { ms ->
                pauses += ms
                states += state()
                if (pauses.size == 1) Files.setPosixFilePermissions(later, emptySet())
                if (pauses.size == 2) throw InterruptedException()
            },
            onShutdown = { hooks += it },
        )
        try {
            val result = watch(listOf("watch", "--replay", "$later", "--http-port", "0"), closing)
            val why = "$later: cannot read the thread list: permission denied"
            assertEquals(Result(2, "${url()}\n", "ipcdoctor: $why\nipcdoctor: interrupted\n"), result)
            assertEquals(listOf(Status.PENDING, Status.ERROR), states.map { it.status })
            assertEquals("NO DATA: $why", states[1].headline)
            assertEquals(listOf("Sample 2", "replay later (1 of 1)", "Graph of sample 1"), states[1].notes.take(3))
        } finally {
            Files.setPosixFilePermissions(later, PosixFilePermissions.fromString("rwx------"))
        }
        assertClosed()
    }

    @Test
    fun portInUse() {
        ServerSocket(0, 0, LOOPBACK).use { taken ->
            val result = watch("--replay", MSG, "--http-port", "${taken.localPort}")
            assertEquals(2, result.status)
            assertEquals("", result.out)
            assertTrue(result.err.startsWith("ipcdoctor: cannot listen on 127.0.0.1:${taken.localPort}: "), result.err)
            assertEquals(1, result.err.lines().count { it.isNotEmpty() }, result.err)
        }
        assertEquals(emptyList(), hooks)
    }

    @Test
    fun replayUntilThePauseIsInterrupted() {
        val result = watch(listOf("watch", "--replay", MSG, "--http-port", "0"), sampling(2))
        assertEquals(Result(2, "${url()}\n", "ipcdoctor: interrupted\n"), result)
        assertTrue(Regex("""http://127\.0\.0\.1:\d+/""").matches(url()), url())
        assertEquals(listOf(Status.PENDING, Status.DEADLOCK), states.map { it.status })
        assertEquals(listOf(1L, 2L), states.map { it.seq })
        assertEquals("replay msg-deadlock (1 of 1)", states[1].notes[1])
        assertEquals("DEADLOCK: 1 cycle, confirmed in 2 samples", states[1].headline)
        assertEquals(listOf(1000L, 1000L), pauses)
        assertClosed()
        assertEquals(1, hooks.size)
        hooks.single()()
    }

    @Test
    fun replaySeveralDirectories() {
        val args = listOf("watch", "--replay", IDLE, "--replay", MSG, "--interval-ms", "100", "--confirm-after", "3")
        assertEquals(2, watch(args + listOf("--http-port", "0"), sampling(4)).status)
        assertEquals(listOf(Status.OK, Status.PENDING, Status.PENDING, Status.DEADLOCK), states.map { it.status })
        val labels = listOf("ok-idle (1 of 2)") + List(3) { "msg-deadlock (2 of 2)" }
        assertEquals(labels.map { "replay $it" }, states.map { it.notes[1] })
        assertEquals(List(4) { 100L }, pauses)
        assertClosed()
    }

    @Test
    fun liveTargetThroughAnExecutable(@TempDir dir: Path) {
        val replay = "${replay(dir, "msg-deadlock")}"
        val result = watch(listOf("watch", "--ssh-command", replay, "--http-port", "0"), sampling(2))
        assertEquals(Result(2, "${url()}\n", "ipcdoctor: interrupted\n"), result)
        assertEquals(listOf(Status.PENDING, Status.DEADLOCK), states.map { it.status })
        assertEquals(listOf("live", "live"), states.map { it.notes[1] })
        assertEquals(2, Files.readAllLines(dir.resolve("runs")).size)
        assertClosed()
    }

    @Test
    fun failedSamples() {
        val result = watch(listOf("watch", "--ssh-command", "/bin/false", "--http-port", "0"), sampling(3))
        // One line for the three failures, then the one of the test.
        val err = "ipcdoctor: false exited with status 1\nipcdoctor: interrupted\n"
        assertEquals(Result(2, "${url()}\n", err), result)
        assertEquals(List(3) { Status.ERROR }, states.map { it.status })
        assertEquals("NO DATA: false exited with status 1", states.last().headline)
        assertTrue(states.all { it.stale })
        assertEquals(listOf("Sample 3", "live"), states.last().notes)
        assertClosed()
    }

    @Test
    fun shutdownDuringAPause(@TempDir dir: Path) {
        // The hook runs in the pause, as the JVM runs it on a signal: no more samples, no more lines.
        val closing = Host(
            sshProgram = "/nonexistent/x",
            pause = { hooks.forEach { it() } },
            onShutdown = { hooks += it },
        )
        val replay = "${replay(dir, "msg-deadlock")}"
        val result = watch(listOf("watch", "--ssh-command", replay, "--http-port", "0"), closing)
        assertEquals(Result(2, "${url()}\n", ""), result)
        assertEquals(1, hooks.size)
        assertEquals(1, Files.readAllLines(dir.resolve("runs")).size)
        assertClosed()
    }

    @Test
    fun help() {
        val result = watch("--help")
        assertEquals(0, result.status)
        assertEquals("", result.err)
        val texts = listOf("--http-port=<n>", "-p <port>", "--replay=<dir>", "--loop", "--confirm-after=<n>") +
            "Seconds allowed for one sample, 5 to 600. Default 30"
        for (text in texts) {
            assertTrue(text in result.out, text)
        }
    }

    @Test
    fun standardOutputThatFails() {
        val err = ByteArrayOutputStream()
        val args = arrayOf("watch", "--replay", MSG, "--http-port", "0")
        val status = PrintStream(Failing(), true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args, o, e, Host(onShutdown = { hooks += it })) }
        }
        assertEquals(2, status)
        assertEquals("ipcdoctor: cannot write to standard output\n", err.toString(Charsets.UTF_8))
        assertEquals(emptyList(), hooks)
    }

    // A host whose pause reads the state from the page, and is interrupted after [samples] samples.
    private fun sampling(samples: Int) = Host(
        sshProgram = "/nonexistent/x",
        pause = { ms ->
            pauses += ms
            states += state()
            if (pauses.size == samples) throw InterruptedException()
        },
        onShutdown = { hooks += it },
    )

    private fun url(): String = out.toString(Charsets.UTF_8).trim()

    // The timeout of an HttpRequest ends with the headers, and close() of a client waits with no limit
    // for the requests still going: here the answer and the end of the client have a limit.
    private fun state(): ViewState {
        val client = HttpClient.newHttpClient()
        val response = try {
            val request = HttpRequest.newBuilder(URI(url() + "api/state")).build()
            val answer = client.sendAsync(request, HttpResponse.BodyHandlers.ofString())
            try {
                answer.get(REQUEST_SECONDS, TimeUnit.SECONDS)
            } finally {
                answer.cancel(true)
            }
        } finally {
            client.shutdownNow()
            client.awaitTermination(Duration.ofSeconds(REQUEST_SECONDS))
        }
        assertTrue(client.isTerminated, "the HTTP client did not end")
        assertEquals(200, response.statusCode())
        return viewJson.decodeFromString(ViewState.serializer(), response.body())
    }

    // The page is gone once the command returns.
    private fun assertClosed() {
        val port = URI(url()).port
        assertFailsWith<ConnectException> { Socket(LOOPBACK, port).close() }
    }

    private fun watch(vararg args: String): Result = watch(listOf("watch") + args)

    private fun watch(args: List<String>, host: Host = this.host): Result {
        val err = ByteArrayOutputStream()
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args.toTypedArray(), o, e, host) }
        }
        return Result(status, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun copy(from: String, to: Path) {
        val files = Files.list(Path.of(from)).use { it.toList() }
        for (file in files.filter { "${it.fileName}".endsWith(".txt") }) Files.copy(file, to.resolve(file.fileName))
    }

    // Prints the capture of [scenario] as the remote command would, with the nonce taken from its
    // only argument, and adds a line to the file runs.
    private fun replay(dir: Path, scenario: String): Path {
        val capture = Path.of(TESTDATA, scenario).toAbsolutePath()
        val script = dir.resolve("replay-$scenario")
        val lines = listOf(
            "echo run >> '$dir/runs'",
            "m=\${1%%;*}; m=\${m#m=}",
            "for s in threads channels fds; do",
            "  f=\$s; [ \$s = threads ] && f=threads-v",
            "  echo \"\$m B \$s\"; cat '$capture'/\$f.txt; echo; echo \"\$m E \$s 0\"",
            "done",
            "echo \"\$m DONE\"",
        )
        Files.writeString(script, lines.joinToString("\n", "#!/bin/sh\n", "\n"))
        assertTrue(script.toFile().setExecutable(true))
        return script
    }

    private data class Result(val status: Int, val out: String, val err: String)

    private class Failing : OutputStream() {
        override fun write(b: Int): Unit = throw IOException("no space left on device")
    }

    private companion object {
        const val MAX_DIRS = 100
        const val REQUEST_SECONDS = 10L
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val MSG = "$TESTDATA/msg-deadlock"
        val IDLE = "$TESTDATA/ok-idle"
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
