// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind.REPLY
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind.SEND
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ThreadsParserTest {
    @Test
    fun emptyTextOrHeaderAloneIsAnError() {
        for (input in listOf("", "   \n \n", HEADER, "$HEADER\n\n")) {
            val parsed = parse(input)
            assertEquals(SourceStatus.ERROR, parsed.status, "'$input'")
            assertEquals(0, parsed.rows)
        }
        assertEquals(listOf("threads.txt: empty"), parse("").warnings)
        assertEquals(listOf("threads.txt: no data rows"), parse(HEADER).warnings)
    }

    @Test
    fun everyDataRowLeftOutIsAnError() {
        val one = parse(text(listOf(HEADER, "x")))
        assertEquals(SourceStatus.ERROR, one.status)
        assertEquals("threads.txt: the only data row discarded", one.warnings.last())
        // Blank lines and copies of the header are not data rows.
        val three = parse(text(listOf(HEADER, "x", "", "y", HEADER, line(1, 1, "a", "b", "lower", ""))))
        assertEquals(SourceStatus.ERROR, three.status)
        assertEquals("threads.txt: all 3 data rows discarded", three.warnings.last())
    }

    @Test
    fun firstLineMustBeTheHeader() {
        val parsed = parse(text(listOf(PROCNTO, HEADER)))
        assertEquals(SourceStatus.ERROR, parsed.status)
        val excerpt = PROCNTO.take(PidinText.MAX_EXCERPT)
        assertEquals(listOf("threads.txt:1: unexpected header: '$excerpt'"), parsed.warnings)
    }

    @Test
    fun headerPastTheLongestLine() {
        val long = HEADER.trimEnd(' ').padEnd(PidinText.MAX_LINE_LENGTH + 1)
        val parsed = parse(text(listOf(long, PROCNTO)))
        assertEquals(SourceStatus.ERROR, parsed.status)
        assertTrue(parsed.warnings.single().startsWith("threads.txt:1: unexpected header: "))
    }

    @Test
    fun defaultFormatIsRejected() {
        val default = "     pid tid name                         prio STATE          Blocked                     "
        val parsed = parse(text(listOf(default, "       1   1 /proc/boot/procnto-smp-instr   0f READY")))
        assertEquals(SourceStatus.ERROR, parsed.status)
        assertTrue(parsed.warnings.single().startsWith("threads.txt:1: unexpected header: "))
    }

    @Test
    fun emptyValueShowsTheRow() {
        // The ssh session that carries the sample, seen by pidin -v in REPLY without a value.
        val session = wide(14118930, 1, "sshd-session", "1", "REPLY", "")
        val parsed = parse(text(listOf(WIDE_HEADER, WIDE_PROCNTO, session)), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(null, parsed.thread(14118930, 1).wait)
        val row = "14118930   1 sshd-session       1                    REPLY"
        assertEquals(listOf("threads-v.txt:3: REPLY without a value: '$row'"), parsed.warnings)
        // A value that is not empty is still shown alone.
        val cut = parse(text(listOf(HEADER, PROCNTO, line(7, 1, "a", "b", "SEND", "x"))))
        assertEquals(listOf("threads.txt:3: SEND value not understood: 'x'"), cut.warnings)
    }

    @Test
    fun everyEmptyValueShowsTheRow() {
        for (state in listOf("SEND", "REPLY", "MUTEX", "JOIN")) {
            val row = wide(7, 2, "a", "b", state, "")
            val parsed = parse(text(listOf(WIDE_HEADER, WIDE_PROCNTO, row)), verbose = true)
            assertEquals(null, parsed.thread(7, 2).wait, state)
            assertEquals(listOf("threads-v.txt:3: $state without a value: '${row.trimEnd()}'"), parsed.warnings, state)
        }
    }

    @Test
    fun emptyValueOfAMalformedRow() {
        // A control character in the name and no line end: the wait stays open, and the quote is printable.
        val session = wide(14118930, 1, "sshd\u0001session", "1", "REPLY", "")
        val parsed = parse(text(listOf(WIDE_HEADER, WIDE_PROCNTO, session)).removeSuffix("\n"), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(null, parsed.thread(14118930, 1).wait)
        val row = "14118930   1 sshd?session       1                    REPLY"
        assertEquals(listOf("threads-v.txt:3: REPLY without a value: '$row'"), parsed.warnings)
    }

    @Test
    fun crlfReadsLikeLf() {
        val lf = text(SAMPLE)
        assertEquals(parse(lf), parse(lf.replace("\n", "\r\n")))
        assertEquals(SourceStatus.OK, parse(lf).status)
        assertEquals(SAMPLE.size - 1, parse(lf).rows)
    }

    @Test
    fun trailingSpacesRemovedFromEveryLine() {
        val padded = parse(text(SAMPLE))
        val stripped = parse(text(SAMPLE.map { it.trimEnd(' ') }))
        assertEquals(SourceStatus.OK, stripped.status)
        assertEquals(summary(padded), summary(stripped))
        // Each line now ends with its value, which may be cut: the chid, and the name before the pid.
        assertEquals(
            listOf(
                "threads.txt:2: RECEIVE value may be cut: '1'",
                "threads.txt:3: REPLY value may be cut: 'audio-srv(6508566) 1s-1-1'",
            ),
            stripped.warnings,
        )
        assertEquals(Wait.OnChannel(1), padded.thread(1, 1).wait)
        assertEquals(null, stripped.thread(1, 1).wait)
        val wait = Wait.OnProcess(REPLY, 6508566, "audio-srv", ConnId(1, true), 1, ConnId(1, false))
        assertEquals(wait, padded.thread(6541336, 1).wait)
        assertEquals(null, stripped.thread(6541336, 1).wait)
        assertEquals(Wait.OnMutex("0x560d0cb010", 7000086, 3), stripped.thread(7000086, 2).wait)
    }

    @Test
    fun lineShorterThanTheBlockedColumn() {
        val short = line(1, 3, "procnto-smp-instr", "3", "READY")
        assertTrue(short.length < HEADER.indexOf("Blocked"))
        val parsed = parse(text(listOf(HEADER, short)))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(ThreadInfo(3, "3", "READY"), parsed.thread(1, 3))
    }

    @Test
    fun threadNamesWithSpacesOrFullWidth() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    line(163853, 5, "io-sock", "in6m_free taskq", "SEM", "3d5ec4eed8"),
                    line(7000086, 3, "mutex-demo", "0123456789abcdefghij", "MUTEX", "(0x560d0cb008) 7000086-02 #0"),
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals("in6m_free taskq", parsed.thread(163853, 5).name)
        assertEquals("0123456789abcdefghij", parsed.thread(7000086, 3).name)
        // The value fills the column: the count at its end may be cut.
        assertEquals(Wait.OnMutex("0x560d0cb008", 7000086, 2), parsed.thread(7000086, 3).wait)
    }

    @Test
    fun tidsWithGapsAndOverThreeDigits() {
        val tids = listOf(1, 2, 4, 100, 1000)
        val parsed = parse(text(listOf(HEADER) + tids.map { line(143370, it, "pipe", "$it", "RECEIVE", "1") }))
        assertEquals(SourceStatus.OK, parsed.status)
        val pipe = parsed.value.processes.single()
        assertEquals(tids, pipe.threads.map { it.tid })
        assertEquals(ThreadInfo(1000, "1000", "RECEIVE", "1", Wait.OnChannel(1)), pipe.threads.last())
    }

    @Test
    fun pidsOverEightDigits() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    line(11272214, 1, "mutex-demo", "main", "JOIN", "2"),
                    line(112722140, 1, "nine-digits", "main", "RECEIVE", "1"),
                    line(11272214000, 1, "eleven-digits", "main", "RECEIVE", "1"),
                ),
            ),
        )
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf(11272214, 112722140), parsed.value.processes.map { it.pid })
        assertEquals("nine-digits", parsed.value.processes.last().name)
        assertEquals(Wait.OnChannel(1), parsed.thread(112722140, 1).wait)
        assertTrue(parsed.warnings.single().startsWith("threads.txt:4: pid or tid out of range: '"))
    }

    @Test
    fun otherTextIsLeftOut() {
        val parsed = parse(text(listOf(HEADER, PROCNTO, "ksh: pidin: not found", "cafÃ©\u0007")))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(1, parsed.rows)
        assertEquals(
            listOf(
                "threads.txt:3: not a thread line: 'ksh: pidin: not found'",
                "threads.txt:4: not a thread line: 'caf???'",
            ),
            parsed.warnings,
        )
    }

    @Test
    fun linesThatDoNotFitTheColumnsAreLeftOut() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    line(5, 1, "a-very-long-process-name", "main", "RECEIVE", "1"),
                    line(5, 2, "a-very-long-proces", "2", "RECEIVE", "1"),
                    "6 1 x",
                    line(7, 1, "tab", "a\tb", "RECEIVE", "1"),
                    line(8, 1, "state", "main", "lower", ""),
                ),
            ),
        )
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(setOf(5, 6, 7, 8), parsed.value.partialPids)
        assertEquals(listOf(5), parsed.value.processes.map { it.pid })
        assertEquals(listOf(2), parsed.value.processes.single().threads.map { it.tid })
        assertEquals(4, parsed.warnings.size)
        assertTrue(parsed.warnings.all { "columns do not match the header" in it })
    }

    @Test
    fun stateAtTheEndOfALineMayBeCut() {
        // Cut after the "R" of REPLY: the line is aligned, and "R" would be a state.
        val cut = line(5, 1, "five", "main", "REPLY", "6524951").take(HEADER.indexOf("STATE") + 1)
        val parsed = parse(text(listOf(HEADER, cut, PROCNTO)))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(setOf(5), parsed.value.partialPids)
        assertEquals(listOf(1), parsed.value.processes.map { it.pid })
        assertEquals(listOf("threads.txt:2: state may be cut: '$cut'"), parsed.warnings)
    }

    @Test
    fun wholeStateAtTheEndOfALineIsRead() {
        // Without spaces at the end of the lines, a state with no Blocked value ends its line.
        val lines = listOf(
            HEADER,
            line(1, 2, "procnto-smp-instr", "2", "RUNNING", ""),
            line(1, 3, "procnto-smp-instr", "3", "STOPPED", ""),
            line(1, 4, "procnto-smp-instr", "4", "STOPPED", "x"),
        )
        val parsed = parse(text(lines.map { it.trimEnd(' ') }))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf("RUNNING", "STOPPED"), parsed.value.processes.single().threads.map { it.state })
        // A state that pidin was not seen to print may be the start of a longer one.
        assertTrue(parsed.warnings.single().startsWith("threads.txt:3: state may be cut: '"))
    }

    @Test
    fun noWholeStateIsTheStartOfAnother() {
        val states = ThreadsParser.WHOLE_STATES
        assertEquals(emptyList(), states.flatMap { a -> states.filter { b -> b != a && b.startsWith(a) } })
    }

    @Test
    fun repeatedThreadKeepsTheFirst() {
        val again = line(1, 1, "procnto-smp-instr", "1", "READY", "")
        val parsed = parse(text(listOf(HEADER, PROCNTO, again)))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(setOf(1), parsed.value.partialPids)
        assertEquals("RECEIVE", parsed.thread(1, 1).state)
        val excerpt = again.take(PidinText.MAX_EXCERPT)
        assertEquals(listOf("threads.txt:3: thread 1/1 already read: '$excerpt'"), parsed.warnings)
    }

    @Test
    fun unknownStatesAreKeptAndBadValuesOnlyWarn() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    line(1, 1, "x", "y", "MQ_SEND", "whatever 12"),
                    line(1, 2, "x", "z", "SEND", "garbage"),
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(ThreadInfo(1, "y", "MQ_SEND", "whatever 12"), parsed.thread(1, 1))
        assertEquals(ThreadInfo(2, "z", "SEND", "garbage"), parsed.thread(1, 2))
        assertEquals(listOf("threads.txt:3: SEND value not understood: 'garbage'"), parsed.warnings)
    }

    @Test
    fun blankLinesAndRepeatedHeadersAreSkipped() {
        val parsed = parse(text(listOf(HEADER, PROCNTO, "", "   ", HEADER, HEADER.trimEnd(' '), SAMPLE[2])))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(emptyList(), parsed.warnings)
        assertEquals(2, parsed.rows)
    }

    @Test
    fun longHeaderAndItsCopies() {
        // A header padded to the longest line, then copies of it with and without spaces at the end.
        val long = HEADER.trimEnd(' ').padEnd(PidinText.MAX_LINE_LENGTH)
        val parsed = parse(text(listOf(long, PROCNTO, HEADER.trimEnd(' '), HEADER + " ".repeat(10), SAMPLE[2])))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(emptyList(), parsed.warnings)
        assertEquals(2, parsed.rows)
        // A copy past the longest line is a line too long, not a copy.
        val tooLong = parse(text(listOf(HEADER, PROCNTO, long + " ", SAMPLE[2])))
        assertEquals(SourceStatus.PARTIAL, tooLong.status)
        assertEquals(2, tooLong.rows)
        assertTrue(tooLong.warnings.single().startsWith("threads.txt:3: line longer than 4096 characters: '"))
    }

    @Test
    fun utf8NamesKeepTheColumns() {
        // One char per byte, as the files are read. "à" is C3 A0: A0 is a no-break space in ISO-8859-1.
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    line(1, 1, latin1("caffè"), latin1("già"), "RECEIVE", "1"),
                    line(1, 2, latin1("caffè"), latin1("abcdefghijklmnopqrà"), "RECEIVE", "1"),
                ),
            ),
        )
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals("caffè", parsed.value.processes.single().name)
        assertEquals("già", parsed.thread(1, 1).name)
        assertEquals("abcdefghijklmnopqrà", parsed.thread(1, 2).name)
        assertEquals(Wait.OnChannel(1), parsed.thread(1, 2).wait)
    }

    @Test
    fun warningsAreCapped() {
        val broken = List(100) { "broken line $it" }
        val parsed = parse(text(listOf(HEADER, PROCNTO) + broken))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(PidinText.MAX_WARNINGS + 1, parsed.warnings.size)
        assertEquals("threads.txt:3: not a thread line: 'broken line 0'", parsed.warnings.first())
        assertEquals("threads.txt: 80 more warnings not shown", parsed.warnings.last())
    }

    @Test
    fun linesOfAProcessNeedNotBeContiguous() {
        val parsed = parse(
            text(
                listOf(
                    HEADER,
                    line(2, 1, "two", "1", "RECEIVE", "1"),
                    PROCNTO,
                    line(2, 2, "two", "2", "RECEIVE", "1"),
                ),
            ),
        )
        assertEquals(listOf(2, 1), parsed.value.processes.map { it.pid })
        assertEquals(listOf(1, 2), parsed.value.processes.first().threads.map { it.tid })
    }

    @Test
    fun veryLongLineIsLeftOut() {
        val long = line(3, 1, "long", "1", "RECEIVE", "1".repeat(5000))
        val parsed = parse(text(listOf(HEADER, PROCNTO, long, "x".repeat(5000))))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(listOf(1), parsed.value.processes.map { it.pid })
        // Its pid is read from its start.
        assertEquals(setOf(3), parsed.value.partialPids)
        assertEquals(2, parsed.warnings.size)
        for ((number, warning) in listOf(3, 4).zip(parsed.warnings)) {
            assertTrue(warning.startsWith("threads.txt:$number: line longer than 4096 characters: '"))
            assertTrue(warning.length < 200)
        }
    }

    @Test
    fun tidOutOfRangeMarksThePid() {
        val parsed = parse(text(listOf(HEADER, PROCNTO, line(5, "99999999999", "five", "main", "RECEIVE", "1"))))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(setOf(5), parsed.value.partialPids)
        assertTrue(parsed.warnings.single().startsWith("threads.txt:3: pid or tid out of range: '"))
    }

    @Test
    fun pidOfALineLeftOutIsReadBeforeTheTid() {
        // Digits under "pid" of the header, followed by a space: the tid and the rest need not be read.
        val five = line(5, 1, "five", "main", "RECEIVE", "1")
        val lines = listOf(HEADER, five, "       5   x broken", "       6   x broken", "112722140 x broken")
        val parsed = parse(text(lines))
        assertEquals(SourceStatus.PARTIAL, parsed.status)
        assertEquals(setOf(5, 6, 112722140), parsed.value.partialPids)
        assertEquals(false, parsed.value.pidLost)
        assertEquals(listOf(5), parsed.value.processes.map { it.pid })
        // Digits that may be cut, or not under "pid", are not a pid.
        val others = parse(text(listOf(HEADER, PROCNTO, "       7", "      8 x", "9 x", "      10x broken")))
        assertEquals(4, others.warnings.size)
        assertEquals(emptySet(), others.value.partialPids)
        assertEquals(true, others.value.pidLost)
    }

    @Test
    fun mutexCutInsideTheTidOrThePid() {
        val tidCut = "(0x0123456789abc) 11272214-03 #0".take(28)
        val pidCut = "(0x0123456789abcdef) 11272214-02 #0".take(28)
        val insideTid = line(11272214, 2, "mutex-demo", "worker-ab", "MUTEX", tidCut)
        val insidePid = line(11272214, 3, "mutex-demo", "worker-ba", "MUTEX", pidCut)
        assertEquals(listOf(HEADER.length, HEADER.length), listOf(insideTid.length, insidePid.length))
        val parsed = parse(text(listOf(HEADER, insideTid, insidePid)))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(Wait.OnMutex("0x0123456789abc", 11272214), parsed.thread(11272214, 2).wait)
        assertEquals(Wait.OnMutex("0x0123456789abcdef"), parsed.thread(11272214, 3).wait)
        assertEquals(
            listOf(
                "threads.txt:2: MUTEX owner tid may be cut: '(0x0123456789abc) 11272214-0'",
                "threads.txt:3: MUTEX owner pid may be cut: '(0x0123456789abcdef) 1127221'",
            ),
            parsed.warnings,
        )
    }

    @Test
    fun fileCutInsideTheValueOfItsLastLine() {
        // As `head -c` leaves it: the line is shorter than the header and ends with the cut value.
        val reply = line(6508566, 1, "audio-srv", "rx-0", "REPLY", "6524951")
        val mutex = line(7000086, 2, "mutex-demo", "worker-ab", "MUTEX", "(0x560d0cb010) 7000086-03 #0")
        // The owner is 12: its name, srv(1)-worker, holds a pid of its own.
        val named = line(7000086, 2, "mutex-demo", "worker-ab", "MUTEX", "(0x560d0cb010) srv(1)-worker(12)-03 #0")
        val cases = listOf(
            Triple(reply.take(74), null, "REPLY value may be cut: '652495'"),
            Triple(
                mutex.take(92),
                Wait.OnMutex("0x560d0cb010", 7000086),
                "MUTEX owner tid may be cut: '(0x560d0cb010) 7000086-0'",
            ),
            Triple(mutex.take(88), Wait.OnMutex("0x560d0cb010"), "MUTEX owner pid may be cut: '(0x560d0cb010) 70000'"),
            Triple(
                named.take(90),
                Wait.OnMutex("0x560d0cb010"),
                "MUTEX owner pid may be cut: '(0x560d0cb010) srv(1)-'",
            ),
        )
        for ((cut, wait, warning) in cases) {
            val parsed = parse(text(listOf(HEADER, PROCNTO, cut)).removeSuffix("\n"))
            assertEquals(SourceStatus.OK, parsed.status, cut)
            assertEquals(wait, parsed.value.processes.last().threads.single().wait, cut)
            assertEquals(listOf("threads.txt:3: $warning"), parsed.warnings)
        }
    }

    @Test
    fun lastLineWithoutALineEndMayBeCut() {
        // Longer than the header, so not cut by pidin: only the missing line end shows that the file was cut.
        val mutex = line(7000086, 2, "mutex-demo", "worker-ab", "MUTEX", "(0x560d0cb010) self(7000086)-03 #0")
        val cut = mutex.take(98)
        assertEquals("(0x560d0cb010) self(7000086)-0", cut.substring(HEADER.indexOf("Blocked")))
        assertTrue(cut.length > HEADER.length)
        val parsed = parse(text(listOf(HEADER, PROCNTO, cut)).removeSuffix("\n"))
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(Wait.OnMutex("0x560d0cb010"), parsed.thread(7000086, 2).wait)
        assertEquals(
            listOf("threads.txt:3: MUTEX owner pid may be cut: '(0x560d0cb010) self(7000086)-0'"),
            parsed.warnings,
        )
        // The whole line is read whole in the middle of the file. At the end without a line end the
        // name of the owner may go on, so no owner is read.
        val whole = Wait.OnMutex("0x560d0cb010", 7000086, 3, 0)
        assertEquals(whole, parse(text(listOf(HEADER, mutex, PROCNTO))).thread(7000086, 2).wait)
        val last = parse(text(listOf(HEADER, PROCNTO, mutex)).removeSuffix("\n"))
        assertEquals(Wait.OnMutex("0x560d0cb010"), last.thread(7000086, 2).wait)
        assertEquals(
            listOf("threads.txt:3: MUTEX owner pid may be cut: '(0x560d0cb010) self(7000086)-03 #0'"),
            last.warnings,
        )
        // A last line without a value reads the same without its line end.
        assertEquals(parse(text(SAMPLE)), parse(text(SAMPLE).removeSuffix("\n")))
    }

    @Test
    fun verboseMutexLineIsWholeAtAnyLength() {
        assertEquals(103, WIDE_MUTEX.length)
        val parsed = parse(text(listOf(WIDE_HEADER, WIDE_PROCNTO, WIDE_MUTEX)), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(Wait.OnMutex("0x406e84d008", 22540310, 3, 0), parsed.thread(22540310, 1).wait)
        assertEquals(emptyList(), parsed.warnings)
        // A 9-digit pid moves the rest of the line by one character.
        val nine = wide(103952406, 1, "audio-srv", "rx-0", "MUTEX", "(0x2a2f959008) self(103952406)-03 #0").trimEnd(' ')
        assertEquals(105, nine.length)
        val shifted = parse(text(listOf(WIDE_HEADER, nine)), verbose = true)
        assertEquals(Wait.OnMutex("0x2a2f959008", 103952406, 3, 0), shifted.thread(103952406, 1).wait)
        // 28 characters: as long as the header, without a space at its end.
        val exact = line(1, 2, "procnto-smp-instr", "2", "MUTEX", "(0x560d0cb010) self(1)-03 #0")
        assertEquals(HEADER.length, exact.length)
        val filled = parse(text(listOf(HEADER, exact)), verbose = true)
        assertEquals(Wait.OnMutex("0x560d0cb010", 1, 3, 0), filled.thread(1, 2).wait)
        assertEquals(emptyList(), filled.warnings)
        // Spaces after the count, not seen in a capture, leave the value whole.
        val padded = wide(22540310, 1, "audio-srv", "rx-0", "MUTEX", "(0x406e84d008) self(22540310)-03 #0")
        assertEquals(WIDE_HEADER.length, padded.length)
        val spaces = parse(text(listOf(WIDE_HEADER, padded)), verbose = true)
        assertEquals(Wait.OnMutex("0x406e84d008", 22540310, 3, 0), spaces.thread(22540310, 1).wait)
        assertEquals(emptyList(), spaces.warnings)
    }

    @Test
    fun verboseMutexValueWithoutItsCountMayBeCut() {
        // pidin -v ends every MUTEX value with its count. A line cut in the middle of the file, as no pidin
        // writes it, may end inside the tid: "-0" of "-03".
        val narrow = line(22540310, 1, "audio-srv", "rx-0", "MUTEX", "(0x406e84d008) self(22540310)-03 #0")
        val cases = listOf(
            Triple(WIDE_HEADER, WIDE_MUTEX.dropLast(4), "(0x406e84d008) self(22540310)-0"),
            Triple(WIDE_HEADER, WIDE_MUTEX.dropLast(1), "(0x406e84d008) self(22540310)-03 #"),
            // Longer than the header with Blocked 28 wide.
            Triple(HEADER, narrow.dropLast(4), "(0x406e84d008) self(22540310)-0"),
        )
        for ((header, cut, blocked) in cases) {
            val parsed = parse(text(listOf(header, cut, PROCNTO)), verbose = true)
            assertEquals(SourceStatus.OK, parsed.status, cut)
            assertEquals(Wait.OnMutex("0x406e84d008"), parsed.thread(22540310, 1).wait, cut)
            assertEquals(listOf("threads-v.txt:2: MUTEX owner pid may be cut: '$blocked'"), parsed.warnings, cut)
        }
    }

    @Test
    fun shortMutexLineWithoutVerboseMayBeCut() {
        // pidin -F without -v pads a MUTEX value to the column, so a shorter line lost its end.
        val parsed = parse(text(listOf(WIDE_HEADER, WIDE_MUTEX, WIDE_PROCNTO)))
        assertEquals(Wait.OnMutex("0x406e84d008"), parsed.thread(22540310, 1).wait)
        assertEquals(
            listOf("threads.txt:2: MUTEX owner pid may be cut: '(0x406e84d008) self(22540310)-03 #0'"),
            parsed.warnings,
        )
        val padded = wide(22540310, 1, "audio-srv", "rx-0", "MUTEX", "(0x406e84d008) 22540310-03 #0")
        assertEquals(WIDE_HEADER.length, padded.length)
        val whole = parse(text(listOf(WIDE_HEADER, padded)))
        assertEquals(Wait.OnMutex("0x406e84d008", 22540310, 3, 0), whole.thread(22540310, 1).wait)
        assertEquals(emptyList(), whole.warnings)
    }

    @Test
    fun verboseMutexLineWithoutALineEndMayBeCut() {
        val parsed = parse(text(listOf(WIDE_HEADER, WIDE_PROCNTO, WIDE_MUTEX)).removeSuffix("\n"), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(Wait.OnMutex("0x406e84d008"), parsed.thread(22540310, 1).wait)
        assertEquals(
            listOf("threads-v.txt:3: MUTEX owner pid may be cut: '(0x406e84d008) self(22540310)-03 #0'"),
            parsed.warnings,
        )
    }

    @Test
    fun verboseValueThatFillsTheColumnMayBeCut() {
        // pidin -v cuts SEND and REPLY values to the column, 28 by default: with an 8-digit pid the value
        // fills it, and a value that fills it may have lost its end.
        val lines = listOf(
            HEADER,
            line(6508566, 1, "audio-srv", "rx-0", "REPLY", "config-srv(6524951) 2s-1-1s"),
            line(14635029, 1, "audio-srv", "rx-0", "REPLY", "config-srv(14659606) 2s-1-1s"),
            line(15429653, 2, "audio-srv", "rx-1", "REPLY", "config-server-long-name(1544"),
        )
        assertEquals(listOf(95, 96, 96), lines.drop(1).map { it.trimEnd(' ').length })
        val parsed = parse(text(lines), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(replyToConfig(6524951), parsed.thread(6508566, 1).wait)
        assertEquals(null, parsed.thread(14635029, 1).wait)
        assertEquals(null, parsed.thread(15429653, 2).wait)
        assertEquals(
            listOf(
                "threads-v.txt:3: REPLY value may be cut: 'config-srv(14659606) 2s-1-1s'",
                "threads-v.txt:4: REPLY value may be cut: 'config-server-long-name(1544'",
            ),
            parsed.warnings,
        )
    }

    @Test
    fun verboseValuesInAWideColumn() {
        // 60 characters: with an 8-digit pid a name of up to 41 characters fits.
        val name = "config-server-" + "0123456789".repeat(3)
        val lines = listOf(
            WIDE_HEADER,
            wide(6508566, 1, "audio-srv", "rx-0", "REPLY", "config-srv(6524951) 2s-1-1s"),
            wide(14635029, 1, "audio-srv", "rx-0", "REPLY", "config-srv(14659606) 2s-1-1s"),
            wide(14659606, 1, "config-srv", "rx-0", "SEND", "audio-srv(14635029) 1s-1-1s"),
            wide(14684183, 1, "demo-client", "main", "REPLY", "config-srv(146596061) 2s-1-1s"),
            wide(15429653, 1, "audio-srv", "rx-0", "REPLY", "${name.take(41)}(15446038) 2s-1-1s"),
            wide(15429653, 2, "audio-srv", "rx-1", "REPLY", "${name.take(42)}(15446038) 2s-1-1s"),
            // A 9-digit pid moves the rest of the line by one character.
            wide(103260182, 1, "audio-srv", "rx-0", "REPLY", "config-srv(103284759) 2s-1-1s"),
        )
        assertEquals(List(6) { WIDE_HEADER.length } + (WIDE_HEADER.length + 1), lines.drop(1).map { it.length })
        val parsed = parse(text(lines), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(replyToConfig(6524951), parsed.thread(6508566, 1).wait)
        assertEquals(replyToConfig(14659606), parsed.thread(14635029, 1).wait)
        assertEquals(
            Wait.OnProcess(SEND, 14635029, "audio-srv", ConnId(1, true), 1, ConnId(1, true)),
            parsed.thread(14659606, 1).wait,
        )
        assertEquals(replyToConfig(146596061), parsed.thread(14684183, 1).wait)
        assertEquals(
            Wait.OnProcess(REPLY, 15446038, name.take(41), ConnId(2, true), 1, ConnId(1, true)),
            parsed.thread(15429653, 1).wait,
        )
        // 60 characters fill the column.
        assertEquals(null, parsed.thread(15429653, 2).wait)
        assertEquals(replyToConfig(103284759), parsed.thread(103260182, 1).wait)
        assertEquals(
            listOf("threads-v.txt:7: REPLY value may be cut: '${name.take(42)}(15446038) 2s-1-1s'"),
            parsed.warnings,
        )
    }

    @Test
    fun sendOrReplyLinesLongerThanTheHeader() {
        // With %100B the header stops at 155 characters, and the lines with a value go on past it. A space
        // after a value shows that pidin did not cut it; a value that fills the column may be cut.
        fun row(vararg fields: Any) = columns(WIDTHS.dropLast(1) + 100, fields)
        // 102 characters, of which pidin keeps 100.
        val cut = ("config-server-" + "0123456789".repeat(7) + "(20893719) 2s-1-1s").take(100)
        val lines = listOf(
            row("pid", "tid", "name", "thread name", "STATE", "Blocked").take(155),
            row(1, 1, "procnto-smp-instr", "1", "RECEIVE", "1").take(149),
            row(20869142, 1, "audio-srv", "rx-0", "REPLY", "config-srv(20893719) 2s-1-1s"),
            row(20893719, 1, "config-srv", "rx-0", "SEND", "audio-srv(20869142) 1s-1-1s"),
            row(20918296, 1, "demo-client", "main", "REPLY", cut),
        )
        assertEquals(listOf(155, 149, 168, 168, 168), lines.map { it.length })
        assertEquals(listOf(true, true, false), lines.drop(2).map { it.endsWith(' ') })
        val parsed = parse(text(lines), verbose = true)
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(Wait.OnChannel(1), parsed.thread(1, 1).wait)
        assertEquals(replyToConfig(20893719), parsed.thread(20869142, 1).wait)
        assertEquals(
            Wait.OnProcess(SEND, 20869142, "audio-srv", ConnId(1, true), 1, ConnId(1, true)),
            parsed.thread(20893719, 1).wait,
        )
        assertEquals(null, parsed.thread(20918296, 1).wait)
        val excerpt = cut.take(PidinText.MAX_EXCERPT)
        assertEquals(listOf("threads-v.txt:5: REPLY value may be cut: '$excerpt'"), parsed.warnings)
        // A 9-digit pid makes the line one character longer than the header: it is not past it.
        val nine = wide(103260182, 1, "audio-srv", "rx-0", "REPLY", "config-srv(103284759) 2s-1-1s")
        assertEquals(WIDE_HEADER.length + 1, nine.length)
        val shifted = parse(text(listOf(WIDE_HEADER, nine)), verbose = true)
        assertEquals(replyToConfig(103284759), shifted.thread(103260182, 1).wait)
        assertEquals(emptyList(), shifted.warnings)
    }

    // The source is named as in a capture directory.
    private fun parse(text: String, verbose: Boolean = false) =
        ThreadsParser.parse(text, if (verbose) "threads-v.txt" else "threads.txt", verbose)

    // REPLY with -v, as audio-srv waits on config-srv in the captures.
    private fun replyToConfig(pid: Int) = Wait.OnProcess(REPLY, pid, "config-srv", ConnId(2, true), 1, ConnId(1, true))

    private fun Parsed<ThreadList>.thread(pid: Int, tid: Int): ThreadInfo =
        value.processes.single { it.pid == pid }.threads.single { it.tid == tid }

    // What the tests compare when the waits may differ.
    private fun summary(parsed: Parsed<ThreadList>) = parsed.value.processes.flatMap { process ->
        process.threads.map { listOf(process.pid, process.name, it.tid, it.name, it.state, it.blockedRaw) }
    }

    private companion object {
        // pidin pads the columns: pid and tid on the right, the others on the left, one space between them.
        val WIDTHS = listOf(8, 3, 18, 20, 14, 28)
        val WIDE_WIDTHS = WIDTHS.dropLast(1) + 60
        val HEADER = line("pid", "tid", "name", "thread name", "STATE", "Blocked")
        val WIDE_HEADER = wide("pid", "tid", "name", "thread name", "STATE", "Blocked")
        val PROCNTO = line(1, 1, "procnto-smp-instr", "1", "RECEIVE", "1")
        val WIDE_PROCNTO = wide(1, 1, "procnto-smp-instr", "1", "RECEIVE", "1")

        // pidin -v writes a MUTEX value whole and does not pad it: with Blocked 60 wide the line is short.
        val WIDE_MUTEX = wide(22540310, 1, "audio-srv", "rx-0", "MUTEX", "(0x406e84d008) self(22540310)-03 #0")
            .trimEnd(' ')
        val SAMPLE = listOf(
            HEADER,
            PROCNTO,
            line(6541336, 1, "demo-client", "main", "REPLY", "audio-srv(6508566) 1s-1-1"),
            line(7000086, 2, "mutex-demo", "worker-ab", "MUTEX", "(0x560d0cb010) 7000086-03 #0"),
            line(7000086, 4, "mutex-demo", "4", "NANOSLEEP", ""),
        )

        fun line(vararg fields: Any): String = columns(WIDTHS, fields)

        // A line with Blocked 60 wide.
        fun wide(vararg fields: Any): String = columns(WIDE_WIDTHS, fields)

        fun columns(widths: List<Int>, fields: Array<out Any>): String =
            fields.withIndex().joinToString(" ") { (i, field) ->
                val text = field.toString()
                if (i < 2) text.padStart(widths[i]) else text.padEnd(widths[i])
            }

        fun text(lines: List<String>): String = lines.joinToString("\n", postfix = "\n")

        // The chars of the UTF-8 bytes of [text], one per byte.
        fun latin1(text: String): String = String(text.toByteArray(Charsets.UTF_8), Charsets.ISO_8859_1)
    }
}
