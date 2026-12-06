// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import java.security.MessageDigest
import java.util.HexFormat

/**
 * Where the nodes of a view go. A function of the set of nodes only: the same nodes always get the
 * same positions, so the page moves them only when the set changes. Each process is a box with its
 * threads in a grid; the boxes go on a ring, on shelves, or on a ring with shelves under it.
 * Coordinates are integers: the centre of each node.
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
     * [at]: the centre of each node; [key]: the result of [GraphLayout.key] for their ids and the
     * boxes on the ring; [below]: the boxes under the centre of the ring, whose titles go under them.
     */
    class Placed(val at: Map<String, Point>, val key: String, val below: Set<String>)

    /**
     * [boxes] by pid. The boxes of [ring], if at most [MAX_RING], go on a ring, the first one at the
     * top, or on the left of two; the others on shelves, under the ring.
     */
    fun place(boxes: List<Box>, ring: Set<String>): Placed {
        val extents = boxes.map { extent(it.threads.size) }
        val onRing = boxes.indices.filter { boxes[it].id in ring }.takeIf { it.size <= MAX_RING }.orEmpty()
        val centres = Array(boxes.size) { Point(0, 0) }
        for ((i, centre) in onRing.zip(polygon(onRing.map { extents[it] }))) centres[i] = centre
        val below = onRing.filter { centres[it].y > 0 }.mapTo(HashSet()) { boxes[it].id }
        val shelved = boxes.indices.filter { it !in onRing }
        if (shelved.isNotEmpty()) {
            var top = 0
            if (onRing.isNotEmpty()) {
                // The ring at the top left, and the shelves under it.
                val left = onRing.minOf { centres[it].x - extents[it].width / 2 }
                val up = onRing.minOf { centres[it].y - extents[it].height / 2 }
                for (i in onRing) centres[i] = Point(centres[i].x - left, centres[i].y - up)
                top = onRing.maxOf { centres[it].y + extents[it].height / 2 } + GAP
            }
            for ((i, centre) in shelved.zip(shelves(shelved.map { extents[it] }, top))) centres[i] = centre
        }
        val at = HashMap<String, Point>()
        for ((i, box) in boxes.withIndex()) {
            val centre = centres[i]
            at[box.id] = centre
            val left = centre.x - extents[i].width / 2 + MARGIN + CELL_WIDTH / 2
            val top = centre.y - extents[i].height / 2 + MARGIN + CELL_HEIGHT / 2
            for ((j, thread) in box.threads.withIndex()) {
                at[thread] = Point(left + j / ROWS * CELL_WIDTH, top + j % ROWS * CELL_HEIGHT)
            }
        }
        return Placed(at, key(boxes.flatMap { listOf(it.id) + it.threads }, onRing.map { boxes[it].id }), below)
    }

    fun extent(threads: Int): Extent {
        val columns = maxOf(1, (threads + ROWS - 1) / ROWS)
        val rows = threads.coerceIn(1, ROWS)
        return Extent(columns * CELL_WIDTH + 2 * MARGIN, rows * CELL_HEIGHT + 2 * MARGIN)
    }

    /**
     * 16 hex digits of the SHA-256 of the sorted [ids] and of the boxes on the [ring], marked: the same
     * for the same set of nodes in the same places.
     */
    fun key(ids: Collection<String>, ring: Collection<String> = emptyList()): String {
        val digest = MessageDigest.getInstance("SHA-256")
        // No id has a space.
        for (id in (ids + ring.map { "ring $it" }).sorted()) digest.update("$id\n".toByteArray(Charsets.US_ASCII))
        return HexFormat.of().formatHex(digest.digest(), 0, KEY_BYTES)
    }

    // On the vertices of a regular polygon, clockwise on the screen. Two neighbours are a diagonal of
    // the largest box and a gap apart: no two boxes touch, whatever the angle. Two boxes go side by
    // side. From three on, the first one is at the top, half a step further with a multiple of four:
    // no centre is level with the origin, and an arrow between two boxes does not cross the title of
    // either, above an upper box and under a lower one.
    private fun polygon(extents: List<Extent>): List<Point> {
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

    // From left to right, from [top] down, on a new shelf past SHELF_WIDTH.
    private fun shelves(extents: List<Extent>, top: Int): List<Point> {
        var x = 0
        var y = top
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
