package dev.livermorium

import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

internal class GraphicsSettings(private val parent: Screen) : Screen(ui("graphics")) {
    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        val x = width / 2 - 110
        val y = height / 2 - 64
        val quality = Preferences.read("@quality", "custom")
        val choices = listOf("custom", "performance", "balanced", "ultra")
        addRenderableWidget(Button.builder(ui("preset", ui(quality))) {
            Preferences.save("@quality", choices[(choices.indexOf(quality) + 1) % choices.size])
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y, 220, 20).build()).active = WorldEffects.selected != "Off"
        val limit = Preferences.read("@limit", "0")
        val limits = listOf("0", "60", "90", "120", "144")
        addRenderableWidget(Button.builder(ui("cap", if (limit == "0") ui("Off") else limit)) {
            Preferences.save("@limit", limits[(limits.indexOf(limit) + 1) % limits.size])
            rebuildWidgets()
        }.bounds(x, y + 24, 220, 20).build()).active = quality == "performance"
        addRenderableWidget(Button.builder(ui("split", Component.translatable(
            if (WorldEffects.split) "options.on" else "options.off"))) {
            WorldEffects.split = !WorldEffects.split
            rebuildWidgets()
        }.bounds(x, y + 48, 220, 20).build()).active = WorldEffects.selected != "Off" && !WorldEffects.paused
        val mode = Preferences.read("@fsr", "Off").takeIf { it in Fsr.modes } ?: "Off"
        val modes = Fsr.modes.keys.toList()
        addRenderableWidget(Button.builder(ui("fsr", ui(mode))) {
            Preferences.save("@fsr", modes[(modes.indexOf(mode) + 1) % modes.size])
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y + 72, 220, 20).build()).active = WorldEffects.selected != "Off" && !WorldEffects.split
        val sunlight = WorldEffects.selected == "Sunlight"
        val kinds = WorldEffects.rayModes
        val enabled = sunlight && kinds.size > 1
        val rays = WorldEffects.rays
        val label = when {
            !sunlight -> ui("rays_select")
            !enabled -> ui("rays_unavailable")
            else -> ui("rays", when (rays) {
                "hardware" -> ui("rays_hardware")
                "true" -> ui("rays_voxel")
                else -> ui("Off")
            })
        }
        addRenderableWidget(Button.builder(label) {
            Preferences.save("@rays", kinds[(kinds.indexOf(rays) + 1) % kinds.size])
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y + 96, 220, 20).build()).active = enabled
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(x, y + 132, 220, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        g.centeredText(font, title, width / 2, height / 2 - 98, -1)
        val time = Client.frameMs
        val text = if (time > 0) ui("interval", "%.2f".format(time)) else ui("no_samples")
        g.centeredText(font, text, width / 2, height / 2 - 80, 0xff77e8ce.toInt())
    }
}
