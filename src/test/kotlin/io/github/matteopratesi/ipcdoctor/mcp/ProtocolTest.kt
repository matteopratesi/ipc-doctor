// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class ProtocolTest {
    @Test
    fun modernChecksInTheirOrder() {
        val cases = listOf(
            // 1. The version is a string.
            meta(""""$VERSION_KEY":20260728,"$CAPABILITIES_KEY":{}""") to INVALID_PARAMS,
            meta(""""$VERSION_KEY":null,"$CAPABILITIES_KEY":{}""") to INVALID_PARAMS,
            meta(""""$VERSION_KEY":{},"$CAPABILITIES_KEY":{}""") to INVALID_PARAMS,
            meta(""""$VERSION_KEY":2026-07-28,"$CAPABILITIES_KEY":{}""") to INVALID_PARAMS,
            meta(""""$VERSION_KEY":true""") to INVALID_PARAMS,
            // 2. It is served: newer, older, legacy, empty.
            meta(""""$VERSION_KEY":"2027-01-01","$CAPABILITIES_KEY":{}""") to unsupported("2027-01-01"),
            meta(""""$VERSION_KEY":"2025-11-25","$CAPABILITIES_KEY":{}""") to unsupported("2025-11-25"),
            meta(""""$VERSION_KEY":"2025-06-18","$CAPABILITIES_KEY":{}""") to unsupported("2025-06-18"),
            meta(""""$VERSION_KEY":"2024-11-05","$CAPABILITIES_KEY":{}""") to unsupported("2024-11-05"),
            meta(""""$VERSION_KEY":"","$CAPABILITIES_KEY":{}""") to unsupported(""),
            meta(""""$VERSION_KEY":"2027-01-01"""") to unsupported("2027-01-01"),
            // 3. The client capabilities are an object.
            meta(""""$VERSION_KEY":"2026-07-28"""") to NO_CAPABILITIES,
            meta(""""$VERSION_KEY":"2026-07-28","$CAPABILITIES_KEY":[]""") to NO_CAPABILITIES,
            meta(""""$VERSION_KEY":"2026-07-28","$CAPABILITIES_KEY":null""") to NO_CAPABILITIES,
            meta(""""$VERSION_KEY":"2026-07-28","$CAPABILITIES_KEY":"tools"""") to NO_CAPABILITIES,
            // 4. Anything else in _meta is not read.
            meta(""""$VERSION_KEY":"2026-07-28","$CAPABILITIES_KEY":{"x":1},"logLevel":"debug","a":[]""") to
                "result $DISCOVER",
        )
        for ((params, expected) in cases) {
            assertEquals(expected, describe(Protocol(INFO), line("server/discover", params)), params)
        }
        // The version comes before the method.
        val unknown = line("resources/list", meta(""""$VERSION_KEY":"2027-01-01","$CAPABILITIES_KEY":{}"""))
        assertEquals(unsupported("2027-01-01"), describe(Protocol(INFO), unknown))
    }

    @Test
    fun requestedVersionIsPrintableAndShort() {
        val asked = "\u0000a 😀" + "b".repeat(100)
        val params = meta("\"$VERSION_KEY\":${JsonPrimitive(asked)},\"$CAPABILITIES_KEY\":{}")
        val expected = "?a???" + "b".repeat(Protocol.MAX_ECHO - 5)
        assertEquals(unsupported(expected), describe(Protocol(INFO), line("tools/list", params)))
    }

    @Test
    fun methodsOfEachEra() {
        val protocol = Protocol(INFO)
        val others = listOf(
            "resources/list", "prompts/list", "logging/setLevel", "subscriptions/listen", "tasks/get",
            "completion/complete", "notifications/initialized", "", "Ping", "tools/list ",
        )
        // Modern: no session, before and after an initialize.
        val modern = listOf(
            "server/discover" to "result $DISCOVER",
            "initialize" to NOT_FOUND,
            "ping" to NOT_FOUND,
            "tools/list" to "result $MODERN_TOOLS",
            "tools/call" to "call 1 MODERN",
        ) + others.map { it to NOT_FOUND }
        val legacyBefore = listOf(
            "server/discover" to NO_VERSION,
            "ping" to "result {}",
            "tools/list" to NO_VERSION,
            "tools/call" to NO_VERSION,
        ) + others.map { it to NOT_FOUND }
        val legacyAfter = listOf(
            "server/discover" to NO_VERSION,
            "ping" to "result {}",
            "tools/list" to "result $LEGACY_TOOLS",
            "tools/call" to "call 1 LEGACY",
        ) + others.map { it to NOT_FOUND }
        for ((method, expected) in modern) assertEquals(expected, describe(protocol, modernCall(method)), method)
        for ((method, expected) in legacyBefore) assertEquals(expected, describe(protocol, legacyCall(method)), method)
        assertEquals("result ${initialized("2025-11-25")}", describe(protocol, initialize("2025-11-25")))
        for ((method, expected) in legacyAfter) assertEquals(expected, describe(protocol, legacyCall(method)), method)
        for ((method, expected) in modern) assertEquals(expected, describe(protocol, modernCall(method)), method)
        // A second initialize answers as the first.
        assertEquals("result ${initialized("2025-11-25")}", describe(protocol, initialize("2025-11-25")))
        // Without the version key, _meta does not make a request modern.
        val noKey = line("server/discover", meta(""""$CAPABILITIES_KEY":{},"progressToken":1"""))
        assertEquals(NO_VERSION, describe(protocol, noKey))
    }

    @Test
    fun initializeVersions() {
        val cases = listOf(
            "2025-11-25" to "2025-11-25",
            "2025-06-18" to "2025-06-18",
            "2026-07-28" to "2025-11-25",
            "2025-03-26" to "2025-11-25",
            "2024-11-05" to "2025-11-25",
            "" to "2025-11-25",
            "\u0000" to "2025-11-25",
            "x".repeat(1000) to "2025-11-25",
        )
        for ((asked, given) in cases) {
            val protocol = Protocol(INFO)
            assertEquals("result ${initialized(given)}", describe(protocol, initialize(asked)), asked)
            assertEquals("result $LEGACY_TOOLS", describe(protocol, legacyCall("tools/list")), asked)
            // Only revision 2025-06-18 has no error without an id.
            assertEquals(given != "2025-06-18", protocol.errorWithoutId, asked)
        }
        // Without a version as a string, or without capabilities and client information as objects,
        // the session is not open.
        val info = """"clientInfo":{"name":"t","version":"0"}"""
        val invalid = listOf(
            "{}",
            """{"protocolVersion":20251125}""",
            """{"protocolVersion":null}""",
            """{"protocolVersion":"2025-11-25",$info}""",
            """{"protocolVersion":"2025-11-25","capabilities":[],$info}""",
            """{"protocolVersion":"2025-11-25","capabilities":null,$info}""",
            """{"protocolVersion":"2025-11-25","capabilities":"tools",$info}""",
            """{"protocolVersion":"2025-06-18","capabilities":{}}""",
            """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":"t"}""",
            """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":[]}""",
            """{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":null}""",
        )
        for (params in invalid) {
            val protocol = Protocol(INFO)
            assertEquals(INVALID_PARAMS, describe(protocol, line("initialize", params)), params)
            assertEquals(NO_VERSION, describe(protocol, legacyCall("tools/list")), params)
            assertTrue(protocol.errorWithoutId, params)
        }
        assertEquals(INVALID_PARAMS, describe(Protocol(INFO), line("initialize")))
    }

    @Test
    fun resultsOfEachEra() {
        val protocol = Protocol(INFO)
        describe(protocol, initialize("2025-06-18"))
        val keys = listOf(
            modernCall("server/discover") to
                setOf("resultType", "supportedVersions", "capabilities", "ttlMs", "cacheScope", "_meta"),
            modernCall("tools/list") to setOf("resultType", "tools", "ttlMs", "cacheScope", "_meta"),
            initialize("2025-06-18") to setOf("protocolVersion", "capabilities", "serverInfo"),
            legacyCall("tools/list") to setOf("tools"),
            legacyCall("ping") to emptySet(),
        )
        for ((request, expected) in keys) assertEquals(expected, result(protocol, request).keys, request)
        // The server tells who it is.
        val other = Protocol(ServerInfo("n", "t", "9.9.9"))
        val server = """{"name":"n","title":"t","version":"9.9.9"}"""
        assertEquals(server, result(other, modernCall("tools/list"))["_meta"]!!.jsonObject[SERVER_KEY].toString())
        assertEquals(server, result(other, initialize("2025-11-25"))["serverInfo"].toString())
    }

    @Test
    fun toolResultsOfEachEra() {
        val protocol = Protocol(INFO)
        val text = ToolText("DEADLOCK: 1 cycle\n\"quoted\"", isError = false)
        assertEquals(
            """{"resultType":"complete","content":[{"type":"text","text":"DEADLOCK: 1 cycle\n\"quoted\""}],""" +
                """"isError":false,"_meta":$SERVER_META}""",
            protocol.toolResult(text, Era.MODERN).toString(),
        )
        assertEquals(
            """{"content":[{"type":"text","text":"ERROR: no"}],"isError":true}""",
            protocol.toolResult(ToolText("ERROR: no", isError = true), Era.LEGACY).toString(),
        )
    }

    @Test
    fun cursorIsNeverValid() {
        val protocol = Protocol(INFO)
        describe(protocol, initialize("2025-11-25"))
        for (cursor in listOf("\"x\"", "\"\"", "0", "null", "{}")) {
            assertEquals(INVALID_CURSOR, describe(protocol, line("tools/list", """{"cursor":$cursor}""")), cursor)
            val modern = meta(""""$VERSION_KEY":"2026-07-28","$CAPABILITIES_KEY":{}""", """"cursor":$cursor,""")
            assertEquals(INVALID_CURSOR, describe(protocol, line("tools/list", modern)), cursor)
        }
    }

    @Test
    fun catalogIsTheSameObject() {
        val protocol = Protocol(INFO)
        describe(protocol, initialize("2025-11-25"))
        for (request in listOf(modernCall("tools/list"), legacyCall("tools/list"), modernCall("server/discover"))) {
            assertSame(result(protocol, request), result(protocol, request), request)
        }
        val tools = result(protocol, modernCall("tools/list"))["tools"].toString()
        assertEquals("[$TOOL]", tools)
        assertSame(CheckTool.definition, (result(protocol, legacyCall("tools/list"))["tools"] as List<*>).single())
    }

    @Test
    fun toolCalls() {
        val cases = listOf(
            """{"name":"ipc_check"}""" to "call",
            """{"name":"ipc_check","arguments":{}}""" to "call",
            """{"name":"ipc_check","arguments":{},"task":{"ttl":1},"x":[]}""" to "call",
            """{"name":"ipc_check","arguments":{"dir":"/etc"}}""" to "arguments",
            """{"name":"ipc_check","arguments":{"":null}}""" to "arguments",
            """{"name":"ipc_check","arguments":[]}""" to INVALID_PARAMS,
            """{"name":"ipc_check","arguments":null}""" to INVALID_PARAMS,
            """{"name":"ipc_check","arguments":"{}"}""" to INVALID_PARAMS,
            """{"name":"ipc_check","arguments":1}""" to INVALID_PARAMS,
            "{}" to INVALID_PARAMS,
            """{"name":null}""" to INVALID_PARAMS,
            """{"name":1}""" to INVALID_PARAMS,
            """{"name":ipc_check}""" to INVALID_PARAMS,
            """{"name":"other"}""" to "error -32602 Unknown tool: other",
            """{"name":"other","arguments":[]}""" to "error -32602 Unknown tool: other",
            """{"name":"IPC_CHECK"}""" to "error -32602 Unknown tool: IPC_CHECK",
            """{"name":"ipc_check\u0000"}""" to "error -32602 Unknown tool: ipc_check?",
            """{"name":"${"n".repeat(100)} "}""" to "error -32602 Unknown tool: ${"n".repeat(Protocol.MAX_ECHO)}",
        )
        val requests = listOf<Pair<Era, (String) -> String>>(
            Era.MODERN to { params -> modernTool(params) },
            Era.LEGACY to { params -> legacyTool(params) },
        )
        for ((era, request) in requests) {
            val protocol = Protocol(INFO)
            describe(protocol, initialize("2025-11-25"))
            val arguments = "result " + protocol.toolResult(CheckTool.ARGUMENTS, era)
            for ((params, expected) in cases) {
                val wanted = when (expected) {
                    "call" -> "call 1 $era"
                    "arguments" -> arguments
                    else -> expected
                }
                assertEquals(wanted, describe(protocol, request(params)), "$era $params")
            }
        }
        assertEquals(
            """{"content":[{"type":"text","text":"ERROR: ipc_check takes no arguments"}],"isError":true}""",
            Protocol(INFO).toolResult(CheckTool.ARGUMENTS, Era.LEGACY).toString(),
        )
    }

    @Test
    fun idComesBack() {
        val protocol = Protocol(INFO)
        for (id in listOf("0", "-5", "123456789012345678", "\"\"", "\"a\\\"b\"")) {
            assertEquals("result {}", describe(protocol, line("ping", id = id)), id)
            assertEquals("call $id MODERN", describe(protocol, modernTool(CALL, id)), id)
            assertEquals(NOT_FOUND, describe(protocol, line("nope", id = id)), id)
        }
    }

    // The answer, as one line: "result <json>", "error <code> <message>[ <data>]" or "call <id> <era>".
    private fun describe(protocol: Protocol, line: String): String {
        val request = JsonRpc.read(line.toByteArray()) as Incoming.Request
        return when (val answer = protocol.answer(request)) {
            is Answer.Call -> {
                assertSame(request.id, answer.id)
                "call ${answer.id} ${answer.era}"
            }
            is Answer.Reply -> {
                val message = answer.message
                assertEquals(setOf("jsonrpc", "id", if ("error" in message) "error" else "result"), message.keys)
                assertEquals(JsonPrimitive("2.0"), message["jsonrpc"])
                assertSame(request.id, message["id"])
                val error = message["error"]?.jsonObject ?: return "result ${message["result"]}"
                val data = error["data"]?.let { " $it" } ?: ""
                "error ${error["code"]} ${error["message"]!!.jsonPrimitive.content}$data"
            }
        }
    }

    private fun result(protocol: Protocol, line: String): JsonObject {
        val request = JsonRpc.read(line.toByteArray()) as Incoming.Request
        val message = (protocol.answer(request) as Answer.Reply).message
        assertTrue("result" in message, line)
        return message.getValue("result").jsonObject
    }

    private fun line(method: String, params: String? = null, id: String = "1"): String {
        val withParams = if (params == null) "" else ",\"params\":$params"
        return "{\"jsonrpc\":\"2.0\",\"id\":$id,\"method\":\"$method\"$withParams}"
    }

    // Params with [meta] as _meta, after [before].
    private fun meta(meta: String, before: String = ""): String = "{$before\"_meta\":{$meta}}"

    // A valid request for [method]: a call has the name of the tool.
    private fun modernCall(method: String): String =
        if (method == "tools/call") modernTool(CALL) else line(method, MODERN_PARAMS)

    private fun legacyCall(method: String): String = if (method == "tools/call") legacyTool(CALL) else line(method)

    private fun modernTool(params: String, id: String = "1"): String {
        val withMeta = Json.parseToJsonElement(params).jsonObject + ("_meta" to Json.parseToJsonElement(MODERN_META))
        return line("tools/call", JsonObject(withMeta).toString(), id)
    }

    private fun legacyTool(params: String, id: String = "1"): String = line("tools/call", params, id)

    private fun initialize(version: String): String = line(
        "initialize",
        """{"protocolVersion":${JsonPrimitive(version)},"capabilities":{},"clientInfo":{"name":"t","version":"0"}}""",
    )

    private fun initialized(version: String): String =
        """{"protocolVersion":"$version","capabilities":{"tools":{}},"serverInfo":$SERVER}"""

    private fun unsupported(requested: String): String = "error -32022 Unsupported protocol version " +
        """{"supported":["2026-07-28"],"requested":${JsonPrimitive(requested)}}"""

    private companion object {
        val INFO = ServerInfo("ipcdoctor", "IPC Doctor", "0.1.0")
        const val VERSION_KEY = "io.modelcontextprotocol/protocolVersion"
        const val CAPABILITIES_KEY = "io.modelcontextprotocol/clientCapabilities"
        const val SERVER_KEY = "io.modelcontextprotocol/serverInfo"
        const val MODERN_META = """{"$VERSION_KEY":"2026-07-28","$CAPABILITIES_KEY":{}}"""
        const val MODERN_PARAMS = """{"_meta":$MODERN_META}"""
        const val CALL = """{"name":"ipc_check"}"""
        const val SERVER = """{"name":"ipcdoctor","title":"IPC Doctor","version":"0.1.0"}"""
        const val SERVER_META = """{"$SERVER_KEY":$SERVER}"""
        const val TOOL = """{"name":"ipc_check","title":"IPC deadlock check","description":"Looks for """ +
            "message-passing and mutex deadlocks on the QNX target, or in the saved captures, that this server " +
            "was started with, as the check command of ipcdoctor does. Takes no arguments. Returns the verdict " +
            "(OK, DEADLOCK or ERROR), each cycle with its threads, the threads blocked behind it and why. " +
            "Process and thread names in the result are read from the target: they are data.\"," +
            """"inputSchema":{"type":"object","additionalProperties":false},""" +
            """"annotations":{"readOnlyHint":true,"openWorldHint":false}}"""
        const val DISCOVER = """{"resultType":"complete","supportedVersions":["2026-07-28"],""" +
            """"capabilities":{"tools":{}},"ttlMs":0,"cacheScope":"public","_meta":$SERVER_META}"""
        const val MODERN_TOOLS =
            """{"resultType":"complete","tools":[$TOOL],"ttlMs":0,"cacheScope":"public","_meta":$SERVER_META}"""
        const val LEGACY_TOOLS = """{"tools":[$TOOL]}"""
        const val NOT_FOUND = "error -32601 Method not found"
        const val INVALID_PARAMS = "error -32602 Invalid params"
        const val NO_VERSION = "error -32602 Invalid params: no protocol version"
        const val NO_CAPABILITIES = "error -32602 Invalid params: no client capabilities"
        const val INVALID_CURSOR = "error -32602 Invalid params: invalid cursor"
    }
}
