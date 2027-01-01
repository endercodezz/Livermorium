package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanConst
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import dev.livermorium.mixin.DeviceAccess
import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader

/** An upscaler from a vendor's library cannot run any more. The effect goes on without it. */
internal class UpscalerFailure(reason: String) : IllegalStateException(reason)

/**
 * A vendor's upscaler with its own history, on the finished world and before the HUD. It replaces antialiasing and upscaling.
 * [name] labels its timings. Render thread only.
 */
internal abstract class UpscalerPass(protected val canvas: Canvas, private val name: String, private val motion: MotionImage,
    protected val state: FrameState) {
    protected val device = canvas.device
    private val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
    private lateinit var vectors: CompiledRenderPipeline
    private var moved: Image? = null
    private var output: PackImage? = null
    private var feature = 0L
    private var shape = LongArray(0)
    private var fresh = true
    private var last = 0L

    /** How many frames the camera takes to come back to the same offset. */
    abstract val phases: Int
    /** Starts the library on the device of the game, once. */
    protected abstract fun open()
    /** Follows [DynamicResolution] to another mode. Returns its texture detail bias. */
    abstract fun select(level: Int): Float
    /** The world's size for an output size. Even numbers only, or the output size itself. */
    abstract fun size(w: Int, h: Int): Pair<Int, Int>
    /** What a feature is made for. [linear] is 1 when the game keeps linear light, else 0. */
    protected abstract fun shape(w: Int, h: Int, outW: Int, outH: Int, linear: Long): LongArray
    /** Returns the id of a new feature. */
    protected abstract fun create(commands: Long, shape: LongArray): Long
    /** Records one frame. [images] and [values] are described at [Native.dlssRun]. */
    protected abstract fun run(feature: Long, commands: Long, images: LongArray, values: FloatArray)
    /** The GPU no longer uses [feature]. */
    protected abstract fun destroy(feature: Long)

    /** Returns the number of steps left. */
    fun build(): Int {
        if (::vectors.isInitialized) return 0
        open()
        vectors = canvas.own(canvas.utility("$name motion", VECTORS, GpuFormat.RG16_FLOAT))
        return 1
    }

    fun forget() { fresh = true }

    private fun prepare(input: RenderTarget, w: Int, h: Int) {
        // Above the 8-bit formats the game keeps linear light.
        val next = shape(input.width, input.height, w, h, if ("FLOAT" in canvas.format.name) 1L else 0L)
        if (feature != 0L && next.contentEquals(shape)) return
        release()
        moved = Image(device, "lv-$name-motion", GpuFormat.RG16_FLOAT, input.width, input.height)
        output = PackImage(device, "lv-$name", GpuFormat.RGBA16_FLOAT, w, h, 0, storage = true, clamp = true, blur = false)
        feature = create(Volumes.commands(device).address(), next)
        shape = next
    }

    /** Draws [input] at the size [w] by [h] into [target]. Returns false when this size is too small. */
    fun resolve(input: RenderTarget, target: GpuTextureView, w: Int, h: Int): Boolean {
        val source = motion.image ?: return false
        if (minOf(w, h, input.width, input.height) < SMALLEST || source.width != input.width || source.height != input.height) return false
        prepare(input, w, h)
        val moved = checkNotNull(moved)
        val output = checkNotNull(output)
        canvas.timed("lv/$name motion") {
            canvas.blit("$name motion", vectors, moved.view, GpuFormat.RG16_FLOAT, source.view, canvas.nearest, state.handDepth, 0f, 0f, 0f)
        }
        canvas.timed("lv/$name") {
            val now = System.nanoTime()
            val jitter = WorldEffects.jitterPixels(input.width, input.height)
            val images = listOf(input.colorTextureView!!, input.depthTextureView!!, moved.view, output.view).flatMap {
                val view = it as VulkanGpuTextureView
                listOf(view.vkImageView(), view.texture().vkImage(), VulkanConst.toVk(view.texture().format).toLong())
            }.toLongArray()
            run(feature, Volumes.commands(device).address(), images, floatArrayOf(jitter.first, jitter.second,
                ((now - last) / 1e6f).coerceIn(0.1f, 1000f), if (fresh || !motion.valid) 1f else 0f))
            last = now
            fresh = false
            canvas.show("$name output", target, output.view)
        }
        return true
    }

    fun release() {
        val old = feature
        feature = 0
        shape = LongArray(0)
        fresh = true
        // The last frames still use it.
        if (old != 0L) backend.createCommandEncoder().queueForDestroy { destroy(old) }
        moved?.close()
        moved = null
        output?.close()
        output = null
    }

    companion object {
        const val SMALLEST = 32
        /** Compiled on the worker thread that prepares the effect. */
        val VECTORS by lazy {
            compileShader("upscaler-motion.frag", shaderc_fragment_shader,
                checkNotNull(UpscalerPass::class.java.getResourceAsStream("upscaler-motion.frag")).bufferedReader().use { it.readText() })
        }
    }
}
