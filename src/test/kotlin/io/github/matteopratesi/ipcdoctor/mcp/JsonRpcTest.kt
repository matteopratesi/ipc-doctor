// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JsonRpcTest {
    @Test
    fun checksInTheirOrder() {
        val cases = listOf(
            // 1. An object: an array is a batch.
            "[]" to INVALID_NO_ID,
            "[$PING]" to INVALID_NO_ID,
            "1" to INVALID_NO_ID,
            "\"ping\"" to INVALID_NO_ID,
            "null" to INVALID_NO_ID,
            "true" to INVALID_NO_ID,
            // 2. A response, whatever its id.
            """{"jsonrpc":"2.0","id":9,"result":{}}""" to IGNORED,
            """{"jsonrpc":"2.0","id":null,"result":{}}""" to IGNORED,
            """{"jsonrpc":"2.0","id":{},"error":{"code":1,"message":"x"}}""" to IGNORED,
            """{"result":1}""" to IGNORED,
            // 3. The id: see validIds and invalidIds.
            """{"jsonrpc":"2.0","id":null,"method":"ping"}""" to INVALID_NO_ID,
            """{"id":true}""" to INVALID_NO_ID,
            // 4. A notification, never answered, even if malformed.
            """{"jsonrpc":"2.0","method":"notifications/initialized"}""" to "notification notifications/initialized {}",
            """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":2}}""" to
                """notification notifications/cancelled {"requestId":2}""",
            """{"method":"notifications/cancelled","params":{"requestId":2}}""" to IGNORED,
            """{"jsonrpc":"1.0","method":"x"}""" to IGNORED,
            """{"jsonrpc":"2.0","method":"x","params":[]}""" to IGNORED,
            """{"jsonrpc":"2.0","method":"x","params":null}""" to IGNORED,
            """{"jsonrpc":"2.0","method":"x","params":{"_meta":1}}""" to IGNORED,
            // 5. The method.
            """{"jsonrpc":"2.0","id":1}""" to "invalid 1 -32600 Invalid Request",
            """{"jsonrpc":"2.0","id":1,"method":5}""" to "invalid 1 -32600 Invalid Request",
            """{"jsonrpc":"2.0","id":1,"method":ping}""" to "invalid 1 -32600 Invalid Request",
            """{"jsonrpc":"2.0","id":"a","method":null}""" to "invalid \"a\" -32600 Invalid Request",
            """{"jsonrpc":"2.0"}""" to INVALID_NO_ID,
            "{}" to INVALID_NO_ID,
            // 6. The version.
            """{"id":1,"method":"ping"}""" to "invalid 1 -32600 Invalid Request",
            """{"jsonrpc":"1.0","id":1,"method":"ping"}""" to "invalid 1 -32600 Invalid Request",
            """{"jsonrpc":2.0,"id":1,"method":"ping"}""" to "invalid 1 -32600 Invalid Request",
            // 7. The params, and their _meta.
            """{"jsonrpc":"2.0","id":1,"method":"ping","params":[]}""" to "invalid 1 -32602 Invalid params",
            """{"jsonrpc":"2.0","id":1,"method":"ping","params":"x"}""" to "invalid 1 -32602 Invalid params",
            """{"jsonrpc":"2.0","id":1,"method":"ping","params":null}""" to "invalid 1 -32602 Invalid params",
            """{"jsonrpc":"2.0","id":1,"method":"ping","params":{"_meta":[]}}""" to "invalid 1 -32602 Invalid params",
            """{"jsonrpc":"2.0","id":1,"method":"ping","params":{"_meta":null}}""" to "invalid 1 -32602 Invalid params",
            // Valid.
            PING to "request 1 ping {}",
            """{"jsonrpc":"2.0","id":1,"method":"x","params":{"_meta":{}}}""" to """request 1 x {"_meta":{}}""",
            """ {"jsonrpc":"2.0","id":1,"method":"ping"}""" + "\r" to "request 1 ping {}",
        )
        for ((line, expected) in cases) assertEquals(expected, describe(line), line)
    }

    @Test
    fun blankLines() {
        for (line in listOf("", " ", "\t", "\r", " \t\r ")) assertEquals(IGNORED, describe(line), "[$line]")
    }

    @Test
    fun validIds() {
        val ids = listOf(
            "0", "-0", "-1", "123456789012345678", "-123456789012345678",
            "\"\"", "\"a\\\"b\"", "\"\\u2028\"", "\"\uD83D\uDE00\"", "\"\\ud800\"", "\"${"x".repeat(256)}\"",
        )
        for (id in ids) {
            val request = JsonRpc.read("""{"jsonrpc":"2.0","id":$id,"method":"ping"}""".toByteArray())
            assertTrue(request is Incoming.Request, id)
            val echoed = parse(JsonRpc.wire(JsonRpc.result(request.id, JsonObject(emptyMap()))))
            assertEquals(request.id, echoed["id"], id)
        }
        // An integer comes back with its digits.
        val big = JsonRpc.read("""{"jsonrpc":"2.0","id":123456789012345678,"method":"ping"}""".toByteArray())
        val wire = JsonRpc.wire(JsonRpc.result((big as Incoming.Request).id, JsonObject(emptyMap())))
        assertEquals("""{"jsonrpc":"2.0","id":123456789012345678,"result":{}}""" + "\n", wire.decodeToString())
    }

    @Test
    fun invalidIds() {
        val ids = listOf(
            "null", "1.0", "1e3", "true", "false", "abc", "{}", "[]", "[1]",
            "1234567890123456789", "\"${"x".repeat(257)}\"", "007", "-", "NaN", "0x10", "+1", "1e400",
        )
        for (id in ids) {
            assertEquals(INVALID_NO_ID, describe("""{"jsonrpc":"2.0","id":$id,"method":"ping"}"""), id)
            // Also with a malformed rest: the id is checked first.
            assertEquals(INVALID_NO_ID, describe("""{"id":$id}"""), id)
        }
    }

    @Test
    fun notJson() {
        val lines = listOf(
            "not json", "{", "{\"a\":", "{\"a\":1} x", "{\"a\":1}{\"b\":2}", "{\"a\":1,}", "{'a':1}",
            "{\"a\":1 /* c */}", "\uFEFF$PING",
        )
        for (line in lines) assertEquals(PARSE, describe(line), line)
        val nested = listOf(401, 100_000).flatMap { depth ->
            listOf("[".repeat(depth) + "]".repeat(depth), "{\"a\":".repeat(depth) + "1" + "}".repeat(depth))
        }
        for (line in nested) assertEquals(PARSE, describe(line), "${line.length}")
    }

    @Test
    fun notUtf8() {
        val ping = PING.toByteArray()
        val bad = listOf(
            // A continuation byte alone, 0xFF, an overlong '/', a surrogate in UTF-8, a sequence cut short.
            byteArrayOf(0x80.toByte()),
            byteArrayOf(0xff.toByte()),
            byteArrayOf(0xc0.toByte(), 0xaf.toByte()),
            byteArrayOf(0xed.toByte(), 0xa0.toByte(), 0x80.toByte()),
            byteArrayOf(0xe2.toByte(), 0x80.toByte()),
        )
        // Inside the string of the method, where the parser would take any char.
        val at = PING.indexOf("ping")
        for (bytes in bad) {
            val line = ping.copyOfRange(0, at) + bytes + ping.copyOfRange(at, ping.size)
            assertEquals(PARSE, describe(line), bytes.joinToString(" ") { "%02x".format(it) })
        }
        // Valid UTF-8 out of ASCII is read.
        assertEquals("request 1 pìng {}", describe(PING.replace("ping", "pìng")))
    }

    @Test
    fun repeatedKeys() {
        // The last value wins, as the parser reads it.
        assertEquals("request 2 ping {}", describe("""{"jsonrpc":"2.0","id":1,"id":2,"method":"ping"}"""))
        assertEquals("request 1 ping {}", describe("""{"jsonrpc":"2.0","id":1,"method":"x","method":"ping"}"""))
        assertEquals(INVALID_NO_ID, describe("""{"jsonrpc":"2.0","id":1,"id":null,"method":"ping"}"""))
        assertEquals(
            """request 1 ping {"a":2}""",
            describe("""{"jsonrpc":"2.0","id":1,"method":"ping","params":[],"params":{"a":2}}"""),
        )
    }

    @Test
    fun wireIsOneLineOfPrintableAscii() {
        val nasty = "a\u2028b\u0085c\u007fd\uD83D\uDE00e\uD800f\u0000g\n\r\t\"\\h é"
        val messages = listOf(
            JsonRpc.result(JsonPrimitive(nasty), buildJsonObject { put(nasty, nasty) }),
            JsonRpc.error(JsonPrimitive(7), JsonRpc.INVALID_PARAMS, nasty, buildJsonObject { put("requested", nasty) }),
            JsonRpc.error(null, JsonRpc.PARSE_ERROR, "Parse error"),
        )
        for (message in messages) {
            val wire = JsonRpc.wire(message)
            assertEquals('\n'.code.toByte(), wire.last())
            assertTrue(wire.dropLast(1).all { it in 0x20..0x7e }, wire.decodeToString())
            assertEquals(message, parse(wire))
        }
        assertEquals(
            """{"a":"\u00e9\u2028\ud83d\ude00\ud800\u007f"}""" + "\n",
            JsonRpc.wire(buildJsonObject { put("a", "é\u2028\uD83D\uDE00\uD800\u007f") }).decodeToString(),
        )
    }

    @Test
    fun errorWithoutAnId() {
        val error = JsonRpc.error(null, JsonRpc.INVALID_REQUEST, "Invalid Request")
        assertFalse("id" in error)
        assertEquals(
            """{"jsonrpc":"2.0","error":{"code":-32600,"message":"Invalid Request"}}""" + "\n",
            JsonRpc.wire(error).decodeToString(),
        )
        assertEquals(
            """{"jsonrpc":"2.0","id":"x","error":{"code":-32603,"message":"Internal error"}}""" + "\n",
            JsonRpc.wire(JsonRpc.error(JsonPrimitive("x"), JsonRpc.INTERNAL_ERROR, "Internal error")).decodeToString(),
        )
    }

    private fun describe(line: String): String = describe(line.toByteArray())

    private fun describe(line: ByteArray): String = when (val incoming = JsonRpc.read(line)) {
        is Incoming.Request -> "request ${incoming.id} ${incoming.method} ${incoming.params}"
        is Incoming.Notification -> "notification ${incoming.method} ${incoming.params}"
        Incoming.Ignored -> IGNORED
        is Incoming.Invalid -> "invalid ${incoming.id ?: "-"} ${incoming.code} ${incoming.message}"
    }

    private fun parse(wire: ByteArray): JsonObject = Json.parseToJsonElement(wire.decodeToString()) as JsonObject

    private companion object {
        const val PING = """{"jsonrpc":"2.0","id":1,"method":"ping"}"""
        const val IGNORED = "ignored"
        const val INVALID_NO_ID = "invalid - -32600 Invalid Request"
        const val PARSE = "invalid - -32700 Parse error"
    }
}
