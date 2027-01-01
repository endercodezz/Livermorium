package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal fun ui(key: String, vararg args: Any) = Component.translatable("livermorium.$key", *args)

internal fun effectName(source: String) =
    if (source in Preferences.builtIns) ui(source) else Component.literal(Preferences.label(source))

class Settings(private val parent: Screen?) : Screen(Component.literal("Livermorium")) {
    private fun label() = ui("timing", Component.translatable(if (Client.timing) "options.on" else "options.off"))

    override fun onClose() {
        net.minecraft.client.Minecraft.getInstance().gui.setScreen(parent)
    }

    override fun onFilesDrop(files: List<java.nio.file.Path>) = Client.install(files)

    override fun init() {
        val x = width / 2 - 110
        val y = height / 2 - 21
        fun effect() = Component.literal(font.plainSubstrByWidth(ui("effect", effectName(WorldEffects.selected)).string, 208))
        addRenderableWidget(Button.builder(effect()) {
            val effects = Preferences.effects
            WorldEffects.choose(effects[(effects.indexOf(WorldEffects.selected) + 1) % effects.size])
            Preferences.save("", "")
            it.message = effect()
        }.bounds(x, y - 24, 220, 20).build()).active = Client.isReady()
        val breakdown = addRenderableWidget(Button.builder(ui("breakdown")) {
            minecraft.gui.setScreen(PassTiming(this))
        }.bounds(x + 144, y, 76, 20).build())
        breakdown.active = Client.timing
        addRenderableWidget(Button.builder(label()) {
            Client.toggle()
            it.message = label()
            breakdown.active = Client.timing
        }.bounds(x, y, 140, 20).build())
        addRenderableWidget(Button.builder(ui("test")) {
            Client.probe()
            minecraft.gui.setScreen(RayDiagnostics(this))
        }
            .bounds(x, y + 24, 108, 20).build())
        addRenderableWidget(Button.builder(ui("scan")) { Client.inspect() }
            .bounds(x + 112, y + 24, 108, 20).build())
        addRenderableWidget(Button.builder(ui("folder")) { Client.openFolder() }
            .bounds(x, y + 48, 108, 20).build())
        addRenderableWidget(Button.builder(ui("compatibility")) {
            minecraft.gui.setScreen(Compatibility(this))
        }.bounds(x + 112, y + 48, 108, 20).build()).active = Client.isReady()
        addRenderableWidget(Button.builder(ui("graphics")) {
            minecraft.gui.setScreen(GraphicsSettings(this))
        }.bounds(x, y + 76, 220, 20).build()).active = Client.isReady()
        addRenderableWidget(Button.builder(ui("options")) {
            minecraft.gui.setScreen(PackSettings(this))
        }.bounds(x, y + 100, 108, 20).build()).active = Client.isReady()
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(x + 112, y + 100, 108, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        val info = RenderSystem.getDevice().deviceInfo
        fun line(offset: Int, text: String, color: Int = -1) {
            g.centeredText(font, font.plainSubstrByWidth(text, width - 12), width / 2, height / 2 - 6 + offset, color)
        }
        line(-112, "LIVERMORIUM   /   ${Client.version}", 0xff77e8ce.toInt())
        line(-99, info.backendName() + "  /  " + info.name() + "  /  " + info.driverInfo())
        val backend = (RenderSystem.getDevice() as? DeviceAccess)?.livermoriumBackend()
        val rt = (backend as? VulkanDevice)?.let(RaySupport::check) ?: RaySupport.State.UNKNOWN
        line(-75, ui("limits", info.limits().maxTextureSize(), ui("ray.$rt")).string)
        line(-63, if (Client.timing) Client.stats + " / " + ui("gpu", "%.3f".format(WorldEffects.gpuMs)).string else ui("disabled").string)
        line(-51, when {
            !WorldEffects.paused -> WorldEffects.displayStatus
            Controls.toggle.isUnbound -> ui("bind_toggle").string
            else -> ui("paused", Controls.toggle.translatedKeyMessage).string
        })
        line(108, ui("drop").string)
        if (Dlss.included) line(117, ui("dlss_credit").string, 0xffa0a0a0.toInt())
        line(-87, Client.result.string, 0xff77e8ce.toInt())
    }
}
