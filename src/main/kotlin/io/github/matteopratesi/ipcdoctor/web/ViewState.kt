// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import io.github.matteopratesi.ipcdoctor.pidin.PidinText
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * What the page shows, `ipcdoctor.view/1`. The page only draws it. No instant and no duration.
 * Every string is printable ASCII within a length limit.
 *
 * @property seq the sample shown; 0 before the first one.
 * @property notes facts about the sample, in a fixed order: `Sample <seq>` first, then the source.
 *   When [stale], then `Graph of sample <n>` before the counts of the graph.
 * @property stale the last sample failed: [cycles], [warnings] and [graph] are those of an earlier one.
 */
@Serializable
internal data class ViewState(
    val schema: String = SCHEMA,
    val seq: Long,
    val status: Status,
    val headline: String,
    val notes: List<String>,
    val stale: Boolean,
    val cycles: List<CycleView>,
    val warnings: List<String>,
    val graph: GraphView,
) {
    companion object {
        const val SCHEMA = "ipcdoctor.view/1"
    }
}

/** [PENDING]: a cycle that is not confirmed yet. [ERROR]: the last sample failed. */
internal enum class Status { STARTING, OK, PENDING, DEADLOCK, ERROR }

/**
 * A cycle, with its lines as `check` prints them.
 *
 * @property members the ids of the thread nodes of the cycle that the graph has.
 * @property messagePassing a thread of the cycle is in SEND or REPLY.
 */
@Serializable
internal data class CycleView(
    val id: String,
    val confirmed: Boolean,
    val title: String,
    val threads: List<String>,
    val victims: List<String>,
    val why: List<String>,
    val members: List<String>,
    val messagePassing: Boolean,
)

/**
 * The elements in the form Cytoscape takes them: [NodeView.data] and [EdgeView.data] hold only
 * what the page shows. [layout]: a key for the nodes of each view, which changes only with them.
 */
@Serializable
internal data class GraphView(val layout: LayoutKeys, val nodes: List<NodeView>, val edges: List<EdgeView>) {
    companion object {
        private val NOTHING = GraphLayout.key(emptyList())
        val EMPTY = GraphView(LayoutKeys(NOTHING, NOTHING), emptyList(), emptyList())
    }
}

/** [active]: the key of the default view, without the idle elements; [all]: that of every node. */
@Serializable
internal data class LayoutKeys(val active: String, val all: String)

/**
 * [classes]: names separated by spaces, in a fixed order. [at]: the centre in the default view,
 * absent for an idle node; [atAll]: the centre when every process is shown.
 */
@Serializable
internal data class NodeView(val data: NodeData, val classes: String, val at: Point? = null, val atAll: Point)

@Serializable
internal data class Point(val x: Int, val y: Int)

/** [detail]: pairs of label and value, shown as they are. */
@Serializable
internal data class NodeData(
    val id: String,
    val parent: String? = null,
    val label: String,
    val detail: List<List<String>>,
)

@Serializable
internal data class EdgeView(val data: EdgeData, val classes: String)

@Serializable
internal data class EdgeData(
    val id: String,
    val source: String,
    val target: String,
    val label: String,
    val detail: List<List<String>>,
)

/** JSON of a [ViewState] on one line, as an event carries it: default values written, null fields left out. */
internal val viewJson: Json = Json {
    encodeDefaults = true
    explicitNulls = false
}

/** The limits of the text of a view state. Text from the target is printable ASCII, then cut. */
internal object Text {
    const val MAX_LABEL = 40
    const val MAX_VALUE = 200
    const val MAX_LINE = 400

    fun label(text: String): String = PidinText.printable(text.take(MAX_LABEL))

    fun value(text: String): String = PidinText.printable(text.take(MAX_VALUE))

    fun line(text: String): String = PidinText.printable(text.take(MAX_LINE))

    /** The first [max] of [items], each through [line], then `and <n> more` for the others. */
    fun <T> capped(items: List<T>, max: Int, line: (T) -> String): List<String> {
        val shown = items.asSequence().take(max).map { Text.line(line(it)) }.toList()
        return if (items.size > max) shown + "and ${items.size - max} more" else shown
    }

    /** `1 cycle`, `2 cycles`. */
    fun count(n: Int, one: String, many: String = one + "s"): String = if (n == 1) "1 $one" else "$n $many"
}
