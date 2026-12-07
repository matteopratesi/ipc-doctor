// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.model.ThreadState
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import java.util.IdentityHashMap

/**
 * Why the threads of a cycle cannot go on, for the model: one line per thread, then a closing
 * line. A server with threads out of the blocking waits is the limit of rule 11: the closing line
 * then points to docs/MODEL.md. Names from the target pass through [PidinText.printable]. The
 * work for a line does not grow with the number of threads or channels it names.
 */
internal class Why(private val graph: WaitGraph) {
    // Text kept for each server, and for each set of channels.
    private val othersText = HashMap<Int, String>()
    private val channelsText = IdentityHashMap<Set<Int>, String>()

    fun lines(cycle: IntArray): List<String> {
        val processes = cycle.map { graph.nodes[it].process }.distinct().size
        val limit = cycle.any { node ->
            (graph.outcomes[node] as? Outcome.ToProcess)?.let { others(it.process) } != null
        }
        val closing = when {
            limit -> "Threads in other states are not followed and may still end a wait: " +
                "see the limits in docs/MODEL.md."
            cycle.size == 1 -> "This thread stays blocked until its process is stopped."
            processes == 1 -> "These threads stay blocked until the process is stopped."
            else -> "These threads stay blocked until one of the processes is stopped."
        }
        return cycle.map { PidinText.printable(line(it)) } + closing
    }

    private fun line(node: Int): String {
        val n = graph.nodes[node]
        val who = "${name(n.process)} thread ${n.tid}"
        return when (val outcome = graph.outcomes[node]) {
            is Outcome.ToThread -> toThread(node, who, outcome.node)
            is Outcome.ToProcess -> toProcess(node, who, outcome.process)
            // Not reached: each thread of a cycle has a wait that other threads can end.
            else -> "$who is blocked."
        }
    }

    private fun toThread(node: Int, who: String, target: Int): String {
        val waiting = graph.nodes[node]
        val other = graph.nodes[target]
        val held = "thread ${other.tid}" + if (other.process == waiting.process) "" else " of ${name(other.process)}"
        return when (waiting.thread.state) {
            ThreadState.MUTEX -> {
                val mutex = "$who waits for mutex ${(waiting.thread.wait as? Wait.OnMutex)?.addr}"
                val owner = if (target == node) "which it holds itself" else "held by $held (${other.thread.state})"
                "$mutex, $owner."
            }
            ThreadState.JOIN -> "$who waits for thread ${other.tid} (${other.thread.state}) to end."
            else -> "$who sends to its own process, which has no other thread."
        }
    }

    // Rule 11: the threads of the server in a blocking wait, then those out of them.
    private fun toProcess(node: Int, who: String, server: Int): String {
        val n = graph.nodes[node]
        val s = name(server)
        val wait = if (n.thread.state == ThreadState.REPLY) {
            "$who waits for a reply from $s."
        } else {
            // Rule 10 did not apply: no thread of the server is in RECEIVE on the channel.
            val chids = (n.thread.wait as? Wait.OnProcess)?.let { graph.channels.sendChannels(n.process, server, it) }
            val on = when {
                chids == null -> ""
                chids.size == 1 -> " on it"
                else -> " on them"
            }
            "$who sends to $s${chids?.let(::channels).orEmpty()}, and no thread of $s is in RECEIVE$on."
        }
        val threads = if (n.process == server) "Other threads" else "Threads"
        val others = others(server)?.let { " Threads of $s in other states: $it." }.orEmpty()
        return "$wait $threads of $s in SEND, REPLY, MUTEX or JOIN: ${blocked(node, server)}.$others"
    }

    // The threads of [server] in a blocking wait, [node] left out.
    private fun blocked(node: Int, server: Int): String {
        val members = graph.members
        val total = members.size(server) - if (graph.nodes[node].process == server) 1 else 0
        val shown = ArrayList<String>(MAX_LISTED)
        var i = 0
        while (shown.size < MAX_LISTED && i < members.size(server)) {
            val member = members[server, i++]
            if (member != node) shown += thread(member)
        }
        return listed(shown, total)
    }

    // The threads of [server] out of the blocking waits, or null without any.
    private fun others(server: Int): String? {
        val total = graph.threadCount(server) - graph.members.size(server)
        if (total == 0) return null
        return othersText.getOrPut(server) {
            val shown = graph.threadsOf(server).asSequence().filter { !graph.nodes[it].hard }.take(MAX_LISTED)
            listed(shown.map(::thread).toList(), total)
        }
    }

    // The channels that a SEND may be on.
    private fun channels(chids: Set<Int>): String = if (chids.size == 1) {
        " on channel ${chids.single()}"
    } else {
        channelsText.getOrPut(chids) {
            " on one of channels " + listed(IntOrder.smallest(chids, MAX_LISTED).map { "$it" }, chids.size)
        }
    }

    private fun thread(node: Int): String = "thread ${graph.nodes[node].tid} (${graph.nodes[node].thread.state})"

    // The first few, then a count.
    private fun listed(shown: List<String>, total: Int): String {
        val more = total - shown.size
        return shown.joinToString(", ") + if (more > 0) " and $more more" else ""
    }

    private fun name(process: Int): String =
        graph.processes[process].name.ifEmpty { "pid ${graph.processes[process].pid}" }

    private companion object {
        const val MAX_LISTED = 5
    }
}

/**
 * The text of a report, as `check` prints it. Each list shows the first [MAX_LISTED] threads,
 * then a count; the JSON has them all. Names from the target pass through [PidinText.printable].
 */
object Explainer {
    const val MAX_LISTED = 20

    fun text(report: Report): String = lines(report).joinToString("\n", postfix = "\n") { PidinText.printable(it) }

    /** The lines of [text] before [PidinText.printable]: as many, each as long. */
    internal fun lines(report: Report): List<String> {
        val lines = ArrayList<String>()
        lines += when (report.verdict) {
            Verdict.DEADLOCK -> "DEADLOCK: ${count(report.deadlocks.size, "cycle")}"
            Verdict.OK -> "OK: no deadlock in ${count(report.samples, "sample")}"
            Verdict.ERROR -> "ERROR: ${report.error.orEmpty()}"
        }
        for ((i, deadlock) in report.deadlocks.withIndex()) {
            val samples = deadlock.confirmedInSamples
            val seen = if (samples == 1) "1 sample" else "$samples consecutive samples"
            cycle(lines, "Cycle ${i + 1}, in $seen:", deadlock)
        }
        for ((i, deadlock) in report.unconfirmed.withIndex()) {
            val seen = "${deadlock.confirmedInSamples} of ${report.confirmAfter} samples"
            cycle(lines, "Unconfirmed cycle ${i + 1}, in $seen:", deadlock)
        }
        if (report.verdict == Verdict.OK) waits(lines, report)
        if (report.unconfirmed.isNotEmpty()) lines += listOf("", "Run the check again to confirm.")
        return lines
    }

    private fun cycle(lines: MutableList<String>, title: String, deadlock: Deadlock) {
        lines += listOf("", title)
        list(lines, deadlock.cycle, ThreadLine::of)
        if (deadlock.victims.isNotEmpty()) {
            lines += "Blocked behind it:"
            list(lines, deadlock.victims, ThreadLine::of)
        }
        lines += "Why:"
        // One line per thread, then the closing line.
        list(lines, deadlock.explanation.dropLast(1)) { it }
        deadlock.explanation.lastOrNull()?.let { lines += "  $it" }
    }

    // The open waits. With unconfirmed cycles, the waits of their threads are listed with them.
    private fun waits(lines: MutableList<String>, report: Report) {
        val open = report.waits.filter { it.open != null }
        val title = if (report.unconfirmed.isEmpty()) "Blocking waits" else "Other blocking waits"
        if (report.unconfirmed.isNotEmpty()) lines += ""
        lines += if (open.isEmpty()) "$title: none" else "$title: ${open.size}, all open:"
        list(lines, open) { "${ThreadLine.of(it)}: open, ${ThreadLine.reason(it)}" }
    }

    private fun <T> list(lines: MutableList<String>, items: List<T>, line: (T) -> String) {
        for (item in items.take(MAX_LISTED)) lines += "  ${line(item)}"
        if (items.size > MAX_LISTED) lines += "  ... and ${items.size - MAX_LISTED} more"
    }

    private fun count(n: Int, word: String): String = if (n == 1) "1 $word" else "$n ${word}s"
}

/** A thread as the text names it: `<process> <pid> thread <tid> "<name>": <STATE> on <target>`. */
internal object ThreadLine {
    fun of(wait: BlockedWait): String {
        val head = "${Names.of(wait.process, wait.pid)} thread ${wait.tid} \"${wait.thread}\": ${wait.state}"
        return wait.on?.let { "$head on ${target(wait, it)}" } ?: head
    }

    fun reason(wait: BlockedWait): String {
        val server = server(wait.on)
        return when (OpenReason.entries.firstOrNull { it.code == wait.open }) {
            OpenReason.TARGET_UNKNOWN -> "the Blocked value could not be read"
            OpenReason.OWNER_UNKNOWN -> "the mutex owner could not be read"
            OpenReason.OWNER_MISSING -> "the mutex owner is not in the thread list"
            OpenReason.THREAD_MISSING -> "the joined thread is not in the thread list"
            OpenReason.PROCESS_MISSING -> "the server is not in the thread list"
            OpenReason.PROCESS_PARTIAL -> "the thread list of $server is incomplete"
            OpenReason.SERVER_RUNNABLE -> "a thread of $server is RUNNING or READY"
            OpenReason.RECEIVER_READY -> "a thread of $server is in RECEIVE on the channel"
            OpenReason.NO_BLOCKED_SERVER_THREAD -> "no thread of $server is in SEND, REPLY, MUTEX or JOIN"
            OpenReason.RESOLVER_LIVE -> "a thread it waits for is not blocked"
            null -> wait.open.orEmpty()
        }
    }

    private fun target(wait: BlockedWait, on: Target): String = when (wait.state) {
        ThreadState.MUTEX -> "mutex ${on.mutex.orEmpty()}" + owner(wait, on)
        ThreadState.JOIN -> "thread ${on.tid}" + quoted(on.thread)
        else -> Names.of(on.process, on.pid) + on.chid?.let { ", channel $it" }.orEmpty() + queues(on)
    }

    private fun owner(wait: BlockedWait, on: Target): String = on.tid?.let { tid ->
        val other = on.pid?.takeIf { it != wait.pid }?.let { " of ${Names.of(on.process, it)}" }.orEmpty()
        " held by thread $tid${quoted(on.thread)}$other"
    }.orEmpty()

    private fun queues(on: Target): String {
        val known = on.sendQ != null && on.receiveQ != null && on.replyQ != null
        return if (known) " (SendQ ${on.sendQ}, ReceiveQ ${on.receiveQ}, ReplyQ ${on.replyQ})" else ""
    }

    private fun quoted(name: String?): String = name?.let { " \"$it\"" }.orEmpty()

    private fun server(on: Target?): String =
        on?.process?.ifEmpty { null } ?: on?.pid?.let { "pid $it" } ?: "the server"
}
