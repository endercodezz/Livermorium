package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal class RayDiagnostics(private val parent: Screen) : Screen(ui("ray.title")) {
    private val accent = 0xff77e8ce.toInt()
    private val muted = 0xffbbc7d5.toInt()

    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        val y = height / 2 + 90
        addRenderableWidget(Button.builder(ui("ray.repeat")) { Client.probe() }
            .bounds(width / 2 - 110, y, 108, 20).build()).active = Client.isReady()
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(width / 2 + 2, y, 108, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        val device = RenderSystem.getDevice()
        val backend = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice
        val state = backend?.let(RaySupport::check) ?: RaySupport.State.UNKNOWN
        val stats = RaySupport.metrics.takeIf { state == RaySupport.State.ENABLED }
        val x = width / 2
        val y = height / 2
        val half = minOf(x - 12, 182)
        fun center(dy: Int, value: String, color: Int = -1) {
            g.centeredText(font, font.plainSubstrByWidth(value, width - 12), x, y + dy, color)
        }
        fun row(dy: Int, name: String, middle: String, right: String, color: Int = -1) {
            g.text(font, name, x - half, y + dy, color)
            g.centeredText(font, middle, x + 16, y + dy, color)
            g.text(font, right, x + half - font.width(right), y + dy, color)
        }
        fun yes(value: Boolean) = Component.translatable(if (value) "gui.yes" else "gui.no").string
        fun bytes(value: Long) = ui("ray.bytes", value).string
        fun duration(ns: Long) = if (ns < 0) "—" else ui("ray.duration", "%.3f".format(ns / 1000.0)).string

        center(-111, title.string, accent)
        center(-97, device.deviceInfo.name())
        center(-85, device.deviceInfo.driverInfo(), muted)
        row(-68, ui("ray.feature").string, ui("ray.support").string, ui("ray.active").string, accent)
        if (state != RaySupport.State.UNKNOWN) {
            RaySupport.features.forEachIndexed { i, f ->
                row(-55 + i * 12, f.name, yes(f.supported), yes(f.enabled))
            }
        }
        if (stats == null) {
            center(-5, when {
                !Client.isReady() -> ui("native")
                RaySupport.disabled -> ui("ray.optOut")
                state == RaySupport.State.ENABLED -> ui("ray.failed")
                else -> ui("ray.unavailable", ui("ray.$state"))
            }.string)
            center(12, Client.result.string, muted)
            return
        }
        row(-13, ui("ray.scene").string, ui("ray.memory").string, ui("ray.time").string, accent)
        row(1, "BLAS × 2", bytes(stats.blasBytes), duration(stats.blasNs))
        row(14, "TLAS × 1", bytes(stats.tlasBytes), duration(stats.tlasNs))
        row(27, ui("ray.temp").string, bytes(stats.scratchBytes), "—")
        row(40, ui("ray.total").string, bytes(stats.blasBytes + stats.tlasBytes + stats.scratchBytes), "—", muted)
        center(58, ui("ray.hits", stats.rays).string, accent)
        if (stats.blasNs < 0) center(72, ui("ray.noTime").string, muted)
    }
}
