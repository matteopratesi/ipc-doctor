// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.Connection

/** A process of `pidin fds`: its path, if printed, and its file descriptors and connections. */
data class FdsProcess(val pid: Int, val path: String?, val connections: List<Connection>)

/**
 * Reads `pidin fds`: a line per process with pid and path, then a line per fd, starting with
 * a tab: fd, `s` for a side channel, server pid, and the rest. The server pid column moves
 * with the width of the pid, so fd lines are not read at fixed positions. The pid of a process
 * line ends under `pid` in the header, or starts the line when it is longer. A last line without
 * a line end may be cut: a pid or a chid that ends it is not read.
 */
object FdsParser {
    private val HEADER = Regex("""\s*pid\s+name\s*""")
    private val FD = Regex(
        """\t\s*(?<fd>\d+)(?<side>s?)\s+(?<pid>\d+)(?:\s(?<rest>.*))?""",
        RegexOption.DOT_MATCHES_ALL,
    )

    // The path starts after one space: an fd line indented with spaces has more.
    private val PROCESS = Regex(""" *(?<pid>\d+)(?: (?<path>[^ ].*)| *)""", RegexOption.DOT_MATCHES_ALL)
    private val CHANNEL = Regex("""<(?<name>.*)>:(?<chid>\d+)""", RegexOption.DOT_MATCHES_ALL)
    private val MOUNT = Regex("""MP\s+(?<offset>\d+)\s(?<target>.*)""", RegexOption.DOT_MATCHES_ALL)
    private val FILE = Regex("""(?<mode>[r-][w-])\s+(?<offset>\d+)\s(?<target>.*)""", RegexOption.DOT_MATCHES_ALL)

    fun parse(text: String, source: String): Parsed<List<FdsProcess>> {
        val warnings = Warnings(source)
        val body = PidinText.body(text, HEADER, warnings)
        val reader = body?.let { b -> Reader(b.header.text, warnings).also { r -> b.lines.forEach(r::read) } }
        return PidinText.parsed(body, reader?.result().orEmpty(), reader?.rows ?: 0, warnings)
    }

    /** [rest] is what follows the server pid: `<name>:chid`, `MP offset path`, `mode offset target`, or else. */
    internal fun connection(fd: ConnId, serverPid: Int, rest: String): Connection {
        val other = Connection(fd, serverPid, Connection.Kind.OTHER, raw = rest)
        val channel = CHANNEL.matchEntire(rest)?.takeIf { it.int("chid") != null }
        val mount = MOUNT.matchEntire(rest)?.takeIf { it.text("offset")?.toLongOrNull() != null }
        val file = FILE.matchEntire(rest)?.takeIf { it.text("offset")?.toLongOrNull() != null }
        return when {
            channel != null -> other.copy(
                kind = Connection.Kind.CHANNEL,
                serverName = channel.text("name"),
                chid = channel.int("chid"),
            )
            mount != null -> other.copy(
                kind = Connection.Kind.MOUNT,
                offset = mount.text("offset")?.toLongOrNull(),
                target = mount.text("target")?.let(PidinText::clean),
            )
            file != null -> fileOrOther(other, file)
            else -> other
        }
    }

    private fun fileOrOther(other: Connection, match: MatchResult): Connection {
        val target = match.text("target")?.let(PidinText::clean)
        return other.copy(
            kind = if (target?.startsWith('/') == true) Connection.Kind.FILE else Connection.Kind.OTHER,
            mode = match.text("mode"),
            offset = match.text("offset")?.toLongOrNull(),
            target = target,
        )
    }

    private class Reader(header: String, private val warnings: Warnings) {
        private val pidEnd = header.indexOf("pid") + "pid".length
        private val processes = LinkedHashMap<Int, ProcessRows>()

        // The process of the last process line; null after a line that could not be read.
        private var current: ProcessRows? = null
        var rows = 0
            private set

        fun read(line: Line) {
            val long = line.text.length > PidinText.MAX_LINE_LENGTH
            val indented = line.text.startsWith('\t')
            val fd = if (indented && !long) FD.matchEntire(line.text) else null
            val process = if (indented || long) null else PROCESS.matchEntire(line.text)
            when {
                long -> drop(line, PidinText.TOO_LONG)
                fd != null -> fd(line, fd)
                process != null -> process(line, process)
                else -> drop(line, if (indented) "not an fd line" else "not a process or fd line")
            }
        }

        fun result() = processes.map { (pid, process) ->
            FdsProcess(pid, process.path, process.connections.values.toList())
        }

        private fun process(line: Line, match: MatchResult) {
            val pid = match.int("pid")
            // A last line without a line end may be cut in the pid that ends it.
            val cut = !line.terminated && match.groups["pid"]?.range?.last == line.text.lastIndex
            when {
                pid == null -> drop(line, "pid out of range")
                !aligned(match) -> drop(line, "not a process or fd line")
                cut -> drop(line, "pid may be cut")
                else -> add(pid, match.text("path")?.let { PidinText.utf8(PidinText.clean(it)) })
            }
        }

        private fun add(pid: Int, path: String?) {
            val process = processes.getOrPut(pid) { ProcessRows() }
            if (process.path == null) process.path = path?.takeIf { it.isNotEmpty() }
            current = process
            rows++
        }

        // An fd line indented with spaces has its fd further right than the pid of the header.
        private fun aligned(match: MatchResult): Boolean =
            match.groups["pid"]?.range?.let { PidinText.underHeader(it, pidEnd) } == true

        private fun fd(line: Line, match: MatchResult) {
            val process = current
            val fd = match.int("fd")?.let { ConnId(it, match.text("side") == "s") }
            val serverPid = match.int("pid")
            val rest = PidinText.utf8(PidinText.clean(match.text("rest").orEmpty()))
            when {
                process == null -> drop(line, "fd line without a process line before it")
                fd == null || serverPid == null -> drop(line, "number out of range")
                rest.isEmpty() -> drop(line, "nothing after the server pid")
                fd in process.connections -> drop(line, "fd ${fd.id}${if (fd.side) "s" else ""} already read")
                else -> addConnection(line, process, connection(fd, serverPid, rest))
            }
        }

        // A chid ends its line: in a last line without a line end it may be cut.
        private fun addConnection(line: Line, process: ProcessRows, connection: Connection) {
            val cut = !line.terminated && connection.chid != null
            if (cut) warnings.add(line, "chid may be cut")
            process.connections[connection.fd] = if (cut) connection.copy(chid = null) else connection
            rows++
        }

        // A line that is not an fd line may be a process line of another process.
        private fun drop(line: Line, message: String) {
            warnings.drop(line, message)
            if (!line.text.startsWith('\t')) current = null
        }
    }

    private class ProcessRows {
        var path: String? = null
        val connections = LinkedHashMap<ConnId, Connection>()
    }
}
