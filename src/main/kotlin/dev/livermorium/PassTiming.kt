package dev.livermorium

import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component

class PassTiming(private val parent: Screen) : Screen(ui("pass_time")) {
    private var page = 0
    private var pages = 1
    private val rows = 10

    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        val y = height / 2 + 68
        if (pages > 1) {
            addRenderableWidget(Button.builder(ui("page", page + 1, pages)) {
                page = (page + 1) % pages
                rebuildWidgets()
            }.bounds(width / 2 - 110, y, 220, 20).build())
        }
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(width / 2 - 110, y + 24, 220, 20).build())
    }

    override fun tick() {
        super.tick()
        val count = maxOf(1, (WorldEffects.passTimes().size + rows - 1) / rows)
        if (pages != count) {
            pages = count
            page = 0
            rebuildWidgets()
        }
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        val x = width / 2
        val y = height / 2
        g.centeredText(font, title, x, y - 104, 0xff77e8ce.toInt())
        val times = WorldEffects.passTimes()
        if (times.isEmpty()) {
            g.centeredText(font, ui("no_samples"), x, y - 64, -1)
            return
        }
        g.centeredText(font, ui("gpu", "%.3f".format(WorldEffects.gpuMs)), x, y - 88, -1)
        times.drop(page * rows).take(rows).forEachIndexed { i, (name, ms) ->
            val top = y - 64 + i * 13
            val value = "%.3f".format(ms)
            g.text(font, font.plainSubstrByWidth(name, 208 - font.width(value)), x - 110, top, -1)
            g.text(font, value, x + 110 - font.width(value), top, -1)
        }
    }
}
