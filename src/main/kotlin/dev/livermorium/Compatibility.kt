package dev.livermorium

import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import net.minecraft.util.FormattedCharSequence

class Compatibility(private val parent: Screen) : Screen(ui("compatibility")) {
    private var page = 0
    private var lines = emptyList<FormattedCharSequence>()
    private var previous = ""

    private fun report(): List<Component> = when {
        WorldEffects.failure != null -> listOf(ui("failed"), Component.literal(WorldEffects.failure.orEmpty()))
        !WorldEffects.loaded -> listOf(Component.literal(WorldEffects.displayStatus))
        WorldEffects.notes.isEmpty() -> listOf(ui("clear"))
        else -> listOf(ui("missing")) + WorldEffects.notes.take(256).map {
            val detail = when (it) {
                "shadows with this terrain renderer" -> ui("shadows")
                "pack terrain with this terrain renderer" -> ui("terrain")
                else -> Component.literal(it.take(1024))
            }
            Component.literal("• ").append(detail)
        }
    }

    override fun tick() {
        super.tick()
        // A pack can finish loading while this screen is open.
        if (WorldEffects.status != previous) {
            page = 0
            rebuildWidgets()
        }
    }

    override fun onClose() = minecraft.gui.setScreen(parent)

    override fun init() {
        previous = WorldEffects.status
        val pages = report().flatMap { font.split(it, width - 32) }.chunked(10)
        page = page.coerceAtMost(pages.lastIndex)
        lines = pages[page]
        val y = height / 2 + 68
        if (pages.size > 1) {
            addRenderableWidget(Button.builder(ui("page", page + 1, pages.size)) {
                page = (page + 1) % pages.size
                rebuildWidgets()
            }.bounds(width / 2 - 110, y, 220, 20).build())
        }
        addRenderableWidget(Button.builder(Component.translatable("gui.done")) { onClose() }
            .bounds(width / 2 - 110, y + 24, 220, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        val x = width / 2
        val y = height / 2
        g.centeredText(font, title, x, y - 104, 0xff77e8ce.toInt())
        g.centeredText(font, font.plainSubstrByWidth(effectName(WorldEffects.selected).string, width - 16), x, y - 88, -1)
        lines.forEachIndexed { i, line -> g.centeredText(font, line, x, y - 64 + i * 13, -1) }
    }
}
