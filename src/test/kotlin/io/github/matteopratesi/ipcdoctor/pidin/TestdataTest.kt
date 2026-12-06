// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ChannelInfo
import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.Connection
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus.OK
import io.github.matteopratesi.ipcdoctor.model.Sources
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind.REPLY
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind.SEND
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The captures in testdata/pidin, read with and without threads-v.txt. */
class TestdataTest {
    @Test
    fun everyScenarioIsCounted() {
        val dirs = Files.list(TESTDATA).use { list ->
            list.filter { Files.isDirectory(it) }.map { "${it.fileName}" }.toList()
        }
        assertEquals(COUNTS.keys, dirs.toSet())
    }

    @Test
    fun countsAreTheSameWithAndWithoutVerboseThreads() {
        for ((scenario, expected) in COUNTS) {
            for (verbose in listOf(true, false)) {
                val label = "$scenario, preferVerbose $verbose"
                val snapshot = snapshot(scenario, verbose)
                assertEquals(emptyList(), snapshot.warnings, label)
                assertEquals(Sources(OK, OK, OK), snapshot.sources, label)
                assertEquals(verbose && scenario != "baseline-idle", snapshot.threadsVerbose, label)
                assertEquals(expected, counts(snapshot), label)
            }
        }
    }

    @Test
    fun msgDeadlock() {
        for (verbose in listOf(true, false)) {
            val snapshot = snapshot("msg-deadlock", verbose)
            val audio = snapshot.process(6508566)
            val config = snapshot.process(6524951)
            val client = snapshot.process(6541336)
            assertEquals(listOf("audio-srv", "config-srv", "demo-client"), listOf(audio.name, config.name, client.name))
            assertEquals(listOf("rx-0", "rx-0", "main"), listOf(audio, config, client).map { it.threads.single().name })
            val waits = listOf(audio, config, client).map { it.threads.single().wait }
            if (verbose) {
                assertEquals(
                    listOf(
                        Wait.OnProcess(REPLY, 6524951, "config-srv", ConnId(2, true), 1, ConnId(1, true)),
                        Wait.OnProcess(SEND, 6508566, "audio-srv", ConnId(1, true), 1, ConnId(1, true)),
                        Wait.OnProcess(REPLY, 6508566, "audio-srv", ConnId(1, true), 1, ConnId(2, true)),
                    ),
                    waits,
                )
            } else {
                assertEquals(
                    listOf(
                        Wait.OnProcess(REPLY, 6524951),
                        Wait.OnProcess(SEND, 6508566),
                        Wait.OnProcess(REPLY, 6508566),
                    ),
                    waits,
                )
            }
            assertEquals(listOf(ChannelInfo(1, 0x4a, 0, 1, 0, 1, "-")), audio.channels)
            assertEquals(listOf(ChannelInfo(1, 0x4a, 0, 0, 0, 1, "-")), config.channels)
            assertEquals(
                listOf(ConnId(2, true) to 6524951, ConnId(1, true) to 6508566, ConnId(1, true) to 6508566),
                listOf(audio, config, client).map { process -> process.demoChannel().let { it.fd to it.serverPid } },
            )
            assertEquals("<config-srv>:1", audio.demoChannel().raw)
        }
    }

    @Test
    fun mutexDeadlock() {
        for (verbose in listOf(true, false)) {
            val demo = snapshot("mutex-deadlock", verbose).process(7000086)
            // Without -v the values fill the column: the count at their end may be cut.
            val count = if (verbose) 0 else null
            assertEquals(
                listOf(
                    "main" to Wait.OnThread(2),
                    "worker-ab" to Wait.OnMutex("0x560d0cb010", 7000086, 3, count),
                    "0123456789abcdefghij" to Wait.OnMutex("0x560d0cb008", 7000086, 2, count),
                ),
                demo.threads.map { it.name to it.wait },
            )
            assertEquals(emptyList(), demo.channels)
        }
    }

    @Test
    fun mixedDeadlock() {
        for (verbose in listOf(true, false)) {
            val snapshot = snapshot("mixed-deadlock", verbose)
            val audio = snapshot.process(7450646)
            assertEquals(listOf("rx-0", "rx-1", "rx-2"), audio.threads.map { it.name })
            assertEquals(listOf("rx-0"), snapshot.process(7467031).threads.map { it.name })
            assertEquals(listOf("main"), snapshot.process(7483416).threads.map { it.name })
            val (mutex, receive, reply) = audio.threads.map { it.wait }
            assertEquals(Wait.OnMutex("0x330b4be008", 7450646, 3, if (verbose) 0 else null), mutex)
            assertEquals(Wait.OnChannel(1), receive)
            assertEquals(7467031, (reply as? Wait.OnProcess)?.pid)
            assertEquals(7450646, snapshot.process(7467031).replyTarget())
            assertEquals(7450646, snapshot.process(7483416).replyTarget())
            assertEquals(listOf(ChannelInfo(1, 0x4a, 0, 0, 1, 2, "-")), audio.channels)
            assertEquals(listOf(ChannelInfo(1, 0x4a, 0, 0, 0, 1, "-")), snapshot.process(7467031).channels)
        }
    }

    @Test
    fun slowChain() {
        for (verbose in listOf(true, false)) {
            val snapshot = snapshot("slow-chain", verbose)
            assertEquals(6000662, snapshot.process(6033432).replyTarget())
            val audio = snapshot.process(6000662)
            assertEquals(listOf("main"), snapshot.process(6033432).threads.map { it.name })
            assertEquals(listOf("rx-0", "rx-1"), audio.threads.map { it.name })
            assertEquals(Wait.OnChannel(1), audio.threads.single { it.tid == 1 }.wait)
            assertEquals(6017047, (audio.threads.single { it.tid == 2 }.wait as? Wait.OnProcess)?.pid)
            assertEquals(ThreadInfo(1, "rx-0", "NANOSLEEP"), snapshot.process(6017047).threads.single())
        }
    }

    @Test
    fun okIdle() {
        for (verbose in listOf(true, false)) {
            val snapshot = snapshot("ok-idle", verbose)
            for (pid in listOf(5537814, 5554199)) {
                val rx0 = snapshot.process(pid).threads.single { it.tid == 1 }
                assertEquals(ThreadInfo(1, "rx-0", "RECEIVE", "1", Wait.OnChannel(1)), rx0)
            }
            val states = snapshot.processes.flatMap { process -> process.threads.map { process.name to it.state } }
            assertTrue(states.none { it.second in setOf("SEND", "MUTEX", "JOIN") })
            assertEquals(listOf("pidin" to "REPLY"), states.filter { it.second == "REPLY" })
            // pidin is in every file, with a different pid each time.
            assertEquals(1, snapshot.processes.single { it.name == "pidin" && it.threads.isNotEmpty() }.replyTarget())
        }
    }

    @Test
    fun baselineIdleThreads() {
        val snapshot = snapshot("baseline-idle", true)
        val threads = snapshot.processes.flatMap { process -> process.threads.map { process to it } }
        assertEquals(
            listOf(listOf(57351, 1, 49157), listOf(798738, 1, 163853), listOf(802837, 1, 1)),
            threads.filter { it.second.state == "REPLY" }.map { (process, thread) ->
                listOf(process.pid, thread.tid, thread.target())
            },
        )
        assertTrue(threads.none { it.second.state in setOf("SEND", "MUTEX", "JOIN") })
        val sems = threads.filter { it.second.state == "SEM" }
        assertEquals(17, sems.size)
        assertEquals("io-sock" to 3, sems.first().let { (process, thread) -> process.name to thread.tid })
        assertEquals(Wait.OnSync(Wait.OnSync.Kind.SEM, "0x3f5e55f1d8"), sems.first().second.wait)
        assertEquals(3, threads.count { it.second.state == "CONDVAR" })
        assertEquals("???", snapshot.process(1).threads.single { it.tid == 8 }.state)
        val entropy = threads.filter { it.second.name == "py Collection Thread" }
        assertEquals(listOf("random"), entropy.map { it.first.name })
        assertEquals(listOf(1, 2, 4, 5, 6), snapshot.processes.single { it.name == "pipe" }.threads.map { it.tid })
    }

    @Test
    fun baselineIdleChannelsAndFds() {
        val snapshot = snapshot("baseline-idle", true)
        assertEquals(1, snapshot.process(49157).channels.single { it.chid == 1 }.replyQ)
        val ioSock = snapshot.processes.single { it.name == "io-sock" }
        assertEquals(0x1101L, ioSock.channels.single { it.chid == 10 }.flags)
        val fd4 = ioSock.connections.single { it.fd == ConnId(4, false) }
        assertEquals(listOf(Connection.Kind.CHANNEL, "procnto", 1), listOf(fd4.kind, fd4.serverName, fd4.chid))
        val dhcpcd = snapshot.processes.single { it.name == "dhcpcd" }.connections.single { it.fd == ConnId(1, false) }
        assertEquals(listOf(Connection.Kind.OTHER, "UDS SEQ"), listOf(dhcpcd.kind, dhcpcd.target))
        val single = snapshot.processes.filter { it.seenIn.size == 1 }
        assertEquals(12, single.size)
        assertEquals(
            listOf("pidin", "sh", "sshd-session", "sshd-session"),
            single.groupBy { it.seenIn }.values.map { group -> group.map { it.name }.sorted() }.distinct().single(),
        )
        assertEquals(listOf(4, 4, 4), single.groupBy { it.seenIn }.values.map { it.size })
    }

    @Test
    fun mutexDeadlockWithLongPids() {
        val plain = snapshot("mutex-deadlock-long-pid", false)
        val verbose = snapshot("mutex-deadlock-long-pid", true)
        assertEquals(
            listOf(Wait.OnMutex("0x4b05a42010", 11272214, 3), Wait.OnMutex("0x4b05a42008", 11272214, 2)),
            plain.process(11272214).threads.drop(1).map { it.wait },
        )
        assertEquals(
            listOf(Wait.OnMutex("0x4b05a42010", 11272214, 3, 0), Wait.OnMutex("0x4b05a42008", 11272214, 2, 0)),
            verbose.process(11272214).threads.drop(1).map { it.wait },
        )
        assertEquals(
            Wait.OnProcess(REPLY, 49157, "devc-ser8250", ConnId(0, false), 1, ConnId(3, true)),
            verbose.process(57351).threads.single().wait,
        )
        for (snapshot in listOf(plain, verbose)) {
            val demo = snapshot.process(11272214)
            assertEquals(listOf("main", "worker-ab", "0123456789abcdefghij"), demo.threads.map { it.name })
            assertEquals(Wait.OnThread(2), demo.threads.first().wait)
            assertEquals(49157, snapshot.process(57351).replyTarget())
            assertEquals(1, snapshot.processes.single { it.name == "pidin" && it.threads.isNotEmpty() }.replyTarget())
            assertTrue(snapshot.warnings.isEmpty())
        }
    }

    @Test
    fun verboseWaitsWithLongPids() {
        val msg = snapshot("msg-deadlock-long-pid", true)
        assertEquals(
            listOf(
                Wait.OnProcess(REPLY, 20787223, "config-srv", ConnId(2, true), 1, ConnId(1, true)),
                Wait.OnProcess(SEND, 20762646, "audio-srv", ConnId(1, true), 1, ConnId(1, true)),
                Wait.OnProcess(REPLY, 20762646, "audio-srv", ConnId(1, true), 1, ConnId(2, true)),
            ),
            listOf(20762646, 20787223, 20811800).map { msg.process(it).threads.single().wait },
        )
        val mixed = snapshot("mixed-deadlock-long-pid", true)
        assertEquals(
            listOf(
                Wait.OnMutex("0x3b627f0008", 21487638, 3, 0),
                Wait.OnChannel(1),
                Wait.OnProcess(REPLY, 21512215, "config-srv", ConnId(2, true), 1, ConnId(1, true)),
            ),
            mixed.process(21487638).threads.map { it.wait },
        )
        assertEquals(
            listOf(
                Wait.OnProcess(REPLY, 21487638, "audio-srv", ConnId(1, true), 1, ConnId(1, true)),
                Wait.OnProcess(REPLY, 21487638, "audio-srv", ConnId(1, true), 1, ConnId(2, true)),
            ),
            listOf(21512215, 21536792).map { mixed.process(it).threads.single().wait },
        )
        // Without -v the MUTEX value is cut after "#": the count is missing.
        assertEquals(
            Wait.OnMutex("0x3b627f0008", 21487638, 3),
            snapshot("mixed-deadlock-long-pid", false).process(21487638).threads.first().wait,
        )
    }

    @Test
    fun demoProcessesAgreeWithAndWithoutVerboseThreads() {
        for (scenario in COUNTS.keys - "baseline-idle") {
            assertEquals(demoWaits(snapshot(scenario, true)), demoWaits(snapshot(scenario, false)), scenario)
        }
    }

    private fun demoWaits(snapshot: Snapshot): List<List<Any?>> = snapshot.processes
        .filter { it.name in DEMOS }
        .flatMap { process -> process.threads.map { listOf(process.pid, it.tid, it.state, it.target()) } }

    // The pid a thread waits on, the owner of its mutex, or the rest of its wait.
    private fun ThreadInfo.target(): Any? = when (val blocked = wait) {
        is Wait.OnProcess -> blocked.pid
        is Wait.OnMutex -> listOf(blocked.addr, blocked.ownerPid, blocked.ownerTid)
        else -> blocked
    }

    private fun ProcessInfo.replyTarget(): Int? =
        (threads.single { it.state == "REPLY" }.wait as? Wait.OnProcess)?.pid

    // The connection to another demo process, not to procnto.
    private fun ProcessInfo.demoChannel(): Connection =
        connections.single { it.kind == Connection.Kind.CHANNEL && it.serverPid != 1 }

    private fun Snapshot.process(pid: Int): ProcessInfo = processes.single { it.pid == pid }

    private fun snapshot(scenario: String, verbose: Boolean): Snapshot =
        SnapshotBuilder.build(CaptureDir.read(TESTDATA.resolve(scenario), preferVerbose = verbose))

    // Threads | processes with threads | processes | threads with a wait | channels |
    // connections: CHANNEL / FILE / MOUNT / OTHER | side channels.
    private fun counts(snapshot: Snapshot): String {
        val processes = snapshot.processes
        val threads = processes.flatMap { it.threads }
        val connections = processes.flatMap { it.connections }
        val kinds = Connection.Kind.entries.joinToString(" / ") { kind -> "${connections.count { it.kind == kind }}" }
        return listOf(
            threads.size,
            processes.count { it.threads.isNotEmpty() },
            processes.size,
            threads.count { it.wait != null },
            processes.sumOf { it.channels.size },
            "${connections.size}: $kinds",
            connections.count { it.fd.side },
        ).joinToString(" | ")
    }

    private companion object {
        val TESTDATA: Path = Path.of(System.getProperty("ipcd.testdata", "testdata/pidin"))
        val DEMOS = setOf("audio-srv", "config-srv", "demo-client", "mutex-demo")
        val COUNTS = mapOf(
            "baseline-idle" to "80 | 12 | 20 | 57 | 15 | 133: 17 / 70 / 21 / 25 | 37",
            "ok-idle" to "23 | 4 | 6 | 14 | 3 | 42: 6 / 34 / 0 / 2 | 6",
            "slow-chain" to "25 | 5 | 7 | 15 | 3 | 49: 9 / 38 / 0 / 2 | 9",
            "msg-deadlock" to "24 | 5 | 7 | 15 | 3 | 50: 10 / 38 / 0 / 2 | 10",
            "mutex-deadlock" to "24 | 3 | 5 | 15 | 1 | 34: 3 / 29 / 0 / 2 | 3",
            "mixed-deadlock" to "26 | 5 | 7 | 17 | 3 | 50: 10 / 38 / 0 / 2 | 10",
            "mutex-deadlock-long-pid" to "28 | 5 | 7 | 17 | 2 | 47: 6 / 37 / 2 / 2 | 8",
            "msg-deadlock-long-pid" to "25 | 5 | 7 | 16 | 3 | 50: 10 / 37 / 0 / 3 | 10",
            "mixed-deadlock-long-pid" to "27 | 5 | 7 | 18 | 3 | 50: 10 / 37 / 0 / 3 | 10",
        )
    }
}
