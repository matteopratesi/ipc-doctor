// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.graph.Analysis
import io.github.matteopratesi.ipcdoctor.graph.BlockedWait
import io.github.matteopratesi.ipcdoctor.graph.Names
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.ThreadIndex
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.ThreadState

/** What a thread is to the view, from the cycles of a report. */
internal enum class Role { CYCLE, VICTIM, UNCONFIRMED_CYCLE, UNCONFIRMED_VICTIM }

/**
 * What the waits of an analysis involve. A thread is involved if it waits, or if it owns a mutex
 * or is joined by a thread that waits. A process is active if it has an involved thread or serves
 * a SEND or a REPLY.
 */
internal class Involved(analysis: Analysis) {
    val threads = HashSet<Long>()
    val processes = HashSet<Int>()

    /** Owners of a mutex and joined threads. */
    val targets = HashSet<Long>()

    /** The processes that wait, or that a wait names. */
    val named = HashSet<Int>()

    init {
        for (wait in analysis.waits) {
            threads += ThreadIndex.key(wait.pid, wait.tid)
            processes += wait.pid
            named += wait.pid
            wait.on?.pid?.let { named += it }
            target(wait)
        }
    }

    private fun target(wait: BlockedWait) {
        val pid = wait.on?.pid ?: return
        val tid = wait.on.tid
        when (wait.state) {
            ThreadState.MUTEX, ThreadState.JOIN -> if (tid != null) {
                val key = ThreadIndex.key(pid, tid)
                targets += key
                threads += key
                processes += pid
            }
            else -> processes += pid
        }
    }
}

/** The role of each thread in the cycles of a report. */
internal class Roles(report: Report) {
    private val roles = HashMap<Long, Role>()

    init {
        // The least important first: a later role replaces an earlier one.
        for (deadlock in report.unconfirmed) put(deadlock.victims, Role.UNCONFIRMED_VICTIM)
        for (deadlock in report.unconfirmed) put(deadlock.cycle, Role.UNCONFIRMED_CYCLE)
        for (deadlock in report.deadlocks) put(deadlock.victims, Role.VICTIM)
        for (deadlock in report.deadlocks) put(deadlock.cycle, Role.CYCLE)
    }

    fun of(pid: Int, tid: Int): Role? = roles[ThreadIndex.key(pid, tid)]

    private fun put(threads: List<BlockedWait>, role: Role) {
        for (thread in threads) roles[ThreadIndex.key(thread.pid, thread.tid)] = role
    }
}

/**
 * The processes that were active and the threads that were involved in earlier samples and are
 * still in the thread list, with the same pid and tid. They stay in the default view when their
 * wait ends, so that the graph does not jump. A process with no thread drawn and no wait pointing
 * to it leaves after [KEEP_EMPTY] such samples in a row. Immutable.
 *
 * @property empty for each of those processes, the samples in a row so far.
 */
internal class Drawn private constructor(
    private val processes: Set<Int>,
    private val threads: Set<Long>,
    private val empty: Map<Int, Int>,
) {
    fun process(pid: Int): Boolean = pid in processes

    fun thread(pid: Int, tid: Int): Boolean = ThreadIndex.key(pid, tid) in threads

    /** Adds what [analysis] involves, and leaves out what its thread list no longer has. */
    fun next(analysis: Analysis): Drawn {
        val involved = Involved(analysis)
        val listed = HashSet<Int>()
        val threads = HashSet<Long>()
        // The processes with a thread drawn.
        val full = HashSet<Int>()
        for (process in analysis.snapshot.processes) {
            if (THREADS !in process.seenIn) continue
            listed += process.pid
            for (thread in process.threads) {
                val key = ThreadIndex.key(process.pid, thread.tid)
                if (key in this.threads || key in involved.threads) {
                    threads += key
                    full += process.pid
                }
            }
        }
        val processes = involved.processes.filterTo(HashSet()) { it in listed }
        val empty = HashMap<Int, Int>()
        for (pid in this.processes) {
            if (pid !in listed || pid in processes) continue
            val count = if (pid in full) 0 else this.empty.getOrDefault(pid, 0) + 1
            if (count < KEEP_EMPTY) {
                processes += pid
                if (count > 0) empty[pid] = count
            }
        }
        return Drawn(processes, threads, empty)
    }

    companion object {
        const val THREADS = "threads"

        // Fewer samples would make the graph jump at each request to a slow server.
        const val KEEP_EMPTY = 10
        val NONE = Drawn(emptySet(), emptySet(), emptyMap())
    }
}

/**
 * The classes of an element: its kind, then one of deadlock, victim, unconfirmed and open, or victim
 * and unconfirmed for a thread behind an unconfirmed cycle, then the others.
 */
internal object Classes {
    fun thread(role: Role?, wait: BlockedWait?, state: String, idle: Boolean): String = listOfNotNull(
        "thread",
        mark(role, wait),
        "soft".takeIf { state == ThreadState.CONDVAR || state == ThreadState.SEM },
        "idle".takeIf { idle },
    ).joinToString(" ")

    fun edge(wait: BlockedWait, role: Role?): String =
        listOfNotNull(wait.state.lowercase(), mark(role, wait)).joinToString(" ")

    /**
     * For a process, from the roles of its threads: deadlock with a thread in a confirmed cycle, then
     * unconfirmed with one in another cycle, then victim with one behind a cycle. [below]: on the
     * ring, under its centre, with the title under the box.
     */
    fun process(roles: Collection<Role>, partial: Boolean, below: Boolean, idle: Boolean): String {
        val mark = when {
            Role.CYCLE in roles -> "deadlock"
            Role.UNCONFIRMED_CYCLE in roles -> "unconfirmed"
            Role.VICTIM in roles || Role.UNCONFIRMED_VICTIM in roles -> "victim"
            else -> null
        }
        return listOfNotNull(
            "process",
            mark,
            "partial".takeIf { partial },
            "below".takeIf { below },
            "idle".takeIf { idle },
        ).joinToString(" ")
    }

    private fun mark(role: Role?, wait: BlockedWait?): String? = when (role) {
        Role.CYCLE -> "deadlock"
        Role.VICTIM -> "victim"
        Role.UNCONFIRMED_CYCLE -> "unconfirmed"
        Role.UNCONFIRMED_VICTIM -> "victim unconfirmed"
        null -> "open".takeIf { wait?.open != null }
    }
}

/**
 * The nodes kept within [ViewGraph.MAX_PROCESSES] and [ViewGraph.MAX_THREADS]. Threads are taken in
 * this order: confirmed cycles, unconfirmed cycles, victims, other waits that are not open, open
 * waits, owners of a mutex and joined threads, threads drawn before, the others; each group by pid
 * and tid. A thread brings its process. The processes left come next: active or drawn before first,
 * then the others, by pid. No sort: the index is in pid and tid order, and the groups are counted.
 */
internal class Selection(private val index: ThreadIndex, private val drawable: BooleanArray) {
    val processes = BooleanArray(index.processes.size)
    val threads = BooleanArray(index.nodes.size)
    var keptProcesses = 0
        private set
    var keptThreads = 0
        private set

    /** [rank] of a thread from 0 to [RANKS] - 1; [first] says which processes to take first. */
    fun run(rank: (Int) -> Int, first: (Int) -> Boolean) {
        val groups = List(RANKS) { ArrayList<Int>() }
        for (p in index.processes.indices) {
            if (drawable[p]) for (node in index.nodesOf(p)) groups[rank(node)] += node
        }
        for (group in groups) for (node in group) take(node)
        for (pass in listOf(true, false)) {
            for (p in index.processes.indices) {
                if (drawable[p] && first(p) == pass && !processes[p] && keptProcesses < ViewGraph.MAX_PROCESSES) {
                    processes[p] = true
                    keptProcesses++
                }
            }
        }
    }

    private fun take(node: Int) {
        val p = index.nodes[node].process
        if (keptThreads < ViewGraph.MAX_THREADS && (processes[p] || keptProcesses < ViewGraph.MAX_PROCESSES)) {
            if (!processes[p]) {
                processes[p] = true
                keptProcesses++
            }
            threads[node] = true
            keptThreads++
        }
    }

    companion object {
        const val RANKS = 8
    }
}

/**
 * The graph of one sample: a node for each process of the thread list and for each of its threads,
 * and an edge for each wait whose two ends are nodes. The pidin that took the sample is left out.
 * Elements that neither the waits of this sample nor those of earlier ones involve have the class
 * idle: the default view leaves them out.
 *
 * @property processes the processes that can be drawn, before the cut.
 * @property threads their threads, before the cut.
 * @property cut the note that says what was left out, or null.
 */
internal class BuiltGraph(val view: GraphView, val processes: Int, val threads: Int, val cut: String?)

/** The positions of the nodes in the default view and in the view of every process. */
private class Placements(val active: GraphLayout.Placed, val all: GraphLayout.Placed)

internal class ViewGraph private constructor(private val analysis: Analysis, report: Report, private val drawn: Drawn) {
    private val index = ThreadIndex(analysis.snapshot)
    private val involved = Involved(analysis)
    private val roles = Roles(report)
    private val ends = EdgeEnds(index)
    private val waits = HashMap<Long, BlockedWait>()

    // The threads in a cycle of their own, as the analysis finds them. For a SEND, rule 12 of
    // docs/MODEL.md: the only thread of a process sends to it.
    private val alone = analysis.cycles.mapNotNullTo(HashSet()) { cycle ->
        cycle.threads.singleOrNull()?.let { ThreadIndex.key(it.pid, it.tid) }
    }
    private val drawable = BooleanArray(index.processes.size) { drawable(index.processes[it]) }
    private val idleProcess = BooleanArray(index.processes.size) {
        index.processes[it].pid.let { pid -> pid !in involved.processes && !drawn.process(pid) }
    }
    private val idleThread = BooleanArray(index.nodes.size) {
        index.nodes[it].let { n -> ThreadIndex.key(n.pid, n.tid) !in involved.threads && !drawn.thread(n.pid, n.tid) }
    }

    init {
        for (wait in analysis.waits) waits[ThreadIndex.key(wait.pid, wait.tid)] = wait
    }

    private fun build(): BuiltGraph {
        val selection = Selection(index, drawable)
        selection.run(::rank) { !idleProcess[it] }
        val placed = place(selection)
        val nodes = ArrayList<NodeView>()
        for (p in index.processes.indices) {
            if (selection.processes[p]) nodes += processNode(p, placed)
            for (node in index.nodesOf(p)) if (selection.threads[node]) nodes += threadNode(node, placed)
        }
        val ids = nodes.mapTo(HashSet()) { it.data.id }
        val edges = analysis.waits.mapNotNull { wait ->
            target(wait)?.takeIf { it in ids && id(wait) in ids }?.let { edge(wait, it) }
        }
        val processes = drawable.count { it }
        val threads = index.processes.indices.sumOf { if (drawable[it]) index.threadCount(it) else 0 }
        val cut = if (selection.keptThreads < threads || selection.keptProcesses < processes) {
            "Graph cut: ${selection.keptThreads} of $threads threads drawn" +
                if (selection.keptProcesses < processes) ", ${selection.keptProcesses} of $processes processes" else ""
        } else {
            null
        }
        val view = GraphView(LayoutKeys(placed.active.key, placed.all.key), nodes, edges)
        return BuiltGraph(view, processes, threads, cut)
    }

    // A box for each process drawn, by pid, with its threads drawn, by tid. The default view leaves
    // out the idle ones; the view of every process puts them on shelves, under the ring of the others.
    private fun place(selection: Selection): Placements {
        val all = ArrayList<GraphLayout.Box>()
        val active = ArrayList<GraphLayout.Box>()
        for (p in index.processes.indices) {
            if (!selection.processes[p]) continue
            val threads = index.nodesOf(p).filter { selection.threads[it] }
            val ids = threads.map { index.nodes[it].let { n -> threadId(n.pid, n.tid) } }
            val id = processId(index.processes[p].pid)
            all += GraphLayout.Box(id, ids)
            if (!idleProcess[p]) active += GraphLayout.Box(id, ids.filterIndexed { i, _ -> !idleThread[threads[i]] })
        }
        val ring = active.mapTo(HashSet()) { it.id }
        return Placements(GraphLayout.place(active, ring), GraphLayout.place(all, ring))
    }

    // In the thread list, and not the pidin that took the sample: a pidin that no wait names.
    private fun drawable(process: ProcessInfo): Boolean =
        Drawn.THREADS in process.seenIn && (process.name != PIDIN || process.pid in involved.named)

    private fun rank(node: Int): Int {
        val n = index.nodes[node]
        val key = ThreadIndex.key(n.pid, n.tid)
        val wait = waits[key]
        return when {
            roles.of(n.pid, n.tid) == Role.CYCLE -> 0
            roles.of(n.pid, n.tid) == Role.UNCONFIRMED_CYCLE -> 1
            roles.of(n.pid, n.tid) != null -> 2
            wait != null && wait.open == null -> 3
            wait != null -> 4
            key in involved.targets -> 5
            drawn.thread(n.pid, n.tid) -> 6
            else -> Selection.RANKS - 1
        }
    }

    private fun processNode(p: Int, placed: Placements): NodeView {
        val process = index.processes[p]
        val nodes = index.nodesOf(p)
        val threadRoles = nodes.mapNotNull { roles.of(process.pid, index.nodes[it].tid) }.toSet()
        val label = Labels.process(process)
        val detail = ViewDetail.process(process, nodes.map { index.nodes[it].thread })
        val id = processId(process.pid)
        val classes = Classes.process(threadRoles, process.partial, id in placed.active.below, idleProcess[p])
        return NodeView(NodeData(id, null, label, detail), classes, placed.active.at[id], placed.all.at.getValue(id))
    }

    private fun threadNode(node: Int, placed: Placements): NodeView {
        val n = index.nodes[node]
        val wait = waits[ThreadIndex.key(n.pid, n.tid)]
        val role = roles.of(n.pid, n.tid)
        val process = index.processes[n.process]
        val detail = ViewDetail.thread(process, n.thread, wait, role)
        val id = threadId(n.pid, n.tid)
        val data = NodeData(id, processId(n.pid), Labels.thread(n.thread), detail)
        val classes = Classes.thread(role, wait, n.thread.state, idleThread[node])
        return NodeView(data, classes, placed.active.at[id], placed.all.at.getValue(id))
    }

    // The id of the node a wait points to, or null if it does not point to a node. A SEND or a
    // REPLY to its own process points to its box, as for another process, unless the thread is a
    // cycle of its own: then to the thread itself.
    private fun target(wait: BlockedWait): String? {
        val on = wait.on ?: return null
        val pid = on.pid ?: return null
        return when (wait.state) {
            ThreadState.MUTEX -> on.tid?.let { threadId(pid, it) }
            ThreadState.JOIN -> on.tid?.let { threadId(wait.pid, it) }
            else -> if (pid == wait.pid && ThreadIndex.key(wait.pid, wait.tid) in alone) id(wait) else processId(pid)
        }
    }

    private fun edge(wait: BlockedWait, target: String): EdgeView {
        val role = roles.of(wait.pid, wait.tid)
        val detail = ViewDetail.edge(wait, role, ends)
        val data = EdgeData("w-${wait.pid}-${wait.tid}-$target", id(wait), target, Labels.edge(wait), detail)
        return EdgeView(data, Classes.edge(wait, role))
    }

    companion object {
        const val MAX_PROCESSES = 200
        const val MAX_THREADS = 400
        private const val PIDIN = "pidin"

        fun of(analysis: Analysis, report: Report, drawn: Drawn): BuiltGraph =
            ViewGraph(analysis, report, drawn).build()

        fun processId(pid: Int): String = "p-$pid"

        fun threadId(pid: Int, tid: Int): String = "t-$pid-$tid"

        private fun id(wait: BlockedWait): String = threadId(wait.pid, wait.tid)
    }
}

/** The labels of the nodes and edges, as the graph shows them. */
internal object Labels {
    /**
     * `audio-srv 6508566`, with ` (incomplete)` if a line of its thread list was left out. A long
     * name is cut, not the pid.
     */
    fun process(process: ProcessInfo): String {
        val suffix = if (process.partial) INCOMPLETE else ""
        val whole = Names.of(process.name, process.pid) + suffix
        val tail = " ${process.pid}$suffix"
        val cut = if (whole.length <= Text.MAX_LABEL) whole else process.name.take(Text.MAX_LABEL - tail.length) + tail
        return Text.label(cut)
    }

    /** The tid, then the name unless it is empty or the tid itself; the state on a second line. */
    fun thread(thread: ThreadInfo): String {
        val tid = "${thread.tid}"
        val head = if (thread.name.isEmpty() || thread.name == tid) tid else "$tid ${thread.name}"
        return Text.label(head) + "\n" + Text.label(thread.state)
    }

    /** The state, with ` ch <chid>` when the channel is known. */
    fun edge(wait: BlockedWait): String = Text.label(wait.state + (wait.on?.chid?.let { " ch $it" } ?: ""))

    private const val INCOMPLETE = " (incomplete)"
}
