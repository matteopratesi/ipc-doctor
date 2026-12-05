// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreCliktCommand
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.required
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.snapshotJson
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.json.encodeToStream
import java.io.PrintStream
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** `ipcdoctor snapshot --from <dir>`: a saved capture as one JSON document on [out]. */
internal class SnapshotCommand(private val out: PrintStream) : CoreCliktCommand(name = "snapshot") {
    private val from: Path by option(
        "--from",
        metavar = "<dir>",
        help = "Capture directory: threads.txt or threads-v.txt, channels.txt, fds.txt",
    ).convert { value ->
        if (value.isEmpty()) fail("empty path")
        try {
            Path.of(value)
        } catch (e: InvalidPathException) {
            fail("invalid path: ${e.reason}")
        }
    }.required()

    override fun help(context: Context): String = "Prints a saved capture as one JSON document."

    override fun run() {
        CaptureDir.problem(from)?.let { stop(it, emptyList()) }
        val snapshot = SnapshotBuilder.build(CaptureDir.read(from))
        threadsProblem(snapshot.sources.threads)?.let { stop(it, snapshot.warnings) }
        snapshot.warnings.forEach { echo("$PROGRAM: warning: $it", err = true) }
        // Written while it is encoded: the text of a large snapshot is never held in memory.
        @OptIn(ExperimentalSerializationApi::class)
        snapshotJson.encodeToStream(Snapshot.serializer(), snapshot, out)
        out.println()
    }

    private fun threadsProblem(status: SourceStatus): String? = when (status) {
        SourceStatus.OK, SourceStatus.PARTIAL -> null
        SourceStatus.MISSING -> "no ${CaptureDir.THREADS} or ${CaptureDir.THREADS_VERBOSE}"
        SourceStatus.TIMEOUT -> "reading the thread list timed out"
        SourceStatus.ERROR -> "cannot read the thread list"
    }

    private fun stop(reason: String, warnings: List<String>): Nothing {
        echo("$PROGRAM: $from: $reason", err = true)
        warnings.forEach { echo("$PROGRAM: warning: $it", err = true) }
        throw ProgramResult(EXIT_ERROR)
    }
}
