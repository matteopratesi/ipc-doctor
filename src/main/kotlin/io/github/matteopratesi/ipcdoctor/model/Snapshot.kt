// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * The processes of the target as read from one sample of `pidin`.
 *
 * @property seq number of the sample; 0 for a capture directory.
 * @property takenAt ISO-8601 instant on the host; absent for a capture directory.
 * @property threadsVerbose the threads come from `pidin -v`.
 * @property processes sorted by pid.
 */
@Serializable
data class Snapshot(
    val schema: String = SCHEMA,
    val seq: Long = 0,
    val takenAt: String? = null,
    val threadsVerbose: Boolean,
    val sources: Sources,
    val warnings: List<String>,
    val processes: List<ProcessInfo>,
) {
    companion object {
        const val SCHEMA = "ipcdoctor.snapshot/1"
    }
}

@Serializable
data class Sources(val threads: SourceStatus, val channels: SourceStatus, val fds: SourceStatus)

/** [PARTIAL]: at least one line could not be read and was left out. */
@Serializable
enum class SourceStatus {
    @SerialName("ok")
    OK,

    @SerialName("partial")
    PARTIAL,

    @SerialName("missing")
    MISSING,

    @SerialName("timeout")
    TIMEOUT,

    @SerialName("error")
    ERROR,
}

/**
 * @property name short name from the thread list; without it, the last part of [path].
 * @property path as `pidin channels` and `pidin fds` print it, without the leading `/`
 *   for programs outside the boot image: `tmp/ipcd/audio-srv`.
 * @property seenIn the sources that list the process: `threads`, `channels`, `fds`, in this order.
 * @property partial at least one line of the thread list with this pid could not be read, or a
 *   line was left out before its pid was read. [threads] is empty if no line with this pid was read.
 */
@Serializable
data class ProcessInfo(
    val pid: Int,
    val name: String,
    val path: String? = null,
    val seenIn: List<String>,
    val partial: Boolean = false,
    val threads: List<ThreadInfo> = emptyList(),
    val channels: List<ChannelInfo> = emptyList(),
    val connections: List<Connection> = emptyList(),
)

/**
 * @property state as `pidin` prints it, including states that [ThreadState] does not list.
 * @property blockedRaw the Blocked column, kept whether or not [wait] could be read from it.
 */
@Serializable
data class ThreadInfo(
    val tid: Int,
    val name: String,
    val state: String,
    val blockedRaw: String = "",
    val wait: Wait? = null,
)

/** The states that the Blocked column is read for. */
object ThreadState {
    const val RECEIVE = "RECEIVE"
    const val SEND = "SEND"
    const val REPLY = "REPLY"
    const val MUTEX = "MUTEX"
    const val CONDVAR = "CONDVAR"
    const val SEM = "SEM"
    const val JOIN = "JOIN"
}

/** A connection or file descriptor number; [side] for a side channel, printed as `2s`. */
@Serializable
data class ConnId(val id: Int, val side: Boolean)

/** What a blocked thread waits for, as far as the Blocked column says. */
@Serializable
sealed interface Wait {
    /** SEND or REPLY: a message to process [pid]. [chid] is the server channel. */
    @Serializable
    @SerialName("process")
    data class OnProcess(
        val kind: Kind,
        val pid: Int,
        val name: String? = null,
        val coid: ConnId? = null,
        val chid: Int? = null,
        val scoid: ConnId? = null,
    ) : Wait {
        @Serializable
        enum class Kind { SEND, REPLY }
    }

    /** RECEIVE on channel [chid] of the same process. */
    @Serializable
    @SerialName("channel")
    data class OnChannel(val chid: Int) : Wait

    /** MUTEX at [addr]. [count] is the number after `#`. */
    @Serializable
    @SerialName("mutex")
    data class OnMutex(
        val addr: String,
        val ownerPid: Int? = null,
        val ownerTid: Int? = null,
        val count: Int? = null,
    ) : Wait

    /** CONDVAR or SEM at [addr]. */
    @Serializable
    @SerialName("sync")
    data class OnSync(val kind: Kind, val addr: String) : Wait {
        @Serializable
        enum class Kind { CONDVAR, SEM }
    }

    /** JOIN on thread [tid] of the same process. */
    @Serializable
    @SerialName("thread")
    data class OnThread(val tid: Int) : Wait
}

@Serializable
data class ChannelInfo(
    val chid: Int,
    val flags: Long,
    val pulseQ: Int,
    val sendQ: Int,
    val receiveQ: Int,
    val replyQ: Int,
    val type: String,
)

/**
 * One line of `pidin fds`.
 *
 * @property serverName for [Kind.CHANNEL], the name between `<` and `>`.
 * @property mode `rw`, `r-` or `-w`.
 * @property target the path, or text such as `UDS STREAM`.
 * @property raw everything after the server pid.
 */
@Serializable
data class Connection(
    val fd: ConnId,
    val serverPid: Int,
    val kind: Kind,
    val serverName: String? = null,
    val chid: Int? = null,
    val mode: String? = null,
    val offset: Long? = null,
    val target: String? = null,
    val raw: String,
) {
    @Serializable
    enum class Kind { CHANNEL, FILE, MOUNT, OTHER }
}

/** JSON of a [Snapshot]: indented, default values written, null fields left out. */
val snapshotJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
}
