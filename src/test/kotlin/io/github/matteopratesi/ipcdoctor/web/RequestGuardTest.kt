// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.web.RequestGuard.BAD_REQUEST
import io.github.matteopratesi.ipcdoctor.web.RequestGuard.FORBIDDEN
import io.github.matteopratesi.ipcdoctor.web.RequestGuard.METHOD_NOT_ALLOWED
import io.github.matteopratesi.ipcdoctor.web.RequestGuard.NOT_FOUND
import java.net.URI
import kotlin.test.Test
import kotlin.test.assertEquals

class RequestGuardTest {
    @Test
    fun host() {
        val cases = listOf(
            listOf("127.0.0.1:$PORT") to null,
            listOf("localhost:$PORT") to null,
            listOf("LOCALHOST:$PORT") to null,
            listOf("LocalHost:$PORT") to null,
            listOf("127.0.0.1:${PORT + 1}") to FORBIDDEN,
            listOf("localhost:${PORT + 1}") to FORBIDDEN,
            listOf("127.0.0.1") to FORBIDDEN,
            listOf("localhost") to FORBIDDEN,
            listOf("127.0.0.1:0$PORT") to FORBIDDEN,
            listOf("127.0.0.1.evil.example:$PORT") to FORBIDDEN,
            listOf("evil.example:$PORT") to FORBIDDEN,
            listOf("[::1]:$PORT") to FORBIDDEN,
            listOf("127.0.0.2:$PORT") to FORBIDDEN,
            listOf("0.0.0.0:$PORT") to FORBIDDEN,
            listOf("localhost.:$PORT") to FORBIDDEN,
            listOf("") to FORBIDDEN,
            emptyList<String>() to FORBIDDEN,
            listOf("127.0.0.1:$PORT", "127.0.0.1:$PORT") to FORBIDDEN,
            listOf("127.0.0.1:$PORT", "evil.example:$PORT") to FORBIDDEN,
            listOf(" 127.0.0.1:$PORT") to FORBIDDEN,
            listOf("127.0.0.1:$PORT ") to FORBIDDEN,
            listOf("localhost :$PORT") to FORBIDDEN,
            listOf("user@127.0.0.1:$PORT") to FORBIDDEN,
            listOf("user@localhost:$PORT") to FORBIDDEN,
            // A long s, which equalsIgnoreCase would take for an s.
            listOf("localho\u017ft:$PORT") to FORBIDDEN,
        )
        for ((host, expected) in cases) assertEquals(expected, refusal(host = host), "Host $host")
    }

    @Test
    fun origin() {
        // None, or http:// and the Host of the request in lowercase: the page under the same name.
        val numeric = "http://127.0.0.1:$PORT"
        val named = "http://localhost:$PORT"
        val allowed = mapOf(
            "127.0.0.1:$PORT" to numeric,
            "localhost:$PORT" to named,
            "LocalHost:$PORT" to named,
            "LOCALHOST:$PORT" to named,
        )
        val refused = listOf(
            "http://127.0.0.1:${PORT + 1}",
            "http://localhost:${PORT + 1}",
            "https://127.0.0.1:$PORT",
            "https://localhost:$PORT",
            "http://127.0.0.1:$PORT/",
            "http://localhost:$PORT/",
            "http://LocalHost:$PORT",
            "HTTP://127.0.0.1:$PORT",
            "http://127.0.0.1",
            "http://localhost",
            "null",
            "",
            "http://evil.example",
            "http://evil.example:$PORT",
        )
        for ((host, same) in allowed) {
            // The other name of the address is another origin.
            val other = if (same == numeric) named else numeric
            val origins: Map<List<String>, Int?> = listOf(emptyList<String>(), listOf(same)).associateWith { null } +
                (refused + other).associateWith { FORBIDDEN }.mapKeys { listOf(it.key) } +
                listOf(listOf(same, same), listOf(same, "http://evil.example")).associateWith { FORBIDDEN }
            for ((origin, expected) in origins) {
                for (path in listOf("/", "/api/state")) {
                    val status = refusal(uri = path, host = listOf(host), origin = origin)
                    assertEquals(expected, status, "Host $host, Origin $origin, $path")
                }
            }
        }
    }

    @Test
    fun fetchSite() {
        val values = listOf("same-origin", "none", "same-site", "cross-site")
        // The page and its files: a link from another site must work.
        for (path in PAGE_PATHS) {
            for (value in values) assertEquals(null, refusal(uri = path, fetchSite = listOf(value)), "$path $value")
        }
        val data = listOf(
            emptyList<String>() to null,
            listOf("same-origin") to null,
            listOf("none") to null,
            listOf("same-site") to FORBIDDEN,
            listOf("cross-site") to FORBIDDEN,
            listOf("") to FORBIDDEN,
            listOf("same-origin", "same-origin") to FORBIDDEN,
        )
        for ((value, expected) in data) assertEquals(expected, refusal(uri = "/api/state", fetchSite = value), "$value")
    }

    @Test
    fun methods() {
        assertEquals(null, refusal(method = "GET"))
        for (method in listOf("HEAD", "POST", "PUT", "DELETE", "OPTIONS", "PATCH", "TRACE", "CONNECT", "BREW", "get")) {
            for (path in PAGE_PATHS + "/api/state" + "/nothing") {
                assertEquals(METHOD_NOT_ALLOWED, refusal(method = method, uri = path), "$method $path")
            }
        }
    }

    @Test
    fun paths() {
        for (path in PAGE_PATHS + listOf("/api/state", "/api/state?x=1", "/?x=1")) {
            assertEquals(null, refusal(uri = path), path)
        }
        val hostile = listOf(
            "/index.html", "/vendor/", "/vendor/cytoscape.LICENSE", "/favicon.ico", "/app.js/", "/APP.JS",
            "/../app.js", "/%2e%2e/app.js", "/%2Fapp.js", "/app.js;x", "/api/state/", "/api", "/web/app.js",
            "/" + "a".repeat(LONG_PATH),
        )
        for (path in hostile) assertEquals(NOT_FOUND, refusal(uri = path), path)
        // An absolute URI, or one with an authority.
        for (uri in listOf("http://127.0.0.1:$PORT/", "http://evil.example/app.js", "//app.js", "//127.0.0.1:$PORT/")) {
            assertEquals(BAD_REQUEST, refusal(uri = uri), uri)
        }
    }

    @Test
    fun order() {
        val evil = listOf("evil.example:$PORT")
        assertEquals(BAD_REQUEST, refusal(method = "POST", uri = "http://evil.example/", host = evil))
        assertEquals(FORBIDDEN, refusal(method = "POST", uri = "/nothing", host = evil))
        assertEquals(FORBIDDEN, refusal(method = "POST", uri = "/nothing", origin = listOf("http://evil.example")))
        assertEquals(METHOD_NOT_ALLOWED, refusal(method = "POST", uri = "/nothing", fetchSite = listOf("cross-site")))
        assertEquals(NOT_FOUND, refusal(uri = "/nothing", fetchSite = listOf("cross-site")))
        assertEquals(METHOD_NOT_ALLOWED, refusal(method = "POST", uri = "/api/state", fetchSite = listOf("cross-site")))
    }

    private fun refusal(
        method: String = "GET",
        uri: String = "/",
        host: List<String> = listOf("127.0.0.1:$PORT"),
        origin: List<String> = emptyList(),
        fetchSite: List<String> = emptyList(),
    ): Int? = RequestGuard.refusal(RequestGuard.Request(method, URI(uri), host, origin, fetchSite), PORT)

    private companion object {
        const val PORT = 8787
        const val LONG_PATH = 8000
        val PAGE_PATHS = listOf("/", "/app.js", "/style.css", "/vendor/cytoscape.min.js")
    }
}
