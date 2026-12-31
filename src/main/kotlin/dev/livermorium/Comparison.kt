package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import net.minecraft.client.Minecraft
import net.minecraft.world.phys.Vec3

/** The world with the effect on one half of the screen and without it on the other. */
internal class Comparison(private val canvas: Canvas) {
    private var image: Image? = null
    private var previousVanilla: Boolean? = null
    private var previousCamera: Vec3? = null

    // Each frame contributes its own half. Keep the other half from the previous frame on the GPU.
    fun draw(main: RenderTarget, vanilla: Boolean) {
        val w = main.width
        val h = main.height
        if (w < 2 || h < 1) return
        if (image?.width != w || image?.height != h) {
            release()
            image = Image(canvas.device, "lv-comparison", canvas.format, w, h)
        }
        val camera = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState.pos
        val saved = image!!.texture
        val color = main.colorTexture!!
        val encoder = canvas.device.createCommandEncoder()
        val half = w / 2
        val x = if (vanilla) 0 else half
        encoder.copyTextureToTexture(color, saved, 0, x, 0, x, 0, if (vanilla) half else w - half, h)
        if (previousVanilla == !vanilla && camera.distanceToSqr(previousCamera!!) < 1024.0) {
            val other = half - x
            encoder.copyTextureToTexture(saved, color, 0, other, 0, other, 0, if (vanilla) w - half else half, h)
        }
        previousCamera = camera
        previousVanilla = vanilla
    }

    fun forget() { previousVanilla = null }

    fun release() {
        image?.close()
        image = null
        previousVanilla = null
    }
}
