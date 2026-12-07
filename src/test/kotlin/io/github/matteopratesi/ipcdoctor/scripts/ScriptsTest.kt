// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.scripts

import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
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
