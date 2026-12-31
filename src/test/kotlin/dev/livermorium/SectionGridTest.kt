package dev.livermorium

import org.junit.Test

class SectionGridTest {
    @Test
    fun centeredSlotsCoverEveryColumnExactlyOnce() {
        for (radius in listOf(2, 8, 16, 32)) {
            val width = 2 * radius + 1
            for (center in listOf(-1874999, -65, -1, 0, 1, 72, 1874999)) {
                val mapped = (0 until width).map { slot ->
                    SectionGrid.axis(slot, center, radius).also { check(Math.floorMod(it, width) == slot) }
                }
                check(mapped.sorted() == (center - radius..center + radius).toList())
            }
        }
    }

    @Test
    fun wrappedStripsMatchFullRepositionWithoutDoubleResets() {
        for (r in listOf(2, 8, 16, 32)) for (x in listOf(-73, 0, 82)) {
            val z = -x - 1
            val width = 2 * r + 1
            for (dx in -1..1) for (dz in -1..1) {
                val moved = mutableMapOf<Pair<Int, Int>, Pair<Int, Int>>()
                SectionGrid.shift(x, z, dx, dz, r) { oldX, oldZ, newX, newZ ->
                    check(moved.put(oldX to oldZ, newX to newZ) == null)
                }
                for (a in x - r..x + r) for (b in z - r..z + r) {
                    val target = SectionGrid.axis(Math.floorMod(a, width), x + dx, r) to
                        SectionGrid.axis(Math.floorMod(b, width), z + dz, r)
                    val old = a to b
                    check(moved.remove(old) == target.takeUnless { it == old })
                }
                check(moved.isEmpty())
            }
        }
    }
}
