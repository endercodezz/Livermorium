package dev.livermorium

import kotlin.math.abs

/** A single animal's last leg rotations. No model, world or GPU references. */
class Stride {
    private var sample = -1
    private var phase = 0f
    private var speed = 0f
    var right = 0f
    var left = 0f

    fun reuse(age: Float, position: Float, amplitude: Float): Boolean {
        // Four samples per game tick. Never carry a pose across a tick boundary.
        val slot = (age * 4).toInt()
        // cos is 1-Lipschitz. Bound the change of 1.4 * speed * cos(0.6662 * position)
        // before reusing either diagonal, even during sudden acceleration.
        if (slot == sample && abs(amplitude - speed) + 0.6662f * speed * abs(position - phase) <= 0.025f) return true
        sample = slot
        phase = position
        speed = amplitude
        return false
    }
}

interface Striding {
    var livermoriumStride: Stride?
}
