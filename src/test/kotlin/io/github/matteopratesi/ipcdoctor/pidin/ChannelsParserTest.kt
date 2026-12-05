// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ChannelInfo
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ChannelsParserTest {
    @Test
    fun realForms() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    thread(1, 1, "/proc/boot/procnto-smp-instr"),
                    channel("00000001", "0000000a", "0 0 11 1"),
                    thread(1, 2, "/proc/boot/procnto-smp-instr"),
                    thread(163853, 1, "system/bin/io-sock"),
                    channel("00000001", "0000000b", "0 0 3 0"),
                    channel("0000000a", "00001101", "0 0 1 0"),
                    thread(163853, 2, "system/bin/io-sock"),
                    thread(6508566, 1, "tmp/ipcd/audio-srv"),
                    channel("00000001", "0000004a", "0 1 0 1"),
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(emptyList(), parsed.warnings)
        assertEquals(9, parsed.rows)
        assertEquals(
            listOf(
                ChannelsProcess(1, "/proc/boot/procnto-smp-instr", listOf(ChannelInfo(1, 10, 0, 0, 11, 1, "-"))),
                ChannelsProcess(
                    163853,
                    "system/bin/io-sock",
                    listOf(ChannelInfo(1, 11, 0, 0, 3, 0, "-"), ChannelInfo(10, 0x1101, 0, 0, 1, 0, "-")),
                ),
                ChannelsProcess(6508566, "tmp/ipcd/audio-srv", listOf(ChannelInfo(1, 0x4a, 0, 1, 0, 1, "-"))),
            ),
            parsed.value,
        )
    }

    @Test
    fun channelBelongsToTheProcessNotTheThread() {
        val parsed = parse(
            text(listOf(HEADER, thread(5, 1, "bin/a"), thread(5, 2, "bin/a"), channel("00000002", "0000004a"))),
        )
        assertEquals(listOf(2), parsed.value.single().channels.map { it.chid })
    }

    @Test
    fun linesNotUnderstoodAreLeftOut() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    channel("00000001", "0000004a"),
                    thread(5, 1, "bin/a"),
                    channel("ffffffff", "0000004a"),
                    channel("00000001", "0000004a"),
                    channel("00000001", "00000003"),
                    "\t\t00000002: flags 0000004a PulseQ 0",
                    thread(99999999999, 1, "bin/b"),
                ),
            ),
        )
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf(ChannelInfo(1, 0x4a, 0, 0, 1, 0, "-")), parsed.value.single().channels)
        assertEquals(
            listOf(
                "channels.txt:2: channel line without a thread line before it",
                "channels.txt:4: number out of range",
                "channels.txt:6: chid 1 already read",
                "channels.txt:7: not a thread or channel line",
                "channels.txt:8: pid or tid out of range",
            ),
            parsed.warnings.map { it.substringBefore(": '") },
        )
    }

    @Test
    fun lineNotUnderstoodEndsTheProcess() {
        val parsed = parse(
            text(listOf(HEADER, thread(5, 1, "bin/a"), "  garbage", channel("00000001", "0000004a"))),
        )
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(emptyList(), parsed.value.single().channels)
        assertTrue(parsed.warnings.last().startsWith("channels.txt:4: channel line without a thread line before it"))
    }

    @Test
    fun longLineEndsTheProcess() {
        val long = thread(6, 1, "bin/" + "x".repeat(PidinText.MAX_LINE_LENGTH))
        val parsed = parse(text(listOf(HEADER, thread(5, 1, "bin/a"), long, channel("00000001", "0000004a"))))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf(ChannelsProcess(5, "bin/a", emptyList())), parsed.value)
        assertEquals(
            listOf(
                "channels.txt:3: line longer than 4096 characters",
                "channels.txt:4: channel line without a thread line before it",
            ),
            parsed.warnings.map { it.substringBefore(": '") },
        )
    }

    @Test
    fun typeWithWordsAndIndentWithSpaces() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    thread(5, 1, "bin/a"),
                    channel("00000001", "0000004a", type = "two words   "),
                    "    00000002:  flags 0000004a  PulseQ 0 SendQ 0 ReceiveQ 1 ReplyQ 0 Type -",
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(listOf("two words", "-"), parsed.value.single().channels.map { it.type })
    }

    @Test
    fun emptyPath() {
        val parsed = parse(text(listOf(HEADER, "       5   1", "       6   1    ", channel("00000001", "0000004a"))))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(
            listOf(ChannelsProcess(5, null, emptyList()), ChannelsProcess(6, null, listOf(CHANNEL))),
            parsed.value,
        )
    }

    @Test
    fun crlfReadsLikeLf() {
        val lf = text(listOf(HEADER, thread(5, 1, "bin/a"), channel("00000001", "0000004a")))
        assertEquals(parse(lf), parse(lf.replace("\n", "\r\n")))
        assertEquals(listOf(ChannelsProcess(5, "bin/a", listOf(CHANNEL))), parse(lf).value)
    }

    @Test
    fun lastLineCutAnywhereGivesNoIncompleteNumber() {
        // More text follows each number that is read: a cut line gives none that is incomplete.
        val lines = listOf(
            HEADER,
            thread(163853, 12, "system/bin/io-sock"),
            channel("0000000a", "00001101", "10 11 12 13"),
        )
        val whole = parse(text(lines)).value.single()
        for (last in 1 until lines.size) {
            for (end in 0..lines[last].length) {
                val cut = text(lines.take(last)) + lines[last].take(end)
                for (process in parse(cut).value) {
                    assertEquals(whole.pid, process.pid, cut)
                    assertTrue(process.channels.all { it.copy(type = "-") == whole.channels.single() }, cut)
                }
            }
        }
    }

    @Test
    fun headerMissingOrAlone() {
        val missing = parse(text(listOf(thread(5, 1, "bin/a"))))
        assertEquals(SourceStatus.ERROR, missing.status)
        assertTrue(missing.warnings.single().startsWith("channels.txt:1: unexpected header: "))
        val alone = parse(text(listOf(HEADER)))
        assertEquals(SourceStatus.ERROR, alone.status)
        assertEquals(listOf("channels.txt: no data rows"), alone.warnings)
    }

    private fun parse(text: String) = ChannelsParser.parse(text, "channels.txt")

    private companion object {
        val HEADER = "     pid tid name".padEnd(82)
        val CHANNEL = ChannelInfo(1, 0x4a, 0, 0, 1, 0, "-")
        val QUEUES = listOf("PulseQ", "SendQ", "ReceiveQ", "ReplyQ")

        fun thread(pid: Long, tid: Int, path: String): String =
            "${pid.toString().padStart(8)} ${tid.toString().padStart(3)} ${path.padEnd(29)}"

        // [queues]: PulseQ, SendQ, ReceiveQ and ReplyQ.
        fun channel(chid: String, flags: String, queues: String = "0 0 1 0", type: String = "-"): String {
            val fields = QUEUES.zip(queues.split(' ')).joinToString(" ") { (name, value) -> "$name $value" }
            return "\t\t$chid: flags $flags $fields Type $type"
        }

        fun text(lines: List<String>): String = lines.joinToString("\n", postfix = "\n")
    }
}
