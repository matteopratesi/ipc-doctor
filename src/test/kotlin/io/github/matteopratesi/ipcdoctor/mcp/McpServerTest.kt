// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

class McpServerTest {
    @Test
    fun legacySession() {
        val served = served(INIT, INITIALIZED, legacy(5, "tools/list"), legacyCall(2))
        assertEquals(Ended.INPUT_CLOSED, served.ended)
        assertEquals(listOf("1", "5", "2"), served.messages.map { it["id"].toString() })
        val initialize = served.messages[0].result()
        assertEquals(JsonPrimitive("2025-11-25"), initialize["protocolVersion"])
        assertEquals(setOf("protocolVersion", "capabilities", "serverInfo"), initialize.keys)
        val tool = served.messages[1].result()["tools"]!!.jsonArray.single().jsonObject
        assertEquals(CheckTool.NAME, tool["name"]!!.content())
        assertEquals(
            """{"content":[{"type":"text","text":"$TEXT_OK_JSON"}],"isError":false}""",
            served.messages[2].result().toString(),
        )
        assertEquals(emptyList(), served.log)
    }

    @Test
    fun modernSession() {
        val served = served(modern(1, "server/discover"), modern(2, "tools/list"), modernCall(3))
        assertEquals(Ended.INPUT_CLOSED, served.ended)
        assertEquals(listOf("1", "2", "3"), served.messages.map { it["id"].toString() })
        assertEquals(JsonPrimitive("complete"), served.messages[0].result()["resultType"])
        assertEquals(JsonPrimitive("complete"), served.messages[1].result()["resultType"])
        val call = served.messages[2].result()
        assertEquals(setOf("resultType", "content", "isError", "_meta"), call.keys)
        assertEquals(TEXT_OK, call.text())
    }

    @Test
    fun bothErasInOneSession() {
        val served = served(
            legacy(1, "tools/list"),
            modern(2, "server/discover"),
            INIT,
            legacy(3, "tools/list"),
            modern(4, "tools/list"),
            legacy(5, "ping"),
            modern(6, "ping"),
            modernCall(7),
        )
        assertEquals(listOf("1", "2", "1", "3", "4", "5", "6", "7"), served.messages.map { it["id"].toString() })
        assertEquals(JsonRpc.INVALID_PARAMS, served.messages[0].errorCode())
        assertEquals(setOf("tools"), served.messages[3].result().keys)
        assertEquals(JsonPrimitive("complete"), served.messages[4].result()["resultType"])
        assertEquals(JsonObject(emptyMap()), served.messages[5].result())
        assertEquals(JsonRpc.METHOD_NOT_FOUND, served.messages[6].errorCode())
        assertEquals(TEXT_OK, served.messages[7].result().text())
    }

    @Test
    fun clientOfBothEras() {
        // Its version is served.
        live().use { assertEquals("2026-07-28 $TEXT_OK", dualEraClient(it, "2026-07-28")) }
        // A newer one: the client takes one from the error, and does not fall back to initialize.
        live().use { assertEquals("2026-07-28 $TEXT_OK", dualEraClient(it, "2027-01-01")) }
        // An error that is not about the version: the client falls back to initialize.
        live().use { assertEquals("2025-11-25 $TEXT_OK", dualEraClient(it, "2026-07-28", capabilities = false)) }
    }

    @Test
    fun checkThatThrows() {
        val served = served(INIT, legacyCall(2), legacy(3, "ping")) { throw IllegalStateException("boom\u001b[2J\n") }
        assertEquals(Ended.INPUT_CLOSED, served.ended)
        val call = served.byId("2")
        assertEquals(JsonRpc.INTERNAL_ERROR, call.errorCode())
        assertEquals("Internal error", call["error"]!!.jsonObject["message"]!!.content())
        assertFalse("data" in call["error"]!!.jsonObject)
        assertEquals(JsonObject(emptyMap()), served.byId("3").result())
        assertEquals(listOf("internal error: java.lang.IllegalStateException: boom?[2J?"), served.log)
    }

    @Test
    fun checkOutOfMemory() {
        val served = served(INIT, legacyCall(2), legacy(3, "ping")) { throw OutOfMemoryError("test") }
        val call = served.byId("2").result()
        assertEquals("ERROR: out of memory", call.text())
        assertEquals(JsonPrimitive(true), call["isError"])
        assertEquals(emptyList(), served.log)
    }

    @Test
    fun aCheckAtATime() {
        val check = Held()
        live(check).use { server ->
            server.send(INIT)
            assertEquals("1", server.next()["id"].toString())
            server.send(legacyCall(2))
            check.started.awaitOrFail("the check did not start")
            // The others are answered while the check runs; a second call is refused.
            server.send(legacyCall(3), legacy(4, "ping"), legacy(5, "tools/list"), modern(6, "server/discover"))
            val busy = server.next()
            assertEquals("3", busy["id"].toString())
            assertEquals("ERROR: a check is already running", busy.result().text())
            assertEquals(JsonPrimitive(true), busy.result()["isError"])
            assertEquals(listOf("4", "5", "6"), List(3) { server.next()["id"].toString() })
            check.release.countDown()
            val answer = server.next()
            assertEquals("2", answer["id"].toString())
            assertEquals(TEXT_OK, answer.result().text())
            // The next call runs.
            server.send(legacyCall(7))
            assertEquals(TEXT_OK, server.next().result().text())
            assertEquals(Ended.INPUT_CLOSED, server.end())
            assertEquals(2, check.calls.get())
            assertEquals(1, check.interrupted.count)
        }
    }

    @Test
    fun cancelledCheck() {
        for (id in listOf("2", "\"two\"")) {
            val check = Held()
            live(check).use { server ->
                server.send(modernCall(id))
                check.started.awaitOrFail("the check did not start")
                server.send(cancel(id))
                check.interrupted.awaitOrFail("the check was not interrupted")
                server.send(legacy(3, "ping"))
                assertEquals("3", server.next()["id"].toString())
                // The next call runs, once the cancelled one is done.
                check.release.countDown()
                server.send(legacy(4, "ping"))
                assertEquals(Ended.INPUT_CLOSED, server.end())
                val ids = server.out.messages().map { it["id"].toString() }
                assertEquals(listOf("3", "4"), ids)
            }
        }
    }

    @Test
    fun cancellationsThatDoNothing() {
        val others = listOf(
            cancel("\"2\""),
            cancel("3"),
            cancel("2.0"),
            cancel("null"),
            """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{}}""",
            """{"jsonrpc":"2.0","method":"notifications/cancelled"}""",
            """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"id":2}}""",
            """{"method":"notifications/cancelled","params":{"requestId":2}}""",
            """{"jsonrpc":"2.0","method":"notifications/canceled","params":{"requestId":2}}""",
        )
        val check = Held()
        live(check).use { server ->
            server.send(modernCall("2"))
            check.started.awaitOrFail("the check did not start")
            server.send(*others.toTypedArray())
            // Served in order: once the ping is answered, the notifications have been read.
            server.send(legacy(3, "ping"))
            assertEquals("3", server.next()["id"].toString())
            assertEquals(1, check.interrupted.count)
            check.release.countDown()
            assertEquals(TEXT_OK, server.next().result().text())
            // After its end, a call cannot be cancelled.
            server.send(cancel("2"), legacy(4, "ping"))
            assertEquals("4", server.next()["id"].toString())
            assertEquals(Ended.INPUT_CLOSED, server.end())
            assertEquals(1, check.calls.get())
        }
    }

    @Test
    fun inputEndsDuringACheck() {
        val check = Held()
        val served = CountDownLatch(1)
        live(check, inputEnd = served::countDown).use { server ->
            server.send(modernCall("2"))
            check.started.awaitOrFail("the check did not start")
            server.feed.end()
            // The server has served the end of the input, and the check still runs: an interrupt
            // sent at the end shows here, or in the result, as the release comes after it.
            served.awaitOrFail("the end of the input was not served")
            assertEquals(1L, check.interrupted.count, "the check was interrupted")
            check.release.countDown()
            assertEquals(Ended.INPUT_CLOSED, server.ended())
            assertEquals(listOf(TEXT_OK), server.out.messages().map { it.result().text() })
        }
    }

    @Test
    fun outputThatFails() {
        val failing = object : OutputStream() {
            override fun write(b: Int) = throw IOException("broken pipe")
        }
        val log = mutableListOf<String>()
        val input = ByteArrayInputStream(lines(INIT, legacy(2, "ping")).toByteArray())
        val ended = bounded { McpServer(input, failing, { OK }, INFO, WAITS, log::add).serve() }
        assertEquals(Ended.OUTPUT_FAILED, ended)
        assertEquals(emptyList(), log)
        // The check in progress is interrupted.
        val check = Held()
        live(check, failing).use { server ->
            server.send(modernCall("2"))
            check.started.awaitOrFail("the check did not start")
            server.send(legacy(3, "ping"))
            assertEquals(Ended.OUTPUT_FAILED, server.ended())
            check.interrupted.awaitOrFail("the check was not interrupted")
        }
    }

    @Test
    fun outputThatBlocks() {
        // A client that keeps standard output open and reads no more.
        val stalled = Stalled()
        val check = Held()
        try {
            live(check, stalled, Waits(1, WAIT_NANOS, WAIT_NANOS)).use { server ->
                server.send(modernCall("2"))
                check.started.awaitOrFail("the check did not start")
                server.send(legacy(3, "ping"))
                assertEquals(Ended.OUTPUT_BLOCKED, server.ended())
                check.interrupted.awaitOrFail("the check was not interrupted")
            }
        } finally {
            stalled.release.countDown()
        }
    }

    @Test
    fun checkPastItsLimit() {
        // A check that an interrupt does not end at once, as a read that returns later.
        val check = Stuck()
        try {
            live(check, waits = Waits(WAIT_NANOS, 1, WAIT_NANOS)).use { server ->
                server.send(modernCall("2"))
                val answer = server.next()
                assertEquals("2", answer["id"].toString())
                assertEquals("ERROR: the check did not end within its limit", answer.result().text())
                assertEquals(JsonPrimitive(true), answer.result()["isError"])
                check.interrupted.awaitOrFail("the check was not interrupted")
                // Until it ends, no other check starts.
                server.send(modernCall("3"))
                assertEquals("ERROR: a check is already running", server.next().result().text())
                // Its end gets no answer, and the server goes on.
                check.release.countDown()
                server.send(legacy(4, "ping"))
                assertEquals(Ended.INPUT_CLOSED, server.end())
                assertEquals(listOf("2", "3", "4"), server.out.messages().map { it["id"].toString() })
                assertEquals(1, check.calls.get())
            }
        } finally {
            check.release.countDown()
        }
    }

    @Test
    fun checkThatDoesNotStop() {
        // A check that an interrupt does not end, as a read that does not return: the server stops
        // once the check has had its wait to end, with the input open or after its end.
        for (endInput in listOf(false, true)) {
            val check = Stuck()
            try {
                live(check, waits = Waits(WAIT_NANOS, 1, 1)).use { server ->
                    server.send(modernCall("2"))
                    if (endInput) server.feed.end()
                    assertEquals(Ended.CHECK_STUCK, server.ended())
                    check.interrupted.awaitOrFail("the check was not interrupted")
                    val texts = server.out.messages().map { it.result().text() }
                    assertEquals(listOf("ERROR: the check did not end within its limit"), texts)
                }
            } finally {
                check.release.countDown()
            }
        }
    }

    @Test
    fun checkThatEndsDuringAWrite() {
        // A check that ends while the server writes the error of its call: once the write ends,
        // the wait for the end of the check has passed, and the server takes the end of the input
        // before the end of the check. A check that has ended is not stuck.
        val check = Stuck()
        val output = HeldOutput()
        try {
            live(check, output, Waits(WAIT_NANOS, 1, 1)).use { server ->
                server.send(modernCall("2"))
                output.holding.awaitOrFail("the error was not written")
                check.interrupted.awaitOrFail("the check was not interrupted")
                server.feed.end()
                server.feed.endRead.awaitOrFail("the end of the input was not read")
                // Each thread ends once its event is on the queue of the server.
                joinOrFail(server.feed.reader, "the reader of the input did not end")
                check.release.countDown()
                joinOrFail(check.thread, "the check did not end")
                output.release.countDown()
                assertEquals(Ended.INPUT_CLOSED, server.ended())
                val texts = output.out.messages().map { it.result().text() }
                assertEquals(listOf("ERROR: the check did not end within its limit"), texts)
                assertEquals(1, check.calls.get())
            }
        } finally {
            check.release.countDown()
            output.release.countDown()
        }
    }

    @Test
    fun inputThatFails() {
        val lines = lines(legacy(1, "ping")).toByteArray()
        val failing = object : InputStream() {
            var sent = false

            override fun read(): Int = throw IOException("input/output error")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) throw IOException("input/output error")
                sent = true
                lines.copyInto(b, off)
                return lines.size
            }
        }
        val out = Lines()
        assertEquals(Ended.INPUT_FAILED, bounded { McpServer(failing, out, { OK }, INFO, WAITS) {}.serve() })
        // The line before the failure is answered.
        assertEquals(listOf("1"), out.messages().map { it["id"].toString() })
    }

    @Test
    fun tenThousandPings() {
        val pings = (0 until 10_000).map { legacy(it, "ping") }
        val served = served(*pings.toTypedArray())
        assertEquals((0 until 10_000).map { "$it" }, served.messages.map { it["id"].toString() })
        assertTrue(served.messages.all { it.result() == JsonObject(emptyMap()) })
    }

    @Test
    fun argumentsAreRefused() {
        val calls = AtomicInteger()
        val call = """{"jsonrpc":"2.0","id":2,"method":"tools/call",""" +
            """"params":{"name":"ipc_check","arguments":{"dir":"/"}}}"""
        val served = served(INIT, call) {
            calls.incrementAndGet()
            OK
        }
        val result = served.byId("2").result()
        assertEquals("ERROR: ipc_check takes no arguments", result.text())
        assertEquals(JsonPrimitive(true), result["isError"])
        assertEquals(0, calls.get())
    }

    @Test
    fun linesAtTheLimitAndOver() {
        val head = """{"jsonrpc":"2.0","id":1,"method":"ping","params":{"x":""""
        val tail = """"}}"""
        val atLimit = head + "a".repeat(McpServer.MAX_LINE_BYTES - head.length - tail.length) + tail
        assertEquals(McpServer.MAX_LINE_BYTES, atLimit.length)
        val over = atLimit.replaceFirst("\"a", "\"aa")
        val served = served(atLimit, over, legacy(8, "ping"))
        assertEquals(3, served.messages.size)
        assertEquals(JsonObject(emptyMap()), served.messages[0].result())
        assertEquals(
            """{"jsonrpc":"2.0","error":{"code":-32600,"message":"Invalid Request: message too long"}}""",
            served.messages[1].toString(),
        )
        assertEquals("8", served.messages[2]["id"].toString())
    }

    @Test
    fun linesThatAreNotRequests() {
        val served = served(
            "not json",
            "[]",
            """{"jsonrpc":"2.0","id":null,"method":"ping"}""",
            """{"jsonrpc":"2.0","id":1.5,"method":"ping"}""",
            """{"jsonrpc":"2.0","id":abc,"method":"ping"}""",
            """{"jsonrpc":"2.0","id":7,"method":"nope"}""",
            """{"jsonrpc":"2.0","id":"a","method":"ping"}""",
            "",
            """{"jsonrpc":"2.0","method":"notifications/unknown"}""",
            """{"jsonrpc":"2.0","id":9,"result":{}}""",
            legacy(8, "ping"),
        )
        val described = served.messages.map { message ->
            val error = message["error"]?.jsonObject
            "${message["id"] ?: "-"} ${error?.get("code") ?: message["result"]}"
        }
        assertEquals(
            listOf("- -32700", "- -32600", "- -32600", "- -32600", "- -32600", "7 -32601", "\"a\" {}", "8 {}"),
            described,
        )
        assertEquals(emptyList(), served.log)
    }

    @Test
    fun errorsWithoutAnIdInEachRevision() {
        // Lines whose id cannot be read: too long, not JSON, a batch.
        val unread = listOf("x".repeat(McpServer.MAX_LINE_BYTES + 1), "not json", "[]")
        // Revisions 2026-07-28 and 2025-11-25 have errors without an id: before an initialize,
        // and in a session of 2025-11-25.
        for (init in listOf(emptyList(), listOf(INIT))) {
            val served = served(*(init + unread + legacy(8, "ping")).toTypedArray())
            val described = served.messages.map { "${it["id"] ?: "-"} ${it["error"]?.jsonObject?.get("code") ?: "-"}" }
            assertEquals(init.map { "1 -" } + listOf("- -32600", "- -32700", "- -32600", "8 -"), described)
            assertEquals(emptyList(), served.log)
        }
        // In a session of 2025-06-18, whose errors must have an id: no answer, and a line on
        // standard error.
        val served = served(INIT.replace("\"2025-11-25\"", "\"2025-06-18\""), *unread.toTypedArray(), legacy(8, "ping"))
        assertEquals(listOf("1", "8"), served.messages.map { it["id"].toString() })
        val log = listOf("Invalid Request: message too long", "Parse error", "Invalid Request").map {
            "no answer to a line whose id cannot be read: $it"
        }
        assertEquals(log, served.log)
    }

    @Test
    fun namesFromTheTarget() {
        // A name can hold quotes, a line of the protocol, controls and bytes out of ASCII.
        val name = "x\"}]}\n{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}\u0000\u001b[0mé \\"
        val report = Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 1, error = name)
        val served = served(INIT, legacyCall(2), legacy(3, "ping")) { report }
        assertEquals(3, served.messages.size)
        val text = served.byId("2").result().text()
        assertEquals("ERROR: x\"}]}?{\"jsonrpc\":\"2.0\",\"id\":1,\"result\":{}}??[0m??\\", text)
    }

    // A client of both eras, as the page on the stdio transport says: it probes with
    // server/discover and the version it prefers. A result: the server is modern. An error with the
    // versions supported: it takes one of them. Any other error: it falls back to initialize.
    // Returns the version used and the text of a call of the tool.
    private fun dualEraClient(server: Live, preferred: String, capabilities: Boolean = true): String {
        val known = listOf("2026-07-28", "2025-11-25", "2025-06-18")
        var version = preferred
        repeat(2) { attempt ->
            val meta = META_KEYS.format(version, if (capabilities) ",\"$CAPABILITIES\":{}" else "")
            server.send("""{"jsonrpc":"2.0","id":"p$attempt","method":"server/discover","params":{"_meta":$meta}}""")
            val answer = server.next()
            val error = answer["error"]?.jsonObject
            if (error == null) {
                val offered = answer.result()["supportedVersions"]!!.jsonArray.map { it.content() }
                val chosen = offered.first { it in known }
                val chosenMeta = META_KEYS.format(chosen, ",\"$CAPABILITIES\":{}")
                val params = """{"name":"ipc_check","_meta":$chosenMeta}"""
                server.send("""{"jsonrpc":"2.0","id":"c","method":"tools/call","params":$params}""")
                return "$chosen ${server.next().result().text()}"
            }
            val supported = error["data"]?.jsonObject?.get("supported")?.jsonArray?.map { it.content() }
            if (error["code"] != JsonPrimitive(Protocol.UNSUPPORTED_VERSION) || supported == null) {
                server.send(INIT)
                val agreed = server.next().result()["protocolVersion"]!!.content()
                server.send(INITIALIZED, legacyCall(9))
                return "$agreed ${server.next().result().text()}"
            }
            version = supported.first { it in known }
        }
        return fail("no version agreed")
    }

    // Lines served up to the end of the input, on a thread of its own: the wait for it has a bound.
    private fun served(vararg lines: String, check: () -> Report = { OK }): Served {
        val out = Lines()
        val log = mutableListOf<String>()
        val input = ByteArrayInputStream(lines(*lines).toByteArray())
        val ended = bounded { McpServer(input, out, check, INFO, WAITS, log::add).serve() }
        return Served(ended, out.messages(), log)
    }

    private fun live(
        check: () -> Report = { OK },
        output: OutputStream? = null,
        waits: Waits = WAITS,
        inputEnd: () -> Unit = {},
    ) = Live(check, output, waits, inputEnd).also { it.start() }

    private class Served(val ended: Ended, val messages: List<JsonObject>, val log: List<String>) {
        fun byId(id: String): JsonObject = messages.single { it["id"].toString() == id }
    }

    // A server on a thread of its own, fed a line at a time. Closing ends its input. [inputEnd] is
    // called once the server has served the end of its input.
    private class Live(
        check: () -> Report,
        output: OutputStream?,
        waits: Waits,
        inputEnd: () -> Unit,
    ) : AutoCloseable {
        val feed = Feed()
        val out = Lines()
        val log = ConcurrentLinkedQueue<String>()
        private val task = FutureTask {
            val server = McpServer(feed, output ?: out, check, INFO, waits) { log += it }
            server.onInputEnd = inputEnd
            server.serve()
        }

        fun start() = Thread(task, "test-serve").apply { isDaemon = true }.start()

        fun send(vararg lines: String) = lines.forEach(feed::send)

        fun next(): JsonObject = out.message()

        /** Ends the input, then waits for the server. */
        fun end(): Ended {
            feed.end()
            return ended()
        }

        /** Waits for the server. */
        fun ended(): Ended = task.get(WAIT_SECONDS, TimeUnit.SECONDS)

        override fun close() = feed.end()
    }

    // A check that waits to be released, and counts its calls and its interrupts.
    private class Held : () -> Report {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val calls = AtomicInteger()

        override fun invoke(): Report {
            calls.incrementAndGet()
            started.countDown()
            return try {
                check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the check was not released" }
                OK
            } catch (ignored: InterruptedException) {
                interrupted.countDown()
                Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 1, error = "interrupted")
            }
        }
    }

    // A check that an interrupt does not end, as a read that does not return: it ends once
    // released. Counts its calls and its interrupts, and keeps its thread.
    private class Stuck : () -> Report {
        val release = CountDownLatch(1)
        val interrupted = CountDownLatch(1)
        val calls = AtomicInteger()

        @Volatile
        var thread: Thread? = null

        override fun invoke(): Report {
            thread = Thread.currentThread()
            calls.incrementAndGet()
            var released = false
            while (!released) {
                try {
                    released = release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    check(released) { "the check was not released" }
                } catch (ignored: InterruptedException) {
                    interrupted.countDown()
                }
            }
            return OK
        }
    }

    // An output that holds each write until [release], then passes it to [out].
    private class HeldOutput : OutputStream() {
        val out = Lines()
        val holding = CountDownLatch(1)
        val release = CountDownLatch(1)

        override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

        override fun write(b: ByteArray, off: Int, len: Int) {
            holding.countDown()
            check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the output was not released" }
            out.write(b, off, len)
        }
    }

    private fun CountDownLatch.awaitOrFail(message: String) = assertTrue(await(WAIT_SECONDS, TimeUnit.SECONDS), message)

    private fun joinOrFail(thread: Thread?, message: String) {
        val running = thread ?: fail(message)
        running.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        assertFalse(running.isAlive, message)
    }

    private fun JsonObject.result(): JsonObject = this["result"]?.jsonObject ?: fail("no result: $this")

    private fun JsonObject.text(): String = this["content"]!!.jsonArray.single().jsonObject["text"]!!.content()

    private fun JsonObject.errorCode(): Int = this["error"]!!.jsonObject["code"]!!.content().toInt()

    private fun JsonElement.content(): String = jsonPrimitive.content

    private fun lines(vararg lines: String): String = lines.joinToString("") { "$it\n" }

    private fun legacy(id: Int, method: String): String = """{"jsonrpc":"2.0","id":$id,"method":"$method"}"""

    private fun modern(id: Int, method: String): String =
        """{"jsonrpc":"2.0","id":$id,"method":"$method","params":{"_meta":$MODERN_META}}"""

    private fun legacyCall(id: Int): String =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"ipc_check","arguments":{}}}"""

    private fun modernCall(id: Int): String = modernCall("$id")

    private fun modernCall(id: String): String =
        """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":{"name":"ipc_check","_meta":$MODERN_META}}"""

    private fun cancel(requestId: String): String =
        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":$requestId,"reason":"x"}}"""

    private companion object {
        val INFO = ServerInfo("ipcdoctor", "IPC Doctor", "0.1.0")
        val WAIT_NANOS: Long = TimeUnit.SECONDS.toNanos(WAIT_SECONDS)
        val WAITS = Waits(WAIT_NANOS, WAIT_NANOS, WAIT_NANOS)
        val OK = Report(verdict = Verdict.OK, samples = 1, confirmAfter = 1)
        const val TEXT_OK = "OK: no deadlock in 1 sample\nBlocking waits: none"
        const val TEXT_OK_JSON = "OK: no deadlock in 1 sample\\nBlocking waits: none"
        const val VERSION = "io.modelcontextprotocol/protocolVersion"
        const val CAPABILITIES = "io.modelcontextprotocol/clientCapabilities"
        const val META_KEYS = """{"$VERSION":"%s"%s}"""
        const val MODERN_META = """{"$VERSION":"2026-07-28","$CAPABILITIES":{}}"""
        const val INIT = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25",""" +
            """"capabilities":{},"clientInfo":{"name":"t","version":"0"}}}"""
        const val INITIALIZED = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
    }
}
