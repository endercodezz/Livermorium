package dev.livermorium

import org.joml.Matrix4f
import org.joml.Vector4f
import org.junit.Test
import kotlin.math.abs
import kotlin.math.roundToInt

class JitterTest {
    @Test
    fun coversThePixelEvenly() {
        val jitter = Jitter()
        val points = List(Jitter.LENGTH) {
            jitter.next(200, 100)
            // Back to parts of a pixel.
            jitter.x * 100 to jitter.y * 50
        }
        check(points.all { (x, y) -> abs(x) < 0.5f && abs(y) < 0.5f })
        check(points.map { it.first }.average().let { abs(it) < 0.05 } && points.map { it.second }.average().let { abs(it) < 0.05 })
        for (part in 0..3) check(points.count { (x, y) -> (x > 0) == (part and 1 == 1) && (y > 0) == (part and 2 == 2) } in 2..6)
        jitter.next(200, 100)
        check(jitter.x * 100 to jitter.y * 50 == points[0]) { "The sequence does not repeat" }
    }

    @Test
    fun movesTheImageByTheSamePartAtAnyDistance() {
        val jitter = Jitter()
        val projection = Matrix4f().setPerspective(1.2f, 1.5f, 0.05f, 500f)
        check(jitter.shift(projection) === projection)
        jitter.next(200, 100)
        val moved = jitter.shift(projection)
        for (z in listOf(-0.3f, -5f, -300f)) {
            val a = projection.transform(Vector4f(0.1f, 0.2f, z, 1f))
            val b = moved.transform(Vector4f(0.1f, 0.2f, z, 1f))
            check(((b.x / b.w - a.x / a.w) * 1e5f).roundToInt() == (jitter.x * 1e5f).roundToInt() && b.w == a.w && b.z == a.z)
        }
        jitter.next(0, 100)
        check(jitter.shift(projection) === projection)
    }
}
