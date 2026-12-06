// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.model.Sources
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient
import kotlinx.serialization.json.Json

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

enum class Verdict { OK, DEADLOCK, ERROR }

/**
 * The result of `check`. [deadlocks] and [unconfirmed] are the cycles of the last sample, by
 * whether they were seen in [confirmAfter] samples in a row. No instant and no duration.
 *
 * @property samples the samples analysed; with [Verdict.ERROR], those taken before the error.
 * @property threadsVerbose of the last sample.
 * @property sources of the last sample.
 * @property waits every blocking wait of the last sample, as in [Analysis.waits].
 * @property warnings each with the number of its sample: the first [MAX_WARNINGS], then a count.
 * @property error why the check failed, only with [Verdict.ERROR]. The lists are then empty.
 * @property warningsNotShown the warnings that [warnings] leaves out, counted by its last line. Not in the JSON,
 *   which has that line.
 */
@Serializable
data class Report(
    val schema: String = SCHEMA,
    val verdict: Verdict,
    val samples: Int,
    val confirmAfter: Int,
    val threadsVerbose: Boolean? = null,
    val sources: Sources? = null,
    val deadlocks: List<Deadlock> = emptyList(),
    val unconfirmed: List<Deadlock> = emptyList(),
    val waits: List<BlockedWait> = emptyList(),
    val warnings: List<String> = emptyList(),
    val error: String? = null,
    @Transient val warningsNotShown: Int = 0,
) {
    companion object {
        const val SCHEMA = "ipcdoctor.report/1"
        const val MAX_WARNINGS = 100
    }
}

/**
 * A cycle of the last sample.
 *
 * @property confirmedInSamples the fewest samples in a row in which a thread of the cycle was blocked on the same wait.
 * @property explanation the lines of [Cycle.explanation].
 */
@Serializable
data class Deadlock(
    val confirmedInSamples: Int,
    val cycle: List<BlockedWait>,
    val victims: List<BlockedWait>,
    val explanation: List<String>,
)

/** JSON of a [Report]: indented, default values written, null fields left out. */
val reportJson: Json = Json {
    prettyPrint = true
    encodeDefaults = true
    explicitNulls = false
}
