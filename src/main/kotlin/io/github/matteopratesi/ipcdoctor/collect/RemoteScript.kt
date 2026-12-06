// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import java.security.SecureRandom
import java.util.HexFormat

/**
 * The command that takes one sample on the target: the three `pidin` outputs between marker
 * lines that carry a nonce. Built only from constants, the nonce and a number. Each `pidin` runs
 * under `timeout` on the target, so that one that hangs ends before the host gives up.
 */
object RemoteScript {
    const val THREADS = "threads"
    const val CHANNELS = "channels"
    const val FDS = "fds"
    const val NONCE_LENGTH = 32

    /**
     * Width of the Blocked column: `pidin -v` cuts SEND and REPLY values to it, 28 if not asked.
     * Up to 80, every line but a MUTEX one of `-v` is as long as the header.
     */
    const val BLOCKED_WIDTH = 60

    private const val SHARE = 4
    private val NONCE = Regex("[0-9a-f]{$NONCE_LENGTH}")
    private val random = SecureRandom()

    fun build(nonce: String, timeoutSeconds: Int, fds: Boolean): String {
        require(NONCE.matches(nonce)) { "the nonce must be $NONCE_LENGTH lowercase hex digits" }
        require(timeoutSeconds >= 1) { "timeoutSeconds must be at least 1" }
        val limit = remoteTimeout(timeoutSeconds)
        val sections = listOf(
            THREADS to "pidin -v -F \"%a %b %N %h %J %${BLOCKED_WIDTH}B\"",
            CHANNELS to "pidin channels",
        ) + if (fds) listOf(FDS to "pidin fds") else emptyList()
        val steps = sections.joinToString("") { (section, command) ->
            "echo \"\$m B $section\" || exit 1; timeout $limit $command; r=\$?; echo; " +
                "echo \"\$m E $section \$r\" || exit 1; "
        }
        return "m=IPCD-$nonce; ${steps}echo \"\$m DONE\""
    }

    /** Seconds for each `pidin` on the target: a quarter of those for the sample, at least 1. */
    fun remoteTimeout(timeoutSeconds: Int): Int = maxOf(1, timeoutSeconds / SHARE)

    /** A new nonce: [NONCE_LENGTH] lowercase hex digits from a secure random source. */
    fun nonce(): String = HexFormat.of().formatHex(ByteArray(NONCE_LENGTH / 2).also(random::nextBytes))
}
