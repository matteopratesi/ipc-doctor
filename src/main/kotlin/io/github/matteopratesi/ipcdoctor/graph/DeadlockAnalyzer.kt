// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.ThreadState
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.pidin.CappedWarnings
import io.github.matteopratesi.ipcdoctor.pidin.PidinText

/**
 * The blocking waits of one snapshot, the cycles among them and the threads blocked behind each cycle.
 *
 * @property waits every wait in SEND, REPLY, MUTEX or JOIN but those of the pidin that took the
 *   sample, by pid and tid. Those without [BlockedWait.open] are in a cycle or behind one.
 * @property cycles by their first thread.
 * @property warnings a SEND that no thread receives, to a server without blocked threads; the
 *   first [PidinText.MAX_WARNINGS], then a count.
 */
data class Analysis(
    val snapshot: Snapshot,
    val waits: List<BlockedWait>,
    val cycles: List<Cycle>,
    val warnings: List<String>,
)

/**
 * Threads that wait for each other: for the model, none can go on. docs/MODEL.md has its limits.
 *
 * @property threads by pid and tid.
 * @property victims blocked threads that wait, directly or not, for this cycle and for no nearer one.
 * @property explanation one line per thread of the cycle, then a closing line; empty if
 *   [DeadlockAnalyzer.analyze] did not explain the cycles.
 */
data class Cycle(val threads: List<BlockedWait>, val victims: List<BlockedWait>, val explanation: List<String>)

/**
 * Finds the blocked threads of a snapshot: those whose wait only threads blocked in turn can end.
 * The work grows linearly with the number of threads, without recursion. Pure: it reads only [Snapshot].
 */
object DeadlockAnalyzer {
    /** Without [explain], the same analysis with an empty [Cycle.explanation]. */
    fun analyze(snapshot: Snapshot, explain: Boolean = true): Analysis {
        val graph = WaitGraph.of(snapshot)
        val blocked = Fixpoint(graph).run()
        val cycles = Components(graph, blocked).cycles()
        val owners = Victims(graph, blocked, cycles).owners()
        return Results(graph, blocked, cycles, owners).analysis(explain)
    }
}

/** The largest set of threads whose wait only threads of the set can end. */
private class Fixpoint(private val graph: WaitGraph) {
    private val size = graph.nodes.size
    private val blocked = BooleanArray(size) {
        graph.outcomes[it] is Outcome.ToThread || graph.outcomes[it] is Outcome.ToProcess
    }
    private val queue = IntArray(size)
    private var tail = 0

    // A process whose waiting threads were released, once.
    private val swept = BooleanArray(graph.processes.size)

    fun run(): BooleanArray {
        for (node in 0 until size) if (!blocked[node]) queue[tail++] = node
        var head = 0
        while (head < tail) leave(queue[head++])
        return blocked
    }

    // [node] is not blocked: the threads that wait for it are not either.
    private fun leave(node: Int) {
        val waiters = graph.waiters
        for (i in 0 until waiters.size(node)) release(waiters[node, i])
        val process = graph.nodes[node].process
        if (graph.nodes[node].hard && !swept[process]) {
            swept[process] = true
            val clients = graph.clients
            for (i in 0 until clients.size(process)) release(clients[process, i])
        }
    }

    private fun release(node: Int) {
        if (blocked[node]) {
            blocked[node] = false
            queue[tail++] = node
        }
    }
}

/**
 * Cycles among the blocked threads: strongly connected components, found with Tarjan's
 * algorithm on an explicit stack. Process p is vertex `nodes + p`. Through a process a thread
 * may seem to reach itself; a component of one thread is a cycle only with an edge to itself.
 */
private class Components(private val graph: WaitGraph, private val blocked: BooleanArray) {
    private val nodes = graph.nodes.size
    private val vertices = nodes + graph.processes.size
    private val order = IntArray(vertices) { -1 }
    private val low = IntArray(vertices)
    private val onStack = BooleanArray(vertices)
    private val stack = IntArray(vertices)
    private var top = 0
    private val calls = IntArray(vertices)
    private val nextEdge = IntArray(vertices)
    private var depth = 0
    private var counter = 0

    // The cycle of each thread, or -1, and the number of threads of each cycle.
    private val cycleOf = IntArray(nodes) { -1 }
    private val sizes = ArrayList<Int>()

    fun cycles(): List<IntArray> {
        for (node in 0 until nodes) if (blocked[node] && order[node] < 0) visit(node)
        // One pass over the threads, which are in pid and tid order: so is each cycle, and the
        // cycles come in the order of their first thread.
        val cycles = arrayOfNulls<IntArray>(sizes.size)
        val filled = IntArray(sizes.size)
        val found = ArrayList<IntArray>(sizes.size)
        for (node in 0 until nodes) {
            val k = cycleOf[node]
            if (k >= 0) {
                val cycle = cycles[k] ?: IntArray(sizes[k]).also {
                    cycles[k] = it
                    found += it
                }
                cycle[filled[k]++] = node
            }
        }
        return found
    }

    private fun visit(root: Int) {
        enter(root)
        while (depth > 0) {
            val vertex = calls[depth - 1]
            val target = edge(vertex, nextEdge[vertex]++)
            when {
                target == NO_EDGE -> leave(vertex)
                target == SKIP -> Unit
                order[target] < 0 -> enter(target)
                onStack[target] -> low[vertex] = minOf(low[vertex], order[target])
            }
        }
    }

    private fun enter(vertex: Int) {
        order[vertex] = counter
        low[vertex] = counter
        counter++
        stack[top++] = vertex
        onStack[vertex] = true
        calls[depth++] = vertex
        nextEdge[vertex] = 0
    }

    private fun leave(vertex: Int) {
        depth--
        if (depth > 0) {
            val parent = calls[depth - 1]
            low[parent] = minOf(low[parent], low[vertex])
        }
        if (low[vertex] == order[vertex]) component(vertex)
    }

    // Once popped, the component is still in stack, from top until end.
    private fun component(root: Int) {
        val end = top
        var threads = 0
        var thread = -1
        do {
            val vertex = stack[--top]
            onStack[vertex] = false
            if (vertex < nodes) {
                threads++
                thread = vertex
            }
        } while (vertex != root)
        val self = threads == 1 && graph.outcomes[thread] == Outcome.ToThread(thread)
        if (threads > 1 || self) {
            for (i in top until end) if (stack[i] < nodes) cycleOf[stack[i]] = sizes.size
            sizes += threads
        }
    }

    // Edge [i] of [vertex]: a vertex, SKIP for a thread that is not blocked, or NO_EDGE after the last.
    private fun edge(vertex: Int, i: Int): Int {
        val members = graph.members
        val process = vertex - nodes
        return when {
            process >= 0 && i < members.size(process) -> members[process, i].takeIf { blocked[it] } ?: SKIP
            process >= 0 || i > 0 -> NO_EDGE
            else -> when (val outcome = graph.outcomes[vertex]) {
                is Outcome.ToThread -> outcome.node
                is Outcome.ToProcess -> nodes + outcome.process
                else -> NO_EDGE
            }
        }
    }

    private companion object {
        const val NO_EDGE = -1
        const val SKIP = -2
    }
}

/**
 * The cycle that each blocked thread is behind: a breadth-first visit backwards from all the
 * cycles at once. The nearest cycle wins; on a tie, the one that comes first.
 */
private class Victims(
    private val graph: WaitGraph,
    private val blocked: BooleanArray,
    private val cycles: List<IntArray>,
) {
    private val owner = IntArray(graph.nodes.size) { -1 }
    private val queue = IntArray(graph.nodes.size)
    private var tail = 0
    private val expanded = BooleanArray(graph.processes.size)

    fun owners(): IntArray {
        for ((k, cycle) in cycles.withIndex()) for (node in cycle) mark(node, k)
        var head = 0
        while (head < tail) spread(queue[head++])
        return owner
    }

    // The threads that wait for [node]: those waiting for it alone, and the clients of its process.
    private fun spread(node: Int) {
        val k = owner[node]
        val waiters = graph.waiters
        for (i in 0 until waiters.size(node)) mark(waiters[node, i], k)
        val process = graph.nodes[node].process
        if (!expanded[process]) {
            expanded[process] = true
            val clients = graph.clients
            for (i in 0 until clients.size(process)) mark(clients[process, i], k)
        }
    }

    private fun mark(node: Int, k: Int) {
        if (blocked[node] && owner[node] < 0) {
            owner[node] = k
            queue[tail++] = node
        }
    }
}

/** The waits, the cycles with their victims, and the warnings, as [Analysis] holds them. */
private class Results(
    private val graph: WaitGraph,
    private val blocked: BooleanArray,
    private val cycles: List<IntArray>,
    private val owners: IntArray,
) {
    private val targets = Targets(graph)
    private val waits = arrayOfNulls<BlockedWait>(graph.nodes.size)

    fun analysis(explain: Boolean): Analysis {
        for ((node, outcome) in graph.outcomes.withIndex()) {
            if (outcome != Outcome.Free && outcome != Outcome.Collector) waits[node] = wait(node, outcome)
        }
        val inCycle = BooleanArray(graph.nodes.size)
        for (cycle in cycles) for (node in cycle) inCycle[node] = true
        // Each blocked thread has an owner; those outside the cycles are the victims.
        val victims = List(cycles.size) { ArrayList<BlockedWait>() }
        for (node in graph.nodes.indices) {
            val wait = waits[node]
            if (owners[node] >= 0 && !inCycle[node] && wait != null) victims[owners[node]] += wait
        }
        val why = Why(graph)
        val list = cycles.mapIndexed { k, cycle ->
            Cycle(cycle.map { waits[it] }.filterNotNull(), victims[k], if (explain) why.lines(cycle) else emptyList())
        }
        val all = waits.filterNotNull()
        val warnings = CappedWarnings { "$it more SEND waits that no thread receives" }
        for (wait in all) if (unreceived(wait)) warnings.add { warning(wait) }
        return Analysis(graph.snapshot, all, list, warnings.toList())
    }

    private fun wait(node: Int, outcome: Outcome): BlockedWait {
        val n = graph.nodes[node]
        val open = when {
            outcome is Outcome.Open -> outcome.reason.code
            blocked[node] -> null
            else -> OpenReason.RESOLVER_LIVE.code
        }
        val process = graph.processes[n.process].name
        return BlockedWait(n.pid, process, n.tid, n.thread.name, n.thread.state, targets.of(node), open)
    }

    private fun unreceived(wait: BlockedWait): Boolean =
        wait.state == ThreadState.SEND && wait.open == OpenReason.NO_BLOCKED_SERVER_THREAD.code

    private fun warning(wait: BlockedWait): String {
        val server = wait.on?.let { Names.of(it.process, it.pid) }.orEmpty()
        val channel = wait.on?.chid?.let { ", channel $it" }.orEmpty()
        val client = Names.of(wait.process, wait.pid)
        return PidinText.printable("$client thread ${wait.tid}: SEND on $server$channel: no thread receives on it")
    }
}

/** The [Target] of each wait: server and channel, mutex and owner, or joined thread. */
private class Targets(private val graph: WaitGraph) {
    fun of(node: Int): Target? {
        val n = graph.nodes[node]
        val state = n.thread.state
        return when (val wait = n.thread.wait) {
            is Wait.OnProcess -> if (wait.kind.name == state) message(n, wait) else null
            is Wait.OnMutex -> if (state == ThreadState.MUTEX) mutex(wait) else null
            is Wait.OnThread -> if (state == ThreadState.JOIN) join(n, wait) else null
            else -> null
        }
    }

    private fun message(node: Node, wait: Wait.OnProcess): Target {
        val server = graph.process(wait.pid)
        val chid = server?.let { graph.channels.chid(node.process, it, wait) } ?: wait.chid
        val channel = if (server != null && chid != null) graph.channels.channel(server, chid) else null
        return Target(
            pid = wait.pid,
            process = name(server) ?: wait.name,
            chid = chid,
            sendQ = channel?.sendQ,
            receiveQ = channel?.receiveQ,
            replyQ = channel?.replyQ,
        )
    }

    private fun mutex(wait: Wait.OnMutex): Target {
        val pid = wait.ownerPid
        val tid = wait.ownerTid
        val owner = if (pid != null && tid != null) graph.node(pid, tid) else null
        return Target(
            pid = pid,
            process = pid?.let { name(graph.process(it)) },
            tid = tid,
            thread = owner?.let { graph.nodes[it].thread.name },
            mutex = wait.addr,
        )
    }

    private fun join(node: Node, wait: Wait.OnThread): Target {
        val joined = graph.node(node.pid, wait.tid)
        return Target(
            pid = node.pid,
            process = name(node.process),
            tid = wait.tid,
            thread = joined?.let { graph.nodes[it].thread.name },
        )
    }

    private fun name(process: Int?): String? = process?.let { graph.processes[it].name.ifEmpty { null } }
}

/** How a process is named in text: its name, or `pid <pid>` without one. */
internal object Names {
    fun of(name: String?, pid: Int?): String = when {
        !name.isNullOrEmpty() && pid != null -> "$name $pid"
        pid != null -> "pid $pid"
        else -> name.orEmpty()
    }
}
