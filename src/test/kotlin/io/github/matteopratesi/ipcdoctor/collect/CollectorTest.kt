// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.collect

import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.pidin.CaptureDir
import io.github.matteopratesi.ipcdoctor.pidin.SnapshotBuilder
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CollectorTest {
    @Test
    fun replayOfEachCapture() {
        val scenarios = Files.list(TESTDATA).use { list -> list.filter { Files.isDirectory(it) }.toList() }
        assertEquals(9, scenarios.size)
        for (dir in scenarios) {
            val transport = Fake { exited(replay(dir, nonceOf(it))) }
            val sample = Collector(transport, 30, fds = true, nonce = { NONCE }, clock = { CLOCK }).sample(3)
            val expected = SnapshotBuilder.build(CaptureDir.read(dir))
            val taken = sample as Sample.Taken
            val live = expected.copy(seq = 3, takenAt = "2026-12-05T10:15:30Z", threadsVerbose = true)
            assertEquals(live, taken.snapshot, "$dir")
            assertEquals(emptyList(), taken.notes, "$dir")
            assertEquals(listOf(RemoteScript.build(NONCE, 30, fds = true)), transport.commands)
        }
    }

    @Test
    fun failedRuns() {
        val noisy = "\u001b[31m" + "x".repeat(10_000)
        val cases = listOf(
            TransportResult.TimedOut("late") to "ssh timed out (--timeout 30)",
            TransportResult.NotStarted("No such file or directory") to "cannot start ssh: No such file or directory",
            TransportResult.TooLarge("") to "output of ssh larger than 8388608 bytes",
            TransportResult.Exited(255, "", "\nssh: connect to host t port 22: Connection refused\n\n") to
                "ssh exited with status 255: ssh: connect to host t port 22: Connection refused",
            TransportResult.Exited(255, "", "$HOST_KEY_BANNER\n$STRICT\nHost key verification failed.\n") to
                "ssh exited with status 255: $STRICT | Host key verification failed.",
            TransportResult.Exited(255, "", "$BAD_OPTION\n$TERMINATING\n") to "ssh exited with status 255: $BAD_OPTION | $TERMINATING",
            TransportResult.Exited(1, "", "") to "ssh exited with status 1",
            TransportResult.Exited(255, "", noisy) to "ssh exited with status 255: ?[31m" + "x".repeat(195),
            TransportResult.Exited(0, "", "") to "no pidin output from ssh",
            TransportResult.Exited(0, "$PREFIX B fds\n", "") to "unexpected marker in the output of ssh",
        )
        for ((result, reason) in cases) {
            assertEquals(Sample.Failed(reason, emptyList()), collector(Fake { result }).sample(1), reason)
        }
    }

    @Test
    fun fdsTimedOut() {
        val text = section("threads", THREADS) + section("channels", "") + section("fds", "", 124) + "$PREFIX DONE\n"
        val sample = collector(Fake { exited(text) }).sample(1) as Sample.Taken
        assertEquals(SourceStatus.TIMEOUT, sample.snapshot.sources.fds)
        assertEquals(listOf("pidin fds timed out on the target"), sample.notes)
    }

    @Test
    fun threadListThatCannotBeRead() {
        val cases = mapOf(
            124 to "the thread list timed out on the target",
            127 to "timeout or pidin not found on the target (exit status 127)",
            2 to "pidin exit status 2 on the target",
        )
        for ((status, reason) in cases) {
            val text = section("threads", "", status) + section("channels", "") + section("fds", "") + "$PREFIX DONE\n"
            assertEquals(Sample.Failed(reason, emptyList()), collector(Fake { exited(text) }).sample(1))
        }
        val garbage = section("threads", "garbage line") + section("channels", "") + section("fds", "") +
            "$PREFIX DONE\n"
        val why = "cannot read the thread list: threads-v.txt:1: unexpected header: 'garbage line'"
        assertEquals(Sample.Failed(why, emptyList()), collector(Fake { exited(garbage) }).sample(1))
        val cut = section("threads", THREADS) + "$PREFIX B channels\n"
        val sample = collector(Fake { exited(cut) }).sample(1) as Sample.Taken
        assertEquals(SourceStatus.ERROR, sample.snapshot.sources.channels)
    }

    @Test
    fun standardErrorOfARunThatWorked() {
        val sections = section("threads", THREADS) + section("channels", "") + section("fds", "")
        val text = "motd\n" + sections + "$PREFIX DONE\n"
        val stderr = (1..7).joinToString("") { "line $it\u0007\n" }
        val sample = collector(Fake { TransportResult.Exited(0, text, stderr) }).sample(1) as Sample.Taken
        val target = (1..5).map { "target: line $it?" }
        assertEquals(listOf("1 lines outside the pidin output ignored") + target, sample.notes)
    }

    @Test
    fun withoutFds() {
        val transport = Fake { exited(section("threads", THREADS) + section("channels", "") + "$PREFIX DONE\n") }
        val sample = Collector(transport, 30, fds = false, nonce = { NONCE }).sample(1) as Sample.Taken
        assertEquals(SourceStatus.MISSING, sample.snapshot.sources.fds)
        assertEquals(listOf(RemoteScript.build(NONCE, 30, fds = false)), transport.commands)
    }

    @Test
    fun aNewNonceForEachSample() {
        val transport = Fake { exited(replay(TESTDATA.resolve("ok-idle"), nonceOf(it))) }
        val collector = Collector(transport, 30, fds = true)
        assertTrue(collector.sample(1) is Sample.Taken)
        assertTrue(collector.sample(2) is Sample.Taken)
        val nonces = transport.commands.map(::nonceOf)
        assertEquals(2, nonces.toSet().size)
    }

    private fun collector(transport: Transport) = Collector(transport, 30, fds = true, nonce = { NONCE })

    private fun exited(stdout: String) = TransportResult.Exited(0, stdout, "")

    // What the remote script prints for a capture directory.
    private fun replay(dir: Path, nonce: String): String {
        val threads = listOf("threads-v.txt", "threads.txt").map(dir::resolve).first { Files.exists(it) }
        val prefix = "IPCD-$nonce"
        fun section(name: String, file: Path) =
            "$prefix B $name\n${Files.readString(file, Charsets.ISO_8859_1)}\n$prefix E $name 0\n"
        return section("threads", threads) + section("channels", dir.resolve("channels.txt")) +
            section("fds", dir.resolve("fds.txt")) + "$prefix DONE\n"
    }

    private fun section(name: String, output: String, status: Int = 0) =
        "$PREFIX B $name\n$output\n$PREFIX E $name $status\n"

    private fun nonceOf(command: String): String = command.removePrefix("m=IPCD-").substringBefore(';')

    private class Fake(private val answer: (String) -> TransportResult) : Transport {
        val commands = mutableListOf<String>()
        override val program = "ssh"

        override fun run(remoteCommand: String, limits: Limits): TransportResult {
            commands += remoteCommand
            assertEquals(Limits(30, 8 * 1024 * 1024, 8192), limits)
            return answer(remoteCommand)
        }

        override fun close() = Unit
    }

    private companion object {
        val TESTDATA: Path = Path.of(System.getProperty("ipcd.testdata", "testdata/pidin"))
        const val NONCE = "0123456789abcdef0123456789abcdef"
        const val PREFIX = "IPCD-$NONCE"
        // What ssh writes before the cause when the key of the host has changed.
        val HOST_KEY_BANNER = "@".repeat(59) + "\n@    WARNING: REMOTE HOST IDENTIFICATION HAS CHANGED!     @\n" + "@".repeat(59)
        const val STRICT = "Host key for t has changed and you have requested strict checking."
        const val BAD_OPTION = "/home/u/.ssh/config: line 3: Bad configuration option: forwardagnet"
        const val TERMINATING = "/home/u/.ssh/config: terminating, 1 bad configuration options"
        val CLOCK: Instant = Instant.parse("2026-12-05T10:15:30.123456Z")
        val THREADS = Files.readString(TESTDATA.resolve("ok-idle/threads-v.txt"), Charsets.ISO_8859_1)
    }
}
