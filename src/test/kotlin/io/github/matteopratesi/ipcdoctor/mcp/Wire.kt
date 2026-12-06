// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.fail

/** The longest wait of a test, in seconds: a wait that runs out fails the test. */
internal const val WAIT_SECONDS = 60L

/**
 * Runs [block] on a daemon thread and returns its result. A wait longer than [WAIT_SECONDS] fails
 * the test, and the thread is left: the JVM does not wait for it.
 */
internal fun <T> bounded(block: () -> T): T {
    val task = FutureTask(block)
    Thread(task, "test-bounded").apply { isDaemon = true }.start()
    return task.get(WAIT_SECONDS, TimeUnit.SECONDS)
}

/** An input that the test feeds a line at a time. A read waits for the next line or for [end]. */
internal class Feed : InputStream() {
    private val chunks = LinkedBlockingQueue<ByteArray>()
    private var chunk = ByteArray(0)
    private var position = 0
    private var ended = false

    /** Counted down when a read returns the end of the input. */
    val endRead = CountDownLatch(1)

    /** The thread that read the end of the input, once [endRead] is counted down. */
    @Volatile
    var reader: Thread? = null
        private set

    fun send(line: String) = chunks.put("$line\n".toByteArray())

    fun end() = chunks.put(END)

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and BYTE
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        while (!ended && position == chunk.size) {
            val next = chunks.take()
            if (next === END) {
                ended = true
            } else {
                chunk = next
                position = 0
            }
        }
        if (ended) {
            reader = Thread.currentThread()
            endRead.countDown()
            return -1
        }
        val count = minOf(len, chunk.size - position)
        chunk.copyInto(b, off, position, position + count)
        position += count
        return count
    }

    private companion object {
        val END = ByteArray(0)
        const val BYTE = 0xff
    }
}

/**
 * The output of a server. Each write is checked to be a whole message: a single line, with its
 * newline at the end. [next] waits for the next line.
 */
internal class Lines : OutputStream() {
    private val lines = LinkedBlockingQueue<String>()
    private val bytes = ByteArrayOutputStream()
    private val broken = mutableListOf<String>()

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    @Synchronized
    override fun write(b: ByteArray, off: Int, len: Int) {
        bytes.write(b, off, len)
        val text = String(b, off, len, Charsets.ISO_8859_1)
        if (!text.endsWith("\n") || text.count { it == '\n' } != 1) broken += text
        for (line in text.removeSuffix("\n").split('\n')) lines.put(line)
    }

    /** The next line, without its newline. */
    fun next(): String = lines.poll(WAIT_SECONDS, TimeUnit.SECONDS) ?: fail("no line from the server")

    /** The next line, as a message. */
    fun message(): JsonObject = parseMessage(next())

    /** Every message written, checked with [assertWire]. Once the server has returned. */
    @Synchronized
    fun messages(): List<JsonObject> {
        assertEquals(emptyList(), broken, "writes that are not a whole line")
        return assertWire(bytes.toByteArray())
    }
}

/** An output that takes no byte until [release] is counted down. */
internal class Stalled : OutputStream() {
    val release = CountDownLatch(1)

    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
        check(release.await(WAIT_SECONDS, TimeUnit.SECONDS)) { "the output was not released" }
    }
}

/**
 * Checks that [output] is lines of printable ASCII, each ending with '\n' and each a JSON object
 * with "jsonrpc":"2.0". Returns them.
 */
internal fun assertWire(output: ByteArray): List<JsonObject> {
    if (output.isEmpty()) return emptyList()
    assertEquals('\n'.code.toByte(), output.last(), "the output does not end with a newline")
    val other = output.indexOfFirst { it != '\n'.code.toByte() && it !in 0x20..0x7e }
    assertEquals(-1, other, "a byte out of printable ASCII")
    return output.decodeToString().removeSuffix("\n").split('\n').map { line ->
        val message = parseMessage(line)
        assertEquals(JsonPrimitive("2.0"), message["jsonrpc"], line)
        message
    }
}

internal fun parseMessage(line: String): JsonObject = Json.parseToJsonElement(line) as? JsonObject ?: fail(line)
