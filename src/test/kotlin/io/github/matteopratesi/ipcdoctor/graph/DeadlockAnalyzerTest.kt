// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import io.github.matteopratesi.ipcdoctor.graph.OpenReason.NO_BLOCKED_SERVER_THREAD
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.OWNER_MISSING
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.OWNER_UNKNOWN
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.PROCESS_MISSING
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.PROCESS_PARTIAL
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.RECEIVER_READY
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.SERVER_RUNNABLE
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.TARGET_UNKNOWN
import io.github.matteopratesi.ipcdoctor.graph.OpenReason.THREAD_MISSING
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.channel
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.connection
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.join
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.mutex
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.other
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.receive
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.reply
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.send
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.ThreadInfo
import io.github.matteopratesi.ipcdoctor.model.Wait
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DeadlockAnalyzerTest {
    @Test
    fun waitThatCannotBeReadIsOpen() {
        val graph = WaitGraph.of(
            snapshot(
                process(10, "a", other(1, "SEND"), other(2, "REPLY"), other(3, "MUTEX"), other(4, "JOIN")),
                process(
                    20,
                    "b",
                    // A wait of another kind than the state.
                    ThreadInfo(1, "t1", "SEND", "10", Wait.OnProcess(Wait.OnProcess.Kind.REPLY, 10)),
                    ThreadInfo(2, "t2", "MUTEX", "1", Wait.OnThread(1)),
                    ThreadInfo(3, "t3", "JOIN", "1", Wait.OnChannel(1)),
                ),
            ),
        )
        for ((pid, tid) in listOf(10 to 1, 10 to 2, 10 to 3, 10 to 4, 20 to 1, 20 to 2, 20 to 3)) {
            assertEquals(open(TARGET_UNKNOWN), graph.outcome(pid, tid), "$pid/$tid")
        }
    }

    @Test
    fun mutexOwner() {
        val graph = WaitGraph.of(
            snapshot(
                process(
                    10,
                    "a",
                    mutex(1, null, null),
                    mutex(2, 10, null),
                    mutex(3, 10, 9),
                    mutex(4, 99, 1),
                    mutex(5, 10, 6),
                    other(6, "RUNNING"),
                    mutex(7, 10, 7),
                    mutex(8, 20, 1),
                ),
                process(20, "b", other(1, "NANOSLEEP")),
            ),
        )
        assertEquals(open(OWNER_UNKNOWN), graph.outcome(10, 1))
        assertEquals(open(OWNER_UNKNOWN), graph.outcome(10, 2))
        assertEquals(open(OWNER_MISSING), graph.outcome(10, 3))
        assertEquals(open(OWNER_MISSING), graph.outcome(10, 4))
        assertEquals(to(graph, 10, 6), graph.outcome(10, 5))
        // Taken again by its owner.
        assertEquals(to(graph, 10, 7), graph.outcome(10, 7))
        assertEquals(to(graph, 20, 1), graph.outcome(10, 8))
    }

    @Test
    fun joinedThread() {
        val graph = WaitGraph.of(snapshot(process(10, "a", join(1, 2), other(2, "NANOSLEEP"), join(3, 9))))
        assertEquals(to(graph, 10, 2), graph.outcome(10, 1))
        assertEquals(open(THREAD_MISSING), graph.outcome(10, 3))
    }

    @Test
    fun waitOnAThreadOfAPartialProcess() {
        val graph = WaitGraph.of(
            snapshot(
                process(
                    10,
                    "a",
                    other(1, "MUTEX"),
                    mutex(2, 10, null),
                    mutex(3, 10, 4),
                    join(4, 3),
                    mutex(5, 10, 9),
                    join(6, 9),
                ).copy(partial = true),
                process(20, "b", mutex(1, 10, 3), mutex(2, 50, 1), mutex(3, 20, 9), join(4, 9)),
                ProcessInfo(50, "", seenIn = listOf("threads"), partial = true),
            ),
        )
        // Rules 1 and 2 come first: the wait does not name a process.
        assertEquals(open(TARGET_UNKNOWN), graph.outcome(10, 1))
        assertEquals(open(OWNER_UNKNOWN), graph.outcome(10, 2))
        // Rule 3 comes before owner-missing and thread-missing.
        for (tid in 3..6) assertEquals(open(PROCESS_PARTIAL), graph.outcome(10, tid), "$tid")
        assertEquals(open(PROCESS_PARTIAL), graph.outcome(20, 1))
        assertEquals(open(PROCESS_PARTIAL), graph.outcome(20, 2))
        assertEquals(open(OWNER_MISSING), graph.outcome(20, 3))
        assertEquals(open(THREAD_MISSING), graph.outcome(20, 4))
    }

    @Test
    fun serverMissingOrPartial() {
        val onlyInChannels = ProcessInfo(30, "c", seenIn = listOf("channels"), channels = listOf(channel(1)))
        val partial = process(40, "d", reply(1, 10)).copy(partial = true)
        val partialWithoutThreads = ProcessInfo(50, "", seenIn = listOf("threads"), partial = true)
        val graph = WaitGraph.of(
            snapshot(
                process(10, "a", send(1, 99), send(2, 30), reply(3, 40), reply(4, 50)),
                onlyInChannels,
                partial,
                partialWithoutThreads,
            ),
        )
        assertEquals(open(PROCESS_MISSING), graph.outcome(10, 1))
        assertEquals(open(PROCESS_MISSING), graph.outcome(10, 2))
        assertEquals(open(PROCESS_PARTIAL), graph.outcome(10, 3))
        assertEquals(open(PROCESS_PARTIAL), graph.outcome(10, 4))
    }

    @Test
    fun runnableServerThread() {
        for (state in listOf("RUNNING", "READY")) {
            val graph = WaitGraph.of(
                snapshot(
                    process(10, "client", send(1, 20, chid = 1), reply(2, 20)),
                    process(20, "server", reply(1, 10), other(2, state)),
                ),
            )
            assertEquals(open(SERVER_RUNNABLE), graph.outcome(10, 1), state)
            assertEquals(open(SERVER_RUNNABLE), graph.outcome(10, 2), state)
        }
    }

    @Test
    fun receiverOnTheChannelOfASend() {
        val client = process(10, "client", send(1, 20, chid = 1))
        val pool = process(20, "server", reply(1, 10), receive(2, 1))
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(client, pool)).outcome(10, 1))
        // A receiver on another channel does not take the message.
        val elsewhere = process(20, "server", reply(1, 10), receive(2, 2))
        val graph = WaitGraph.of(snapshot(client, elsewhere))
        assertEquals(Outcome.ToProcess(graph.process(20) ?: -1), graph.outcome(10, 1))
        // A receiver without a chid may be on the channel.
        val unknown = process(20, "server", reply(1, 10), receive(2, null))
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(client, unknown)).outcome(10, 1))
    }

    @Test
    fun channelOfASendFromTheQueues() {
        val client = process(10, "client", send(1, 20))
        val server = process(20, "server", reply(1, 10), receive(2, 2))
        val queues = server.copy(channels = listOf(channel(1, sendQ = 1), channel(2, sendQ = 0)))
        assertTrue(WaitGraph.of(snapshot(client, queues)).outcome(10, 1) is Outcome.ToProcess)
        // Without data on the channels, any thread in RECEIVE may take the message.
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(client, server)).outcome(10, 1))
        val failed = snapshot(client, queues, channels = SourceStatus.ERROR)
        assertEquals(open(RECEIVER_READY), WaitGraph.of(failed).outcome(10, 1))
        // No channel with messages in the queue: the channel is not known.
        val empty = server.copy(channels = listOf(channel(1), channel(2)))
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(client, empty)).outcome(10, 1))
    }

    @Test
    fun channelsWithALineLeftOutDoNotNarrowTheChannelOfASend() {
        // A thread of the server is in RECEIVE on channel 2, whose line was left out.
        val client = process(10, "client", send(1, 20))
            .copy(connections = listOf(connection(1, 20, 1), connection(2, 20, 2)))
        val server = process(20, "server", reply(1, 10), receive(2, 2))
        val read = server.copy(channels = listOf(channel(1, sendQ = 1)))
        val partial = snapshot(client, read, channels = SourceStatus.PARTIAL)
        assertEquals(open(RECEIVER_READY), WaitGraph.of(partial).outcome(10, 1))
        assertEquals(emptyList(), DeadlockAnalyzer.analyze(partial).cycles)
        // With every line read, channel 2 has no message: the SEND is on 1, and the two waits are a cycle.
        val whole = snapshot(client, server.copy(channels = listOf(channel(1, sendQ = 1), channel(2))))
        assertTrue(WaitGraph.of(whole).outcome(10, 1) is Outcome.ToProcess)
        assertEquals(1, DeadlockAnalyzer.analyze(whole).cycles.size)
    }

    @Test
    fun channelOfASendNarrowedByTheConnections() {
        val server = process(20, "server", reply(1, 10), receive(2, 2))
            .copy(channels = listOf(channel(1, sendQ = 1), channel(2, sendQ = 1)))
        val client = process(10, "client", send(1, 20))
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(client, server)).outcome(10, 1))
        val connected = client.copy(connections = listOf(connection(1, 20, 1)))
        assertTrue(WaitGraph.of(snapshot(connected, server)).outcome(10, 1) is Outcome.ToProcess)
        // Connections are not read from a failed fds.txt, nor when a chid is not known.
        val noFds = snapshot(connected, server, fds = SourceStatus.TIMEOUT)
        assertEquals(open(RECEIVER_READY), WaitGraph.of(noFds).outcome(10, 1))
        val unknownChid = client.copy(connections = listOf(connection(1, 20, 1), connection(2, 20, null)))
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(unknownChid, server)).outcome(10, 1))
        // Connections to channels without messages narrow nothing.
        val other = client.copy(connections = listOf(connection(1, 20, 3)))
        assertEquals(open(RECEIVER_READY), WaitGraph.of(snapshot(other, server)).outcome(10, 1))
    }

    @Test
    fun fdsWithALineLeftOutDoNotNarrowTheChannelOfASend() {
        // A thread of the server is in RECEIVE on channel 2. The connection of the client to it was left out.
        val server = process(20, "server", reply(1, 10), receive(2, 2))
            .copy(channels = listOf(channel(1, sendQ = 1), channel(2, sendQ = 1)))
        val client = process(10, "client", send(1, 20)).copy(connections = listOf(connection(1, 20, 1)))
        val partial = snapshot(client, server, fds = SourceStatus.PARTIAL)
        assertEquals(open(RECEIVER_READY), WaitGraph.of(partial).outcome(10, 1))
        assertEquals(emptyList(), DeadlockAnalyzer.analyze(partial).cycles)
        // With every line read, the client is connected only to channel 1: the two waits are a cycle.
        val whole = snapshot(client, server)
        assertTrue(WaitGraph.of(whole).outcome(10, 1) is Outcome.ToProcess)
        assertEquals(1, DeadlockAnalyzer.analyze(whole).cycles.size)
    }

    @Test
    fun sendToItsOwnChannel() {
        val alone = WaitGraph.of(snapshot(process(10, "a", send(1, 10, chid = 1))))
        assertEquals(to(alone, 10, 1), alone.outcome(10, 1))
        val withSleeper = WaitGraph.of(snapshot(process(10, "a", send(1, 10, chid = 1), other(2, "NANOSLEEP"))))
        assertEquals(open(NO_BLOCKED_SERVER_THREAD), withSleeper.outcome(10, 1))
    }

    @Test
    fun replyOnItsOwnProcess() {
        // A thread does not end its own wait.
        val graph = WaitGraph.of(snapshot(process(10, "a", reply(1, 10), other(2, "NANOSLEEP"))))
        assertEquals(open(NO_BLOCKED_SERVER_THREAD), graph.outcome(10, 1))
        val blocked = WaitGraph.of(snapshot(process(10, "a", reply(1, 10), mutex(2, 10, 2))))
        assertEquals(Outcome.ToProcess(0), blocked.outcome(10, 1))
    }

    @Test
    fun serverWithoutBlockedThreads() {
        val graph = WaitGraph.of(
            snapshot(
                process(10, "client", send(1, 20, chid = 1), reply(2, 20)),
                process(20, "server", other(1, "NANOSLEEP"), receive(2, 2)),
            ),
        )
        assertEquals(open(NO_BLOCKED_SERVER_THREAD), graph.outcome(10, 1))
        assertEquals(open(NO_BLOCKED_SERVER_THREAD), graph.outcome(10, 2))
    }

    @Test
    fun collector() {
        val graph = WaitGraph.of(
            snapshot(
                process(1, "procnto-smp-instr", receive(1, 1)),
                process(100, "pidin", reply(1, 1)),
                process(200, "pidin", mutex(1, 200, 2), mutex(2, 200, 1)),
                process(300, "pidin", reply(1, 10)),
                process(400, "pidin2", reply(1, 1)),
                process(10, "a", other(1, "NANOSLEEP")),
            ),
        )
        assertEquals(Outcome.Collector, graph.outcome(100, 1))
        assertEquals(to(graph, 200, 2), graph.outcome(200, 1))
        assertEquals(open(NO_BLOCKED_SERVER_THREAD), graph.outcome(300, 1))
        assertEquals(open(NO_BLOCKED_SERVER_THREAD), graph.outcome(400, 1))
    }

    @Test
    fun statesThatAreNotFollowed() {
        val states = listOf("RECEIVE", "MQ_SEND", "???", "STOPPED", "DEAD", "CONDVAR", "SEM", "NEW_STATE", "send")
        val threads = states.mapIndexed { i, s -> other(i + 1, s) }.toTypedArray()
        val graph = WaitGraph.of(snapshot(process(10, "a", *threads)))
        assertEquals(List(states.size) { Outcome.Free }, graph.outcomes)
    }

    @Test
    fun edgesGrowLinearly() {
        val waiters = 50_000
        val server = process(20, "server", *Array(waiters) { mutex(it + 1, 30, 1) })
        val clients = process(10, "clients", *Array(waiters) { reply(it + 1, 20) })
        val graph = WaitGraph.of(snapshot(clients, server, process(30, "owner", reply(1, 20))))
        assertEquals(2 * waiters + 1, graph.nodes.size)
        assertTrue(graph.edgeCount <= 2 * graph.nodes.size, "${graph.edgeCount} edges")
    }

    @Test
    fun nothingBlocked() {
        val idle = snapshot(process(10, "a", other(1, "RUNNING"), receive(2, 1), other(3, "NANOSLEEP")))
        for (snapshot in listOf(snapshot(), idle)) {
            val analysis = DeadlockAnalyzer.analyze(snapshot)
            assertEquals(emptyList(), analysis.waits)
            assertEquals(emptyList(), analysis.cycles)
            assertEquals(emptyList(), analysis.warnings)
        }
    }

    @Test
    fun poolWithALiveWorker() {
        val client = process(10, "client", send(1, 20, chid = 1))
        val receiving = analyze(client, process(20, "server", reply(1, 10), receive(2, 1)))
        assertEquals(emptyList(), receiving.cycles)
        assertEquals(mapOf("10/1" to "receiver-ready", "20/1" to "resolver-live"), receiving.open())
        val ready = analyze(client, process(20, "server", reply(1, 10), other(2, "READY")))
        assertEquals(emptyList(), ready.cycles)
        assertEquals(mapOf("10/1" to "server-runnable", "20/1" to "resolver-live"), ready.open())
    }

    @Test
    fun channelWithoutReceivers() {
        val elsewhere = process(20, "server", reply(1, 10), receive(2, 2))
        val withChid = analyze(process(10, "client", send(1, 20, chid = 1)), elsewhere)
        assertEquals(listOf(listOf("10/1", "20/1")), withChid.cycleIds())
        val client = process(10, "client", send(1, 20))
        val queues = elsewhere.copy(channels = listOf(channel(1, sendQ = 1), channel(2)))
        val fromQueues = analyze(client, queues)
        assertEquals(listOf(listOf("10/1", "20/1")), fromQueues.cycleIds())
        assertEquals(Target(20, "server", chid = 1, sendQ = 1, receiveQ = 0, replyQ = 0), fromQueues.wait(10, 1).on)
        assertEquals(emptyList(), analyze(client, elsewhere).cycles)
        val anywhere = process(20, "server", reply(1, 10), receive(2, null))
            .copy(channels = listOf(channel(1, sendQ = 1), channel(2)))
        assertEquals(emptyList(), analyze(client, anywhere).cycles)
    }

    @Test
    fun channelNarrowedByTheConnections() {
        val server = process(20, "server", reply(1, 10), receive(2, 2))
            .copy(channels = listOf(channel(1, sendQ = 1), channel(2, sendQ = 1)))
        val client = process(10, "client", send(1, 20))
        assertEquals(mapOf("10/1" to "receiver-ready", "20/1" to "resolver-live"), analyze(client, server).open())
        assertEquals(null, analyze(client, server).wait(10, 1).on?.chid)
        val connected = analyze(client.copy(connections = listOf(connection(3, 20, 1))), server)
        assertEquals(listOf(listOf("10/1", "20/1")), connected.cycleIds())
        assertEquals(1, connected.wait(10, 1).on?.chid)
    }

    @Test
    fun cycleOfASendToItsOwnChannel() {
        val alone = analyze(process(10, "a", send(1, 10, chid = 1)))
        assertEquals(listOf(listOf("10/1")), alone.cycleIds())
        assertEquals(
            listOf(
                "a thread 1 sends to its own process, which has no other thread.",
                "This thread stays blocked until its process is stopped.",
            ),
            alone.cycles.single().explanation,
        )
        val withSleeper = analyze(process(10, "a", send(1, 10, chid = 1), other(2, "NANOSLEEP")))
        assertEquals(emptyList(), withSleeper.cycles)
        assertEquals(mapOf("10/1" to "no-blocked-server-thread"), withSleeper.open())
    }

    @Test
    fun victimOfItsOwnProcess() {
        val working = analyze(process(10, "a", reply(1, 10), other(2, "NANOSLEEP")))
        assertEquals(emptyList(), working.cycles)
        assertEquals(mapOf("10/1" to "no-blocked-server-thread"), working.open())
        val behind = analyze(process(10, "a", reply(1, 10), mutex(2, 10, 3), mutex(3, 10, 2)))
        assertEquals(listOf(listOf("10/2", "10/3")), behind.cycleIds())
        assertEquals(listOf(listOf("10/1")), behind.victimIds())
    }

    @Test
    fun mutexTakenAgainByItsOwner() {
        val analysis = analyze(process(10, "a", mutex(1, 10, 1, addr = "0x2000")))
        assertEquals(listOf(listOf("10/1")), analysis.cycleIds())
        assertEquals(
            listOf(
                "a thread 1 waits for mutex 0x2000, which it holds itself.",
                "This thread stays blocked until its process is stopped.",
            ),
            analysis.cycles.single().explanation,
        )
    }

    @Test
    fun mutexesTakenInOppositeOrders() {
        val analysis = analyze(
            process(10, "a", mutex(1, 20, 1, addr = "0x10")),
            process(20, "b", mutex(1, 10, 1, addr = "0x20")),
        )
        assertEquals(listOf(listOf("10/1", "20/1")), analysis.cycleIds())
        assertEquals(
            listOf(
                "a thread 1 waits for mutex 0x10, held by thread 1 of b (MUTEX).",
                "b thread 1 waits for mutex 0x20, held by thread 1 of a (MUTEX).",
                "These threads stay blocked until one of the processes is stopped.",
            ),
            analysis.cycles.single().explanation,
        )
        assertEquals(Target(20, "b", 1, "t1", "0x10"), analysis.wait(10, 1).on)
    }

    @Test
    fun mutexThatOthersCanRelease() {
        val analysis = analyze(
            process(10, "a", mutex(1, null, null), mutex(2, 10, 9), mutex(3, 10, 4), other(4, "NANOSLEEP")),
        )
        assertEquals(emptyList(), analysis.cycles)
        assertEquals(
            mapOf("10/1" to "owner-unknown", "10/2" to "owner-missing", "10/3" to "resolver-live"),
            analysis.open(),
        )
    }

    @Test
    fun joinedThreads() {
        val analysis = analyze(
            process(
                10,
                "a",
                join(1, 2),
                mutex(2, 10, 3),
                mutex(3, 10, 2),
                join(4, 5),
                other(5, "NANOSLEEP"),
                join(6, 99),
                join(7, 8),
                join(8, 1),
            ),
        )
        assertEquals(listOf(listOf("10/2", "10/3")), analysis.cycleIds())
        assertEquals(listOf(listOf("10/1", "10/7", "10/8")), analysis.victimIds())
        assertEquals(mapOf("10/4" to "resolver-live", "10/6" to "thread-missing"), analysis.open())
        assertEquals(Target(10, "a", 2, "t2"), analysis.wait(10, 1).on)
        assertEquals(
            listOf(
                "a thread 2 waits for mutex 0x1000, held by thread 3 (MUTEX).",
                "a thread 3 waits for mutex 0x1000, held by thread 2 (MUTEX).",
                "These threads stay blocked until the process is stopped.",
            ),
            analysis.cycles.single().explanation,
        )
    }

    @Test
    fun serverNotInTheThreadList() {
        val analysis = analyze(
            process(10, "a", send(1, 99), reply(2, 30), reply(3, 40)),
            ProcessInfo(30, "c", seenIn = listOf("channels"), channels = listOf(channel(1, replyQ = 1))),
            ProcessInfo(40, "d", seenIn = listOf("fds")),
        )
        assertEquals(
            mapOf("10/1" to "process-missing", "10/2" to "process-missing", "10/3" to "process-missing"),
            analysis.open(),
        )
        assertEquals(Target(99), analysis.wait(10, 1).on)
    }

    @Test
    fun partialServer() {
        val config = process(20, "config-srv", send(1, 10, chid = 1))
        val processes = arrayOf(
            process(10, "audio-srv", reply(1, 20, chid = 1)),
            config,
            process(30, "demo-client", reply(1, 10, chid = 1)),
        )
        assertEquals(listOf(listOf("10/1", "20/1")), analyze(*processes).cycleIds())
        processes[1] = config.copy(partial = true)
        val partial = analyze(*processes)
        assertEquals(emptyList(), partial.cycles)
        assertEquals(
            mapOf("10/1" to "process-partial", "20/1" to "resolver-live", "30/1" to "resolver-live"),
            partial.open(),
        )
    }

    @Test
    fun partialProcessOfMutexesOrJoins() {
        for (threads in listOf(arrayOf(mutex(1, 10, 2), mutex(2, 10, 1)), arrayOf(join(1, 2), join(2, 1)))) {
            val label = threads.first().state
            val whole = process(10, "a", *threads)
            assertEquals(listOf(listOf("10/1", "10/2")), analyze(whole).cycleIds(), label)
            val partial = analyze(whole.copy(partial = true))
            assertEquals(emptyList(), partial.cycles, label)
            assertEquals(mapOf("10/1" to "process-partial", "10/2" to "process-partial"), partial.open(), label)
        }
    }

    @Test
    fun partialProcessOfAMutexOwner() {
        val b = process(20, "b", mutex(1, 10, 1, addr = "0x20"))
        val processes = arrayOf(process(10, "a", mutex(1, 20, 1, addr = "0x10")), b)
        assertEquals(listOf(listOf("10/1", "20/1")), analyze(*processes).cycleIds())
        processes[1] = b.copy(partial = true)
        val partial = analyze(*processes)
        assertEquals(emptyList(), partial.cycles)
        assertEquals(mapOf("10/1" to "process-partial", "20/1" to "resolver-live"), partial.open())
        assertEquals("the thread list of b is incomplete", ThreadLine.reason(partial.wait(10, 1)))
    }

    @Test
    fun waitThatCannotBeReadReleasesItsWaiters() {
        val analysis = analyze(process(10, "a", other(1, "MUTEX"), join(2, 1)), process(20, "b", reply(1, 10)))
        assertEquals(emptyList(), analysis.cycles)
        assertEquals(
            mapOf("10/1" to "target-unknown", "10/2" to "resolver-live", "20/1" to "resolver-live"),
            analysis.open(),
        )
        assertEquals(null, analysis.wait(10, 1).on)
    }

    @Test
    fun replyToAServerAtWork() {
        val running = analyze(process(10, "a", reply(1, 20)), process(20, "b", other(1, "RUNNING"), reply(2, 10)))
        assertEquals(mapOf("10/1" to "server-runnable", "20/2" to "resolver-live"), running.open())
        val idle = analyze(process(10, "a", reply(1, 20)), process(20, "b", receive(1, 1)))
        assertEquals(mapOf("10/1" to "no-blocked-server-thread"), idle.open())
        assertEquals(emptyList(), idle.warnings)
    }

    @Test
    fun limitMutualDeferredRepliesAreReportedAsADeadlock() {
        val analysis = analyze(
            process(10, "p", reply(1, 20), receive(2, 1)),
            process(20, "q", reply(1, 10), receive(2, 1)),
        )
        assertEquals(listOf(listOf("10/1", "20/1")), analysis.cycleIds())
        assertEquals(LIMIT, analysis.cycles.single().explanation.last())
    }

    @Test
    fun limitAWorkerAtWorkIsNotSeen() {
        val analysis = analyze(process(10, "p", other(1, "NANOSLEEP"), reply(2, 20)), process(20, "q", reply(1, 10)))
        assertEquals(listOf(listOf("10/2", "20/1")), analysis.cycleIds())
        assertEquals(
            listOf(
                "p thread 2 waits for a reply from q. Threads of q in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY).",
                "q thread 1 waits for a reply from p. Threads of p in SEND, REPLY, MUTEX or JOIN: thread 2 (REPLY). " +
                    "Threads of p in other states: thread 1 (NANOSLEEP).",
                LIMIT,
            ),
            analysis.cycles.single().explanation,
        )
    }

    @Test
    fun whyNamesTheThreadsOutOfTheBlockingWaits() {
        val reply = "audio thread 1 waits for a reply from config. " +
            "Threads of config in SEND, REPLY, MUTEX or JOIN: thread 1 (SEND)."
        val send = "config thread 1 sends to audio on channel 1, and no thread of audio is in RECEIVE on it. " +
            "Threads of audio in SEND, REPLY, MUTEX or JOIN: thread 1 (REPLY)."
        // A worker of the server that the SEND goes to, or a thread in RECEIVE on another channel.
        for (thread in listOf(other(2, "NANOSLEEP"), receive(2, 2))) {
            val analysis = analyze(
                process(10, "audio", reply(1, 20, chid = 1), thread),
                process(20, "config", send(1, 10, chid = 1)),
            )
            val others = "Threads of audio in other states: thread 2 (${thread.state})."
            assertEquals(listOf(reply, "$send $others", LIMIT), analysis.cycles.single().explanation)
        }
        // A worker of the server that the REPLY waits for.
        val analysis = analyze(
            process(10, "audio", reply(1, 20, chid = 1)),
            process(20, "config", send(1, 10, chid = 1), other(2, "CONDVAR")),
        )
        assertEquals(
            listOf("$reply Threads of config in other states: thread 2 (CONDVAR).", send, LIMIT),
            analysis.cycles.single().explanation,
        )
    }

    @Test
    fun whyNamesTheChannelsOfASend() {
        val server = process(20, "s", mutex(1, 10, 1))
        val channels = listOf(1, 2, 3, 4, 5, 6, 7).map { channel(it, sendQ = 1) } + channel(8)
        val cases = listOf(
            // Without -v and without pidin channels.
            server to "a thread 1 sends to s, and no thread of s is in RECEIVE.",
            server.copy(channels = listOf(channel(3, sendQ = 1), channel(4))) to
                "a thread 1 sends to s on channel 3, and no thread of s is in RECEIVE on it.",
            server.copy(channels = channels) to
                "a thread 1 sends to s on one of channels 1, 2, 3, 4, 5 and 2 more, " +
                "and no thread of s is in RECEIVE on them.",
            // Out of order, and a chid listed twice: it counts once.
            server.copy(channels = listOf(9, 4, 7, 1, 8, 3, 6, 4).map { channel(it, sendQ = 1) }) to
                "a thread 1 sends to s on one of channels 1, 3, 4, 6, 7 and 2 more, " +
                "and no thread of s is in RECEIVE on them.",
        )
        for ((s, line) in cases) {
            val analysis = analyze(process(10, "a", send(1, 20)), s)
            assertEquals(
                listOf(
                    "$line Threads of s in SEND, REPLY, MUTEX or JOIN: thread 1 (MUTEX).",
                    "s thread 1 waits for mutex 0x1000, held by thread 1 of a (SEND).",
                    "These threads stay blocked until one of the processes is stopped.",
                ),
                analysis.cycles.single().explanation,
            )
        }
    }

    @Test
    fun whyOfASendToItsOwnProcess() {
        val analysis = analyze(process(10, "a", send(1, 10, chid = 1), mutex(2, 10, 1)))
        assertEquals(
            listOf(
                "a thread 1 sends to a on channel 1, and no thread of a is in RECEIVE on it. " +
                    "Other threads of a in SEND, REPLY, MUTEX or JOIN: thread 2 (MUTEX).",
                "a thread 2 waits for mutex 0x1000, held by thread 1 (SEND).",
                "These threads stay blocked until the process is stopped.",
            ),
            analysis.cycles.single().explanation,
        )
    }

    @Test
    fun sendThatNoThreadReceives() {
        val analysis = analyze(
            process(10, "client", send(1, 20, chid = 1), send(2, 20)),
            process(20, "server", other(1, "NANOSLEEP")),
        )
        assertEquals(emptyList(), analysis.cycles)
        assertEquals(mapOf("10/1" to "no-blocked-server-thread", "10/2" to "no-blocked-server-thread"), analysis.open())
        assertEquals(
            listOf(
                "client 10 thread 1: SEND on server 20, channel 1: no thread receives on it",
                "client 10 thread 2: SEND on server 20: no thread receives on it",
            ),
            analysis.warnings,
        )
        val many = analyze(
            process(10, "client", *Array(25) { send(it + 1, 20) }),
            process(20, "server", other(1, "NANOSLEEP")),
        )
        assertEquals(21, many.warnings.size)
        assertEquals("5 more SEND waits that no thread receives", many.warnings.last())
    }

    @Test
    fun twoCycles() {
        val analysis = analyze(
            process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1)),
            process(20, "b", mutex(1, 20, 2), mutex(2, 20, 1)),
            // Nearer to the cycle of b: two waits from the cycle of a, one from the cycle of b.
            process(30, "near-b", reply(1, 40)),
            process(40, "server", mutex(1, 70, 1), mutex(2, 20, 1)),
            process(70, "middle", mutex(1, 10, 1)),
            // As near to both: the first cycle.
            process(50, "tie", reply(1, 60)),
            process(60, "both", mutex(1, 10, 1), mutex(2, 20, 1)),
        )
        assertEquals(listOf(listOf("10/1", "10/2"), listOf("20/1", "20/2")), analysis.cycleIds())
        assertEquals(
            listOf(listOf("40/1", "50/1", "60/1", "70/1"), listOf("30/1", "40/2", "60/2")),
            analysis.victimIds(),
        )
    }

    @Test
    fun cyclesInTheOrderOfTheirFirstThread() {
        // The cycle of 10/1 and 20/3 leads to that of 20/1 and 20/2, which the search closes first.
        val analysis = analyze(
            process(20, "b", reply(3, 10), mutex(2, 20, 1), mutex(1, 20, 2)),
            process(10, "a", reply(1, 20)),
        )
        assertEquals(listOf(listOf("10/1", "20/3"), listOf("20/1", "20/2")), analysis.cycleIds())
    }

    @Test
    fun victimsInAChain() {
        val analysis = analyze(process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1), join(3, 4), join(4, 1)))
        assertEquals(listOf(listOf("10/1", "10/2")), analysis.cycleIds())
        assertEquals(listOf(listOf("10/3", "10/4")), analysis.victimIds())
        assertEquals(emptyMap(), analysis.open())
    }

    @Test
    fun noWaitsFromStatesThatAreNotFollowed() {
        val states = listOf("MQ_SEND", "???", "STOPPED", "DEAD", "NEW_STATE")
        val analysis = analyze(process(10, "a", *states.mapIndexed { i, state -> other(i + 1, state) }.toTypedArray()))
        assertEquals(emptyList(), analysis.waits)
    }

    @Test
    fun collectorIsLeftOut() {
        val analysis = analyze(
            process(1, "procnto-smp-instr", receive(1, 1)),
            process(100, "pidin", reply(1, 1)),
            process(200, "pidin", mutex(1, 200, 2), mutex(2, 200, 1)),
            process(300, "pidin", reply(1, 10)),
            process(400, "pidin2", reply(1, 1)),
            process(10, "a", other(1, "NANOSLEEP")),
        )
        assertEquals(listOf("200/1", "200/2", "300/1", "400/1"), analysis.waits.map { "${it.pid}/${it.tid}" })
        assertEquals(listOf(listOf("200/1", "200/2")), analysis.cycleIds())
    }

    @Test
    fun sameResultWhateverTheOrder() {
        val processes = listOf(
            process(30, "c", reply(2, 10), reply(1, 20)),
            process(10, "a", mutex(2, 10, 1), mutex(1, 10, 2), join(3, 1)),
            process(20, "b", send(1, 30), other(2, "NANOSLEEP")),
        )
        val analysis = analyze(*processes.toTypedArray())
        assertEquals(analysis, analyze(*processes.toTypedArray()))
        val reversed = analyze(*processes.reversed().map { it.copy(threads = it.threads.reversed()) }.toTypedArray())
        assertEquals(analysis.waits, reversed.waits)
        assertEquals(analysis.cycles, reversed.cycles)
        assertEquals(analysis.warnings, reversed.warnings)
    }

    @Test
    fun processesAndThreadsOutOfOrderOrListedTwice() {
        val graph = WaitGraph.of(
            snapshot(
                process(30, "c", other(2, "READY"), other(1, "READY"), other(2, "NANOSLEEP")),
                process(10, "a", other(1, "READY")),
                process(30, "again", other(3, "READY")),
                process(20, "b"),
            ),
        )
        // Kept once, the first time.
        assertEquals(listOf(10 to "a", 20 to "b", 30 to "c"), graph.processes.map { it.pid to it.name })
        assertEquals(
            listOf("10/1 READY", "30/1 READY", "30/2 READY"),
            graph.nodes.map { "${it.pid}/${it.tid} ${it.thread.state}" },
        )
        assertEquals(listOf(0 until 1, 1 until 1, 1 until 3), graph.processes.indices.map(graph::threadsOf))
    }

    @Test
    fun analysisGrowsLinearly() {
        val waiters = 50_000
        val analysis = analyze(
            process(10, "clients", *Array(waiters) { reply(it + 1, 20) }),
            process(20, "server", *Array(waiters) { mutex(it + 1, 30, 1) }),
            process(30, "owner", reply(1, 20)),
        )
        val cycle = analysis.cycles.single()
        assertEquals(waiters + 1, cycle.threads.size)
        assertEquals(waiters, cycle.victims.size)
        assertEquals(
            "owner thread 1 waits for a reply from server. Threads of server in SEND, REPLY, MUTEX or JOIN: " +
                "thread 1 (MUTEX), thread 2 (MUTEX), thread 3 (MUTEX), thread 4 (MUTEX), thread 5 (MUTEX) " +
                "and ${waiters - 5} more.",
            cycle.explanation.last { it.startsWith("owner") },
        )
    }

    @Test
    fun analysisWithoutExplanations() {
        val waiters = 1000
        val snapshots = listOf(
            // As in analysisGrowsLinearly.
            snapshot(
                process(10, "clients", *Array(waiters) { reply(it + 1, 20) }),
                process(20, "server", *Array(waiters) { mutex(it + 1, 30, 1) }),
                process(30, "owner", reply(1, 20)),
            ),
            // Two cycles, one with victims, and a SEND that no thread receives.
            snapshot(
                process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1)),
                process(20, "b", mutex(1, 20, 2), mutex(2, 20, 1), send(3, 40)),
                process(30, "behind", reply(1, 10), join(2, 1)),
                process(40, "server", other(1, "NANOSLEEP")),
            ),
        )
        for (snapshot in snapshots) {
            val full = DeadlockAnalyzer.analyze(snapshot)
            val bare = DeadlockAnalyzer.analyze(snapshot, explain = false)
            assertEquals(full.copy(cycles = full.cycles.map { it.copy(explanation = emptyList()) }), bare)
            assertEquals(full.cycles.sumOf { it.threads.size + 1 }, full.cycles.sumOf { it.explanation.size })
        }
    }

    @Test
    fun longChainOfJoins() {
        // Thread k joins thread k + 1; the last two wait for each other's mutex.
        val count = 100_000
        val threads = Array(count) {
            when (it + 1) {
                count - 1 -> mutex(count - 1, 10, count)
                count -> mutex(count, 10, count - 1)
                else -> join(it + 1, it + 2)
            }
        }
        val analysis = analyze(process(10, "a", *threads))
        assertEquals(listOf(listOf("10/${count - 1}", "10/$count")), analysis.cycleIds())
        assertTrue(analysis.cycles.single().victims.size >= count - 2)
    }

    @Test
    fun largestPidAndTid() {
        val max = Int.MAX_VALUE
        val analysis = analyze(process(max, "a", mutex(max - 1, max, max), mutex(max, max, max - 1)))
        assertEquals(listOf(listOf("$max/${max - 1}", "$max/$max")), analysis.cycleIds())
    }

    private fun analyze(vararg processes: ProcessInfo): Analysis = DeadlockAnalyzer.analyze(snapshot(*processes))

    private fun Analysis.open(): Map<String, String?> =
        waits.filter { it.open != null }.associate { "${it.pid}/${it.tid}" to it.open }

    private fun Analysis.cycleIds() = cycles.map { cycle -> cycle.threads.map { "${it.pid}/${it.tid}" } }

    private fun Analysis.victimIds() = cycles.map { cycle -> cycle.victims.map { "${it.pid}/${it.tid}" } }

    private fun Analysis.wait(pid: Int, tid: Int) = waits.single { it.pid == pid && it.tid == tid }

    private fun WaitGraph.outcome(pid: Int, tid: Int): Outcome =
        outcomes[node(pid, tid) ?: error("no thread $pid/$tid")]

    private fun to(graph: WaitGraph, pid: Int, tid: Int) = Outcome.ToThread(graph.node(pid, tid) ?: -1)

    private fun open(reason: OpenReason) = Outcome.Open(reason)

    private companion object {
        const val LIMIT = "Threads in other states are not followed and may still end a wait: " +
            "see the limits in docs/MODEL.md."
    }
}
