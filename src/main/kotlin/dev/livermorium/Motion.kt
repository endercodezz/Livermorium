package dev.livermorium

import net.minecraft.client.Minecraft
import net.minecraft.world.phys.Vec3
import org.joml.Matrix4d
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader

/** Programs of the motion image, compiled once by the effect preparation worker. */
internal object Motion {
    /** Shows the motion image instead of the world. */
    @Volatile var view = java.lang.Boolean.getBoolean("livermorium.motionView")
    /** Read when an effect loads. Nothing consumes the image yet, so only the view asks for it. */
    @Volatile var enabled = view

    private fun shader(name: String): ByteArray {
        val source = checkNotNull(javaClass.getResourceAsStream("motion/$name.frag")).bufferedReader().use { it.readText() }
        return compileShader("motion-$name.frag", shaderc_fragment_shader, source)
    }

    val motion = shader("motion")
    val colors = shader("view")
}

/** Camera of the last frame and the transform that leads back to it. Render thread only. */
internal class Reprojection {
    private val last = Matrix4d()
    private var lastPosition = Vec3.ZERO
    /** Current clip space to the clip space of the last frame, without jitter. */
    val previous = Matrix4f()
    /** Reversed depth of a point at infinity, where only rotation moves the image. */
    var infinity = 0f
        private set
    /** False when the last frame must not be reused. The motion is zero then. */
    var valid = false
        private set

    fun capture(reset: Boolean) {
        val camera = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState
        // The level's projection also holds view bobbing and nausea.
        capture(WorldEffects.levelProjection ?: camera.projectionMatrix, camera.viewRotationMatrix, camera.pos,
            camera.projectionMatrix.m22(), reset || !camera.initialized)
    }

    fun capture(projection: Matrix4fc, rotation: Matrix4fc, position: Vec3, depthScale: Float, reset: Boolean) {
        val current = Matrix4d(projection).mul(Matrix4d(rotation))
        infinity = -depthScale
        valid = !reset
        // Subtract world positions in doubles. A still camera gets the exact identity instead of rounding noise.
        if (reset || current == last && position == lastPosition) previous.identity()
        else previous.set(Matrix4d(last).translate(position.x - lastPosition.x, position.y - lastPosition.y, position.z - lastPosition.z)
            .mul(Matrix4d(current).invert()))
        last.set(current)
        lastPosition = position
    }
}
