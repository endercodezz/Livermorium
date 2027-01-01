package dev.livermorium

import com.mojang.blaze3d.pipeline.TextureTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import net.minecraft.client.resources.language.ClientLanguage
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.gui.screens.PauseScreen
import org.joml.Vector4f

object GpuSmoke {
    private var n = 0
    private var checks = 0
    private var texture: TextureTarget? = null
    private val filters = listOf("Identity", "Depth", "Monochrome", "Sunlight",
        "zip:" + java.nio.file.Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize())

    fun verifyProbe() {
        val vk = (RenderSystem.getDevice() as dev.livermorium.mixin.DeviceAccess).livermoriumBackend()
            as com.mojang.renderpearl.backend.vulkan.VulkanDevice
        val rayState = RaySupport.check(vk)
        println("RAY STATE $rayState")
        check(rayState != RaySupport.State.UNKNOWN)
        if (RaySupport.disabled) check(rayState != RaySupport.State.ENABLED)
        else check(rayState != RaySupport.State.DISABLED)
        val probe = Client.probe()
        check("Module OK" in probe && !probe.startsWith("Error:")) { probe }
        check(("Ray Query " in probe) == (rayState == RaySupport.State.ENABLED)) { probe }
        val metrics = RaySupport.metrics
        if (rayState == RaySupport.State.ENABLED) {
            check(RaySupport.features.size == RaySupport.required.features().size && RaySupport.features.all { it.supported && it.enabled })
            checkNotNull(metrics)
            check(metrics.blasBytes > 0 && metrics.tlasBytes > 0 && metrics.scratchBytes > 0 && metrics.rays > 0)
            check((metrics.blasNs >= 0 && metrics.tlasNs >= 0) || (metrics.blasNs == -1L && metrics.tlasNs == -1L))
        } else check(metrics == null)
    }

    fun tick(mc: Minecraft) {
        if (System.getProperty("lv.worldTest") != null) return WorldSmoke.tick(mc)
        if (n == 0 && mc.gui.overlay() != null) return
        ++n
        if (n < 30) return
        if (n == 30) {
            verifyProbe()
            check(mc.options.keyMappings.count { it === Controls.settings } == 1)
            check(mc.options.keyMappings.count { it === Controls.toggle } == 1)
            check(ui("folder").string != "livermorium.folder")
            val english = ClientLanguage.loadFrom(mc.resourceManager, listOf("en_us"), false)
            check(english.getOrDefault("livermorium.folder") == "Open shaderpacks")
            val russian = ClientLanguage.loadFrom(mc.resourceManager, listOf("en_us", "ru_ru"), false)
            check(russian.getOrDefault("livermorium.folder") == "Папка шейдеров")
            check(russian.getOrDefault("livermorium.ray.time") == "Время GPU")
            check(Controls.settings.category.label().string == "Livermorium")
            for (parent in listOf(TitleScreen(), PauseScreen(true))) {
                val settings = Settings(parent)
                settings.init(320, 240)
                check(settings.children().size == 10)
                PassTiming(settings).init(320, 240)
                val diagnostics = RayDiagnostics(settings)
                diagnostics.init(320, 240)
                check(diagnostics.children().size == 2)
                val report = Compatibility(settings)
                report.init(320, 240)
                check(report.children().isNotEmpty())
            }
            mc.gui.setScreen(RayDiagnostics(Settings(mc.gui.screen())))
        }
        if (n == 40) {
            check(mc.gui.screen() is RayDiagnostics)
            val name = if (RaySupport.metrics != null) "ray-query" else "ray-fallback"
            val folder = java.nio.file.Files.createDirectories(java.nio.file.Path.of("../shots"))
            Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget()) { image ->
                image.use { it.writeToFile(folder.resolve("$name.png")) }
            }
        }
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
            WorldEffects.update(t)
            WorldEffects.opaque(t)
            WorldEffects.finish(t)
            if (step in listOf(23,32,52)) {
                val b = d.createBuffer({"test"}, GpuBuffer.USAGE_MAP_READ or GpuBuffer.USAGE_COPY_DST, t.width*t.height*4L)
                enc.copyTextureToBuffer(t.colorTexture!!, b, 0L, 0)
                val state = WorldEffects.status
                val ms = WorldEffects.gpuMs
                val passes = WorldEffects.passTimes()
                if (step == 52) {
                    check(passes.isNotEmpty() && passes.all { it.second > 0f }) { passes }
                    if (index == 3) check(passes.map { it.first }.filterNot { it.startsWith("lv/") } == listOf("shadow", "deferred"))
                }
                RenderSystem.queueFencedTask {
                    b.use {
                        it.map(true,false).use { view ->
                            val data = view.data()
                            val pixel = (0..3).map { k -> data.get(k).toInt() and 255 }
                            println("READBACK ${filters[index]} $step $state $pixel ms=$ms")
                            val expected = listOf(listOf(255,64,0), listOf(128,128,128), listOf(100,100,100),
                                // The plane faces the camera, edge-on to an overhead sun, so only ambient 0.6 is left.
                                listOf(153,38,0), listOf(204,48,16))[index]
                            check(state.startsWith("Active") && (expected + 128).zip(pixel).all { (a,b) -> kotlin.math.abs(a-b) <= 1 })
                            checks++
                        }
                    }
                }
            }
        } catch(e: Throwable) { mc.stop(); throw e }
    }
}
