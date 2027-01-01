package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import java.nio.file.Files
import java.nio.file.Path
import org.lwjgl.sdl.SDLVideo

internal suspend fun SequenceScope<() -> Boolean>.dynamicResolution() {
    packScene()
    if (Client.timing && !GpuMonitor.shown) Client.toggle()
    suspend fun SequenceScope<() -> Boolean>.resize(w: Int, h: Int) {
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
        yield { mc.window.width == w && mc.window.height == h }
        yield(after(300))
    }
    suspend fun SequenceScope<() -> Boolean>.observe(label: String, seconds: Int): List<Int> {
        val widths = mutableListOf<Int>()
        val done = after(seconds * 1000L)
        yield {
            check(WorldEffects.loaded && WorldEffects.failure == null) { WorldEffects.status }
            val width = WorldEffects.renderedWidth
            if (widths.lastOrNull() != width) {
                widths.add(width)
                println("WORLD dynamic $label input=$width output=${mc.window.width} timing=${Client.timing}")
            }
            done()
        }
        return widths
    }
    val amber = "zip:" + Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize()
    val dlss = Dlss.available(com.mojang.blaze3d.systems.RenderSystem.getDevice())
    for (mode in listOfNotNull("performance", "dlss_performance".takeIf { dlss },
        "fsr3_performance".takeIf { Fsr3.requested })) {
        WorldEffects.choose(amber)
        Preferences.save("@fsr", mode)
        Preferences.save("@targetFps", "30")
        select(amber)
        val widths = observe(mode, 6)
        check(widths.size == 3 && widths.zipWithNext().all { (a, b) -> a < b }) { "$mode $widths" }
        check(Preferences.read("@fsr", "") == mode)
        shoot(mode)
        if (mode.startsWith("dlss")) check(Dlss.problem == null)
        if (mode.startsWith("fsr3")) check(Fsr3.problem == null)
    }
    Preferences.save("@targetFps", "0")
    Preferences.save("@fsr", "performance")
    select(amber)
    check(observe("fixed", 3).size == 1)
    val pack = Path.of("../packs/complementary-reimagined.zip")
    if (Files.isRegularFile(pack)) {
        val source = "zip:" + pack.toAbsolutePath().normalize()
        WorldEffects.choose(source)
        Preferences.save("@fsr", "quality")
        Preferences.save("@targetFps", "240")
        select(source)
        resize(3840, 2160)
        val heavy = observe("heavy", 6)
        check(heavy.first() == 2560 && heavy.last() < heavy.first()) { "Expected GPU pressure: $heavy" }
        resize(854, 480)
        val light = observe("light", 6)
        check(light.last() == 568 && light.first() < light.last()) { "Expected recovery: $light" }
    }
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(800))
    mc.gui.setScreen(GraphicsSettings(PackSettings(Settings(null))))
    yield(after(500))
    shoot("settings")
    mc.gui.setScreen(null)
    ready = { false }
    println("WORLD dynamic passed")
    mc.stop()
    yield { false }
}
