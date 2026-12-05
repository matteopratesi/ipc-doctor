// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ConnId
import io.github.matteopratesi.ipcdoctor.model.ThreadState
import io.github.matteopratesi.ipcdoctor.model.Wait

/** The wait read from a Blocked value, if any, and a warning when the value is not fully understood. */
data class Blocked(val wait: Wait?, val warning: String? = null)

/**
 * Reads the Blocked column of `pidin -F "%a %b %N %h %J %B"`, with or without `-v`.
 * Numbers are decimal. A value that may be cut never gives a number that may be incomplete.
 */
object BlockedParser {
    private val NUMBER = Regex("""\d+""")
    private val NAMED = Regex("""(?<name>.*)\((?<pid>\d+)\)""", RegexOption.DOT_MATCHES_ALL)
    private val NAMED_THEN = Regex("""(?<name>.*)\((?<pid>\d+)\)(?<rest>.+)""", RegexOption.DOT_MATCHES_ALL)
    private val VERBOSE = Regex(
        """(?<name>.*)\((?<pid>\d+)\)\s+(?<coid>\d{1,9})(?<coidSide>s?)-(?<chid>\d{1,9})-""" +
            """(?<scoid>\d{1,9})(?<scoidSide>s?)""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val SYNC = Regex("""\((?:0x)?(?<paren>[0-9a-fA-F]+)\)|(?:0x)?(?<bare>[0-9a-fA-F]+)""")
    private val NEEDS_VALUE = setOf(ThreadState.SEND, ThreadState.REPLY, ThreadState.MUTEX, ThreadState.JOIN)
    private val NUMBERED = setOf(ThreadState.RECEIVE, ThreadState.SEND, ThreadState.REPLY, ThreadState.JOIN)

    /** [value] is the column without the spaces around it. [cut] is true when the value may have lost its end. */
    fun parse(state: String, value: String, cut: Boolean): Blocked = when {
        value.isEmpty() -> Blocked(null, if (state in NEEDS_VALUE) "$state without a value" else null)
        // A number that ends a value that may be cut may have lost digits.
        cut && state in NUMBERED && NUMBER.matches(value) -> mayBeCut(state)
        else -> read(state, value, cut)
    }

    private fun read(state: String, value: String, cut: Boolean): Blocked = when (state) {
        ThreadState.RECEIVE -> number(value)?.let { Blocked(Wait.OnChannel(it)) } ?: unknown(state)
        ThreadState.JOIN -> number(value)?.let { Blocked(Wait.OnThread(it)) } ?: unknown(state)
        ThreadState.SEND -> process(Wait.OnProcess.Kind.SEND, value, cut)
        ThreadState.REPLY -> process(Wait.OnProcess.Kind.REPLY, value, cut)
        ThreadState.MUTEX -> MutexValue.parse(value, cut)
        ThreadState.CONDVAR -> sync(Wait.OnSync.Kind.CONDVAR, value, cut)
        ThreadState.SEM -> sync(Wait.OnSync.Kind.SEM, value, cut)
        else -> Blocked(null)
    }

    // pid; name(pid); with -v, name(pid) coid-chid-scoid.
    private fun process(kind: Wait.OnProcess.Kind, value: String, cut: Boolean): Blocked {
        val pid = number(value)
        val verbose = VERBOSE.matchEntire(value)
        val named = NAMED.matchEntire(value)
        val namedThen = NAMED_THEN.matchEntire(value)
        return when {
            pid != null -> Blocked(Wait.OnProcess(kind, pid))
            cut && pidMayBeCut(value, named, namedThen) -> mayBeCut(kind.name)
            verbose != null -> verbose(kind, verbose, cut)
            named != null -> named(kind, named, null)
            namedThen != null -> named(kind, namedThen, "${kind.name} value has more text after the pid")
            else -> unknown(kind.name)
        }
    }

    // In a value that may be cut, a parenthesis left open lost the pid, and "name(pid)" may be the
    // start of a longer name: only a space and more text after the ")" show that the pid is complete.
    private fun pidMayBeCut(value: String, named: MatchResult?, namedThen: MatchResult?): Boolean {
        val rest = namedThen?.text("rest").orEmpty()
        val goesOn = rest.startsWith(' ') && rest.isNotBlank()
        return value.lastIndexOf('(') > value.lastIndexOf(')') || named != null || (namedThen != null && !goesOn)
    }

    private fun verbose(kind: Wait.OnProcess.Kind, match: MatchResult, cut: Boolean): Blocked {
        val pid = match.int("pid")
        // A cut value without the final "s" may have lost digits of the scoid.
        val scoid = if (cut && match.text("scoidSide").isNullOrEmpty()) null else connId(match, "scoid", "scoidSide")
        val coid = connId(match, "coid", "coidSide")
        return if (pid == null) {
            unknown(kind.name)
        } else {
            Blocked(Wait.OnProcess(kind, pid, nameOf(match), coid, match.int("chid"), scoid))
        }
    }

    private fun named(kind: Wait.OnProcess.Kind, match: MatchResult, warning: String?): Blocked {
        val pid = match.int("pid")
        return if (pid == null) unknown(kind.name) else Blocked(Wait.OnProcess(kind, pid, nameOf(match)), warning)
    }

    private fun nameOf(match: MatchResult): String? = match.text("name")?.takeIf { it.isNotEmpty() }

    private fun connId(match: MatchResult, id: String, side: String): ConnId? =
        match.int(id)?.let { ConnId(it, match.text(side) == "s") }

    // Only the address in parentheses is complete in a value that may be cut.
    private fun sync(kind: Wait.OnSync.Kind, value: String, cut: Boolean): Blocked {
        val match = SYNC.matchEntire(value)
        val paren = match?.text("paren")
        val hex = paren ?: match?.text("bare")
        return when {
            hex == null -> unknown(kind.name)
            cut && paren == null -> mayBeCut(kind.name)
            else -> Blocked(Wait.OnSync(kind, "0x" + hex.lowercase()))
        }
    }

    private fun number(text: String): Int? = if (NUMBER.matches(text)) text.toIntOrNull() else null

    private fun unknown(state: String) = Blocked(null, "$state value not understood")

    private fun mayBeCut(state: String) = Blocked(null, "$state value may be cut")
}

/** MUTEX: `(0xaddr)`, then the owner as `pid-tid` or `name(pid)-tid`, then `#count`. */
private object MutexValue {
    private const val NOT_UNDERSTOOD = "MUTEX owner not understood"
    private val ADDRESS = Regex("""\((?<addr>0x[0-9a-fA-F]+)\)(?: +(?<owner>.+))?""", RegexOption.DOT_MATCHES_ALL)
    private val OWNER = Regex(
        """(?:(?<name>.*)\((?<npid>\d+)\)|(?<pid>\d+))-(?<tid>\d{1,9})(?<hash> +#(?<count>\d{0,9}))?""",
        RegexOption.DOT_MATCHES_ALL,
    )
    private val PID_ONLY = Regex("""(?:.*)\((?<npid>\d+)\)-?|(?<pid>\d+)-""", RegexOption.DOT_MATCHES_ALL)
    private val DIGITS = Regex("""\d+""")

    fun parse(value: String, cut: Boolean): Blocked {
        val match = ADDRESS.matchEntire(value)
        val addr = match?.text("addr")?.lowercase()
        val owner = match?.text("owner")?.let { owner(it, cut) } ?: Owner()
        return if (addr == null) {
            Blocked(null, "MUTEX value not understood")
        } else {
            Blocked(Wait.OnMutex(addr, owner.pid, owner.tid, owner.count), owner.warning)
        }
    }

    private fun owner(text: String, cut: Boolean): Owner {
        val full = OWNER.matchEntire(text)
        val pidOnly = PID_ONLY.matchEntire(text)
        return when {
            full != null -> full(full, cut)
            // "name(pid)" may be the start of a longer name, unless a "-" follows it.
            pidOnly != null && cut && !text.endsWith('-') -> Owner(warning = "MUTEX owner pid may be cut")
            pidOnly != null -> withoutTid(pidOnly.int("npid") ?: pidOnly.int("pid"))
            DIGITS.matches(text) && cut -> Owner(warning = "MUTEX owner pid may be cut")
            DIGITS.matches(text) -> withoutTid(text.toIntOrNull())
            else -> Owner(warning = NOT_UNDERSTOOD)
        }
    }

    private fun full(match: MatchResult, cut: Boolean): Owner {
        val pid = match.int("npid") ?: match.int("pid")
        // The tid is complete when a space follows it, or when nothing was cut.
        val tid = if (match.text("hash") != null || !cut) match.int("tid") else null
        // The count ends the value: if it may be cut, it is left out without a warning, as after a bare "#".
        val count = if (cut) null else match.text("count")?.toIntOrNull()
        return when {
            pid == null -> Owner(warning = NOT_UNDERSTOOD)
            tid == null -> Owner(pid, warning = "MUTEX owner tid may be cut")
            else -> Owner(pid, tid, count)
        }
    }

    private fun withoutTid(pid: Int?): Owner =
        if (pid == null) Owner(warning = NOT_UNDERSTOOD) else Owner(pid, warning = "MUTEX owner without a tid")
}

private data class Owner(
    val pid: Int? = null,
    val tid: Int? = null,
    val count: Int? = null,
    val warning: String? = null,
)
