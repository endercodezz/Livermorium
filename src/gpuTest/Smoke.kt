package dev.livermorium

import com.mojang.blaze3d.pipeline.TextureTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import net.minecraft.client.Minecraft
import org.joml.Vector4f

object GpuSmoke {
    private var n = 0
    private var checks = 0
    private var texture: TextureTarget? = null
    private val filters = listOf("Identity", "Depth", "Monochrome", "Sunlight",
        "zip:" + java.nio.file.Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize())

    fun tick(mc: Minecraft) {
        if (java.lang.Boolean.getBoolean("lv.worldTest")) return WorldSmoke.tick(mc)
        ++n
        if (n < 30) return
        val index = (n-30)/60
        val step = (n-30)%60
        if (index >= filters.size) {
            texture?.destroyBuffers()
            texture = null
            check(checks == filters.size * 3) { "Missing GPU readbacks: $checks" }
            mc.stop()
            return
        }
        try {
            val d = RenderSystem.getDevice()
            val enc = d.createCommandEncoder()
            if (step == 0) {
                if (!Client.timing) Client.toggle()
                WorldEffects.choose(filters[index])
                if (texture == null) texture = TextureTarget("test", 32, 16, GpuFormat.RGBA8_UNORM, GpuFormat.D32_FLOAT)
            }
            val t = texture!!
            if (step == 26) t.resize(48, 32)
            if (step == 35) WorldEffects.reload()
            enc.clearColorAndDepthTextures(t.colorTexture!!, Vector4f(1f,0.25f,0f,0.5f), t.depthTexture!!, 0.0625)
            WorldEffects.render(t)
            if (step in listOf(23,32,52)) {
                val b = d.createBuffer({"test"}, GpuBuffer.USAGE_MAP_READ or GpuBuffer.USAGE_COPY_DST, t.width*t.height*4L)
                enc.copyTextureToBuffer(t.colorTexture!!, b, 0L, 0)
                val state = WorldEffects.status
                val ms = WorldEffects.gpuMs
                RenderSystem.queueFencedTask {
                    b.use {
                        it.map(true,false).use { view ->
                            val data = view.data()
                            val pixel = (0..3).map { k -> data.get(k).toInt() and 255 }
                            println("READBACK ${filters[index]} $step $state $pixel ms=$ms")
                            val expected = listOf(listOf(255,64,0), listOf(128,128,128), listOf(100,100,100),
                                // Identity inverse and overhead sun project the vertical plane edge-on.
                                // Bottom row is occluded: 0.94 * 0.68 times the original color.
                                listOf(163,41,0), listOf(204,48,16))[index]
                            check(state.startsWith("Active") && (expected + 128).zip(pixel).all { (a,b) -> kotlin.math.abs(a-b) <= 1 })
                            checks++
                        }
                    }
                }
            }
        } catch(e: Throwable) { mc.stop(); throw e }
    }
}
