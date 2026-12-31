package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.CompareOp
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.DepthStencilState
import com.mojang.renderpearl.api.pipeline.RenderPassLayout
import com.mojang.renderpearl.api.textures.GpuTextureView
import org.joml.Vector4f
import org.lwjgl.system.MemoryStack

/** Only pixels that still hold the cleared depth. */
internal val BACKGROUND = DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)

/** The pack's color buffers and depth images at the size of the world, and their exchange with the game's target. */
internal class Targets(private val canvas: Canvas, private val source: Prepared) {
    private val device = canvas.device
    private val plan = source.plan
    private val mipmapped = plan.passes.flatMap { it.mipmaps }.toSet()
    private val writable = source.passes.flatMap { stage ->
        if (stage.plan.dispatch != null) stage.plan.targets else stage.plan.images.mapNotNull { colorStore(it.name) }
    }.toSet() + if (canvas.utilities.rays != null) setOf(6, 7, 8) else emptySet()
    private val buffers = HashMap<Int, ImagePair>()
    private val depths = HashMap<Int, Image>()
    /** Depth images programs read: opaque, final and without the hand. */
    private val depthInputs = buildSet {
        for (stage in source.stages) for (sampler in stage.plan.samplers) when (sampler.name) {
            "depthtex0" -> add(if (source.isLate(stage)) 1 else 0)
            "depthtex1" -> add(0)
            "depthtex2" -> add(2)
        }
    }
    /** The pack draws a part of the world itself. */
    private val replaces = source.terrain != null || source.skyTextured != null
    /** The main target as the game last saw it, before it draws translucent objects. */
    private var snapshot: Image? = null
    private lateinit var depthPipeline: CompiledRenderPipeline
    private lateinit var mergePipeline: CompiledRenderPipeline
    private lateinit var backdropPipeline: CompiledRenderPipeline
    var width = 0
        private set
    var height = 0
        private set

    fun build() {
        if (::depthPipeline.isInitialized) return
        val formats = source.formats
        // Integer images belong to compute programs alone and are never copied or drawn.
        canvas.buildCopies(formats.values.filterNot { it.integer }.toSet())
        if (source.skyTextured != null) backdropPipeline = canvas.own(canvas.utility("backdrop", canvas.utilities.copy,
            formats.getValue(0), depth = BACKGROUND))
        if (replaces) mergePipeline = canvas.own(canvas.utility("merge", canvas.utilities.merge, formats.getValue(0),
            samplers = listOf("source", "before", "after")))
        depthPipeline = canvas.own(canvas.utility("depth", canvas.utilities.depth, GpuFormat.R32_FLOAT))
    }

    fun front(index: Int) = buffers.getValue(index).front
    fun back(index: Int) = buffers.getValue(index).back
    fun flip(index: Int) = buffers.getValue(index).flip()
    fun depth(index: Int) = depths.getValue(index).view
    /** Attachments of a program that draws into the current images. */
    fun attachments(stage: Stage) = stage.plan.targets.map { front(it).levels[0] }

    fun resize(w: Int, h: Int) {
        release()
        depthInputs.forEach { depths[it] = Image(device, "lv-depth$it", GpuFormat.R32_FLOAT, w, h) }
        for (buffer in plan.buffers) {
            val width = buffer.width(w)
            val height = buffer.height(h)
            // The renderer does not round a level up to one pixel, so stop at the shorter side.
            val levels = 32 - Integer.numberOfLeadingZeros(minOf(width, height))
            fun allocate() = Image(device, "lv-colortex${buffer.index}", source.formats.getValue(buffer.index), width, height,
                if (buffer.index in mipmapped) levels else 1)
            buffers[buffer.index] = ImagePair.of { if (buffer.index in writable) Compute.writable { allocate() } else allocate() }
        }
        if (replaces) snapshot = Image(device, "lv-snapshot", canvas.format, w, h)
        width = w
        height = h
    }

    fun clear(all: Boolean) {
        val encoder = device.createCommandEncoder()
        for (plan in plan.buffers) if (all || plan.clear) {
            // OptiFine clears the second buffer to white and the others to black.
            val white = plan.index == 1 && !source.formats.getValue(1).integer
            val color = if (white) Vector4f(1f) else Vector4f(0f)
            encoder.clearColorTexture(front(plan.index).texture, color)
            encoder.clearColorTexture(back(plan.index).texture, color)
        }
    }

    /** Copy the game's depth in the form packs expect, when a program reads it. */
    fun copyDepth(main: RenderTarget, index: Int, name: String, terms: FloatArray) {
        if (index in depthInputs) canvas.timed(name) {
            canvas.blit("depth", depthPipeline, depth(index), GpuFormat.R32_FLOAT, main.depthTextureView!!, canvas.nearest,
                terms[0], terms[1], terms[2], terms[3])
        }
    }

    fun load(main: RenderTarget) =
        canvas.copy("load", front(0).levels[0], source.formats.getValue(0), main.colorTextureView!!, gain = plan.gain)

    fun store(main: RenderTarget) = canvas.show("store", main.colorTextureView!!, front(0).levels[0], 1 / plan.gain)

    /** Remember what the game sees before it draws over it. */
    fun capture(main: RenderTarget) = canvas.copy(main.colorTexture!!, snapshot!!.texture, width, height)

    /** Keep the pack's range where the game drew nothing since [capture]. */
    fun merge(main: RenderTarget) {
        MemoryStack.stackPush().use { stack ->
            val constants = stack.malloc(16).putFloat(plan.gain).putFloat(plan.gain).putFloat(plan.gain).putFloat(1f).flip()
            canvas.fullscreen("merge", mergePipeline, RenderPassLayout.simple("Livermorium merge", source.formats.getValue(0), 1),
                listOf(back(0).levels[0])) {
                it.setUniform("source", front(0).view, canvas.nearest)
                it.setUniform("before", snapshot!!.view, canvas.nearest)
                it.setUniform("after", main.colorTextureView!!, canvas.nearest)
                it.pushConstants(constants)
            }
        }
        flip(0)
    }

    /** Fill the first buffer with one color wherever nothing was drawn. */
    fun backdrop(main: RenderTarget, red: Float, green: Float, blue: Float, white: GpuTextureView) = canvas.timed("lv/backdrop") {
        val layout = RenderPassLayout.simple("Livermorium backdrop", source.formats.getValue(0), 1, GpuFormat.D32_FLOAT)
        MemoryStack.stackPush().use { stack ->
            val gain = plan.gain
            val color = stack.malloc(16).putFloat(red * gain).putFloat(green * gain).putFloat(blue * gain).putFloat(1f).flip()
            canvas.pass("backdrop", layout, listOf(front(0).levels[0]), main.depthTextureView!!) { pass ->
                pass.setPipeline(backdropPipeline)
                pass.setUniform("source", white, canvas.nearest)
                pass.pushConstants(color)
                pass.draw(3, 1, 0, 0)
            }
        }
    }

    /** A texture cannot be read while attached, so each level is drawn in the back image and copied over. */
    fun mipmaps(stage: Stage) = stage.plan.mipmaps.forEach { index ->
        val format = source.formats.getValue(index)
        val (front, back) = front(index) to back(index)
        for (i in 1 until front.levels.size) {
            canvas.copy("mip", back.levels[i], format, front.levels[i - 1], canvas.linear)
            device.createCommandEncoder().copyTextureToTexture(back.texture, front.texture, i, 0, 0, 0, 0,
                front.texture.getWidth(i), front.texture.getHeight(i))
        }
    }

    fun release() {
        snapshot?.close()
        snapshot = null
        depths.values.forEach { it.close() }
        depths.clear()
        buffers.values.forEach { it.close() }
        buffers.clear()
        width = 0
        height = 0
    }
}
