// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import com.github.ajalt.clikt.core.CliktError
import com.github.ajalt.clikt.core.Context
import com.github.ajalt.clikt.core.CoreNoOpCliktCommand
import com.github.ajalt.clikt.core.PrintHelpMessage
import com.github.ajalt.clikt.core.ProgramResult
import com.github.ajalt.clikt.core.context
import com.github.ajalt.clikt.core.parse
import com.github.ajalt.clikt.core.subcommands
import java.io.FileDescriptor
import java.io.FileOutputStream
import java.io.InputStream
import java.io.PrintStream
import kotlin.system.exitProcess

internal const val PROGRAM = "ipcdoctor"

// The version in build.gradle.kts: a test checks that the two are the same.
internal const val VERSION = "0.1.0"

internal const val EXIT_OK = 0

// The check command found a deadlock, and nothing failed.
internal const val EXIT_DEADLOCK = 1

// Any error. 1 is kept for the check command: a deadlock was found.
internal const val EXIT_ERROR = 2

internal const val OUT_OF_MEMORY = "out of memory"

// A constant, so that printing it does not build a string.
private const val OUT_OF_MEMORY_LINE = "$PROGRAM: $OUT_OF_MEMORY"

fun main(args: Array<String>) {
    // A JVM that dies of an exception exits with 1, which would read as a deadlock found.
    Thread.setDefaultUncaughtExceptionHandler { _, e ->
        if (e is OutOfMemoryError) {
            System.err.println(OUT_OF_MEMORY_LINE)
        } else {
            System.err.println("$PROGRAM: internal error: $e")
            System.err.print(e.stackTraceToString())
        }
        exitProcess(EXIT_ERROR)
    }
    val out = PrintStream(FileOutputStream(FileDescriptor.out), false, Charsets.UTF_8)
    exitProcess(run(args, out, System.err))
}

/** What the check, watch and mcp commands take from the machine. Tests replace it. */
internal class Host(
    val sshProgram: String = "ssh",
    val pause: (Long) -> Unit = Thread::sleep,
    val onShutdown: (() -> Unit) -> Unit = { Runtime.getRuntime().addShutdownHook(Thread(it)) },
    val input: InputStream = System.`in`,
)

/**
 * Thrown by a command whose standard output failed or takes no more bytes, once it has said so on
 * standard error: [run] then returns 2 at once, with no line of its own. A flush of standard output
 * could wait as well.
 */
internal class OutputLost : RuntimeException()

/** Runs the command line [args] and returns the exit status. Writes only to [out] and [err]. */
internal fun run(args: Array<String>, out: PrintStream, err: PrintStream, host: Host = Host()): Int {
    val command = IpcDoctor().subcommands(
        SnapshotCommand(out),
        CheckCommand(out, host),
        WatchCommand(out, host),
        McpCommand(out, host),
    )
    command.context {
        echoMessage = { _, message, newline, toErr ->
            val stream = if (toErr) err else out
            stream.print(message?.toString().orEmpty())
            if (newline) stream.println()
        }
    }
    val status = try {
        command.parse(args)
        EXIT_OK
    } catch (e: ProgramResult) {
        // Thrown only by the commands, with the status they mean.
        e.statusCode
    } catch (ignored: OutputLost) {
        return EXIT_ERROR
    } catch (e: CliktError) {
        // Clikt answers a missing command with the help and status 0: here it is a usage error.
        val usageError = e is PrintHelpMessage && e.error
        command.getFormattedHelp(e)?.let { command.echo(it, err = e.printError || usageError) }
        if (e.statusCode == 0 && !usageError) EXIT_OK else EXIT_ERROR
    }
    out.flush()
    return if (out.checkError()) {
        err.println("$PROGRAM: cannot write to standard output")
        EXIT_ERROR
    } else {
        status
    }
}

private class IpcDoctor : CoreNoOpCliktCommand(name = PROGRAM) {
    override fun help(context: Context): String = "Finds message-passing deadlocks on QNX OS 8.0 from pidin output."
}
