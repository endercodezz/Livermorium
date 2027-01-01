package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.textures.GpuTexture

/** Render thread only. Both textures are borrowed for recording commands in the callback.
 * The game owns the composite. RenderPearl retires the owned copy after pending GPU work.
 */
internal object WorldFrame {
    private var device: GpuDevice? = null
    private var image: Image? = null
    private var pending: ((GpuTexture, GpuTexture) -> Unit)? = null
    private var source: GpuTexture? = null

    /** Request one world/composite pair. A GUI-only frame drops the request. */
    fun request(consume: (world: GpuTexture, composite: GpuTexture) -> Unit) {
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
            old?.close()
            image = null
            image = Image(gpu, "lv-world-before-hud", color.format, w, h)
            device = gpu
        }
        gpu.createCommandEncoder().copyTextureToTexture(color, checkNotNull(image).texture, 0, 0, 0, 0, 0, w, h)
        source = color
    }

    fun afterHud() {
        val consume = pending
        val color = source
        pending = null
        source = null
        if (consume != null && color != null) consume(checkNotNull(image).texture, color)
        else if (image != null) close()
    }

    fun close() {
        pending = null
        source = null
        image?.close()
        image = null
        device = null
    }
}
