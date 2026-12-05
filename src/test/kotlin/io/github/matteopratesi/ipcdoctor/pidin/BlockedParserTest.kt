// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.ThreadState
import io.github.matteopratesi.ipcdoctor.model.Wait
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind.REPLY
import io.github.matteopratesi.ipcdoctor.model.Wait.OnProcess.Kind.SEND
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BlockedParserTest {
    @Test
    fun mutexCountEndingACutValueIsLeftOut() {
        // It may have lost digits, as #12 cut to #1. No warning, as for a "#" without digits.
        for (value in listOf("(0x560d0cb010) 7000086-03 #0", "(0x560d0cb010) 7000086-03 #1")) {
            assertClean(Wait.OnMutex("0x560d0cb010", 7000086, 3), BlockedParser.parse("MUTEX", value, cut = true))
        }
        assertClean(
            Wait.OnMutex("0x560d0cb010", 7000086, 3, 1),
            BlockedParser.parse("MUTEX", "(0x560d0cb010) 7000086-03 #1", cut = false),
        )
    }

    @Test
    fun mutexVerboseNamesTheOwner() {
        assertClean(
            Wait.OnMutex("0x560d0cb010", 7000086, 3, 0),
            BlockedParser.parse("MUTEX", "(0x560d0cb010) self(7000086)-03 #0", cut = false),
        )
        assertClean(
            Wait.OnMutex("0x560d0cb010", 123, 7, 2),
            BlockedParser.parse("MUTEX", "(0x560d0cb010) other(123)-07 #2", cut = false),
        )
    }

    @Test
    fun mutexCutAfterTheHashHasNoCount() {
        assertClean(
            Wait.OnMutex("0x4b05a42010", 11272214, 3),
            BlockedParser.parse("MUTEX", "(0x4b05a42010) 11272214-03 #", cut = true),
        )
    }

    @Test
    fun mutexCutInsideTheTidKeepsOnlyThePid() {
        assertWarns(
            Wait.OnMutex("0x0123456789abc", 11272214),
            BlockedParser.parse("MUTEX", "(0x0123456789abc) 11272214-0", cut = true),
        )
    }

    @Test
    fun mutexNotCutEndingWithTheTidKeepsTheTid() {
        assertClean(
            Wait.OnMutex("0x0123456789abc", 11272214, 0),
            BlockedParser.parse("MUTEX", "(0x0123456789abc) 11272214-0", cut = false),
        )
    }

    @Test
    fun mutexCutInsideThePidHasNoOwner() {
        assertWarns(
            Wait.OnMutex("0x0123456789abcdef"),
            BlockedParser.parse("MUTEX", "(0x0123456789abcdef) 1127221", cut = true),
        )
    }

    @Test
    fun mutexEndingWithThePidNotCutHasNoTid() {
        assertWarns(Wait.OnMutex("0x10", 1127221), BlockedParser.parse("MUTEX", "(0x10) 1127221", cut = false))
        assertWarns(Wait.OnMutex("0x10", 1127221), BlockedParser.parse("MUTEX", "(0x10) 1127221-", cut = true))
        assertWarns(Wait.OnMutex("0x10", 12), BlockedParser.parse("MUTEX", "(0x10) self(12)", cut = false))
    }

    @Test
    fun mutexOwnerNameInACutValueGivesNoPid() {
        // A name may hold spaces, parentheses and dashes: srv(1)- may be the start of srv(1)-x(12)-03 #0,
        // whose owner is 12. In a value that may be cut, nothing shows where the name ends.
        val owners = listOf(
            "self(12)",
            "abcdefghijklmnopqrstuvwxy(1)",
            "srv(1)-",
            "self(7000086)-0",
            "self(7000086)-03 #0",
        )
        for (owner in owners) {
            assertEquals(
                Blocked(Wait.OnMutex("0x10"), "MUTEX owner pid may be cut"),
                BlockedParser.parse("MUTEX", "(0x10) $owner", cut = true),
            )
        }
        // Not cut, the name ends at the last "(pid)-".
        assertClean(
            Wait.OnMutex("0x10", 12, 3, 0),
            BlockedParser.parse("MUTEX", "(0x10) srv(1)-x(12)-03 #0", cut = false),
        )
    }

    @Test
    fun mutexOwnerWithoutANameInACutVerboseValueGivesNoPid() {
        // With -v every owner has a name, and a name may start like a pid: 123-3worker(12)-03 #0.
        for (owner in listOf("123-3", "123-", "123-03 #", "123-03 #0")) {
            assertEquals(
                Blocked(Wait.OnMutex("0x10"), "MUTEX owner pid may be cut"),
                BlockedParser.parse("MUTEX", "(0x10) $owner", cut = true, verbose = true),
            )
        }
        // Without -v pidin prints no name: the "-" shows that the pid is whole.
        assertWarns(Wait.OnMutex("0x10", 123), BlockedParser.parse("MUTEX", "(0x10) 123-3", cut = true))
        // Not cut, -v changes nothing.
        assertClean(
            Wait.OnMutex("0x10", 123, 3, 0),
            BlockedParser.parse("MUTEX", "(0x10) 123-03 #0", cut = false, verbose = true),
        )
    }

    @Test
    fun mutexAddressAlone() {
        assertClean(Wait.OnMutex("0x560d0cb010"), BlockedParser.parse("MUTEX", "(0x560d0cb010)", cut = false))
    }

    @Test
    fun replyVerboseWithSideChannels() {
        assertClean(
            Wait.OnProcess(REPLY, 6524951, "config-srv", ConnId(2, true), 1, ConnId(1, true)),
            BlockedParser.parse("REPLY", "config-srv(6524951) 2s-1-1s", cut = false),
        )
        assertClean(
            Wait.OnProcess(REPLY, 1, "procnto", ConnId(0, true), 1, ConnId(25, true)),
            BlockedParser.parse("REPLY", "procnto(1) 0s-1-25s", cut = false),
        )
    }

    @Test
    fun replyVerboseOnAnOrdinaryFd() {
        assertClean(
            Wait.OnProcess(REPLY, 49157, "devc-ser8250", ConnId(0, false), 1, ConnId(3, true)),
            BlockedParser.parse("REPLY", "devc-ser8250(49157) 0-1-3s", cut = false),
        )
    }

    @Test
    fun replyNameWithParentheses() {
        assertClean(
            Wait.OnProcess(REPLY, 12, "a(b)", ConnId(1, true), 1, ConnId(1, true)),
            BlockedParser.parse("REPLY", "a(b)(12) 1s-1-1s", cut = false),
        )
    }

    @Test
    fun replyWithMoreTextAfterThePid() {
        assertWarns(Wait.OnProcess(REPLY, 12, "srv"), BlockedParser.parse("REPLY", "srv(12) 1s-1", cut = false))
    }

    @Test
    fun replyCutInsideThePid() {
        assertWarns(null, BlockedParser.parse("REPLY", "some-long-server-nam(1127221", cut = true))
    }

    @Test
    fun cutInsideTheLastParenthesisGivesNoPid() {
        // Not the pid of an earlier parenthesis.
        val value = "x(1)yyyyyyyyyyyyy(1127221400"
        assertEquals(Blocked(null, "REPLY value may be cut"), BlockedParser.parse("REPLY", value, cut = true))
        assertEquals(Blocked(null, "SEND value may be cut"), BlockedParser.parse("SEND", "srv(12) 1s-1 (", cut = true))
        // Not cut: complete, with more text after the pid.
        assertWarns(Wait.OnProcess(REPLY, 1, "x"), BlockedParser.parse("REPLY", value, cut = false))
    }

    @Test
    fun namedPidInACutValueIsNotRead() {
        // A name may hold spaces, parentheses and dashes: srv(1) worker may be the start of
        // srv(1) worker(12) 2s-1-1s, whose pid is 12. In a value that may be cut, nothing shows where the name ends.
        val values = listOf(
            "abcdefghijklmnopqrstuvwxy(1)",
            "abcdefghijklmnopqrstuvwxy(1)worke",
            "srv(12)",
            "srv(1) worker",
            "srv(12) 1s-1",
            "config-srv(11272214) 2s-1-15",
            "procnto(1) 0s-1-25s",
        )
        for (state in listOf("REPLY", "SEND")) {
            for (value in values) {
                assertEquals(Blocked(null, "$state value may be cut"), BlockedParser.parse(state, value, cut = true))
            }
        }
        // Not cut, the name ends at the last "(pid)".
        assertClean(
            Wait.OnProcess(REPLY, 12, "srv(1) worker", ConnId(2, true), 1, ConnId(1, true)),
            BlockedParser.parse("REPLY", "srv(1) worker(12) 2s-1-1s", cut = false),
        )
        assertClean(
            Wait.OnProcess(REPLY, 1, "abcdefghijklmnopqrstuvwxy"),
            BlockedParser.parse("REPLY", "abcdefghijklmnopqrstuvwxy(1)", cut = false),
        )
    }

    @Test
    fun sendAndReplyWithPidOrName() {
        assertClean(Wait.OnProcess(SEND, 6508566), BlockedParser.parse("SEND", "6508566", cut = false))
        assertClean(Wait.OnProcess(REPLY, 12, "srv"), BlockedParser.parse("REPLY", "srv(12)", cut = false))
    }

    @Test
    fun semAndCondvar() {
        assertClean(
            Wait.OnSync(Wait.OnSync.Kind.SEM, "0x3f5e55f1d8"),
            BlockedParser.parse("SEM", "3f5e55f1d8", cut = false),
        )
        assertClean(
            Wait.OnSync(Wait.OnSync.Kind.CONDVAR, "0x3f5e40234c"),
            BlockedParser.parse("CONDVAR", "(0x3f5e40234c)", cut = false),
        )
    }

    @Test
    fun receiveAndJoin() {
        assertClean(Wait.OnChannel(1), BlockedParser.parse("RECEIVE", "1", cut = false))
        assertClean(Wait.OnThread(2), BlockedParser.parse("JOIN", "2", cut = false))
    }

    @Test
    fun numberEndingACutValueIsNotRead() {
        val cases = listOf(
            "RECEIVE" to "1",
            "JOIN" to "2",
            "SEND" to "6508566",
            "REPLY" to "652495",
            "SEM" to "3f5e55f1d8",
            "CONDVAR" to "0x3f5e40234c",
        )
        for ((state, value) in cases) {
            assertEquals(Blocked(null, "$state value may be cut"), BlockedParser.parse(state, value, cut = true))
        }
        // A parenthesis closes the address.
        assertClean(
            Wait.OnSync(Wait.OnSync.Kind.CONDVAR, "0x3f5e40234c"),
            BlockedParser.parse("CONDVAR", "(0x3f5e40234c)", cut = true),
        )
    }

    @Test
    fun emptyValueWarnsOnlyWhenAValueIsNeeded() {
        assertClean(null, BlockedParser.parse("RECEIVE", "", cut = false))
        assertClean(null, BlockedParser.parse("CONDVAR", "", cut = false))
        assertClean(null, BlockedParser.parse("READY", "", cut = false))
        for (state in listOf("SEND", "REPLY", "MUTEX", "JOIN")) {
            assertWarns(null, BlockedParser.parse(state, "", cut = false))
        }
    }

    @Test
    fun otherStatesAreNotRead() {
        assertClean(null, BlockedParser.parse("MQ_SEND", "whatever 12", cut = false))
        assertClean(null, BlockedParser.parse("READY", "io-sock(163853) 8-1-9s", cut = false))
    }

    @Test
    fun valuesNotUnderstood() {
        val cases = listOf(
            "RECEIVE" to "abc",
            "RECEIVE" to "99999999999",
            "REPLY" to "-5",
            "REPLY" to "12 34",
            "REPLY" to "srv(99999999999)",
            "JOIN" to "x",
            "SEM" to "xyz",
            "SEM" to "(3f5e55f1d8",
            "MUTEX" to "garbage",
            "MUTEX" to "(0x10) x-y",
        )
        for ((state, value) in cases) {
            val blocked = BlockedParser.parse(state, value, cut = false)
            assertNotNull(blocked.warning, "$state '$value'")
            if (state != "MUTEX") assertEquals(null, blocked.wait, "$state '$value'")
        }
    }

    @Test
    fun neverThrowsAndNeverReadsACutNumber() {
        val random = Random(SEED)
        // Every cut of a real value as well.
        val values = List(RANDOM_VALUES) { randomText(random, random.nextInt(MAX_LENGTH)) } +
            REAL_VALUES.flatMap { mutations(it, random) + (1..it.length).map(it::take) }
        val cutWarnings = mutableSetOf<String>()
        val cutWaits = mutableSetOf<KClass<out Wait>>()
        for (state in STATES) {
            for (value in values) {
                BlockedParser.parse(state, value, cut = false)
                for (verbose in listOf(false, true)) {
                    val blocked = BlockedParser.parse(state, value, cut = true, verbose = verbose)
                    checkCut(value, verbose, blocked)
                    cutWarnings += listOfNotNull(blocked.warning)
                    cutWaits += listOfNotNull(blocked.wait?.let { it::class })
                }
            }
        }
        // The values reach every rule for cut values, and checkCut sees every kind of wait read from one.
        assertEquals(CUT_WARNINGS, cutWarnings.filter { "may be cut" in it }.toSet())
        assertEquals(setOf(Wait.OnMutex::class, Wait.OnSync::class), cutWaits)
    }

    // A value that may be cut never gives the number it ends with: a bare number or address, a tid
    // not followed by a space, a count. Nor does it give a pid after a name, which may go on: only
    // a MUTEX owner pid without a name, followed by a "-", is read, and not with -v, where every
    // owner has a name.
    private fun checkCut(value: String, verbose: Boolean, blocked: Blocked) {
        val wait = blocked.wait
        assertTrue(wait !is Wait.OnChannel && wait !is Wait.OnThread && wait !is Wait.OnProcess, "'$value'")
        if (wait is Wait.OnSync) assertTrue(value.endsWith(")"), "'$value'")
        val owner = (wait as? Wait.OnMutex)?.ownerPid
        if (owner != null) {
            val bare = Regex("""^\(0x[0-9a-fA-F]+\) +0*$owner-""").containsMatchIn(value)
            assertTrue(!verbose && bare, "'$value' verbose=$verbose")
        }
        if (wait is Wait.OnMutex && wait.ownerTid != null) assertTrue(" #" in value, "MUTEX '$value'")
        if (wait is Wait.OnMutex) assertEquals(null, wait.count, "MUTEX '$value'")
    }

    private fun mutations(value: String, random: Random): List<String> = value.indices.flatMap { i ->
        val other = ALPHABET[random.nextInt(ALPHABET.length)]
        listOf(
            value.removeRange(i, i + 1),
            value.replaceRange(i, i + 1, other.toString()),
            value.substring(0, i) + other + value.substring(i),
        )
    }

    private fun randomText(random: Random, length: Int): String =
        String(CharArray(length) { ALPHABET[random.nextInt(ALPHABET.length)] })

    private fun assertClean(expected: Wait?, actual: Blocked) {
        assertEquals(Blocked(expected), actual)
    }

    private fun assertWarns(expected: Wait?, actual: Blocked) {
        assertEquals(expected, actual.wait)
        assertNotNull(actual.warning)
    }

    private companion object {
        const val SEED = 20261205
        const val RANDOM_VALUES = 500
        const val MAX_LENGTH = 40
        const val ALPHABET = "0123456789abcdefx()-s# self\t\n\r\u0085 é€"
        val CUT_WARNINGS = setOf(
            "RECEIVE value may be cut",
            "SEND value may be cut",
            "REPLY value may be cut",
            "CONDVAR value may be cut",
            "SEM value may be cut",
            "JOIN value may be cut",
            "MUTEX owner pid may be cut",
            "MUTEX owner tid may be cut",
        )
        val STATES = listOf(
            ThreadState.RECEIVE,
            ThreadState.SEND,
            ThreadState.REPLY,
            ThreadState.MUTEX,
            ThreadState.CONDVAR,
            ThreadState.SEM,
            ThreadState.JOIN,
        )
        val REAL_VALUES = listOf(
            "(0x560d0cb010) 7000086-03 #0",
            "(0x560d0cb010) self(7000086)-03 #0",
            "(0x4b05a42010) 11272214-03 #",
            "(0x4b05a42010) self(11272214)-03 #0",
            "config-srv(6524951) 2s-1-1s",
            "devc-ser8250(49157) 0-1-3s",
            "procnto(1) 0s-1-25s",
            "6524951",
            "(0x3f5e40234c)",
            "3f5e55f1d8",
        )
    }
}
