// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.snapshotJson
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CliTest {
    @Test
    fun snapshotPrintsOneJsonDocument() {
        val result = ipcdoctor("snapshot", "--from", "$TESTDATA/msg-deadlock")
        assertEquals(Result(0, result.out, ""), result)
        val snapshot = snapshotJson.decodeFromString(Snapshot.serializer(), result.out)
        assertEquals(result.out, snapshotJson.encodeToString(Snapshot.serializer(), snapshot) + "\n")
        assertEquals(7, snapshot.processes.size)
    }

    @Test
    fun jsonKeys() {
        val json = Json.parseToJsonElement(ipcdoctor("snapshot", "--from", "$TESTDATA/msg-deadlock").out).jsonObject
        assertEquals(setOf("schema", "seq", "threadsVerbose", "sources", "warnings", "processes"), json.keys)
        assertEquals(setOf("threads", "channels", "fds"), json.field("sources").keys)
        val audio = json.getValue("processes").jsonArray.map { it.jsonObject }.single { it.number("pid") == 6508566 }
        assertEquals(
            setOf("pid", "name", "path", "seenIn", "partial", "threads", "channels", "connections"),
            audio.keys,
        )
        val thread = audio.first("threads")
        assertEquals(setOf("tid", "name", "state", "blockedRaw", "wait"), thread.keys)
        val wait = thread.field("wait")
        assertEquals(setOf("type", "kind", "pid", "name", "coid", "chid", "scoid"), wait.keys)
        assertEquals("process", wait.getValue("type").jsonPrimitive.content)
        assertEquals(setOf("id", "side"), wait.field("coid").keys)
        assertEquals(
            setOf("chid", "flags", "pulseQ", "sendQ", "receiveQ", "replyQ", "type"),
            audio.first("channels").keys,
        )
        val connection = audio.getValue("connections").jsonArray.map { it.jsonObject }
            .single { it.number("serverPid") == 6524951 }
        assertEquals(setOf("fd", "serverPid", "kind", "serverName", "chid", "raw"), connection.keys)
    }

    @Test
    fun noArgumentsIsAUsageError() {
        val result = ipcdoctor()
        assertEquals(2, result.status)
        assertEquals("", result.out)
        assertTrue(result.err.startsWith("Usage: ipcdoctor "), result.err)
    }

    @Test
    fun help() {
        for (args in listOf(listOf("--help"), listOf("snapshot", "--help"), listOf("-h"))) {
            val result = ipcdoctor(args)
            assertEquals(0, result.status, "$args")
            assertTrue(result.out.startsWith("Usage: ipcdoctor"), "$args")
            assertEquals("", result.err, "$args")
        }
    }

    @Test
    fun usageErrors() {
        val cases = listOf(
            listOf("snapshot"),
            listOf("snapshot", "--from", "$TESTDATA/msg-deadlock", "--bogus"),
            listOf("snapshot", "--from", ""),
            listOf("snapshot", "--from"),
            listOf("bogus"),
        )
        for (args in cases) {
            val result = ipcdoctor(args)
            assertEquals(2, result.status, "$args")
            assertEquals("", result.out, "$args")
            assertTrue("Error: " in result.err, "$args: ${result.err}")
        }
    }

    @Test
    fun directoriesThatCannotBeRead(@TempDir dir: Path) {
        Files.writeString(dir.resolve("channels.txt"), Files.readString(Path.of(TESTDATA, "ok-idle/channels.txt")))
        val cases = listOf(
            "/nonexistent/x" to "no such directory",
            "$TESTDATA/README.md" to "not a directory",
            "$dir" to "no threads.txt or threads-v.txt",
        )
        for ((path, reason) in cases) {
            assertEquals(Result(2, "", "ipcdoctor: $path: $reason\n"), ipcdoctor("snapshot", "--from", path))
        }
    }

    @Test
    fun brokenLineIsAWarning(@TempDir dir: Path) {
        for (file in listOf("threads.txt", "channels.txt", "fds.txt")) {
            Files.copy(Path.of(TESTDATA, "msg-deadlock", file), dir.resolve(file))
        }
        val threads = dir.resolve("threads.txt")
        val lines = Files.readAllLines(threads, Charsets.ISO_8859_1).size
        Files.writeString(threads, "garbage\n", StandardOpenOption.APPEND)
        val result = ipcdoctor("snapshot", "--from", "$dir")
        val warning = "threads.txt:${lines + 1}: not a thread line: 'garbage'"
        assertEquals(0, result.status)
        assertEquals("ipcdoctor: warning: $warning\n", result.err)
        assertEquals(listOf(warning), snapshotJson.decodeFromString(Snapshot.serializer(), result.out).warnings)
    }

    @Test
    fun stdoutThatFailsIsAnError() {
        val err = ByteArrayOutputStream()
        val args = arrayOf("snapshot", "--from", "$TESTDATA/msg-deadlock")
        val status = PrintStream(Failing(), true, Charsets.UTF_8).use { out ->
            PrintStream(err, true, Charsets.UTF_8).use { run(args, out, it) }
        }
        assertEquals(2, status)
        assertEquals("ipcdoctor: cannot write to standard output\n", err.toString(Charsets.UTF_8))
    }

    @Test
    fun sameOutputEveryTime() {
        val first = ipcdoctor("snapshot", "--from", "$TESTDATA/mixed-deadlock")
        assertEquals(first, ipcdoctor("snapshot", "--from", "$TESTDATA/mixed-deadlock"))
    }

    private fun ipcdoctor(vararg args: String): Result = ipcdoctor(args.toList())

    private fun ipcdoctor(args: List<String>): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args.toTypedArray(), o, e) }
        }
        return Result(status, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    private fun JsonObject.field(name: String): JsonObject = getValue(name).jsonObject

    private fun JsonObject.first(name: String): JsonObject = getValue(name).jsonArray.first().jsonObject

    private fun JsonObject.number(name: String): Int? = this[name]?.jsonPrimitive?.int

    private data class Result(val status: Int, val out: String, val err: String)

    private class Failing : OutputStream() {
        override fun write(b: Int): Unit = throw IOException("no space left on device")
    }

    private companion object {
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
    }
}
