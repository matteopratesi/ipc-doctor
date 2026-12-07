// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.collect.Sample
import io.github.matteopratesi.ipcdoctor.collect.SampleSource
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WatchServerTest {
    private val hub = StateHub("""{"seq":0}""".toByteArray())
    private val started = ArrayList<WatchServer>()

    @AfterTest
    fun closeAll() {
        started.forEach(WatchServer::close)
    }

    @Test
    fun everyPath() {
        val server = start()
        for (route in Route.entries.filter { it != Route.EVENTS }) {
            val response = get(server.port, route.path)
            assertEquals(OK, response.status, route.path)
            assertEquals(listOf(route.contentType), response.headers["content-type"], route.path)
            val expected = route.resource?.let(::resource) ?: hub.current().bytes
            assertContentEquals(expected, response.body, route.path)
            assertSecurityHeaders(response, route.path)
        }
    }

    @Test
    fun hostilePaths() {
        val server = start()
        val paths = listOf(
            "/index.html", "/vendor/", "/vendor/cytoscape.LICENSE", "/favicon.ico", "/app.js/", "//app.js", "/APP.JS",
            "/../app.js", "/%2e%2e/app.js", "/web/app.js", "/" + "a".repeat(LONG_PATH),
        )
        for (path in paths) {
            val response = get(server.port, path)
            assertNotEquals(OK, response.status, path)
            assertTrue(response.status == NOT_FOUND || response.status == BAD_REQUEST, "$path: ${response.status}")
        }
        val missing = get(server.port, "/index.html")
        assertEquals(NOT_FOUND, missing.status)
        assertEquals(0, missing.body.size)
        assertSecurityHeaders(missing, "404")
    }

    @Test
    fun otherMethods() {
        val server = start()
        for (method in listOf("HEAD", "POST", "PUT", "DELETE", "OPTIONS", "BREW")) {
            val head = "$method /api/state HTTP/1.1\r\n${host(server.port)}Content-Length: 0\r\n"
            val response = request(server.port, head)
            assertEquals(METHOD_NOT_ALLOWED, response.status, method)
            assertEquals(listOf("GET"), response.headers["allow"], method)
            assertEquals(0, response.body.size, method)
            assertSecurityHeaders(response, method)
        }
    }

    @Test
    fun hostAndOrigin() {
        val server = start()
        val port = server.port
        for (host in listOf("evil.example:$port", "127.0.0.1:${port + 1}", "[::1]:$port", "localhost.:$port")) {
            val response = request(port, "GET /api/state HTTP/1.1\r\nHost: $host\r\n")
            assertEquals(FORBIDDEN, response.status, host)
            assertEquals(0, response.body.size, host)
            assertSecurityHeaders(response, host)
        }
        assertEquals(OK, request(port, "GET / HTTP/1.1\r\nHost: LocalHost:$port\r\n").status)
        val origin = request(port, "GET /api/state HTTP/1.1\r\n${host(port)}Origin: http://evil.example\r\n")
        assertEquals(FORBIDDEN, origin.status)
        // The page under one name of the address, asked from a page under the other one: another origin.
        for ((name, other) in mapOf("127.0.0.1" to "localhost", "localhost" to "127.0.0.1")) {
            val get = "GET /api/state HTTP/1.1\r\nHost: $name:$port\r\nOrigin: http://"
            assertEquals(OK, request(port, "$get$name:$port\r\n").status, name)
            assertEquals(FORBIDDEN, request(port, "$get$other:$port\r\n").status, name)
        }
        val site = request(port, "GET /api/state HTTP/1.1\r\n${host(port)}Sec-Fetch-Site: cross-site\r\n")
        assertEquals(FORBIDDEN, site.status)
        val page = request(port, "GET / HTTP/1.1\r\n${host(port)}Sec-Fetch-Site: cross-site\r\n")
        assertEquals(OK, page.status)
        // HTTP/1.0 without Host reaches the server: refused.
        assertEquals(FORBIDDEN, request(port, "GET /api/state HTTP/1.0\r\n").status)
        val absolute = request(port, "GET http://127.0.0.1:$port/api/state HTTP/1.1\r\n${host(port)}")
        assertEquals(BAD_REQUEST, absolute.status)
    }

    @Test
    fun theLatestState() {
        val server = start()
        assertEquals("""{"seq":0}""", get(server.port, "/api/state").text)
        hub.publish("""{"seq":1}""".toByteArray())
        assertEquals("""{"seq":1}""", get(server.port, "/api/state").text)
    }

    @Test
    fun events() {
        val server = start()
        Stream(server.port).use { stream ->
            assertEquals(OK, stream.response.status)
            assertEquals(listOf(Route.EVENTS.contentType), stream.response.headers["content-type"])
            assertSecurityHeaders(stream.response, "events")
            assertEquals("event: state\ndata: {\"seq\":0}", stream.next())
            val state = deadlockState()
            assertFalse('\n'.code.toByte() in state)
            hub.publish(state)
            val event = checkNotNull(stream.next()).lines()
            assertEquals(listOf("event: state", "data: " + String(state, Charsets.UTF_8)), event)
            val view = viewJson.decodeFromString(ViewState.serializer(), event[1].removePrefix("data: "))
            assertEquals("DEADLOCK", view.status.name)
        }
    }

    @Test
    fun heartbeat() {
        val server = start(HEARTBEAT_MS)
        Stream(server.port).use { stream ->
            assertEquals("event: state\ndata: {\"seq\":0}", stream.next())
            assertEquals(":", stream.next(comments = true))
            hub.publish("""{"seq":1}""".toByteArray())
            assertEquals("event: state\ndata: {\"seq\":1}", stream.next())
        }
    }

    @Test
    fun streamPastTheLimit() {
        // Chrome and Firefox open at most six connections to a host: two stay for the files of the
        // page and for the polls of the tabs past the limit.
        assertTrue(EventStream.MAX_STREAMS + 2 <= BROWSER_CONNECTIONS)
        val server = start(HEARTBEAT_MS)
        val streams = List(EventStream.MAX_STREAMS) { Stream(server.port) }
        try {
            streams.forEach { assertEquals(OK, it.response.status) }
            Stream(server.port).use { past ->
                assertEquals(EventStream.UNAVAILABLE, past.response.status)
                assertSecurityHeaders(past.response, "503")
            }
            assertEquals(OK, get(server.port, "/api/state").status)
            streams.first().close()
            // The server finds the closed one when it writes to it: counted attempts, not time.
            var status = EventStream.UNAVAILABLE
            var attempts = 0
            while (status == EventStream.UNAVAILABLE && attempts < MAX_ATTEMPTS) {
                attempts++
                hub.publish("""{"seq":$attempts}""".toByteArray())
                Thread.sleep(ATTEMPT_PAUSE_MS)
                status = Stream(server.port).use { it.response.status }
            }
            assertEquals(OK, status, "after $attempts attempts")
        } finally {
            streams.forEach(Stream::close)
        }
    }

    @Test
    fun closeEndsTheStreams() {
        val server = start()
        val streams = List(2) { Stream(server.port) }
        try {
            streams.forEach { assertEquals("event: state\ndata: {\"seq\":0}", it.next()) }
            server.close()
            streams.forEach { assertNull(it.next()) }
            assertFailsWith<ConnectException> { Socket(LOOPBACK, server.port).close() }
        } finally {
            streams.forEach(Stream::close)
        }
    }

    @Test
    fun close() {
        val server = start()
        val port = server.port
        assertEquals(OK, get(port, "/").status)
        server.close()
        assertTrue(hub.closed)
        assertFailsWith<ConnectException> { Socket(LOOPBACK, port).close() }
        server.close()
    }

    @Test
    fun busyPort() {
        ServerSocket(0, 0, LOOPBACK).use { taken ->
            val start = WatchServer.start(taken.localPort, hub)
            assertIs<WatchServer.Start.Refused>(start)
            assertTrue(start.reason.startsWith("cannot listen on 127.0.0.1:${taken.localPort}: "), start.reason)
        }
    }

    @Test
    fun loopbackOnly() {
        // A value given to the JVM stays.
        val given = System.getProperty(WatchServer.MAX_CONNECTIONS_PROPERTY)
        val server = start()
        assertEquals(InetSocketAddress(LOOPBACK, server.port), server.address)
        assertEquals("http://127.0.0.1:${server.port}/", server.url)
        val expected = given ?: "${WatchServer.MAX_CONNECTIONS}"
        assertEquals(expected, System.getProperty(WatchServer.MAX_CONNECTIONS_PROPERTY))
    }

    private fun start(heartbeatMs: Long = EventStream.HEARTBEAT_MS): WatchServer {
        val start = WatchServer.start(0, hub, heartbeatMs)
        assertIs<WatchServer.Start.Listening>(start)
        started += start.server
        return start.server
    }

    // The state of a real sample: labels on two lines, quotes, detail rows.
    private fun deadlockState(): ByteArray {
        val snapshot = SnapshotBuilder.build(CaptureDir.read(Path.of(TESTDATA, "msg-deadlock")))
        val sampled = StateHub(ByteArray(0))
        val source = SampleSource { Sample.Taken(snapshot, emptyList()) }
        WatchLoop(source, { "test" }, 1, sampled) { }.run(1, { }) { sampled.current().version > 0 }
        return sampled.current().bytes
    }

    private fun assertSecurityHeaders(response: Response, what: String) {
        for ((name, value) in WatchServer.HEADERS) {
            assertEquals(listOf(value), response.headers[name.lowercase()], "$what: $name")
        }
        assertEquals(emptyList(), response.headers.keys.filter { it.startsWith("access-control-") }, what)
    }

    private fun resource(name: String): ByteArray =
        checkNotNull(javaClass.classLoader.getResourceAsStream(name)).use { it.readAllBytes() }

    private fun host(port: Int): String = "Host: 127.0.0.1:$port\r\n"

    private fun get(port: Int, path: String): Response = request(port, "GET $path HTTP/1.1\r\n${host(port)}")

    /** Sends [head], the request line and headers, and reads the answer until the server closes. */
    private fun request(port: Int, head: String): Response = Socket(LOOPBACK, port).use { socket ->
        socket.soTimeout = READ_TIMEOUT_MS
        socket.getOutputStream().write("${head}Connection: close\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        socket.getOutputStream().flush()
        val deadline = Deadline()
        val bytes = ByteArrayOutputStream()
        val buffer = ByteArray(BUFFER_SIZE)
        var read = socket.getInputStream().read(buffer)
        while (read >= 0) {
            deadline.checkNotPassed()
            bytes.write(buffer, 0, read)
            read = socket.getInputStream().read(buffer)
        }
        Response.parse(bytes.toByteArray())
    }

    /**
     * The end of a wait. The read timeout of a socket starts again with each byte: data that keeps
     * coming, as heartbeats do, would renew it.
     */
    private class Deadline {
        private val end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)

        fun checkNotPassed() = check(System.nanoTime() - end < 0) { "no end of the wait within the limit" }
    }

    /**
     * `GET /events` on a socket: the answer without its body, then the events of the body, which
     * comes in chunks.
     */
    private class Stream(port: Int) : AutoCloseable {
        private val socket = Socket(LOOPBACK, port)
        private val input: BufferedInputStream
        private val text = StringBuilder()
        private var deadline = Deadline()
        val response: Response

        init {
            socket.soTimeout = READ_TIMEOUT_MS
            val head = "GET /events HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n"
            socket.getOutputStream().write(head.toByteArray(Charsets.ISO_8859_1))
            socket.getOutputStream().flush()
            input = BufferedInputStream(socket.getInputStream())
            val lines = generateSequence { line() }.takeWhile { it.isNotEmpty() }.joinToString("\r\n")
            response = Response.parse("$lines\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
        }

        /** The next event without its blank line, or a comment if [comments]; null at the end of the body. */
        fun next(comments: Boolean = false): String? {
            // One limit for the whole wait, which line() checks: heartbeats do not renew it.
            deadline = Deadline()
            while (true) {
                val end = text.indexOf("\n\n")
                if (end >= 0) {
                    val event = text.substring(0, end)
                    text.delete(0, end + 2)
                    if (comments || !event.startsWith(":")) return event
                } else {
                    text.append(chunk() ?: return null)
                }
            }
        }

        // A chunk of the body; null for the last one, or when the connection ends.
        private fun chunk(): String? {
            val size = line()?.toIntOrNull(HEX) ?: return null
            if (size == 0) return null
            val bytes = ByteArrayOutputStream()
            val buffer = ByteArray(BUFFER_SIZE)
            while (bytes.size() < size) {
                // As in line(): a body that keeps coming, however slowly, renews the read timeout.
                deadline.checkNotPassed()
                val read = input.read(buffer, 0, minOf(buffer.size, size - bytes.size()))
                if (read < 0) break
                bytes.write(buffer, 0, read)
            }
            line()
            return bytes.toString(Charsets.UTF_8)
        }

        // A line without its CRLF; null when the connection ends.
        private fun line(): String? {
            val bytes = ByteArrayOutputStream()
            var previous = -1
            while (true) {
                deadline.checkNotPassed()
                val next = input.read()
                if (next < 0) return null
                if (previous == '\r'.code && next == '\n'.code) break
                if (previous >= 0) bytes.write(previous)
                previous = next
            }
            return bytes.toString(Charsets.ISO_8859_1)
        }

        override fun close() {
            socket.close()
        }
    }

    /** An answer: header names in lower case, each with its values. */
    class Response(val status: Int, val headers: Map<String, List<String>>, val body: ByteArray) {
        val text: String get() = String(body, Charsets.UTF_8)

        companion object {
            fun parse(bytes: ByteArray): Response {
                val text = String(bytes, Charsets.ISO_8859_1)
                val end = text.indexOf("\r\n\r\n")
                assertTrue(end >= 0, "no end of headers in: $text")
                val lines = text.substring(0, end).split("\r\n")
                val headers = lines.drop(1).groupBy(
                    { it.substringBefore(':').trim().lowercase() },
                    { it.substringAfter(':').trim() },
                )
                return Response(lines[0].split(' ')[1].toInt(), headers, bytes.copyOfRange(end + 4, bytes.size))
            }
        }
    }

    private companion object {
        const val OK = 200
        const val BROWSER_CONNECTIONS = 6
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val METHOD_NOT_ALLOWED = 405
        const val LONG_PATH = 8000
        const val READ_TIMEOUT_MS = 10_000
        const val WAIT_MS = 10_000L
        const val BUFFER_SIZE = 8192
        const val HEARTBEAT_MS = 20L
        const val MAX_ATTEMPTS = 500
        const val ATTEMPT_PAUSE_MS = 10L
        const val HEX = 16
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
