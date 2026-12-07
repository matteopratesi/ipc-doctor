// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import java.nio.charset.Charset

/**
 * The program and arguments that reach the target, without the remote command that follows
 * them. Each value given by the user is one argument of its own and never part of the remote
 * command. The `problem` functions say why a value is refused, or return null. A value must be
 * text of [nativeCharset]: otherwise the child would get other bytes than those given.
 */
object SshCommand {
    const val MAX_PORT = 65535
    private const val BATCH_MODE = "BatchMode"

    /** The charset in which the JVM passes arguments to a child process: that of the system. */
    internal val nativeCharset: Charset = localeCharset()

    /**
     * Options after those of the user, who can change them; the values of ~/.ssh/config cannot, as ssh
     * keeps the first value of an option. No new keys in known_hosts, and a session that carries the
     * command alone: no agent, X11 or port forwarding, no remote command or terminal. ControlMaster=no
     * goes with ForwardAgent=no: a master opened without the agent would take it from the interactive
     * sessions that reuse it.
     */
    internal val SESSION_OPTIONS = listOf(
        "UpdateHostKeys=no",
        "ForwardAgent=no",
        "ForwardX11=no",
        "ClearAllForwardings=yes",
        "ControlMaster=no",
        "RemoteCommand=none",
        "RequestTTY=no",
    )

    /**
     * `ssh -o BatchMode=yes [-p <port>] [-i <identity>] [-o <option>]... [-o <session option>]... -- <destination>`.
     * BatchMode comes first, as ssh keeps the first value of an option; [SESSION_OPTIONS] come after the
     * options of the user, who can change them.
     */
    fun direct(
        program: String,
        destination: String,
        port: Int?,
        identity: String?,
        options: List<String>,
    ): List<String> {
        val problem = destinationProblem(destination) ?: port?.let { portProblem(it) }
            ?: identity?.let { identityProblem(it) } ?: options.firstNotNullOfOrNull { optionProblem(it) }
        require(problem == null) { problem.orEmpty() }
        return buildList {
            addAll(listOf(program, "-o", "$BATCH_MODE=yes"))
            port?.let { addAll(listOf("-p", "$it")) }
            identity?.let { addAll(listOf("-i", it)) }
            for (option in options) addAll(listOf("-o", option))
            for (option in SESSION_OPTIONS) addAll(listOf("-o", option))
            addAll(listOf("--", destination))
        }
    }

    /** An executable that takes the remote command as its only argument and runs it on the target. */
    fun custom(executable: String): List<String> {
        val problem = executableProblem(executable)
        require(problem == null) { problem.orEmpty() }
        return listOf(executable)
    }

    // Any Unicode space, U+00A0 included: no host name has one.
    fun destinationProblem(value: String, charset: Charset = nativeCharset): String? = when {
        value.isEmpty() -> "empty destination"
        value.startsWith("-") -> "a destination cannot start with '-'"
        value.any { it.isWhitespace() || it.isISOControl() } -> "a destination cannot have spaces or control characters"
        else -> encodingProblem(value, charset)
    }

    fun portProblem(value: Int): String? = if (value in 1..MAX_PORT) null else "port out of range: $value"

    fun identityProblem(value: String, charset: Charset = nativeCharset): String? =
        if (value.isEmpty()) "empty identity file" else encodingProblem(value, charset)

    fun optionProblem(value: String, charset: Charset = nativeCharset): String? = when {
        value.isEmpty() -> "empty ssh option"
        value.first().let { it !in 'a'..'z' && it !in 'A'..'Z' } -> "an ssh option must start with a letter"
        value.any { it.isISOControl() } -> "an ssh option cannot have control characters"
        value.startsWith(BATCH_MODE, ignoreCase = true) -> "$BATCH_MODE cannot be changed"
        else -> encodingProblem(value, charset)
    }

    fun executableProblem(value: String, charset: Charset = nativeCharset): String? =
        if (value.isEmpty()) "empty executable" else encodingProblem(value, charset)

    // U+FFFD is what the JVM reads in place of bytes that are not text of the charset: those bytes
    // would not reach the child either.
    private fun encodingProblem(value: String, charset: Charset): String? =
        if (REPLACEMENT !in value && charset.newEncoder().canEncode(value)) {
            null
        } else {
            "a character is not in ${charset.name()}, the charset of the locale"
        }

    // sun.jnu.encoding, from the locale: the JVM reads its arguments and passes those of a child in it.
    private fun localeCharset(): Charset = try {
        System.getProperty("sun.jnu.encoding")?.let { Charset.forName(it) }?.takeIf { it.canEncode() }
            ?: Charset.defaultCharset()
    } catch (ignored: IllegalArgumentException) {
        Charset.defaultCharset()
    }

    private const val REPLACEMENT = '\uFFFD'
}
