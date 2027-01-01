package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.pipeline.TextureTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.textures.GpuTexture
import org.joml.Vector4f

/** Render thread only. Textures are borrowed for recording commands in the callback.
 * The game owns the composite. RenderPearl retires owned targets after pending GPU work.
 */
internal object WorldFrame {
    private var device: GpuDevice? = null
    private var image: Image? = null
    private var pending: ((GpuTexture, GpuTexture, Hud?) -> Unit)? = null
    private var source: GpuTexture? = null
    private var transparent: TextureTarget? = null
    private var white: TextureTarget? = null
    private var blurred = false

    /** Per RGB channel, mix(transparent, white, world) also handles inverted crosshairs. */
    class Hud(val transparent: GpuTexture, val white: GpuTexture)

    /** Request one world/composite pair. A GUI-only frame drops the request. */
    fun request(consume: (world: GpuTexture, composite: GpuTexture, hud: Hud?) -> Unit) {
        check(pending == null)
        pending = consume
    }

    fun beforeHud(main: RenderTarget) {
        if (pending == null) return
        val color = main.colorTexture ?: return
        val w = main.width
        val h = main.height
        if (w <= 0 || h <= 0) return
        val gpu = RenderSystem.getDevice()
        val old = image
        if (device !== gpu || old == null || old.width != w || old.height != h || old.texture.format != color.format) {
            releaseHud()
            old?.close()
            image = null
            image = Image(gpu, "lv-world-before-hud", color.format, w, h)
            device = gpu
        }
        gpu.createCommandEncoder().copyTextureToTexture(color, checkNotNull(image).texture, 0, 0, 0, 0, 0, w, h)
        blurred = false
        try {
            if (transparent == null) transparent = TextureTarget("lv-hud", w, h, color.format, null)
            if (white == null) white = TextureTarget("lv-hud-white", w, h, color.format, null)
            val encoder = gpu.createCommandEncoder()
            encoder.clearColorTexture(transparent!!.colorTexture!!, Vector4f(0f))
            encoder.clearColorTexture(white!!.colorTexture!!, Vector4f(1f))
        } catch (e: Exception) {
            releaseHud()
            org.slf4j.LoggerFactory.getLogger("Livermorium").warn("HUD capture unavailable", e)
        }
        source = color
    }

    fun blur() {
        // A blurred menu samples neighbouring world pixels, not just the pixel under the GUI.
        blurred = true
    }

    fun replay(target: RenderTarget, draw: (RenderTarget) -> Unit) {
        if (source == null || blurred || target.colorTexture !== source) return
        transparent?.let(draw)
        white?.let(draw)
    }

    private fun releaseHud() {
        transparent?.destroyBuffers()
        transparent = null
        white?.destroyBuffers()
        white = null
    }

    fun afterHud() {
        val consume = pending
        val color = source
        pending = null
        source = null
        if (consume != null && color != null) {
            val hud = if (blurred || transparent == null) null else Hud(transparent!!.colorTexture!!, white!!.colorTexture!!)
            consume(checkNotNull(image).texture, color, hud)
        } else if (image != null) close()
    }

    fun close() {
        releaseHud()
        pending = null
        source = null
        image?.close()
        image = null
        device = null
    }
}
