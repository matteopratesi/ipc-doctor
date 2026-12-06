// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import java.io.InputStream

/**
 * Lines of [input] that end with '\n', each of at most [maxBytes] bytes without the newline. The
 * last line counts without a newline. A longer line is [Line.TooLong] as soon as it goes over
 * the limit, and the rest of it is read up to its newline and dropped: no more than [maxBytes]
 * bytes of a line are ever held. Not thread-safe.
 */
internal class LineReader(private val input: InputStream, private val maxBytes: Int) {
    sealed interface Line {
        /** A line without its newline. A '\r' before the newline stays. */
        class Text(val bytes: ByteArray) : Line

        data object TooLong : Line

        /** The end of the input: every later call gives it again. */
        data object End : Line
    }

    private val chunk = ByteArray(CHUNK)

    // The bytes of chunk not read yet.
    private var start = 0
    private var end = 0
    private var ended = false

    private var line: ByteArray
    private var length = 0

    // In the rest of a line that went over the limit.
    private var dropping = false

    init {
        require(maxBytes > 0) { "maxBytes must be at least 1" }
        line = ByteArray(minOf(INITIAL, maxBytes))
    }

    /** The next line. Throws the IOException of a failed read. */
    fun next(): Line {
        while (true) {
            if (start == end && !fill()) return if (length > 0) text() else Line.End
            val newline = newline()
            val stop = if (newline < 0) end else newline
            val tooLong = !dropping && length + (stop - start) > maxBytes
            if (!dropping && !tooLong) append(stop - start)
            start = if (newline < 0) end else newline + 1
            when {
                tooLong -> {
                    length = 0
                    dropping = newline < 0
                    return Line.TooLong
                }
                newline >= 0 && dropping -> dropping = false
                newline >= 0 -> return text()
            }
        }
    }

    // False at the end of the input.
    private fun fill(): Boolean {
        if (ended) return false
        val count = input.read(chunk)
        if (count < 0) {
            ended = true
            return false
        }
        start = 0
        end = count
        return true
    }

    // The index of the first '\n' in the bytes not read yet, or -1.
    private fun newline(): Int {
        for (i in start until end) if (chunk[i] == NEWLINE) return i
        return -1
    }

    // Adds count bytes from start to the line, which stays within maxBytes.
    private fun append(count: Int) {
        if (length + count > line.size) line = line.copyOf(minOf(maxBytes, maxOf(line.size * 2, length + count)))
        chunk.copyInto(line, length, start, start + count)
        length += count
    }

    private fun text(): Line {
        val bytes = line.copyOf(length)
        length = 0
        return Line.Text(bytes)
    }

    private companion object {
        const val CHUNK = 8192
        const val INITIAL = 1024
        const val NEWLINE = '\n'.code.toByte()
    }
}
