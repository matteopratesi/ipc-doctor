// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * The paths that the server answers, compared as the request writes them: no decoding, no
 * normalization. A path is only the key of this table: it never becomes the name of a file.
 *
 * @property resource the file of the page, on the class path; null for the data of the target.
 */
internal enum class Route(val path: String, val contentType: String, val resource: String?) {
    PAGE("/", "text/html; charset=utf-8", "web/index.html"),
    APP("/app.js", JAVASCRIPT, "web/app.js"),
    STYLE("/style.css", "text/css; charset=utf-8", "web/style.css"),
    LIBRARY("/vendor/cytoscape.min.js", JAVASCRIPT, "web/vendor/cytoscape.min.js"),
    STATE("/api/state", "application/json; charset=utf-8", null),
    EVENTS("/events", "text/event-stream; charset=utf-8", null),
    ;

    companion object {
        private val BY_PATH = entries.associateBy { it.path }

        /** The route of [rawPath], or null. */
        fun of(rawPath: String?): Route? = rawPath?.let(BY_PATH::get)
    }
}

private const val JAVASCRIPT = "text/javascript; charset=utf-8"

/**
 * The page, the latest state of [hub] and the stream of its states, on 127.0.0.1 only: no
 * parameter gives another address. One handler for every path, behind [RequestGuard]. Read only:
 * no request changes anything, and the body of a request is never read. The files of the page are
 * read once, at the start.
 */
internal class WatchServer private constructor(
    private val server: HttpServer,
    private val executor: ThreadPoolExecutor,
    private val hub: StateHub,
    private val files: Map<Route, ByteArray>,
    private val events: EventStream,
) : AutoCloseable {
    /** Where it listens: 127.0.0.1 and [port]. */
    val address: InetSocketAddress = server.address
    val port: Int = address.port

    /** `http://127.0.0.1:<port>/`. */
    val url: String = "http://${ADDRESS.hostAddress}:$port/"

    private val closed = AtomicBoolean(false)

    /**
     * Closes the hub, which ends the streams, then stops the server at once, and its threads.
     * Idempotent; never waits.
     */
    override fun close() {
        if (closed.compareAndSet(false, true)) {
            hub.close()
            server.stop(0)
            executor.shutdownNow()
        }
    }

    private fun handle(exchange: HttpExchange) {
        exchange.use {
            for ((name, value) in HEADERS) exchange.responseHeaders.set(name, value)
            val headers = exchange.requestHeaders
            val request = RequestGuard.Request(
                method = exchange.requestMethod,
                uri = exchange.requestURI,
                host = headers["Host"].orEmpty(),
                origin = headers["Origin"].orEmpty(),
                fetchSite = headers["Sec-Fetch-Site"].orEmpty(),
            )
            val route = Route.of(exchange.requestURI.rawPath)
            try {
                val refusal = RequestGuard.refusal(request, port)
                if (refusal == null && route != null) serve(exchange, route) else refuse(exchange, refusal)
            } catch (ignored: IOException) {
                // The client went away: nothing to answer.
            }
        }
    }

    private fun refuse(exchange: HttpExchange, status: Int?) {
        if (status == RequestGuard.METHOD_NOT_ALLOWED) exchange.responseHeaders.set("Allow", RequestGuard.METHOD)
        exchange.sendResponseHeaders(status ?: RequestGuard.NOT_FOUND, NO_BODY)
    }

    private fun serve(exchange: HttpExchange, route: Route) {
        if (route == Route.EVENTS) {
            events.serve(exchange, route.contentType)
        } else {
            val body = files[route] ?: hub.current().bytes
            exchange.responseHeaders.set("Content-Type", route.contentType)
            exchange.sendResponseHeaders(OK, body.size.toLong())
            exchange.responseBody.write(body)
        }
    }

    /** [Listening], or [Refused] with the line to print after `ipcdoctor: `. */
    sealed interface Start {
        class Listening(val server: WatchServer) : Start

        class Refused(val reason: String) : Start
    }

    companion object {
        const val OK = 200
        const val MAX_THREADS = 16
        const val MAX_CONNECTIONS = 64
        const val MAX_CONNECTIONS_PROPERTY = "jdk.httpserver.maxConnections"

        /** On every answer, refusals too. */
        val HEADERS = listOf(
            "Cache-Control" to "no-store",
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer",
            "Cross-Origin-Resource-Policy" to "same-origin",
            "Content-Security-Policy" to "default-src 'none'; script-src 'self'; style-src 'self'; " +
                "img-src 'self' data:; connect-src 'self'; base-uri 'none'; form-action 'none'; frame-ancestors 'none'",
        )

        private const val NO_BODY = -1L
        private const val IDLE_THREAD_SECONDS = 30L
        private val ADDRESS: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

        /**
         * Listens on 127.0.0.1:[port], 0 for a port that the system chooses, and serves [hub]. A
         * stream of events without a new state writes a comment line after [heartbeatMs].
         */
        fun start(port: Int, hub: StateHub, heartbeatMs: Long = EventStream.HEARTBEAT_MS): Start {
            val files = HashMap<Route, ByteArray>()
            var missing: String? = null
            for (route in Route.entries) {
                val resource = route.resource ?: continue
                val bytes = WatchServer::class.java.classLoader.getResourceAsStream(resource)?.use { it.readAllBytes() }
                if (bytes == null) missing = resource else files[route] = bytes
            }
            return missing?.let { Start.Refused("missing resource $it") } ?: listen(port, hub, files, heartbeatMs)
        }

        private fun listen(port: Int, hub: StateHub, files: Map<Route, ByteArray>, heartbeatMs: Long): Start = try {
            // Read when the first server of the JVM is created.
            if (System.getProperty(MAX_CONNECTIONS_PROPERTY) == null) {
                System.setProperty(MAX_CONNECTIONS_PROPERTY, "$MAX_CONNECTIONS")
            }
            val server = HttpServer.create(InetSocketAddress(ADDRESS, port), 0)
            val executor = executor()
            val watch = WatchServer(server, executor, hub, files, EventStream(hub, heartbeatMs))
            server.createContext("/", watch::handle)
            server.executor = executor
            server.start()
            Start.Listening(watch)
        } catch (e: IOException) {
            Start.Refused("cannot listen on ${ADDRESS.hostAddress}:$port: ${e.message ?: e.javaClass.name}")
        }

        // Daemon threads, at most MAX_THREADS: with all of them busy, a new connection is closed.
        private fun executor(): ThreadPoolExecutor {
            val count = AtomicInteger()
            val factory = ThreadFactory { task ->
                Thread(task, "ipcdoctor-http-${count.incrementAndGet()}").apply { isDaemon = true }
            }
            val queue = SynchronousQueue<Runnable>()
            return ThreadPoolExecutor(0, MAX_THREADS, IDLE_THREAD_SECONDS, TimeUnit.SECONDS, queue, factory)
        }
    }
}
