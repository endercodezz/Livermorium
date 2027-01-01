package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.pipeline.*
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo
import org.joml.Vector4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import java.util.Optional

/** Where every pixel was in the last frame. [splits] tells that the pack draws terrain, after the objects left to the game. */
internal class MotionImage(private val canvas: Canvas, private val shaders: Motion, private val splits: Boolean, private val black: Image) {
    private val device = canvas.device
    private lateinit var camera: CompiledRenderPipeline
    private lateinit var objects: CompiledRenderPipeline
    private lateinit var view: CompiledRenderPipeline
    private val reprojection = Reprojection()
    private val layout = RenderPassLayout.simple("Livermorium motion", GpuFormat.RGBA16_FLOAT, 1)
    /** Motion in render pixels, then one where it is known. See motion.frag. */
    var image: Image? = null
        private set
    private var terrainDepth: Image? = null
    /** Only for packs that draw terrain, which comes after the objects left to the game. */
    private var earlierDepth: Image? = null
    /** Everything before water and other see-through surfaces. */
    private var opaqueDepth: Image? = null
    /** Current and last position of every known vertex. */
    private var vertices: GpuBuffer? = null
    val valid get() = image != null && reprojection.valid

    /** Compile one pipeline per call. Returns the number left. */
    fun build(): Int {
        if (!::camera.isInitialized) {
            camera = canvas.own(canvas.utility("motion", shaders.motion, GpuFormat.RGBA16_FLOAT,
                samplers = listOf("source", "terrain", "before", "opaque"), constants = 80))
            return 3
        }
        if (!::objects.isInitialized) {
            objects = canvas.own(canvas.pipeline("object motion", shaders.objectVertex, shaders.objectFragment) { modules ->
                CreateInfo("livermorium/object motion", modules, listOf(CreateInfo.VertexBuffer(0, VertexHistory.STRIDE, 0)),
                    listOf(CreateInfo.AttribBinding(0, 0, 0, GpuFormat.RGB32_FLOAT), CreateInfo.AttribBinding(0, 1, 12, GpuFormat.RGB32_FLOAT)),
                    listOf(CreateInfo.Uniform("source", 0, 0, UniformType.COMBINED_IMAGE_SAMPLER, null)), 128, null, PolygonMode.FILL, false,
                    listOf(ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL)), PrimitiveTopology.TRIANGLES, layout.subpass(0))
            })
            return 2
        }
        if (!::view.isInitialized) {
            view = canvas.own(canvas.utility("motion view", shaders.colors, canvas.format, ColorTargetState.WRITE_COLOR))
            return 1
        }
        return 0
    }

    fun resize(width: Int, height: Int) {
        release()
        image = Image(device, "lv-motion", GpuFormat.RGBA16_FLOAT, width, height)
        terrainDepth = Image(device, "lv-terrain-depth", GpuFormat.D32_FLOAT, width, height)
        opaqueDepth = Image(device, "lv-solid-depth", GpuFormat.D32_FLOAT, width, height)
        if (splits) earlierDepth = Image(device, "lv-earlier-depth", GpuFormat.D32_FLOAT, width, height)
    }

    fun capture(reset: Boolean) = reprojection.capture(reset)

    /** Terrain and what came before it are alone in the depth image. */
    fun terrainDrawn(main: RenderTarget) = keep(main, terrainDepth)
    fun beforeTerrain(main: RenderTarget) = keep(main, earlierDepth)
    fun opaqueDrawn(main: RenderTarget) = keep(main, opaqueDepth)

    private fun keep(main: RenderTarget, depth: Image?) {
        if (depth != null) canvas.copy(main.depthTexture!!, depth.texture, depth.width, depth.height)
    }

    /** Fill the image from the camera and the objects seen in both frames, once the world is finished. [split] when a pack program drew the terrain. */
    fun draw(main: RenderTarget, split: Boolean) {
        val target = image ?: return
        moveCamera(main, target, split)
        moveObjects(main, target)
    }

    private fun moveCamera(main: RenderTarget, target: Image, split: Boolean) = canvas.timed("lv/motion") {
        if (!reprojection.valid) {
            device.createCommandEncoder().clearColorTexture(target.texture, Vector4f(0f))
            return@timed
        }
        MemoryStack.stackPush().use { stack ->
            val constants = stack.calloc(80)
            reprojection.previous.get(0, constants)
            constants.putFloat(64, reprojection.infinity)
            canvas.fullscreen("motion", camera, layout, listOf(target.view)) {
                it.setUniform("source", main.depthTextureView!!, canvas.nearest)
                it.setUniform("terrain", terrainDepth!!.view, canvas.nearest)
                it.setUniform("before", (if (split) earlierDepth!! else black).view, canvas.nearest)
                it.setUniform("opaque", opaqueDepth!!.view, canvas.nearest)
                it.pushConstants(constants)
            }
        }
    }

    /** Overwrites the camera's motion where an object seen in both frames is in front. */
    private fun moveObjects(main: RenderTarget, target: Image) {
        if (!reprojection.valid) return
        val pairs = ObjectMotion.pairs() ?: return
        try {
            canvas.timed("lv/object motion") {
                val size = pairs.remaining().toLong()
                val buffer = vertices?.takeIf { it.size() >= size } ?: run {
                    vertices?.close()
                    vertices = null
                    device.createBuffer({ "Livermorium object motion" }, GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_DST,
                        maxOf(65536L, size + size / 2)).also { vertices = it }
                }
                val count = (size / VertexHistory.STRIDE).toInt() / 4 * 6
                device.createCommandEncoder().writeToBuffer(buffer.slice(0, size), pairs)
                val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
                val indices = shared.getBuffer(count)
                MemoryStack.stackPush().use { stack ->
                    val constants = stack.malloc(128)
                    // Both move by the offset of this frame. It cancels out in the motion and lands on the drawn pixels.
                    WorldEffects.jittered(reprojection.now).get(0, constants)
                    WorldEffects.jittered(reprojection.before).get(64, constants)
                    canvas.pass("object motion", layout, listOf(target.view)) { pass ->
                        pass.setPipeline(objects)
                        pass.setUniform("source", main.depthTextureView!!, canvas.nearest)
                        pass.pushConstants(constants)
                        pass.setVertexBuffer(0, buffer.slice(0, size))
                        pass.setIndexBuffer(indices, shared.type())
                        pass.drawIndexed(count, 1, 0, 0, 0)
                    }
                }
            }
        } finally { MemoryUtil.memFree(pairs) }
    }

    /** Eight pixels of motion reach full color. */
    fun show(main: RenderTarget) {
        image?.let { canvas.blit("motion view", view, main.colorTextureView!!, canvas.format, it.view, canvas.nearest, 1 / 16f, 1 / 16f, 0f, 0f) }
    }

    fun release() {
        image?.close()
        image = null
        terrainDepth?.close()
        terrainDepth = null
        earlierDepth?.close()
        earlierDepth = null
        opaqueDepth?.close()
        opaqueDepth = null
    }

    fun close() {
        release()
        vertices?.close()
        vertices = null
    }
}
