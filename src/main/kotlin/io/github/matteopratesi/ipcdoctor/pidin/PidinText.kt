// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.SourceStatus

/**
 * A line of `pidin` output: its number from 1 and its text without the line end, one char per byte.
 *
 * @property terminated false for a last line without a line end: the output may have been cut in it.
 */
data class Line(val number: Int, val text: String, val terminated: Boolean = true)

/**
 * What a parser read from one source.
 *
 * @property rows lines read as data, the header not included.
 */
data class Parsed<T>(val status: SourceStatus, val value: T, val warnings: List<String>, val rows: Int = 0)

/** The header and the data lines of one `pidin` output. [lines] is read once, a line at a time. */
class PidinBody(val header: Line, val lines: Sequence<Line>)

/**
 * The first [PidinText.MAX_WARNINGS] warnings added, then [more] with the number of the others.
 * Only the warnings shown are built and kept.
 */
internal class CappedWarnings(private val more: (Int) -> String) {
    private val shown = mutableListOf<String>()
    private var hidden = 0

    /** The number of warnings kept: at most [PidinText.MAX_WARNINGS]. */
    val kept: Int get() = shown.size

    fun add(warning: () -> String) {
        if (shown.size < PidinText.MAX_WARNINGS) shown += warning() else hidden++
    }

    fun toList(): List<String> = if (hidden > 0) shown + more(hidden) else shown.toList()
}

/** Warnings of one source: at most [PidinText.MAX_WARNINGS] about lines, then a count. */
class Warnings(private val source: String) {
    private val lines = CappedWarnings { "$source: $it more warnings not shown" }
    private val notes = mutableListOf<String>()

    /** The number of lines left out. */
    var dropped: Int = 0
        private set

    /** A warning about [line]. [excerpt] is the text to quote, the whole line by default. */
    fun add(line: Line, message: String, excerpt: String = line.text) {
        lines.add { "$source:${line.number}: $message: '${PidinText.excerpt(excerpt)}'" }
    }

    /** A warning about [line], which is left out. */
    fun drop(line: Line, message: String) {
        dropped++
        add(line, message)
    }

    /** A warning about the whole source. It is never hidden. */
    fun note(message: String) {
        notes += "$source: $message"
    }

    fun toList(): List<String> = lines.toList() + notes
}

/**
 * Text handling shared by the parsers. The text comes decoded as ISO-8859-1, one char per
 * byte, so that columns stay aligned whatever the bytes are.
 */
object PidinText {
    const val MAX_LINE_LENGTH = 4096
    const val TOO_LONG = "line longer than $MAX_LINE_LENGTH characters"
    const val MAX_WARNINGS = 20
    const val MAX_EXCERPT = 80
    private val PRINTABLE = ' '..'~'
    private val CONTROLS = '\u007f'..'\u009f'
    private const val REPLACEMENT = '\ufffd'

    /**
     * Lines of [text], split on '\n', each without one '\r' at its end. The last line is not
     * [Line.terminated] when [text] is not empty and does not end with '\n'.
     */
    fun lines(text: String): Sequence<Line> = sequence {
        var number = 1
        var start = 0
        var end = text.indexOf('\n')
        while (end >= 0) {
            yield(Line(number++, text.substring(start, end).removeSuffix("\r")))
            start = end + 1
            end = text.indexOf('\n', start)
        }
        yield(Line(number, text.substring(start).removeSuffix("\r"), terminated = start == text.length))
    }

    /**
     * The header, which is the first line that is not blank and must match [header], and the
     * data lines after it. Blank lines and copies of the header are skipped. Lines longer than
     * [MAX_LINE_LENGTH] go to the parser, which leaves them out with the warning [TOO_LONG] and
     * reads at most their first [MAX_LINE_LENGTH] chars. Null, with a warning, if there is no
     * header. The lines are not kept: memory does not grow with their number.
     */
    fun body(text: String, header: Regex, warnings: Warnings): PidinBody? {
        val lines = lines(text).filterNot { blank(it.text) }.iterator()
        val first = if (lines.hasNext()) lines.next() else null
        val found = first?.takeIf { it.text.length <= MAX_LINE_LENGTH && header.matches(it.text) }
        if (first == null) {
            warnings.note("empty")
        } else if (found == null) {
            warnings.add(first, "unexpected header")
        }
        return found?.let { h ->
            // Trimmed once, not for each line: a header can be as long as a line.
            val trimmed = h.text.trimEnd(' ')
            PidinBody(h, lines.asSequence().filterNot { copy(it, trimmed) })
        }
    }

    /**
     * The result of a parser. [rows] is the number of data lines read: none is an error, as is
     * a missing header. A line left out makes the source partial.
     */
    fun <T> parsed(body: PidinBody?, value: T, rows: Int, warnings: Warnings): Parsed<T> {
        if (body != null && rows == 0) warnings.note(noRows(warnings.dropped))
        val status = when {
            body == null || rows == 0 -> SourceStatus.ERROR
            warnings.dropped > 0 -> SourceStatus.PARTIAL
            else -> SourceStatus.OK
        }
        return Parsed(status, value, warnings.toList(), rows)
    }

    /**
     * True if the [digits] of a number right-aligned under a header ending at [end] are where they
     * should be: they end at [end], or start the line and go past it when the number is longer.
     */
    fun underHeader(digits: IntRange, end: Int): Boolean =
        digits.last + 1 == end || (digits.first == 0 && digits.last >= end)

    /** [field] without spaces around it. Not [String.trim]: that drops byte 0xA0, part of some UTF-8 chars. */
    fun clean(field: String): String = field.trim(' ')

    /**
     * [field], one char per byte, decoded as UTF-8. Bytes that are not UTF-8, DEL and the C1 controls
     * become U+FFFD: the JSON encoder escapes only the chars under U+0020, and a terminal that reads C1
     * controls in UTF-8 would run them.
     */
    fun utf8(field: String): String {
        val decoded = String(field.toByteArray(Charsets.ISO_8859_1), Charsets.UTF_8)
        return if (decoded.none { it in CONTROLS }) decoded else replaced(decoded)
    }

    private fun replaced(text: String): String = buildString(text.length) {
        for (c in text) append(if (c in CONTROLS) REPLACEMENT else c)
    }

    /** At most [MAX_EXCERPT] chars of [text], each outside 0x20-0x7E shown as '?'. */
    fun excerpt(text: String): String = printable(text.take(MAX_EXCERPT))

    /** [text] with each char outside 0x20-0x7E shown as '?'; [text] itself when it has none. */
    fun printable(text: String): String = if (text.all { it in PRINTABLE }) text else masked(text)

    private fun masked(text: String): String = buildString(text.length) {
        for (c in text) append(if (c in PRINTABLE) c else '?')
    }

    private fun blank(text: String): Boolean = text.all { it == ' ' }

    // No data line was read: there was none, or each was left out.
    private fun noRows(dropped: Int): String = when (dropped) {
        0 -> "no data rows"
        1 -> "the only data row discarded"
        else -> "all $dropped data rows discarded"
    }

    private fun copy(line: Line, trimmedHeader: String): Boolean =
        line.text.length <= MAX_LINE_LENGTH && line.text.trimEnd(' ') == trimmedHeader
}

/** The named group [name] as an Int; null if the group did not match or the number does not fit. */
internal fun MatchResult.int(name: String): Int? = groups[name]?.value?.toIntOrNull()

/** The named group [name]; null if it did not match. */
internal fun MatchResult.text(name: String): String? = groups[name]?.value
