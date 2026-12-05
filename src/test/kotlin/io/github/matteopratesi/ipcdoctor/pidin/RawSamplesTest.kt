// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.Connection
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.Sources
import io.github.matteopratesi.ipcdoctor.model.Wait
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Whole `pidin` outputs, not reduced, from the directory in IPCD_RAW_SAMPLES. Skipped without it. */
class RawSamplesTest {
    @Test
    fun threads() {
        val parsed = ThreadsParser.parse(read("pidin-F.txt"), "pidin-F.txt")
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(emptyList(), parsed.warnings)
        val processes = parsed.value.processes
        val threads = processes.flatMap { it.threads }
        assertEquals(119, threads.size)
        assertEquals(21, processes.size)
        assertEquals(STATES, threads.groupingBy { it.state }.eachCount())
        assertEquals(35, threads.count { ' ' in it.name })
        assertEquals(listOf("py Collection Thread"), threads.map { it.name }.filter { it.length == 20 })
        assertEquals(listOf(1, 2, 4, 5, 6), processes.single { it.name == "pipe" }.threads.map { it.tid })
        assertEquals(
            listOf(49157, 163853, 1),
            threads.filter { it.state == "REPLY" }.map { (it.wait as? Wait.OnProcess)?.pid },
        )
    }

    @Test
    fun channels() {
        val text = read("pidin-channels.txt")
        val parsed = ChannelsParser.parse(text, "pidin-channels.txt")
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(emptyList(), parsed.warnings)
        val channels = parsed.value.sumOf { it.channels.size }
        assertEquals(32, channels)
        assertEquals(14, parsed.value.count { it.channels.isNotEmpty() })
        assertEquals(119, parsed.rows - channels)
        assertTrue("\t\t0000000a: " in text)
        assertTrue(parsed.value.single { it.path == "system/bin/io-sock" }.channels.any { it.chid == 10 })
    }

    @Test
    fun fds() {
        val parsed = FdsParser.parse(read("pidin-fds.txt"), "pidin-fds.txt")
        assertEquals(SourceStatus.OK, parsed.status)
        assertEquals(emptyList(), parsed.warnings)
        val connections = parsed.value.flatMap { it.connections }
        assertEquals(21, parsed.value.size)
        assertEquals(238, connections.size)
        assertEquals(103, connections.count { it.fd.side })
        assertEquals(KINDS, connections.groupingBy { it.kind }.eachCount())
        assertEquals(7, connections.count { it.kind == Connection.Kind.CHANNEL && !it.fd.side })
    }

    @Test
    fun union() {
        val raw = RawCapture(
            threads = RawSource.Text(read("pidin-F.txt")),
            threadsVerbose = false,
            channels = RawSource.Text(read("pidin-channels.txt")),
            fds = RawSource.Text(read("pidin-fds.txt")),
        )
        val snapshot = SnapshotBuilder.build(raw)
        assertEquals(Sources(SourceStatus.OK, SourceStatus.OK, SourceStatus.OK), snapshot.sources)
        assertEquals(emptyList(), snapshot.warnings)
        assertEquals(29, snapshot.processes.size)
        assertEquals(21, snapshot.processes.count { it.threads.isNotEmpty() })
        // Each run of pidin over SSH has its own session, shell and pidin.
        for (name in listOf("sshd-session", "sh", "pidin")) {
            val processes = snapshot.processes.filter { it.name == name }
            assertTrue(processes.all { it.seenIn.size == 1 }, name)
            assertEquals(setOf("threads", "channels", "fds"), processes.flatMap { it.seenIn }.toSet(), name)
        }
    }

    @Test
    fun defaultFormatIsRejected() {
        val parsed = ThreadsParser.parse(read("pidin.txt"), "pidin.txt")
        assertEquals(SourceStatus.ERROR, parsed.status)
        assertTrue(parsed.warnings.single().startsWith("pidin.txt:1: unexpected header: "))
    }

    private fun read(name: String): String {
        val dir = System.getenv("IPCD_RAW_SAMPLES").orEmpty()
        assumeTrue(dir.isNotEmpty(), "IPCD_RAW_SAMPLES is not set")
        return String(Files.readAllBytes(Path.of(dir, name)), Charsets.ISO_8859_1)
    }

    private companion object {
        val STATES = mapOf(
            "RECEIVE" to 64,
            "SEM" to 17,
            "INTR" to 11,
            "SIGWAITINFO" to 11,
            "CONDVAR" to 6,
            "REPLY" to 3,
            "NANOSLEEP" to 2,
            "RUNNING" to 2,
            "READY" to 1,
            "SIGSUSPEND" to 1,
            "???" to 1,
        )
        val KINDS = mapOf(
            Connection.Kind.CHANNEL to 48,
            Connection.Kind.MOUNT to 62,
            Connection.Kind.FILE to 101,
            Connection.Kind.OTHER to 27,
        )
    }
}
