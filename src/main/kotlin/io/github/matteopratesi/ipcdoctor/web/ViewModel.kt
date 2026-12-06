// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.graph.Analysis
import io.github.matteopratesi.ipcdoctor.graph.Deadlock
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.ThreadLine
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.ThreadState

/**
 * The state of the page: before the first sample, after a sample, or after a failed one. Red only
 * for a cycle that [Report.deadlocks] has. Pure: no clock, no I/O.
 */
internal object ViewModel {
    const val MAX_WARNINGS = 20

    fun starting(): ViewState = ViewState(
        seq = 0,
        status = Status.STARTING,
        headline = "Waiting for the first sample",
        notes = emptyList(),
        stale = false,
        cycles = emptyList(),
        warnings = emptyList(),
        graph = GraphView.EMPTY,
    )

    /**
     * The state after sample [seq], taken from [source]. [sampleNotes]: the notes of the sample.
     * [report]: that of the tracker after this sample. [drawn]: already moved on with [analysis].
     */
    fun of(
        seq: Long,
        source: String,
        analysis: Analysis,
        sampleNotes: List<String>,
        report: Report,
        drawn: Drawn,
    ): ViewState {
        val graph = ViewGraph.of(analysis, report, drawn)
        val status = when {
            report.verdict == Verdict.DEADLOCK -> Status.DEADLOCK
            report.unconfirmed.isNotEmpty() -> Status.PENDING
            else -> Status.OK
        }
        // Those of this sample only: the report has those of every sample.
        val warnings = analysis.snapshot.warnings + sampleNotes + analysis.warnings
        return ViewState(
            seq = seq,
            status = status,
            headline = headline(status, report),
            notes = notes(seq, source, analysis, graph),
            stale = false,
            cycles = CycleViews.of(report, graph.view.nodes.mapTo(HashSet()) { it.data.id }),
            warnings = warnings.take(MAX_WARNINGS).map(Text::line) +
                listOfNotNull((warnings.size - MAX_WARNINGS).takeIf { it > 0 }?.let { "$it more warnings not shown" }),
            graph = graph.view,
        )
    }

    /**
     * After a failed sample: the cycles, warnings and graph of [last], marked stale. The counts in
     * the notes are those of the graph, after `Graph of sample <n>`: none if no sample was taken.
     */
    fun failed(seq: Long, source: String, reason: String, last: ViewState): ViewState = last.copy(
        seq = seq,
        status = Status.ERROR,
        headline = "NO DATA: " + Text.value(reason),
        notes = listOf("Sample $seq", Text.value(source)) + graphNotes(last),
        stale = true,
    )

    // After the two notes of the sample. A failed state already says where its graph comes from.
    private fun graphNotes(last: ViewState): List<String> = when (last.status) {
        Status.STARTING, Status.ERROR -> last.notes.drop(2)
        else -> listOf("Graph of sample ${last.seq}") + last.notes.drop(2)
    }

    private fun headline(status: Status, report: Report): String = when (status) {
        Status.DEADLOCK -> "DEADLOCK: ${Text.count(report.deadlocks.size, "cycle")}, " +
            "confirmed in ${Text.count(lowest(report.deadlocks), "sample")}"
        Status.PENDING -> "Possible deadlock: ${Text.count(report.unconfirmed.size, "cycle")}, " +
            "seen in ${lowest(report.unconfirmed)} of ${report.confirmAfter} samples"
        else -> "OK: no deadlock"
    }

    private fun lowest(deadlocks: List<Deadlock>): Int = deadlocks.minOf { it.confirmedInSamples }

    private fun notes(seq: Long, source: String, analysis: Analysis, graph: BuiltGraph): List<String> {
        val open = analysis.waits.count { it.open != null }
        val sources = analysis.snapshot.sources
        val read = listOf("threads" to sources.threads, "channels" to sources.channels, "fds" to sources.fds)
        return listOf(
            "Sample $seq",
            Text.value(source),
            "${Text.count(graph.processes, "process", "processes")}, ${Text.count(graph.threads, "thread")}",
            "${Text.count(analysis.waits.size, "blocking wait")}, $open open",
        ) + read.filter { it.second != SourceStatus.OK }.map { "${it.first}: ${it.second.name.lowercase()}" } +
            listOfNotNull(graph.cut)
    }
}

/**
 * The cycles of a report as the panel lists them: the confirmed ones, then the others, at most
 * [MAX_CYCLES], with the titles and lines that `check` prints.
 */
internal object CycleViews {
    const val MAX_CYCLES = 20
    const val MAX_LINES = 20

    /** [ids]: the nodes of the graph, for the members of each cycle. */
    fun of(report: Report, ids: Set<String>): List<CycleView> {
        val confirmed = report.deadlocks.asSequence().mapIndexed { i, deadlock ->
            Titled(true, "Cycle ${i + 1}, in ${seen(deadlock.confirmedInSamples)}", deadlock)
        }
        val unconfirmed = report.unconfirmed.asSequence().mapIndexed { i, deadlock ->
            val seen = "${deadlock.confirmedInSamples} of ${report.confirmAfter} samples"
            Titled(false, "Unconfirmed cycle ${i + 1}, in $seen", deadlock)
        }
        val shown = (confirmed + unconfirmed).take(MAX_CYCLES)
        val list = shown.mapIndexed { k, titled -> view("c${k + 1}", titled, ids) }.toList()
        val more = report.deadlocks.size + report.unconfirmed.size - list.size
        return if (more > 0) {
            val title = "and ${Text.count(more, "more cycle")}"
            val hiddenConfirmed = report.deadlocks.size > MAX_CYCLES
            list + CycleView("c${list.size + 1}", hiddenConfirmed, title, NONE, NONE, NONE, NONE, false)
        } else {
            list
        }
    }

    private fun view(id: String, titled: Titled, ids: Set<String>): CycleView {
        val deadlock = titled.deadlock
        val explanation = deadlock.explanation
        // One line per thread, then the closing line.
        val why = if (explanation.isEmpty()) {
            NONE
        } else {
            Text.capped(explanation.subList(0, explanation.size - 1), MAX_LINES) { it } + Text.line(explanation.last())
        }
        return CycleView(
            id = id,
            confirmed = titled.confirmed,
            title = Text.line(titled.title),
            threads = Text.capped(deadlock.cycle, MAX_LINES, ThreadLine::of),
            victims = Text.capped(deadlock.victims, MAX_LINES, ThreadLine::of),
            why = why,
            members = deadlock.cycle.map { ViewGraph.threadId(it.pid, it.tid) }.filter { it in ids },
            messagePassing = deadlock.cycle.any { it.state == ThreadState.SEND || it.state == ThreadState.REPLY },
        )
    }

    // As check prints it.
    private fun seen(samples: Int): String = if (samples == 1) "1 sample" else "$samples consecutive samples"

    private class Titled(val confirmed: Boolean, val title: String, val deadlock: Deadlock)

    private val NONE = emptyList<String>()
}
