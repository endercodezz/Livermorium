package dev.livermorium

import kotlin.math.abs

class ShadowChunksTest {
    @org.junit.Test
    fun visitsEachRingOnceBeforeMovingOutward() {
        for (radius in listOf(0, 1, 2, 16, 32)) {
            val visited = HashSet<Pair<Int, Int>>()
            var previous = 0
            visitShadowChunks(-7, 3, radius) { x, z ->
                val ring = maxOf(abs(x + 7), abs(z - 3))
                check(ring in previous..radius)
                check(visited.add(x to z))
                previous = ring
            }
            val width = 2 * radius + 1
            check(visited.size == width * width)
        }
    }
}
