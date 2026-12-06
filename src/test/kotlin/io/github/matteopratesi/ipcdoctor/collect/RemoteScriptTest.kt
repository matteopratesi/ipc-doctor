// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class RemoteScriptTest {
    @Test
    fun wholeCommand() {
        val threads = "echo \"\$m B threads\" || exit 1; timeout 7 pidin -v -F \"%a %b %N %h %J %60B\"; r=\$?; echo; " +
            "echo \"\$m E threads \$r\" || exit 1; "
        val channels = "echo \"\$m B channels\" || exit 1; timeout 7 pidin channels; r=\$?; echo; " +
            "echo \"\$m E channels \$r\" || exit 1; "
        val fds = "echo \"\$m B fds\" || exit 1; timeout 7 pidin fds; r=\$?; echo; echo \"\$m E fds \$r\" || exit 1; "
        val done = "echo \"\$m DONE\""
        assertEquals("m=IPCD-$NONCE; $threads$channels$fds$done", RemoteScript.build(NONCE, 30, fds = true))
        assertEquals("m=IPCD-$NONCE; $threads$channels$done", RemoteScript.build(NONCE, 30, fds = false))
    }

    @Test
    fun blockedWidth() {
        // Over 28, the default, a value with an 8-digit pid is followed by a space. Up to 80, pidin
        // pads the lines to the header.
        assertTrue(RemoteScript.BLOCKED_WIDTH in 29..80, "${RemoteScript.BLOCKED_WIDTH}")
    }

    @Test
    fun captureScriptAsksForTheSameThreads() {
        // scripts/capture.sh saves threads-v.txt with the command of the tool: the two change together.
        val saved = Files.readAllLines(CAPTURE_SCRIPT).single { it.startsWith(CAPTURE_THREADS) }
            .removePrefix(CAPTURE_THREADS).removeSurrounding("'")
        val start = "echo \"\$m B threads\" || exit 1; timeout ${RemoteScript.remoteTimeout(30)} "
        val run = RemoteScript.build(NONCE, 30, fds = true).substringAfter(start, "").substringBefore("; r=", "")
        assertTrue("%${RemoteScript.BLOCKED_WIDTH}B" in run, run)
        assertEquals(run, saved)
    }

    @Test
    fun timeoutOnTheTarget() {
        assertEquals(7, RemoteScript.remoteTimeout(30))
        assertEquals(1, RemoteScript.remoteTimeout(5))
        assertEquals(150, RemoteScript.remoteTimeout(600))
        assertTrue("timeout 150 pidin channels;" in RemoteScript.build(NONCE, 600, fds = true))
    }

    @Test
    fun onlyPrintableAsciiWithoutSingleQuotes() {
        for (fds in listOf(true, false)) {
            val command = RemoteScript.build(NONCE, 30, fds)
            assertTrue(command.startsWith("m=IPCD-$NONCE;"))
            assertTrue(command.all { it in ' '..'~' }, command)
            assertTrue('\'' !in command)
        }
    }

    @Test
    fun invalidNonce() {
        for (nonce in listOf("", "0123456789abcdef", NONCE.uppercase(), NONCE.dropLast(1) + ";", NONCE + "0")) {
            assertFailsWith<IllegalArgumentException>(nonce) { RemoteScript.build(nonce, 30, fds = true) }
        }
        assertFailsWith<IllegalArgumentException> { RemoteScript.build(NONCE, 0, fds = true) }
    }

    @Test
    fun newNonces() {
        val nonces = List(100) { RemoteScript.nonce() }
        assertTrue(nonces.all { Regex("[0-9a-f]{32}").matches(it) }, "$nonces")
        assertEquals(nonces.size, nonces.toSet().size)
    }

    private companion object {
        const val NONCE = "0123456789abcdef0123456789abcdef"
        const val CAPTURE_THREADS = "capture threads-v.txt "
        val CAPTURE_SCRIPT: Path = Path.of(System.getProperty("ipcd.captureScript", "scripts/capture.sh"))
    }
}
