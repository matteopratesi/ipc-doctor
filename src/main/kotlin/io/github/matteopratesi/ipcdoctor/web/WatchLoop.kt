// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.collect.Sample
import io.github.matteopratesi.ipcdoctor.collect.SampleSource
import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.graph.DeadlockTracker

/**
 * Takes a sample, publishes the view state to [hub], rests, and again, on the thread of the
 * command. A failed sample does not stop it: the page keeps the last graph, marked stale, the
 * confirmation starts again from the next sample, and [onFailure] gets the reason once for each
 * run of failures with the same reason. Never waits for a browser.
 *
 * @property label the source as the page names it, for each sample: `live`, or that of a replay.
 * @property onFailure for the line on standard error.
 */
internal class WatchLoop(
    private val source: SampleSource,
    private val label: (Long) -> String,
    private val confirmAfter: Int,
    private val hub: StateHub,
    private val onFailure: (String) -> Unit,
) {
    // Used by the thread of run only.
    private var tracker = DeadlockTracker(confirmAfter)
    private var drawn = Drawn.NONE
    private var last = ViewModel.starting()
    private var failure: String? = null

    /**
     * Samples from seq 1, with [pause] of [intervalMs] after each sample, until [closing] says so. A
     * sample that ends once [closing] is true is not published. If [pause] is interrupted, returns
     * with the interrupt flag of the thread set again.
     */
    fun run(intervalMs: Long, pause: (Long) -> Unit, closing: () -> Boolean) {
        var seq = 1L
        var going = true
        while (going && !closing()) {
            val sample = source.sample(seq)
            going = !closing()
            if (going) {
                last = next(seq, sample)
                hub.publish(viewJson.encodeToString(ViewState.serializer(), last).toByteArray(Charsets.UTF_8))
                going = rest(pause, intervalMs)
                if (seq < Long.MAX_VALUE) seq++
            }
        }
    }

    private fun next(seq: Long, sample: Sample): ViewState = when (sample) {
        is Sample.Taken -> {
            val analysis = DeadlockAnalyzer.analyze(sample.snapshot)
            val report = tracker.add(analysis, sample.notes)
            drawn = drawn.next(analysis)
            failure = null
            ViewModel.of(seq, label(seq), analysis, sample.notes, report, drawn)
        }
        is Sample.Failed -> {
            // Samples that are not consecutive do not confirm a cycle.
            tracker = DeadlockTracker(confirmAfter)
            if (sample.reason != failure) onFailure(sample.reason)
            failure = sample.reason
            ViewModel.failed(seq, label(seq), sample.reason, last)
        }
    }

    // False if the thread was interrupted. Its interrupt flag is set again.
    private fun rest(pause: (Long) -> Unit, intervalMs: Long): Boolean = try {
        pause(intervalMs)
        true
    } catch (ignored: InterruptedException) {
        Thread.currentThread().interrupt()
        false
    }
}
