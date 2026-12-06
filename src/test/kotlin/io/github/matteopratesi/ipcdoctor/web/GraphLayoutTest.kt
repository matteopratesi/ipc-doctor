// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.web

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GraphLayoutTest {
    @Test
    fun sameBoxesSamePositions() {
        val sizes = listOf(3, 0, 7, MAX_THREADS, 1, 12)
        for (ring in listOf(true, false)) {
            val first = place(boxes(sizes), ring)
            val second = place(boxes(sizes), ring)
            assertEquals(first.at, second.at)
            assertEquals(first.key, second.key)
        }
    }

    @Test
    fun ringWithoutOverlaps() {
        val random = Random(SEED)
        for (count in 1..GraphLayout.MAX_RING) {
            for (sizes in cases(count, random)) assertPlaced(boxes(sizes), ring = true, "ring $sizes")
        }
    }

    @Test
    fun shelvesWithoutOverlaps() {
        val random = Random(SEED)
        for (count in 1..MAX_BOXES) {
            val sizes = List(count) { random.nextInt(MAX_THREADS + 1) }
            assertPlaced(boxes(sizes), ring = false, "shelves $sizes")
            // More than MAX_RING boxes go on shelves in the default view too.
            assertPlaced(boxes(sizes), ring = true, "ring $sizes")
        }
        for (sizes in listOf(List(MAX_BOXES) { 0 }, List(MAX_BOXES) { MAX_THREADS })) {
            assertPlaced(boxes(sizes), ring = false, "shelves of ${sizes.first()}")
        }
    }

    @Test
    fun theRing() {
        // No box; one box at the origin; two side by side, the first one on the left.
        for (ring in listOf(true, false)) assertEquals(emptyMap(), place(emptyList(), ring).at)
        assertEquals(mapOf("p-1" to Point(0, 0)), place(boxes(listOf(0)), ring = true).at)
        val two = place(boxes(listOf(1, 1)), ring = true).at
        assertEquals(two.getValue("p-1").y, two.getValue("p-2").y)
        assertTrue(two.getValue("p-1").x < two.getValue("p-2").x)
        // From three on, the first one at the top, or right of the top with a multiple of four.
        val three = place(boxes(listOf(1, 1, 1)), ring = true).at
        assertEquals(0, three.getValue("p-1").x)
        assertTrue(three.getValue("p-1").y < 0)
        for (count in 3..GraphLayout.MAX_RING) {
            val at = place(boxes(List(count) { 1 }), ring = true).at
            val centres = (1..count).map { at.getValue("p-$it") }
            assertTrue(centres.none { it.y == 0 }, "$count")
            assertTrue(centres.first().y < 0, "$count")
            // Clockwise on the screen, where y grows downwards.
            val (first, second) = centres
            assertTrue(first.x.toLong() * second.y - first.y.toLong() * second.x > 0, "$count")
        }
    }

    @Test
    fun titlesUnderTheLowerBoxes() {
        val random = Random(SEED)
        for (count in 1..GraphLayout.MAX_RING) {
            for (sizes in cases(count, random)) {
                val placed = place(boxes(sizes), ring = true)
                val lower = boxes(sizes).map { it.id }.filterTo(HashSet()) { placed.at.getValue(it).y > 0 }
                assertEquals(lower, placed.below, "$sizes")
            }
        }
        // None on shelves.
        assertEquals(emptySet(), place(boxes(List(GraphLayout.MAX_RING + 1) { 1 }), ring = true).below)
        assertEquals(emptySet(), place(boxes(listOf(1, 1, 1)), ring = false).below)
    }

    @Test
    fun shelvesFromTheLeft() {
        val at = place(boxes(List(GraphLayout.MAX_RING + 1) { 0 }), ring = true).at
        val centres = (1..GraphLayout.MAX_RING + 1).map { at.getValue("p-$it") }
        val cell = GraphLayout.extent(0)
        assertEquals(Point(cell.width / 2, cell.height / 2), centres.first())
        assertEquals(centres[0].y, centres[1].y)
        assertEquals(cell.width + GraphLayout.GAP, centres[1].x - centres[0].x)
        // A new shelf past SHELF_WIDTH.
        val wide = place(boxes(List(GraphLayout.MAX_RING + 1) { MAX_THREADS }), ring = true).at
        val box = GraphLayout.extent(MAX_THREADS)
        assertEquals(box.height + GraphLayout.GAP, wide.getValue("p-2").y - wide.getValue("p-1").y)
        assertEquals(wide.getValue("p-1").x, wide.getValue("p-2").x)
    }

    @Test
    fun ringAboveTheShelves() {
        val random = Random(SEED)
        repeat(MIXED_ROUNDS) {
            val all = boxes(List(random.nextInt(1, MAX_MIXED + 1)) { random.nextInt(MAX_THREADS + 1) })
            val count = random.nextInt(minOf(all.size, GraphLayout.MAX_RING) + 1)
            assertMixed(all, all.shuffled(random).take(count).mapTo(HashSet()) { it.id })
        }
        // More than MAX_RING: every box on shelves, as before.
        val many = boxes(List(GraphLayout.MAX_RING + 2) { 1 })
        assertEquals(place(many, ring = false).at, GraphLayout.place(many, ids(many.drop(1))).at)
    }

    @Test
    fun threadsInColumns() {
        val placed = place(boxes(listOf(GraphLayout.ROWS + 1)), ring = false).at
        val first = placed.getValue("t-1-1")
        assertEquals(Point(first.x, first.y + GraphLayout.CELL_HEIGHT), placed.getValue("t-1-2"))
        assertEquals(Point(first.x + GraphLayout.CELL_WIDTH, first.y), placed.getValue("t-1-${GraphLayout.ROWS + 1}"))
        val box = GraphLayout.extent(GraphLayout.ROWS + 1)
        assertEquals(2 * GraphLayout.CELL_WIDTH + 2 * GraphLayout.MARGIN, box.width)
        assertEquals(GraphLayout.ROWS * GraphLayout.CELL_HEIGHT + 2 * GraphLayout.MARGIN, box.height)
        // A box without threads takes one cell.
        val empty = GraphLayout.extent(0)
        assertEquals(GraphLayout.CELL_WIDTH + 2 * GraphLayout.MARGIN, empty.width)
        assertEquals(GraphLayout.CELL_HEIGHT + 2 * GraphLayout.MARGIN, empty.height)
    }

    @Test
    fun keys() {
        val key = GraphLayout.key(listOf("p-1", "t-1-1", "p-2"))
        assertTrue(Regex("[0-9a-f]{16}").matches(key), key)
        assertEquals(key, GraphLayout.key(listOf("p-2", "p-1", "t-1-1")))
        assertNotEquals(key, GraphLayout.key(listOf("p-1", "t-1-1")))
        assertNotEquals(key, GraphLayout.key(listOf("p-1", "t-1-1", "p-3")))
        assertNotEquals(GraphLayout.key(listOf("a", "bc")), GraphLayout.key(listOf("ab", "c")))
        val ids = listOf("p-1", "t-1-1", "t-1-2", "p-2")
        assertEquals(GraphLayout.key(ids, listOf("p-1", "p-2")), place(boxes(listOf(2, 0)), ring = true).key)
        assertEquals(GraphLayout.key(ids), place(boxes(listOf(2, 0)), ring = false).key)
        // The same nodes with another ring: another key.
        assertNotEquals(GraphLayout.key(ids), GraphLayout.key(ids, listOf("p-1", "p-2")))
        assertNotEquals(GraphLayout.key(ids, listOf("p-1")), GraphLayout.key(ids, listOf("p-2")))
        // Equal if and only if the sets of ids are equal.
        val random = Random(SEED)
        val pool = (1..KEY_POOL).map { "t-1-$it" }
        val sets = List(KEY_SETS) { pool.filter { random.nextBoolean() }.toSet() }
        val keys = sets.map { GraphLayout.key(it.shuffled(random)) }
        for (i in sets.indices) {
            for (j in sets.indices) assertEquals(sets[i] == sets[j], keys[i] == keys[j], "$i $j")
        }
    }

    // With [ring], every box on the ring, up to MAX_RING, as in the default view; else on shelves.
    private fun place(boxes: List<GraphLayout.Box>, ring: Boolean): GraphLayout.Placed =
        GraphLayout.place(boxes, if (ring) ids(boxes) else emptySet())

    private fun ids(boxes: List<GraphLayout.Box>): Set<String> = boxes.mapTo(HashSet()) { it.id }

    // A box with the threads of each size, by pid and tid: p-1 with t-1-1, t-1-2, then p-2.
    private fun boxes(sizes: List<Int>): List<GraphLayout.Box> = sizes.mapIndexed { i, size ->
        GraphLayout.Box("p-${i + 1}", (1..size).map { "t-${i + 1}-$it" })
    }

    // Random sizes, then boxes all empty, all full, and one full among empty ones.
    private fun cases(count: Int, random: Random): List<List<Int>> {
        val mixed = List(count) { if (it == count / 2) MAX_THREADS else 0 }
        return List(ROUNDS) { List(count) { random.nextInt(MAX_THREADS + 1) } } +
            listOf(List(count) { 0 }, List(count) { MAX_THREADS }, mixed)
    }

    // Every node placed, no two boxes closer than GAP but for rounding, each thread in its box and
    // apart from the other threads, coordinates bounded. One assertion for each check: the messages
    // are long.
    private fun assertPlaced(boxes: List<GraphLayout.Box>, ring: Boolean, what: String) =
        assertPlaced(boxes, if (ring) ids(boxes) else emptySet(), what)

    private fun assertPlaced(boxes: List<GraphLayout.Box>, ring: Set<String>, what: String) {
        val placed = GraphLayout.place(boxes, ring)
        val ids = boxes.flatMap { listOf(it.id) + it.threads }
        assertEquals(ids.toSet(), placed.at.keys, what)
        assertTrue(placed.at.values.all { it.x in -BOUND..BOUND && it.y in -BOUND..BOUND }, what)
        val rects = boxes.map { box ->
            val extent = GraphLayout.extent(box.threads.size)
            Rect.around(placed.at.getValue(box.id), extent.width, extent.height)
        }
        val close = rects.indices.asSequence()
            .flatMap { i -> (i + 1 until rects.size).asSequence().map { j -> i to j } }
            .firstOrNull { (i, j) -> rects[i].distance(rects[j]) < GraphLayout.GAP - ROUNDING }
        assertEquals(null, close, what)
        val badBoxes = boxes.indices.filterNot { i ->
            val cells = boxes[i].threads.map { Rect.around(placed.at.getValue(it), CELL.first, CELL.second) }
            val inner = rects[i].inset(GraphLayout.MARGIN)
            val overlap = cells.indices.any { a -> (a + 1 until cells.size).any { cells[a].overlaps(cells[it]) } }
            cells.all(inner::contains) && !overlap
        }
        assertEquals(emptyList(), badBoxes, what)
    }

    // No overlap, the same places for the same boxes, the ring at the top left and the shelves under
    // it. The ring is that of its boxes alone, moved, with the titles under the same boxes as in the
    // default view, where the boxes have fewer threads.
    private fun assertMixed(all: List<GraphLayout.Box>, ring: Set<String>) {
        val what = "${all.map { it.threads.size }}, ring $ring"
        assertPlaced(all, ring, what)
        val placed = GraphLayout.place(all, ring)
        val again = GraphLayout.place(all, ring)
        assertEquals(placed.at, again.at, what)
        assertEquals(placed.key, again.key, what)
        val (onRing, shelved) = all.partition { it.id in ring }
        if (onRing.isEmpty() || shelved.isEmpty()) return
        val rect = { box: GraphLayout.Box ->
            val extent = GraphLayout.extent(box.threads.size)
            Rect.around(placed.at.getValue(box.id), extent.width, extent.height)
        }
        assertEquals(0, onRing.minOf { rect(it).left }, what)
        assertEquals(0, onRing.minOf { rect(it).top }, what)
        assertEquals(onRing.maxOf { rect(it).bottom } + GraphLayout.GAP, shelved.minOf { rect(it).top }, what)
        assertEquals(0, shelved.minOf { rect(it).left }, what)
        val alone = GraphLayout.place(onRing, ring).at
        val shifts = onRing.map { box ->
            val (moved, centred) = placed.at.getValue(box.id) to alone.getValue(box.id)
            Point(moved.x - centred.x, moved.y - centred.y)
        }
        assertEquals(1, shifts.toSet().size, what)
        val fewer = onRing.map { GraphLayout.Box(it.id, it.threads.take(1)) }
        assertEquals(GraphLayout.place(fewer, ring).below, placed.below, what)
    }

    private class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
        fun inset(by: Int) = Rect(left + by, top + by, right - by, bottom - by)

        fun contains(other: Rect) =
            other.left >= left && other.right <= right && other.top >= top && other.bottom <= bottom

        fun overlaps(other: Rect) = left < other.right && other.left < right && top < other.bottom && other.top < bottom

        fun distance(other: Rect): Double {
            val dx = maxOf(0, other.left - right, left - other.right).toDouble()
            val dy = maxOf(0, other.top - bottom, top - other.bottom).toDouble()
            return StrictMath.hypot(dx, dy)
        }

        companion object {
            // Widths and heights are even: the centre is exact.
            fun around(centre: Point, width: Int, height: Int) =
                Rect(centre.x - width / 2, centre.y - height / 2, centre.x + width / 2, centre.y + height / 2)
        }
    }

    private companion object {
        const val SEED = 20261205L
        const val ROUNDS = 20
        const val MAX_THREADS = 40
        const val MAX_BOXES = 200
        const val KEY_POOL = 12
        const val MIXED_ROUNDS = 300
        const val MAX_MIXED = 30
        const val KEY_SETS = 300
        const val BOUND = 1_000_000

        // Centres are rounded to integers: two boxes can come closer by less than two.
        const val ROUNDING = 2
        val CELL = GraphLayout.CELL_WIDTH to GraphLayout.CELL_HEIGHT
    }
}
