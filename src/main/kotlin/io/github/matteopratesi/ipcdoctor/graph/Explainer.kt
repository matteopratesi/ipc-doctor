// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.model.ThreadState
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.pidin.PidinText

/**
 * Why the threads of a cycle cannot go on: one line per thread, then a closing line. Names
 * from the target pass through [PidinText.printable]. The work for a line does not grow with
 * the number of threads it names.
 */
internal class Why(private val graph: WaitGraph) {
    fun lines(cycle: IntArray): List<String> {
        val processes = cycle.map { graph.nodes[it].process }.distinct().size
        val closing = when {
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

    private fun toProcess(node: Int, who: String, server: Int): String {
        val s = name(server)
        val list = blocked(node, server)
        return if (graph.nodes[node].thread.state == ThreadState.REPLY) {
            "$who waits for a reply from $s. Every thread of $s that could send it is blocked: $list."
        } else {
            "$who sends to $s and no thread of $s receives. Every other thread of $s is blocked: $list."
        }
    }

    // The threads of [server] in a blocking wait, [node] left out: the first few, then a count.
    private fun blocked(node: Int, server: Int): String {
        val members = graph.members
        val total = members.size(server) - if (graph.nodes[node].process == server) 1 else 0
        val shown = ArrayList<String>(MAX_LISTED)
        var i = 0
        while (shown.size < MAX_LISTED && i < members.size(server)) {
            val member = members[server, i++]
            if (member != node) shown += "thread ${graph.nodes[member].tid} (${graph.nodes[member].thread.state})"
        }
        val more = total - shown.size
        return shown.joinToString(", ") + if (more > 0) " and $more more" else ""
    }

    private fun name(process: Int): String =
        graph.processes[process].name.ifEmpty { "pid ${graph.processes[process].pid}" }

    private companion object {
        const val MAX_LISTED = 5
    }
}
