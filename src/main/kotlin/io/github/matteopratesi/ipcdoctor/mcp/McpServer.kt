// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.mcp

import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Why [McpServer.serve] returned. */
internal enum class Ended { INPUT_CLOSED, INPUT_FAILED, OUTPUT_FAILED, OUTPUT_BLOCKED, CHECK_STUCK }

/**
 * The longest waits of [McpServer], in nanoseconds.
 *
 * @property output for a message to be written and flushed. Past it, the server stops as on a
 *   failed write, and [McpServer.serve] returns [Ended.OUTPUT_BLOCKED].
 * @property check for a check to end, from its start. Past it, a check still running is interrupted
 *   and its call gets an error result.
 * @property stop for a check interrupted past [check] to end. Past it, if the check still runs, the
 *   server stops, and [McpServer.serve] returns [Ended.CHECK_STUCK].
 */
internal class Waits(val output: Long, val check: Long, val stop: Long)

/**
 * A Model Context Protocol server with the single tool [CheckTool], a JSON-RPC message on each
 * line of [input] and [output]. Three threads share a short queue: a reader of [input], which
 * nobody waits for; the thread that calls [serve], which keeps the state; and the thread of the
 * check in progress, at most one. A fourth thread writes each message to [output], and the thread
 * that serves waits for it within [Waits.output]. A call that arrives during a check gets an
 * error result, until the check ends: a check interrupted past [Waits.check] holds its place until
 * then too. A cancelled check is interrupted and gets no answer.
 *
 * @param output a write that fails throws an IOException.
 * @param check runs the check, and returns early if its thread is interrupted.
 * @param log takes a line for standard error, and does not wait for it to be written: a client may
 *   read no standard error. Called only by the thread that serves.
 */
internal class McpServer(
    private val input: InputStream,
    private val output: OutputStream,
    private val check: () -> Report,
    info: ServerInfo,
    private val waits: Waits,
    private val log: (String) -> Unit,
) {
    private val protocol = Protocol(info)
    private val events = ArrayBlockingQueue<Event>(QUEUE)

    // A write to the output cannot be stopped: the JVM does not wait for this thread.
    private val writer = Executors.newSingleThreadExecutor { task ->
        Thread(task, "mcp-output").apply { isDaemon = true }
    }

    // Set when serve returns: from then on the other threads put no event.
    @Volatile
    private var stopped = false

    // The call whose check runs, until its Done. These two are used only by the thread that serves.
    private var running: Running? = null
    private var inputEnded = false

    /**
     * Called by the thread that serves once it has served the end of the input, before it takes
     * another event. Set only by tests, before [serve].
     */
    internal var onInputEnd: () -> Unit = {}

    /**
     * Serves until the input ends and the check in progress is answered, or until a read or a
     * write fails, a write does not end in time, or a check does not end in time once interrupted:
     * then the check in progress is interrupted. Called once.
     */
    fun serve(): Ended {
        val reader = Thread(::read, "mcp-input")
        // A read of standard input cannot be stopped: the JVM does not wait for this thread.
        reader.isDaemon = true
        reader.start()
        try {
            return loop()
        } finally {
            stop()
        }
    }

    private fun loop(): Ended {
        while (!inputEnded || running != null) {
            try {
                val event = take() ?: return Ended.CHECK_STUCK
                when (event) {
                    is Event.Line -> line(event.bytes)
                    Event.TooLong -> withoutId(TOO_LONG)
                    is Event.Done -> done(event)
                    Event.InputClosed -> {
                        inputEnded = true
                        onInputEnd()
                    }
                    is Event.InputFailed -> return inputFailed(event.error)
                }
            } catch (ignored: Blocked) {
                return Ended.OUTPUT_BLOCKED
            } catch (ignored: IOException) {
                // Only a write to the output throws it on this thread.
                return Ended.OUTPUT_FAILED
            }
        }
        return Ended.INPUT_CLOSED
    }

    // A failure while serving a line is an internal error of that request: the server goes on.
    // RuntimeException only: an IOException is a failed write, and an Error ends the server.
    private fun line(bytes: ByteArray) {
        var id: JsonPrimitive? = null
        try {
            when (val incoming = JsonRpc.read(bytes)) {
                is Incoming.Request -> {
                    id = incoming.id
                    request(incoming)
                }
                is Incoming.Notification -> notification(incoming)
                is Incoming.Invalid -> invalid(incoming)
                Incoming.Ignored -> Unit
            }
        } catch (e: RuntimeException) {
            log(internalError(e))
            id?.let { write(wire(JsonRpc.error(it, JsonRpc.INTERNAL_ERROR, INTERNAL_ERROR))) }
        }
    }

    private fun invalid(invalid: Incoming.Invalid) {
        val id = invalid.id ?: return withoutId(invalid)
        write(wire(JsonRpc.error(id, invalid.code, invalid.message)))
    }

    // An error to a line whose id cannot be read. Revision 2025-06-18 has no error response without
    // an id: in its session the line gets no answer, and standard error says so.
    private fun withoutId(error: Incoming.Invalid) {
        if (protocol.errorWithoutId) {
            write(WITHOUT_ID[error] ?: wire(JsonRpc.error(null, error.code, error.message)))
        } else {
            log(NOT_ANSWERED + error.message)
        }
    }

    private fun request(request: Incoming.Request) {
        when (val answer = protocol.answer(request)) {
            is Answer.Reply -> write(wire(answer.message))
            is Answer.Call -> call(answer)
        }
    }

    // A single check at a time: a call during another gets an error result at once.
    private fun call(call: Answer.Call) {
        if (running != null) return write(result(call.id, CheckTool.BUSY, call.era))
        val next = Running(call.id, call.era, System.nanoTime() + waits.check)
        try {
            next.thread = Thread({ perform(next) }, "mcp-check")
            next.thread.isDaemon = true
            next.thread.start()
        } catch (ignored: OutOfMemoryError) {
            // No thread could be started for the check.
            return write(result(call.id, CheckTool.OUT_OF_MEMORY, call.era))
        }
        running = next
    }

    // Only the cancellation of the call in progress is served: its check is interrupted, and its
    // answer dropped. The id must be the same, of the same type: "2" is not 2.
    private fun notification(notification: Incoming.Notification) {
        if (notification.method != CANCELLED) return
        val call = running ?: return
        if (notification.params["requestId"] != call.id) return
        call.cancelled = true
        call.thread.interrupt()
    }

    private fun done(done: Event.Done) {
        running = null
        val call = done.call
        if (call.cancelled || call.overdue) return
        val text = done.text
        if (text != null) {
            write(result(call.id, text, call.era))
        } else {
            log(internalError(done.error))
            write(wire(JsonRpc.error(call.id, JsonRpc.INTERNAL_ERROR, INTERNAL_ERROR)))
        }
    }

    // On the check thread. Every outcome must reach the loop as a single Done, whatever the check
    // throws: without it, the call would stay in progress, and no other check could run. The end is
    // marked before the Done is put: the thread that serves may look at the deadlines before it
    // takes the Done.
    private fun perform(call: Running) {
        val done = try {
            Event.Done(call, CheckTool.text(check()), null)
        } catch (ignored: OutOfMemoryError) {
            // The stack is unwound: what the check held can be collected.
            Event.Done(call, CheckTool.OUT_OF_MEMORY, null)
        } catch (e: Throwable) {
            Event.Done(call, null, e)
        }
        call.ended = true
        send(done)
    }

    // On the reader thread: the lines, then the end of the input or its failure. Whatever the
    // read throws reaches the loop, which would otherwise wait for the input for ever.
    private fun read() {
        val lines = LineReader(input, MAX_LINE_BYTES)
        try {
            while (true) {
                val event = when (val line = lines.next()) {
                    is LineReader.Line.Text -> Event.Line(line.bytes)
                    LineReader.Line.TooLong -> Event.TooLong
                    LineReader.Line.End -> Event.InputClosed
                }
                if (!send(event) || event == Event.InputClosed) return
            }
        } catch (e: Throwable) {
            send(Event.InputFailed(e))
        }
    }

    // Puts [event], waiting for room even if the thread is interrupted, then sets the interrupt
    // flag again. False once serve has returned: nobody takes events then.
    private fun send(event: Event): Boolean {
        var interrupted = false
        try {
            while (!stopped) {
                try {
                    events.put(event)
                    return true
                } catch (ignored: InterruptedException) {
                    interrupted = true
                }
            }
            return false
        } finally {
            if (interrupted) Thread.currentThread().interrupt()
        }
    }

    // The next event. A check still running past its deadline is interrupted and its call answered
    // with an error, once; null if it still runs when the wait for its end has passed too. A check
    // that has ended has put its Done, or is putting it: its thread waits for nothing but room in
    // the queue, which this take makes.
    private fun take(): Event? {
        val call = running ?: return events.take()
        // The clock first, then the flag: a check seen running still ran at the time read.
        val now = System.nanoTime()
        if (call.ended) return events.take()
        if (now - call.deadline >= 0) {
            if (call.overdue) return null
            overdue(call)
        }
        return events.poll(call.deadline - System.nanoTime(), TimeUnit.NANOSECONDS) ?: take()
    }

    // Its Done gets no answer: the call has had its error, unless it was cancelled.
    private fun overdue(call: Running) {
        call.overdue = true
        call.deadline = System.nanoTime() + waits.stop
        call.thread.interrupt()
        if (!call.cancelled) write(result(call.id, CheckTool.TOO_LONG, call.era))
    }

    // An exception is a failed read. An Error, such as running out of memory, ends the server.
    private fun inputFailed(error: Throwable): Ended = if (error is Exception) Ended.INPUT_FAILED else throw error

    // A thread blocked on a full queue gets room, and puts at most one more event. A write that
    // does not end keeps its thread.
    private fun stop() {
        stopped = true
        running?.thread?.interrupt()
        events.clear()
        writer.shutdown()
    }

    private fun result(id: JsonPrimitive, text: ToolText, era: Era): ByteArray =
        wire(JsonRpc.result(id, protocol.toolResult(text, era)))

    // On the thread of the writes, waited for within Waits.output: a client that stops reading
    // cannot hold the thread that serves. Throws what the write threw, or Blocked once the wait
    // runs out: the write goes on, and nothing else is written.
    private fun write(bytes: ByteArray) {
        val written = FutureTask {
            output.write(bytes)
            output.flush()
        }
        writer.execute(written)
        try {
            written.get(waits.output, TimeUnit.NANOSECONDS)
        } catch (e: ExecutionException) {
            throw e.cause ?: e
        } catch (ignored: TimeoutException) {
            throw Blocked()
        }
    }

    private fun wire(message: JsonObject): ByteArray = JsonRpc.wire(message)

    private fun internalError(e: Throwable?): String = "internal error: " + PidinText.printable(e.toString())

    /**
     * A call whose check runs, with its [deadline] from System.nanoTime. Used only by the thread that
     * serves, but for [ended].
     */
    private class Running(val id: JsonPrimitive, val era: Era, var deadline: Long) {
        lateinit var thread: Thread
        var cancelled = false

        // Interrupted past Waits.check: [deadline] is then the end of the wait for its end.
        var overdue = false

        // Set by the thread of the check once it has ended, before its Done is put: from then on,
        // its deadlines do not apply.
        @Volatile
        var ended = false
    }

    /** A write that did not end within Waits.output. */
    private class Blocked : IOException()

    private sealed interface Event {
        class Line(val bytes: ByteArray) : Event

        data object TooLong : Event

        data object InputClosed : Event

        class InputFailed(val error: Throwable) : Event

        /** The end of a check: its text, or what it threw. */
        class Done(val call: Running, val text: ToolText?, val error: Throwable?) : Event
    }

    companion object {
        /** The longest input line, in bytes without the newline. */
        const val MAX_LINE_BYTES = 262144

        // Lines waiting to be served: the memory held stays within QUEUE lines of MAX_LINE_BYTES.
        private const val QUEUE = 8
        private const val CANCELLED = "notifications/cancelled"
        private const val INTERNAL_ERROR = "Internal error"
        private const val NOT_ANSWERED = "no answer to a line whose id cannot be read: "

        // The errors without an id are the same each time.
        private val TOO_LONG = Incoming.Invalid(null, JsonRpc.INVALID_REQUEST, "Invalid Request: message too long")
        private val WITHOUT_ID = listOf(JsonRpc.NOT_JSON, JsonRpc.INVALID_WITHOUT_ID, TOO_LONG).associateWith {
            JsonRpc.wire(JsonRpc.error(null, it.code, it.message))
        }
    }
}
