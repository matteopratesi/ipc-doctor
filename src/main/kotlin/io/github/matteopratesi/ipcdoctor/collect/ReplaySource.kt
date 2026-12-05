// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import java.nio.file.Path

/**
 * Saved captures as an endless sequence of samples. Sample n reads the directory at [index] of n,
 * again from the disk at each sample: a directory that goes away or changes makes that sample fail
 * or change. After the last directory the last one is read again, or with [loop] the first one.
 */
class ReplaySource(private val dirs: List<Path>, private val loop: Boolean) : SampleSource {
    init {
        require(dirs.isNotEmpty()) { "no directory" }
    }

    /** The position in [dirs] of the directory of sample [seq], from 1. */
    fun index(seq: Long): Int {
        require(seq >= 1) { "seq must be at least 1" }
        val size = dirs.size.toLong()
        return (if (loop) (seq - 1) % size else minOf(seq - 1, size - 1)).toInt()
    }

    /** `replay <directory name> (<i> of <n>)`: the last part of the path only, cut. */
    fun label(seq: Long): String {
        val i = index(seq)
        val dir = dirs[i]
        val name = PidinText.printable((dir.fileName ?: dir).toString()).take(MAX_NAME)
        return "replay $name (${i + 1} of ${dirs.size})"
    }

    /** The directory read as [CaptureDirSource] reads it, with [seq] in the snapshot. No instant. */
    override fun sample(seq: Long): Sample = when (val sample = CaptureDirSource(listOf(dirs[index(seq)])).sample(1)) {
        is Sample.Taken -> sample.copy(snapshot = sample.snapshot.copy(seq = seq))
        is Sample.Failed -> sample
    }

    private companion object {
        const val MAX_NAME = 40
    }
}
