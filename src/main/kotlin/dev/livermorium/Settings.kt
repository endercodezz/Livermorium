package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

class Settings(private val parent: Screen?) : Screen(Component.literal("Livermorium")) {
    private fun label() = Component.literal("Frame timing: " + if (Client.timing) "ON" else "OFF")

    override fun onClose() {
        net.minecraft.client.Minecraft.getInstance().gui.setScreen(parent)
    }

    override fun init() {
        val x = width / 2 - 110
        val y = height / 2 + 4
        addRenderableWidget(Button.builder(label()) {
            Client.toggle()
            it.message = label()
        }.bounds(x, y, 220, 20).build())
        addRenderableWidget(Button.builder(Component.literal("Test Vulkan")) { Client.probe() }
            .bounds(x, y + 24, 108, 20).build())
        addRenderableWidget(Button.builder(Component.literal("Scan ZIPs")) { Client.inspect() }
            .bounds(x + 112, y + 24, 108, 20).build())
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(x, y + 64, 220, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        val info = RenderSystem.getDevice().deviceInfo
        fun line(offset: Int, text: String, color: Int = -1) {
            g.centeredText(font, font.plainSubstrByWidth(text, width - 12), width / 2, height / 2 + offset, color)
        }
        line(-82, "LIVERMORIUM   /   0.1.0-alpha.1", 0xff77e8ce.toInt())
        line(-63, info.backendName() + "  /  " + info.name())
        line(-49, info.driverInfo())
        val rt = info.underlyingExtensions().contains("VK_KHR_ray_tracing_pipeline")
        line(-35, "Max texture ${info.limits().maxTextureSize()} | RT pipeline extension: $rt")
        line(-17, if (Client.timing) Client.stats else "Frame timing disabled")
        line(53, Client.result, 0xff77e8ce.toInt())
    }
}
