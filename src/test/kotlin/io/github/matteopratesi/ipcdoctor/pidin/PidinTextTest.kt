// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame

class PidinTextTest {
    @Test
    fun eachCharOutOfPrintableAsciiIsShownAsAQuestionMark() {
        // The char of each byte, then two chars past them and a surrogate pair.
        val chars = (0..0xFF).map { "${it.toChar()}" } + listOf("Ā", "€", "😀")
        for (c in chars) {
            val text = "a${c}b"
            assertEquals(oneByOne(text), PidinText.printable(text), c.map { it.code }.toString())
        }
        assertEquals("a??b", PidinText.printable("a😀b"))
    }

    @Test
    fun controlsInUtf8() {
        // C2 9B is U+009B, CSI for a terminal that reads C1 controls in UTF-8.
        assertEquals("a\ufffdb\ufffdc", PidinText.utf8("a\u00c2\u009bb\u007fc"))
        assertEquals("caf\u00e9 \ufffd", PidinText.utf8("caf\u00c3\u00a9 \u00ff"))
        assertEquals("audio-srv", PidinText.utf8("audio-srv"))
    }

    @Test
    fun printableTextIsReturnedAsItIs() {
        val ascii = (' '..'~').joinToString("")
        for (text in listOf(ascii, "", "audio-srv 6508566 thread 1")) assertSame(text, PidinText.printable(text))
    }

    @Test
    fun excerptIsCutThenPrintable() {
        val head = "x".repeat(PidinText.MAX_EXCERPT - 1)
        assertEquals("$head?", PidinText.excerpt("$head\tx"))
        // The tab is past the excerpt.
        assertEquals(head + "x", PidinText.excerpt(head + "x\t"))
    }

    // The reference: each char on its own.
    private fun oneByOne(text: String): String = text.map { if (it in ' '..'~') it else '?' }.joinToString("")
}
