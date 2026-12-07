// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.UsageError
import com.github.ajalt.clikt.output.HelpFormatter
import com.github.ajalt.clikt.parameters.arguments.argument
import com.github.ajalt.clikt.parameters.arguments.convert
import com.github.ajalt.clikt.parameters.arguments.optional
import com.github.ajalt.clikt.parameters.groups.provideDelegate
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import io.github.matteopratesi.ipcdoctor.cli.CheckSource.DEFAULT_INTERVAL_MS
import io.github.matteopratesi.ipcdoctor.cli.CheckSource.DEFAULT_SAMPLES
import io.github.matteopratesi.ipcdoctor.cli.CheckSource.MAX_DIRS
import io.github.matteopratesi.ipcdoctor.cli.CheckSource.MAX_INTERVAL_MS
import io.github.matteopratesi.ipcdoctor.cli.CheckSource.MAX_SAMPLES
import io.github.matteopratesi.ipcdoctor.collect.CaptureDirSource
import io.github.matteopratesi.ipcdoctor.collect.SshCommand
import io.github.matteopratesi.ipcdoctor.collect.Transport
import io.github.matteopratesi.ipcdoctor.collect.runCheck
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.mcp.Ended
import io.github.matteopratesi.ipcdoctor.mcp.McpServer
import io.github.matteopratesi.ipcdoctor.mcp.ServerInfo
import io.github.matteopratesi.ipcdoctor.mcp.Waits
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * `ipcdoctor mcp`: serves the check to a Model Context Protocol client on standard input and
 * output. The source and the options are those of check, fixed on the command line: a call of
 * the tool runs the check on them, and nothing in a request reaches a path, the command line of
 * ssh or the command for the target. Standard output carries only the messages of the protocol.
 * Never exits with 1: a deadlock found is in the result of a call.
 */
internal class McpCommand(private val out: PrintStream, private val host: Host) : CoreCliktCommand(name = "mcp") {
    private val destination: String? by argument(
        "destination",
        help = "Target for ssh, as [user@]host",
    ).convert { value -> SshCommand.destinationProblem(value)?.let { fail(it) } ?: value }.optional()

    private val from: List<Path> by option(
        "--from",
        metavar = "<dir>",
        help = "Capture directory, one per sample, at most $MAX_DIRS. A cycle must be in all of them",
    ).path().multiple()

    private val transport by TransportOptions()

    private val samples: Int? by option(
        "--samples",
        metavar = "<n>",
        help = "Samples to take from the target. A cycle must be in all of them. Default $DEFAULT_SAMPLES",
    ).int().restrictTo(1, MAX_SAMPLES)

    private val intervalMs: Int? by option(
        "--interval-ms",
        metavar = "<n>",
        help = "Milliseconds between two samples. Default $DEFAULT_INTERVAL_MS",
    ).int().restrictTo(0, MAX_INTERVAL_MS)

    private val sampleCount: Int get() = samples ?: DEFAULT_SAMPLES

    private val interval: Long get() = (intervalMs ?: DEFAULT_INTERVAL_MS).toLong()

    override fun help(context: Context): String =
        "Serves the check to a Model Context Protocol client on standard input and output."

    override fun allHelpParams(): List<HelpFormatter.ParameterHelp> = spacedShortOptions(super.allHelpParams())

    override fun run() {
        // With the context of this command, the usage printed is that of mcp.
        CheckSource.problem(from.size, destination != null, transport, samples != null || intervalMs != null)
            ?.let { throw UsageError(it).apply { context = currentContext } }
        val gate = ShutdownGate()
        val live = Live()
        // A single hook for every call: once the JVM shuts down, no write starts, then the child in
        // progress is stopped, and no other starts.
        host.onShutdown {
            gate.close()
            live.close()
        }
        val info = ServerInfo(PROGRAM, TITLE, VERSION)
        // A message waits for standard output as long as a sample waits for the target, and so do
        // the lines for standard error at the exit, and a check interrupted past its limit.
        val limit = TimeUnit.SECONDS.toNanos(transport.timeoutSeconds().toLong())
        val diagnostics = Diagnostics(limit) { line -> echo(line, err = true) }
        val waits = Waits(output = limit, check = checkNanos(limit), stop = limit)
        val server = McpServer(host.input, Checked(out, gate), { check(live) }, info, waits) { line ->
            diagnostics.line("$PROGRAM: $line")
        }
        val ended = server.serve()
        val reason = when (ended) {
            Ended.INPUT_CLOSED -> null
            Ended.INPUT_FAILED -> "cannot read standard input"
            Ended.OUTPUT_FAILED -> "cannot write to standard output"
            // The check in progress is interrupted, which stops its child.
            Ended.OUTPUT_BLOCKED -> "standard output blocked"
            Ended.CHECK_STUCK -> "the check did not stop when interrupted"
        }
        reason?.let { diagnostics.line("$PROGRAM: $it") }
        diagnostics.close()
        throw when (ended) {
            Ended.INPUT_CLOSED -> ProgramResult(EXIT_OK)
            Ended.INPUT_FAILED, Ended.CHECK_STUCK -> ProgramResult(EXIT_ERROR)
            Ended.OUTPUT_FAILED, Ended.OUTPUT_BLOCKED -> OutputLost()
        }
    }

    // What check does with the same options: the captures read again, or a new transport, closed
    // at the end. Takes no value of a request.
    private fun check(live: Live): Report {
        if (from.isNotEmpty()) return runCheck(CaptureDirSource(from), from.size, 0) {}
        val target = transport.transport(host.sshProgram, destination)
        try {
            // Once the JVM shuts down, a closed transport starts no child.
            if (!live.open(target)) target.close()
            return runCheck(transport.collector(target), sampleCount, interval, host.pause)
        } finally {
            live.close(target)
            target.close()
        }
    }

    // The longest a check runs: [timeout] for each sample, or each directory of --from, and the
    // pauses between the samples. With a target, a margin more: the timeout of a sample starts later
    // than the limit of the check, and its child is stopped after that timeout. Without the margin a
    // sample that timed out lost its cause to the limit of the check.
    private fun checkNanos(timeout: Long): Long {
        if (from.isNotEmpty()) return from.size * timeout
        return sampleCount * timeout + (sampleCount - 1) * TimeUnit.MILLISECONDS.toNanos(interval) + STOP_MARGIN_NANOS
    }

    private companion object {
        const val TITLE = "IPC Doctor"

        // Longer than the waits of ProcessTransport to stop a child, which are private: SIGTERM,
        // SIGKILL and the two readers.
        val STOP_MARGIN_NANOS: Long = TimeUnit.SECONDS.toNanos(10)
    }
}

/** The transport of the check in progress, for the shutdown hook. */
private class Live {
    private var closed = false
    private var current: Transport? = null

    /** False once the JVM shuts down: [target] is then not to start anything. */
    @Synchronized
    fun open(target: Transport): Boolean {
        if (!closed) current = target
        return !closed
    }

    @Synchronized
    fun close(target: Transport) {
        if (current === target) current = null
    }

    /** From the shutdown hook: closes the transport in progress, and any later one. */
    fun close() {
        synchronized(this) {
            closed = true
            current
        }?.close()
    }
}

/**
 * The lines for standard error, written by a thread of their own: a client that reads no
 * standard error cannot hold the thread that serves, nor the exit for longer than [waitNanos].
 * They are only diagnostics: once [QUEUE] lines wait, a new one drops the oldest.
 */
private class Diagnostics(private val waitNanos: Long, private val write: (String) -> Unit) {
    // A single thread, which writes the lines in their order. A write to standard error cannot be
    // stopped: the JVM does not wait for this thread.
    private val writer = ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.NANOSECONDS,
        ArrayBlockingQueue(QUEUE),
        { task -> Thread(task, "mcp-stderr").apply { isDaemon = true } },
        ThreadPoolExecutor.DiscardOldestPolicy(),
    )

    fun line(text: String) = writer.execute { write(text) }

    /** Waits within [waitNanos] for the lines to be written. Called once, after the last line. */
    fun close() {
        writer.shutdown()
        writer.awaitTermination(waitNanos, TimeUnit.NANOSECONDS)
    }

    private companion object {
        const val QUEUE = 8
    }
}

/**
 * Standard output for the server: each write reaches [out] whole, unless the JVM is shutting
 * down. Throws an IOException once [out] has failed: a PrintStream does not.
 */
private class Checked(private val out: PrintStream, private val gate: ShutdownGate) : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        gate.write { out.write(b, off, len) }
        failed()
    }

    override fun flush() {
        gate.write { out.flush() }
        failed()
    }

    // checkError also flushes.
    private fun failed() {
        if (out.checkError()) throw IOException("cannot write to standard output")
    }
}
