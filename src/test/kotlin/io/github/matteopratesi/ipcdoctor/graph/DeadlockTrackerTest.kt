// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.graph.Synthetic.join
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.mutex
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.other
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.Sources
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeadlockTrackerTest {
    @Test
    fun oneSample() {
        val report = DeadlockTracker(1).add(analyze(CYCLE))
        assertEquals(Verdict.DEADLOCK, report.verdict)
        assertEquals(1, report.samples)
        assertEquals(1, report.confirmAfter)
        assertEquals(listOf(1), report.deadlocks.map { it.confirmedInSamples })
        assertEquals(emptyList(), report.unconfirmed)
        assertEquals(listOf("10/1", "10/2"), report.deadlocks.single().cycle.map { "${it.pid}/${it.tid}" })
    }

    @Test
    fun theSameCycleTwice() {
        val report = run(2, CYCLE, CYCLE)
        assertEquals(Verdict.DEADLOCK, report.verdict)
        assertEquals(listOf(2), report.deadlocks.map { it.confirmedInSamples })
    }

    @Test
    fun cycleThenNone() {
        val report = run(2, CYCLE, NONE)
        assertEquals(Verdict.OK, report.verdict)
        assertEquals(emptyList(), report.deadlocks)
        assertEquals(emptyList(), report.unconfirmed)
        assertEquals(listOf("sample 2: a cycle was not seen again: a 10 thread 1, a 10 thread 2"), report.warnings)
    }

    @Test
    fun noneThenCycle() {
        val report = run(2, NONE, CYCLE)
        assertEquals(Verdict.OK, report.verdict)
        assertEquals(emptyList(), report.deadlocks)
        assertEquals(listOf(1), report.unconfirmed.map { it.confirmedInSamples })
        assertEquals(emptyList(), report.warnings)
    }

    @Test
    fun cycleInTheLastTwoOfThreeSamples() {
        val report = run(3, NONE, CYCLE, CYCLE)
        assertEquals(Verdict.OK, report.verdict)
        assertEquals(listOf(2), report.unconfirmed.map { it.confirmedInSamples })
    }

    @Test
    fun victimThatAppears() {
        val withVictim = snapshot(process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1), join(3, 1)))
        val report = run(2, CYCLE, withVictim)
        assertEquals(Verdict.DEADLOCK, report.verdict)
        assertEquals(listOf(2), report.deadlocks.map { it.confirmedInSamples })
        assertEquals(listOf(3), report.deadlocks.single().victims.map { it.tid })
    }

    @Test
    fun threadOfTheCycleWithAnotherTarget() {
        val otherMutex = snapshot(process(10, "a", mutex(1, 10, 2, addr = "0x2000"), mutex(2, 10, 1)))
        val report = run(2, CYCLE, otherMutex)
        assertEquals(Verdict.OK, report.verdict)
        assertEquals(listOf(1), report.unconfirmed.map { it.confirmedInSamples })
        // The other threads keep their count.
        assertEquals(Verdict.DEADLOCK, run(2, CYCLE, otherMutex, otherMutex).verdict)
    }

    @Test
    fun theSameThreadsInACycleOnOtherMutexes() {
        val otherMutexes = snapshot(process(10, "a", mutex(1, 10, 2, "0x2000"), mutex(2, 10, 1, "0x3000")))
        val report = run(2, CYCLE, otherMutexes)
        // The cycle is seen again, but each wait changed: the count starts again.
        assertEquals(emptyList(), report.warnings)
        assertEquals(listOf(1), report.unconfirmed.map { it.confirmedInSamples })
    }

    @Test
    fun threadOfTheCycleInAnotherState() {
        val joining = snapshot(process(10, "a", join(1, 2), mutex(2, 10, 1)))
        val report = run(2, CYCLE, joining)
        assertEquals(Verdict.OK, report.verdict)
        assertEquals(listOf(1), report.unconfirmed.map { it.confirmedInSamples })
    }

    @Test
    fun processThatIsGone() {
        val gone = snapshot(process(20, "b", other(1, "NANOSLEEP")))
        val report = run(2, CYCLE, gone)
        assertEquals(Verdict.OK, report.verdict)
        assertEquals(emptyList(), report.unconfirmed)
        assertEquals(1, report.warnings.size)
    }

    @Test
    fun countsStopAtTheirLargestValue() {
        val tracker = DeadlockTracker(2, 3)
        val reports = List(10) { tracker.add(analyze(CYCLE)) }
        val counts = reports.map { (it.deadlocks + it.unconfirmed).single().confirmedInSamples }
        assertEquals(listOf(1, 2, 3, 3, 3), counts.take(5))
        assertEquals(3, reports.last().samples)
        assertEquals(Verdict.DEADLOCK, reports.last().verdict)
    }

    @Test
    fun sourcesAndWarningsOfTheSamples() {
        val first = CYCLE.copy(threadsVerbose = true, warnings = listOf("threads:7: line discarded"))
        val last = CYCLE.copy(sources = Sources(SourceStatus.OK, SourceStatus.PARTIAL, SourceStatus.TIMEOUT))
        val tracker = DeadlockTracker(2)
        tracker.add(analyze(first), listOf("pidin fds timed out on the target"))
        val report = tracker.add(analyze(last))
        assertEquals(false, report.threadsVerbose)
        assertEquals(Sources(SourceStatus.OK, SourceStatus.PARTIAL, SourceStatus.TIMEOUT), report.sources)
        assertEquals(
            listOf("sample 1: threads:7: line discarded", "sample 1: pidin fds timed out on the target"),
            report.warnings,
        )
    }

    @Test
    fun manyWarnings() {
        val report = DeadlockTracker(1).add(analyze(NONE), List(150) { "note $it" })
        assertEquals(101, report.warnings.size)
        assertEquals("sample 1: note 99", report.warnings[99])
        assertEquals("50 more warnings not shown", report.warnings.last())
    }

    @Test
    fun manyCyclesNotSeenAgain() {
        val tracker = DeadlockTracker(2)
        repeat(15) {
            tracker.add(analyze(CYCLE))
            tracker.add(analyze(NONE))
        }
        val report = tracker.add(analyze(NONE))
        assertEquals(11, report.warnings.size)
        assertTrue(report.warnings.take(10).all { "a cycle was not seen again" in it })
        assertEquals("5 more warnings not shown", report.warnings.last())
    }

    @Test
    fun errorAfterASample() {
        val tracker = DeadlockTracker(2)
        tracker.add(analyze(CYCLE))
        val report = tracker.error("cannot start ssh")
        assertEquals(Report(verdict = Verdict.ERROR, samples = 1, confirmAfter = 2, error = "cannot start ssh"), report)
    }

    private fun run(confirmAfter: Int, vararg snapshots: Snapshot): Report {
        val tracker = DeadlockTracker(confirmAfter)
        return snapshots.map { tracker.add(analyze(it)) }.last()
    }

    private fun analyze(snapshot: Snapshot) = DeadlockAnalyzer.analyze(snapshot)

    private companion object {
        val CYCLE = snapshot(process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1)))
        val NONE = snapshot(process(10, "a", other(1, "NANOSLEEP"), other(2, "NANOSLEEP")))
    }
}
