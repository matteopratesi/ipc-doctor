// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.graph.DeadlockTracker
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CheckRunTest {
    @AfterTest
    fun clearTheInterrupt() {
        // The flag stays on the thread of the test.
        Thread.interrupted()
    }

    @Test
    fun noSampleAfterAnInterrupt() {
        // As for a call of mcp cancelled during the second capture: with captures the pause
        // between two samples does nothing.
        val dirs = List(5) { Path.of(TESTDATA, "ok-idle") }
        val captures = CaptureDirSource(dirs)
        val taken = mutableListOf<Long>()
        val source = SampleSource { seq ->
            taken += seq
            captures.sample(seq).also { if (seq == 2L) Thread.currentThread().interrupt() }
        }
        val report = runCheck(source, dirs.size, 0) {}
        assertEquals(listOf(1L, 2L), taken)
        assertEquals(Verdict.ERROR, report.verdict)
        assertEquals("interrupted", report.error)
        assertTrue(Thread.currentThread().isInterrupted)
        // Interrupted before the first sample: none.
        taken.clear()
        assertEquals("interrupted", runCheck(source, dirs.size, 0) {}.error)
        assertEquals(emptyList(), taken)
    }

    @Test
    fun reportOfTheLastSample() {
        for (samples in 1..3) {
            val captures = CaptureDirSource(List(samples) { Path.of(TESTDATA, "msg-deadlock") })
            val taken = mutableListOf<Sample.Taken>()
            val source = SampleSource { seq -> captures.sample(seq).also { taken += it as Sample.Taken } }
            val report = runCheck(source, samples, 0) {}
            // The same samples, each analysed with its explanations.
            val tracker = DeadlockTracker(samples)
            val expected = taken.map { tracker.add(DeadlockAnalyzer.analyze(it.snapshot), it.notes) }.last()
            assertEquals(expected, report, "$samples")
            assertEquals(Verdict.DEADLOCK, report.verdict)
            assertEquals(3, report.deadlocks.single().explanation.size)
        }
    }

    private companion object {
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
    }
}
