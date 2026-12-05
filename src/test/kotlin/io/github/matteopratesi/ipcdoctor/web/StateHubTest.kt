// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StateHubTest {
    @Test
    fun publishRaisesTheVersion() {
        val hub = StateHub(bytes("starting"))
        assertEquals(0L, hub.current().version)
        assertEquals("starting", text(hub.current()))
        hub.publish(bytes("one"))
        assertEquals(1L, hub.current().version)
        assertEquals("one", text(hub.current()))
        assertFalse(hub.closed)
    }

    @Test
    fun newerStateAtOnce() {
        val hub = StateHub(bytes("starting"))
        hub.publish(bytes("one"))
        // A wait would end with null.
        val newer = hub.awaitNewer(0, WAIT_MS)
        assertEquals(1L, newer?.version)
        assertEquals("one", newer?.let(::text))
    }

    @Test
    fun nullAtTheLimit() {
        val hub = StateHub(bytes("starting"))
        assertNull(hub.awaitNewer(0, 1))
        assertNull(hub.awaitNewer(0, 0))
        hub.publish(bytes("one"))
        assertNull(hub.awaitNewer(1, 1))
        assertNull(hub.awaitNewer(2, 1))
    }

    @Test
    fun wokenByPublish() {
        val hub = StateHub(bytes("starting"))
        var newer: StateHub.Versioned? = null
        val reader = waiting { newer = hub.awaitNewer(0, FAR_MS) }
        hub.publish(bytes("one"))
        reader.join(WAIT_MS)
        assertFalse(reader.isAlive)
        assertEquals(1L, newer?.version)
    }

    @Test
    fun wokenByClose() {
        val hub = StateHub(bytes("starting"))
        var newer: StateHub.Versioned? = StateHub.Versioned(-1, bytes("not set"))
        val reader = waiting { newer = hub.awaitNewer(0, FAR_MS) }
        hub.close()
        reader.join(WAIT_MS)
        assertFalse(reader.isAlive)
        assertNull(newer)
        assertTrue(hub.closed)
        // Closed: null at once, even with a newer state.
        hub.publish(bytes("one"))
        assertNull(hub.awaitNewer(0, WAIT_MS))
        hub.close()
        assertTrue(hub.closed)
    }

    @Test
    fun aReaderSeesOnlyTheLatest() {
        val hub = StateHub(bytes("starting"))
        for (state in listOf("one", "two", "three")) hub.publish(bytes(state))
        val newer = hub.awaitNewer(0, WAIT_MS)
        assertEquals(3L, newer?.version)
        assertEquals("three", newer?.let(::text))
        assertNull(hub.awaitNewer(3, 1))
    }

    // A daemon thread that runs [wait], once it waits on the hub.
    private fun waiting(wait: () -> Unit): Thread {
        val reader = thread(isDaemon = true) { wait() }
        val polls = WAIT_MS / POLL_MS
        var n = 0L
        while (reader.state != Thread.State.TIMED_WAITING && reader.isAlive && n++ < polls) Thread.sleep(POLL_MS)
        assertEquals(Thread.State.TIMED_WAITING, reader.state)
        return reader
    }

    private fun bytes(text: String): ByteArray = text.toByteArray(Charsets.UTF_8)

    private fun text(state: StateHub.Versioned): String = String(state.bytes, Charsets.UTF_8)

    private companion object {
        const val POLL_MS = 5L
        val WAIT_MS = TimeUnit.SECONDS.toMillis(10)

        // Longer than WAIT_MS: a reader that is not woken is still waiting when the test looks.
        val FAR_MS = TimeUnit.MINUTES.toMillis(5)
    }
}
