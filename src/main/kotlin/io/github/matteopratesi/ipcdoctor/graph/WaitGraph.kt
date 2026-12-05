// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.model.ChannelInfo
import io.github.matteopratesi.ipcdoctor.model.Connection
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.ThreadState
import io.github.matteopratesi.ipcdoctor.model.Wait

/** Why a blocking wait is open. [code] is its value in the report. */
enum class OpenReason(val code: String) {
    TARGET_UNKNOWN("target-unknown"),
    OWNER_UNKNOWN("owner-unknown"),
    OWNER_MISSING("owner-missing"),
    THREAD_MISSING("thread-missing"),
    PROCESS_MISSING("process-missing"),
    PROCESS_PARTIAL("process-partial"),
    SERVER_RUNNABLE("server-runnable"),
    RECEIVER_READY("receiver-ready"),
    NO_BLOCKED_SERVER_THREAD("no-blocked-server-thread"),
    RESOLVER_LIVE("resolver-live"),
}

/** What a thread of the graph waits for. */
sealed interface Outcome {
    /** No blocking wait: the thread can go on. */
    data object Free : Outcome

    /** A wait of the pidin that took the sample: neither followed nor reported. */
    data object Collector : Outcome

    data class Open(val reason: OpenReason) : Outcome

    /** Only the thread [node] can end the wait. */
    data class ToThread(val node: Int) : Outcome

    /** Any thread of [process] in a blocking wait, other than the waiting one, can end the wait. */
    data class ToProcess(val process: Int) : Outcome
}

/** A thread of the graph. [process] is the index of its process in [WaitGraph.processes]. */
class Node(val process: Int, val pid: Int, val thread: ThreadInfo) {
    val tid: Int get() = thread.tid

    /** In SEND, REPLY, MUTEX or JOIN. */
    val hard: Boolean get() = thread.state in HARD_STATES

    companion object {
        val HARD_STATES = setOf(ThreadState.SEND, ThreadState.REPLY, ThreadState.MUTEX, ThreadState.JOIN)
        val RUNNABLE_STATES = setOf("RUNNING", "READY")
    }
}

/** Lists of ints, one per bucket, kept in one array. */
class IntLists internal constructor(private val start: IntArray, private val values: IntArray) {
    val total: Int get() = values.size

    fun size(bucket: Int): Int = start[bucket + 1] - start[bucket]

    operator fun get(bucket: Int, i: Int): Int = values[start[bucket] + i]

    internal companion object {
        /** The ints in 0 until [count] grouped by [bucketOf], in increasing order; a bucket below 0 drops the int. */
        fun group(buckets: Int, count: Int, bucketOf: (Int) -> Int): IntLists {
            val start = IntArray(buckets + 1)
            for (i in 0 until count) {
                val bucket = bucketOf(i)
                if (bucket >= 0) start[bucket + 1]++
            }
            for (bucket in 0 until buckets) start[bucket + 1] += start[bucket]
            val values = IntArray(start[buckets])
            val next = start.copyOf()
            for (i in 0 until count) {
                val bucket = bucketOf(i)
                if (bucket >= 0) values[next[bucket]++] = i
            }
            return IntLists(start, values)
        }
    }
}

/**
 * Orders by int keys with linear work: a check, then, if the keys are out of order, a stable LSD
 * radix sort, a byte per pass. Negative keys come before the others.
 */
internal object IntOrder {
    private const val BITS = 8
    private const val RADIX = 1 shl BITS

    /**
     * The indices of [keys] in groups, group g being from[g] until from[g + 1], each group in
     * increasing order of key; equal keys keep their order.
     */
    fun of(keys: IntArray, from: IntArray = intArrayOf(0, keys.size)): IntArray =
        if (inOrder(keys, from)) IntArray(keys.size) { it } else byGroup(byKey(keys), from)

    /** The [max] smallest of [values], in increasing order. Each value costs at most [max] steps. */
    fun smallest(values: Collection<Int>, max: Int): IntArray {
        val kept = IntArray(minOf(max, values.size))
        var size = 0
        for (value in values) {
            val full = size == kept.size
            if (!full || (size > 0 && value < kept[size - 1])) {
                // In its place; once full, the largest goes.
                var i = if (full) size - 1 else size++
                while (i > 0 && kept[i - 1] > value) {
                    kept[i] = kept[i - 1]
                    i--
                }
                kept[i] = value
            }
        }
        return kept
    }

    private fun inOrder(keys: IntArray, from: IntArray): Boolean {
        for (g in 0 until from.size - 1) {
            for (i in from[g] + 1 until from[g + 1]) if (keys[i - 1] > keys[i]) return false
        }
        return true
    }

    private fun byKey(keys: IntArray): IntArray {
        var order = IntArray(keys.size) { it }
        var next = IntArray(keys.size)
        val count = IntArray(RADIX + 1)
        for (shift in 0 until Int.SIZE_BITS step BITS) {
            count.fill(0)
            for (key in keys) count[digit(key, shift) + 1]++
            for (d in 1..RADIX) count[d] += count[d - 1]
            for (i in order) next[count[digit(keys[i], shift)]++] = i
            order = next.also { next = order }
        }
        return order
    }

    // Each index in the place of its group, in the order of [order].
    private fun byGroup(order: IntArray, from: IntArray): IntArray {
        val group = IntArray(order.size)
        for (g in 0 until from.size - 1) group.fill(g, from[g], from[g + 1])
        val next = from.copyOf()
        val grouped = IntArray(order.size)
        for (i in order) grouped[next[group[i]]++] = i
        return grouped
    }

    // The byte of [key] at [shift], with the sign bit flipped: negative keys come first.
    private fun digit(key: Int, shift: Int): Int = ((key xor Int.MIN_VALUE) ushr shift) and (RADIX - 1)
}

/**
 * The threads of a snapshot and what each one waits for. Edges come only from the thread list.
 * A thread that any of the blocked threads of a process can release has one edge to that
 * process, and the process one edge to each of its threads in a blocking wait: the number of
 * edges grows linearly with the number of threads.
 */
class WaitGraph private constructor(private val index: ThreadIndex) {
    val snapshot: Snapshot get() = index.snapshot

    /** Sorted by pid; a pid listed twice is kept once, the first time. */
    val processes: List<ProcessInfo> get() = index.processes

    /** Threads of processes with a thread list, sorted by pid and tid. */
    val nodes: List<Node> get() = index.nodes

    val channels = ChannelCandidates(index)

    /** One per node. */
    val outcomes: List<Outcome> = Rules(index, channels).let { rules -> nodes.indices.map(rules::outcome) }

    /** For each process, its threads in a blocking wait. */
    val members: IntLists = IntLists.group(processes.size, nodes.size) { if (nodes[it].hard) nodes[it].process else -1 }

    /** For each process, the threads whose wait goes to it. */
    val clients: IntLists = IntLists.group(processes.size, nodes.size) {
        (outcomes[it] as? Outcome.ToProcess)?.process ?: -1
    }

    /** For each node, the threads whose wait goes to it. */
    val waiters: IntLists = IntLists.group(nodes.size, nodes.size) { (outcomes[it] as? Outcome.ToThread)?.node ?: -1 }

    /** Edges kept: one from each waiting thread, one from a process to each of its threads in a blocking wait. */
    val edgeCount: Int get() = waiters.total + clients.total + members.total

    fun process(pid: Int): Int? = index.process(pid)

    fun node(pid: Int, tid: Int): Int? = index.node(pid, tid)

    /** The nodes of [process]. */
    fun threadsOf(process: Int): IntRange = index.nodesOf(process)

    fun threadCount(process: Int): Int = index.threadCount(process)

    companion object {
        fun of(snapshot: Snapshot): WaitGraph = WaitGraph(ThreadIndex(snapshot))
    }
}

/** Processes by pid and threads by pid and tid. */
internal class ThreadIndex(val snapshot: Snapshot) {
    private val processByPid = HashMap<Int, Int>()
    private val nodeByThread = HashMap<Long, Int>()
    val processes: List<ProcessInfo>
    val nodes: List<Node>

    // The nodes of process p are first[p] until first[p + 1].
    private val first: IntArray

    init {
        val input = snapshot.processes
        val processes = ArrayList<ProcessInfo>(input.size)
        for (i in IntOrder.of(IntArray(input.size) { input[it].pid })) {
            if (processByPid.putIfAbsent(input[i].pid, processes.size) == null) processes += input[i]
        }
        // The threads of all the processes in one array, those of process p from[p] until from[p + 1]:
        // one sort orders each process by tid.
        val from = IntArray(processes.size + 1)
        for ((p, process) in processes.withIndex()) from[p + 1] = from[p] + process.threads.size
        val tids = IntArray(from[processes.size])
        for ((p, process) in processes.withIndex()) {
            for ((j, thread) in process.threads.withIndex()) tids[from[p] + j] = thread.tid
        }
        val order = IntOrder.of(tids, from)
        val nodes = ArrayList<Node>(tids.size)
        first = IntArray(processes.size + 1)
        for ((p, process) in processes.withIndex()) {
            first[p] = nodes.size
            for (k in from[p] until from[p + 1]) {
                val thread = process.threads[order[k] - from[p]]
                if (nodeByThread.putIfAbsent(key(process.pid, thread.tid), nodes.size) == null) {
                    nodes += Node(p, process.pid, thread)
                }
            }
        }
        first[processes.size] = nodes.size
        this.processes = processes
        this.nodes = nodes
    }

    fun process(pid: Int): Int? = processByPid[pid]

    fun node(pid: Int, tid: Int): Int? = nodeByThread[key(pid, tid)]

    fun nodesOf(process: Int): IntRange = first[process] until first[process + 1]

    fun threadCount(process: Int): Int = first[process + 1] - first[process]

    companion object {
        fun key(high: Int, low: Int): Long = (high.toLong() shl Int.SIZE_BITS) or low.toUInt().toLong()
    }
}

/**
 * Rules 1-13 of docs/MODEL.md: what can end each blocking wait. Rules 9-11 use counts per
 * process, so that a server with many threads costs the same for each client.
 */
internal class Rules(private val index: ThreadIndex, private val channels: ChannelCandidates) {
    private val processes = index.processes
    private val runnable = IntArray(processes.size)
    private val hard = IntArray(processes.size)
    private val collector = BooleanArray(processes.size)

    init {
        for (node in index.nodes) {
            if (node.hard) hard[node.process]++
            if (node.thread.state in Node.RUNNABLE_STATES) runnable[node.process]++
        }
        for (p in processes.indices) collector[p] = isCollector(p)
    }

    fun outcome(i: Int): Outcome {
        val node = index.nodes[i]
        return when {
            !node.hard -> Outcome.Free
            collector[node.process] -> Outcome.Collector
            node.thread.state == ThreadState.MUTEX -> mutex(node.thread.wait as? Wait.OnMutex)
            node.thread.state == ThreadState.JOIN -> join(node, node.thread.wait as? Wait.OnThread)
            else -> message(i, node)
        }
    }

    // Rule 3 comes before the owner or the joined thread is looked up, as for SEND and REPLY:
    // no cycle goes through a process with a line left out.
    private fun mutex(wait: Wait.OnMutex?): Outcome {
        val pid = wait?.ownerPid
        val tid = wait?.ownerTid
        return when {
            wait == null -> Outcome.Open(OpenReason.TARGET_UNKNOWN)
            pid == null || tid == null -> Outcome.Open(OpenReason.OWNER_UNKNOWN)
            else -> thread(pid, tid, OpenReason.OWNER_MISSING)
        }
    }

    private fun join(node: Node, wait: Wait.OnThread?): Outcome = when (wait) {
        null -> Outcome.Open(OpenReason.TARGET_UNKNOWN)
        else -> thread(node.pid, wait.tid, OpenReason.THREAD_MISSING)
    }

    private fun thread(pid: Int, tid: Int, missing: OpenReason): Outcome {
        val process = index.process(pid)
        val target = index.node(pid, tid)
        return when {
            process != null && processes[process].partial -> Outcome.Open(OpenReason.PROCESS_PARTIAL)
            target == null -> Outcome.Open(missing)
            else -> Outcome.ToThread(target)
        }
    }

    // SEND and REPLY.
    private fun message(i: Int, node: Node): Outcome {
        val wait = (node.thread.wait as? Wait.OnProcess)?.takeIf { it.kind.name == node.thread.state }
        val server = wait?.let { index.process(it.pid) }
        return when {
            wait == null -> Outcome.Open(OpenReason.TARGET_UNKNOWN)
            server == null -> Outcome.Open(OpenReason.PROCESS_MISSING)
            processes[server].partial -> Outcome.Open(OpenReason.PROCESS_PARTIAL)
            index.threadCount(server) == 0 -> Outcome.Open(OpenReason.PROCESS_MISSING)
            else -> server(i, node, server, wait)
        }
    }

    // Rules 9-13. The waiting thread is in a blocking wait: it is neither runnable nor in RECEIVE.
    private fun server(i: Int, node: Node, server: Int, wait: Wait.OnProcess): Outcome {
        val send = wait.kind == Wait.OnProcess.Kind.SEND
        val own = node.process == server
        val others = hard[server] - if (own) 1 else 0
        return when {
            runnable[server] > 0 -> Outcome.Open(OpenReason.SERVER_RUNNABLE)
            send && channels.receiverReady(node.process, server, wait) -> Outcome.Open(OpenReason.RECEIVER_READY)
            others > 0 -> Outcome.ToProcess(server)
            // A send to its own channel by the only thread of the process.
            send && own && index.threadCount(server) == 1 -> Outcome.ToThread(i)
            else -> Outcome.Open(OpenReason.NO_BLOCKED_SERVER_THREAD)
        }
    }

    // The pidin that took the sample: each thread out of the blocking waits, or in REPLY on the process manager.
    private fun isCollector(p: Int): Boolean = processes[p].name == COLLECTOR && index.nodesOf(p).all {
        val thread = index.nodes[it].thread
        !index.nodes[it].hard || (thread.state == ThreadState.REPLY && (thread.wait as? Wait.OnProcess)?.pid == PROCNTO)
    }

    private companion object {
        const val COLLECTOR = "pidin"
        const val PROCNTO = 1
    }
}

/**
 * The channel of a SEND or a REPLY when the thread list does not give it: the channels of the
 * server with messages in the queue, narrowed to those that the client process is connected to.
 * Queues from a `pidin channels` with a line left out narrow nothing: the line may be the channel.
 * The same holds for the connections of a `pidin fds` with a line left out.
 * Results are kept per client process and server, so that the work stays linear.
 */
class ChannelCandidates internal constructor(private val index: ThreadIndex) {
    private val processes = index.processes
    private val sources = index.snapshot.sources
    private val byChid = HashMap<Long, ChannelInfo>()
    private val sendBase = arrayOfNulls<Set<Int>>(processes.size)
    private val replyBase = arrayOfNulls<Set<Int>>(processes.size)
    private val receiving = IntArray(processes.size)

    // Threads in RECEIVE without a chid: they count as on any channel.
    private val receivingAnywhere = IntArray(processes.size)
    private val receivingOn = HashMap<Long, Int>()
    private val narrowedSend = HashMap<Long, Set<Int>>()
    private val narrowedReply = HashMap<Long, Set<Int>>()
    private val ready = HashMap<Long, Boolean>()
    private val baseReady = HashMap<Int, Boolean>()
    private val connected = HashMap<Int, Map<Int, Set<Int>>>()

    init {
        for ((p, process) in processes.withIndex()) {
            for (channel in process.channels) byChid.putIfAbsent(ThreadIndex.key(p, channel.chid), channel)
            if (sources.channels == SourceStatus.OK && process.channels.isNotEmpty()) {
                sendBase[p] = process.channels.filter { it.sendQ > 0 }.map { it.chid }.toSet().ifEmpty { null }
                replyBase[p] = process.channels.filter { it.replyQ > 0 }.map { it.chid }.toSet().ifEmpty { null }
            }
        }
        for (node in index.nodes.filter { it.thread.state == ThreadState.RECEIVE }) {
            receiving[node.process]++
            when (val wait = node.thread.wait) {
                is Wait.OnChannel -> receivingOn.merge(ThreadIndex.key(node.process, wait.chid), 1, Int::plus)
                else -> receivingAnywhere[node.process]++
            }
        }
    }

    /** True if a thread of [server] is in RECEIVE on the channel that a thread of [client] sends to. */
    fun receiverReady(client: Int, server: Int, wait: Wait.OnProcess): Boolean {
        val chid = wait.chid
        return when {
            receivingAnywhere[server] > 0 -> true
            chid != null -> receivers(server, chid) > 0
            else -> ready.getOrPut(ThreadIndex.key(client, server)) { readyOnCandidates(client, server) }
        }
    }

    /**
     * The channels that a SEND from a thread of [client] may be on: the one in [wait], or the
     * candidates. Null when not known: every thread in RECEIVE is then on it.
     */
    fun sendChannels(client: Int, server: Int, wait: Wait.OnProcess): Set<Int>? =
        wait.chid?.let { setOf(it) } ?: candidates(client, server, send = true)

    /** The channel of a SEND or a REPLY from a thread of [client]: the one in [wait], or the only candidate. */
    fun chid(client: Int, server: Int, wait: Wait.OnProcess): Int? =
        wait.chid ?: candidates(client, server, wait.kind == Wait.OnProcess.Kind.SEND)?.singleOrNull()

    /** The channel [chid] of [server], if `pidin channels` lists it. */
    fun channel(server: Int, chid: Int): ChannelInfo? = byChid[ThreadIndex.key(server, chid)]

    // Null when not known: every thread in RECEIVE is then on the channel.
    private fun candidates(client: Int, server: Int, send: Boolean): Set<Int>? {
        val base = (if (send) sendBase else replyBase)[server] ?: return null
        return (if (send) narrowedSend else narrowedReply).getOrPut(ThreadIndex.key(client, server)) {
            val chids = connections(client)[processes[server].pid]
            chids?.filterTo(HashSet()) { it in base }?.ifEmpty { null } ?: base
        }
    }

    private fun readyOnCandidates(client: Int, server: Int): Boolean {
        val candidates = candidates(client, server, send = true)
        return when {
            candidates == null -> receiving[server] > 0
            candidates === sendBase[server] ->
                baseReady.getOrPut(server) { candidates.any { receivers(server, it) > 0 } }
            else -> candidates.any { receivers(server, it) > 0 }
        }
    }

    private fun receivers(server: Int, chid: Int): Int = receivingOn[ThreadIndex.key(server, chid)] ?: 0

    // Server pid to the chids of the CHANNEL connections of [client]. A server with a connection
    // whose chid is not known is left out: its connections narrow nothing. None if a line of
    // pidin fds was left out.
    private fun connections(client: Int): Map<Int, Set<Int>> = connected.getOrPut(client) {
        val chids = HashMap<Int, MutableSet<Int>>()
        val unknown = HashSet<Int>()
        val channels = processes[client].connections.filter { it.kind == Connection.Kind.CHANNEL }
        for (connection in channels.takeIf { sources.fds == SourceStatus.OK }.orEmpty()) {
            val chid = connection.chid
            if (chid == null) {
                unknown += connection.serverPid
            } else {
                chids.getOrPut(connection.serverPid) { HashSet() } += chid
            }
        }
        chids.keys.removeAll(unknown)
        chids
    }
}
