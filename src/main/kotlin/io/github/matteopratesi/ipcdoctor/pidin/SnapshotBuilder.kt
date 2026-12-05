// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.pidin

import io.github.matteopratesi.ipcdoctor.model.ProcessInfo
import io.github.matteopratesi.ipcdoctor.model.Snapshot
import io.github.matteopratesi.ipcdoctor.model.SourceStatus
import io.github.matteopratesi.ipcdoctor.model.Sources

/** Parses the three outputs of a sample and joins them by pid. */
object SnapshotBuilder {
    /** Always gives a snapshot: [Snapshot.sources] and [Snapshot.warnings] say what could not be read. */
    fun build(raw: RawCapture, seq: Long = 0, takenAt: String? = null): Snapshot {
        val threadsFile = if (raw.threadsVerbose) CaptureDir.THREADS_VERBOSE else CaptureDir.THREADS
        val threads = parse(raw.threads, threadsFile, ThreadList(emptyList(), emptySet())) {
            ThreadsParser.parse(it, threadsFile, raw.threadsVerbose)
        }
        val channels = parse(raw.channels, CaptureDir.CHANNELS, emptyList()) {
            ChannelsParser.parse(it, CaptureDir.CHANNELS)
        }
        val fds = parse(raw.fds, CaptureDir.FDS, emptyList()) { FdsParser.parse(it, CaptureDir.FDS) }
        val join = Join(threads.value, channels.value, fds.value)
        return Snapshot(
            seq = seq,
            takenAt = takenAt,
            threadsVerbose = raw.threadsVerbose,
            sources = Sources(threads.status, channels.status, fds.status),
            warnings = threads.warnings + channels.warnings + fds.warnings + join.warnings,
            processes = join.processes,
        )
    }

    private fun <T> parse(raw: RawSource, file: String, empty: T, parser: (String) -> Parsed<T>): Parsed<T> =
        when (raw) {
            is RawSource.Text -> parser(raw.text)
            RawSource.Missing -> Parsed(SourceStatus.MISSING, empty, emptyList())
            RawSource.Timeout -> Parsed(SourceStatus.TIMEOUT, empty, emptyList())
            is RawSource.Failed ->
                Parsed(SourceStatus.ERROR, empty, listOf("$file: ${PidinText.printable(raw.reason)}"))
        }

    private class Join(threads: ThreadList, channels: List<ChannelsProcess>, fds: List<FdsProcess>) {
        private val nameWarnings = CappedWarnings { "$it more name warnings not shown" }

        // One list per set of sources, shared: a capture can hold a million processes.
        private val seenLists = HashMap<List<String>, List<String>>()
        val processes: List<ProcessInfo>

        init {
            val byThreads = threads.processes.associateBy { it.pid }
            val byChannels = channels.associateBy { it.pid }
            val byFds = fds.associateBy { it.pid }
            // A pid of the thread list whose lines were all left out is still there, partial. A line
            // left out before its pid was read may be of any process of the thread list.
            val pids = byThreads.keys + threads.partialPids + byChannels.keys + byFds.keys
            processes = pids.sorted().map { pid ->
                val partial = pid in threads.partialPids || (threads.pidLost && pid in byThreads)
                process(pid, byThreads[pid], byChannels[pid], byFds[pid], partial)
            }
        }

        val warnings: List<String> get() = nameWarnings.toList()

        private fun process(
            pid: Int,
            threads: ThreadsProcess?,
            channels: ChannelsProcess?,
            fds: FdsProcess?,
            partial: Boolean,
        ): ProcessInfo {
            val path = channels?.path ?: fds?.path
            val inThreads = threads != null || partial
            val seen = listOfNotNull("threads".takeIf { inThreads }, channels?.let { "channels" }, fds?.let { "fds" })
            val last = path?.substringAfterLast('/')
            if (threads != null && last != null && !related(threads.name, last)) {
                nameWarnings.add {
                    "pid $pid: name '${PidinText.excerpt(threads.name)}' in the thread list, " +
                        "'${PidinText.excerpt(last)}' in the path"
                }
            }
            return ProcessInfo(
                pid = pid,
                name = threads?.name?.takeIf { it.isNotEmpty() } ?: last.orEmpty(),
                path = path,
                seenIn = seenLists.getOrPut(seen) { seen },
                partial = partial,
                threads = threads?.threads.orEmpty(),
                channels = channels?.channels.orEmpty(),
                connections = fds?.connections.orEmpty(),
            )
        }

        // pidin cuts long names: one name may be the start or the end of the other.
        private fun related(a: String, b: String): Boolean =
            a.startsWith(b) || b.startsWith(a) || a.endsWith(b) || b.endsWith(a)
    }
}
