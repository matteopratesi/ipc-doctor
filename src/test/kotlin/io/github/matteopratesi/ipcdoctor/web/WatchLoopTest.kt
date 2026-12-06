// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.collect.Sample
import io.github.matteopratesi.ipcdoctor.collect.SampleSource
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.other
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.receive
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.reply
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class WatchLoopTest {
    @Test
    fun statesInTheOrderOfTheSamples() {
        val run = Run(listOf(taken(DEADLOCK), taken(DEADLOCK), failed("a"), taken(IDLE))).go()
        assertEquals(listOf(1L, 2L, 3L, 4L), run.states.map { it.seq })
        assertEquals(listOf(Status.PENDING, Status.DEADLOCK, Status.ERROR, Status.OK), run.states.map { it.status })
        assertEquals((1..4).map { "source $it" }, run.states.map { it.notes[1] })
        assertEquals(List(4) { INTERVAL }, run.pauses)
        assertEquals(4L, run.hub.current().version)
    }

    @Test
    fun confirmationStartsAgainAfterAFailure() {
        val run = Run(listOf(taken(DEADLOCK), failed("a"), taken(DEADLOCK), taken(DEADLOCK))).go()
        val statuses = listOf(Status.PENDING, Status.ERROR, Status.PENDING, Status.DEADLOCK)
        assertEquals(statuses, run.states.map { it.status })
    }

    @Test
    fun staleComesAndGoes() {
        val run = Run(listOf(taken(DEADLOCK), failed("a"), failed("a"), taken(IDLE))).go()
        assertEquals(listOf(false, true, true, false), run.states.map { it.stale })
        // The graph of the last sample taken, while the samples fail.
        assertEquals(run.states[0].graph, run.states[1].graph)
        assertEquals(run.states[0].graph, run.states[2].graph)
        assertEquals("NO DATA: a", run.states[2].headline)
        // Its counts, after the sample they come from.
        for (failed in run.states.subList(1, 3)) {
            assertEquals(listOf("Graph of sample 1") + run.states[0].notes.drop(2), failed.notes.drop(2))
        }
        assertEquals(run.states[3].notes.size, run.states[3].notes.count { !it.startsWith("Graph of") })
    }

    @Test
    fun oneLineForEachRunOfTheSameReason() {
        val samples = listOf("a", "a", "b", "b", null, "b", "a", "a").map { it?.let(::failed) ?: taken(IDLE) }
        assertEquals(listOf("a", "b", "b", "a"), Run(samples).go().failures)
    }

    @Test
    fun nothingPublishedOnceClosing() {
        val run = Run(listOf(taken(DEADLOCK), taken(DEADLOCK), taken(DEADLOCK), taken(DEADLOCK)), closeIn = 3).go()
        assertEquals(3, run.taken)
        assertEquals(2, run.states.size)
        assertEquals(2L, run.hub.current().version)
        // Closing before the first sample: no sample.
        val closed = Run(listOf(taken(DEADLOCK)), closeIn = 0).go()
        assertEquals(0, closed.taken)
        assertEquals(0L, closed.hub.current().version)
    }

    @Test
    fun interruptedPause() {
        val run = Run(listOf(taken(DEADLOCK), taken(DEADLOCK), taken(DEADLOCK)), interruptIn = 2).go()
        assertTrue(Thread.interrupted())
        assertEquals(2, run.taken)
        assertEquals(2L, run.hub.current().version)
        assertFalse(Thread.interrupted())
    }

    @Test
    fun warningsOfTheCurrentSampleOnly() {
        val samples = listOf(taken(DEADLOCK, "note a"), taken(DEADLOCK, "note b"), taken(DEADLOCK), failed("a"))
        val run = Run(samples).go()
        val warnings = listOf(listOf("note a"), listOf("note b"), emptyList(), emptyList())
        assertEquals(warnings, run.states.map { it.warnings })
    }

    @Test
    fun emptyBoxLeaves() {
        // p-20 serves a request of t-10-1, then has no thread drawn and no wait pointing to it.
        val request = taken(snapshot(process(10, "a", reply(1, 20)), process(20, "b", receive(1, 1))))
        val quiet = taken(snapshot(process(10, "a", other(1, "RUNNING")), process(20, "b", receive(1, 1))))
        val box = listOf("p-10", "t-10-1", "p-20")
        val left = listOf("p-10", "t-10-1")
        val keep = Drawn.KEEP_EMPTY
        val run = Run(listOf(request) + List(keep) { quiet }).go()
        assertEquals(List(keep) { box } + listOf(left), run.states.map(::active))
        // A wait that points to it again starts the count again.
        val again = Run(listOf(request) + List(AGAIN) { quiet } + request + List(keep) { quiet }).go()
        assertEquals(List(AGAIN + 1 + keep) { box } + listOf(left), again.states.map(::active))
        // A failed sample does not count.
        val gap = Run(listOf(request) + List(AGAIN) { quiet } + failed("a") + List(keep - AGAIN) { quiet }).go()
        assertEquals(List(keep + 1) { box } + listOf(left), gap.states.map(::active))
    }

    private fun active(state: ViewState): List<String> =
        state.graph.nodes.filter { "idle" !in it.classes.split(" ") }.map { it.data.id }

    private fun taken(snapshot: Snapshot, vararg notes: String): Sample = Sample.Taken(snapshot, notes.toList())

    private fun failed(reason: String): Sample = Sample.Failed(reason, emptyList())

    /**
     * A loop over [samples], with a pause that keeps the state published and counts. Closing at
     * the end of the samples, or once sample [closeIn] is taken; the pause [interruptIn] throws.
     */
    private class Run(
        private val samples: List<Sample>,
        private val closeIn: Int = Int.MAX_VALUE,
        private val interruptIn: Int = Int.MAX_VALUE,
    ) {
        val hub = StateHub(ByteArray(0))
        val states = ArrayList<ViewState>()
        val failures = ArrayList<String>()
        val pauses = ArrayList<Long>()
        var taken = 0
        private var closing = closeIn == 0

        fun go(): Run {
            val source = SampleSource { seq ->
                taken++
                if (taken == closeIn) closing = true
                samples[(seq - 1).toInt()]
            }
            WatchLoop(source, { "source $it" }, CONFIRM_AFTER, hub, failures::add).run(INTERVAL, ::pause) { closing }
            return this
        }

        private fun pause(ms: Long) {
            pauses += ms
            val state = hub.current()
            states += viewJson.decodeFromString(ViewState.serializer(), String(state.bytes, Charsets.UTF_8))
            assertEquals(states.size.toLong(), state.version)
            if (pauses.size == interruptIn) throw InterruptedException()
            if (pauses.size >= samples.size) closing = true
        }
    }

    private companion object {
        const val INTERVAL = 250L
        const val CONFIRM_AFTER = 2

        // Samples in a row with p-20 empty, before a wait points to it again.
        const val AGAIN = 4
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val DEADLOCK = capture("msg-deadlock")
        val IDLE = capture("ok-idle")

        fun capture(scenario: String): Snapshot = SnapshotBuilder.build(CaptureDir.read(Path.of(TESTDATA, scenario)))
    }
}
