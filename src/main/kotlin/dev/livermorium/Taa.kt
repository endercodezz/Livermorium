package dev.livermorium

import org.joml.Matrix4f
import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader

/** Temporal antialiasing. The camera moves by part of a pixel every frame and the frames are averaged along the motion image. */
internal object Taa {
    val resolve = compileShader("taa-resolve.frag", shaderc_fragment_shader,
        checkNotNull(javaClass.getResourceAsStream("taa/resolve.frag")).bufferedReader().use { it.readText() })
}

/** Moves the camera by part of a pixel, in clip space. Render thread only. */
internal class Jitter {
    private var index = 0
    var x = 0f
        private set
    var y = 0f
        private set

    /** The Halton sequence covers a pixel evenly after any number of frames. */
    fun next(width: Int, height: Int, length: Int = LENGTH) {
        if (width <= 0 || height <= 0) return stop()
        index = index % length + 1
        x = (2 * halton(index, 2) - 1) / width
        y = (2 * halton(index, 3) - 1) / height
    }

    fun stop() {
        x = 0f
        y = 0f
    }

    /** [matrix] with its image moved, or itself while the camera stays in place. */
    fun shift(matrix: Matrix4f): Matrix4f = if (x == 0f && y == 0f) matrix else Matrix4f().translation(x, y, 0f).mul(matrix)

    companion object {
        const val LENGTH = 16
        fun halton(index: Int, base: Int): Float {
            var result = 0f
            var part = 1f
            var left = index
            while (left > 0) {
                part /= base
                result += part * (left % base)
                left /= base
            }
            return result
        }
    }
}
