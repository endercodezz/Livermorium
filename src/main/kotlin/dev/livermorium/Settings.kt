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
        val y = height / 2 - 15
        val effects = Preferences.builtIns + Preferences.packs()
        fun effect() = Component.literal(font.plainSubstrByWidth("Effect: " + Preferences.label(WorldEffects.selected), 208))
        addRenderableWidget(Button.builder(effect()) {
            WorldEffects.choose(effects[(effects.indexOf(WorldEffects.selected) + 1) % effects.size])
            Preferences.save("", "")
            it.message = effect()
        }.bounds(x, y - 24, 220, 20).build()).active = Client.isReady()
        addRenderableWidget(Button.builder(label()) {
            Client.toggle()
            it.message = label()
        }.bounds(x, y, 220, 20).build())
        addRenderableWidget(Button.builder(Component.literal("Test Vulkan")) { Client.probe() }
            .bounds(x, y + 24, 108, 20).build())
        addRenderableWidget(Button.builder(Component.literal("Scan ZIPs")) { Client.inspect() }
            .bounds(x + 112, y + 24, 108, 20).build())
        addRenderableWidget(Button.builder(Component.literal("Open shaderpacks")) { Client.openFolder() }
            .bounds(x, y + 48, 220, 20).build())
        addRenderableWidget(Button.builder(Component.literal("Options")) {
            minecraft.gui.setScreen(PackSettings(this))
        }.bounds(x, y + 100, 108, 20).build()).active = Client.isReady()
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(x + 112, y + 100, 108, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        val info = RenderSystem.getDevice().deviceInfo
        fun line(offset: Int, text: String, color: Int = -1) {
            g.centeredText(font, font.plainSubstrByWidth(text, width - 12), width / 2, height / 2 + offset, color)
        }
        line(-112, "LIVERMORIUM   /   0.2.0", 0xff77e8ce.toInt())
        line(-99, info.backendName() + "  /  " + info.name())
        line(-87, info.driverInfo())
        val rt = info.underlyingExtensions().contains("VK_KHR_ray_tracing_pipeline")
        line(-75, "Max texture ${info.limits().maxTextureSize()} | RT pipeline extension: $rt")
        line(-63, if (Client.timing) Client.stats else "Frame timing disabled")
        line(-51, if (Client.timing) "Effect GPU %.3f ms".format(WorldEffects.gpuMs) else "")
        line(58, if (WorldEffects.paused) "Paused, press F8 to resume" else WorldEffects.status)
        line(70, Client.result, 0xff77e8ce.toInt())
    }
}
