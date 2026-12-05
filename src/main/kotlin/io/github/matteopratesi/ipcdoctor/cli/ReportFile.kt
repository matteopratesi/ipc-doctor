// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.cli

import java.io.IOException
import java.io.OutputStream
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.SecureRandom
import java.util.HexFormat

/**
 * The report file, written to a temporary file in the same directory and renamed over it: a
 * reader sees the old file or the new one, never half of one. A symbolic link, a directory, a
 * FIFO or a device at the path when the write starts is neither written nor replaced. A symbolic
 * link that appears there during the write is replaced, not the file it points to: the rename
 * replaces the entry. The directory is never created.
 */
internal object ReportFile {
    private val random = SecureRandom()

    /**
     * Writes to [file] what [content] writes. Returns null, or why the file was not written. Once
     * [gate] is closed, the JVM shuts down: no file is created, and the result is null.
     */
    fun write(file: Path, gate: ShutdownGate, content: (OutputStream) -> Unit): String? {
        val dir = file.toAbsolutePath().parent
        // The directory comes first: under a file, reading what is at the path does not fail in the
        // same way on every JDK. "/" has no directory, and is one.
        return when {
            dir == null -> refusal(file) ?: "no such directory"
            !Files.isDirectory(dir) -> unreachable(dir)
            else -> refusal(file) ?: replace(file, dir, gate, content)
        }
    }

    // Why [dir] is not a directory to write in: a directory above it that cannot be searched, or
    // no directory there.
    private fun unreachable(dir: Path): String = try {
        Files.readAttributes(dir, BasicFileAttributes::class.java)
        "no such directory"
    } catch (ignored: AccessDeniedException) {
        "permission denied"
    } catch (ignored: IOException) {
        "no such directory"
    }

    /** Deletes [file] if it is there. Never throws. */
    fun delete(file: Path) {
        try {
            Files.deleteIfExists(file)
        } catch (ignored: IOException) {
            // Nothing more can be done: the name is random and starts with a dot.
        }
    }

    // Why the path cannot be replaced: what is there, if it is not a regular file.
    private fun refusal(file: Path): String? = try {
        val attributes = Files.readAttributes(file, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        when {
            attributes.isSymbolicLink -> "is a symbolic link"
            attributes.isDirectory -> "is a directory"
            attributes.isRegularFile -> null
            else -> "is ${special(file)}"
        }
    } catch (ignored: NoSuchFileException) {
        null
    } catch (e: IOException) {
        reason(e)
    }

    // A FIFO, a device or a socket, from the file type bits of the Unix mode.
    private fun special(file: Path): String {
        val mode = try {
            Files.getAttribute(file, "unix:mode", LinkOption.NOFOLLOW_LINKS) as? Int
        } catch (ignored: IOException) {
            null
        } catch (ignored: UnsupportedOperationException) {
            null
        }
        return when (mode?.and(S_IFMT)) {
            S_IFIFO -> "a FIFO"
            S_IFCHR, S_IFBLK -> "a device"
            S_IFSOCK -> "a socket"
            else -> "not a regular file"
        }
    }

    // The name of the temporary file does not hold that of the file: a name that is already long
    // would be too long with it.
    private fun replace(file: Path, dir: Path, gate: ShutdownGate, content: (OutputStream) -> Unit): String? {
        val temporary = dir.resolve(".$PROGRAM-${HexFormat.of().toHexDigits(random.nextLong())}.tmp")
        return try {
            val created = gate.temporary(temporary) {
                FileChannel.open(temporary, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
            }
            if (created != null) {
                created.use { channel ->
                    Channels.newOutputStream(channel).buffered().use { out ->
                        content(out)
                        out.flush()
                        channel.force(true)
                    }
                }
                Files.move(temporary, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            }
            null
        } catch (e: IOException) {
            reason(e)
        } finally {
            delete(temporary)
        }
    }

    private fun reason(e: IOException): String = when (e) {
        is AccessDeniedException -> "permission denied"
        is FileSystemException -> e.reason ?: "cannot be written"
        else -> e.message ?: "cannot be written"
    }

    private const val S_IFMT = 0xF000
    private const val S_IFIFO = 0x1000
    private const val S_IFCHR = 0x2000
    private const val S_IFBLK = 0x6000
    private const val S_IFSOCK = 0xC000
}
