package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import java.util.Locale
import org.lwjgl.sdl.SDLVideo

private suspend fun SequenceScope<() -> Boolean>.resize(w: Int, h: Int) {
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
    yield { mc.window.width == w && mc.window.height == h }
    yield(after(500))
}

/** Time from the input poll to the end of GPU work with pacing off, on and boosted, and the frame rate.
 * Display scanout and the mouse are not included. Nothing else may use the GPU meanwhile.
 */
internal suspend fun SequenceScope<() -> Boolean>.latency() {
    check(!mc.windowSurface().isDXGI && Reflex.available(RenderSystem.getDevice()))
    packScene()
    mc.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED)
    LatencyProbe.start()
    class Case(val name: String, val effect: String, val w: Int, val h: Int, val limit: Int = 260, val vsync: Boolean = false)
    for (case in listOf(Case("gpu", Preferences.PACK, 3840, 2160), Case("cpu", "Off", 640, 480),
        Case("cap60", Preferences.PACK, 1920, 1080, 60), Case("vsync", Preferences.PACK, 1920, 1080, 260, true))) {
        WorldEffects.choose(case.effect)
        select(case.effect)
        mc.options.enableVsync().set(case.vsync)
        mc.invalidateSurfaceConfiguration()
        mc.framerateLimitTracker.framerateLimit = case.limit
        resize(case.w, case.h)
        yield(after(2500))
        // Interleaved, so a slow drift of the clocks cannot favour one mode.
        repeat(3) { round ->
            for (mode in ReflexMode.entries) {
                Reflex.choose(mode)
                yield(after(700))
                check(Reflex.active == (mode != ReflexMode.OFF))
                val waits = Reflex.timeouts
                LatencyProbe.samples.clear()
                yield(after(1800))
                val samples = LatencyProbe.samples.toList()
                check(samples.size > 50) { "${case.name} $mode has only ${samples.size} frames" }
                fun spread(value: (LatencyProbe.Sample) -> Long) = samples.map(value).sorted()
                    .let { "%.2f/%.2f".format(Locale.ROOT, it[it.size / 2] / 1e6, it[it.size * 95 / 100] / 1e6) }
                val fps = (samples.size - 1) * 1e9 / (samples.last().done - samples.first().done)
                println("WORLD LATENCY ${case.name} $round ${mode.key} fps=${"%.1f".format(Locale.ROOT, fps)} input-done=${spread { it.done - it.input }} " +
                    "input-submit=${spread { it.submit - it.input }} submit-done=${spread { it.done - it.submit }} timeouts=${Reflex.timeouts - waits}")
            }
        }
    }
    Reflex.choose(ReflexMode.OFF)
    LatencyProbe.stop()
    ready = { false }
    println("WORLD latency passed")
    mc.stop()
    yield { false }
}

/** Switching at run time, slow frames, resizes and a reload, then the menu in each state. */
internal suspend fun SequenceScope<() -> Boolean>.reflex() {
    val device = RenderSystem.getDevice()
    val dxgi = mc.windowSurface().isDXGI
    suspend fun SequenceScope<() -> Boolean>.menu(name: String) {
        mc.gui.setScreen(GraphicsSettings(PackSettings(Settings(null))))
        yield(after(500))
        shoot(name)
        mc.gui.setScreen(null)
        yield(after(300))
    }
    suspend fun SequenceScope<() -> Boolean>.expect(mode: ReflexMode, event: String) {
        // The frame that is being made now keeps the previous mode.
        repeat(3) { yield { true } }
        val before = Reflex.completed
        yield(after(800))
        val frames = Reflex.completed - before
        println("WORLD REFLEX $event ${mode.key} active=${Reflex.active} paced=$frames timeouts=${Reflex.timeouts} ${GpuMonitor.lines().first { "Reflex" in it }}")
        check(Reflex.active == (mode != ReflexMode.OFF && !dxgi)) { "$event: wrong state" }
        check(if (Reflex.active) frames > 5 else frames == 0L) { "$event: $frames paced frames" }
    }
    Reflex.choose(ReflexMode.OFF)
    resize(854, 480)
    expect(ReflexMode.OFF, "start")
    menu("menu-off")
    for (mode in listOf(ReflexMode.ON, ReflexMode.BOOST, ReflexMode.OFF, ReflexMode.BOOST, ReflexMode.ON)) {
        Reflex.choose(mode)
        expect(mode, "switch")
        resize(1100, 620)
        expect(mode, "resize")
        resize(854, 480)
    }
    if (!dxgi) {
        check(Reflex.available(device))
        // A frame that waits for nothing looks like one that the driver holds too long.
        mc.framerateLimitTracker.framerateLimit = 260
        WorldEffects.choose(Preferences.PACK)
        select(Preferences.PACK)
        // Only a busy GPU makes the driver wait.
        resize(3840, 2160)
        Reflex.patience = 0
        val waits = Reflex.timeouts
        expect(ReflexMode.ON, "slow frames")
        check(Reflex.timeouts > waits) { "No sleep ran out of time" }
        resize(1100, 620)
        resize(854, 480)
        Reflex.patience = 100_000_000L
        expect(ReflexMode.ON, "recovered")
    }
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null }
    expect(ReflexMode.ON, "reload")
    menu("menu-on")
    mc.languageManager.selected = "ru_ru"
    loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null }
    Reflex.choose(ReflexMode.BOOST)
    menu("menu-ru")
    // Leave while it runs.
    ready = { false }
    println("WORLD reflex passed")
    mc.stop()
    yield { false }
}
