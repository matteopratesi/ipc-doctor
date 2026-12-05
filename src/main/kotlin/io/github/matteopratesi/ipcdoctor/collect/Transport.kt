// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

/** Runs one command on the target and returns what it printed. */
interface Transport : AutoCloseable {
    /** The name of the program that reaches the target, for messages. */
    val program: String

    fun run(remoteCommand: String, limits: Limits): TransportResult

    /** Stops the command in progress, if any; later runs do not start. Never throws. */
    override fun close()
}

/** [timeoutSeconds] for starting, reading and exiting together. */
data class Limits(val timeoutSeconds: Int, val maxStdoutBytes: Int, val maxStderrBytes: Int)

/** Standard output and standard error are decoded as ISO-8859-1, one char per byte. */
sealed interface TransportResult {
    /** The start of standard error, within the limit. */
    val stderr: String

    data class Exited(val status: Int, val stdout: String, override val stderr: String) : TransportResult

    data class TimedOut(override val stderr: String) : TransportResult

    /** Standard output went over its limit. */
    data class TooLarge(override val stderr: String) : TransportResult

    data class NotStarted(val reason: String) : TransportResult {
        override val stderr: String get() = ""
    }
}
