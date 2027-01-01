package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractSliderButton
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.Tooltip
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import kotlin.math.roundToInt

internal class GraphicsSettings(private val parent: Screen) : Screen(ui("graphics")) {
    private val pending = mutableMapOf<Boolean, Int>()

    override fun removed() {
        super.removed()
        if (pending.isEmpty()) return
        pending.forEach { (upscale, strength) -> Preferences.save(Fsr.key(upscale), strength.toString()) }
        pending.clear()
        WorldEffects.reload()
    }

    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        val x = width / 2 - 110
        val y = height / 2 - 80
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
        }.bounds(x, y + 22, 108, 20).build()).active = quality == "performance"
        addRenderableWidget(Button.builder(ui("split", Component.translatable(
            if (WorldEffects.split) "options.on" else "options.off"))) {
            WorldEffects.split = !WorldEffects.split
            rebuildWidgets()
        }.bounds(x, y + 44, 220, 20).build()).active = WorldEffects.selected != "Off" && !WorldEffects.paused
        val device = RenderSystem.getDevice()
        val dlss = if (WorldEffects.supportsDlss && Dlss.available(device)) DlssMode.entries.map { it.key } else emptyList()
        val fsr3 = if (WorldEffects.selected != "Off" && Fsr3.available(device)) Fsr3Mode.entries.map { it.key } else emptyList()
        val modes = listOf("Off") + dlss + fsr3 + (Fsr.modes.keys - "Off")
        val mode = Preferences.read("@fsr", "Off").takeIf { it in modes } ?: "Off"
        addRenderableWidget(Button.builder(ui("upscaling", ui(if (mode in Fsr.modes && mode != "Off") "fsr_$mode" else mode))) {
            Preferences.save("@fsr", modes[(modes.indexOf(mode) + 1) % modes.size])
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y + 66, 220, 20).tooltip(when {
            mode in fsr3 && WorldEffects.selected.startsWith("zip:") ->
                Tooltip.create(ui("fsr3_pack").append("\n").append(ui("fsr3_note")))
            mode in fsr3 -> Tooltip.create(ui("fsr3_note"))
            dlss.isNotEmpty() && WorldEffects.selected.startsWith("zip:") ->
                Tooltip.create(ui("dlss_pack").append("\n").append(ui("dlss_credit")))
            dlss.isNotEmpty() -> Tooltip.create(ui("dlss_credit"))
            WorldEffects.selected == "Off" -> null
            else -> Tooltip.create(ui("dlss_problem", Dlss.problem.orEmpty()))
        }).build()).active = WorldEffects.selected != "Off" && !WorldEffects.split
        val upscale = mode in Fsr.modes && mode != "Off"
        val adjustable = (upscale || mode in dlss && mode != "dlaa" || mode in fsr3 && mode != "fsr3_native") && WorldEffects.selected != "Off" && !WorldEffects.split
        val target = if (adjustable) DynamicResolution.target() else 0
        addRenderableWidget(Button.builder(ui("target_fps", if (target == 0) ui("Off") else target)) {
            val targets = DynamicResolution.targets
            Preferences.save("@targetFps", targets[(targets.indexOf(target) + 1) % targets.size].toString())
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x + 112, y + 22, 108, 20).tooltip(Tooltip.create(ui("dynamic_resolution"))).build()).active = adjustable
        val strength = pending[upscale] ?: Fsr.strength(upscale)
        addRenderableWidget(object : AbstractSliderButton(x, y + 88, 220, 20,
            ui("sharpness", strength), strength / 100.0) {
            override fun updateMessage() { message = ui("sharpness", (value * 100).roundToInt()) }
            override fun applyValue() { pending[upscale] = (value * 100).roundToInt() }
        }).active = WorldEffects.selected != "Off" && !WorldEffects.split
        // SMAA needs the native resolution. TAA also runs before FSR 1. DLSS and FSR 3.1 do this work themselves.
        val smoothings = if (mode in dlss || mode in fsr3) listOf("Off") else listOfNotNull("Off", "smaa".takeIf { !upscale }, "taa".takeIf { WorldEffects.supportsTaa })
        val smoothing = when {
            "taa" in smoothings && Preferences.read("@taa", "false") == "true" -> "taa"
            "smaa" in smoothings && Preferences.read("@smaa", "false") == "true" -> "smaa"
            else -> "Off"
        }
        val aa = if (mode in dlss) ui("antialiasing_dlss") else if (mode in fsr3) ui("antialiasing_fsr3") else if (smoothings.size == 1) ui("antialiasing_native") else ui("antialiasing", ui(smoothing))
        addRenderableWidget(Button.builder(aa) {
            val next = smoothings[(smoothings.indexOf(smoothing) + 1) % smoothings.size]
            if (!upscale) Preferences.save("@smaa", (next == "smaa").toString())
            Preferences.save("@taa", (next == "taa").toString())
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y + 110, 220, 20).build()).active = smoothings.size > 1 && WorldEffects.selected != "Off" && !WorldEffects.split
        val enabledAo = WorldEffects.supportsGtao && Preferences.read("@gtao", "false") == "true"
        addRenderableWidget(Button.builder(ui("gtao", Component.translatable(if (enabledAo) "options.on" else "options.off"))) {
            Preferences.save("@gtao", (!enabledAo).toString())
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y + 132, 108, 20).tooltip(if (WorldEffects.supportsGtao) null else Tooltip.create(ui("gtao_select")))
            .build()).active = WorldEffects.supportsGtao
        val dxgi = minecraft.windowSurface().isDXGI
        val latency = !dxgi && Reflex.available(device)
        val reflex = if (latency) Reflex.mode else ReflexMode.OFF
        addRenderableWidget(Button.builder(ui("reflex", ui("reflex_${reflex.key}"))) {
            Reflex.choose(ReflexMode.entries[(reflex.ordinal + 1) % ReflexMode.entries.size])
            rebuildWidgets()
        }.bounds(x + 112, y + 132, 108, 20).tooltip(Tooltip.create(ui(
            if (latency) "reflex_note" else if (dxgi) "reflex_dxgi" else "reflex_problem"))).build()).active = latency
        val sunlight = WorldEffects.selected == "Sunlight"
        val kinds = WorldEffects.rayModes
        val enabled = sunlight && kinds.size > 1
        val rays = WorldEffects.rays
        val label = when {
            !sunlight -> ui("rays_select")
            !enabled -> ui("rays_unavailable")
            else -> ui("rays", when (rays) {
                "true" -> ui("rays_voxel")
                else -> ui("Off")
            })
        }
        addRenderableWidget(Button.builder(label) {
            Preferences.save("@rays", kinds[(kinds.indexOf(rays) + 1) % kinds.size])
            WorldEffects.reload()
            rebuildWidgets()
        }.bounds(x, y + 154, 220, 20).build()).active = enabled
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(x, y + 176, 220, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        g.centeredText(font, title, width / 2, height / 2 - 108, -1)
        val time = Client.frameMs
        val text = if (time > 0) ui("interval", "%.2f".format(time)) else ui("no_samples")
        g.centeredText(font, text, width / 2, height / 2 - 94, 0xff77e8ce.toInt())
    }
}
