// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.graph.BlockedWait
import io.github.matteopratesi.ipcdoctor.graph.Names
import io.github.matteopratesi.ipcdoctor.graph.Target
import io.github.matteopratesi.ipcdoctor.graph.ThreadLine
import io.github.matteopratesi.ipcdoctor.model.ChannelInfo
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.ThreadState
import java.util.Locale

/**
 * The rows that the panel shows for an element: pairs of label and value. At most [MAX_ROWS],
 * then a row that counts the others; only the rows shown are built. Values from the target are
 * printable and cut.
 */
internal object ViewDetail {
    const val MAX_ROWS = 40

    fun thread(process: ProcessInfo, thread: ThreadInfo, wait: BlockedWait?, role: Role?): List<List<String>> {
        val rows = listOfNotNull(
            row("Process", Names.of(process.name, process.pid)),
            row("Thread", "${thread.tid} \"${thread.name}\""),
            row("State", thread.state),
            thread.blockedRaw.takeIf { it.isNotEmpty() }?.let { row("Blocked", it) },
            wait?.let(::waitsFor)?.let { row("Waits for", it) },
            result(role, wait, thread.state)?.let { row("Result", it) },
        )
        return capped(rows.asSequence(), rows.size)
    }

    /** [threads]: those of the thread list, by tid. */
    fun process(process: ProcessInfo, threads: List<ThreadInfo>): List<List<String>> {
        val head = listOfNotNull(
            process.name.takeIf { it.isNotEmpty() }?.let { row("Process", it) },
            row("Pid", "${process.pid}"),
            process.path?.let { row("Path", it) },
            row("Threads", "${threads.size}"),
            row("Thread list", if (process.partial) "incomplete" else "complete"),
        )
        val channels = process.channels.asSequence().map { row("Channel ${it.chid}", channel(it)) }
        val lines = threads.asSequence().map { row("Thread ${it.tid}", threadLine(it)) }
        return capped(head.asSequence() + channels + lines, head.size + process.channels.size + threads.size)
    }

    /** [client]: the process of the waiting thread; [server]: the process the wait is on. */
    fun edge(wait: BlockedWait, role: Role?, client: ProcessInfo?, server: ProcessInfo?): List<List<String>> {
        val on = wait.on
        val rows = listOfNotNull(
            row("Wait", wait.state),
            row("From", "${Names.of(wait.process, wait.pid)} thread ${wait.tid} \"${wait.thread}\""),
            on?.let(EdgeRows::to)?.let { row("To", it) },
            on?.chid?.let { row("Channel", "$it") },
            on?.let(EdgeRows::queues)?.let { row("Queues", it) },
            EdgeRows.flags(server, on?.chid)?.let { row("Channel flags", it) },
            on?.mutex?.let { row("Mutex", it) },
        ) + EdgeRows.connections(wait, client).map { row("Connection", it) } +
            listOfNotNull(result(role, wait, wait.state)?.let { row("Result", it) })
        return capped(rows.asSequence(), rows.size)
    }

    /** Where the wait ends, for the model; null for a thread that is not followed or not blocked. */
    fun result(role: Role?, wait: BlockedWait?, state: String): String? = when {
        role == Role.CYCLE -> "in a confirmed cycle"
        role == Role.VICTIM -> "blocked behind a cycle"
        role == Role.UNCONFIRMED_CYCLE -> "in a cycle not confirmed yet"
        role == Role.UNCONFIRMED_VICTIM -> "blocked behind a cycle not confirmed yet"
        wait?.open != null -> "open: " + ThreadLine.reason(wait)
        state == ThreadState.CONDVAR || state == ThreadState.SEM ->
            "not followed: pidin does not say who ends this wait"
        else -> null
    }

    /** `flags 0000004a`, eight hex digits as pidin prints them, then the queues. */
    fun channel(channel: ChannelInfo): String =
        "flags ${hex(channel.flags)}, SendQ ${channel.sendQ}, ReceiveQ ${channel.receiveQ}, " +
            "ReplyQ ${channel.replyQ}, PulseQ ${channel.pulseQ}"

    fun hex(flags: Long): String = String.format(Locale.ROOT, "%08x", flags)

    // What ThreadLine writes after "on": the line of the same wait without a target is its start.
    private fun waitsFor(wait: BlockedWait): String? =
        wait.on?.let { ThreadLine.of(wait).removePrefix(ThreadLine.of(wait.copy(on = null)) + " on ") }

    private fun threadLine(thread: ThreadInfo): String =
        "\"${thread.name}\", ${thread.state}" + if (thread.blockedRaw.isEmpty()) "" else ", ${thread.blockedRaw}"

    private fun row(label: String, value: String): List<String> = listOf(label, Text.value(value))

    private fun capped(rows: Sequence<List<String>>, total: Int): List<List<String>> {
        val shown = rows.take(MAX_ROWS).toList()
        return if (total > MAX_ROWS) shown + listOf(listOf("", "and ${total - MAX_ROWS} more")) else shown
    }
}

/** The rows of an edge that come from what the wait is on. */
private object EdgeRows {
    const val MAX_CONNECTIONS = 8

    // The server, or the owner of the mutex, or the joined thread.
    fun to(on: Target): String? {
        val process = Names.of(on.process, on.pid)
        val thread = on.tid?.let { tid -> "thread $tid" + (on.thread?.let { " \"$it\"" } ?: "") }
        return listOfNotNull(process.ifEmpty { null }, thread).joinToString(" ").ifEmpty { null }
    }

    fun queues(on: Target): String? = if (on.sendQ != null && on.receiveQ != null && on.replyQ != null) {
        "SendQ ${on.sendQ}, ReceiveQ ${on.receiveQ}, ReplyQ ${on.replyQ}"
    } else {
        null
    }

    fun flags(server: ProcessInfo?, chid: Int?): String? =
        chid?.let { c -> server?.channels?.firstOrNull { it.chid == c } }?.let { ViewDetail.hex(it.flags) }

    // The connections of the client to the server of a SEND or a REPLY, from pidin fds: "<fd>[s] <raw>".
    fun connections(wait: BlockedWait, client: ProcessInfo?): List<String> {
        val pid = wait.on?.pid
        val message = wait.state == ThreadState.SEND || wait.state == ThreadState.REPLY
        if (!message || pid == null || client == null) return emptyList()
        val all = client.connections.filter { it.serverPid == pid }
        val shown = all.take(MAX_CONNECTIONS).map { "${it.fd.id}${if (it.fd.side) "s" else ""} ${it.raw}" }
        return if (all.size > MAX_CONNECTIONS) shown + "and ${all.size - MAX_CONNECTIONS} more" else shown
    }
}
