// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.graph.DeadlockTracker
import io.github.matteopratesi.ipcdoctor.graph.Report

private const val INTERRUPTED = "interrupted"

// In place of a sample, once the interrupt flag is seen set.
private val NOT_TAKEN = Sample.Failed(INTERRUPTED, emptyList())

/**
 * Takes [samples] samples from [source], calling [pause] with [intervalMs] between two of them,
 * and confirms the cycles over all of them: a cycle is confirmed if it is in every sample.
 * Takes every sample and no more, unless one fails: the report is then an error, with its reason.
 * The interrupt flag is read before each sample, and no sample starts once it is seen set, whatever
 * [pause] does. An interrupt that comes as a sample starts lets that sample run: it stops early only
 * if [source] reacts to the interrupt.
 */
fun runCheck(source: SampleSource, samples: Int, intervalMs: Long, pause: (Long) -> Unit): Report {
    require(samples >= 1) { "samples must be at least 1" }
    val tracker = DeadlockTracker(samples)
    var failure: String? = null
    var report: Report? = null
    var seq = 1
    while (failure == null && seq <= samples) {
        val sample = if (Thread.currentThread().isInterrupted) NOT_TAKEN else source.sample(seq.toLong())
        when (sample) {
            is Sample.Failed -> failure = sample.reason
            is Sample.Taken -> {
                // Only the report of the last sample is returned: the cycles of the others need no explanation.
                val analysis = DeadlockAnalyzer.analyze(sample.snapshot, explain = seq == samples)
                report = tracker.add(analysis, sample.notes)
            }
        }
        if (failure == null && seq < samples && !rest(pause, intervalMs)) failure = INTERRUPTED
        seq++
    }
    return failure?.let(tracker::error) ?: report ?: tracker.error(INTERRUPTED)
}

// False if the thread was interrupted. Its interrupt flag is set again.
private fun rest(pause: (Long) -> Unit, intervalMs: Long): Boolean = try {
    pause(intervalMs)
    true
} catch (ignored: InterruptedException) {
    Thread.currentThread().interrupt()
    false
}
