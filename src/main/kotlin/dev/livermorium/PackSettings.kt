package dev.livermorium

import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.CompletableFuture

object Preferences {
    private val file = FabricLoader.getInstance().configDir.resolve("livermorium-effects.properties")
    private val values = Properties()
    /** The full ray-traced renderer. Listed only where the GPU can run it. */
    const val RTX = "RTX"
    /** The reference shader pack. It needs no ray tracing. */
    const val PACK = "Livermorium"
    private val simple = listOf("Off", PACK, "Sunlight", "Identity", "Depth", "Monochrome")
    val builtIns = simple + RTX
    val effects get() = (if (WorldEffects.canTraceHardware) builtIns else simple) + packs()

    val folder = FabricLoader.getInstance().gameDir.resolve("shaderpacks")

    fun packs(): List<String> = runCatching {
        Files.list(folder).use { paths ->
            paths.filter { it.fileName.toString().endsWith(".zip", true) && Files.isRegularFile(it)
                && !it.fileName.toString().any(Char::isISOControl) }
                .limit(32).sorted().map { "zip:" + it.toAbsolutePath() }.toList()
        }
    }.getOrDefault(emptyList())

    fun label(source: String) = if (source.startsWith("zip:")) Path.of(source.drop(4)).fileName.toString() else source

    fun restore() {
        if (!Files.isRegularFile(file)) return
        runCatching {
            Files.newBufferedReader(file).use { values.load(it) }
            val name = values.getProperty("effect")
            val selected = builtIns.find { it == name } ?: packs().find { label(it) == name } ?: "Off"
            WorldEffects.choose(selected)
        }.onFailure { LoggerFactory.getLogger("Livermorium").warn("Ignoring invalid settings", it) }
    }

    private fun key(name: String) = label(WorldEffects.selected) + "/" + name
    fun read(name: String, default: String): String = values.getProperty(key(name), default)
    fun save(name: String, value: String) {
        values.setProperty("effect", label(WorldEffects.selected))
        if (name.isNotEmpty()) values.setProperty(key(name), value)
        store()
    }

    /** Settings that do not depend on the selected effect. */
    fun readGlobal(name: String, default: String): String = values.getProperty("global/$name", default)
    fun saveGlobal(name: String, value: String) {
        values.setProperty("global/$name", value)
        store()
    }

    private fun store() {
        runCatching {
            Files.createDirectories(file.parent)
            Files.newBufferedWriter(file).use { values.store(it, "Livermorium effects") }
        }.onFailure { LoggerFactory.getLogger("Livermorium").warn("Cannot save settings", it) }
    }

    fun request(source: String, dimension: String): String {
        val prefix = label(source) + "/"
        return source + "\u001f" + dimension + values.stringPropertyNames().filter { it.startsWith(prefix) }
            .joinToString("") { "\u001f" + it.removePrefix(prefix) + "=" + values.getProperty(it) }
    }
}

class PackSettings(private val parent: Screen) : Screen(ui("title")) {
    private val source = WorldEffects.selected
    private var page = 0
    private var options = emptyList<List<String>>()
    private val screens = mutableMapOf<String, List<String>>()
    private val history = mutableListOf<Pair<String, Int>>()
    private var screen = ""
    private var message = ui("reading").string
    private var load: CompletableFuture<String>? = CompletableFuture.supplyAsync {
        if (source.startsWith("zip:")) Native.plan("options:" + source.drop(4))
        else if (source == Preferences.PACK) Native.plan("options:builtin:$source")
        else if (source in listOf("Identity", "Off", Preferences.RTX)) "" else "strength 1.0 0.25 0.5 0.75 1.0"
    }.exceptionally { "Error: cannot read options" }

    override fun tick() {
        super.tick()
        val job = load ?: return
        if (!job.isDone) return
        load = null
        val text = job.join()
        message = when {
            text.startsWith("Error:") -> ui("read_error").string
            text.isBlank() -> ui("empty").string
            else -> {
                val (menus, values) = text.lines().map { it.split(' ') }.partition { it.first().startsWith('@') }
                options = values.filter { it.size >= 3 }
                menus.forEach { screens[it.first().drop(1)] = it.drop(1) }
                ""
            }
        }
        rebuildWidgets()
    }

    override fun onClose() {
        if (history.isEmpty()) return minecraft.gui.setScreen(parent)
        val (previous, number) = history.removeLast()
        screen = previous
        page = number
        rebuildWidgets()
    }

    private fun pageName(name: String) =
        if (source == Preferences.PACK) ui("page.$name").string else name.replace('_', ' ')

    private fun valueName(option: String, value: String) = when {
        option == "PROFILE" -> ui("profile.$value").string
        value == "true" || value == "false" -> Component.translatable(if (value == "true") "options.on" else "options.off").string
        option.endsWith("_QUALITY") -> ui("level.$value").string
        else -> value.removeSuffix(".0")
    }

    private fun rows(): List<String> {
        val all = options.map { it.first() }
        val template = screens[screen] ?: return all
        val assigned = screens.values.flatten().toSet()
        val extra = all.filterNot { it in assigned }
        val entries = template.toMutableList()
        if (screen.isEmpty()) {
            if (entries.none { it == "*" } && extra.isNotEmpty()) entries += "*"
            if (screens.isNotEmpty()) entries += "[+]"
        }
        return buildList {
            var expanded = false
            for (entry in entries) when (entry) {
                "*" -> if (!expanded) { addAll(extra); expanded = true }
                else -> add(entry)
            }
        }
    }

    override fun init() {
        val x = width / 2 - 110
        val y = height / 2 - 66
        val rows = rows()
        rows.drop(page * 5).take(5).forEachIndexed { index, name ->
            if (name.startsWith("[")) {
                val next = name.drop(1).dropLast(1)
                val caption = if (next == "+") ui("all_options") else Component.literal(font.plainSubstrByWidth(pageName(next), 185) + "  ›")
                addRenderableWidget(Button.builder(caption) {
                    history += screen to page
                    screen = next
                    page = 0
                    rebuildWidgets()
                }.bounds(x, y + 22 * index, 220, 20).build()).active =
                    next != screen && history.none { it.first == next } && history.size < 16
                return@forEachIndexed
            }
            val row = options.firstOrNull { it.first() == name } ?: return@forEachIndexed
            val domain = row.drop(2)
            fun label(): Component {
                val value = Preferences.read(name, row[1])
                return Component.literal(font.plainSubstrByWidth(when {
                    source == Preferences.PACK -> ui("option.$name").string + ": " + valueName(name, value)
                    source in Preferences.builtIns && name == "strength" -> ui("strength").string + " = " + value
                    else -> "$name = $value"
                }, 212))
            }
            addRenderableWidget(Button.builder(label()) {
                val now = domain.indexOf(Preferences.read(name, row[1]))
                if (name == "PROFILE") Preferences.save("@quality", "custom")
                Preferences.save(name, domain[(now + 1) % domain.size])
                WorldEffects.choose(source)
                it.message = label()
            }.bounds(x, y + 22 * index, 220, 20).build())
        }
        if (rows.size > 5) {
            addRenderableWidget(Button.builder(ui("page", page + 1, (rows.size+4)/5)) {
                page = (page + 1) % ((rows.size+4)/5)
                rebuildWidgets()
            }.bounds(x, y + 114, 220, 20).build())
        }
        addRenderableWidget(Button.builder(Component.translatable(if (history.isEmpty()) "gui.done" else "gui.back")) { onClose() }
            .bounds(x, y + 138, 220, 20).build())
    }

    override fun extractRenderState(g: GuiGraphicsExtractor) {
        super.extractRenderState(g)
        g.centeredText(font, when (screen) {
            "" -> title
            "+" -> ui("all_options")
            else -> Component.literal(font.plainSubstrByWidth(pageName(screen), 220))
        }, width/2, height/2-90, -1)
        g.centeredText(font, message, width/2, height/2-16, -1)
    }
}
