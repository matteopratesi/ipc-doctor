// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import kotlinx.serialization.Serializable

/**
 * A thread in SEND, REPLY, MUTEX or JOIN. Names are as in the snapshot.
 *
 * @property open why the wait is open, as [OpenReason.code]; absent if the thread is blocked.
 */
@Serializable
data class BlockedWait(
    val pid: Int,
    val process: String,
    val tid: Int,
    val thread: String,
    val state: String,
    val on: Target? = null,
    val open: String? = null,
)

/**
 * What a wait is on. A field that is not known is absent.
 *
 * @property pid the server, the mutex owner or the process of the joined thread.
 * @property tid the mutex owner or the joined thread.
 * @property mutex the address of the mutex.
 * @property chid the channel of a SEND or a REPLY. The queues come with it if `pidin channels` lists it.
 */
@Serializable
data class Target(
    val pid: Int? = null,
    val process: String? = null,
    val tid: Int? = null,
    val thread: String? = null,
    val mutex: String? = null,
    val chid: Int? = null,
    val sendQ: Int? = null,
    val receiveQ: Int? = null,
    val replyQ: Int? = null,
)
