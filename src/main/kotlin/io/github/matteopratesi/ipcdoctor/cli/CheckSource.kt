// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

/** The source and the samples of a check: limits, defaults and usage rules shared by check and mcp. */
internal object CheckSource {
    const val MAX_DIRS = 100
    const val DEFAULT_SAMPLES = 2
    const val MAX_SAMPLES = 100
    const val DEFAULT_INTERVAL_MS = 1000
    const val MAX_INTERVAL_MS = 60_000

    /**
     * The usage error of a source given as [dirs] directories with --from, a [destination] or
     * the executable of [transport], or null. [sampling]: --samples or --interval-ms was given.
     */
    fun problem(dirs: Int, destination: Boolean, transport: TransportOptions, sampling: Boolean): String? {
        val sources = listOf(dirs > 0, destination, transport.sshCommand != null).count { it }
        val sampleOptions = sampling || transport.sampleOptionsGiven()
        return when {
            sources == 0 -> "give --from <dir>, a destination or --ssh-command <executable>"
            sources > 1 -> "give only one of --from, a destination and --ssh-command"
            dirs > MAX_DIRS -> "at most $MAX_DIRS directories with --from"
            !destination && transport.sshOptionsGiven() -> "-p, -i and -o go only with a destination"
            dirs > 0 && sampleOptions -> "--samples, --interval-ms, --timeout and --no-fds do not go with --from"
            else -> null
        }
    }
}
