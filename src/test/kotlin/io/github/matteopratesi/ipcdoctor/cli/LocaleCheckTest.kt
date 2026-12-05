// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * The check command in a JVM of its own in the C locale, whose charset is ASCII on Linux: the JVM
 * reads each byte out of ASCII in its arguments as U+FFFD, which would reach ssh as `?`.
 */
class LocaleCheckTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun destinationOutOfTheCharsetOfTheLocale() {
        assumeTrue(System.getProperty("os.name") == "Linux", "the C locale is ASCII on Linux")
        // In PATH only a fake ssh, which leaves a file if it runs.
        val bin = Files.createDirectory(dir.resolve("bin"))
        val ran = dir.resolve("ran")
        val ssh = Files.writeString(bin.resolve("ssh"), "#!/bin/sh\n: > '$ran'\nexit 255\n")
        assertTrue(ssh.toFile().setExecutable(true))
        val out = dir.resolve("out.txt")
        val err = dir.resolve("err.txt")
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        // printf gives the destination as bytes, those of U+00E8 in UTF-8, whatever the charset here.
        val builder = ProcessBuilder(
            "/bin/sh", "-c", "exec \"\$@\" \"\$(printf 'qnx-target\\303\\250')\"", "sh",
            java, "-cp", System.getProperty("java.class.path"), MAIN, "check",
        ).redirectOutput(out.toFile()).redirectError(err.toFile())
        val environment = builder.environment()
        // They would add lines to stderr.
        environment.keys.removeAll(listOf("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "_JAVA_OPTIONS"))
        environment["LC_ALL"] = "C"
        environment["PATH"] = "$bin"
        val process = builder.start()
        if (!process.waitFor(WAIT_SECONDS, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            fail("the check did not end")
        }
        assertEquals(2, process.exitValue())
        assertEquals("", Files.readString(out))
        val error = "Error: invalid value for <destination>: " +
            "a character is not in US-ASCII, the charset of the locale\n"
        assertTrue(Files.readString(err).endsWith(error), Files.readString(err))
        assertFalse(Files.exists(ran))
    }

    private companion object {
        const val MAIN = "io.github.matteopratesi.ipcdoctor.cli.MainKt"
        const val WAIT_SECONDS = 60L
    }
}
