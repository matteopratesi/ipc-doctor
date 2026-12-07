// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import org.junit.jupiter.api.io.TempDir
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Runs /bin/sh scripts written in the temporary directory, which is in the build directory. */
class ProcessTransportTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun outputAndStatus() {
        val ok = script("ok", "printf 'out\\n'; printf 'err\\n' >&2")
        assertEquals(TransportResult.Exited(0, "out\n", "err\n"), ProcessTransport(listOf("$ok")).run("x", LIMITS))
        val three = script("three", "echo partial; exit 3")
        assertEquals(TransportResult.Exited(3, "partial\n", ""), ProcessTransport(listOf("$three")).run("x", LIMITS))
        assertEquals("three", ProcessTransport(listOf("$three")).program)
    }

    @Test
    fun childThatHasExited() {
        // Its pid may have gone to another process: nothing is listed or stopped by pid.
        val exited = object : Process() {
            override fun isAlive() = false
            override fun descendants() = throw AssertionError("descendants listed")
            override fun toHandle() = throw AssertionError("handle taken")
            override fun getOutputStream() = OutputStream.nullOutputStream()
            override fun getInputStream() = InputStream.nullInputStream()
            override fun getErrorStream() = InputStream.nullInputStream()
            override fun waitFor() = 0
            override fun exitValue() = 0
            override fun destroy() = throw AssertionError("destroyed")
        }
        Stop.process(exited)
    }

    @Test
    fun programName() {
        assertEquals("ssh", ProcessTransport(listOf("ssh")).program)
        assertEquals("x", ProcessTransport(listOf("/nonexistent/x")).program)
        assertEquals("/nonexistent/x/", ProcessTransport(listOf("/nonexistent/x/")).program)
        assertEquals("/", ProcessTransport(listOf("/")).program)
    }

    @Test
    fun programThatCannotStart() {
        val plain = Files.writeString(dir.resolve("plain"), "#!/bin/sh\necho no\n")
        for (program in listOf("/nonexistent/x", "$plain", "$dir")) {
            val result = ProcessTransport(listOf(program)).run("x", LIMITS)
            assertTrue(result is TransportResult.NotStarted, "$program: $result")
            // The text of the error, in the language of the machine.
            assertTrue(result.reason.isNotEmpty())
            assertTrue(result.reason.none { it.isDigit() }, result.reason)
        }
    }

    @Test
    fun reasonOfAFailedStart() {
        val reasons = mapOf(
            "error=2, No such file or directory" to "No such file or directory",
            "Exec failed, error: 13 (Permission denied) " to "Permission denied",
            "Exec failed, error: 2 (No such file (or directory))" to "No such file (or directory)",
            "posix_spawn failed" to "posix_spawn failed",
        )
        for ((message, reason) in reasons) assertEquals(reason, startFailure(message))
    }

    @Test
    fun argumentsArriveWhole() {
        val args = script("args", "printf '%s' \"$#\" > \"$dir/count\"; printf '%s' \"$1\" > \"$dir/arg\"")
        for (argument in listOf("a b", "it's \"quoted\"", "\$(id)", "a; touch $dir/owned", "one\ntwo", "")) {
            assertEquals(TransportResult.Exited(0, "", ""), ProcessTransport(listOf("$args")).run(argument, LIMITS))
            assertEquals("1", Files.readString(dir.resolve("count")))
            assertEquals(argument, Files.readString(dir.resolve("arg")))
        }
        assertTrue(Files.notExists(dir.resolve("owned")))
    }

    @Test
    fun standardInputIsClosed() {
        val cat = script("cat", "cat; echo done")
        assertEquals(TransportResult.Exited(0, "done\n", ""), ProcessTransport(listOf("$cat")).run("x", LIMITS))
    }

    @Test
    fun largeStandardErrorBeforeStandardOutput() {
        val noisy = script("noisy", "head -c 1048576 /dev/zero | tr '\\0' e >&2; echo line")
        val result = ProcessTransport(listOf("$noisy")).run("x", LIMITS)
        assertEquals(TransportResult.Exited(0, "line\n", "e".repeat(LIMITS.maxStderrBytes)), result)
    }

    @Test
    fun outputOverTheLimit() {
        val yes = script("yes", "echo \$\$ > \"$dir/pid\"; exec yes")
        val result = ProcessTransport(listOf("$yes")).run("x", LIMITS)
        assertEquals(TransportResult.TooLarge(""), result)
        assertGone(pid("pid"))
    }

    @Test
    fun childThatDoesNotEnd() {
        val sleeping = script("sleeping", "echo \$\$ > \"$dir/pid\"; sleep 60")
        assertEquals(TransportResult.TimedOut(""), ProcessTransport(listOf("$sleeping")).run("x", LIMITS))
        assertGone(pid("pid"))
        val stubborn = script("stubborn", "echo \$\$ > \"$dir/pid\"; trap '' TERM; echo waiting >&2; sleep 60")
        assertEquals(TransportResult.TimedOut("waiting\n"), ProcessTransport(listOf("$stubborn")).run("x", LIMITS))
        assertGone(pid("pid"))
    }

    @Test
    fun descendantIsStopped() {
        val parent = script("parent", "echo \$\$ > \"$dir/pid\"; sleep 60 & echo \$! > \"$dir/child\"; wait")
        assertEquals(TransportResult.TimedOut(""), ProcessTransport(listOf("$parent")).run("x", LIMITS))
        assertGone(pid("pid"))
        assertGone(pid("child"))
    }

    @Test
    fun descendantThatKeepsTheOutputOpen() {
        val parent = script("orphan", "sleep 60 & echo \$! > \"$dir/child\"; exit 0")
        val child = dir.resolve("child")
        try {
            val result = ProcessTransport(listOf("$parent")).run("x", LIMITS)
            // If the parent exits while no read is in progress, the JDK closes the pipe: the run then
            // ends at once, otherwise at the limit. Which one comes first is a race.
            val ends = listOf(TransportResult.Exited(0, "", ""), TransportResult.TimedOut(""))
            assertTrue(result in ends, "$result")
        } finally {
            // The transport does not stop the orphan.
            val orphan = if (waitFor(child)) Files.readString(child).trim().toLongOrNull() else null
            orphan?.let { ProcessHandle.of(it) }?.ifPresent { it.destroyForcibly() }
        }
        assertGone(pid("child"))
    }

    @Test
    fun closeFromAnotherThread() {
        val sleeping = script("sleeping", "echo \$\$ > \"$dir/pid\"; sleep 60")
        val transport = ProcessTransport(listOf("$sleeping"))
        val closed = CountDownLatch(1)
        val closer = thread {
            if (waitFor(dir.resolve("pid"))) transport.close()
            closed.countDown()
        }
        assertEquals(TransportResult.TimedOut(""), transport.run("x", Limits(SLOW, MAX_STDOUT, MAX_STDERR)))
        assertTrue(closed.await(WAIT_SECONDS, TimeUnit.SECONDS))
        closer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        assertGone(pid("pid"))
        // Closed for good.
        assertEquals(TransportResult.TimedOut(""), transport.run("x", LIMITS))
    }

    @Test
    fun interruptDoesNotCutTheStopShort() {
        // On SIGTERM the child waits for the file go, then exits: only a whole wait sees it end.
        val trap = "echo > \"$dir/term\"; while [ ! -e \"$dir/go\" ]; do sleep 0.1; done; " +
            "echo > \"$dir/done\"; exit 0"
        val child = script("child", "trap '$trap' TERM; echo \$\$ > \"$dir/pid\"; while :; do sleep 0.1; done")
        val runner = Thread.currentThread()
        val interrupter = thread {
            // During the run, then during the wait after SIGTERM.
            if (waitFor(dir.resolve("pid"))) runner.interrupt()
            if (waitFor(dir.resolve("term"))) runner.interrupt()
            Files.writeString(dir.resolve("go"), "")
        }
        val result = ProcessTransport(listOf("$child")).run("x", Limits(LONG, MAX_STDOUT, MAX_STDERR))
        val interrupted = Thread.interrupted()
        val pid = Files.readString(dir.resolve("pid")).trim().toLong()
        // Checked at once: the child is stopped and reaped before the run returns.
        val gone = ProcessHandle.of(pid).isEmpty
        try {
            interrupter.join(TimeUnit.SECONDS.toMillis(2 * WAIT_SECONDS))
        } finally {
            Thread.interrupted()
        }
        assertTrue(interrupted)
        // The shell may print that its sleep was terminated.
        assertTrue(result is TransportResult.TimedOut, "$result")
        assertTrue(Files.exists(dir.resolve("done")))
        assertTrue(gone, "process $pid is still there")
    }

    @Test
    fun noProcessIsLeft() {
        val quick = script("quick", "echo \$\$ >> \"$dir/pids\"; echo \$1")
        val transport = ProcessTransport(listOf("$quick"))
        repeat(20) { assertEquals(TransportResult.Exited(0, "$it\n", ""), transport.run("$it", LIMITS)) }
        val pids = Files.readAllLines(dir.resolve("pids")).map { it.trim().toLong() }
        assertEquals(20, pids.toSet().size)
        for (pid in pids) assertGone(pid)
    }

    private fun script(name: String, body: String): Path {
        val file = Files.writeString(dir.resolve(name), "#!/bin/sh\n$body\n")
        assertTrue(file.toFile().setExecutable(true))
        return file
    }

    private fun pid(name: String): Long {
        assertTrue(waitFor(dir.resolve(name)), "no $name file")
        return Files.readString(dir.resolve(name)).trim().toLong()
    }

    // True once the file has a line. Polls within a bound.
    private fun waitFor(file: Path): Boolean = poll { Files.exists(file) && Files.readString(file).endsWith("\n") }

    private fun assertGone(pid: Long) {
        assertTrue(poll { ProcessHandle.of(pid).map { !it.isAlive }.orElse(true) }, "process $pid is still alive")
    }

    private fun poll(condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        var met = condition()
        while (!met && System.nanoTime() < deadline) {
            Thread.sleep(POLL_MILLIS)
            met = condition()
        }
        return met
    }

    private companion object {
        const val MAX_STDOUT = 65536
        const val MAX_STDERR = 8192
        const val SLOW = 2
        const val LONG = 30
        const val WAIT_SECONDS = 10L
        const val POLL_MILLIS = 20L
        val LIMITS = Limits(1, MAX_STDOUT, MAX_STDERR)
    }
}
