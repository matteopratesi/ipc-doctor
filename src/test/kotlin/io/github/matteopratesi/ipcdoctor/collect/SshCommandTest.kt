// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import java.nio.charset.Charset
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class SshCommandTest {
    @Test
    fun nativeCharsetIsThatOfTheArguments() {
        assertEquals(Charset.forName(System.getProperty("sun.jnu.encoding")), SshCommand.nativeCharset)
    }

    @Test
    fun valuesInTheCharsetOfTheLocale() {
        assertEquals(List(PROBLEMS) { null }, problems("qnx-target", Charsets.US_ASCII))
        assertEquals(List(PROBLEMS) { null }, problems("qnx-target\u00e8", Charsets.ISO_8859_1))
        assertEquals(List(PROBLEMS) { null }, problems("qnx-target\u00e8\u20ac", Charsets.UTF_8))
    }

    @Test
    fun valuesOutOfTheCharsetOfTheLocale() {
        assertEquals(notIn("US-ASCII"), problems("qnx-target\u00e8", Charsets.US_ASCII))
        assertEquals(notIn("ISO-8859-1"), problems("qnx-target\u20ac", Charsets.ISO_8859_1))
        // Half of a surrogate pair is not text in any charset.
        assertEquals(notIn("UTF-8"), problems("qnx-target\ud800", Charsets.UTF_8))
    }

    @Test
    fun bytesThatWereNotRead() {
        // With LC_ALL=C the JVM reads the two bytes of U+00E8 as two U+FFFD, which would reach ssh
        // as "??". In UTF-8, U+FFFD stands for bytes that are not UTF-8: they would not reach ssh either.
        assertEquals(notIn("US-ASCII"), problems("qnx-target\ufffd\ufffd", Charsets.US_ASCII))
        assertEquals(notIn("UTF-8"), problems("qnx-target\ufffd", Charsets.UTF_8))
        assertFailsWith<IllegalArgumentException> { SshCommand.custom("/nonexistent/x\ufffd") }
        assertFailsWith<IllegalArgumentException> {
            SshCommand.direct("ssh", "qnx-target\ufffd", null, null, emptyList())
        }
    }

    @Test
    fun optionsOfTheUserBeforeThoseOfTheSession() {
        // ssh keeps the first value of an option: the user can change those of the session, ~/.ssh/config cannot.
        val session = listOf(
            "UpdateHostKeys=no",
            "ForwardAgent=no",
            "ForwardX11=no",
            "ClearAllForwardings=yes",
            "ControlMaster=no",
            "RemoteCommand=none",
            "RequestTTY=no",
        )
        assertEquals(
            listOf("ssh", "-o", "BatchMode=yes", "-p", "2222", "-i", "/nonexistent/key", "-o", "ForwardAgent=yes") +
                session.flatMap { listOf("-o", it) } + listOf("--", "root@qnx-target"),
            SshCommand.direct("ssh", "root@qnx-target", 2222, "/nonexistent/key", listOf("ForwardAgent=yes")),
        )
    }

    @Test
    fun unicodeSpacesInTheDestination() {
        for (space in listOf(' ', '\t', '\u00a0', '\u2003', '\u2028', '\u202f', '\u3000')) {
            val problem = SshCommand.destinationProblem("qnx${space}target", Charsets.UTF_8)
            assertEquals(SPACES, problem, Integer.toHexString(space.code))
        }
    }

    // The problems of [value] as destination, identity file, ssh option and executable.
    private fun problems(value: String, charset: Charset): List<String?> = listOf(
        SshCommand.destinationProblem(value, charset),
        SshCommand.identityProblem(value, charset),
        SshCommand.optionProblem("HostKeyAlias=$value", charset),
        SshCommand.executableProblem(value, charset),
    )

    private fun notIn(charset: String): List<String?> =
        List(PROBLEMS) { "a character is not in $charset, the charset of the locale" }

    private companion object {
        const val PROBLEMS = 4
        const val SPACES = "a destination cannot have spaces or control characters"
    }
}
