// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNull

class ReplaySourceTest {
    private val ok = TESTDATA.resolve("ok-idle")
    private val msg = TESTDATA.resolve("msg-deadlock")
    private val chain = TESTDATA.resolve("slow-chain")

    @Test
    fun lastDirectoryRepeats() {
        val source = ReplaySource(listOf(ok, msg, chain), loop = false)
        val seqs = listOf(1L, 2L, 3L, 4L, 5L, 1000L, Long.MAX_VALUE)
        assertEquals(listOf(0, 1, 2, 2, 2, 2, 2), seqs.map(source::index))
    }

    @Test
    fun loopStartsAgain() {
        val source = ReplaySource(listOf(ok, msg, chain), loop = true)
        val seqs = listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L, Long.MAX_VALUE)
        // Long.MAX_VALUE - 1 is a multiple of 3.
        assertEquals(listOf(0, 1, 2, 0, 1, 2, 0, 0), seqs.map(source::index))
        assertEquals(List(5) { 0 }, (1L..5L).map(ReplaySource(listOf(msg), loop = true)::index))
    }

    @Test
    fun sampleOfATestdataDirectory() {
        val source = ReplaySource(listOf(ok, msg), loop = false)
        for (seq in listOf(1L, 2L, 7L)) {
            val sample = assertIs<Sample.Taken>(source.sample(seq))
            assertEquals(seq, sample.snapshot.seq)
            assertNull(sample.snapshot.takenAt)
            assertEquals(emptyList(), sample.notes)
        }
        val first = assertIs<Sample.Taken>(source.sample(1))
        assertEquals(CaptureDirSource(listOf(ok)).sample(1), first.copy(snapshot = first.snapshot.copy(seq = 1)))
        val last = assertIs<Sample.Taken>(source.sample(2))
        assertEquals(listOf(6508566, 6524951, 6541336), last.snapshot.processes.map { it.pid }.filter { it in PIDS })
    }

    @Test
    fun directoryThatGoesAwayAndComesBack(@TempDir dir: Path) {
        val copy = Files.createDirectory(dir.resolve("capture"))
        copyFiles(msg, copy)
        val source = ReplaySource(listOf(copy), loop = false)
        assertIs<Sample.Taken>(source.sample(1))
        Files.list(copy).use { files -> files.toList() }.forEach(Files::delete)
        Files.delete(copy)
        assertEquals(Sample.Failed("$copy: no such directory", emptyList()), source.sample(2))
        Files.createDirectory(copy)
        assertEquals(Sample.Failed("$copy: no threads.txt or threads-v.txt", emptyList()), source.sample(3))
        copyFiles(msg, copy)
        assertEquals(4L, assertIs<Sample.Taken>(source.sample(4)).snapshot.seq)
    }

    @Test
    fun threadListThatCannotBeRead(@TempDir dir: Path) {
        val copy = Files.createDirectory(dir.resolve("capture"))
        copyFiles(msg, copy)
        Files.writeString(copy.resolve("threads-v.txt"), "garbage line\n")
        val why = "cannot read the thread list: threads-v.txt:1: unexpected header: 'garbage line'"
        assertEquals(Sample.Failed("$copy: $why", emptyList()), ReplaySource(listOf(copy), loop = false).sample(1))
    }

    @Test
    fun problemOfTheFirstDirectoryThatCannotBeRead(@TempDir dir: Path) {
        assertNull(ReplaySource(listOf(ok, msg, chain), loop = false).problem())
        val missing = dir.resolve("missing")
        val empty = Files.createDirectory(dir.resolve("empty"))
        val garbage = Files.createDirectory(dir.resolve("garbage"))
        copyFiles(msg, garbage)
        Files.writeString(garbage.resolve("threads-v.txt"), "garbage line\n")
        // As the sample of each directory says it.
        val cases = listOf(missing, empty, garbage).associateWith {
            assertIs<Sample.Failed>(ReplaySource(listOf(it), loop = false).sample(1)).reason
        }
        assertEquals("$missing: no such directory", cases[missing])
        assertEquals("$empty: no threads.txt or threads-v.txt", cases[empty])
        for ((bad, reason) in cases) {
            assertEquals(reason, ReplaySource(listOf(ok, bad, missing), loop = true).problem())
        }
    }

    @Test
    fun noDirectoryOrNoSample() {
        assertFailsWith<IllegalArgumentException> { ReplaySource(emptyList(), loop = false) }
        assertFailsWith<IllegalArgumentException> { ReplaySource(emptyList(), loop = true) }
        val source = ReplaySource(listOf(ok), loop = true)
        for (seq in listOf(0L, -1L, Long.MIN_VALUE)) {
            assertFailsWith<IllegalArgumentException> { source.sample(seq) }
            assertFailsWith<IllegalArgumentException> { source.label(seq) }
        }
    }

    @Test
    fun labelNamesOnlyTheDirectory(@TempDir dir: Path) {
        val source = ReplaySource(listOf(ok, msg, Path.of("$msg/")), loop = false)
        assertEquals("replay ok-idle (1 of 3)", source.label(1))
        assertEquals("replay msg-deadlock (2 of 3)", source.label(2))
        assertEquals("replay msg-deadlock (3 of 3)", source.label(9))
        val long = dir.resolve("x".repeat(LONG_NAME) + "\u001b[31m")
        assertEquals("replay ${"x".repeat(MAX_NAME)} (1 of 1)", ReplaySource(listOf(long), loop = false).label(1))
        val odd = dir.resolve("a\u001bbé")
        assertEquals("replay a?b? (1 of 1)", ReplaySource(listOf(odd), loop = false).label(1))
        assertEquals("replay / (1 of 1)", ReplaySource(listOf(Path.of("/")), loop = false).label(1))
    }

    private fun copyFiles(from: Path, to: Path) {
        val files = Files.list(from).use { it.toList() }
        for (file in files.filter { "${it.fileName}".endsWith(".txt") }) Files.copy(file, to.resolve(file.fileName))
    }

    private companion object {
        const val MAX_NAME = 40
        const val LONG_NAME = 100
        val PIDS = setOf(6508566, 6524951, 6541336)
        val TESTDATA: Path = Path.of(System.getProperty("ipcd.testdata", "testdata/pidin"))
    }
}
