// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.graph.DeadlockAnalyzer
import io.github.matteopratesi.ipcdoctor.graph.DeadlockTracker
import io.github.matteopratesi.ipcdoctor.graph.Explainer
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.join
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.mutex
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.other
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.process
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.receive
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.reply
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.send
import io.github.matteopratesi.ipcdoctor.graph.Synthetic.snapshot
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.RawCapture
import io.github.matteopratesi.ipcdoctor.pidin.RawSource
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.nio.file.Path
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ViewModelTest {
    @Test
    fun eachScenario() {
        for ((scenario, cycles) in SCENARIOS) {
            val state = Views(1).add(capture(scenario))
            assertEquals(if (cycles == 0) Status.OK else Status.DEADLOCK, state.status, scenario)
            assertEquals(cycles, state.cycles.size, scenario)
            val headline = if (cycles == 0) "OK: no deadlock" else "DEADLOCK: 1 cycle, confirmed in 1 sample"
            assertEquals(headline, state.headline, scenario)
            assertFalse(state.stale, scenario)
            assertInvariants(state, scenario)
            // Each edge is open, in a cycle or behind one.
            val marks = setOf("deadlock", "victim", "unconfirmed", "open")
            assertEquals(emptyList(), state.graph.edges.filter { classes(it.classes).none(marks::contains) }, scenario)
        }
    }

    @Test
    fun msgDeadlock() {
        val state = Views(1).add(capture("msg-deadlock"))
        assertEquals(
            listOf("audio-srv 6508566", "config-srv 6524951", "demo-client 6541336"),
            state.graph.nodes.filter { "process" in classes(it.classes) && "idle" !in classes(it.classes) }
                .map { it.data.label },
        )
        val edges = mapOf(
            "w-6508566-1-p-6524951" to "reply deadlock",
            "w-6524951-1-p-6508566" to "send deadlock",
            "w-6541336-1-p-6508566" to "reply victim",
        )
        assertEquals(edges, state.graph.edges.associate { it.data.id to it.classes })
        assertEquals("process idle", node(state, "p-1").classes)
        assertEquals("process deadlock", node(state, "p-6508566").classes)
        assertEquals("process victim below", node(state, "p-6541336").classes)
        assertEquals("thread deadlock", node(state, "t-6508566-1").classes)
        assertEquals(emptyList(), state.graph.nodes.filter { "pidin" in it.data.label })
        // A box for each process of the default view, the first one at the top, the titles of the two
        // others under them; its only thread at its centre.
        val boxes = listOf("p-6508566", "p-6524951", "p-6541336").mapNotNull { node(state, it).at }
        assertEquals(3, boxes.size)
        assertEquals(0, boxes[0].x)
        assertTrue(boxes[0].y < 0)
        val below = state.graph.nodes.filter { "below" in classes(it.classes) }.map { it.data.id }
        assertEquals(listOf("p-6524951", "p-6541336"), below)
        assertEquals(node(state, "p-6508566").at, node(state, "t-6508566-1").at)
        assertEquals(null, node(state, "p-1").at)
        val cycle = state.cycles.single()
        assertEquals(listOf("c1", "Cycle 1, in 1 sample"), listOf(cycle.id, cycle.title))
        assertTrue(cycle.confirmed && cycle.messagePassing)
        assertEquals(2, cycle.threads.size)
        assertEquals(1, cycle.victims.size)
        assertEquals(listOf("t-6508566-1", "t-6524951-1"), cycle.members)
        val notes = listOf("Sample 1", "replay test (1 of 1)", "4 processes, 23 threads", "3 blocking waits, 0 open")
        assertEquals(notes, state.notes)
        assertEquals(emptyList(), state.warnings)
    }

    @Test
    fun labelsAndDetails() {
        val state = Views(1).add(capture("msg-deadlock"))
        assertEquals("audio-srv 6508566", node(state, "p-6508566").data.label)
        assertEquals("1 rx-0\nREPLY", node(state, "t-6508566-1").data.label)
        assertEquals("REPLY ch 1", edge(state, "w-6508566-1-p-6524951").data.label)
        val thread = listOf(
            listOf("Process", "audio-srv 6508566"),
            listOf("Thread", "1 \"rx-0\""),
            listOf("State", "REPLY"),
            listOf("Blocked (pidin)", "config-srv(6524951) 2s-1-1s"),
            listOf("Waits for", "config-srv 6524951, channel 1 (SendQ 0, ReceiveQ 0, ReplyQ 1)"),
            listOf("Result", "in a confirmed cycle"),
        )
        assertEquals(thread, node(state, "t-6508566-1").data.detail)
        val process = listOf(
            listOf("Process", "audio-srv"),
            listOf("Pid", "6508566"),
            listOf("Path", "tmp/ipcd/audio-srv"),
            listOf("Threads", "1"),
            listOf("Thread list", "complete"),
            listOf("Channel 1", "flags 0000004a, SendQ 1, ReceiveQ 0, ReplyQ 1, PulseQ 0"),
            listOf("Thread 1", "\"rx-0\", REPLY, Blocked (pidin): config-srv(6524951) 2s-1-1s"),
        )
        assertEquals(process, node(state, "p-6508566").data.detail)
        val victim = listOf(
            listOf("Wait", "REPLY"),
            listOf("From", "demo-client 6541336 thread 1 \"main\""),
            listOf("To", "audio-srv 6508566"),
            listOf("Channel", "1"),
            listOf("Queues", "SendQ 1, ReceiveQ 0, ReplyQ 1"),
            listOf("Channel flags", "0000004a"),
            listOf("Connection (pidin fds)", "1s <audio-srv>:1"),
            listOf("Result", "blocked behind a cycle"),
        )
        assertEquals(victim, edge(state, "w-6541336-1-p-6508566").data.detail)
        // The pidin thread has a name equal to its tid.
        assertEquals("1\nRUNNING", Labels.thread(other(1, "RUNNING").copy(name = "1")))
        assertEquals("12\nSEM", Labels.thread(other(12, "SEM").copy(name = "")))
    }

    @Test
    fun mutexDeadlock() {
        val state = Views(1).add(capture("mutex-deadlock"))
        val edges = mapOf(
            "w-7000086-1-t-7000086-2" to "join victim",
            "w-7000086-2-t-7000086-3" to "mutex deadlock",
            "w-7000086-3-t-7000086-2" to "mutex deadlock",
        )
        assertEquals(edges, state.graph.edges.associate { it.data.id to it.classes })
        assertEquals("MUTEX", edge(state, "w-7000086-2-t-7000086-3").data.label)
        assertEquals(listOf("Mutex", "0x560d0cb010"), edge(state, "w-7000086-2-t-7000086-3").data.detail[3])
        assertFalse(state.cycles.single().messagePassing)
        assertEquals(listOf("t-7000086-2", "t-7000086-3"), state.cycles.single().members)
    }

    @Test
    fun mixedDeadlock() {
        val state = Views(1).add(capture("mixed-deadlock"))
        val deadlocked = state.graph.nodes.filter { it.classes == "thread deadlock" }.map { it.data.id }
        assertEquals(listOf("t-7450646-1", "t-7450646-3", "t-7467031-1"), deadlocked)
        val edges = mapOf(
            "w-7450646-1-t-7450646-3" to "mutex deadlock",
            "w-7450646-3-p-7467031" to "reply deadlock",
            "w-7467031-1-p-7450646" to "reply deadlock",
            "w-7483416-1-p-7450646" to "reply victim",
        )
        assertEquals(edges, state.graph.edges.associate { it.data.id to it.classes })
        // The thread in RECEIVE is not involved.
        assertEquals("thread idle", node(state, "t-7450646-2").classes)
        assertTrue(state.cycles.single().messagePassing)
    }

    @Test
    fun openWaits() {
        val chain = Views(1).add(capture("slow-chain"))
        val open = mapOf("w-6000662-2-p-6017047" to "reply open", "w-6033432-1-p-6000662" to "reply open")
        assertEquals(open, chain.graph.edges.associate { it.data.id to it.classes })
        assertEquals("thread open", node(chain, "t-6033432-1").classes)
        val reason = "open: a thread it waits for is not blocked"
        assertEquals(listOf("Result", reason), node(chain, "t-6033432-1").data.detail.last())
        val baseline = Views(1).add(capture("baseline-idle"))
        val edges = mapOf("w-57351-1-p-49157" to "reply open", "w-798738-1-p-163853" to "reply open")
        assertEquals(edges, baseline.graph.edges.associate { it.data.id to it.classes })
        assertTrue(baseline.graph.nodes.none { "deadlock" in classes(it.classes) })
        // The third of four boxes on the ring: bottom left.
        assertEquals("process below", node(baseline, "p-163853").classes)
        val ioSock = baseline.graph.nodes.filter { it.data.parent == "p-163853" }
        assertEquals(40, ioSock.size)
        assertTrue(ioSock.all { "idle" in classes(it.classes) })
        val soft = ioSock.filter { it.data.label.endsWith("\nSEM") || it.data.label.endsWith("\nCONDVAR") }
        assertEquals(20, soft.size)
        assertTrue(soft.all { it.classes == "thread soft idle" }, "${soft.map { it.classes }}")
        val semaphore = soft.first().data.detail.last()
        assertEquals(listOf("Result", "not followed: pidin does not say who ends this wait"), semaphore)
        val notes = listOf("Sample 1", "replay test (1 of 1)", "11 processes, 79 threads", "2 blocking waits, 2 open")
        assertEquals(notes, baseline.notes)
    }

    @Test
    fun idleTarget() {
        val state = Views(1).add(capture("ok-idle"))
        assertEquals(emptyList(), state.graph.edges)
        assertTrue(state.graph.nodes.isNotEmpty())
        assertTrue(state.graph.nodes.all { "idle" in classes(it.classes) })
    }

    @Test
    fun cycleConfirmedInTheSecondSample() {
        val views = Views(2)
        val first = views.add(capture("msg-deadlock"))
        assertEquals(Status.PENDING, first.status)
        assertEquals("Possible deadlock: 1 cycle, seen in 1 of 2 samples", first.headline)
        val edges = mapOf(
            "w-6508566-1-p-6524951" to "reply unconfirmed",
            "w-6524951-1-p-6508566" to "send unconfirmed",
            "w-6541336-1-p-6508566" to "reply victim unconfirmed",
        )
        assertEquals(edges, first.graph.edges.associate { it.data.id to it.classes })
        // The client is blocked behind the cycle; its box holds no thread of the cycle.
        assertEquals("thread victim unconfirmed", node(first, "t-6541336-1").classes)
        assertEquals("process victim below", node(first, "p-6541336").classes)
        for (id in listOf("t-6508566-1", "t-6524951-1")) assertEquals("thread unconfirmed", node(first, id).classes)
        assertEquals("process unconfirmed", node(first, "p-6508566").classes)
        assertEquals("process unconfirmed below", node(first, "p-6524951").classes)
        assertTrue(first.graph.nodes.none { "deadlock" in classes(it.classes) })
        assertEquals("Unconfirmed cycle 1, in 1 of 2 samples", first.cycles.single().title)
        assertFalse(first.cycles.single().confirmed)
        val second = views.add(capture("msg-deadlock"))
        assertEquals(Status.DEADLOCK, second.status)
        assertEquals("DEADLOCK: 1 cycle, confirmed in 2 samples", second.headline)
        assertEquals("Cycle 1, in 2 consecutive samples", second.cycles.single().title)
        assertEquals(2L, second.seq)
        val confirmed = mapOf(
            "w-6508566-1-p-6524951" to "reply deadlock",
            "w-6524951-1-p-6508566" to "send deadlock",
            "w-6541336-1-p-6508566" to "reply victim",
        )
        assertEquals(confirmed, second.graph.edges.associate { it.data.id to it.classes })
        assertEquals("thread victim", node(second, "t-6541336-1").classes)
        assertEquals("process victim below", node(second, "p-6541336").classes)
        // Other classes, the same nodes: the same keys and positions.
        assertEquals(first.graph.layout, second.graph.layout)
        assertEquals(first.graph.nodes.map { it.at to it.atAll }, second.graph.nodes.map { it.at to it.atAll })
    }

    @Test
    fun cyclesAsCheckPrintsThem() {
        for (scenario in listOf("msg-deadlock", "mutex-deadlock", "mixed-deadlock")) {
            for (samples in 1..2) {
                val views = Views(2)
                repeat(samples) { views.add(capture(scenario)) }
                val text = Explainer.text(views.report).lines()
                val cycle = views.state.cycles.single()
                val start = text.indexOf(cycle.title + ":")
                assertTrue(start > 0, "$scenario: ${cycle.title}")
                val expected = listOf(cycle.title + ":") + cycle.threads.map { "  $it" } + "Blocked behind it:" +
                    cycle.victims.map { "  $it" } + "Why:" + cycle.why.map { "  $it" }
                assertEquals(expected, text.subList(start, start + expected.size), scenario)
            }
        }
    }

    @Test
    fun waitOnItsOwnProcess() {
        // The only thread sends to its own channel: a cycle of its own, drawn as a loop.
        val alone = Views(1).add(snapshot(process(10, "a", send(1, 10, chid = 1))))
        assertEquals(Status.DEADLOCK, alone.status)
        val loop = alone.graph.edges.single()
        assertEquals(EdgeData("w-10-1-t-10-1", "t-10-1", "t-10-1", "SEND ch 1", loop.data.detail), loop.data)
        assertEquals("send deadlock", loop.classes)
        // Other threads of the process are blocked: the wait is on them, as on another process.
        val views = Views(2)
        val cycle = snapshot(process(10, "a", send(1, 10, chid = 1), mutex(2, 10, 1)))
        for (mark in listOf("unconfirmed", "deadlock")) {
            val state = views.add(cycle)
            val edges = state.graph.edges.associate { it.data.id to it.classes }
            assertEquals(mapOf("w-10-1-p-10" to "send $mark", "w-10-2-t-10-1" to "mutex $mark"), edges)
            val send = edge(state, "w-10-1-p-10").data
            assertEquals(listOf("t-10-1", "p-10"), listOf(send.source, send.target))
            assertEquals(listOf("t-10-1", "t-10-2"), state.cycles.single().members)
            assertInvariants(state, mark)
        }
        // Open waits on the own process: to its box.
        val open = listOf(
            // No other thread is blocked.
            snapshot(process(10, "a", reply(1, 10))) to "reply open",
            // A thread of the process is running.
            snapshot(process(10, "a", send(1, 10), other(2, "RUNNING"))) to "send open",
            // The other thread waits for a server that is running: resolver-live.
            snapshot(process(10, "a", send(1, 10), reply(2, 20)), process(20, "b", other(1, "RUNNING"))) to
                "send open",
            // The only thread of a process whose thread list is incomplete: rule 3 comes first.
            snapshot(process(10, "a", send(1, 10, chid = 1)).copy(partial = true)) to "send open",
        )
        for ((snapshot, classes) in open) {
            val state = Views(1).add(snapshot)
            val wait = edge(state, "w-10-1-p-10")
            assertEquals(listOf("t-10-1", "p-10", classes), listOf(wait.data.source, wait.data.target, wait.classes))
            assertInvariants(state, classes)
        }
    }

    @Test
    fun waitsWithoutEdges() {
        val cases = mapOf(
            // The server is not in the thread list.
            snapshot(process(10, "a", reply(1, 99))) to "open: the server is not in the thread list",
            // The owner of the mutex is in a process whose thread list is incomplete.
            snapshot(process(10, "a", mutex(1, 20, 5)), process(20, "b", other(1, "RUNNING")).copy(partial = true)) to
                "open: the thread list of b is incomplete",
            snapshot(process(10, "a", mutex(1, null, null))) to "open: the mutex owner could not be read",
            snapshot(process(10, "a", join(1, 7))) to "open: the joined thread is not in the thread list",
        )
        for ((snapshot, result) in cases) {
            val state = Views(1).add(snapshot)
            assertEquals(emptyList(), state.graph.edges, result)
            val thread = node(state, "t-10-1")
            assertEquals("thread open", thread.classes)
            assertEquals(listOf("Result", result), thread.data.detail.last())
            assertInvariants(state, result)
        }
        // A partial server is still a node: the edge is drawn, open.
        val partial = snapshot(process(10, "a", reply(1, 20)), process(20, "b", reply(1, 10)).copy(partial = true))
        val state = Views(1).add(partial)
        assertEquals(listOf("reply open", "reply open"), state.graph.edges.map { it.classes })
        assertEquals("b 20 (incomplete)", node(state, "p-20").data.label)
        assertEquals("process partial", node(state, "p-20").classes)
    }

    @Test
    fun drawnNodesStay() {
        val views = Views(2)
        val first = views.add(snapshot(process(10, "a", reply(1, 20)), process(20, "b", other(1, "NANOSLEEP"))))
        assertEquals(listOf("p-10", "t-10-1", "p-20"), active(first))
        val quiet = snapshot(
            process(10, "a", other(1, "RUNNING"), other(2, "RUNNING")),
            process(20, "b", other(1, "NANOSLEEP")),
            process(30, "c", other(1, "RUNNING")),
        )
        val second = views.add(quiet)
        assertEquals(listOf("p-10", "t-10-1", "p-20"), active(second))
        assertEquals(first.graph.layout.active, second.graph.layout.active)
        val shown = { state: ViewState -> state.graph.nodes.filter { "idle" !in classes(it.classes) }.map { it.at } }
        assertEquals(shown(first), shown(second))
        // More nodes in the view of every process.
        assertTrue(first.graph.layout.all != second.graph.layout.all)
        val gone = snapshot(process(20, "b", other(1, "NANOSLEEP")), process(30, "c", other(1, "RUNNING")))
        val third = views.add(gone)
        assertEquals(listOf("p-20"), active(third))
        assertTrue(second.graph.layout.active != third.graph.layout.active)
        // Back with the same pid: a new process for the view.
        assertEquals(listOf("p-20"), active(views.add(quiet)))
    }

    @Test
    fun failedSample() {
        val views = Views(2)
        val last = views.add(capture("msg-deadlock"))
        val failed = ViewModel.failed(2, "live", "ssh exited with status 255: \u001b[1mno", last)
        assertEquals(Status.ERROR, failed.status)
        assertEquals("NO DATA: ssh exited with status 255: ?[1mno", failed.headline)
        assertTrue(failed.stale)
        assertEquals(2L, failed.seq)
        // The counts are those of the graph, and a note says which sample it comes from.
        assertEquals(listOf("Sample 2", "live", "Graph of sample 1") + last.notes.drop(2), failed.notes)
        assertEquals(last.graph, failed.graph)
        assertEquals(last.cycles, failed.cycles)
        assertEquals(last.warnings, failed.warnings)
        // The same note while the samples fail.
        val again = ViewModel.failed(3, "live", "x", failed)
        assertEquals(last.graph, again.graph)
        assertEquals(listOf("Sample 3", "live", "Graph of sample 1") + last.notes.drop(2), again.notes)
        // No graph, no note: no sample was taken.
        val never = ViewModel.failed(1, "live", "false exited with status 1", ViewModel.starting())
        assertEquals(GraphView.EMPTY, never.graph)
        assertEquals(listOf("Sample 1", "live"), never.notes)
        assertEquals(listOf("Sample 2", "live"), ViewModel.failed(2, "live", "x", never).notes)
        assertTrue(never.stale)
        assertEquals("NO DATA: false exited with status 1", never.headline)
    }

    @Test
    fun starting() {
        val state = ViewModel.starting()
        val expected = ViewState(
            seq = 0,
            status = Status.STARTING,
            headline = "Waiting for the first sample",
            notes = emptyList(),
            stale = false,
            cycles = emptyList(),
            warnings = emptyList(),
            graph = GraphView.EMPTY,
        )
        assertEquals(expected, state)
        assertEquals(
            """{"schema":"ipcdoctor.view/1","seq":0,"status":"STARTING","headline":"Waiting for the first sample",""" +
                """"notes":[],"stale":false,"cycles":[],"warnings":[],"graph":{"layout":""" +
                """{"active":"$EMPTY_KEY","all":"$EMPTY_KEY"},"nodes":[],"edges":[]}}""",
            json(state),
        )
    }

    @Test
    fun textFromTheTarget() {
        val names = listOf("\u001b[31mred\u0007\r\n\t", "cafÃ©", "<img src=x onerror=alert(1)>", "x".repeat(LONG_TEXT))
        // Two cycles of two processes, names everywhere.
        val processes = names.mapIndexed { i, name ->
            val pid = (i + 1) * PID_STEP
            val peer = if (i % 2 == 0) pid + PID_STEP else pid - PID_STEP
            process(pid, name, reply(1, peer).copy(name = name, blockedRaw = name))
        }
        val sample = snapshot(*processes.toTypedArray()).copy(warnings = names)
        val state = Views(1).add(sample, notes = names)
        // Each string as the page gets it, decoded: the JSON escapes control characters.
        val threadLabels = state.graph.nodes.filter { it.data.id.startsWith("t-") }.mapTo(HashSet()) { it.data.label }
        for (string in strings(viewJson.parseToJsonElement(json(state)))) {
            // The only newline: the one of a thread label, before the state.
            val lines = string.split("\n")
            assertEquals(if (string in threadLabels) 2 else 1, lines.size, string)
            assertTrue(lines.all { line -> line.all { it in ' '..'~' } }, string)
        }
        assertEquals(2, state.cycles.size)
        assertTrue(state.graph.nodes.all { node -> node.data.label.split("\n").all { it.length <= Text.MAX_LABEL } })
        assertTrue(state.graph.edges.all { it.data.label.length <= Text.MAX_LABEL })
        val rows = state.graph.nodes.flatMap { it.data.detail } + state.graph.edges.flatMap { it.data.detail }
        val values = rows.map { it[1] }
        assertTrue(values.all { it.length <= Text.MAX_VALUE })
        assertTrue(values.any { it.length == Text.MAX_VALUE })
        val lines = state.cycles.flatMap { it.threads + it.victims + it.why } + state.warnings + state.notes
        assertTrue(lines.all { it.length <= Text.MAX_LINE })
        assertTrue(lines.any { it.length == Text.MAX_LINE })
    }

    @Test
    fun noInstant() {
        val instant = "2026-12-05T21:10:00Z"
        val state = Views(1).add(capture("msg-deadlock").copy(takenAt = instant))
        val text = json(state)
        assertFalse(instant in text)
        assertFalse("takenAt" in text)
        assertFalse('\n' in text)
        assertFalse('\r' in text)
    }

    @Test
    fun invariantsOnSyntheticCases() {
        for ((i, sample) in SYNTHETIC.withIndex()) {
            for (confirmAfter in 1..2) {
                val views = Views(confirmAfter)
                assertInvariants(views.add(sample), "case $i")
                assertInvariants(views.add(sample), "case $i, again")
            }
        }
    }

    @Test
    fun invariantsOnDamagedCaptures() {
        val dir = Path.of(TESTDATA, "msg-deadlock")
        val raw = CaptureDir.read(dir)
        val bytes = (raw.threads as RawSource.Text).text.toByteArray(Charsets.ISO_8859_1)
        val random = Random(SEED)
        repeat(DAMAGED) { n ->
            val copy = bytes.copyOf()
            copy[random.nextInt(copy.size)] = random.nextInt(BYTE_VALUES).toByte()
            val text = RawSource.Text(String(copy, Charsets.ISO_8859_1))
            val sample = SnapshotBuilder.build(RawCapture(text, true, raw.channels, raw.fds), 1)
            val views = Views(1)
            assertInvariants(views.add(sample), "copy $n")
            assertInvariants(views.add(capture("msg-deadlock")), "copy $n, then the capture")
        }
    }

    @Test
    fun largeCycle() {
        val half = LARGE / 2
        val server = process(100, "server", *Array(half) { reply(it + 1, 200) })
        val client = process(200, "client", *Array(half) { reply(it + 1, 100) })
        val state = Views(1).add(snapshot(server, client))
        assertLarge(state, "Graph cut: 400 of $LARGE threads drawn")
        val cycle = state.cycles.single()
        assertEquals(CycleViews.MAX_LINES + 1, cycle.threads.size)
        assertEquals("and ${LARGE - CycleViews.MAX_LINES} more", cycle.threads.last())
        assertEquals(ViewGraph.MAX_THREADS, cycle.members.size)
        assertTrue(cycle.why.size <= CycleViews.MAX_LINES + 2)
    }

    @Test
    fun manyMutexCycles() {
        val threads = Array(2 * MUTEX_CYCLES) { i ->
            val tid = i + 1
            mutex(tid, 300, if (tid % 2 == 1) tid + 1 else tid - 1, "0x${tid.toString(HEX)}")
        }
        val state = Views(1).add(snapshot(process(300, "mutexes", *threads)))
        assertLarge(state, "Graph cut: 400 of ${2 * MUTEX_CYCLES} threads drawn")
        assertEquals(CycleViews.MAX_CYCLES + 1, state.cycles.size)
        assertEquals("and ${MUTEX_CYCLES - CycleViews.MAX_CYCLES} more cycles", state.cycles.last().title)
        assertTrue(state.cycles.last().confirmed)
        // The cycles listed are drawn whole.
        for (cycle in state.cycles.dropLast(1)) assertEquals(2, cycle.members.size, cycle.title)
        assertEquals("DEADLOCK: $MUTEX_CYCLES cycles, confirmed in 1 sample", state.headline)
    }

    @Test
    fun longChainOfJoins() {
        val threads = Array(LARGE) { i ->
            val tid = i + 1
            if (tid == LARGE) join(tid, tid - 1) else join(tid, tid + 1)
        }
        val state = Views(1).add(snapshot(process(400, "joins", *threads)))
        assertLarge(state, "Graph cut: 400 of $LARGE threads drawn")
        val cycle = state.cycles.single()
        assertEquals(listOf("t-400-${LARGE - 1}", "t-400-$LARGE"), cycle.members)
        assertEquals(CycleViews.MAX_LINES + 1, cycle.victims.size)
    }

    private fun assertLarge(state: ViewState, cut: String) {
        assertInvariants(state, cut)
        val nodes = state.graph.nodes
        assertTrue(nodes.count { it.classes.startsWith("thread") } <= ViewGraph.MAX_THREADS)
        assertTrue(nodes.count { it.classes.startsWith("process") } <= ViewGraph.MAX_PROCESSES)
        assertEquals(cut, state.notes.last())
        // The threads of the cycles come first.
        val members = state.cycles.flatMap { it.members }.toSet()
        assertTrue(members.isNotEmpty())
        assertTrue(json(state).length < MAX_JSON, "${json(state).length}")
    }

    private fun assertInvariants(state: ViewState, what: String) {
        val nodes = state.graph.nodes
        val ids = nodes.map { it.data.id }
        assertEquals(ids.size, ids.toSet().size, "$what: ids")
        val byId = nodes.associateBy { it.data.id }
        val edgeIds = state.graph.edges.map { it.data.id }
        assertEquals(edgeIds.size, edgeIds.toSet().size, "$what: edge ids")
        assertTrue(edgeIds.none { it in byId }, what)
        for (node in nodes) {
            assertTrue(ID.matches(node.data.id), "$what: ${node.data.id}")
            val parent = node.data.parent?.let { byId[it] }
            assertEquals(node.data.parent != null, parent != null, "$what: parent of ${node.data.id}")
            // A node of the default view is inside a node of the default view.
            if (parent != null && "idle" !in classes(node.classes)) assertFalse("idle" in classes(parent.classes), what)
            assertClasses(node.classes, what)
            // A position in the default view if and only if the node is in it.
            assertEquals("idle" !in classes(node.classes), node.at != null, "$what: at of ${node.data.id}")
            // A title under its box only for a box under the centre.
            if ("below" in classes(node.classes)) {
                assertTrue(node.data.parent == null && (node.at?.y ?: 0) > 0, "$what: ${node.data.id}")
            }
        }
        val keys = state.graph.layout
        assertEquals(GraphLayout.key(active(state), ring(state)), keys.active, "$what: key of the default view")
        assertEquals(GraphLayout.key(ids, ring(state)), keys.all, "$what: key of every node")
        // In each view, the nodes without children in it are at different places.
        val shown = nodes.filter { it.at != null }
        for ((view, at) in listOf(shown to { n: NodeView -> n.at }, nodes to { n: NodeView -> n.atAll })) {
            val parents = view.mapNotNullTo(HashSet()) { it.data.parent }
            val leaves = view.filter { it.data.id !in parents }.map(at)
            assertEquals(leaves.size, leaves.toSet().size, "$what: places")
        }
        for (edge in state.graph.edges) {
            assertTrue(ID.matches(edge.data.id), "$what: ${edge.data.id}")
            for (end in listOf(edge.data.source, edge.data.target)) {
                val node = byId[end]
                assertTrue(node != null, "$what: ${edge.data.id} to $end")
                assertFalse("idle" in classes(node.classes), "$what: ${edge.data.id}")
            }
            assertClasses(edge.classes, what)
        }
        for (cycle in state.cycles) assertTrue(cycle.members.all { it in byId }, what)
    }

    // The kind first, then at most one mark, or victim and unconfirmed, then the others, in a fixed order.
    private fun assertClasses(classes: String, what: String) {
        val list = classes(classes)
        assertTrue(list.first() in KINDS, "$what: $classes")
        val order = list.drop(1).map { ORDER.indexOf(it) }
        assertTrue(order.all { it >= 0 } && order == order.sorted() && order.distinct() == order, "$what: $classes")
        val marks = list.filter { it in MARKS }
        assertTrue(marks.size <= 1 || marks == listOf("victim", "unconfirmed"), "$what: $classes")
    }

    @Test
    fun connectionsOfAnEdge() {
        // demo-client gets eleven more connections to audio-srv, each after one to procnto: the edge
        // lists the first eight in the order of the capture, then the count of the others.
        val raw = CaptureDir.read(Path.of(TESTDATA, "msg-deadlock"))
        val fds = (raw.fds as RawSource.Text).text
        val extra = (3..13).joinToString("") { "${fdLine(it, 1, "procnto")}${fdLine(it + 20, 6508566, "audio-srv")}" }
        val at = fds.indexOf("\n 6783001 ") + 1
        val more = raw.copy(fds = RawSource.Text(fds.substring(0, at) + extra + fds.substring(at)))
        val detail = edge(Views(1).add(SnapshotBuilder.build(more)), "w-6541336-1-p-6508566").data.detail
        val connections = (listOf(1) + (23..29)).map { "${it}s <audio-srv>:1" } + "and 4 more"
        val rows = connections.map { listOf("Connection (pidin fds)", it) }
        assertEquals(rows, detail.filter { it[0] == ViewDetail.CONNECTION })
        assertEquals(listOf("Channel flags", "0000004a"), detail[5])
        // The edges of the scenario as they were.
        val before = edge(Views(1).add(capture("msg-deadlock")), "w-6541336-1-p-6508566").data.detail
        assertEquals(before.filter { it[0] != ViewDetail.CONNECTION }, detail.filter { it[0] != ViewDetail.CONNECTION })
    }

    // A line of pidin fds for a side-channel connection of [fd] to [server].
    private fun fdLine(fd: Int, server: Int, name: String): String =
        "\t${"$fd".padStart(FD_WIDTH)}s ${"$server".padStart(PID_WIDTH)} <$name>:1\n"

    private fun active(state: ViewState): List<String> =
        state.graph.nodes.filter { "idle" !in classes(it.classes) }.map { it.data.id }

    // The boxes of the default view, if they go on a ring: in the view of every process too.
    private fun ring(state: ViewState): List<String> {
        val boxes = state.graph.nodes.filter { it.data.parent == null && "idle" !in classes(it.classes) }
        return if (boxes.size <= GraphLayout.MAX_RING) boxes.map { it.data.id } else emptyList()
    }

    private fun node(state: ViewState, id: String): NodeView = state.graph.nodes.single { it.data.id == id }

    private fun edge(state: ViewState, id: String): EdgeView = state.graph.edges.single { it.data.id == id }

    private fun classes(classes: String): List<String> = classes.split(" ")

    private fun json(state: ViewState): String = viewJson.encodeToString(ViewState.serializer(), state)

    // The strings of [element], keys too, without recursion.
    private fun strings(element: JsonElement): List<String> {
        val strings = ArrayList<String>()
        val pending = ArrayDeque(listOf(element))
        while (pending.isNotEmpty()) {
            when (val next = pending.removeLast()) {
                is JsonObject -> {
                    strings.addAll(next.keys)
                    pending.addAll(next.values)
                }
                is JsonArray -> pending.addAll(next)
                is JsonPrimitive -> if (next.isString) strings += next.content
            }
        }
        return strings
    }

    private fun capture(scenario: String): Snapshot =
        SnapshotBuilder.build(CaptureDir.read(Path.of(TESTDATA, scenario)))

    /** The view states of consecutive samples, as the sampling loop builds them. */
    private class Views(confirmAfter: Int) {
        private val tracker = DeadlockTracker(confirmAfter)
        private var drawn = Drawn.NONE
        private var seq = 0L
        lateinit var report: Report
        lateinit var state: ViewState

        fun add(snapshot: Snapshot, notes: List<String> = emptyList()): ViewState {
            val analysis = DeadlockAnalyzer.analyze(snapshot)
            report = tracker.add(analysis, notes)
            drawn = drawn.next(analysis)
            state = ViewModel.of(++seq, "replay test (1 of 1)", analysis, notes, report, drawn)
            return state
        }
    }

    private companion object {
        const val LONG_TEXT = 10_000
        const val PID_STEP = 10
        const val LARGE = 50_000
        const val MUTEX_CYCLES = 20_000
        const val HEX = 16
        const val SEED = 20261205L
        const val DAMAGED = 300
        const val BYTE_VALUES = 256
        const val MAX_JSON = 4 * 1024 * 1024
        const val FD_WIDTH = 4
        const val PID_WIDTH = 7

        // The first 16 hex digits of the SHA-256 of nothing.
        const val EMPTY_KEY = "e3b0c44298fc1c14"
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
        val ID = Regex("[A-Za-z0-9-]+")
        val KINDS = setOf("process", "thread", "send", "reply", "mutex", "join")
        val MARKS = setOf("deadlock", "victim", "unconfirmed", "open")
        val ORDER = listOf("deadlock", "victim", "unconfirmed", "open", "soft", "partial", "below", "idle")
        val SCENARIOS = mapOf(
            "ok-idle" to 0,
            "baseline-idle" to 0,
            "slow-chain" to 0,
            "msg-deadlock" to 1,
            "mutex-deadlock" to 1,
            "mixed-deadlock" to 1,
            "mutex-deadlock-long-pid" to 1,
            "msg-deadlock-long-pid" to 1,
            "mixed-deadlock-long-pid" to 1,
        )

        // Cases of DeadlockAnalyzerTest: open waits of each kind, cycles through processes, mutexes
        // and joins, a server with a thread in RECEIVE, the pidin that took the sample.
        val SYNTHETIC: List<Snapshot> = listOf(
            snapshot(),
            snapshot(process(10, "a", other(1, "SEND"), other(2, "REPLY"), other(3, "MUTEX"), other(4, "JOIN"))),
            snapshot(
                process(10, "a", mutex(1, null, null), mutex(2, 10, null), mutex(3, 10, 9), mutex(4, 99, 1)),
                process(20, "b", mutex(1, 10, 1), other(2, "RUNNING")),
            ),
            snapshot(process(10, "a", join(1, 2), other(2, "NANOSLEEP"), join(3, 9), join(4, 4))),
            snapshot(process(10, "client", send(1, 20, chid = 1), reply(2, 20)), process(20, "server", reply(1, 10))),
            snapshot(process(10, "client", send(1, 20, chid = 1)), process(20, "server", reply(1, 10), receive(2, 1))),
            snapshot(process(10, "a", send(1, 10, chid = 1), other(2, "NANOSLEEP"))),
            snapshot(process(10, "a", reply(1, 10), mutex(2, 10, 2))),
            snapshot(
                process(1, "procnto-smp-instr", receive(1, 1)),
                process(100, "pidin", reply(1, 1)),
                process(200, "pidin", mutex(1, 200, 2), mutex(2, 200, 1)),
                process(300, "pidin", reply(1, 10)),
                process(10, "a", other(1, "NANOSLEEP")),
            ),
            snapshot(process(10, "a", mutex(1, 10, 2), mutex(2, 10, 1), join(3, 1), join(4, 3))),
            snapshot(
                process(10, "a", reply(1, 20), reply(2, 30)),
                process(20, "b", reply(1, 10)),
                process(30, "c", mutex(1, 20, 1)),
                process(40, "d", reply(1, 10), reply(2, 50)),
            ),
            // Processes and threads out of order, or listed twice.
            snapshot(
                process(20, "b", reply(2, 10), reply(1, 10), reply(2, 10)),
                process(10, "a", reply(1, 20)),
                process(10, "a", reply(1, 20), other(2, "RUNNING")),
            ),
            snapshot(process(10, "a", reply(1, 20)), process(20, "b", reply(1, 10)).copy(partial = true)),
            snapshot(
                process(10, "a", reply(1, 20)),
                process(20, "b", reply(1, 10)).copy(seenIn = listOf("channels")),
            ),
        )
    }
}
