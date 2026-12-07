// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.scripts

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.io.TempDir

class ScriptsTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun rootWithCdpath() {
        // With CDPATH exported, cd of a path that starts with neither / nor . prints the directory it finds.
        val exit = bash(ROOT, mapOf("CDPATH" to "."), "-c", ". scripts/env.sh && printf %s \"\$IPCD_ROOT\"")
        assertEquals(Exit(0, ROOT.toRealPath().toString(), ""), exit)
    }

    @Test
    fun failedBuild() {
        // make exits with 2 when the build fails, and 2 is the status of usage errors in the scripts.
        val bin = Files.createDirectory(dir.resolve("bin"))
        Files.writeString(bin.resolve("make"), "#!/bin/sh\nexit 2\n")
        assertTrue(bin.resolve("make").toFile().setExecutable(true))
        val qnxEnv = Files.createFile(dir.resolve("qnxsdp-env.sh"))
        val path = "$bin${File.pathSeparator}${System.getenv("PATH")}"
        val exit = bash(dir, mapOf("PATH" to path, "QNX_ENV" to "$qnxEnv"), "${SCRIPTS.resolve("build-demo.sh")}")
        assertEquals(Exit(1, "", ""), exit)
    }

    @Test
    fun repoCleanWithoutItsTools() {
        // Without file or grep the checks found nothing, and the script said ok.
        val bin = Files.createDirectory(dir.resolve("bin"))
        val script = "${SCRIPTS.resolve("check-repo-clean.sh")}"
        assertEquals(Exit(1, "", "check-repo-clean: file not found in PATH\n"), bash(ROOT, mapOf("PATH" to "$bin"), script, "HEAD"))
        Files.writeString(bin.resolve("file"), "#!/bin/sh\nexit 0\n")
        assertTrue(bin.resolve("file").toFile().setExecutable(true))
        assertEquals(Exit(1, "", "check-repo-clean: grep not found in PATH\n"), bash(ROOT, mapOf("PATH" to "$bin"), script, "HEAD"))
    }

    // Output and errors go to files: the wait has a bound and needs no reader.
    private fun bash(cwd: Path, env: Map<String, String>, vararg args: String): Exit {
        val out = dir.resolve("out.txt")
        val err = dir.resolve("err.txt")
        val builder = ProcessBuilder(listOf("${onPath("bash")}") + args)
            .directory(cwd.toFile())
            .redirectOutput(out.toFile())
            .redirectError(err.toFile())
        builder.environment().keys.removeAll(listOf("PWD", "CDPATH", "IPCD_SSH", "IPCD_SSH_TIMEOUT", "IPCD_REMOTE_DIR", "QNX_ENV"))
        builder.environment().putAll(env)
        val process = builder.start()
        if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("${args.last()} did not end")
        }
        return Exit(process.exitValue(), Files.readString(out), Files.readString(err))
    }

    private fun onPath(name: String): Path =
        System.getenv("PATH").split(File.pathSeparator).map { Path.of(it, name) }.firstOrNull { Files.isExecutable(it) }
            ?: fail("$name not found in PATH")

    private data class Exit(val status: Int, val out: String, val err: String)

    private companion object {
        const val WAIT_SECONDS = 60L
        val SCRIPTS: Path = Path.of(System.getProperty("ipcd.scripts", "scripts")).toAbsolutePath()
        val ROOT: Path = SCRIPTS.parent
    }
}
