// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.SourceStatus.ERROR
import io.github.matteopratesi.ipcdoctor.model.SourceStatus.MISSING
import io.github.matteopratesi.ipcdoctor.model.SourceStatus.OK
import io.github.matteopratesi.ipcdoctor.model.SourceStatus.PARTIAL
import io.github.matteopratesi.ipcdoctor.model.Sources
import io.github.matteopratesi.ipcdoctor.model.Wait
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SnapshotBuilderTest {
    @Test
    fun processSeenOnlyInChannelsOrFds(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(1, "procnto-smp-instr")))
        val lines = listOf(CHANNELS_HEADER, channels(1, PROCNTO), channels(200000, "bin/only-channels"))
        write(dir, CaptureDir.CHANNELS, lines)
        write(dir, CaptureDir.FDS, listOf(FDS_HEADER, fds(1, PROCNTO), fds(300000, "usr/bin/only-fds"), FD))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir), seq = 3, takenAt = "2026-12-05T10:00:00Z")
        assertEquals(Sources(OK, OK, OK), snapshot.sources)
        assertEquals(emptyList(), snapshot.warnings)
        assertEquals(3L, snapshot.seq)
        assertEquals("2026-12-05T10:00:00Z", snapshot.takenAt)
        assertEquals(listOf(1, 200000, 300000), snapshot.processes.map { it.pid })
        val (procnto, onlyChannels, onlyFds) = snapshot.processes
        assertEquals("procnto-smp-instr", procnto.name)
        assertEquals(PROCNTO, procnto.path)
        assertEquals(listOf("threads", "channels", "fds"), procnto.seenIn)
        assertEquals(listOf("only-channels", "bin/only-channels"), listOf(onlyChannels.name, onlyChannels.path))
        assertEquals(listOf("channels"), onlyChannels.seenIn)
        assertEquals(listOf("only-fds", "usr/bin/only-fds"), listOf(onlyFds.name, onlyFds.path))
        assertEquals(listOf("fds"), onlyFds.seenIn)
        assertTrue(onlyChannels.threads.isEmpty() && onlyFds.threads.isEmpty())
        assertEquals(1, onlyFds.connections.size)
    }

    @Test
    fun namesThatDifferWarnButCutNamesDoNot(@TempDir dir: Path) {
        val names = listOf(100 to "alpha", 101 to "a-long-process-nam", 102 to "ng-process-name")
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER) + names.map { (pid, name) -> thread(pid, name) })
        write(dir, CaptureDir.CHANNELS, listOf(CHANNELS_HEADER, channels(100, "bin/beta"), channels(101, LONG_NAME)))
        write(dir, CaptureDir.FDS, listOf(FDS_HEADER, fds(102, LONG_NAME)))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(listOf("pid 100: name 'alpha' in the thread list, 'beta' in the path"), snapshot.warnings)
        assertEquals(listOf("alpha", "a-long-process-nam", "ng-process-name"), snapshot.processes.map { it.name })
    }

    @Test
    fun manyNamesThatDiffer(@TempDir dir: Path) {
        val pids = (100 until 200).toList()
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER) + pids.map { thread(it, "name-$it") })
        write(dir, CaptureDir.CHANNELS, listOf(CHANNELS_HEADER) + pids.map { channels(it, "bin/other-$it") })
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        val shown = pids.take(PidinText.MAX_WARNINGS).map {
            "pid $it: name 'name-$it' in the thread list, 'other-$it' in the path"
        }
        assertEquals(shown + "80 more name warnings not shown", snapshot.warnings)
    }

    @Test
    fun onlyTheWarningsShownAreKept() {
        val warnings = CappedWarnings { "$it more" }
        repeat(1000) { i -> warnings.add { "warning $i" } }
        assertEquals(PidinText.MAX_WARNINGS, warnings.kept)
        assertEquals(List(PidinText.MAX_WARNINGS) { "warning $it" } + "980 more", warnings.toList())
    }

    @Test
    fun warningsComeInSourceOrder(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(100, "alpha"), "x"))
        write(dir, CaptureDir.CHANNELS, listOf(CHANNELS_HEADER, channels(100, "bin/beta"), "x"))
        write(dir, CaptureDir.FDS, listOf(FDS_HEADER, fds(100, "bin/beta"), "x"))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(Sources(PARTIAL, PARTIAL, PARTIAL), snapshot.sources)
        assertEquals(
            listOf("threads.txt:3", "channels.txt:3", "fds.txt:3", "pid 100"),
            snapshot.warnings.map { it.split(": ").first() },
        )
    }

    @Test
    fun partialProcess(@TempDir dir: Path) {
        val broken = thread(5, "five").replaceFirst("five", "fi\tve")
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, broken, thread(5, "five", tid = 2), thread(6, "six")))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(PARTIAL, snapshot.sources.threads)
        assertEquals(listOf(true, false), snapshot.processes.map { it.partial })
        assertEquals(listOf(2), snapshot.processes.first().threads.map { it.tid })
    }

    @Test
    fun pidOnlyInLinesLeftOutIsAPartialProcess(@TempDir dir: Path) {
        val broken = thread(7, "seven").replaceFirst("seven", "sev\ten")
        val long = thread(8, "eight").padEnd(PidinText.MAX_LINE_LENGTH + 1, 'x')
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(6, "six"), broken, long))
        write(dir, CaptureDir.CHANNELS, listOf(CHANNELS_HEADER, channels(8, "bin/eight")))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(listOf(6, 7, 8), snapshot.processes.map { it.pid })
        val (six, seven, eight) = snapshot.processes
        assertEquals(false, six.partial)
        assertEquals(ProcessInfo(7, "", seenIn = listOf("threads"), partial = true), seven)
        assertEquals(ProcessInfo(8, "eight", "bin/eight", listOf("threads", "channels"), partial = true), eight)
    }

    @Test
    fun pidOnlyInALineWithoutATidIsAPartialProcess(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(6, "six"), "       5   x broken"))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(PARTIAL, snapshot.sources.threads)
        assertEquals(listOf(5, 6), snapshot.processes.map { it.pid })
        assertEquals(ProcessInfo(5, "", seenIn = listOf("threads"), partial = true), snapshot.processes.first())
    }

    @Test
    fun lineLeftOutBeforeItsPidMakesEveryProcessOfTheThreadListPartial(@TempDir dir: Path) {
        // 100 and 200 wait for a reply from each other, and thread 2 of 200 is READY: no deadlock.
        val a = thread(100, "a", state = "REPLY", blocked = "200")
        val b = thread(200, "b", state = "REPLY", blocked = "100")
        val ready = thread(200, "b", tid = 2, state = "READY", blocked = "")
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, a, b, ready.replaceFirst("200", "2?0")))
        write(dir, CaptureDir.CHANNELS, listOf(CHANNELS_HEADER, channels(300, "bin/only-channels")))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(PARTIAL, snapshot.sources.threads)
        assertEquals(listOf(100 to true, 200 to true, 300 to false), snapshot.processes.map { it.pid to it.partial })
        assertEquals(emptyList(), DeadlockAnalyzer.analyze(snapshot).cycles)
        // Without the line, the two waits are a cycle.
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, a, b))
        assertEquals(1, DeadlockAnalyzer.analyze(SnapshotBuilder.build(CaptureDir.read(dir))).cycles.size)
    }

    @Test
    fun missingFdsAndChannelsThatIsADirectory(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(1, "procnto-smp-instr")))
        Files.createDirectory(dir.resolve(CaptureDir.CHANNELS))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(Sources(OK, ERROR, MISSING), snapshot.sources)
        assertEquals(listOf("channels.txt: not a regular file"), snapshot.warnings)
        assertEquals(listOf(listOf("threads")), snapshot.processes.map { it.seenIn })
    }

    @Test
    fun missingThreads(@TempDir dir: Path) {
        write(dir, CaptureDir.CHANNELS, listOf(CHANNELS_HEADER, channels(1, PROCNTO)))
        write(dir, CaptureDir.FDS, listOf(FDS_HEADER, fds(1, PROCNTO)))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(Sources(MISSING, OK, OK), snapshot.sources)
        assertEquals(emptyList(), snapshot.warnings)
        assertEquals("procnto-smp-instr", snapshot.processes.single().name)
    }

    @Test
    fun verboseThreadsWhenPreferred(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(5, "five", state = "REPLY")))
        val verboseLine = thread(5, "five", state = "REPLY", blocked = "procnto(1) 0s-1-25s")
        write(dir, CaptureDir.THREADS_VERBOSE, listOf(THREADS_HEADER, verboseLine))
        val verbose = SnapshotBuilder.build(CaptureDir.read(dir))
        val plain = SnapshotBuilder.build(CaptureDir.read(dir, preferVerbose = false))
        assertEquals(listOf(true, false), listOf(verbose.threadsVerbose, plain.threadsVerbose))
        val reply = Wait.OnProcess(Wait.OnProcess.Kind.REPLY, 1)
        assertEquals(
            reply.copy(name = "procnto", coid = ConnId(0, true), chid = 1, scoid = ConnId(25, true)),
            verbose.processes.single().threads.single().wait,
        )
        assertEquals(reply, plain.processes.single().threads.single().wait)
    }

    @Test
    fun cutOwnerWithoutANameIsReadOnlyWithoutVerbose(@TempDir dir: Path) {
        // With -v pidin names every owner, and a name may start with digits and "-": 123-3worker(12)-03 #0
        // is owned by 12. Without -v it prints no name, so 123 is the pid.
        val cut = thread(5, "five", state = "MUTEX", blocked = "(0x10) 123-3worker(12)-03 #0").take(80)
        assertTrue(cut.endsWith("MUTEX          (0x10) 123-3"))
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, cut))
        write(dir, CaptureDir.THREADS_VERBOSE, listOf(THREADS_HEADER, cut))
        val plain = SnapshotBuilder.build(CaptureDir.read(dir, preferVerbose = false))
        val verbose = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(Wait.OnMutex("0x10", 123), plain.processes.single().threads.single().wait)
        assertEquals(listOf("threads.txt:2: MUTEX owner tid may be cut: '(0x10) 123-3'"), plain.warnings)
        assertEquals(Wait.OnMutex("0x10"), verbose.processes.single().threads.single().wait)
        assertEquals(listOf("threads-v.txt:2: MUTEX owner pid may be cut: '(0x10) 123-3'"), verbose.warnings)
    }

    @Test
    fun verboseThreadsThatCannotBeReadAreNotReplaced(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(5, "five")))
        Files.createDirectory(dir.resolve(CaptureDir.THREADS_VERBOSE))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(ERROR, snapshot.sources.threads)
        assertTrue(snapshot.threadsVerbose)
        assertEquals("threads-v.txt: not a regular file", snapshot.warnings.first())
    }

    @Test
    fun filesOverTheLimit(@TempDir dir: Path) {
        write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(1, "procnto-smp-instr")))
        val fds = write(dir, CaptureDir.FDS, listOf(FDS_HEADER, fds(1, PROCNTO)))
        val limit = Files.size(fds).toInt()
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir, maxBytes = limit))
        assertEquals(Sources(ERROR, MISSING, OK), snapshot.sources)
        assertEquals(listOf("threads.txt: larger than $limit bytes"), snapshot.warnings)
    }

    @Test
    fun symbolicLinks(@TempDir dir: Path) {
        val capture = Files.createDirectory(dir.resolve("capture"))
        write(capture, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(1, "procnto-smp-instr")))
        val target = write(dir, "elsewhere.txt", listOf(CHANNELS_HEADER, channels(1, PROCNTO)))
        Files.createSymbolicLink(capture.resolve(CaptureDir.CHANNELS), target)
        Files.createSymbolicLink(capture.resolve(CaptureDir.FDS), dir.resolve("nowhere.txt"))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(capture))
        assertEquals(Sources(OK, ERROR, ERROR), snapshot.sources)
        assertEquals(listOf("channels.txt: is a symbolic link", "fds.txt: is a symbolic link"), snapshot.warnings)
    }

    @Test
    fun linkToAnotherFile(@TempDir dir: Path) {
        // The first line of a file that is not pidin output would be quoted in the warning.
        val capture = Files.createDirectory(dir.resolve("capture"))
        write(capture, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(1, "procnto-smp-instr")))
        val secret = write(dir, "secret.txt", listOf("SECRET=7f3a"))
        Files.createSymbolicLink(capture.resolve(CaptureDir.FDS), secret)
        val snapshot = SnapshotBuilder.build(CaptureDir.read(capture))
        assertEquals(Sources(OK, MISSING, ERROR), snapshot.sources)
        assertEquals(listOf("fds.txt: is a symbolic link"), snapshot.warnings)

        Files.delete(capture.resolve(CaptureDir.THREADS))
        Files.createSymbolicLink(capture.resolve(CaptureDir.THREADS_VERBOSE), secret)
        val raw = CaptureDir.read(capture)
        assertTrue(raw.threadsVerbose)
        assertEquals(RawSource.Failed("is a symbolic link"), raw.threads)
    }

    @Test
    fun unreadableFile(@TempDir dir: Path) {
        val threads = write(dir, CaptureDir.THREADS, listOf(THREADS_HEADER, thread(1, "procnto-smp-instr")))
        Files.setPosixFilePermissions(threads, emptySet())
        // root reads it anyway.
        assumeFalse(Files.isReadable(threads))
        val snapshot = SnapshotBuilder.build(CaptureDir.read(dir))
        assertEquals(Sources(ERROR, MISSING, MISSING), snapshot.sources)
        assertEquals(listOf("threads.txt: permission denied"), snapshot.warnings)
    }

    @Test
    fun noDirectory(@TempDir dir: Path) {
        val file = write(dir, "file.txt", listOf("x"))
        for ((path, reason) in listOf(Path.of("/nonexistent/x") to "no such directory", file to "not a directory")) {
            val snapshot = SnapshotBuilder.build(CaptureDir.read(path))
            assertEquals(Sources(ERROR, ERROR, ERROR), snapshot.sources)
            assertEquals(listOf("threads.txt", "channels.txt", "fds.txt").map { "$it: $reason" }, snapshot.warnings)
            assertTrue(snapshot.processes.isEmpty())
        }
    }

    @Test
    fun sourcesOfDifferentCaptures(@TempDir dir: Path) {
        val testdata = Path.of(System.getProperty("ipcd.testdata", "testdata/pidin"))
        Files.copy(testdata.resolve("msg-deadlock/threads.txt"), dir.resolve(CaptureDir.THREADS))
        Files.copy(testdata.resolve("mutex-deadlock/channels.txt"), dir.resolve(CaptureDir.CHANNELS))
        Files.copy(testdata.resolve("ok-idle/fds.txt"), dir.resolve(CaptureDir.FDS))
        val raw = CaptureDir.read(dir)
        val snapshot = SnapshotBuilder.build(raw)
        val pids = ThreadsParser.parse(text(raw.threads), "").value.processes.map { it.pid } +
            ChannelsParser.parse(text(raw.channels), "").value.map { it.pid } +
            FdsParser.parse(text(raw.fds), "").value.map { it.pid }
        assertEquals(Sources(OK, OK, OK), snapshot.sources)
        assertEquals(pids.toSortedSet().toList(), snapshot.processes.map { it.pid })
    }

    private fun text(source: RawSource): String = (source as? RawSource.Text)?.text.orEmpty()

    private fun write(dir: Path, name: String, lines: List<String>): Path =
        Files.writeString(dir.resolve(name), lines.joinToString("\n", postfix = "\n"), Charsets.ISO_8859_1)

    private companion object {
        const val PROCNTO = "/proc/boot/procnto-smp-instr"
        const val LONG_NAME = "bin/a-long-process-name"
        const val FD = "\t   0s      1 <procnto>:1"
        val THREADS_HEADER = "     pid tid name               thread name          STATE          Blocked".padEnd(96)
        val CHANNELS_HEADER = "     pid tid name".padEnd(82)
        val FDS_HEADER = "     pid name".padEnd(38)

        fun thread(pid: Int, name: String, tid: Int = 1, state: String = "RECEIVE", blocked: String = "1"): String {
            val start = "${pid.toString().padStart(8)} ${tid.toString().padStart(3)} ${name.padEnd(18)} "
            return start + "${tid.toString().padEnd(20)} ${state.padEnd(14)} ${blocked.padEnd(28)}"
        }

        fun channels(pid: Int, path: String): String = "${pid.toString().padStart(8)}   1 ${path.padEnd(29)}"

        fun fds(pid: Int, path: String): String = "${pid.toString().padStart(8)} ${path.padEnd(29)}"
    }
}
