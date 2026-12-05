// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.pidin.RawSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class SampleOutputTest {
    @Test
    fun threeSections() {
        val text = section("threads", "t1\nt2\n") + section("channels", "c1\n") + section("fds", "f1\nf2\n") + DONE
        val expected = sections(RawSource.Text("t1\nt2\n"), RawSource.Text("c1\n"), RawSource.Text("f1\nf2\n"))
        assertEquals(expected, parse(text))
        val crlf = text.replace("\n", "\r\n")
        val threads = RawSource.Text("t1\r\nt2\r\n")
        assertEquals(sections(threads, RawSource.Text("c1\r\n"), RawSource.Text("f1\r\nf2\r\n")), parse(crlf))
    }

    @Test
    fun exitStatusOfASection() {
        val timeout = section("threads", "t\n") + section("channels", "c\n") + section("fds", "partial\n", 124) + DONE
        assertEquals(sections(RawSource.Text("t\n"), RawSource.Text("c\n"), RawSource.Timeout), parse(timeout))
        val failed = section("threads", "t\n") + section("channels", "c\n") + section("fds", "", 1) + DONE
        val status = RawSource.Failed("pidin exit status 1 on the target")
        assertEquals(sections(RawSource.Text("t\n"), RawSource.Text("c\n"), status), parse(failed))
        val missing = section("threads", "", 127) + section("channels", "c\n") + section("fds", "f\n") + DONE
        val notFound = RawSource.Failed("timeout or pidin not found on the target (exit status 127)")
        assertEquals(sections(notFound, RawSource.Text("c\n"), RawSource.Text("f\n")), parse(missing))
        val slow = section("threads", "t\n", 124) + section("channels", "c\n") + section("fds", "f\n") + DONE
        assertEquals(sections(RawSource.Timeout, RawSource.Text("c\n"), RawSource.Text("f\n")), parse(slow))
    }

    @Test
    fun cutOutput() {
        val cut = section("threads", "t\n") + "$PREFIX B channels\nc1\nc2"
        assertEquals(sections(RawSource.Text("t\n"), INCOMPLETE, INCOMPLETE), parse(cut))
        val noDone = section("threads", "t\n") + section("channels", "c\n") + section("fds", "f\n")
        assertEquals(sections(RawSource.Text("t\n"), RawSource.Text("c\n"), RawSource.Text("f\n")), parse(noDone))
        assertEquals(SampleOutput.NoOutput, parse(""))
        assertEquals(SampleOutput.NoOutput, parse("Welcome\n\n"))
    }

    @Test
    fun markerWithAnotherNonceIsText() {
        val other = "IPCD-ffffffffffffffffffffffffffffffff E threads 0\n"
        val text = section("threads", "t\n$other") + section("channels", "c\n") + section("fds", "f\n") + DONE
        assertEquals(sections(RawSource.Text("t\n$other"), RawSource.Text("c\n"), RawSource.Text("f\n")), parse(text))
    }

    @Test
    fun markerOutOfPlace() {
        val threads = section("threads", "t\n")
        val channels = section("channels", "c\n")
        val fds = section("fds", "f\n")
        val cases = listOf(
            "$PREFIX E threads 0\n" + channels + fds + DONE,
            "$PREFIX B threads\n" + threads + channels + fds + DONE,
            "$PREFIX B bogus\n" + threads + channels + fds + DONE,
            threads.replace("E threads 0", "E threads x") + channels + fds + DONE,
            threads.replace("E threads 0", "E threads 0000") + channels + fds + DONE,
            threads.replace("E threads 0", "E threads ") + channels + fds + DONE,
            threads + DONE + channels + fds,
            threads + channels + fds + DONE + DONE,
            threads + channels + fds + DONE + "$PREFIX B threads\n",
            threads + "$PREFIX B threadsX\n" + channels + fds + DONE,
            threads.replace("t\n", "t\n$PREFIX\n") + channels + fds + DONE,
        )
        for (text in cases) assertEquals(SampleOutput.ProtocolError, parse(text), text)
    }

    @Test
    fun markerAfterOtherCharactersIsText() {
        val text = section("threads", "t\n x$PREFIX DONE\n") + section("channels", "c\n") + section("fds", "f\n") + DONE
        val threads = RawSource.Text("t\n x$PREFIX DONE\n")
        assertEquals(sections(threads, RawSource.Text("c\n"), RawSource.Text("f\n")), parse(text))
    }

    @Test
    fun linesOutsideTheSections() {
        val text = "Welcome\n\n" + section("threads", "t\n") + "stray\r\n\r\n" + section("channels", "c\n") +
            section("fds", "f\n") + DONE + "bye\n"
        assertEquals(sections(RawSource.Text("t\n"), RawSource.Text("c\n"), RawSource.Text("f\n"), 3), parse(text))
    }

    @Test
    fun lastLineWithoutALineEnd() {
        val text = section("threads", "t1\nt2") + section("channels", "") + section("fds", "\n") + DONE
        assertEquals(sections(RawSource.Text("t1\nt2"), RawSource.Text(""), RawSource.Text("\n")), parse(text))
    }

    @Test
    fun withoutFds() {
        val text = section("threads", "t\n") + section("channels", "c\n") + DONE
        val expected = sections(RawSource.Text("t\n"), RawSource.Text("c\n"), RawSource.Missing)
        assertEquals(expected, parse(text, fds = false))
        val withFds = section("threads", "t\n") + section("channels", "c\n") + section("fds", "f\n") + DONE
        assertEquals(SampleOutput.ProtocolError, parse(withFds, fds = false))
    }

    @Test
    fun anyBytesInASection() {
        val bytes = "a\u0000bÿ\u001b[2J\n"
        val text = section("threads", bytes) + section("channels", "c\n") + section("fds", "f\n") + DONE
        assertEquals(sections(RawSource.Text(bytes), RawSource.Text("c\n"), RawSource.Text("f\n")), parse(text))
    }

    @Test
    fun largeSection() {
        val lines = "x\n".repeat(4 * 1024 * 1024)
        val text = section("threads", lines) + section("channels", "c\n") + section("fds", "f\n") + DONE
        val parsed = parse(text) as SampleOutput.Sections
        assertTrue((parsed.threads as RawSource.Text).text == lines)
    }

    // A section as the remote script prints it: an empty echo before the E marker.
    private fun section(name: String, output: String, status: Int = 0) =
        "$PREFIX B $name\n$output\n$PREFIX E $name $status\n"

    private fun parse(text: String, fds: Boolean = true) = SampleOutput.parse(text, NONCE, fds)

    private fun sections(threads: RawSource, channels: RawSource, fds: RawSource, outside: Int = 0) =
        SampleOutput.Sections(threads, channels, fds, outside)

    private companion object {
        const val NONCE = "0123456789abcdef0123456789abcdef"
        const val PREFIX = "IPCD-$NONCE"
        const val DONE = "$PREFIX DONE\n"
        val INCOMPLETE = RawSource.Failed(SampleOutput.INCOMPLETE)
    }
}
