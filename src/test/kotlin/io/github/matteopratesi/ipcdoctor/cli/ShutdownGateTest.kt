// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class ShutdownGateTest {
    @Test
    fun shutdownWhileTheReportFileIsWritten(@TempDir dir: Path) {
        val file = Files.writeString(dir.resolve("report.json"), "old\n")
        val gate = ShutdownGate()
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        var result: String? = null
        val writer = thread {
            result = gate.write {
                ReportFile.write(file, gate) { out ->
                    out.write("{\"new\":".toByteArray())
                    writing.countDown()
                    release.await(WAIT_SECONDS, TimeUnit.SECONDS)
                    out.write("true}\n".toByteArray())
                }
            }
        }
        try {
            assertTrue(writing.await(WAIT_SECONDS, TimeUnit.SECONDS))
            assertEquals(1, temporaries(dir))
            // The shutdown hook. The write outlasts its wait: the JVM would halt before the write
            // ends, and before its finally. The temporary file goes at once.
            gate.close()
            assertEquals(0, temporaries(dir))
            assertEquals("old\n", Files.readString(file))
        } finally {
            // A write that goes on before the JVM halts cannot rename the temporary file.
            release.countDown()
            writer.join(TimeUnit.SECONDS.toMillis(WAIT_SECONDS))
        }
        assertFalse(writer.isAlive)
        assertNotNull(result)
        assertEquals(listOf("report.json"), Files.list(dir).use { list -> list.map { "${it.fileName}" }.toList() })
        assertEquals("old\n", Files.readString(file))
    }

    @Test
    fun noTemporaryFileOnceClosed(@TempDir dir: Path) {
        val gate = ShutdownGate()
        gate.close()
        assertEquals(null, gate.temporary(dir.resolve("x.tmp")) { Files.createFile(dir.resolve("x.tmp")) })
        assertEquals(null, ReportFile.write(dir.resolve("report.json"), gate) { it.write('x'.code) })
        assertEquals(0L, Files.list(dir).use { it.count() })
    }

    private fun temporaries(dir: Path): Int =
        Files.list(dir).use { list -> list.filter { "${it.fileName}".endsWith(".tmp") }.count().toInt() }

    private companion object {
        const val WAIT_SECONDS = 10L
    }
}
