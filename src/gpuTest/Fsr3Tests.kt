package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import java.nio.file.Files
import java.nio.file.Path
import org.lwjgl.sdl.SDLVideo

private fun checkFsr3(running: Boolean = true) {
    check(WorldEffects.loaded && WorldEffects.failure == null) { WorldEffects.status }
    check(Fsr3.problem == null && WorldEffects.passTimes().any { it.first == "lv/fsr3" } == running) { "FSR 3.1: ${Fsr3.problem}" }
}

private suspend fun SequenceScope<() -> Boolean>.finish(part: String) {
    println("WORLD $part passed")
    // Leave while it runs.
    ready = { false }
    mc.stop()
    yield { false }
}

/** Each row: the key, whether TAA runs before it, and the largest allowed distance from the full-size image. */
private fun rows() = listOf(Triple("fsr3_native", false, 0.9), Triple("fsr3_quality", false, 1.2), Triple("fsr3_balanced", false, 1.4),
    Triple("fsr3_performance", false, 1.7)) +
    (if (Dlss.available(RenderSystem.getDevice())) DlssMode.entries.map { Triple(it.key, false, 1.4) } else emptyList()) +
    listOf("quality", "balanced", "performance").map { Triple(it, true, 9.0) }

/** FSR 3.1 next to DLSS, TAA with FSR 1 and the full-size image. Without DLSS only its part is left out. */
internal suspend fun SequenceScope<() -> Boolean>.fsr3() {
    packScene()
    upscalerScene()
    val yaw = 14f
    look(0.5, 201.0, 0.5, yaw, -8f)
    settle("Identity", "Off", true)
    val smooth = capture(80)
    shoot("off")
    for ((mode, taa, limit) in rows()) {
        settle("Identity", mode, taa)
        val still = capture(80)
        val next = capture(1)
        shoot(mode)
        // While the camera moves, every frame has to look like the same view at rest.
        for (i in 24 downTo 0) {
            look(0.5, 201.0, 0.5, yaw + i * 0.7f, -8f)
            yield { true }
        }
        val turning = capture()
        shoot("$mode-turning")
        for (i in 24 downTo 0) {
            look(0.5 + i * 0.05, 201.0, 0.5, yaw, -8f)
            yield { true }
        }
        val walking = capture()
        look(0.5, 201.0, 60.5, yaw + 180, -8f)
        yield { true }
        look(0.5, 201.0, 0.5, yaw, -8f)
        yield { true }
        val back = capture()
        println("WORLD FSR3 $mode at=${WorldEffects.renderedWidth} reference=${difference(still, smooth)} flicker=${difference(still, next)} " +
            "steps=${steps(still)} turning=${difference(turning, still)} walking=${difference(walking, still)} jump=${difference(back, still)}")
        check(difference(still, smooth).first < limit) { "$mode is far from the full image" }
        if (Fsr3Mode.of(mode) == null) continue
        checkFsr3()
        check((mode == "fsr3_native") == (WorldEffects.renderedWidth == still.width)) { "$mode rendered ${WorldEffects.renderedWidth}" }
        check(difference(still, next).let { it.first < 0.3 && it.second < 0.001 }) { "$mode flickers" }
        // Motion with the wrong sign gives at least 2.4 while walking.
        check(listOf(turning, walking).all { difference(it, still).first < 1.6 }) { "Movement smears the image" }
        check(difference(back, still).second < 0.06) { "The jump kept old history" }
    }
    finish("fsr3")
}

/** GPU times of the same modes. Nothing else may use the GPU meanwhile. */
internal suspend fun SequenceScope<() -> Boolean>.fsr3Time() {
    packScene()
    upscalerScene()
    look(0.5, 201.0, 0.5, 14f, -8f)
    // The cost depends on the output size, so measure it where players use it.
    for ((w, h) in listOf(1920 to 1080, 3840 to 2160)) {
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
        yield { mc.window.width == w }
        for ((mode, taa) in rows().map { it.first to it.second }) {
            settle("Identity", mode, taa)
            yield(after(1500))
            val times = WorldEffects.passTimes().filter { (name) -> listOf("dlss", "fsr3", "taa", "upscale", "sharpen").any { it in name } }
            println("WORLD FSR3 TIME ${w}x$h $mode at=${WorldEffects.renderedWidth} total=${times.sumOf { it.second.toDouble() }} $times")
        }
    }
    finish("fsr3time")
}

/** FSR 3.1 behind every kind of effect, then through resizes, a reload, split view and a pause. */
internal suspend fun SequenceScope<() -> Boolean>.fsr3Effects() {
    val dlss = Dlss.available(RenderSystem.getDevice())
    packScene()
    upscalerScene()
    look(0.5, 201.0, 0.5, 14f, -8f)
    for (effect in listOfNotNull("Sunlight", Preferences.PACK, Preferences.RTX.takeIf { WorldEffects.canTraceHardware },
        Path.of("../../build/packs/Amber.zip").takeIf(Files::isRegularFile)?.let { "zip:" + it.toAbsolutePath().normalize() })) {
        settle(effect, "Off")
        yield(after(1500))
        val plain = capture()
        val name = effect.substringAfterLast('\\').substringAfterLast('/')
        for (mode in listOfNotNull("fsr3_native", "fsr3_quality", "dlss_quality".takeIf { dlss })) {
            settle(effect, mode)
            yield(after(1500))
            val still = capture()
            shoot("$name-$mode")
            println("WORLD FSR3 $name $mode plain=${difference(still, plain)} flicker=${difference(still, capture(1))}")
            check(difference(still, plain).first < 6.5) { "$name looks different with $mode" }
            if (mode != "dlss_quality") checkFsr3()
        }
    }
    settle("Identity", "fsr3_quality")
    for ((w, h) in listOf(480 to 270, 1000 to 560, 400 to 300, 900 to 620, 420 to 240, 1100 to 620)) {
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
        yield { mc.window.width == w }
        repeat(5) { yield { true } }
        checkFsr3()
    }
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(1500))
    checkFsr3()
    check(WorldEffects.renderedWidth == 732) { "${WorldEffects.renderedWidth}" }
    shoot("resized")
    Preferences.save("@sharpness", "60")
    settle("Identity", "fsr3_quality")
    yield(after(600))
    checkFsr3()
    check(WorldEffects.passTimes().any { it.first == "lv/sharpen" })
    Preferences.save("@sharpness", "0")
    WorldEffects.split = true
    yield(after(600))
    checkFsr3(false)
    WorldEffects.split = false
    WorldEffects.pause()
    yield(after(300))
    WorldEffects.pause()
    yield(after(600))
    checkFsr3()
    for (effect in listOf("Identity", "zip:" + Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize())) {
        settle(effect, "fsr3_quality")
        mc.gui.setScreen(GraphicsSettings(PackSettings(Settings(null))))
        yield(after(500))
        shoot("menu-" + effect.take(3))
        mc.gui.setScreen(null)
    }
    finish("fsr3effects")
}
