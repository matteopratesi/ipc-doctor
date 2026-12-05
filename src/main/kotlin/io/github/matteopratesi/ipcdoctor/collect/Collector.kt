// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import io.github.matteopratesi.ipcdoctor.pidin.RawSource
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import java.nio.file.Path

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

/** Saved captures, one directory for each sample: sample n reads [dirs] at n - 1. */
class CaptureDirSource(private val dirs: List<Path>) : SampleSource {
    override fun sample(seq: Long): Sample {
        require(seq in 1L..dirs.size.toLong()) { "no directory for sample $seq" }
        val dir = dirs[(seq - 1).toInt()]
        val problem = CaptureDir.problem(dir)
        if (problem != null) return Sample.Failed("$dir: $problem", emptyList())
        val raw = CaptureDir.read(dir)
        val snapshot = SnapshotBuilder.build(raw, seq)
        val threads = threadsProblem(snapshot.sources.threads, raw.threads)
        return threads?.let { Sample.Failed("$dir: $it", emptyList()) } ?: Sample.Taken(snapshot, emptyList())
    }

    // As the snapshot command says it, with the reason of a file that could not be read.
    private fun threadsProblem(status: SourceStatus, threads: RawSource): String? = when (status) {
        SourceStatus.OK, SourceStatus.PARTIAL -> null
        SourceStatus.MISSING -> "no ${CaptureDir.THREADS} or ${CaptureDir.THREADS_VERBOSE}"
        SourceStatus.TIMEOUT -> "reading the thread list timed out"
        SourceStatus.ERROR -> "cannot read the thread list" +
            (threads as? RawSource.Failed)?.let { ": " + PidinText.printable(it.reason) }.orEmpty()
    }
}
