package dev.livermorium

import net.minecraft.world.phys.Vec3
import org.joml.Matrix4f
import org.joml.Vector4f
import org.junit.Test
import kotlin.math.abs
import kotlin.math.tan

class ReprojectionTest {
    // Reversed depth: one at the near plane, zero at the far one.
    private val near = 0.05f
    private val far = 512f
    private val scale = near / (far - near)
    private val projection = Matrix4f().perspective(1.2f, 16f / 9, near, far).m22(scale).m32(far * scale)

    private fun clip(rotation: Matrix4f, camera: Vec3, point: Vec3) = Vector4f((point.x - camera.x).toFloat(),
        (point.y - camera.y).toFloat(), (point.z - camera.z).toFloat(), 1f).mul(rotation).mul(projection).let { it.div(it.w) }

    private fun near(a: Vector4f, b: Vector4f, tolerance: Float) = abs(a.x - b.x) < tolerance && abs(a.y - b.y) < tolerance

    @Test
    fun aStillCameraIsExactlyStill() {
        val history = Reprojection()
        val rotation = Matrix4f().rotateX(0.3f).rotateY(1.1f)
        val camera = Vec3(29_999_000.3, 70.1, -29_999_000.7)
        history.capture(projection, rotation, camera, scale, true)
        check(!history.valid && history.previous == Matrix4f())
        history.capture(projection, Matrix4f(rotation), Vec3(camera.x, camera.y, camera.z), scale, false)
        check(history.valid && history.previous == Matrix4f())
    }

    @Test
    fun pointsReturnToTheirLastPlaceNearTheWorldBorder() {
        val history = Reprojection()
        val before = Vec3(29_999_000.3, 70.1, -29_999_000.7)
        val after = Vec3(29_999_000.7, 70.4, -29_999_001.2)
        val first = Matrix4f().rotateX(0.30f).rotateY(0.10f)
        val second = Matrix4f().rotateX(0.33f).rotateY(0.06f)
        history.capture(projection, first, before, scale, true)
        history.capture(projection, second, after, scale, false)
        for (distance in listOf(1.5, 12.0, 90.0, 400.0)) {
            val point = Vec3(after.x + 0.1 * distance, after.y - 0.3 * distance, after.z - distance)
            val now = clip(second, after, point)
            val back = history.previous.transform(Vector4f(now)).let { it.div(it.w) }
            // A hundredth of a pixel on a 4K screen.
            check(near(back, clip(first, before, point), 1e-5f)) { "$distance: $back ${clip(first, before, point)}" }
        }
    }

    @Test
    fun theSkyTurnsButDoesNotMove() {
        val history = Reprojection()
        history.capture(projection, Matrix4f(), Vec3.ZERO, scale, true)
        history.capture(projection, Matrix4f(), Vec3(5.0, 3.0, -9.0), scale, false)
        val sky = history.previous.transform(Vector4f(0.4f, -0.2f, history.infinity, 1f)).let { it.div(it.w) }
        check(near(sky, Vector4f(0.4f, -0.2f, 0f, 1f), 1e-4f)) { sky }
        // Turning right by one degree moves everything left, so the last position lies to the right.
        val angle = Math.toRadians(1.0).toFloat()
        history.capture(projection, Matrix4f().rotateY(angle), Vec3(5.0, 3.0, -9.0), scale, false)
        val turned = history.previous.transform(Vector4f(0f, 0f, history.infinity, 1f)).let { it.div(it.w) }
        check(abs(turned.x - tan(angle) * projection.m00()) < 1e-5f && abs(turned.y) < 1e-6f) { turned }
    }
}
