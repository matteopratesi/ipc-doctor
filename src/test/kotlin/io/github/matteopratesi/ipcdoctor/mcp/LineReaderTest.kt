// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class LineReaderTest {
    @Test
    fun emptyInput() {
        val lines = LineReader(ByteArrayInputStream(ByteArray(0)), MAX)
        assertEquals(LineReader.Line.End, lines.next())
        assertEquals(LineReader.Line.End, lines.next())
    }

    @Test
    fun linesWithAndWithoutTheLastNewline() {
        assertEquals(listOf("a", "bc", END), read("a\nbc\n"))
        assertEquals(listOf("a", "bc", END), read("a\nbc"))
        assertEquals(listOf("", "", "x", "", END), read("\n\nx\n\n"))
        // A '\r' before the newline stays: it is a space for JSON.
        assertEquals(listOf("a\r", "\r", END), read("a\r\n\r\n"))
    }

    @Test
    fun lineAtTheLimitAndOneByteOver() {
        val limit = "x".repeat(MAX)
        assertEquals(listOf(limit, END), read("$limit\n"))
        assertEquals(listOf(limit, END), read(limit))
        assertEquals(listOf(TOO_LONG, "next", END), read("${limit}y\nnext\n"))
        assertEquals(listOf(TOO_LONG, END), read("${limit}y"))
    }

    @Test
    fun lineWithoutEndOverTheLimit() {
        assertEquals(listOf(TOO_LONG, END), read("z".repeat(MAX * 10)))
        assertEquals(listOf(TOO_LONG, "after", END), read("z".repeat(MAX * 10) + "\nafter"))
    }

    @Test
    fun oneByteAtATime() {
        val text = "ab\n" + "d".repeat(MAX + 1) + "\n\nc"
        assertEquals(listOf("ab", TOO_LONG, "", "c", END), read(text, oneByte = true))
        assertEquals(read(text), read(text, oneByte = true))
    }

    @Test
    fun bytesAsTheyAre() {
        val bytes = byteArrayOf(0, -1, 0x7f, 'a'.code.toByte(), '\r'.code.toByte())
        val lines = LineReader(ByteArrayInputStream(bytes + NEWLINE + bytes), MAX)
        repeat(2) { assertContentEquals(bytes, (lines.next() as LineReader.Line.Text).bytes) }
        assertEquals(LineReader.Line.End, lines.next())
    }

    @Test
    fun readFailure() {
        val failing = object : InputStream() {
            override fun read(): Int = throw IOException("input/output error")
        }
        assertFailsWith<IOException> { LineReader(failing, MAX).next() }
        // The lines read before the failure come first.
        val late = object : InputStream() {
            var sent = false

            override fun read(): Int = throw IOException("input/output error")

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent) throw IOException("input/output error")
                sent = true
                return "ok\nhalf".toByteArray().also { it.copyInto(b, off) }.size
            }
        }
        val lines = LineReader(late, MAX)
        assertEquals("ok", (lines.next() as LineReader.Line.Text).bytes.decodeToString())
        assertFailsWith<IOException> { lines.next() }
    }

    @Test
    fun sameLinesWhateverTheReads() {
        // Lengths around the chunk of 8192 bytes and the limit, which is above it here.
        val limit = 20_000
        val lengths = listOf(0, 1, 8191, 8192, 8193, 16_383, 16_384, 16_385, limit, limit + 1, 3, limit * 3, 0, 7)
        val text = lengths.withIndex().joinToString("") { (i, n) -> "${'a' + i % 26}".repeat(n) + "\n" }
        val expected = lengths.withIndex().map { (i, n) -> if (n > limit) TOO_LONG else "${'a' + i % 26}".repeat(n) }
        for (stream in listOf(ByteArrayInputStream(text.toByteArray()), OneByte(text.toByteArray()))) {
            val lines = LineReader(stream, limit)
            val got = mutableListOf<String>()
            do {
                val line = lines.next()
                if (line is LineReader.Line.Text) assertTrue(line.bytes.size <= limit)
                got += name(line)
            } while (line != LineReader.Line.End)
            assertEquals(expected + END, got)
        }
    }

    // The lines up to the end, which is the last element.
    private fun read(text: String, oneByte: Boolean = false): List<String> {
        val bytes = text.toByteArray()
        val lines = LineReader(if (oneByte) OneByte(bytes) else ByteArrayInputStream(bytes), MAX)
        val got = mutableListOf<String>()
        do {
            val line = lines.next()
            if (line is LineReader.Line.Text) assertTrue(line.bytes.size <= MAX)
            got += name(line)
        } while (line != LineReader.Line.End)
        return got
    }

    private fun name(line: LineReader.Line): String = when (line) {
        is LineReader.Line.Text -> line.bytes.decodeToString()
        LineReader.Line.TooLong -> TOO_LONG
        LineReader.Line.End -> END
    }

    // Gives at most one byte for each read.
    private class OneByte(bytes: ByteArray) : InputStream() {
        private val stream = ByteArrayInputStream(bytes)

        override fun read(): Int = stream.read()

        override fun read(b: ByteArray, off: Int, len: Int): Int = stream.read(b, off, minOf(len, 1))
    }

    private companion object {
        const val MAX = 16
        const val END = "<end>"
        const val TOO_LONG = "<too long>"
        const val NEWLINE = '\n'.code.toByte()
    }
}
