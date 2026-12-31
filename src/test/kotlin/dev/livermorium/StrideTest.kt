package dev.livermorium

import kotlin.math.abs
import kotlin.math.cos
import org.junit.Test

class StrideTest {
    @Test
    fun samplesAreLocalToOneAnimalAndQuarterTick() {
        val first = Stride()
        val second = Stride()
        check(!first.reuse(10f, 2f, 0.4f))
        check(first.reuse(10.24f, 2.03f, 0.4f))
        check(!second.reuse(10.24f, 2.03f, 0.4f))
        check(!first.reuse(10.25f, 2.03f, 0.4f))
        check(!first.reuse(11f, 2.03f, 0.4f))
        check(!first.reuse(10.99f, 2.03f, 0.4f))
    }

    @Test
    fun suddenChangesRefreshWithinTheSameWindow() {
        val stride = Stride()
        check(!stride.reuse(3f, 0f, 0.5f))
        check(!stride.reuse(3.01f, 0f, 0.6f))
        check(!stride.reuse(3.02f, 0.1f, 0.6f))
        check(stride.reuse(3.03f, 0.15f, 0.6f))
        check(!stride.reuse(3.04f, 0.2f, 0.6f))
    }

    @Test
    fun bothDiagonalsStayWithinAngularBudget() {
        val stride = Stride()
        var hits = 0
        repeat(4000) { i ->
            val age = i / 40f
            val speed = 0.5f + 0.48f * cos(age * 0.3f)
            val phase = age * 0.7f
            val right = 1.4f * speed * cos(phase * 0.6662f)
            val left = 1.4f * speed * cos(phase * 0.6662f + Math.PI.toFloat())
            if (stride.reuse(age, phase, speed)) {
                check(abs(stride.left - left) <= 0.035f && abs(stride.right - right) <= 0.035f)
                hits++
            } else {
                stride.left = left
                stride.right = right
            }
        }
        check(hits > 2000)
    }
}
