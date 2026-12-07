// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes

/** The text of the three `pidin` outputs of one sample. [threadsVerbose]: the threads come from `pidin -v`. */
data class RawCapture(val threads: RawSource, val threadsVerbose: Boolean, val channels: RawSource, val fds: RawSource)

sealed interface RawSource {
    /** ISO-8859-1, one char per byte. */
    data class Text(val text: String) : RawSource

    data object Missing : RawSource

    data object Timeout : RawSource

    data class Failed(val reason: String) : RawSource
}

/** A capture directory: `threads.txt` or `threads-v.txt`, `channels.txt`, `fds.txt`. It is only read. */
object CaptureDir {
    const val THREADS = "threads.txt"
    const val THREADS_VERBOSE = "threads-v.txt"
    const val CHANNELS = "channels.txt"
    const val FDS = "fds.txt"
    const val MAX_BYTES = 8 * 1024 * 1024

    /** Why [dir] cannot be read as a capture directory, or null if it is a directory. */
    fun problem(dir: Path): String? = if (Files.isDirectory(dir)) {
        null
    } else {
        try {
            Files.readAttributes(dir, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            "not a directory"
        } catch (ignored: NoSuchFileException) {
            "no such directory"
        } catch (e: IOException) {
            reason(e)
        }
    }

    /**
     * Reads the capture in [dir]. The threads come from `threads-v.txt` if it exists and
     * [preferVerbose] is true, else from `threads.txt`; a file that cannot be read is not
     * replaced by the other one. A file that cannot be read gives [RawSource.Failed].
     */
    fun read(dir: Path, preferVerbose: Boolean = true, maxBytes: Int = MAX_BYTES): RawCapture {
        require(maxBytes in 0 until Int.MAX_VALUE) { "maxBytes out of range: $maxBytes" }
        val problem = problem(dir)
        return if (problem != null) {
            val failed = RawSource.Failed(problem)
            RawCapture(failed, false, failed, failed)
        } else {
            val verbose = preferVerbose && Files.exists(dir.resolve(THREADS_VERBOSE), LinkOption.NOFOLLOW_LINKS)
            RawCapture(
                threads = file(dir.resolve(if (verbose) THREADS_VERBOSE else THREADS), maxBytes),
                threadsVerbose = verbose,
                channels = file(dir.resolve(CHANNELS), maxBytes),
                fds = file(dir.resolve(FDS), maxBytes),
            )
        }
    }

    private fun file(path: Path, maxBytes: Int): RawSource = try {
        val attributes = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        when {
            // Not followed: in a capture from someone else a link can point to any file the user can read, and
            // the first line of a file that is not pidin output goes into a warning.
            attributes.isSymbolicLink -> RawSource.Failed("is a symbolic link")
            // Not opened: reading a FIFO or a device could block or never end.
            !attributes.isRegularFile -> RawSource.Failed("not a regular file")
            else -> load(path, maxBytes)
        }
    } catch (ignored: NoSuchFileException) {
        RawSource.Missing
    } catch (e: IOException) {
        RawSource.Failed(reason(e))
    }

    // The size is not trusted: at most maxBytes + 1 bytes are read. A link put in place of the file after
    // the check is not followed either.
    private fun load(path: Path, maxBytes: Int): RawSource {
        val bytes = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS).use { it.readNBytes(maxBytes + 1) }
        return if (bytes.size > maxBytes) {
            RawSource.Failed("larger than $maxBytes bytes")
        } else {
            RawSource.Text(String(bytes, Charsets.ISO_8859_1))
        }
    }

    private fun reason(e: IOException): String = when (e) {
        is AccessDeniedException -> "permission denied"
        is FileSystemException -> e.reason ?: "cannot be read"
        else -> e.message ?: "cannot be read"
    }
}
