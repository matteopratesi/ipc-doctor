// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** A line read as a JSON-RPC message. */
internal sealed interface Incoming {
    /** [params] is empty if the request has none. */
    class Request(val id: JsonPrimitive, val method: String, val params: JsonObject) : Incoming

    /** Never answered. [params] is empty if the notification has none. */
    class Notification(val method: String, val params: JsonObject) : Incoming

    /** A response, a blank line or a malformed notification: never answered. */
    data object Ignored : Incoming

    /** To be answered with an error. [id] is null if it could not be read. */
    class Invalid(val id: JsonPrimitive?, val code: Int, val message: String) : Incoming
}

/**
 * JSON-RPC 2.0 messages, one on each line. A line is read as strict UTF-8, and each field is
 * checked for its type: the parser also takes unquoted values. A request id is kept only if it is
 * a string of at most [MAX_ID_LENGTH] chars or an integer of at most 18 digits. A message is
 * written as one line of printable ASCII.
 */
internal object JsonRpc {
    const val PARSE_ERROR = -32700
    const val INVALID_REQUEST = -32600
    const val METHOD_NOT_FOUND = -32601
    const val INVALID_PARAMS = -32602
    const val INTERNAL_ERROR = -32603
    const val MAX_ID_LENGTH = 256

    private const val VERSION = "2.0"
    private const val HEX = "0123456789abcdef"
    private const val SPACE = ' '.code.toByte()
    private const val TAB = '\t'.code.toByte()
    private const val CR = '\r'.code.toByte()

    // The bytes that \uXXXX adds in place of one char.
    private const val ESCAPE_EXTRA = 5
    private val INTEGER = Regex("-?(0|[1-9][0-9]{0,17})")
    private val PRINTABLE = ' '..'~'
    private val EMPTY = JsonObject(emptyMap())

    /** A line that is not JSON: the same each time. */
    val NOT_JSON = Incoming.Invalid(null, PARSE_ERROR, "Parse error")

    /** An invalid request whose id cannot be read: the same each time. */
    val INVALID_WITHOUT_ID = Incoming.Invalid(null, INVALID_REQUEST, "Invalid Request")

    /** The message on [line], without its newline. Never throws. */
    fun read(line: ByteArray): Incoming {
        if (line.all { it == SPACE || it == TAB || it == CR }) return Incoming.Ignored
        val element = parse(line) ?: return NOT_JSON
        // An array is a batch: not served since 2025-06-18.
        val message = element as? JsonObject ?: return invalidRequest(null)
        // The server sends no request, so a response is never expected.
        if ("method" !in message && ("result" in message || "error" in message)) return Incoming.Ignored
        val idElement = message["id"]
        val id = (idElement as? JsonPrimitive)?.takeIf(::validId)
        if (idElement != null && id == null) return invalidRequest(null)
        val method = string(message["method"])
        val params = message["params"]
        val version = string(message["jsonrpc"]) == VERSION
        return when {
            id == null && method != null -> notification(method, params, version)
            id == null || method == null || !version -> invalidRequest(id)
            params != null && !validParams(params) -> Incoming.Invalid(id, INVALID_PARAMS, "Invalid params")
            else -> Incoming.Request(id, method, params as? JsonObject ?: EMPTY)
        }
    }

    fun result(id: JsonPrimitive, result: JsonObject): JsonObject = buildJsonObject {
        put("jsonrpc", VERSION)
        put("id", id)
        put("result", result)
    }

    /** An error response, without an id if [id] is null. */
    fun error(id: JsonPrimitive?, code: Int, message: String, data: JsonObject? = null): JsonObject = buildJsonObject {
        put("jsonrpc", VERSION)
        if (id != null) put("id", id)
        put(
            "error",
            buildJsonObject {
                put("code", code)
                put("message", message)
                if (data != null) put("data", data)
            },
        )
    }

    /**
     * [message] as one line of printable ASCII that ends with '\n'. The compact form is ASCII
     * outside strings; in a string, each char outside 0x20-0x7E becomes \uXXXX, one UTF-16 unit
     * at a time.
     */
    fun wire(message: JsonObject): ByteArray {
        val text = message.toString()
        val escaped = text.count { it !in PRINTABLE }
        val bytes = ByteArray(text.length + escaped * ESCAPE_EXTRA + 1)
        var i = 0
        for (c in text) {
            if (c in PRINTABLE) {
                bytes[i++] = c.code.toByte()
            } else {
                bytes[i++] = '\\'.code.toByte()
                bytes[i++] = 'u'.code.toByte()
                bytes[i++] = hex(c, 12)
                bytes[i++] = hex(c, 8)
                bytes[i++] = hex(c, 4)
                bytes[i++] = hex(c, 0)
            }
        }
        bytes[i] = '\n'.code.toByte()
        return bytes
    }

    // Null if the line is not UTF-8 or not JSON.
    private fun parse(line: ByteArray): JsonElement? {
        val decoder = Charsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
        val text = try {
            decoder.decode(ByteBuffer.wrap(line)).toString()
        } catch (ignored: CharacterCodingException) {
            return null
        }
        return try {
            Json.parseToJsonElement(text)
        } catch (ignored: SerializationException) {
            null
        }
    }

    // A malformed notification is not served either.
    private fun notification(method: String, params: JsonElement?, version: Boolean): Incoming =
        if (version && (params == null || validParams(params))) {
            Incoming.Notification(method, params as? JsonObject ?: EMPTY)
        } else {
            Incoming.Ignored
        }

    private fun invalidRequest(id: JsonPrimitive?): Incoming =
        if (id == null) INVALID_WITHOUT_ID else Incoming.Invalid(id, INVALID_REQUEST, "Invalid Request")

    private fun validId(id: JsonPrimitive): Boolean = if (id.isString) {
        id.content.length <= MAX_ID_LENGTH
    } else {
        id !is JsonNull && INTEGER.matches(id.content)
    }

    // An object, with _meta an object if it has one.
    private fun validParams(params: JsonElement): Boolean {
        val meta = (params as? JsonObject ?: return false)["_meta"]
        return meta == null || meta is JsonObject
    }

    /** The content of [element] if it is a JSON string: the parser also takes unquoted values. */
    fun string(element: JsonElement?): String? = (element as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun hex(c: Char, shift: Int): Byte = HEX[(c.code shr shift) and 0xf].code.toByte()
}
