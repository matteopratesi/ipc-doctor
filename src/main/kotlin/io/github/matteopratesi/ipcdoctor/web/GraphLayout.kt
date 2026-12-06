// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.security.MessageDigest
import java.util.HexFormat

/**
 * Where the nodes of a view go. A function of the set of nodes only: the same nodes always get the
 * same positions, so the page moves them only when the set changes. Each process is a box with its
 * threads in a grid; the boxes go on a ring, or on shelves. Coordinates are integers: the centre of
 * each node.
 */
internal object GraphLayout {
    const val CELL_WIDTH = 130
    const val CELL_HEIGHT = 90
    const val ROWS = 6
    const val MARGIN = 24
    const val GAP = 80
    const val SHELF_WIDTH = 1600
    const val MAX_RING = 8
    private const val KEY_BYTES = 8

    /** A process and its threads, by tid. */
    class Box(val id: String, val threads: List<String>)

    /** The size of a box: its threads in columns of at most [ROWS], or one empty cell. */
    class Extent(val width: Int, val height: Int)

    /**
     * [at]: the centre of each node; [key]: the result of [GraphLayout.key] for their ids; [below]:
     * the boxes of a ring with their centre under the origin, whose titles go under them.
     */
    class Placed(val at: Map<String, Point>, val key: String, val below: Set<String>)

    /**
     * [boxes] by pid. With [ring], up to [MAX_RING] boxes go on a ring, the first one at the top, or on
     * the left of two; else on shelves.
     */
    fun place(boxes: List<Box>, ring: Boolean): Placed {
        val extents = boxes.map { extent(it.threads.size) }
        val onRing = ring && boxes.size <= MAX_RING
        val centres = if (onRing) ring(extents) else shelves(extents)
        val at = HashMap<String, Point>()
        val below = HashSet<String>()
        for ((i, box) in boxes.withIndex()) {
            val centre = centres[i]
            at[box.id] = centre
            if (onRing && centre.y > 0) below += box.id
            val left = centre.x - extents[i].width / 2 + MARGIN + CELL_WIDTH / 2
            val top = centre.y - extents[i].height / 2 + MARGIN + CELL_HEIGHT / 2
            for ((j, thread) in box.threads.withIndex()) {
                at[thread] = Point(left + j / ROWS * CELL_WIDTH, top + j % ROWS * CELL_HEIGHT)
            }
        }
        return Placed(at, key(boxes.flatMap { listOf(it.id) + it.threads }), below)
    }

    fun extent(threads: Int): Extent {
        val columns = maxOf(1, (threads + ROWS - 1) / ROWS)
        val rows = threads.coerceIn(1, ROWS)
        return Extent(columns * CELL_WIDTH + 2 * MARGIN, rows * CELL_HEIGHT + 2 * MARGIN)
    }

    /** 16 hex digits of the SHA-256 of the sorted [ids]: the same for the same set of nodes. */
    fun key(ids: Collection<String>): String {
        val digest = MessageDigest.getInstance("SHA-256")
        for (id in ids.sorted()) digest.update("$id\n".toByteArray(Charsets.US_ASCII))
        return HexFormat.of().formatHex(digest.digest(), 0, KEY_BYTES)
    }

    // On the vertices of a regular polygon, clockwise on the screen. Two neighbours are a diagonal of
    // the largest box and a gap apart: no two boxes touch, whatever the angle. Two boxes go side by
    // side. From three on, the first one is at the top, half a step further with a multiple of four:
    // no centre is level with the origin, and an arrow between two boxes does not cross the title of
    // either, above an upper box and under a lower one.
    private fun ring(extents: List<Extent>): List<Point> {
        if (extents.size <= 1) return extents.map { Point(0, 0) }
        val diagonal = extents.maxOf { StrictMath.hypot(it.width.toDouble(), it.height.toDouble()) }
        val step = 2 * StrictMath.PI / extents.size
        val radius = (diagonal + GAP) / (2 * StrictMath.sin(step / 2))
        val start = when {
            extents.size == 2 -> StrictMath.PI
            extents.size % 4 == 0 -> -StrictMath.PI / 2 + step / 2
            else -> -StrictMath.PI / 2
        }
        return extents.indices.map { i ->
            val angle = start + i * step
            Point(round(radius * StrictMath.cos(angle)), round(radius * StrictMath.sin(angle)))
        }
    }

    // From left to right, on a new shelf past SHELF_WIDTH.
    private fun shelves(extents: List<Extent>): List<Point> {
        var x = 0
        var y = 0
        var height = 0
        return extents.map { extent ->
            if (x > 0 && x + extent.width > SHELF_WIDTH) {
                x = 0
                y += height + GAP
                height = 0
            }
            val centre = Point(x + extent.width / 2, y + extent.height / 2)
            x += extent.width + GAP
            height = maxOf(height, extent.height)
            centre
        }
    }

    private fun round(value: Double): Int = StrictMath.round(value).toInt()
}
