// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.pidin.PidinText

/**
 * Confirms the cycles over consecutive samples. A thread counts the samples in a row in which
 * it is blocked on the same wait; a cycle is confirmed when each of its threads has counted
 * [confirmAfter]. Only the threads blocked in the last sample are kept, and the counts stop
 * at their largest value: samples can be added without end. Not thread-safe.
 */
class DeadlockTracker internal constructor(private val confirmAfter: Int, private val limit: Int) {
    constructor(confirmAfter: Int) : this(confirmAfter, Int.MAX_VALUE)

    private var samples = 0
    private var counts = HashMap<Key, Int>()
    private var previous: List<List<BlockedWait>> = emptyList()
    private val warnings = ReportWarnings()

    init {
        require(confirmAfter >= 1) { "confirmAfter must be at least 1" }
    }

    /** Adds the next sample, with the notes of its collection, and returns the report up to it. */
    fun add(analysis: Analysis, notes: List<String> = emptyList()): Report {
        samples = next(samples)
        val prefix = "sample $samples: "
        for (warning in analysis.snapshot.warnings + notes + analysis.warnings) warnings.add { prefix + warning }
        count(analysis)
        // A thread by pid and tid, whatever it waits for now.
        val seen = HashSet<Long>()
        for (cycle in analysis.cycles) for (thread in cycle.threads) seen += ThreadIndex.key(thread.pid, thread.tid)
        for (cycle in previous) {
            if (cycle.none { ThreadIndex.key(it.pid, it.tid) in seen }) warnings.cycleNotSeen(prefix, cycle)
        }
        previous = analysis.cycles.map { it.threads }
        val (confirmed, unconfirmed) = analysis.cycles.map(::deadlock).partition {
            it.confirmedInSamples >= confirmAfter
        }
        return Report(
            verdict = if (confirmed.isEmpty()) Verdict.OK else Verdict.DEADLOCK,
            samples = samples,
            confirmAfter = confirmAfter,
            threadsVerbose = analysis.snapshot.threadsVerbose,
            sources = analysis.snapshot.sources,
            deadlocks = confirmed,
            unconfirmed = unconfirmed,
            waits = analysis.waits,
            warnings = warnings.toList(),
            warningsNotShown = warnings.hidden,
        )
    }

    /** The report of a check that failed after the samples added so far. */
    fun error(reason: String): Report =
        Report(verdict = Verdict.ERROR, samples = samples, confirmAfter = confirmAfter, error = reason)

    // The blocked threads of the last sample, each with the samples in a row it has been blocked in.
    private fun count(analysis: Analysis) {
        val blocked = HashMap<Key, Int>()
        for (wait in analysis.waits) {
            if (wait.open == null) Key.of(wait).let { blocked[it] = next(counts[it] ?: 0) }
        }
        counts = blocked
    }

    private fun deadlock(cycle: Cycle): Deadlock {
        val confirmed = cycle.threads.minOfOrNull { counts[Key.of(it)] ?: 0 } ?: 0
        return Deadlock(confirmed, cycle.threads, cycle.victims, cycle.explanation)
    }

    private fun next(n: Int): Int = if (n < limit) n + 1 else n

    /** A blocked thread and what it waits for: the server, the mutex and its owner, or the joined thread. */
    private data class Key(
        val pid: Int,
        val tid: Int,
        val state: String,
        val onPid: Int?,
        val onTid: Int?,
        val mutex: String?,
    ) {
        companion object {
            fun of(wait: BlockedWait) = Key(wait.pid, wait.tid, wait.state, wait.on?.pid, wait.on?.tid, wait.on?.mutex)
        }
    }
}

/** The warnings of a report: the first [Report.MAX_WARNINGS], then a count of the others. */
private class ReportWarnings {
    private val shown = ArrayList<String>()

    /** The warnings that [toList] leaves out, counted by its last line. */
    var hidden = 0
        private set

    private var cyclesNotSeen = 0

    fun add(warning: () -> String) {
        if (shown.size < Report.MAX_WARNINGS) shown += warning() else hide()
    }

    // A cycle of the previous sample none of whose threads is in a cycle now. After the first
    // few, such warnings are only counted.
    fun cycleNotSeen(prefix: String, threads: List<BlockedWait>) {
        if (cyclesNotSeen < MAX_CYCLES_NOT_SEEN) {
            cyclesNotSeen++
            add { PidinText.printable(prefix + "a cycle was not seen again: " + names(threads)) }
        } else {
            hide()
        }
    }

    fun toList(): List<String> = if (hidden > 0) shown + "$hidden more warnings not shown" else shown.toList()

    private fun hide() {
        if (hidden < Int.MAX_VALUE) hidden++
    }

    private fun names(threads: List<BlockedWait>): String {
        val listed = threads.take(MAX_NAMED).joinToString(", ") { "${Names.of(it.process, it.pid)} thread ${it.tid}" }
        return listed + if (threads.size > MAX_NAMED) " and ${threads.size - MAX_NAMED} more" else ""
    }

    private companion object {
        const val MAX_CYCLES_NOT_SEEN = 10
        const val MAX_NAMED = 5
    }
}
