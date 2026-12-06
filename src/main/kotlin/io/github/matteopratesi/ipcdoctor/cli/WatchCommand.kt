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
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.validate
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import io.github.matteopratesi.ipcdoctor.collect.ReplaySource
import io.github.matteopratesi.ipcdoctor.collect.SampleSource
import io.github.matteopratesi.ipcdoctor.collect.SshCommand
import io.github.matteopratesi.ipcdoctor.collect.Transport
import io.github.matteopratesi.ipcdoctor.web.StateHub
import io.github.matteopratesi.ipcdoctor.web.ViewModel
import io.github.matteopratesi.ipcdoctor.web.ViewState
import io.github.matteopratesi.ipcdoctor.web.WatchLoop
import io.github.matteopratesi.ipcdoctor.web.WatchServer
import io.github.matteopratesi.ipcdoctor.web.viewJson
import java.io.PrintStream
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean

/**
 * `ipcdoctor watch`: a page on 127.0.0.1 with the wait-for graph of a target, sampled until the
 * command is stopped. Prints only the address of the page on [out], and on standard error the
 * reason of failed samples, once for each run of failures with the same reason. A failed sample
 * does not stop it. Never exits with 1: that is for check.
 */
internal class WatchCommand(private val out: PrintStream, private val host: Host) : CoreCliktCommand(name = "watch") {
    private val destination: String? by argument(
        "destination",
        help = "Target for ssh, as [user@]host",
    ).convert { value -> SshCommand.destinationProblem(value)?.let { fail(it) } ?: value }.optional()

    private val replay: List<Path> by option(
        "--replay",
        metavar = "<dir>",
        help = "Capture directory, one per sample, at most $MAX_DIRS. " +
            "After the last one, it is read again at every sample",
    ).path().multiple()

    private val loop: Boolean by option(
        "--loop",
        help = "With --replay: after the last directory, start again from the first",
    ).flag()

    private val transport by TransportOptions()

    private val httpPort: Int? by option(
        "--http-port",
        metavar = "<n>",
        help = "Port of the page on 127.0.0.1: $MIN_HTTP_PORT to $MAX_HTTP_PORT, or 0 for a free one. " +
            "Default $DEFAULT_HTTP_PORT",
    ).int().validate {
        require(it == 0 || it in MIN_HTTP_PORT..MAX_HTTP_PORT) {
            "$it is not 0 and not in the valid range of $MIN_HTTP_PORT to $MAX_HTTP_PORT."
        }
    }

    private val intervalMs: Int? by option(
        "--interval-ms",
        metavar = "<n>",
        help = "Milliseconds between two samples, $MIN_INTERVAL_MS to $MAX_INTERVAL_MS. Default $DEFAULT_INTERVAL_MS",
    ).int().restrictTo(MIN_INTERVAL_MS, MAX_INTERVAL_MS)

    private val confirmAfter: Int? by option(
        "--confirm-after",
        metavar = "<n>",
        help = "Samples in a row that must show a cycle, 1 to $MAX_CONFIRM_AFTER. Default $DEFAULT_CONFIRM_AFTER",
    ).int().restrictTo(1, MAX_CONFIRM_AFTER)

    override fun help(context: Context): String =
        "Serves a local page with the wait-for graph of a target, sampled over ssh, through an executable, " +
            "or replayed from saved captures."

    override fun allHelpParams(): List<HelpFormatter.ParameterHelp> = spacedShortOptions(super.allHelpParams())

    override fun run() {
        // With the context of this command, the usage printed is that of watch.
        usageProblem()?.let { throw UsageError(it).apply { context = currentContext } }
        // Each directory is read once, as a sample reads it, before the port is opened.
        val replaying = replay.takeIf { it.isNotEmpty() }?.let { ReplaySource(it, loop) }
        replaying?.problem()?.let(::stop)
        val starting = viewJson.encodeToString(ViewState.serializer(), ViewModel.starting())
        val hub = StateHub(starting.toByteArray(Charsets.UTF_8))
        val server = when (val start = WatchServer.start(httpPort ?: DEFAULT_HTTP_PORT, hub)) {
            is WatchServer.Start.Listening -> start.server
            is WatchServer.Start.Refused -> stop(start.reason)
        }
        out.println(server.url)
        out.flush()
        if (out.checkError()) {
            // The line on standard error is that of run.
            server.close()
            throw ProgramResult(EXIT_ERROR)
        }
        if (replaying != null) {
            watch(replaying, replaying::label, server, hub, null)
        } else {
            transport.transport(host.sshProgram, destination).use { target ->
                watch(transport.collector(target), { LIVE }, server, hub, target)
            }
        }
    }

    // Until the JVM shuts down, or the pause is interrupted: that happens only in tests. On a signal,
    // the JVM gives the exit status.
    private fun watch(
        source: SampleSource,
        label: (Long) -> String,
        server: WatchServer,
        hub: StateHub,
        target: Transport?,
    ) {
        val closing = AtomicBoolean(false)
        // No new sample, then the child in progress is stopped, then the page.
        val shutdown = {
            closing.set(true)
            target?.close()
            server.close()
        }
        host.onShutdown(shutdown)
        val signalled = try {
            val loop = WatchLoop(source, label, confirmAfter ?: DEFAULT_CONFIRM_AFTER, hub) { reason ->
                echo("$PROGRAM: $reason", err = true)
            }
            loop.run((intervalMs ?: DEFAULT_INTERVAL_MS).toLong(), host.pause, closing::get)
            closing.get()
        } finally {
            shutdown()
        }
        if (!signalled) echo("$PROGRAM: interrupted", err = true)
        throw ProgramResult(EXIT_ERROR)
    }

    private fun usageProblem(): String? {
        val sources = listOf(replay.isNotEmpty(), destination != null, transport.sshCommand != null).count { it }
        return when {
            sources == 0 -> "give --replay <dir>, a destination or --ssh-command <executable>"
            sources > 1 -> "give only one of --replay, a destination and --ssh-command"
            replay.size > MAX_DIRS -> "at most $MAX_DIRS directories with --replay"
            destination == null && transport.sshOptionsGiven() -> "-p, -i and -o go only with a destination"
            replay.isNotEmpty() && transport.sampleOptionsGiven() -> "--timeout and --no-fds do not go with --replay"
            loop && replay.isEmpty() -> "--loop goes only with --replay"
            else -> null
        }
    }

    private fun stop(reason: String): Nothing {
        echo("$PROGRAM: $reason", err = true)
        throw ProgramResult(EXIT_ERROR)
    }

    private companion object {
        const val LIVE = "live"
        const val MAX_DIRS = 100
        const val DEFAULT_HTTP_PORT = 8787
        const val MIN_HTTP_PORT = 1024
        const val MAX_HTTP_PORT = 65_535
        const val DEFAULT_INTERVAL_MS = 1000
        const val MIN_INTERVAL_MS = 100
        const val MAX_INTERVAL_MS = 60_000
        const val DEFAULT_CONFIRM_AFTER = 2
        const val MAX_CONFIRM_AFTER = 100
    }
}
