// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ChannelInfo

/** A process of `pidin channels`: its path, if printed, and its channels. */
data class ChannelsProcess(val pid: Int, val path: String?, val channels: List<ChannelInfo>)

/**
 * Reads `pidin channels`: a line per thread with pid, tid and path, and under it, indented,
 * the channels of the process. chid and flags are hexadecimal.
 */
object ChannelsParser {
    private const val HEX = 16
    private val QUEUES = listOf("pulse", "send", "receive", "reply")
    private val HEADER = Regex("""\s*pid\s+tid\s+name\s*""")
    private val THREAD = Regex(""" *(?<pid>\d+) +(?<tid>\d+)(?: (?<path>.*))?""", RegexOption.DOT_MATCHES_ALL)
    private val CHANNEL = Regex(
        """[ \t]+(?<chid>[0-9a-fA-F]{1,8}):\s+flags\s+(?<flags>[0-9a-fA-F]{1,8})\s+PulseQ\s+(?<pulse>\d+)""" +
            """\s+SendQ\s+(?<send>\d+)\s+ReceiveQ\s+(?<receive>\d+)\s+ReplyQ\s+(?<reply>\d+)\s+Type\s+(?<type>.*)""",
        RegexOption.DOT_MATCHES_ALL,
    )

    fun parse(text: String, source: String): Parsed<List<ChannelsProcess>> {
        val warnings = Warnings(source)
        val body = PidinText.body(text, HEADER, warnings)
        val reader = body?.let { b -> Reader(warnings).also { r -> b.lines.forEach(r::read) } }
        return PidinText.parsed(body, reader?.result().orEmpty(), reader?.rows ?: 0, warnings)
    }

    private class Reader(private val warnings: Warnings) {
        private val processes = LinkedHashMap<Int, ProcessRows>()

        // The process of the last thread line; null after a line that could not be read.
        private var current: ProcessRows? = null
        var rows = 0
            private set

        fun read(line: Line) {
            val long = line.text.length > PidinText.MAX_LINE_LENGTH
            val thread = if (long) null else THREAD.matchEntire(line.text)
            val channel = if (long || thread != null) null else CHANNEL.matchEntire(line.text)
            when {
                long -> drop(line, PidinText.TOO_LONG)
                thread != null -> thread(line, thread)
                channel != null -> channel(line, channel)
                else -> drop(line, "not a thread or channel line")
            }
        }

        fun result() = processes.map { (pid, process) ->
            ChannelsProcess(pid, process.path, process.channels.values.toList())
        }

        private fun thread(line: Line, match: MatchResult) {
            val pid = match.int("pid")
            if (pid == null || match.int("tid") == null) {
                drop(line, "pid or tid out of range")
            } else {
                val path = match.text("path")?.let { PidinText.utf8(PidinText.clean(it)) }?.takeIf { it.isNotEmpty() }
                val process = processes.getOrPut(pid) { ProcessRows() }
                if (process.path == null) process.path = path
                current = process
                rows++
            }
        }

        private fun channel(line: Line, match: MatchResult) {
            val process = current
            val channel = channelOf(match)
            when {
                process == null -> drop(line, "channel line without a thread line before it")
                channel == null -> warnings.drop(line, "number out of range")
                channel.chid in process.channels -> warnings.drop(line, "chid ${channel.chid} already read")
                else -> {
                    process.channels[channel.chid] = channel
                    rows++
                }
            }
        }

        private fun channelOf(match: MatchResult): ChannelInfo? {
            val chid = match.text("chid")?.toIntOrNull(HEX)
            val flags = match.text("flags")?.toLongOrNull(HEX)
            val queues = QUEUES.mapNotNull { match.int(it) }
            val type = PidinText.utf8(PidinText.clean(match.text("type").orEmpty()))
            return if (chid == null || flags == null || queues.size != QUEUES.size) {
                null
            } else {
                val (pulse, send, receive) = queues
                ChannelInfo(chid, flags, pulse, send, receive, queues.last(), type)
            }
        }

        // A line that is not a channel may be a thread line of another process.
        private fun drop(line: Line, message: String) {
            warnings.drop(line, message)
            if (!line.text.startsWith('\t')) current = null
        }
    }

    private class ProcessRows {
        var path: String? = null
        val channels = LinkedHashMap<Int, ChannelInfo>()
    }
}
