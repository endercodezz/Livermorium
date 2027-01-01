package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.BlendFactor
import com.mojang.renderpearl.api.pipeline.BlendFunction
import com.mojang.renderpearl.api.pipeline.ColorTargetState
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPassLayout
import org.lwjgl.system.MemoryStack

private val PASSES = listOf("lv/taa", "lv/upscale", "lv/sharpen", "lv/smaa edges", "lv/smaa weights", "lv/smaa blend", "lv/dlss motion", "lv/dlss",
    "lv/fsr3 motion", "lv/fsr3")

/** Antialiasing, upscaling and sharpening of the finished world, before the HUD. */
internal class PostProcess(private val canvas: Canvas, private val motion: MotionImage?, private val state: FrameState) {
    private val device = canvas.device
    private val format = canvas.format
    private val fsr = canvas.utilities.fsr
    private val smaa = canvas.utilities.smaa
    private val taa = canvas.utilities.taa
    private val dlss = canvas.utilities.dlss?.let { DlssPass(canvas, it, checkNotNull(motion), state) }
    private val upscaler = dlss ?: canvas.utilities.fsr3?.let { Fsr3Pass(canvas, it, checkNotNull(motion), state) }
    private lateinit var easu: CompiledRenderPipeline
    private lateinit var rcas: CompiledRenderPipeline
    private lateinit var taaPipeline: CompiledRenderPipeline
    private lateinit var edgePipeline: CompiledRenderPipeline
    private lateinit var weightPipeline: CompiledRenderPipeline
    private lateinit var blendPipeline: CompiledRenderPipeline
    private lateinit var area: Image
    private lateinit var search: Image
    private var edges: Image? = null
    private var weights: Image? = null
    private var result: Image? = null
    /** The antialiased image of the last frame and the one being written. */
    private var history: ImagePair? = null
    private var historyValid = false

    private val ratio get() = fsr?.ratio ?: 1.0
    private val native get() = ratio == 1.0
    val active get() = fsr != null || smaa != null || taa != null || upscaler != null
    val temporal get() = taa != null || upscaler != null
    /** How many frames the camera takes to come back to the same offset. */
    val phases get() = upscaler?.phases ?: Jitter.LENGTH

    /** The size of the world for an output of [w] by [h]. Even numbers only, or the output size itself. */
    fun size(w: Int, h: Int, level: Int?): Pair<Int, Int> {
        if (upscaler != null) {
            if (level != null && dlss != null) {
                val mode = DynamicResolution.modes[level]
                dlss.select(mode)
                canvas.lodBias = mode.lodBias
            }
            return upscaler.size(w, h)
        }
        val scale = if (level == null) ratio else DynamicResolution.ratios[level]
        if (scale == 1.0) return w to h
        if (level != null) canvas.lodBias = Fsr.bias(scale)
        // With an odd width the seam of the game's sky disc can fall on the middle column.
        return ((w / scale).toInt() and 1.inv()) to ((h / scale).toInt() and 1.inv())
    }

    /** Compile one pipeline per call. Returns the number left. */
    fun build(): Int {
        upscaler?.build()?.let { if (it > 0) return it }
        if (taa != null && !::taaPipeline.isInitialized) {
            taaPipeline = canvas.own(canvas.utility("taa", taa.resolve, GpuFormat.RGBA16_FLOAT, samplers = listOf("source", "motion", "history")))
            return 3
        }
        if (smaa != null) {
            if (!::edgePipeline.isInitialized) {
                edgePipeline = canvas.own(canvas.utility("edges", smaa.edges, GpuFormat.RG8_UNORM))
                return 3
            }
            if (!::weightPipeline.isInitialized) {
                area = canvas.own(Image(device, "lv-area", GpuFormat.RG8_UNORM, 160, 560))
                search = canvas.own(Image(device, "lv-search", GpuFormat.R8_UNORM, 64, 16))
                canvas.upload(area, smaa.area)
                canvas.upload(search, smaa.search)
                weightPipeline = canvas.own(canvas.utility("weights", smaa.weights, GpuFormat.RGBA8_UNORM,
                    samplers = listOf("source", "area", "search")))
                return 2
            }
            if (!::blendPipeline.isInitialized) {
                blendPipeline = canvas.own(canvas.utility("blend", smaa.blend, format, samplers = listOf("source", "weights")))
                return 1
            }
        }
        if (fsr != null) {
            if (fsr.ratio > 1.0 && !::easu.isInitialized) {
                easu = canvas.own(canvas.utility("EASU", fsr.easu, format))
                return 2
            }
            if (fsr.strength > 0 && !::rcas.isInitialized) {
                rcas = canvas.own(canvas.utility("RCAS", fsr.rcas, format))
                return 1
            }
        }
        return 0
    }

    private fun smooth(main: RenderTarget, result: Image, copyBack: Boolean) {
        val w = main.width
        val h = main.height
        val edge = checkNotNull(edges)
        val weight = checkNotNull(weights)
        val color = main.colorTextureView!!
        MemoryStack.stackPush().use { stack ->
            val metrics = stack.malloc(16).putFloat(1f / w).putFloat(1f / h).putFloat(w.toFloat()).putFloat(h.toFloat()).flip()
            canvas.timed("lv/smaa edges") {
                canvas.fullscreen("edges", edgePipeline, RenderPassLayout.simple("edges", GpuFormat.RG8_UNORM, 1), listOf(edge.view)) {
                    it.setUniform("source", color, canvas.linear)
                    it.pushConstants(metrics.rewind())
                }
            }
            canvas.timed("lv/smaa weights") {
                canvas.fullscreen("weights", weightPipeline, RenderPassLayout.simple("weights", GpuFormat.RGBA8_UNORM, 1), listOf(weight.view)) {
                    it.setUniform("source", edge.view, canvas.linear)
                    it.setUniform("area", area.view, canvas.linear)
                    it.setUniform("search", search.view, canvas.linear)
                    it.pushConstants(metrics.rewind())
                }
            }
            canvas.timed("lv/smaa blend") {
                canvas.fullscreen("blend", blendPipeline, RenderPassLayout.simple("blend", format, 1), listOf(result.view)) {
                    it.setUniform("source", color, canvas.linear)
                    it.setUniform("weights", weight.view, canvas.linear)
                    it.pushConstants(metrics.rewind())
                }
                if (copyBack) canvas.copy(result.texture, main.colorTexture!!, w, h)
            }
        }
    }

    /** Replaces the jittered world in [main] with its average over time. */
    private fun accumulate(main: RenderTarget, taaPipeline: CompiledRenderPipeline) {
        val vectors = motion?.image ?: return
        val w = main.width
        val h = main.height
        if (vectors.width != w || vectors.height != h) return
        val images = history?.takeIf { it.front.width == w && it.front.height == h } ?: run {
            releaseHistory()
            ImagePair.of { Image(device, "lv-history", GpuFormat.RGBA16_FLOAT, w, h) }.also { history = it }
        }
        canvas.timed("lv/taa") {
            MemoryStack.stackPush().use { stack ->
                val usable = historyValid && motion.valid
                val constants = stack.malloc(16).putFloat(if (usable) 1f else 0f).putFloat(state.handDepth).putFloat(0f).putFloat(0f).flip()
                canvas.fullscreen("taa", taaPipeline, RenderPassLayout.simple("Livermorium taa", GpuFormat.RGBA16_FLOAT, 1),
                    listOf(images.back.view)) {
                    it.setUniform("source", main.colorTextureView!!, canvas.nearest)
                    it.setUniform("motion", vectors.view, canvas.nearest)
                    // The first frame has nothing to read, but the shader still names the image.
                    it.setUniform("history", (if (usable) images.front else vectors).view, canvas.linear)
                    it.pushConstants(constants)
                }
            }
            images.flip()
            canvas.show("taa output", main.colorTextureView!!, images.front.view)
        }
        historyValid = true
    }

    fun resolve(input: RenderTarget, output: RenderTarget) {
        val w = output.width
        val h = output.height
        val sharpen = fsr?.takeIf { it.strength > 0 }
        if ((smaa != null || sharpen != null) && (result?.width != w || result?.height != h)) {
            releaseImages()
            result = Image(device, "lv-post", format, w, h)
            if (smaa != null) {
                edges = Image(device, "lv-edges", GpuFormat.RG8_UNORM, w, h)
                weights = Image(device, "lv-weights", GpuFormat.RGBA8_UNORM, w, h)
            }
        }
        if (taa != null) accumulate(input, taaPipeline)
        if (smaa != null) smooth(input, checkNotNull(result), sharpen == null)
        if (upscaler != null) {
            val target = result?.view ?: output.colorTextureView!!
            if (!upscaler.resolve(input, target, w, h) && input !== output) canvas.show("small world", target, input.colorTextureView!!)
        } else if (!native) canvas.timed("lv/upscale") {
            canvas.blit("EASU", easu, result?.view ?: output.colorTextureView!!, format, input.colorTextureView!!, canvas.nearest,
                input.width.toFloat(), input.height.toFloat(), w.toFloat(), h.toFloat())
        }
        if (sharpen != null) canvas.timed("lv/sharpen") {
            val source = checkNotNull(result)
            // At native size the world is already in the destination. Never sample the active attachment.
            if (native && smaa == null && upscaler == null) canvas.copy(input.colorTexture!!, source.texture, w, h)
            canvas.blit("RCAS", rcas, output.colorTextureView!!, format, source.view, canvas.nearest, sharpen.stops, 0f, 0f, 0f)
        }
    }

    /** The world bypasses these passes for this frame. */
    fun skip() {
        forget()
        canvas.skip(PASSES)
    }

    fun forget() {
        historyValid = false
        upscaler?.forget()
    }

    private fun releaseHistory() {
        history?.close()
        history = null
        historyValid = false
    }

    private fun releaseImages() {
        edges?.close()
        edges = null
        weights?.close()
        weights = null
        result?.close()
        result = null
    }

    fun release() {
        releaseHistory()
        releaseImages()
        upscaler?.release()
    }
}

/** XeGTAO over the opaque world. Only Identity and Sunlight use it. The game draws translucent surfaces afterwards. */
internal class Occlusion(private val canvas: Canvas, private val shaders: XeGtao, private val state: FrameState) {
    private lateinit var horizon: CompiledRenderPipeline
    private lateinit var filter: CompiledRenderPipeline
    private var image: Image? = null

    /** Compile one pipeline per call. Returns the number left. */
    fun build(): Int {
        if (!::horizon.isInitialized) {
            horizon = canvas.own(canvas.utility("horizon", shaders.horizon, GpuFormat.RG8_UNORM))
            return 2
        }
        if (!::filter.isInitialized) {
            val multiply = BlendFunction(BlendFactor.ZERO, BlendFactor.SRC_COLOR, BlendFactor.ZERO, BlendFactor.ONE)
            filter = canvas.own(canvas.utility("occlusion", shaders.filter, canvas.format, ColorTargetState.WRITE_COLOR, blend = multiply))
            return 1
        }
        return 0
    }

    fun resize(width: Int, height: Int) {
        release()
        image = Image(canvas.device, "lv-gtao", GpuFormat.RG8_UNORM, width, height)
    }

    fun draw(main: RenderTarget) {
        val image = image ?: return
        canvas.timed("lv/gtao horizon") {
            canvas.blit("horizon", horizon, image.view, GpuFormat.RG8_UNORM, main.depthTextureView!!, canvas.nearest,
                state.depth[0], state.depth[1], state.tanHalfFov[0], state.tanHalfFov[1])
        }
        canvas.timed("lv/gtao filter") {
            canvas.blit("occlusion", filter, main.colorTextureView!!, canvas.format, image.view, canvas.nearest, 0f, 0f, 0f, 0f)
        }
    }

    fun release() {
        image?.close()
        image = null
    }
}
