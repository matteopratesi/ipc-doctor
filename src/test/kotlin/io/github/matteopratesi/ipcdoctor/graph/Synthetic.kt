// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.model.ChannelInfo
import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.Connection
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.Sources
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind

/** Small snapshots built with the constructors of the model. Thread names are `t<tid>`. */
internal object Synthetic {
    fun snapshot(
        vararg processes: ProcessInfo,
        channels: SourceStatus = SourceStatus.OK,
        fds: SourceStatus = SourceStatus.OK,
    ) = Snapshot(
        threadsVerbose = false,
        sources = Sources(SourceStatus.OK, channels, fds),
        warnings = emptyList(),
        processes = processes.toList(),
    )

    fun process(pid: Int, name: String, vararg threads: ThreadInfo) =
        ProcessInfo(pid, name, seenIn = listOf("threads"), threads = threads.toList())

    fun send(tid: Int, pid: Int, chid: Int? = null) =
        ThreadInfo(tid, "t$tid", "SEND", "$pid", Wait.OnProcess(Kind.SEND, pid, chid = chid))

    fun reply(tid: Int, pid: Int, chid: Int? = null) =
        ThreadInfo(tid, "t$tid", "REPLY", "$pid", Wait.OnProcess(Kind.REPLY, pid, chid = chid))

    fun receive(tid: Int, chid: Int?) =
        ThreadInfo(tid, "t$tid", "RECEIVE", chid?.toString().orEmpty(), chid?.let { Wait.OnChannel(it) })

    fun mutex(tid: Int, ownerPid: Int?, ownerTid: Int?, addr: String = "0x1000") =
        ThreadInfo(tid, "t$tid", "MUTEX", "($addr)", Wait.OnMutex(addr, ownerPid, ownerTid))

    fun join(tid: Int, joined: Int) = ThreadInfo(tid, "t$tid", "JOIN", "$joined", Wait.OnThread(joined))

    fun other(tid: Int, state: String) = ThreadInfo(tid, "t$tid", state)

    fun channel(chid: Int, sendQ: Int = 0, receiveQ: Int = 0, replyQ: Int = 0) =
        ChannelInfo(chid, 0x4a, 0, sendQ, receiveQ, replyQ, "-")

    fun connection(fd: Int, serverPid: Int, chid: Int?) =
        Connection(ConnId(fd, true), serverPid, Connection.Kind.CHANNEL, "server", chid, raw = "<server>:$chid")
}
