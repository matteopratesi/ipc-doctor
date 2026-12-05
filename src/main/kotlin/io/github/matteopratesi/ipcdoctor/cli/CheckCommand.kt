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
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.default
import com.github.ajalt.clikt.parameters.options.NullableOption
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.types.choice
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import io.github.matteopratesi.ipcdoctor.collect.CaptureDirSource
import io.github.matteopratesi.ipcdoctor.collect.Sample
import io.github.matteopratesi.ipcdoctor.collect.SampleSource
import io.github.matteopratesi.ipcdoctor.collect.SshCommand
import io.github.matteopratesi.ipcdoctor.collect.runCheck
import io.github.matteopratesi.ipcdoctor.graph.Explainer
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import io.github.matteopratesi.ipcdoctor.graph.reportJson
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.encodeToStream
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * `ipcdoctor check`: looks for deadlocks on a live target or in saved captures. Prints only to
 * [out] and through echo.
 */
internal class CheckCommand(private val out: PrintStream, private val host: Host) : CoreCliktCommand(name = "check") {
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

    private val format: String by option("--format", help = "Output format").choice(TEXT, JSON).default(TEXT)

    private val reportFile: Path? by option(
        "--report",
        metavar = "<file>",
        help = "Also write the JSON report to this file, in an existing directory",
    ).path()

    // Samples read, for a check that runs out of memory before its report.
    private var samplesRead = 0

    override fun help(context: Context): String =
        "Looks for deadlocks on a target over ssh, through an executable, or in saved captures."

    // Clikt shows a short option with its value as "-p=<port>", which passes "=<port>" as the
    // value. The help shows "-p <port>" instead.
    override fun allHelpParams(): List<HelpFormatter.ParameterHelp> = super.allHelpParams().map { param ->
        val name = (param as? HelpFormatter.ParameterHelp.Option)?.names?.singleOrNull()
        if (param is HelpFormatter.ParameterHelp.Option && param.metavar != null && name?.length == 2) {
            param.copy(names = setOf("$name ${param.metavar}"), metavar = null)
        } else {
            param
        }
    }

    override fun run() {
        // With the context of this command, the usage printed is that of check.
        usageProblem()?.let { throw UsageError(it).apply { context = currentContext } }
        val gate = ShutdownGate()
        val status = try {
            val report = if (from.isEmpty()) {
                live(gate)
            } else {
                host.onShutdown(gate::close)
                runCheck(counted(CaptureDirSource(from)), from.size, 0) {}
            }
            gate.write { output(report, gate) } ?: EXIT_ERROR
        } catch (ignored: OutOfMemoryError) {
            // The stack is unwound: what the check held can be collected.
            outOfMemory(gate)
        }
        throw ProgramResult(status)
    }

    // Once the JVM shuts down, nothing more is written, then the child in progress is stopped.
    private fun live(gate: ShutdownGate): Report = transport.transport(host.sshProgram, destination).use { target ->
        host.onShutdown {
            gate.close()
            target.close()
        }
        val interval = (intervalMs ?: DEFAULT_INTERVAL_MS).toLong()
        runCheck(counted(transport.collector(target)), samples ?: DEFAULT_SAMPLES, interval, host.pause)
    }

    private fun counted(source: SampleSource) = SampleSource { seq ->
        source.sample(seq).also { if (it is Sample.Taken) samplesRead++ }
    }

    // Only the line on standard error, and the report file says so, if it was asked for and can be
    // written. Standard output is left as it is.
    private fun outOfMemory(gate: ShutdownGate): Int {
        echo("$PROGRAM: $OUT_OF_MEMORY", err = true)
        val report = Report(
            verdict = Verdict.ERROR,
            samples = samplesRead,
            confirmAfter = if (from.isEmpty()) samples ?: DEFAULT_SAMPLES else from.size,
            error = OUT_OF_MEMORY,
        )
        try {
            reportFile?.let { file -> gate.write { ReportFile.write(file, gate) { json(it, report) } } }
        } catch (ignored: OutOfMemoryError) {
            // The report file is left as it was.
        }
        return EXIT_ERROR
    }

    private fun usageProblem(): String? {
        val sources = listOf(from.isNotEmpty(), destination != null, transport.sshCommand != null).count { it }
        val sampling = samples != null || intervalMs != null || transport.sampleOptionsGiven()
        return when {
            sources == 0 -> "give --from <dir>, a destination or --ssh-command <executable>"
            sources > 1 -> "give only one of --from, a destination and --ssh-command"
            from.size > MAX_DIRS -> "at most $MAX_DIRS directories with --from"
            destination == null && transport.sshOptionsGiven() -> "-p, -i and -o go only with a destination"
            from.isNotEmpty() && sampling -> "--samples, --interval-ms, --timeout and --no-fds do not go with --from"
            else -> null
        }
    }

    // Standard output first, then the report file. The exit status, or EXIT_ERROR if a write failed.
    private fun output(report: Report, gate: ShutdownGate): Int {
        for (warning in report.warnings) echo("$PROGRAM: warning: $warning", err = true)
        report.error?.let { echo("$PROGRAM: $it", err = true) }
        when {
            format == JSON -> json(out, report)
            report.verdict != Verdict.ERROR -> out.print(Explainer.text(report))
        }
        out.flush()
        val failure = reportFile?.let { file ->
            ReportFile.write(file, gate) { json(it, report) }?.also { echo("$PROGRAM: $file: $it", err = true) }
        }
        return when {
            failure != null || report.verdict == Verdict.ERROR -> EXIT_ERROR
            report.verdict == Verdict.DEADLOCK -> EXIT_DEADLOCK
            else -> EXIT_OK
        }
    }

    // Written while it is encoded: the text of a large report is never held in memory.
    @OptIn(ExperimentalSerializationApi::class)
    private fun json(stream: OutputStream, report: Report) {
        reportJson.encodeToStream(Report.serializer(), report, stream)
        stream.write('\n'.code)
    }

    private companion object {
        const val TEXT = "text"
        const val JSON = "json"
        const val MAX_DIRS = 100
        const val DEFAULT_SAMPLES = 2
        const val MAX_SAMPLES = 100
        const val DEFAULT_INTERVAL_MS = 1000
        const val MAX_INTERVAL_MS = 60_000
    }
}

private fun NullableOption<String, String>.path(): NullableOption<Path, Path> = convert { value ->
    if (value.isEmpty()) fail("empty path")
    try {
        Path.of(value)
    } catch (e: InvalidPathException) {
        fail("invalid path: ${e.reason}")
    }
}

/**
 * Keeps the output from being written once the JVM shuts down, on Ctrl-C for example: [close],
 * called from the shutdown hook, waits a little for a write in progress, then none starts. A
 * write that outlasts the wait does not end: the JVM halts first, before any finally. [close]
 * then deletes its temporary file, and no other one is created.
 */
internal class ShutdownGate {
    private val lock = ReentrantLock()

    // Guards closed and temporary.
    private val state = Any()
    private var closed = false
    private var temporary: Path? = null

    /** Runs [block] unless the JVM is shutting down. Null if it did not run. */
    fun <T> write(block: () -> T): T? = lock.withLock { if (synchronized(state) { closed }) null else block() }

    /** Creates the temporary file [path] with [create] unless the JVM is shutting down. Null if it did not run. */
    fun <T : Any> temporary(path: Path, create: () -> T): T? = synchronized(state) {
        if (closed) null else create().also { temporary = path }
    }

    /** Never throws. */
    fun close() {
        synchronized(state) { closed = true }
        val written = try {
            lock.tryLock(WAIT_SECONDS, TimeUnit.SECONDS)
        } catch (ignored: InterruptedException) {
            Thread.currentThread().interrupt()
            false
        }
        if (written) {
            lock.unlock()
        } else {
            synchronized(state) { temporary }?.let(ReportFile::delete)
        }
    }

    private companion object {
        const val WAIT_SECONDS = 2L
    }
}
