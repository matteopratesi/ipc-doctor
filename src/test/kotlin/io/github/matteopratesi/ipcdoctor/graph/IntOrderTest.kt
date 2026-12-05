// SPDX-License-Identifier: Apache-2.0
package io.github.matteopratesi.ipcdoctor.graph

import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class IntOrderTest {
    @Test
    fun keysInOrderOrNot() {
        val cases = listOf(
            intArrayOf(),
            intArrayOf(5),
            intArrayOf(1, 2, 2, 3),
            intArrayOf(3, 1, 2, 1, 3, 0),
            intArrayOf(Int.MAX_VALUE, -1, 0, Int.MIN_VALUE, 1, -1, Int.MAX_VALUE, 256, 255, 65536, Int.MIN_VALUE),
        )
        for (keys in cases) assertEquals(stable(keys), IntOrder.of(keys).toList(), keys.contentToString())
    }

    @Test
    fun randomKeysWithRepeats() {
        val random = Random(1)
        repeat(200) {
            val keys = IntArray(random.nextInt(2, 500)) {
                if (random.nextBoolean()) random.nextInt(-3, 3) else random.nextInt()
            }
            assertEquals(stable(keys), IntOrder.of(keys).toList(), keys.contentToString())
        }
    }

    @Test
    fun eachGroupOnItsOwn() {
        val keys = intArrayOf(3, 1, 2, 9, 7, 7, 5, 4, 4)
        assertEquals(listOf(1, 2, 0, 4, 5, 3, 7, 8, 6), IntOrder.of(keys, intArrayOf(0, 3, 3, 6, 9)).toList())
        // Each group in order, the whole not.
        assertEquals((0 until 6).toList(), IntOrder.of(intArrayOf(1, 2, 3, 1, 2, 3), intArrayOf(0, 3, 6)).toList())
    }

    @Test
    fun smallestFew() {
        val random = Random(2)
        val fixed = listOf(
            emptyList(),
            listOf(4),
            listOf(9, 4, 7, 1, 8, 3, 6, 4, 1),
            listOf(Int.MAX_VALUE, -1, Int.MIN_VALUE, 0),
        )
        val randomLists = List(100) {
            List(random.nextInt(0, 50)) { if (random.nextBoolean()) random.nextInt(-3, 3) else random.nextInt() }
        }
        for (values in fixed + randomLists) {
            for (max in 0..6) {
                assertEquals(values.sorted().take(max), IntOrder.smallest(values, max).toList(), "$values, $max")
            }
        }
    }

    // The indices in the order of a stable sort by comparison.
    private fun stable(keys: IntArray) = keys.indices.sortedBy { keys[it] }
}
