// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Runs [argv] followed by the remote command as a child process, without a shell: the remote
 * command is one argument. Standard input is closed at once; standard output and standard error
 * are read by two daemon threads within their limits. On timeout, on output over the limit and
 * on [close], the child and the descendants it still has get SIGTERM, then SIGKILL; no wait is
 * unbounded. An interrupt ends the run as a timeout, but does not cut those waits short: the
 * interrupt flag is set again once the child is stopped.
 *
 * A process left in the background by the child, or by a descendant, that already exited is no
 * longer a descendant and is not stopped. If it keeps a pipe open, the run still returns, and its
 * reader thread stays.
 */
class ProcessTransport(private val argv: List<String>) : Transport {
    // The name after the last '/', or the whole path if nothing comes after it.
    override val program: String = argv.firstOrNull().orEmpty().let { path ->
        path.substringAfterLast('/').ifEmpty { path }
    }

    private val lock = ReentrantLock()
    private var current: Process? = null
    private var closed = false

    init {
        require(argv.isNotEmpty()) { "no program" }
    }

    override fun run(remoteCommand: String, limits: Limits): TransportResult {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(limits.timeoutSeconds.toLong())
        return when (val start = start(argv + remoteCommand)) {
            is Start.Failed -> TransportResult.NotStarted(start.reason)
            Start.Closed -> TransportResult.TimedOut("")
            is Start.Running -> try {
                val result = Child(start.process, limits, deadline).result()
                if (lock.withLock { closed }) TransportResult.TimedOut(result.stderr) else result
            } finally {
                // A child that exited has no descendants left to stop.
                if (start.process.isAlive) Stop.process(start.process)
                lock.withLock { current = null }
            }
        }
    }

    override fun close() {
        lock.withLock {
            closed = true
            current
        }?.let(Stop::process)
    }

    private fun start(command: List<String>): Start = lock.withLock {
        if (closed) {
            Start.Closed
        } else {
            try {
                Start.Running(ProcessBuilder(command).start().also { current = it })
            } catch (e: IOException) {
                Start.Failed(startFailure(e.cause?.message ?: e.message ?: "cannot run"))
            }
        }
    }

    private sealed interface Start {
        data class Running(val process: Process) : Start

        data class Failed(val reason: String) : Start

        data object Closed : Start
    }
}

/**
 * The text of the error number in the message of a failed start, which JDKs write as
 * "error=2, No such file or directory" or "Exec failed, error: 2 (No such file or directory)".
 * Any other message whole. Spaces around it are left out.
 */
internal fun startFailure(message: String): String {
    val text = message.trim()
    return when {
        text.startsWith("error=") -> text.substringAfter(", ")
        ", error: " in text && text.endsWith(")") -> text.substringAfter(" (").removeSuffix(")")
        else -> text
    }
}

/** One run of a child: its two readers and the wait for its end, all before [deadline], from System.nanoTime. */
private class Child(private val process: Process, limits: Limits, private val deadline: Long) {
    private val stdout = Drain(process.inputStream, limits.maxStdoutBytes, stopWhenFull = true)
    private val stderr = Drain(process.errorStream, limits.maxStderrBytes, stopWhenFull = false)

    fun result(): TransportResult {
        stdout.start("stdout")
        stderr.start("stderr")
        try {
            process.outputStream.close()
        } catch (ignored: IOException) {
            // The child has already gone: the readers see it.
        }
        val end = try {
            end()
        } catch (ignored: InterruptedException) {
            End.INTERRUPTED
        }
        if (end != End.EXITED) {
            Stop.process(process)
            Stop.await(stdout.done, Stop.READER_WAIT_NANOS)
        }
        Stop.await(stderr.done, Stop.READER_WAIT_NANOS)
        // Once the child is stopped and its output read.
        if (end == End.INTERRUPTED) Thread.currentThread().interrupt()
        return when (end) {
            End.EXITED -> TransportResult.Exited(process.exitValue(), stdout.text(), stderr.text())
            End.TOO_LARGE -> TransportResult.TooLarge(stderr.text())
            End.TIMED_OUT, End.INTERRUPTED -> TransportResult.TimedOut(stderr.text())
        }
    }

    // Exited means: standard output at its end and the child exited, both in time.
    private fun end(): End {
        val read = stdout.done.await(remaining(), TimeUnit.NANOSECONDS)
        return when {
            stdout.overflow -> End.TOO_LARGE
            read && process.waitFor(remaining(), TimeUnit.NANOSECONDS) -> End.EXITED
            else -> End.TIMED_OUT
        }
    }

    private fun remaining(): Long = maxOf(0, deadline - System.nanoTime())

    private enum class End { EXITED, TOO_LARGE, TIMED_OUT, INTERRUPTED }
}

/**
 * Reads [input] to its end and keeps the first [max] bytes. With [stopWhenFull], it stops at the
 * first byte over [max] and sets [overflow]; otherwise it reads on and drops the rest. Never
 * throws: a read error is the end of the stream.
 */
private class Drain(private val input: InputStream, private val max: Int, private val stopWhenFull: Boolean) {
    private val kept = ByteArrayOutputStream()
    val done = CountDownLatch(1)

    @Volatile
    var overflow = false
        private set

    fun start(name: String) {
        val thread = Thread(::read, "ipcdoctor-$name")
        thread.isDaemon = true
        thread.start()
    }

    fun text(): String = synchronized(kept) { kept.toString(Charsets.ISO_8859_1) }

    private fun read() {
        try {
            input.use { stream ->
                val chunk = ByteArray(CHUNK)
                var reading = true
                while (reading) {
                    val count = stream.read(chunk)
                    reading = count >= 0 && (keep(chunk, count) || !stopWhenFull)
                }
            }
        } catch (ignored: IOException) {
            // The pipe was closed: the child is gone.
        } finally {
            done.countDown()
        }
    }

    // Keeps what fits; false if a byte did not.
    private fun keep(chunk: ByteArray, count: Int): Boolean = synchronized(kept) {
        val room = max - kept.size()
        kept.write(chunk, 0, minOf(count, room))
        if (count > room) overflow = true
        count <= room
    }

    private companion object {
        const val CHUNK = 8192
    }
}

/**
 * Stops a child and the descendants it still has, and waits for them within a bound. An interrupt
 * does not cut a wait short: the interrupt flag is set again at its end.
 */
internal object Stop {
    val READER_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(2)
    private val TERM_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(2)
    private val KILL_WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(2)

    /** SIGTERM to the child and the descendants it still has, then SIGKILL to those alive. Never throws. */
    fun process(process: Process) {
        // Once the child has exited and been reaped, its pid may belong to another process: the descendants
        // listed by pid would be those of that process.
        if (!process.isAlive) return
        // Listed while the child is alive: once it is gone, its children are no longer its descendants.
        val handles = process.descendants().toList() + process.toHandle()
        for (handle in handles) handle.destroy()
        if (!exited(handles, TERM_WAIT_NANOS)) {
            for (handle in handles) if (handle.isAlive) handle.destroyForcibly()
            exited(handles, KILL_WAIT_NANOS)
        }
    }

    /** False if [latch] did not reach zero in [nanos]. */
    fun await(latch: CountDownLatch, nanos: Long): Boolean = whole(nanos) { latch.await(it, TimeUnit.NANOSECONDS) }

    private fun exited(handles: List<ProcessHandle>, nanos: Long): Boolean {
        val deadline = System.nanoTime() + nanos
        return handles.all { exited(it, deadline - System.nanoTime()) }
    }

    private fun exited(handle: ProcessHandle, nanos: Long): Boolean = whole(nanos) { left ->
        try {
            handle.onExit().get(left, TimeUnit.NANOSECONDS)
            true
        } catch (ignored: TimeoutException) {
            false
        } catch (ignored: ExecutionException) {
            !handle.isAlive
        }
    }

    // [wait] with what is left of [nanos], again after each interrupt until the deadline.
    private fun whole(nanos: Long, wait: (Long) -> Boolean): Boolean {
        val deadline = System.nanoTime() + nanos
        var interrupted = false
        var result = false
        var waiting = true
        while (waiting) {
            val left = deadline - System.nanoTime()
            try {
                result = wait(maxOf(0, left))
                waiting = false
            } catch (ignored: InterruptedException) {
                interrupted = true
                waiting = left > 0
            }
        }
        if (interrupted) Thread.currentThread().interrupt()
        return result
    }
}
