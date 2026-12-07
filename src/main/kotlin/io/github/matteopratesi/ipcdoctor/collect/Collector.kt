// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import io.github.matteopratesi.ipcdoctor.pidin.RawCapture
import io.github.matteopratesi.ipcdoctor.pidin.RawSource
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import java.nio.file.Path
import java.time.Instant
import java.time.temporal.ChronoUnit

/** One sample of the target: a snapshot, or why there is none. [notes] are warnings about how it was taken. */
sealed interface Sample {
    val notes: List<String>

    data class Taken(val snapshot: Snapshot, override val notes: List<String>) : Sample

    data class Failed(val reason: String, override val notes: List<String>) : Sample
}

/** Gives the samples of a check, [sample] with seq from 1. Neither prints nor exits. */
fun interface SampleSource {
    fun sample(seq: Long): Sample
}

/**
 * Takes each sample with one run of [RemoteScript] through [transport], with a new nonce. A
 * sample fails if the run fails or the thread list cannot be read; `pidin channels` and
 * `pidin fds` that fail only leave warnings. Messages never show the remote command or the nonce.
 *
 * @property timeoutSeconds allowed for one sample, as given with --timeout.
 */
class Collector(
    private val transport: Transport,
    private val timeoutSeconds: Int,
    private val fds: Boolean,
    private val nonce: () -> String = RemoteScript::nonce,
    private val clock: () -> Instant = Instant::now,
) : SampleSource {
    private val program = PidinText.printable(transport.program)

    override fun sample(seq: Long): Sample {
        val nonce = nonce()
        val limits = Limits(timeoutSeconds, MAX_OUTPUT_BYTES, MAX_STDERR_BYTES)
        return when (val result = transport.run(RemoteScript.build(nonce, timeoutSeconds, fds), limits)) {
            is TransportResult.NotStarted -> failed("cannot start $program: ${clean(result.reason)}")
            is TransportResult.TimedOut -> failed("$program timed out (--timeout $timeoutSeconds)")
            is TransportResult.TooLarge -> failed("output of $program larger than $MAX_OUTPUT_BYTES bytes")
            is TransportResult.Exited -> if (result.status == 0) {
                output(SampleOutput.parse(result.stdout, nonce, fds), seq, stderrNotes(result.stderr))
            } else {
                // ssh writes the cause at the end, after warnings and banners, and an invalid option
                // in its configuration takes two lines: the option, then "terminating".
                val cause = result.stderr.lines().filter { it.isNotBlank() }.takeLast(2).distinct().map { clean(it) }
                val suffix = if (cause.isEmpty()) "" else cause.joinToString(" | ", prefix = ": ")
                failed("$program exited with status ${result.status}$suffix")
            }
        }
    }

    private fun output(output: SampleOutput, seq: Long, notes: List<String>): Sample = when (output) {
        SampleOutput.NoOutput -> failed("no pidin output from $program")
        SampleOutput.ProtocolError -> failed("unexpected marker in the output of $program")
        is SampleOutput.Sections -> {
            val raw = RawCapture(output.threads, true, output.channels, output.fds)
            val takenAt = clock().truncatedTo(ChronoUnit.SECONDS).toString()
            val snapshot = SnapshotBuilder.build(raw, seq, takenAt)
            when (snapshot.sources.threads) {
                SourceStatus.OK, SourceStatus.PARTIAL -> Sample.Taken(snapshot, sectionNotes(output) + notes)
                SourceStatus.TIMEOUT -> failed("the thread list timed out on the target")
                else -> failed((output.threads as? RawSource.Failed)?.reason ?: unreadable(raw, snapshot))
            }
        }
    }

    private fun sectionNotes(output: SampleOutput.Sections): List<String> = listOfNotNull(
        output.outside.takeIf { it > 0 }?.let { "$it lines outside the pidin output ignored" },
        "pidin channels timed out on the target".takeIf { output.channels == RawSource.Timeout },
        "pidin fds timed out on the target".takeIf { output.fds == RawSource.Timeout },
    )

    // The first lines of standard error, as warnings: ssh prints there what went wrong on the way.
    private fun stderrNotes(stderr: String): List<String> =
        stderr.lineSequence().filter { it.isNotBlank() }.take(MAX_STDERR_NOTES).map { "target: " + clean(it) }.toList()

    private fun failed(reason: String): Sample = Sample.Failed(reason, emptyList())

    private fun clean(text: String): String = PidinText.printable(text.trimEnd()).take(MAX_MESSAGE)

    companion object {
        const val MAX_OUTPUT_BYTES = CaptureDir.MAX_BYTES
        const val MAX_STDERR_BYTES = 8192
        private const val MAX_STDERR_NOTES = 5
        private const val MAX_MESSAGE = 200
    }
}

/** Saved captures, one directory for each sample: sample n reads [dirs] at n - 1. */
class CaptureDirSource(private val dirs: List<Path>) : SampleSource {
    override fun sample(seq: Long): Sample {
        require(seq in 1L..dirs.size.toLong()) { "no directory for sample $seq" }
        val dir = dirs[(seq - 1).toInt()]
        val problem = CaptureDir.problem(dir)
        if (problem != null) return Sample.Failed("$dir: $problem", emptyList())
        val raw = CaptureDir.read(dir)
        val snapshot = SnapshotBuilder.build(raw, seq)
        val threads = threadsProblem(raw, snapshot)
        return threads?.let { Sample.Failed("$dir: $it", emptyList()) } ?: Sample.Taken(snapshot, emptyList())
    }

    // As the snapshot command says it, with the reason: why the file could not be read, or why the list.
    private fun threadsProblem(raw: RawCapture, snapshot: Snapshot): String? = when (snapshot.sources.threads) {
        SourceStatus.OK, SourceStatus.PARTIAL -> null
        SourceStatus.MISSING -> "no ${CaptureDir.THREADS} or ${CaptureDir.THREADS_VERBOSE}"
        SourceStatus.TIMEOUT -> "reading the thread list timed out"
        SourceStatus.ERROR -> (raw.threads as? RawSource.Failed)
            ?.let { "cannot read the thread list: " + PidinText.printable(it.reason) }
            ?: unreadable(raw, snapshot)
    }
}

/**
 * "cannot read the thread list", with the first warning of [snapshot] about the list, which the
 * snapshot command prints after it: the reason, as one line of printable text, cut.
 */
private fun unreadable(raw: RawCapture, snapshot: Snapshot): String {
    val file = if (raw.threadsVerbose) CaptureDir.THREADS_VERBOSE else CaptureDir.THREADS
    val why = snapshot.warnings.firstOrNull { it.startsWith("$file:") }
    return "cannot read the thread list" + why?.let { ": " + PidinText.printable(it.take(MAX_WHY)) }.orEmpty()
}

private const val MAX_WHY = 200
