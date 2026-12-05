// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * The latest view state, already serialized, and its version. No queue: a slow reader skips the
 * states in between, and memory does not grow. [publish] never waits for a reader and never
 * writes to a connection. Every wait has a limit.
 */
internal class StateHub(initial: ByteArray) {
    /** A state and its version: 0 for the initial one, then one more for each [publish]. */
    class Versioned(val version: Long, val bytes: ByteArray)

    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private var latest = Versioned(0, initial)
    private var isClosed = false

    val closed: Boolean
        get() = lock.withLock { isClosed }

    /** Replaces the state with [state], one version up, and wakes the readers. */
    fun publish(state: ByteArray) {
        lock.withLock {
            latest = Versioned(latest.version + 1, state)
            changed.signalAll()
        }
    }

    fun current(): Versioned = lock.withLock { latest }

    /**
     * The state, as soon as its version is above [version]; null after [timeoutMs] or once the hub
     * is closed.
     *
     * @throws InterruptedException if the thread is interrupted while it waits.
     */
    fun awaitNewer(version: Long, timeoutMs: Long): Versioned? = lock.withLock {
        var left = TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        while (!isClosed && latest.version <= version && left > 0) left = changed.awaitNanos(left)
        latest.takeIf { !isClosed && it.version > version }
    }

    /** Wakes the readers: from now on [awaitNewer] gives null at once. Idempotent. */
    fun close() {
        lock.withLock {
            isClosed = true
            changed.signalAll()
        }
    }
}
