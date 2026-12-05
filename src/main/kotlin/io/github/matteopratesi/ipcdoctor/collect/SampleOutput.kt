// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.pidin.RawSource

/**
 * The output of [RemoteScript], split back into the three `pidin` outputs. A marker is a whole
 * line with the nonce of the sample, in a fixed order; any other line that starts with the
 * nonce fails the sample. A line with another nonce is text of the section it is in.
 */
sealed interface SampleOutput {
    /** @property outside non-empty lines before the first marker, between sections or after the last. */
    data class Sections(val threads: RawSource, val channels: RawSource, val fds: RawSource, val outside: Int) :
        SampleOutput

    /** Not one marker line. */
    data object NoOutput : SampleOutput

    /** A line with the nonce that is not the marker expected there. */
    data object ProtocolError : SampleOutput

    companion object {
        const val TIMEOUT_STATUS = 124
        const val NOT_FOUND_STATUS = 127
        const val INCOMPLETE = "incomplete output from the target"

        /** Reads [text] line by line, a line end being `\n` or `\r\n`. Without [fds], an fds section is an error. */
        fun parse(text: String, nonce: String, fds: Boolean): SampleOutput = Splitter(text, "IPCD-$nonce", fds).result()
    }
}

/** One pass over the lines: the expected markers in order, and where each section starts and ends. */
private class Splitter(private val text: String, private val prefix: String, fds: Boolean) {
    private val sections = listOf(RemoteScript.THREADS, RemoteScript.CHANNELS) +
        if (fds) listOf(RemoteScript.FDS) else emptyList()

    // Markers in order: B and E of each section, then DONE. next is the index of the expected one.
    private val markers = sections.flatMap { listOf("$prefix B $it", "$prefix E $it ") } + "$prefix DONE"
    private var next = 0
    private var start = 0
    private val found = HashMap<String, RawSource>()
    private var outside = 0
    private var error = false

    fun result(): SampleOutput {
        var lineStart = 0
        while (!error && lineStart < text.length) {
            val end = text.indexOf('\n', lineStart).let { if (it < 0) text.length else it }
            line(lineStart, end)
            lineStart = end + 1
        }
        return when {
            error -> SampleOutput.ProtocolError
            next == 0 -> SampleOutput.NoOutput
            else -> SampleOutput.Sections(
                source(RemoteScript.THREADS),
                source(RemoteScript.CHANNELS),
                if (RemoteScript.FDS in sections) source(RemoteScript.FDS) else RawSource.Missing,
                outside,
            )
        }
    }

    // The line from [at] to [end], its line end excluded. Only marker lines are copied.
    private fun line(at: Int, end: Int) {
        // Between B and E; after DONE, next is past the last marker.
        val inside = next % 2 == 1 && next < markers.size
        when {
            text.startsWith(prefix, at) -> marker(at, text.substring(at, end).removeSuffix("\r"), end + 1)
            !inside && notEmpty(at, end) -> outside++
        }
    }

    private fun notEmpty(at: Int, end: Int): Boolean = end > at && !(end - at == 1 && text[at] == '\r')

    private fun marker(at: Int, line: String, after: Int) {
        val expected = markers.getOrNull(next)
        val section = sections.getOrNull(next / 2)
        when {
            expected == null -> error = true
            next % 2 == 0 || section == null -> if (line == expected) start = after else error = true
            else -> end(section, text.substring(start, at), status(line.removePrefix(expected), line, expected))
        }
        if (!error) next++
    }

    private fun end(section: String, raw: String, status: Int?) {
        if (status == null) {
            error = true
        } else {
            found[section] = when (status) {
                0 -> RawSource.Text(withoutEchoedLineEnd(raw))
                SampleOutput.TIMEOUT_STATUS -> RawSource.Timeout
                SampleOutput.NOT_FOUND_STATUS -> RawSource.Failed(
                    "timeout or pidin not found on the target (exit status ${SampleOutput.NOT_FOUND_STATUS})",
                )
                else -> RawSource.Failed("pidin exit status $status on the target")
            }
        }
    }

    // The exit status after "E <section> ": one to three digits, or null.
    private fun status(rest: String, line: String, expected: String): Int? =
        rest.takeIf { line.startsWith(expected) && it.length in 1..MAX_STATUS_DIGITS && it.all(Char::isAsciiDigit) }
            ?.toInt()

    // The remote script prints a line end before each E marker, so that a last line without one is not
    // joined to the marker. Taking it away leaves the output as pidin printed it.
    private fun withoutEchoedLineEnd(raw: String): String = raw.removeSuffix("\n").removeSuffix("\r")

    private fun source(section: String): RawSource = found[section] ?: RawSource.Failed(SampleOutput.INCOMPLETE)

    private companion object {
        const val MAX_STATUS_DIGITS = 3
    }
}

private fun Char.isAsciiDigit(): Boolean = this in '0'..'9'
