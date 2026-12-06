// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import com.github.ajalt.clikt.parameters.groups.OptionGroup
import com.github.ajalt.clikt.parameters.options.NullableOption
import com.github.ajalt.clikt.parameters.options.convert
import com.github.ajalt.clikt.parameters.options.flag
import com.github.ajalt.clikt.parameters.options.multiple
import com.github.ajalt.clikt.parameters.options.option
import com.github.ajalt.clikt.parameters.options.transformAll
import com.github.ajalt.clikt.parameters.types.int
import com.github.ajalt.clikt.parameters.types.restrictTo
import io.github.matteopratesi.ipcdoctor.collect.Collector
import io.github.matteopratesi.ipcdoctor.collect.ProcessTransport
import io.github.matteopratesi.ipcdoctor.collect.SshCommand
import io.github.matteopratesi.ipcdoctor.collect.Transport

/**
 * How a live check reaches the target and takes a sample: ssh with its options, or the executable
 * of --ssh-command. Read only from the command line. The destination is an argument of the
 * command: a group holds only options.
 */
internal class TransportOptions : OptionGroup() {
    val port: Int? by option("-p", metavar = "<port>", help = "Port of ssh on the target")
        .int()
        .restrictTo(1, SshCommand.MAX_PORT)
        .once()

    val identity: String? by option("-i", metavar = "<file>", help = "Identity file of ssh")
        .convert { value -> SshCommand.identityProblem(value)?.let { fail(it) } ?: value }
        .once()

    val sshOptions: List<String> by option(
        "-o",
        metavar = "<option>",
        help = "Option of ssh, as Key=value. BatchMode stays yes",
    ).convert { value -> SshCommand.optionProblem(value)?.let { fail(it) } ?: value }.multiple()

    val sshCommand: String? by option(
        "--ssh-command",
        metavar = "<executable>",
        help = "Instead of ssh: an executable that runs its only argument as a shell command on the target",
    ).convert { value -> SshCommand.executableProblem(value)?.let { fail(it) } ?: value }

    val timeout: Int? by option(
        "--timeout",
        metavar = "<n>",
        help = "Seconds allowed for one sample, $MIN_TIMEOUT to $MAX_TIMEOUT. Default $DEFAULT_TIMEOUT",
    ).int().restrictTo(MIN_TIMEOUT, MAX_TIMEOUT)

    val noFds: Boolean by option("--no-fds", help = "Do not run pidin fds on the target").flag()

    /** -p, -i or -o: they go only with a destination. */
    fun sshOptionsGiven(): Boolean = port != null || identity != null || sshOptions.isNotEmpty()

    /** --timeout or --no-fds: they go only with a live target. */
    fun sampleOptionsGiven(): Boolean = timeout != null || noFds

    /** The executable of --ssh-command if given, otherwise [sshProgram] to [destination]. */
    fun transport(sshProgram: String, destination: String?): Transport {
        val command = sshCommand
        val argv = if (command != null) {
            SshCommand.custom(command)
        } else {
            SshCommand.direct(sshProgram, requireNotNull(destination) { "no destination" }, port, identity, sshOptions)
        }
        return ProcessTransport(argv)
    }

    /** The value of --timeout, or its default. */
    fun timeoutSeconds(): Int = timeout ?: DEFAULT_TIMEOUT

    fun collector(transport: Transport): Collector = Collector(transport, timeoutSeconds(), fds = !noFds)

    private companion object {
        const val DEFAULT_TIMEOUT = 30
        const val MIN_TIMEOUT = 5
        const val MAX_TIMEOUT = 600
    }
}

// A second value is a usage error: Clikt would keep the last one.
private fun <T : Any> NullableOption<T, T>.once(): NullableOption<T, T> = transformAll { values ->
    if (values.size > 1) fail("given more than once")
    values.firstOrNull()
}
