// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

/**
 * The program and arguments that reach the target, without the remote command that follows
 * them. Each value given by the user is one argument of its own and never part of the remote
 * command. The `problem` functions say why a value is refused, or return null.
 */
object SshCommand {
    const val MAX_PORT = 65535
    private const val BATCH_MODE = "BatchMode"

    /**
     * `ssh -o BatchMode=yes [-p <port>] [-i <identity>] [-o <option>]... -o UpdateHostKeys=no -- <destination>`.
     * BatchMode comes first, as ssh keeps the first value of an option; UpdateHostKeys comes after the
     * options of the user, who can change it.
     */
    fun direct(
        program: String,
        destination: String,
        port: Int?,
        identity: String?,
        options: List<String>,
    ): List<String> {
        val problem = destinationProblem(destination) ?: port?.let(::portProblem)
            ?: identity?.let(::identityProblem) ?: options.firstNotNullOfOrNull(::optionProblem)
        require(problem == null) { problem.orEmpty() }
        return buildList {
            addAll(listOf(program, "-o", "$BATCH_MODE=yes"))
            port?.let { addAll(listOf("-p", "$it")) }
            identity?.let { addAll(listOf("-i", it)) }
            for (option in options) addAll(listOf("-o", option))
            addAll(listOf("-o", "UpdateHostKeys=no", "--", destination))
        }
    }

    /** An executable that takes the remote command as its only argument and runs it on the target. */
    fun custom(executable: String): List<String> {
        require(executable.isNotEmpty()) { "empty executable" }
        return listOf(executable)
    }

    fun destinationProblem(value: String): String? = when {
        value.isEmpty() -> "empty destination"
        value.startsWith("-") -> "a destination cannot start with '-'"
        value.any { it == ' ' || it.isISOControl() } -> "a destination cannot have spaces or control characters"
        else -> null
    }

    fun portProblem(value: Int): String? = if (value in 1..MAX_PORT) null else "port out of range: $value"

    fun identityProblem(value: String): String? = if (value.isEmpty()) "empty identity file" else null

    fun optionProblem(value: String): String? = when {
        value.isEmpty() -> "empty ssh option"
        value.first().let { it !in 'a'..'z' && it !in 'A'..'Z' } -> "an ssh option must start with a letter"
        value.any { it.isISOControl() } -> "an ssh option cannot have control characters"
        value.startsWith(BATCH_MODE, ignoreCase = true) -> "$BATCH_MODE cannot be changed"
        else -> null
    }
}
