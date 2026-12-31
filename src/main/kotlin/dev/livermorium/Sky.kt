package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.BlendFunction
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import dev.livermorium.mixin.SkyAccess
import net.minecraft.client.renderer.SkyRenderer
import net.minecraft.client.renderer.state.level.SkyRenderState
import net.minecraft.world.level.dimension.DimensionType
import org.joml.Matrix4f
import org.joml.Matrix4fc
import org.joml.Vector4f
import org.joml.Vector4fc
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Matches LvSky in glsl/snippets.rs: a matrix, a color and two integers. */
internal const val SKY_CONSTANTS = 88

/** Vertex layout, topology and the game's own blending for each kind of sky geometry. */
internal enum class SkyShape(val textured: Boolean, private val stride: Int, private val uv: Int?, private val paint: Int?,
    val topology: PrimitiveTopology, val blend: BlendFunction?) {
    DOME(false, 12, null, null, PrimitiveTopology.TRIANGLES, null),
    SUNSET(false, 16, null, 12, PrimitiveTopology.TRIANGLE_FAN, BlendFunction.TRANSLUCENT),
    STARS(false, 12, null, null, PrimitiveTopology.QUADS, BlendFunction.OVERLAY),
    CELESTIAL(true, 20, 12, null, PrimitiveTopology.QUADS, BlendFunction.OVERLAY),
    END(true, 24, 12, 20, PrimitiveTopology.QUADS, BlendFunction.TRANSLUCENT);

    val parts get() = (if (uv != null) 1 else 0) or (if (paint != null) 2 else 0)
    val vertices get() = CreateInfo.VertexBuffer(0, stride, 0)
    /** One shader serves every shape, so a missing part reads the position and "parts" ignores it. */
    val attributes get() = listOf(CreateInfo.AttribBinding(0, 0, 0, GpuFormat.RGB32_FLOAT),
        CreateInfo.AttribBinding(0, 1, uv ?: 0, GpuFormat.RG32_FLOAT),
        CreateInfo.AttribBinding(0, 2, paint ?: 0, GpuFormat.RGBA8_UNORM))
}

/** The sky the game drew this frame. Buffers and textures stay the game's and are valid only in that frame. */
internal class SkyFrame(renderer: SkyRenderer, private val state: SkyRenderState, fog: Vector4fc) {
    private val access = renderer as SkyAccess
    val fog = Vector4f(fog)
    val end get() = state.skybox == DimensionType.Skybox.END
    val texture: Pair<GpuTextureView, GpuSampler> get() =
        if (end) access.livermoriumEndTexture().let { it.textureView() to it.sampler() }
        else access.livermoriumAtlas().texture.let { it.textureView() to it.sampler() }
    val flashTexture get() = access.livermoriumAtlas().texture.let { it.textureView() to it.sampler() }

    class Draw(val shape: SkyShape, val stage: Int, val view: Matrix4f, val tint: Vector4fc, val buffer: GpuBuffer,
        val first: Int, val count: Int, val flash: Boolean = false)

    /** Every draw with its transform, in the game's order within each program. */
    fun draws(view: Matrix4fc, tilt: Float, dome: GpuBuffer?, hidden: List<String>) = buildList {
        val quarter = (PI / 2).toFloat()
        fun radians(degrees: Float) = Math.toRadians(degrees.toDouble()).toFloat()
        if (end) {
            if ("sky" !in hidden) add(Draw(SkyShape.END, STAGE_SKY, Matrix4f(view), WHITE, access.livermoriumEndSky(), 0, 36))
            if (state.endFlashIntensity > 1e-5f && "flash" !in hidden) {
                val flash = Matrix4f(view).rotateY(radians(180 - state.endFlashYAngle)).rotateX(radians(-90 - state.endFlashXAngle))
                    .translate(0f, 100f, 0f).scale(60f, 1f, 60f)
                add(Draw(SkyShape.CELESTIAL, STAGE_CUSTOM, flash, Vector4f(state.endFlashIntensity), access.livermoriumEndFlash(),
                    0, 6, true))
            }
            return@buildList
        }
        if ("sky" !in hidden && dome != null) {
            add(Draw(SkyShape.DOME, STAGE_SKY, Matrix4f(view), Vector4f(state.skyColor, 1f), dome, 0, DISC))
            add(Draw(SkyShape.DOME, STAGE_SKY, Matrix4f(view), Vector4f(fog.x, fog.y, fog.z, 1f), dome, DISC, HORIZON))
            val glow = state.sunriseAndSunsetColor
            if (glow.w() > 0.001f) add(Draw(SkyShape.SUNSET, STAGE_SUNSET, Matrix4f(view).rotateX(quarter)
                .rotateZ(if (sin(state.sunAngle) < 0) 3 * quarter else quarter).scale(1f, 1f, glow.w()), Vector4f(glow),
                access.livermoriumSunrise(), 0, 18))
        }
        // The pack tilts the path of the sun, and the uniforms follow the same tilt.
        fun turned(angle: Float) = Matrix4f(view).rotateY(-quarter).rotateZ(radians(tilt)).rotateX(angle)
        fun body(angle: Float, size: Float) = turned(angle).translate(0f, 100f, 0f).scale(size, 1f, size)
        val clear = Vector4f(1f, 1f, 1f, state.rainBrightness)
        if ("sun" !in hidden) add(Draw(SkyShape.CELESTIAL, STAGE_SUN, body(state.sunAngle, 30f), clear, access.livermoriumSun(), 0, 6))
        if ("moon" !in hidden) add(Draw(SkyShape.CELESTIAL, STAGE_MOON, body(state.moonAngle, 20f), clear,
            access.livermoriumMoon(), state.moonPhase.index() * 4, 6))
        if (state.starBrightness > 0 && "stars" !in hidden) add(Draw(SkyShape.STARS, STAGE_STARS, turned(state.starAngle),
            Vector4f(state.starBrightness), access.livermoriumStars(), 0, access.livermoriumStarCount()))
    }

    companion object {
        // Values of MC_RENDER_STAGE_* in pipeline/program.rs.
        private const val STAGE_SKY = 1
        private const val STAGE_SUNSET = 2
        private const val STAGE_CUSTOM = 3
        private const val STAGE_SUN = 4
        private const val STAGE_MOON = 5
        private const val STAGE_STARS = 6
        private const val DISC = 8 * 3
        private const val HORIZON = 8 * 9
        private val WHITE = Vector4f(1f)

        /**
         * The game's sky disc and, joined to its rim, the background below it. The game clears that part
         * to the fog color, but packs compute their sky per pixel and expect geometry everywhere.
         */
        fun dome(device: GpuDevice): GpuBuffer {
            val data = MemoryUtil.memAlloc((DISC + HORIZON) * 12)
            try {
                fun vertex(corner: Int?, y: Float) {
                    val angle = (corner ?: 0) * PI / 4
                    val radius = if (corner == null) 0f else 512f
                    data.putFloat(radius * cos(angle).toFloat()).putFloat(y).putFloat(radius * sin(angle).toFloat())
                }
                for (i in 0..7) { vertex(null, 16f); vertex(i, 16f); vertex((i + 1) % 8, 16f) }
                for (i in 0..7) {
                    val next = (i + 1) % 8
                    vertex(i, 16f); vertex(next, 16f); vertex(next, -512f)
                    vertex(i, 16f); vertex(next, -512f); vertex(i, -512f)
                    vertex(null, -512f); vertex(i, -512f); vertex(next, -512f)
                }
                return device.createBuffer({ "Livermorium sky" }, GpuBuffer.USAGE_VERTEX, data.flip())
            } finally { MemoryUtil.memFree(data) }
        }

        /** The pipeline and its other uniforms must already be bound. */
        fun draw(pass: RenderPass, draw: Draw) {
            MemoryStack.stackPush().use { stack ->
                val constants = stack.malloc(SKY_CONSTANTS)
                draw.view.get(0, constants)
                draw.tint.get(64, constants)
                constants.putInt(80, draw.shape.parts).putInt(84, draw.stage)
                pass.pushConstants(constants)
            }
            pass.setVertexBuffer(0, draw.buffer.slice())
            if (draw.shape.topology == PrimitiveTopology.QUADS) {
                val indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
                pass.setIndexBuffer(indices.getBuffer(draw.count), indices.type())
                pass.drawIndexed(draw.count, 1, 0, draw.first, 0)
            } else pass.draw(draw.count, 1, draw.first, 0)
        }
    }
}
