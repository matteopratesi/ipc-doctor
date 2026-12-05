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
        val graph = WaitGraph.of(snapshot(process(10, "a", *states.mapIndexed { i, s -> other(i + 1, s) }.toTypedArray())))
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

    private fun WaitGraph.outcome(pid: Int, tid: Int): Outcome =
        outcomes[node(pid, tid) ?: error("no thread $pid/$tid")]

    private fun to(graph: WaitGraph, pid: Int, tid: Int) = Outcome.ToThread(graph.node(pid, tid) ?: -1)

    private fun open(reason: OpenReason) = Outcome.Open(reason)
}
