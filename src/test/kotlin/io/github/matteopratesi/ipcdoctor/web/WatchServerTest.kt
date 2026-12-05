// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.io.ByteArrayOutputStream
import java.net.ConnectException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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
        for (route in Route.entries) {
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
        val same = request(port, "GET /api/state HTTP/1.1\r\n${host(port)}Origin: http://127.0.0.1:$port\r\n")
        assertEquals(OK, same.status)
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
        val server = start()
        assertEquals(InetSocketAddress(LOOPBACK, server.port), server.address)
        assertEquals("http://127.0.0.1:${server.port}/", server.url)
        assertEquals("${WatchServer.MAX_CONNECTIONS}", System.getProperty(WatchServer.MAX_CONNECTIONS_PROPERTY))
    }

    private fun start(): WatchServer {
        val start = WatchServer.start(0, hub)
        assertIs<WatchServer.Start.Listening>(start)
        started += start.server
        return start.server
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
        val bytes = ByteArrayOutputStream()
        socket.getInputStream().copyTo(bytes)
        Response.parse(bytes.toByteArray())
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
        const val BAD_REQUEST = 400
        const val FORBIDDEN = 403
        const val NOT_FOUND = 404
        const val METHOD_NOT_ALLOWED = 405
        const val LONG_PATH = 8000
        const val READ_TIMEOUT_MS = 10_000
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}
