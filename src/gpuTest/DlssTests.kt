package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.index
import dev.livermorium.WorldSmoke.label
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shotWidth
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import org.lwjgl.sdl.SDLVideo

/** The finished frame at the size of the window. */
internal fun readScreen(color: com.mojang.renderpearl.api.textures.GpuTexture = mc.gameRenderer.mainRenderTarget().colorTexture!!,
    done: (MotionFrame) -> Unit) {
    val device = com.mojang.blaze3d.systems.RenderSystem.getDevice()
    val w = color.getWidth(0)
    val h = color.getHeight(0)
    val pixels = device.createBuffer({ "screen test" },
        com.mojang.renderpearl.api.buffers.GpuBuffer.USAGE_MAP_READ or com.mojang.renderpearl.api.buffers.GpuBuffer.USAGE_COPY_DST, w * h * 4L)
    device.createCommandEncoder().copyTextureToBuffer(color, pixels, 0L, 0)
    com.mojang.blaze3d.systems.RenderSystem.queueFencedTask {
        val colors = IntArray(w * h)
        pixels.use { it.map(true, false).use { view -> for (i in colors.indices) colors[i] = view.data().getInt(i * 4) } }
        done(MotionFrame(w, h, true, colors, FloatArray(0)))
    }
}

internal suspend fun SequenceScope<() -> Boolean>.dlssZip() {
    packScene()
    if (!Client.timing) Client.toggle()
    val available = Dlss.available(com.mojang.blaze3d.systems.RenderSystem.getDevice())
    val amber = Path.of("../../build/packs/Amber.zip")
    val packs = listOf(amber, Path.of("../packs/bsl-shaders.zip"), Path.of("../packs/complementary-reimagined.zip"))
    suspend fun SequenceScope<() -> Boolean>.frame(): MotionFrame {
        var result: MotionFrame? = null
        readScreen { result = it }
        yield { result != null }
        return checkNotNull(result)
    }
    fun verify(active: Boolean) {
        check(WorldEffects.failure == null && WorldEffects.loaded) { WorldEffects.status }
        check(WorldEffects.passTimes().any { it.first == "lv/dlss" } == active) { "DLSS: ${Dlss.problem}" }
    }
    for (file in packs) {
        if (file != amber && (!available || !Files.isRegularFile(file))) continue
        val effect = "zip:" + file.toAbsolutePath().normalize()
        val name = file.fileName.toString().removeSuffix(".zip")
        suspend fun SequenceScope<() -> Boolean>.mode(key: String) {
            WorldEffects.choose(effect)
            Preferences.save("@fsr", key)
            select(effect)
            yield(after(1600))
            verify(available && key != "Off")
            check((WorldEffects.renderedWidth == mc.window.width) == (!available || key in listOf("Off", "dlaa")))
        }
        mode("Off")
        val native = frame()
        shoot("$name-off")
        val modes = if (file == amber) DlssMode.entries.map { it.key } else listOf("dlaa", "dlss_quality")
        for (key in modes) {
            mode(key)
            val current = frame()
            val delta = difference(current, native)
            val flicker = difference(current, frame())
            println("WORLD ZIP $name $key available=$available width=${WorldEffects.renderedWidth} delta=$delta flicker=$flicker " +
                WorldEffects.passTimes().filter { it.first.startsWith("lv/dlss") })
            check(delta.first < 6 && flicker.first < 1) { "$name $key differs from the settled view" }
            shoot("$name-$key")
        }
        mode("Off")
    }
    val resizePack = if (available) packs.last { Files.isRegularFile(it) } else amber
    WorldEffects.choose("zip:" + resizePack.toAbsolutePath().normalize())
    Preferences.save("@fsr", "dlss_quality")
    select(WorldEffects.selected)
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1000, 560)
    yield { mc.window.width == 1000 }
    yield(after(1200))
    verify(available)
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(1200))
    verify(available)
    val width = WorldEffects.renderedWidth
    check(if (available) width in 660..670 else width == 1000) { "Width $width" }
    println("WORLD ZIP resized and reloaded width=$width")
    ready = { false }
    println("WORLD dlsszip passed")
    mc.stop()
    yield { false }
}

/** White and black walls, bars and books in front of a frozen world without HUD and bobbing. */
internal suspend fun SequenceScope<() -> Boolean>.upscalerScene() {
    command("tick unfreeze")
    command("gamemode spectator @s")
    command("fill -12 200 16 12 214 16 white_concrete")
    command("fill -4 203 14 4 208 14 black_concrete")
    command("fill -6 200 9 -6 206 9 iron_bars")
    command("fill 5 200 12 9 205 12 bookshelf")
    yield(after(1500))
    command("tick freeze")
    mc.gui.hud.toggle()
    mc.options.bobView().set(false)
    if (!Client.timing) Client.toggle()
}

internal suspend fun SequenceScope<() -> Boolean>.settle(effect: String, mode: String, taa: Boolean = false) {
    WorldEffects.choose(effect)
    Preferences.save("@fsr", mode)
    Preferences.save("@taa", taa.toString())
    select(effect)
}

/** The screen after [frames] more frames. */
internal suspend fun SequenceScope<() -> Boolean>.capture(frames: Int = 0): MotionFrame {
    repeat(frames) { yield { true } }
    var result: MotionFrame? = null
    readScreen { result = it }
    yield { result != null }
    return result!!
}

internal suspend fun SequenceScope<() -> Boolean>.dlss() {
    println("WORLD DLSS problem=${Dlss.problem}")
    packScene()
    if (Dlss.problem != null) {
        // A build without DLSS or a player without the library: a saved choice must not break anything.
        WorldEffects.choose("Identity")
        Preferences.save("@fsr", "dlss_quality")
        select("Identity")
        check(WorldEffects.renderedWidth == mc.window.width && WorldEffects.passTimes().none { "dlss" in it.first })
        mc.gui.setScreen(GraphicsSettings(PackSettings(Settings(null))))
        yield(after(500))
        shoot("unavailable")
        mc.gui.setScreen(Settings(null))
        yield(after(500))
        shoot("unavailable-settings")
        println("WORLD dlss passed without it")
        ready = { false }
        mc.stop()
        yield { false }
    }
    upscalerScene()
    val yaw = 14f
    look(0.5, 201.0, 0.5, yaw, -8f)
    Motion.enabled = true
    settle("Identity", "Off")
    val raw = capture(5)
    settle("Identity", "Off", true)
    val smooth = capture(80)
    shoot("off")
    println("WORLD DLSS raw=${difference(raw, smooth)} steps=${steps(raw)} taa=${steps(smooth)}")
    // Against a converged image at full size. A wrong jitter sign or wrong motion at least doubles the smaller modes.
    val stills = HashMap<String, MotionFrame>()
    for ((mode, limit) in listOf("dlaa" to 0.7, "dlss_quality" to 1.2, "dlss_balanced" to 1.3, "dlss_performance" to 1.4)) {
        settle("Identity", mode)
        val still = capture(70)
        val next = capture(1)
        stills[mode] = still
        println("WORLD DLSS $mode at=${WorldEffects.renderedWidth} reference=${difference(still, smooth)} flicker=${difference(still, next)} " +
            "steps=${steps(still)} ${WorldEffects.passTimes()}")
        shoot(mode)
        check(Dlss.problem == null && WorldEffects.passTimes().any { it.first == "lv/dlss" }) { "DLSS did not run: ${Dlss.problem}" }
        check((mode == "dlaa") == (WorldEffects.renderedWidth == still.width)) { "$mode rendered ${WorldEffects.renderedWidth}" }
        check(difference(still, smooth).first < limit) { "$mode is far from the full image" }
        check(difference(still, next).let { it.first < 0.3 && it.second < 0.001 }) { "$mode flickers" }
    }
    // While the camera moves, every frame has to look like the same view at rest.
    val rest = stills.getValue("dlss_performance")
    for (i in 24 downTo 0) {
        look(0.5, 201.0, 0.5, yaw + i * 0.7f, -8f)
        yield { true }
    }
    val turning = capture()
    shoot("turning")
    for (i in 24 downTo 0) {
        look(0.5 + i * 0.05, 201.0, 0.5, yaw, -8f)
        yield { true }
    }
    val walking = capture()
    shoot("walking")
    look(0.5, 201.0, 60.5, yaw + 180, -8f)
    yield { true }
    look(0.5, 201.0, 0.5, yaw, -8f)
    yield { true }
    val back = capture()
    println("WORLD DLSS turning=${difference(turning, rest)} walking=${difference(walking, rest)} jump=${difference(back, rest)}")
    check(listOf(turning, walking).all { difference(it, rest).second < 0.05 }) { "Movement smears the image" }
    check(difference(back, rest).second < 0.06) { "The jump kept old history" }

    for (effect in listOfNotNull("Sunlight", Preferences.PACK, Preferences.RTX.takeIf { WorldEffects.canTraceHardware })) {
        settle(effect, "Off")
        yield(after(1500))
        val plain = capture()
        shoot("$effect-off")
        for (mode in listOf("dlaa", "dlss_quality")) {
            settle(effect, mode)
            yield(after(1500))
            val still = capture()
            shoot("$effect-$mode")
            println("WORLD DLSS $effect $mode plain=${difference(still, plain)} flicker=${difference(still, capture(1))} ${WorldEffects.passTimes().filter { it.first.startsWith("lv/dlss") }}")
            check(difference(still, plain).first < 5.5) { "$effect looks different with $mode" }
            check(WorldEffects.passTimes().any { it.first == "lv/dlss" }) { "DLSS did not run with $effect: ${Dlss.problem}" }
        }
    }
    // Growing makes the camera offset of that frame too large for the old size.
    for ((w, h) in listOf(480 to 270, 1000 to 560, 400 to 300, 900 to 620, 420 to 240, 1100 to 620)) {
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
        yield { mc.window.width == w }
        repeat(5) { yield { true } }
        check(Dlss.problem == null) { "DLSS stopped at $w by $h: ${Dlss.problem}" }
    }
    yield(after(1400))
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(1500))
    check(WorldEffects.renderedWidth in 700..760 && WorldEffects.passTimes().any { it.first == "lv/dlss" }) { "${WorldEffects.renderedWidth}" }
    shoot("resized")
    WorldEffects.choose("Identity")
    Preferences.save("@sharpness", "60")
    settle("Identity", "dlss_quality")
    check(WorldEffects.passTimes().let { all -> listOf("lv/dlss", "lv/sharpen").all { name -> all.any { it.first == name } } })
    shoot("sharp")
    Preferences.save("@sharpness", "0")
    if (!Fsr3.requested) {
        // FSR 3.1 stays off without its library, whatever is saved.
        settle("Identity", "fsr3_quality")
        check(WorldEffects.renderedWidth == mc.window.width && WorldEffects.passTimes().none { "fsr3" in it.first })
        settle("Identity", "dlss_quality")
    }
    WorldEffects.split = true
    yield(after(600))
    check(WorldEffects.passTimes().none { it.first == "lv/dlss" })
    WorldEffects.split = false
    WorldEffects.pause()
    yield(after(300))
    WorldEffects.pause()
    yield(after(600))
    check(WorldEffects.passTimes().any { it.first == "lv/dlss" } && WorldEffects.failure == null)
    mc.gui.setScreen(GraphicsSettings(PackSettings(Settings(null))))
    yield(after(500))
    shoot("menu")
    // The smallest screen that menus must fit.
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), 854, 480)
    yield(after(800))
    mc.gui.setScreen(Settings(null))
    yield(after(500))
    shoot("settings")
    mc.gui.setScreen(null)
    println("WORLD dlss passed")
    // Leave while it runs.
    ready = { false }
    mc.stop()
    yield { false }
}
