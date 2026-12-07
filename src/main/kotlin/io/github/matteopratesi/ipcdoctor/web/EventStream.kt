// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import com.sun.net.httpserver.HttpExchange
import java.io.OutputStream
import java.util.concurrent.Semaphore

/**
 * `GET /events`: the states of [hub] as server-sent events. A `state` event with the current state
 * at once, then one for each new version, always with the whole state: no differences, no event
 * ids, no `retry:`. After [heartbeatMs] without a new state, a comment line: writing it finds a
 * client that went away. At most [MAX_STREAMS] at a time; past them, 503, and the page polls.
 */
internal class EventStream(private val hub: StateHub, private val heartbeatMs: Long) {
    private val permits = Semaphore(MAX_STREAMS)

    /**
     * Streams to [exchange], as [contentType], until the hub closes, a write fails or the thread is
     * interrupted; or answers 503. The caller closes [exchange].
     *
     * @throws java.io.IOException when a write fails: the client went away.
     */
    fun serve(exchange: HttpExchange, contentType: String) {
        if (!permits.tryAcquire()) {
            exchange.sendResponseHeaders(UNAVAILABLE, NO_BODY)
            return
        }
        try {
            exchange.responseHeaders.set("Content-Type", contentType)
            exchange.sendResponseHeaders(OK, CHUNKED)
            stream(exchange.responseBody)
        } finally {
            permits.release()
        }
    }

    private fun stream(out: OutputStream) {
        var last = hub.current()
        send(out, last)
        try {
            while (!hub.closed) {
                val newer = hub.awaitNewer(last.version, heartbeatMs)
                if (newer != null) {
                    last = newer
                    send(out, newer)
                } else if (!hub.closed) {
                    out.write(COMMENT)
                    out.flush()
                }
            }
        } catch (ignored: InterruptedException) {
            // The server is closing: the stream ends, and the thread keeps the flag.
            Thread.currentThread().interrupt()
        }
    }

    // The state is JSON on one line: a newline in a string is written as \n.
    private fun send(out: OutputStream, state: StateHub.Versioned) {
        out.write(EVENT)
        out.write(state.bytes)
        out.write(END)
        out.flush()
    }

    companion object {
        // A browser opens at most six connections to a host, and each stream keeps one: with four,
        // the page of a fifth tab still loads and polls, and so do its files.
        const val MAX_STREAMS = 4
        const val HEARTBEAT_MS = 15_000L
        const val UNAVAILABLE = 503
        private const val OK = 200
        private const val NO_BODY = -1L
        private const val CHUNKED = 0L
        private val EVENT = "event: state\ndata: ".toByteArray(Charsets.US_ASCII)
        private val END = "\n\n".toByteArray(Charsets.US_ASCII)
        private val COMMENT = ":\n\n".toByteArray(Charsets.US_ASCII)
    }
}
