// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.Connection
import io.github.matteopratesi.ipcdoctor.model.Connection.Kind.CHANNEL
import io.github.matteopratesi.ipcdoctor.model.Connection.Kind.FILE
import io.github.matteopratesi.ipcdoctor.model.Connection.Kind.MOUNT
import io.github.matteopratesi.ipcdoctor.model.Connection.Kind.OTHER
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class FdsParserTest {
    @Test
    fun channelsAndMounts() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    "  163853 system/bin/io-sock           ",
                    "\t   0s      1 <procnto>:1",
                    "\t   4       1 <procnto>:1",
                    "\t  10s      1 MP        0 /dev/hd0t178",
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(
            FdsProcess(
                163853,
                "system/bin/io-sock",
                listOf(
                    Connection(ConnId(0, true), 1, CHANNEL, serverName = "procnto", chid = 1, raw = "<procnto>:1"),
                    Connection(ConnId(4, false), 1, CHANNEL, serverName = "procnto", chid = 1, raw = "<procnto>:1"),
                    Connection(
                        ConnId(10, true),
                        1,
                        MOUNT,
                        offset = 0,
                        target = "/dev/hd0t178",
                        raw = "MP        0 /dev/hd0t178",
                    ),
                ),
            ),
            parsed.value.single(),
        )
    }

    @Test
    fun filesAndOtherText() {
        val forms = listOf(
            "r-        0 /system/bin/io-sock" to Expected(FILE, "r-", 0, "/system/bin/io-sock"),
            "-w    11276 /data/var/tmp/ipcd/capture-fds.txt" to
                Expected(FILE, "-w", 11276, "/data/var/tmp/ipcd/capture-fds.txt"),
            "rw      128 /data/my file.txt" to Expected(FILE, "rw", 128, "/data/my file.txt"),
            "rw        0 UDS SEQ   " to Expected(OTHER, "rw", 0, "UDS SEQ"),
            "rw        0 UDS STREAM /tmp/sock" to Expected(OTHER, "rw", 0, "UDS STREAM /tmp/sock"),
            "rw        0 I4TCP  *.22                 *.*                  LISTEN" to
                Expected(OTHER, "rw", 0, "I4TCP  *.22                 *.*                  LISTEN"),
            "rw        0 I6TCP  *.22    *.*    LISTEN" to Expected(OTHER, "rw", 0, "I6TCP  *.22    *.*    LISTEN"),
            "rw        0 I4UDP  *.68                 *.*                  " to
                Expected(OTHER, "rw", 0, "I4UDP  *.68                 *.*"),
            "rw        0 I6UDP  *.*      *.*      " to Expected(OTHER, "rw", 0, "I6UDP  *.*      *.*"),
            "rw        0 I4RAW  *.*                  *.*                  " to
                Expected(OTHER, "rw", 0, "I4RAW  *.*                  *.*"),
            "rw        0 I6RAW  *.*      *.*      " to Expected(OTHER, "rw", 0, "I6RAW  *.*      *.*"),
            "r-        0 (pipe)" to Expected(OTHER, "r-", 0, "(pipe)"),
        )
        val lines = forms.mapIndexed { fd, (rest, _) -> "\t${fd.toString().padStart(4)}   65544 $rest" }
        val parsed = parse(text(listOf(HEADER, "   65544 bin/my prog") + lines))
        assertEquals(SourceStatus.OK, parsed.status)
        val process = parsed.value.single()
        assertEquals("bin/my prog", process.path)
        assertEquals(forms.size, process.connections.size)
        for ((connection, form) in process.connections.zip(forms)) {
            val (rest, expected) = form
            val actual = Expected(connection.kind, connection.mode, connection.offset, connection.target)
            assertEquals(expected, actual, rest)
            assertEquals(rest.trimEnd(' '), connection.raw)
            assertEquals(65544, connection.serverPid)
        }
    }

    @Test
    fun serverPidsOfSevenAndEightDigits() {
        val parsed = parse(
            text(listOf(HEADER, "11272214 tmp/ipcd/a", "\t   1s 6508566 <audio-srv>:1", "\t   2s 11272214 <b>:1")),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(listOf(6508566, 11272214), parsed.value.single().connections.map { it.serverPid })
    }

    @Test
    fun channelNamesAndNumbers() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    "       5 bin/a",
                    "\t   1       1 <a>b>:3",
                    "\t   2       1 <x>:a",
                    "\t   3       1 <x>:99999999999",
                    "\t   4       1 MP 99999999999999999999 /x",
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        val connections = parsed.value.single().connections
        val channel = Connection(ConnId(1, false), 1, CHANNEL, serverName = "a>b", chid = 3, raw = "<a>b>:3")
        assertEquals(channel, connections[0])
        assertEquals(
            listOf("<x>:a", "<x>:99999999999", "MP 99999999999999999999 /x"),
            connections.drop(1).map { it.raw },
        )
        assertTrue(connections.drop(1).all { it == Connection(it.fd, 1, OTHER, raw = it.raw) })
    }

    @Test
    fun linesNotUnderstoodAreLeftOut() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    "\t   0s      1 <procnto>:1",
                    "       5 bin/a",
                    "\t   0s      1 <procnto>:1",
                    "\t   0s      1 <procnto>:2",
                    "\t   1   99999999999 <x>:1",
                    "\tgarbage",
                    "   99999999999 bin/b",
                    "\t   1s      1 <procnto>:1",
                ),
            ),
        )
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf("<procnto>:1"), parsed.value.single().connections.map { it.raw })
        assertEquals(
            listOf(
                "fds.txt:2: fd line without a process line before it",
                "fds.txt:5: fd 0s already read",
                "fds.txt:6: number out of range",
                "fds.txt:7: not an fd line",
                "fds.txt:8: pid out of range",
                "fds.txt:9: fd line without a process line before it",
            ),
            parsed.warnings.map { it.substringBefore(": '") },
        )
    }

    @Test
    fun longLineEndsTheProcess() {
        val long = "       6 bin/" + "x".repeat(PidinText.MAX_LINE_LENGTH)
        val parsed = parse(text(listOf(HEADER, "       5 bin/a", long, "\t   0s      1 <procnto>:1")))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf(FdsProcess(5, "bin/a", emptyList())), parsed.value)
        assertEquals(
            listOf(
                "fds.txt:3: line longer than 4096 characters",
                "fds.txt:4: fd line without a process line before it",
            ),
            parsed.warnings.map { it.substringBefore(": '") },
        )
    }

    @Test
    fun fdLineWithNothingAfterTheServerPid() {
        val parsed = parse(text(listOf(HEADER, "       5 bin/a", "\t   4   6524951", "\t   5   6524951   ")))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(emptyList(), parsed.value.single().connections)
        assertEquals(
            listOf("fds.txt:3: nothing after the server pid", "fds.txt:4: nothing after the server pid"),
            parsed.warnings.map { it.substringBefore(": '") },
        )
    }

    @Test
    fun fdLineIndentedWithSpaces() {
        // With one space before the server pid it looks like a process line, but its pid is not under the header.
        val spaces = listOf("      4       1 <procnto>:1", "        3 6524951 <config-srv>:1")
        val parsed = parse(text(listOf(HEADER, "       5 bin/a", FD) + spaces + "\t   1s      1 <procnto>:1"))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf(5), parsed.value.map { it.pid })
        assertEquals(1, parsed.value.single().connections.size)
        assertEquals(
            listOf(
                "fds.txt:4: not a process or fd line",
                "fds.txt:5: not a process or fd line",
                "fds.txt:6: fd line without a process line before it",
            ),
            parsed.warnings.map { it.substringBefore(": '") },
        )
    }

    @Test
    fun pidLongerThanItsColumn() {
        val parsed = parse(text(listOf(HEADER, "112722145 tmp/ipcd/a", "\t   1s      1 <procnto>:1")))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(listOf(112722145), parsed.value.map { it.pid })
    }

    @Test
    fun crlfReadsLikeLf() {
        val lf = text(listOf(HEADER, "       5 bin/a", "\t   0s      1 <procnto>:1", "\t   1       1 rw   0 /x  "))
        assertEquals(parse(lf), parse(lf.replace("\n", "\r\n")))
        assertEquals(2, parse(lf).value.single().connections.size)
    }

    @Test
    fun lastLineWithoutALineEndMayBeCut() {
        val chid = parse(text(listOf(HEADER, "       5 bin/a", "\t   0s      1 <procnto>:12")).dropLast(2))
        assertEquals(SourceStatus.OK, chid.status)
        val channel = Connection(ConnId(0, true), 1, CHANNEL, serverName = "procnto", raw = "<procnto>:1")
        assertEquals(listOf(channel), chid.value.single().connections)
        assertEquals(listOf("fds.txt:3: chid may be cut"), chid.warnings.map { it.substringBefore(": '") })
        // A pid longer than its column, cut to the width of the column.
        val pid = parse(text(listOf(HEADER, "       5 bin/a", FD, "112722145 tmp/ipcd/a".take(8))).removeSuffix("\n"))
        assertEquals(SourceStatus.PARTIAL, pid.status)
        assertEquals(listOf(5), pid.value.map { it.pid })
        assertEquals(listOf("fds.txt:4: pid may be cut"), pid.warnings.map { it.substringBefore(": '") })
    }

    @Test
    fun lastLineCutAnywhereGivesNoIncompleteNumber() {
        val lines = listOf(
            HEADER,
            "112722145 tmp/ipcd/a",
            "\t  12s 6508566 <audio-srv>:12",
            "\t  13  6508566 rw    11276 /data/x",
        )
        val whole = parse(text(lines)).value.single()
        for (last in 1 until lines.size) {
            for (end in 0..lines[last].length) {
                val cut = text(lines.take(last)) + lines[last].take(end)
                for (process in parse(cut).value) {
                    assertEquals(whole.pid, process.pid, cut)
                    for (read in process.connections) {
                        val connection = whole.connections.single { it.fd == read.fd }
                        assertEquals(connection.serverPid, read.serverPid, cut)
                        assertTrue(read.chid in listOf(null, connection.chid), cut)
                        assertTrue(read.offset in listOf(null, connection.offset), cut)
                    }
                }
            }
        }
    }

    @Test
    fun headerMissing() {
        val parsed = parse(text(listOf("       5 bin/a", "\t   0s      1 <procnto>:1")))
        assertEquals(SourceStatus.ERROR, parsed.status)
        assertTrue(parsed.warnings.single().startsWith("fds.txt:1: unexpected header: "))
    }

    private fun parse(text: String) = FdsParser.parse(text, "fds.txt")

    private data class Expected(val kind: Connection.Kind, val mode: String?, val offset: Long?, val target: String?)

    private companion object {
        const val FD = "\t   0s      1 <procnto>:1"
        val HEADER = "     pid name".padEnd(38)

        fun text(lines: List<String>): String = lines.joinToString("\n", postfix = "\n")
    }
}
