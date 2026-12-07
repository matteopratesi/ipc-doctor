// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.ThreadState

/** A process of the thread list: the name in its first line read, and its threads in the order read. */
data class ThreadsProcess(val pid: Int, val name: String, val threads: List<ThreadInfo>)

/**
 * The thread list.
 *
 * @property processes the processes with at least one thread read.
 * @property partialPids the pids of the lines left out after their pid was read.
 * @property pidLost a line was left out before its pid was read: it may be of any process.
 */
data class ThreadList(val processes: List<ThreadsProcess>, val partialPids: Set<Int>, val pidLost: Boolean = false)

/**
 * Reads `pidin -F "%a %b %N %h %J %B"`, with or without `-v`, with a Blocked column of any width,
 * such as `%60B`. The columns come from the header. A pid over 8 digits or a tid over 3 shifts the
 * columns after it.
 */
object ThreadsParser {
    private val HEADER = Regex("""\s*pid\s+tid\s+name\s+thread name\s+STATE\s+Blocked\s*""")
    private val START = Regex("""^ *(?<pid>\d+) +(?<tid>\d+) """)
    private val PID = Regex("""^ *(?<pid>\d+) """)
    private val STATE = Regex("""[A-Z0-9_?]+""")

    // The end of every MUTEX value of pidin -v: the count, " #0" in all the captures.
    private val MUTEX_COUNT = Regex(""" #\d+\z""")

    /** The states seen in `pidin` output. None is the start of another, so one that ends a line is whole. */
    internal val WHOLE_STATES = setOf(
        ThreadState.RECEIVE,
        ThreadState.SEND,
        ThreadState.REPLY,
        ThreadState.MUTEX,
        ThreadState.CONDVAR,
        ThreadState.SEM,
        ThreadState.JOIN,
        "INTR",
        "NANOSLEEP",
        "READY",
        "RUNNING",
        "SIGSUSPEND",
        "SIGWAITINFO",
        "???",
    )

    /** [verbose] is true for the output of `pidin -v`. */
    fun parse(text: String, source: String, verbose: Boolean = false): Parsed<ThreadList> {
        val warnings = Warnings(source)
        val body = PidinText.body(text, HEADER, warnings)
        val reader = body?.let { b ->
            Reader(Columns(b.header.text), warnings, verbose).also { r -> b.lines.forEach(r::read) }
        }
        val list = reader?.result() ?: ThreadList(emptyList(), emptySet())
        return PidinText.parsed(body, list, reader?.rows ?: 0, warnings)
    }

    private class Columns(header: String) {
        val pidEnd = header.indexOf("pid") + "pid".length
        val tidEnd = header.indexOf("tid") + "tid".length
        val name = header.indexOf("name")
        val threadName = header.indexOf("thread name")
        val state = header.indexOf("STATE")
        val blocked = header.indexOf("Blocked")
        val length = header.length

        // Without the spaces after Blocked the width of the column is not known.
        val padded = header.endsWith(' ')
    }

    private class Reader(private val columns: Columns, private val warnings: Warnings, private val verbose: Boolean) {
        private val processes = LinkedHashMap<Int, ProcessRows>()
        private val partialPids = LinkedHashSet<Int>()
        private var pidLost = false
        var rows = 0
            private set

        fun read(line: Line) {
            // Of a line too long to read, only the pid at its start.
            val long = line.text.length > PidinText.MAX_LINE_LENGTH
            val text = line.text.take(PidinText.MAX_LINE_LENGTH)
            val start = START.find(text)
            // Without a tid, the pid of a line left out is read alone.
            val pid = start?.int("pid") ?: pidAlone(text)
            val tid = start?.int("tid")
            when {
                long -> drop(line, pid, PidinText.TOO_LONG)
                start == null -> drop(line, pid, "not a thread line")
                pid == null || tid == null -> drop(line, pid, "pid or tid out of range")
                else -> fields(line, pid, tid, start.range.last - columns.tidEnd)
            }
        }

        fun result() = ThreadList(
            processes.map { (pid, process) -> ThreadsProcess(pid, process.name, process.threads.values.toList()) },
            partialPids,
            pidLost,
        )

        private fun fields(line: Line, pid: Int, tid: Int, shift: Int) {
            val from = columns.state + shift
            val field = slice(line.text, from, columns.blocked + shift)
            val state = PidinText.clean(field)
            // A state is whole when a space follows it. At the end of the line it may be cut.
            val ended = from + field.trimEnd(' ').length < line.text.length
            when {
                shift < 0 || !aligned(line.text, shift) || !STATE.matches(state) ->
                    drop(line, pid, "columns do not match the header")
                !ended && state !in WHOLE_STATES -> drop(line, pid, "state may be cut")
                processes[pid]?.threads?.containsKey(tid) == true -> drop(line, pid, "thread $pid/$tid already read")
                else -> add(line, pid, tid, state, shift)
            }
        }

        private fun add(line: Line, pid: Int, tid: Int, state: String, shift: Int) {
            val text = line.text
            val blocked = PidinText.clean(slice(text, columns.blocked + shift, text.length))
            // pidin pads every line to the header: a shorter one lost its end. With -v it writes a MUTEX
            // value whole, neither cut nor padded: the length of that line says nothing, and the value is
            // whole only when it ends with its count. A space after a SEND or REPLY value shows that pidin
            // did not cut it, also past the header, which stops at 155 characters; without one the value
            // may be cut. A last line without a line end may have lost its end, whatever its length.
            val unpadded = verbose && state == ThreadState.MUTEX
            val longer = columns.padded && text.length > columns.length + shift
            val short = if (unpadded) !MUTEX_COUNT.containsMatchIn(blocked) else !text.endsWith(' ') && !longer
            val sendOrReply = state == ThreadState.SEND || state == ThreadState.REPLY
            val cut = short || (longer && sendOrReply && !text.endsWith(' ')) || !line.terminated
            val parsed = BlockedParser.parse(state, PidinText.utf8(blocked), cut, verbose)
            // An empty value does not say which thread the warning is about: the row does.
            parsed.warning?.let { warnings.add(line, it, blocked.ifEmpty { text.trimEnd() }) }
            val name = field(text, columns.threadName + shift, columns.state + shift)
            val process = processes.getOrPut(pid) {
                ProcessRows(field(text, columns.name + shift, columns.threadName + shift))
            }
            process.threads[tid] = ThreadInfo(tid, name, state, PidinText.utf8(blocked), parsed.wait)
            rows++
        }

        // Digits under "pid" of the header, followed by a space: digits at the end of the line may be cut.
        private fun pidAlone(text: String): Int? {
            val match = PID.find(text)
            val digits = match?.groups?.get("pid")?.range
            return if (digits != null && PidinText.underHeader(digits, columns.pidEnd)) match.int("pid") else null
        }

        private fun drop(line: Line, pid: Int?, message: String) {
            warnings.drop(line, message)
            if (pid != null) partialPids += pid else pidLost = true
        }

        // No tab, and a space before each column that the line reaches.
        private fun aligned(text: String, shift: Int): Boolean =
            '\t' !in text && listOf(columns.threadName, columns.state, columns.blocked).all {
                val before = it + shift - 1
                before >= text.length || text[before] == ' '
            }

        private fun field(text: String, from: Int, to: Int): String =
            PidinText.utf8(PidinText.clean(slice(text, from, to)))

        private fun slice(text: String, from: Int, to: Int): String {
            val start = from.coerceIn(0, text.length)
            return text.substring(start, to.coerceIn(start, text.length))
        }
    }

    private class ProcessRows(val name: String) {
        val threads = LinkedHashMap<Int, ThreadInfo>()
    }
}
