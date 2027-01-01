package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.network.chat.Component
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** An overlay with the load of the graphics card and the cost of the active effect. */
object GpuMonitor {
    var shown = false
        private set
    /** Percent, used and total bytes, degrees, milliwatts, megahertz. Empty without an NVIDIA driver. */
    @Volatile private var values = LongArray(0)
    private var polling: ScheduledFuture<*>? = null
    // The driver can take milliseconds to answer, so never ask on the render thread.
    private val poller by lazy {
        Executors.newSingleThreadScheduledExecutor { Thread(it, "Livermorium GPU monitor").apply { isDaemon = true } }
    }

    fun toggle() {
        shown = !shown
        polling?.cancel(false)
        polling = null
        if (!shown) return
        val name = RenderSystem.getDevice().deviceInfo.name()
        polling = poller.scheduleWithFixedDelay({ values = runCatching { Native.gpu(name) }.getOrDefault(LongArray(0)) },
            0, 500, TimeUnit.MILLISECONDS)
    }

    internal fun lines(): List<String> {
        val mc = Minecraft.getInstance()
        val v = values
        fun known(i: Int) = v.getOrNull(i)?.takeIf { it >= 0 }
        fun gigabytes(bytes: Long) = "%.1f".format(bytes / 1073741824.0)
        return buildList {
            add(RenderSystem.getDevice().deviceInfo.name())
            val load = known(0)
            add(if (load != null) ui("monitor.load", load).string else ui("monitor.estimate", mc.gpuUtilization.toInt()).string)
            known(1)?.let { add(ui("monitor.memory", gigabytes(it), gigabytes(v[2])).string) }
            listOfNotNull(known(3)?.let { "$it °C" }, known(4)?.let { "${it / 1000} W" }, known(5)?.let { "$it MHz" })
                .takeIf { it.isNotEmpty() }?.let { add(it.joinToString(" · ")) }
            add("${mc.fps} FPS · ${"%.1f".format(Client.frameMs)} ms")
            val dxgi = mc.windowSurface().isDXGI
            val path = if (dxgi) "DXGI" else "Vulkan"
            val reflex = when {
                !java.lang.Boolean.getBoolean("livermorium.reflex") -> ui("Off")
                dxgi -> ui("monitor.vulkan_only")
                Reflex.active -> Component.translatable("options.on")
                else -> ui("monitor.inactive")
            }
            add("$path · Reflex: ${reflex.string}")
            val w = WorldEffects.renderedWidth
            val h = WorldEffects.renderedHeight
            if (w > 0 && h > 0) {
                val output = mc.gameRenderer.mainRenderTarget()
                val size = if (w == output.width && h == output.height) "${w}×$h" else "${w}×$h → ${output.width}×${output.height}"
                add(ui("monitor.world", size).string)
            }
            if (WorldEffects.selected != "Off") {
                add(ui("monitor.effect", effectName(WorldEffects.selected), "%.2f".format(WorldEffects.gpuMs)).string)
                val rays = WorldEffects.passTimes().filter { it.first == "lv/rays" || it.first == "lv/reflections" }
                if (rays.isNotEmpty()) add(ui("monitor.rays", "%.2f".format(rays.sumOf { it.second.toDouble() }),
                    WorldEffects.raySections, WorldEffects.rayLamps).string)
            }
        }
    }

    fun draw(g: GuiGraphicsExtractor) {
        val mc = Minecraft.getInstance()
        if (!shown || mc.level == null || mc.gui.hud.debugOverlay.showDebugScreen()) return
        val lines = lines()
        val wide = maxOf(120, lines.maxOf(mc.font::width)).coerceAtMost((mc.window.guiScaledWidth - 20).coerceAtLeast(1))
        val x = mc.window.guiScaledWidth - wide - 10
        g.fill(x - 5, 4, x + wide + 5, 12 + lines.size * 10 + 5, 0xB0101418.toInt())
        lines.forEachIndexed { i, line ->
            g.text(mc.font, mc.font.plainSubstrByWidth(line, wide), x, 9 + i * 10, if (i == 0) 0xff77e8ce.toInt() else -1)
        }
        val load = values.firstOrNull()?.takeIf { it >= 0 }?.toInt() ?: mc.gpuUtilization.toInt()
        val y = 9 + lines.size * 10
        g.fill(x, y, x + wide, y + 3, 0xff30383c.toInt())
        g.fill(x, y, x + wide * load.coerceIn(0, 100) / 100, y + 3,
            (if (load >= 95) 0xffff6b5e else if (load >= 75) 0xffffc857 else 0xff77e8ce).toInt())
    }
}
