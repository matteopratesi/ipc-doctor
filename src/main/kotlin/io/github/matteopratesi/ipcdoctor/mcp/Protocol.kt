// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** The name, title and version that the server gives of itself. */
internal data class ServerInfo(val name: String, val title: String, val version: String)

/**
 * A modern request carries its protocol version in `_meta`, and there is no session. A legacy
 * one comes after an initialize.
 */
internal enum class Era { MODERN, LEGACY }

/** What the server does with a request. */
internal sealed interface Answer {
    /** A response to write. */
    class Reply(val message: JsonObject) : Answer

    /** A valid call of the tool: the check is to run, and [id] gets a [Protocol.toolResult] for [era]. */
    class Call(val id: JsonPrimitive, val era: Era) : Answer
}

/**
 * The methods of the two eras, and their results: revision 2026-07-28 without a session,
 * 2025-11-25 and 2025-06-18 after an initialize. The only state is the revision agreed by the
 * last initialize that succeeded. The results that do not depend on the request are built once.
 * Not thread-safe.
 */
internal class Protocol(info: ServerInfo) {
    private var session: String? = null

    private val server = buildJsonObject {
        put("name", info.name)
        put("title", info.title)
        put("version", info.version)
    }
    private val meta = JsonObject(mapOf(META_SERVER to server))
    private val discover = buildJsonObject {
        put("resultType", COMPLETE)
        put("supportedVersions", SUPPORTED)
        put("capabilities", CAPABILITIES)
        put("ttlMs", 0)
        put("cacheScope", PUBLIC)
        put("_meta", meta)
    }
    private val initializeResults = LEGACY_VERSIONS.associateWith { version ->
        buildJsonObject {
            put("protocolVersion", version)
            put("capabilities", CAPABILITIES)
            put("serverInfo", server)
        }
    }
    private val modernTools = buildJsonObject {
        put("resultType", COMPLETE)
        put("tools", TOOLS)
        put("ttlMs", 0)
        put("cacheScope", PUBLIC)
        put("_meta", meta)
    }
    private val legacyTools = JsonObject(mapOf("tools" to TOOLS))

    /**
     * Whether a line whose id cannot be read gets an error without an id, as revisions 2026-07-28
     * and 2025-11-25 allow. Not in a session of 2025-06-18, whose error responses must have one.
     */
    val errorWithoutId: Boolean get() = session != ID_REQUIRED

    fun answer(request: Incoming.Request): Answer {
        val id = request.id
        val meta = request.params["_meta"] as? JsonObject
        if (meta == null || META_VERSION !in meta) return legacy(id, request.method, request.params)
        val version = JsonRpc.string(meta[META_VERSION])
        return when {
            version == null -> invalidParams(id)
            version !in MODERN_VERSIONS -> unsupported(id, version)
            meta[META_CAPABILITIES] !is JsonObject -> error(id, JsonRpc.INVALID_PARAMS, NO_CAPABILITIES)
            else -> modern(id, request.method, request.params)
        }
    }

    /** The result of a call of the tool, in the form of [era]: a single text block. */
    fun toolResult(text: ToolText, era: Era): JsonObject = buildJsonObject {
        if (era == Era.MODERN) put("resultType", COMPLETE)
        val block = buildJsonObject {
            put("type", "text")
            put("text", text.text)
        }
        put("content", JsonArray(listOf(block)))
        put("isError", text.isError)
        if (era == Era.MODERN) put("_meta", meta)
    }

    private fun modern(id: JsonPrimitive, method: String, params: JsonObject): Answer = when (method) {
        "server/discover" -> reply(id, discover)
        "tools/list" -> list(id, params, modernTools)
        "tools/call" -> call(id, params, Era.MODERN)
        else -> error(id, JsonRpc.METHOD_NOT_FOUND, METHOD_NOT_FOUND)
    }

    // The tools only after an initialize: before it, the request has no protocol version.
    private fun legacy(id: JsonPrimitive, method: String, params: JsonObject): Answer = when (method) {
        "initialize" -> initialize(id, params)
        "ping" -> reply(id, EMPTY)
        "server/discover" -> noVersion(id)
        "tools/list" -> if (session != null) list(id, params, legacyTools) else noVersion(id)
        "tools/call" -> if (session != null) call(id, params, Era.LEGACY) else noVersion(id)
        else -> error(id, JsonRpc.METHOD_NOT_FOUND, METHOD_NOT_FOUND)
    }

    // A version not served gets the first legacy one: the client goes on or closes. Both legacy
    // revisions require the capabilities and the information of the client, which are not read.
    private fun initialize(id: JsonPrimitive, params: JsonObject): Answer {
        val asked = JsonRpc.string(params["protocolVersion"])
        if (asked == null || params["capabilities"] !is JsonObject || params["clientInfo"] !is JsonObject) {
            return invalidParams(id)
        }
        val agreed = if (asked in LEGACY_VERSIONS) asked else LEGACY_VERSIONS.first()
        session = agreed
        return reply(id, initializeResults.getValue(agreed))
    }

    // The server gives no cursor, so none is valid.
    private fun list(id: JsonPrimitive, params: JsonObject, tools: JsonObject): Answer =
        if ("cursor" in params) error(id, JsonRpc.INVALID_PARAMS, INVALID_CURSOR) else reply(id, tools)

    // Arguments are an error of the call, not of the request: the tool takes none.
    private fun call(id: JsonPrimitive, params: JsonObject, era: Era): Answer {
        val name = JsonRpc.string(params["name"]) ?: return invalidParams(id)
        if (name != CheckTool.NAME) return error(id, JsonRpc.INVALID_PARAMS, "Unknown tool: ${echo(name)}")
        val arguments = params["arguments"] ?: return Answer.Call(id, era)
        return when {
            arguments !is JsonObject -> invalidParams(id)
            arguments.isNotEmpty() -> reply(id, toolResult(CheckTool.ARGUMENTS, era))
            else -> Answer.Call(id, era)
        }
    }

    private fun unsupported(id: JsonPrimitive, version: String): Answer {
        val data = buildJsonObject {
            put("supported", SUPPORTED)
            put("requested", echo(version))
        }
        return error(id, UNSUPPORTED_VERSION, "Unsupported protocol version", data)
    }

    private fun reply(id: JsonPrimitive, result: JsonObject): Answer = Answer.Reply(JsonRpc.result(id, result))

    private fun error(id: JsonPrimitive, code: Int, message: String, data: JsonObject? = null): Answer =
        Answer.Reply(JsonRpc.error(id, code, message, data))

    private fun invalidParams(id: JsonPrimitive): Answer = error(id, JsonRpc.INVALID_PARAMS, INVALID_PARAMS)

    private fun noVersion(id: JsonPrimitive): Answer = error(id, JsonRpc.INVALID_PARAMS, NO_VERSION)

    // A value of the request put in an error: printable, and short.
    private fun echo(value: String): String = PidinText.printable(value.take(MAX_ECHO))

    companion object {
        /** The revision served without a session. */
        val MODERN_VERSIONS = listOf("2026-07-28")

        /** The revisions served after an initialize. The first is offered to a client that asks for another. */
        val LEGACY_VERSIONS = listOf("2025-11-25", "2025-06-18")

        const val META_VERSION = "io.modelcontextprotocol/protocolVersion"
        const val META_CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
        const val META_SERVER = "io.modelcontextprotocol/serverInfo"
        const val UNSUPPORTED_VERSION = -32022

        /** The most chars of a value of the request that an error repeats: a tool name, a version. */
        const val MAX_ECHO = 64

        private const val ID_REQUIRED = "2025-06-18"
        private const val COMPLETE = "complete"
        private const val PUBLIC = "public"
        private const val METHOD_NOT_FOUND = "Method not found"
        private const val INVALID_PARAMS = "Invalid params"
        private const val NO_VERSION = "Invalid params: no protocol version"
        private const val NO_CAPABILITIES = "Invalid params: no client capabilities"
        private const val INVALID_CURSOR = "Invalid params: invalid cursor"
        private val EMPTY = JsonObject(emptyMap())
        private val CAPABILITIES = JsonObject(mapOf("tools" to EMPTY))
        private val SUPPORTED = JsonArray(MODERN_VERSIONS.map(::JsonPrimitive))
        private val TOOLS = JsonArray(listOf(CheckTool.definition))
    }
}
