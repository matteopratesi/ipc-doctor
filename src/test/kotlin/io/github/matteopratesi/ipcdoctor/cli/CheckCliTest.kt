// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import io.github.matteopratesi.ipcdoctor.collect.RemoteScript
import io.github.matteopratesi.ipcdoctor.collect.SshCommand
import io.github.matteopratesi.ipcdoctor.graph.Report
import io.github.matteopratesi.ipcdoctor.graph.Verdict
import io.github.matteopratesi.ipcdoctor.graph.reportJson
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CheckCliTest {
    private val pauses = mutableListOf<Long>()
    private val hooks = mutableListOf<() -> Unit>()
    private val host = Host(sshProgram = "/nonexistent/x", pause = { pauses += it }, onShutdown = { hooks += it })

    @Test
    fun eachScenario() {
        val expected = mapOf(
            "baseline-idle" to 0,
            "ok-idle" to 0,
            "slow-chain" to 0,
            "msg-deadlock" to 1,
            "mutex-deadlock" to 1,
            "mixed-deadlock" to 1,
            "mutex-deadlock-long-pid" to 1,
            "msg-deadlock-long-pid" to 1,
            "mixed-deadlock-long-pid" to 1,
        )
        for ((scenario, status) in expected) {
            val text = ipcdoctor("check", "--from", "$TESTDATA/$scenario")
            assertEquals(status, text.status, scenario)
            val first = if (status == 1) "DEADLOCK: 1 cycle" else "OK: no deadlock in 1 sample"
            assertEquals(first, text.out.lines().first(), scenario)
            assertEquals("", text.err, scenario)
            val json = ipcdoctor("check", "--from", "$TESTDATA/$scenario", "--format", "json")
            assertEquals(status, json.status, scenario)
            assertEquals(if (status == 1) Verdict.DEADLOCK else Verdict.OK, report(json.out).verdict, scenario)
        }
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun severalDirectories() {
        val msg = "$TESTDATA/msg-deadlock"
        val idle = "$TESTDATA/ok-idle"
        val twice = ipcdoctor("check", "--from", msg, "--from", msg, "--format", "json")
        assertEquals(1, twice.status)
        val confirmed = report(twice.out)
        assertEquals(2, confirmed.samples)
        assertEquals(2, confirmed.confirmAfter)
        assertEquals(listOf(2), confirmed.deadlocks.map { it.confirmedInSamples })
        val gone = ipcdoctor("check", "--from", msg, "--from", idle)
        assertEquals(0, gone.status)
        assertEquals(
            "ipcdoctor: warning: sample 2: a cycle was not seen again: " +
                "audio-srv 6508566 thread 1, config-srv 6524951 thread 1\n",
            gone.err,
        )
        val late = ipcdoctor("check", "--from", idle, "--from", msg, "--format", "json")
        assertEquals(0, late.status)
        assertEquals(listOf(1), report(late.out).unconfirmed.map { it.confirmedInSamples })
        val text = ipcdoctor("check", "--from", idle, "--from", msg).out
        assertTrue(text.startsWith("OK: no deadlock in 2 samples\n\nUnconfirmed cycle 1, in 1 of 2 samples:\n"), text)
        assertTrue(text.endsWith("\n\nOther blocking waits: none\n\nRun the check again to confirm.\n"), text)
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun helpOfTheShortOptions() {
        val help = ipcdoctor("check", "--help")
        assertEquals(0, help.status)
        for (option in listOf("-p <port>", "-i <file>", "-o <option>")) {
            assertTrue(help.out.lines().any { it.startsWith("  $option ") }, "$option: ${help.out}")
        }
        // As the help used to show them: "=" would be part of the value.
        assertFalse(Regex("""-[pio]=""").containsMatchIn(help.out), help.out)
        assertTrue("  --from=<dir> " in help.out, help.out)
        assertTrue("  --timeout=<n> " in help.out, help.out)
        assertTrue("Seconds allowed for one sample, 5 to 600. Default 30" in help.out, help.out)
    }

    @Test
    fun usageErrors() {
        val cases = listOf(
            listOf("check"),
            listOf("check", "--from"),
            listOf("check", "--from", ""),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--format", "xml"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--report", ""),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--bogus"),
            listOf("check") + List(101) { listOf("--from", "$TESTDATA/ok-idle") }.flatten(),
            // One source, and the options that go with it.
            listOf("check", "--from", "$TESTDATA/ok-idle", "--ssh-command", "/bin/true"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "qnx-target"),
            listOf("check", "--ssh-command", "/bin/true", "qnx-target"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--samples", "2"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--interval-ms", "0"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--timeout", "30"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "--no-fds"),
            listOf("check", "--from", "$TESTDATA/ok-idle", "-p", "22"),
            listOf("check", "--ssh-command", "/bin/true", "-p", "22"),
            listOf("check", "--ssh-command", "/bin/true", "-i", "/nonexistent/key"),
            listOf("check", "--ssh-command", "/bin/true", "-o", "ConnectTimeout=5"),
            listOf("check", "--samples", "2"),
            // Values out of their limits.
            listOf("check", "--ssh-command", ""),
            listOf("check", "--ssh-command", "/bin/true", "--samples", "0"),
            listOf("check", "--ssh-command", "/bin/true", "--samples", "101"),
            listOf("check", "--ssh-command", "/bin/true", "--interval-ms", "-1"),
            listOf("check", "--ssh-command", "/bin/true", "--interval-ms", "60001"),
            listOf("check", "--ssh-command", "/bin/true", "--timeout", "4"),
            listOf("check", "--ssh-command", "/bin/true", "--timeout", "601"),
            listOf("check", "--ssh-command", "/bin/true", "--samples", "x"),
        )
        for (args in cases) {
            val result = ipcdoctor(args)
            assertEquals(2, result.status, "$args")
            assertEquals("", result.out, "$args")
            assertTrue(result.err.startsWith("Usage: ipcdoctor check [<options>] [<destination>]\n"), result.err)
            assertTrue("Error: " in result.err, "$args: ${result.err}")
        }
        val hundred = listOf("check") + List(100) { listOf("--from", "$TESTDATA/ok-idle") }.flatten()
        assertEquals(0, ipcdoctor(hundred).status)
    }

    @Test
    fun directoriesThatCannotBeRead(@TempDir dir: Path) {
        Files.writeString(dir.resolve("channels.txt"), Files.readString(Path.of(TESTDATA, "ok-idle/channels.txt")))
        val cases = listOf(
            "/nonexistent/x" to "no such directory",
            "$TESTDATA/README.md" to "not a directory",
            "$dir" to "no threads.txt or threads-v.txt",
        )
        for ((path, reason) in cases) {
            assertEquals(Result(2, "", "ipcdoctor: $path: $reason\n"), ipcdoctor("check", "--from", path))
            // A failure in the second sample stops the check.
            val second = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--from", path, "--format", "json")
            assertEquals(2, second.status)
            val error = Report(verdict = Verdict.ERROR, samples = 1, confirmAfter = 2, error = "$path: $reason")
            assertEquals(error, report(second.out))
        }
    }

    @Test
    fun threadListThatCannotBeRead(@TempDir dir: Path) {
        copy("mutex-deadlock", dir)
        val threads = dir.resolve("threads-v.txt")
        Files.writeString(threads, "garbage line\n")
        val why = "cannot read the thread list: threads-v.txt:1: unexpected header: 'garbage line'"
        assertEquals(Result(2, "", "ipcdoctor: $dir: $why\n"), ipcdoctor("check", "--from", "$dir"))
        // The reason stays one line of printable text, cut.
        Files.writeString(threads, "\u001b[2J\r" + "x".repeat(10_000) + "\n", Charsets.ISO_8859_1)
        val header = "cannot read the thread list: threads-v.txt:1: unexpected header: '?[2J?${"x".repeat(75)}'"
        assertEquals(Result(2, "", "ipcdoctor: $dir: $header\n"), ipcdoctor("check", "--from", "$dir"))
    }

    @Test
    fun serverWithAnUnreadableLine(@TempDir dir: Path) {
        copy("msg-deadlock", dir)
        val threads = dir.resolve("threads-v.txt")
        val text = Files.readString(threads, Charsets.ISO_8859_1)
        val line = text.lines().single { it.startsWith(" 6508566 ") }
        Files.writeString(threads, text.replace(line, line.replaceFirst("REPLY ", "REPLY\t")), Charsets.ISO_8859_1)
        val result = ipcdoctor("check", "--from", "$dir", "--format", "json")
        assertEquals(0, result.status)
        assertTrue(result.err.startsWith("ipcdoctor: warning: sample 1: threads-v.txt:"), result.err)
        val report = report(result.out)
        val warnings = result.err.lines().filter { it.isNotEmpty() }.map { it.removePrefix("ipcdoctor: warning: ") }
        assertEquals(warnings, report.warnings)
        assertEquals(listOf("process-partial", "process-partial"), report.waits.map { it.open })
    }

    @Test
    fun reportFile(@TempDir dir: Path) {
        val file = dir.resolve("report.json")
        val json = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--format", "json", "--report", "$file")
        assertEquals(1, json.status)
        assertEquals(json.out, Files.readString(file))
        // Replaced, also from the text output.
        Files.writeString(file, "old")
        val text = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--report", "$file")
        assertEquals(0, text.status)
        assertEquals(ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--format", "json").out, Files.readString(file))
        // A failed sample is written too.
        assertEquals(2, ipcdoctor("check", "--from", "/nonexistent/x", "--report", "$file").status)
        assertEquals(Verdict.ERROR, report(Files.readString(file)).verdict)
        // A usage error writes nothing.
        val unused = dir.resolve("unused.json")
        val usage = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--format", "xml", "--report", "$unused")
        assertEquals(2, usage.status)
        assertFalse(Files.exists(unused))
        assertEquals(listOf("report.json"), names(dir))
    }

    @Test
    fun reportFileWithTheLongestName(@TempDir dir: Path) {
        // 255 bytes, the most in a name on most file systems.
        val name = "r".repeat(LONGEST_NAME - ".json".length) + ".json"
        val file = Files.writeString(dir.resolve(name), "old")
        val result = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--format", "json", "--report", "$file")
        assertEquals(1, result.status, result.err)
        assertEquals(result.out, Files.readString(file))
        assertEquals(listOf(name), names(dir))
    }

    @Test
    fun reportFileThatIsNotReplaced(@TempDir dir: Path) {
        val target = Files.writeString(dir.resolve("target"), "kept")
        val link = Files.createSymbolicLink(dir.resolve("link.json"), target)
        val folder = Files.createDirectory(dir.resolve("folder"))
        val cases = listOf(
            "$link" to "is a symbolic link",
            "$folder" to "is a directory",
            "/" to "is a directory",
            "$dir/missing/report.json" to "no such directory",
            "$target/report.json" to "no such directory",
            "$target/sub/report.json" to "no such directory",
            "/dev/null" to "is a device",
        )
        for ((path, reason) in cases) {
            val result = ipcdoctor("check", "--from", "$TESTDATA/msg-deadlock", "--report", path)
            assertEquals(2, result.status, path)
            assertTrue(result.out.startsWith("DEADLOCK: 1 cycle\n"), path)
            assertEquals("ipcdoctor: $path: $reason\n", result.err, path)
        }
        assertEquals("kept", Files.readString(target))
        assertTrue(Files.isSymbolicLink(link))
        assertEquals(listOf("folder", "link.json", "target"), names(dir))
        assertEquals(emptyList(), names(folder))
    }

    @Test
    fun reportFileInADirectoryWithoutWritePermission(@TempDir dir: Path) {
        assumeTrue(System.getProperty("user.name") != "root", "root can write anywhere")
        val locked = Files.createDirectory(dir.resolve("locked"))
        assertTrue(locked.toFile().setWritable(false))
        try {
            val file = locked.resolve("report.json")
            val result = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--report", "$file")
            assertEquals(2, result.status)
            assertEquals("ipcdoctor: $file: permission denied\n", result.err)
            assertEquals(emptyList(), names(locked))
        } finally {
            locked.toFile().setWritable(true)
        }
    }

    @Test
    fun reportFileUnderADirectoryThatCannotBeSearched(@TempDir dir: Path) {
        assumeTrue(System.getProperty("user.name") != "root", "root can search anywhere")
        val closed = Files.createDirectory(dir.resolve("closed"))
        Files.createDirectory(closed.resolve("sub"))
        assertTrue(closed.toFile().setExecutable(false, false))
        try {
            val cases = listOf(
                "$closed/sub/report.json" to "permission denied",
                "$closed/missing/report.json" to "permission denied",
            )
            for ((path, reason) in cases) {
                val result = ipcdoctor("check", "--from", "$TESTDATA/ok-idle", "--report", path)
                assertEquals(2, result.status, path)
                assertEquals("ipcdoctor: $path: $reason\n", result.err, path)
            }
        } finally {
            closed.toFile().setExecutable(true, false)
        }
        assertEquals(listOf("sub"), names(closed))
    }

    @Test
    fun jsonOfAFailedSample() {
        val result = ipcdoctor("check", "--from", "/nonexistent/x", "--format", "json")
        assertEquals(2, result.status)
        assertEquals("ipcdoctor: /nonexistent/x: no such directory\n", result.err)
        val reason = "/nonexistent/x: no such directory"
        assertEquals(Report(verdict = Verdict.ERROR, samples = 0, confirmAfter = 1, error = reason), report(result.out))
    }

    @Test
    fun stdoutThatFailsIsAnError() {
        for (scenario in listOf("msg-deadlock", "ok-idle")) {
            val err = ByteArrayOutputStream()
            val args = arrayOf("check", "--from", "$TESTDATA/$scenario")
            val status = PrintStream(Failing(), true, Charsets.UTF_8).use { out ->
                PrintStream(err, true, Charsets.UTF_8).use { run(args, out, it, host) }
            }
            assertEquals(2, status, scenario)
            assertEquals("ipcdoctor: cannot write to standard output\n", err.toString(Charsets.UTF_8))
        }
    }

    @Test
    fun nothingIsWrittenOnceTheJvmShutsDown(@TempDir dir: Path) {
        val file = dir.resolve("report.json")
        val closing = Host(onShutdown = { hook -> hook() })
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val args = arrayOf("check", "--from", "$TESTDATA/msg-deadlock", "--report", "$file")
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args, o, e, closing) }
        }
        assertEquals(2, status)
        assertEquals("", out.toString(Charsets.UTF_8))
        assertEquals(emptyList(), names(dir))
    }

    @Test
    fun shutdownThatOutlastsTheWaitForTheOutput(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("report.json"), "old\n")
        val hooks = mutableListOf<() -> Unit>()
        val shutdown = Host(onShutdown = { hooks += it })
        // Standard output runs the hook in a thread of its own, as the JVM does on a signal, and
        // waits for it within a bound: the hook waits for the output in vain.
        var hook: Thread? = null
        val out = object : OutputStream() {
            var signal = true

            override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

            override fun write(b: ByteArray, off: Int, len: Int) {
                if (signal) {
                    hook = thread { hooks.forEach { it() } }.apply { join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS)) }
                }
                signal = false
            }
        }
        val err = ByteArrayOutputStream()
        val args = arrayOf("check", "--from", "$TESTDATA/msg-deadlock", "--report", "$file")
        PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args, o, e, shutdown) }
        }
        assertEquals(false, hook?.isAlive)
        assertEquals(1, hooks.size)
        assertEquals("", err.toString(Charsets.UTF_8))
        // No report file is started once the hook has run.
        assertEquals("old\n", Files.readString(file))
        assertEquals(listOf("report.json"), names(dir))
    }

    @Test
    fun liveTargetThroughAnExecutable(@TempDir dir: Path) {
        val replay = "${replay(dir, "msg-deadlock")}"
        val live = ipcdoctor("check", "--ssh-command", replay, "--format", "json")
        assertEquals(1, live.status, live.err)
        val report = report(live.out)
        assertEquals(2, report.samples)
        assertEquals(listOf(2), report.deadlocks.map { it.confirmedInSamples })
        assertEquals(true, report.threadsVerbose)
        // The report of the same capture read twice.
        val msg = "$TESTDATA/msg-deadlock"
        assertEquals(ipcdoctor("check", "--from", msg, "--from", msg, "--format", "json"), live)
        assertEquals(listOf(1000L), pauses)
        assertEquals(2, runs(dir))
        val once = ipcdoctor("check", "--ssh-command", replay, "--samples", "1")
        assertEquals(1, once.status)
        assertTrue(once.out.startsWith("DEADLOCK: 1 cycle\n\nCycle 1, in 1 sample:\n"), once.out)
        assertEquals(listOf(1000L), pauses)
        assertEquals(3, runs(dir))
        val chain = "${replay(dir, "slow-chain")}"
        val three = ipcdoctor("check", "--ssh-command", chain, "--samples", "3", "--interval-ms", "0")
        assertEquals(0, three.status, three.err)
        assertTrue(three.out.startsWith("OK: no deadlock in 3 samples\n"), three.out)
        assertEquals(listOf(1000L, 0L, 0L), pauses)
    }

    @Test
    fun liveTargetWithLongPids(@TempDir dir: Path) {
        for (scenario in listOf("msg-deadlock-long-pid", "mixed-deadlock-long-pid")) {
            val live = ipcdoctor("check", "--ssh-command", "${replay(dir, scenario)}", "--format", "json")
            assertEquals(1, live.status, "$scenario: ${live.err}")
            val report = report(live.out)
            assertEquals(listOf(2), report.deadlocks.map { it.confirmedInSamples }, scenario)
            assertEquals(true, report.threadsVerbose, scenario)
            assertEquals(emptyList(), report.warnings, scenario)
            // The report of the same capture read twice.
            val capture = "$TESTDATA/$scenario"
            assertEquals(ipcdoctor("check", "--from", capture, "--from", capture, "--format", "json"), live, scenario)
        }
        assertEquals(4, runs(dir))
        assertEquals(listOf(1000L, 1000L), pauses)
    }

    @Test
    fun executablesThatFail() {
        val cases = mapOf(
            "/bin/false" to "false exited with status 1",
            "/bin/true" to "no pidin output from true",
        )
        for ((program, reason) in cases) {
            assertEquals(Result(2, "", "ipcdoctor: $reason\n"), ipcdoctor("check", "--ssh-command", program))
        }
        val missing = ipcdoctor("check", "--ssh-command", "/nonexistent/x", "--format", "json")
        assertEquals(2, missing.status)
        assertTrue(missing.err.startsWith("ipcdoctor: cannot start x: "), missing.err)
        assertEquals(Verdict.ERROR, report(missing.out).verdict)
        // Nothing after the last '/': the message names the whole path.
        val directory = ipcdoctor("check", "--ssh-command", "$TESTDATA/")
        assertEquals(2, directory.status)
        assertTrue(directory.err.startsWith("ipcdoctor: cannot start $TESTDATA/: "), directory.err)
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun directToTheTarget(@TempDir dir: Path) {
        val direct = Host(sshProgram = "${fakeSsh(dir)}", pause = { pauses += it }, onShutdown = { hooks += it })
        // Arguments split on spaces: the check command line, and what ssh gets before the remote command.
        val session = SshCommand.SESSION_OPTIONS.joinToString(" ") { "-o $it" }
        val cases = mapOf(
            "qnx-target" to "-o BatchMode=yes $session -- qnx-target",
            "-p 2222 -i /nonexistent/key -o ConnectTimeout=5 -o Port=22 root@qnx-target" to
                "-o BatchMode=yes -p 2222 -i /nonexistent/key -o ConnectTimeout=5 -o Port=22 $session -- root@qnx-target",
            "-oConnectTimeout=5 qnx-target" to "-o BatchMode=yes -o ConnectTimeout=5 $session -- qnx-target",
        )
        val refused = "ipcdoctor: ssh exited with status 255: ssh: connect to host qnx-target: fake\n"
        for ((args, expected) in cases) {
            assertEquals(Result(2, "", refused), ipcdoctor(listOf("check") + args.split(" "), direct), args)
            val recorded = Files.readAllLines(dir.resolve("args"))
            assertEquals(expected.split(" "), recorded.dropLast(1))
            assertEquals(RemoteScript.build(nonceOf(recorded.last()), 30, fds = true), recorded.last())
        }
        // Only the remote command changes.
        assertEquals(2, ipcdoctor(listOf("check", "--timeout", "600", "--no-fds", "qnx-target"), direct).status)
        val recorded = Files.readAllLines(dir.resolve("args"))
        assertEquals(cases.getValue("qnx-target").split(" "), recorded.dropLast(1))
        assertEquals(RemoteScript.build(nonceOf(recorded.last()), 600, fds = false), recorded.last())
        assertEquals(emptyList(), pauses)
    }

    @Test
    fun nothingStartsOnAUsageError(@TempDir dir: Path) {
        val direct = Host(sshProgram = "${fakeSsh(dir)}", pause = { pauses += it }, onShutdown = { hooks += it })
        val cases = listOf(
            listOf("--", "-oProxyCommand=x"),
            listOf(""),
            listOf("qnx target"),
            listOf("qnx-target\n"),
            listOf("-o", "BatchMode=no", "qnx-target"),
            listOf("-o", "batchmode=no", "qnx-target"),
            listOf("-oBatchMode=no", "qnx-target"),
            listOf("-o", "", "qnx-target"),
            listOf("-o", "=x", "qnx-target"),
            listOf("-oProxyCommand=x"),
            listOf("-p", "0", "qnx-target"),
            listOf("-p", "65536", "qnx-target"),
            listOf("-i", "", "qnx-target"),
            // Only -o can be repeated.
            listOf("-p", "2222", "-p", "3333", "qnx-target"),
            listOf("-i", "/nonexistent/a", "-i", "/nonexistent/b", "qnx-target"),
            listOf("-p2222", "-p", "2222", "qnx-target"),
            // A Unicode space, or bytes that the JVM could not read in the charset of the locale.
            listOf("qnx\u00a0target"),
            listOf("qnx\u3000target"),
            listOf("qnx-target\ufffd"),
            listOf("-i", "/nonexistent/\ufffd", "qnx-target"),
            listOf("-o", "HostKeyAlias=\ufffd", "qnx-target"),
            listOf("--ssh-command", "/nonexistent/\ufffd"),
        )
        for (args in cases) {
            val result = ipcdoctor(listOf("check") + args, direct)
            assertEquals(2, result.status, "$args")
            assertEquals("", result.out, "$args")
            assertTrue("Error: " in result.err, "$args: ${result.err}")
        }
        assertEquals(listOf("ssh"), names(dir))
        assertEquals(emptyList(), hooks)
    }

    @Test
    fun nothingIsWrittenAfterAShutdownDuringAPause(@TempDir dir: Path) {
        val file = dir.resolve("report.json")
        val closing = Host(
            sshProgram = "/nonexistent/x",
            pause = { hooks.forEach { it() } },
            onShutdown = { hooks += it },
        )
        val args = listOf("check", "--ssh-command", "${replay(dir, "msg-deadlock")}", "--report", "$file")
        assertEquals(Result(2, "", ""), ipcdoctor(args, closing))
        assertEquals(1, hooks.size)
        // The second sample is not taken.
        assertEquals(1, runs(dir))
        assertEquals(listOf("replay-msg-deadlock", "runs"), names(dir))
    }

    @Test
    fun sameOutputEveryTime() {
        val args = listOf("check", "--from", "$TESTDATA/mixed-deadlock", "--from", "$TESTDATA/mixed-deadlock")
        assertEquals(ipcdoctor(args), ipcdoctor(args))
        assertEquals(ipcdoctor(args + listOf("--format", "json")), ipcdoctor(args + listOf("--format", "json")))
    }

    private fun ipcdoctor(vararg args: String): Result = ipcdoctor(args.toList())

    private fun ipcdoctor(args: List<String>, host: Host = this.host): Result {
        val out = ByteArrayOutputStream()
        val err = ByteArrayOutputStream()
        val status = PrintStream(out, true, Charsets.UTF_8).use { o ->
            PrintStream(err, true, Charsets.UTF_8).use { e -> run(args.toTypedArray(), o, e, host) }
        }
        return Result(status, out.toString(Charsets.UTF_8), err.toString(Charsets.UTF_8))
    }

    // Prints the capture of [scenario] as the remote command would, with the nonce taken from its
    // only argument, and adds a line to the file runs.
    private fun replay(dir: Path, scenario: String): Path {
        val capture = Path.of(TESTDATA, scenario).toAbsolutePath()
        return script(
            dir.resolve("replay-$scenario"),
            "echo run >> '$dir/runs'",
            "m=\${1%%;*}; m=\${m#m=}",
            "for s in threads channels fds; do",
            "  f=\$s; [ \$s = threads ] && f=threads-v",
            "  echo \"\$m B \$s\"; cat '$capture'/\$f.txt; echo; echo \"\$m E \$s 0\"",
            "done",
            "echo \"\$m DONE\"",
        )
    }

    // Writes its arguments to the file args, one a line, and fails as ssh does without a connection.
    private fun fakeSsh(dir: Path): Path = script(
        dir.resolve("ssh"),
        "for a in \"\$@\"; do printf '%s\\n' \"\$a\"; done > '$dir/args'",
        "echo 'ssh: connect to host qnx-target: fake' >&2",
        "exit 255",
    )

    private fun script(file: Path, vararg lines: String): Path {
        Files.writeString(file, lines.joinToString("\n", "#!/bin/sh\n", "\n"))
        assertTrue(file.toFile().setExecutable(true))
        return file
    }

    @Test
    fun controlsInNamesAreNotWrittenToTheJson(@TempDir dir: Path) {
        // The JSON encoder escapes only the chars under U+0020: DEL and C2 9B, U+009B in UTF-8, would
        // reach the terminal. The thread name keeps its width in bytes.
        copy("msg-deadlock", dir)
        val threads = dir.resolve("threads-v.txt")
        val row = " 6524951   1 config-srv         rx-0 "
        val text = Files.readString(threads, Charsets.ISO_8859_1)
        assertTrue(row in text)
        Files.writeString(threads, text.replace(row, row.replace("rx-0 ", "\u00c2\u009b2J\u007f")), Charsets.ISO_8859_1)
        val commands = listOf(listOf("check", "--from", "$dir", "--format", "json"), listOf("snapshot", "--from", "$dir"))
        for (args in commands) {
            val out = ipcdoctor(args).out
            assertTrue("\ufffd2J\ufffd" in out, "$args: $out")
            assertEquals("", out.filter { it in '\u007f'..'\u009f' }, "$args")
        }
    }

    private fun runs(dir: Path): Int = Files.readAllLines(dir.resolve("runs")).size

    private fun nonceOf(command: String): String = command.removePrefix("m=IPCD-").substringBefore(';')

    private fun report(json: String): Report = reportJson.decodeFromString(Report.serializer(), json)

    private fun copy(scenario: String, dir: Path) {
        val files = Files.list(Path.of(TESTDATA, scenario)).use { it.toList() }
        for (file in files.filter { "${it.fileName}".endsWith(".txt") }) Files.copy(file, dir.resolve(file.fileName))
    }

    private fun names(dir: Path): List<String> =
        Files.list(dir).use { files -> files.map { "${it.fileName}" }.sorted().toList() }

    private data class Result(val status: Int, val out: String, val err: String)

    private class Failing : OutputStream() {
        override fun write(b: Int): Unit = throw IOException("no space left on device")
    }

    private companion object {
        const val LONGEST_NAME = 255

        // Longer than the wait of the shutdown hook for the output.
        const val WAIT_SECONDS = 10L
        val TESTDATA: String = System.getProperty("ipcd.testdata", "testdata/pidin")
    }
}
