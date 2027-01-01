// Effects, window events and the passes after the world.
package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.compare
import dev.livermorium.WorldSmoke.label
import dev.livermorium.WorldSmoke.luminance
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shotWidth
import dev.livermorium.WorldSmoke.shots
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import net.minecraft.client.CameraType
import net.minecraft.client.renderer.EndFlashState
import org.lwjgl.sdl.SDLVideo

internal suspend fun SequenceScope<() -> Boolean>.image() {
    if (!Client.timing) Client.toggle()
    // The game's improved transparency does not pass validation by itself.
    for (improved in listOfNotNull(false, true.takeIf { System.getenv("VK_INSTANCE_LAYERS") == null })) {
        mc.options.improvedTransparency().set(improved)
        val mode = if (improved) "oit" else "classic"
        yield(after(1500))
        select("Off")
        // Wait until the game itself draws the same frame twice.
        shoot("$mode-vanilla")
        var settle = 0
        do {
            yield(after(700))
            shoot("$mode-again")
            shots["$mode-vanilla"] = shots.getValue("$mode-again").also { shots["$mode-again"] = shots.getValue("$mode-vanilla") }
        } while (compare("$mode-vanilla", "$mode-again").second > 0.0005 && ++settle < 15)
        select("Identity")
        shoot("$mode-identity")
        select("Off")
        shoot("$mode-again")
        // The second vanilla frame measures what the game itself changes between frames.
        val noise = compare("$mode-vanilla", "$mode-again").second
        val changed = compare("$mode-vanilla", "$mode-identity").second
        check(changed <= noise + 0.0005) { "Identity differs from vanilla: $changed, noise $noise" }
        select("Depth")
        shoot("$mode-depth")
        WorldEffects.split = true
        yield(after(500))
        shoot("$mode-split")
        WorldEffects.split = false
        val split = shots.getValue("$mode-split")
        for (left in listOf(true, false)) {
            val expected = shots.getValue(if (left) "$mode-vanilla" else "$mode-depth")
            val other = shots.getValue(if (left) "$mode-depth" else "$mode-vanilla")
            var matches = 0
            for (i in split.indices) if ((i % shotWidth < shotWidth / 2) == left) {
                val pixel = split[i] and 255
                if (abs(pixel - (expected[i] and 255)) + 12 < abs(pixel - (other[i] and 255))) matches++
            }
            check(matches > split.size / 20) { "Split comparison failed on left=$left" }
        }
        check(luminance("$mode-depth", 0.5, 200.0, 2.5) > luminance("$mode-depth", 0.5, 200.0, 20.0) + 10) { "Depth is flat" }
        select("Sunlight")
        check(WorldEffects.casters > 0 == WorldEffects.shadows)
        if (label.endsWith("-sodium")) check(WorldEffects.shadows) { "Sodium shadow path inactive" }
        shoot("$mode-sunlight")
        fun ratio(x: Double, z: Double) = luminance("$mode-sunlight", x, 200.0, z) / luminance("$mode-vanilla", x, 200.0, z)
        val dark = ratio(0.5, 6.5)
        val lit = ratio(0.5, 2.6)
        println("WORLD $mode shadowed=$dark lit=$lit")
        check(dark in (if (WorldEffects.shadows) 0.55..0.65 else 1.0..1.08) && lit in 1.0..1.08) { "Unexpected shadow from an off-screen caster" }
        // Pausing shows vanilla at once and resuming brings the same image back.
        WorldEffects.pause()
        check(WorldEffects.paused && !WorldEffects.splitsWorld)
        yield(after(300))
        shoot("$mode-sunlight")
        val paused = ratio(0.5, 6.5)
        WorldEffects.pause()
        check(WorldEffects.splitsWorld) { "Resuming had to reload" }
        yield(after(300))
        shoot("$mode-sunlight")
        println("WORLD $mode paused=$paused resumed=${ratio(0.5, 6.5)}")
        check(paused in 0.98..1.02 && kotlin.math.abs(ratio(0.5, 6.5) - dark) < 0.02) { "Pause changed the effect" }
    }
}

private suspend fun SequenceScope<() -> Boolean>.checkHud(visible: Boolean) {
    var world: MotionFrame? = null
    var composite: MotionFrame? = null
    var transparent: MotionFrame? = null
    var white: MotionFrame? = null
    WorldFrame.request { before, after, hud ->
        check(before !== after)
        checkNotNull(hud)
        readScreen(hud.transparent) { transparent = it }
        readScreen(hud.white) { white = it }
        readScreen(before) { world = it }
        readScreen(after) { composite = it }
    }
    yield { world != null && composite != null && transparent != null && white != null }
    val a = checkNotNull(world)
    val b = checkNotNull(composite)
    check(a.width == mc.window.width && a.height == mc.window.height && a.width == b.width && a.height == b.height)
    val changed = a.colors.indices.count { (a.colors[it] xor b.colors[it]) and 0xffffff != 0 }
    println("WORLD HUD visible=$visible ${a.width}x${a.height} changed=$changed")
    check(if (visible) changed in 1 until a.colors.size else changed == 0)
    val low = checkNotNull(transparent).colors
    val high = checkNotNull(white).colors
    var maxError = 0
    var outside = 0
    for (i in low.indices) {
        var error = 0
        for (shift in 0..16 step 8) {
            val x = a.colors[i] ushr shift and 255
            val black = low[i] ushr shift and 255
            val whiteValue = high[i] ushr shift and 255
            val predicted = (black * (255 - x) + whiteValue * x + 127) / 255
            error = maxOf(error, abs(predicted - (b.colors[i] ushr shift and 255)))
        }
        maxError = maxOf(maxError, error)
        if (error > 2) outside++
    }
    println("WORLD HUD reconstruction max=$maxError outside=$outside")
    check(outside == 0)
    if (!visible) {
        check(low.all { it == 0 } && high.all { it == -1 }) {
            "Unexpected HUD clear values: ${low.first().toUInt()} and ${high.first().toUInt()}"
        }
    }
}

internal suspend fun SequenceScope<() -> Boolean>.life() {
    val paced = label.endsWith("-vulkan") || label.endsWith("-dxgi")
    Reflex.choose(if (paced) ReflexMode.ON else ReflexMode.OFF)
    WorldEffects.choose("Sunlight")
    Preferences.save("@quality", "performance")
    Preferences.save("@limit", "60")
    select("Sunlight")
    check(mc.framerateLimitTracker.framerateLimit <= 60)
    var presented = 0L
    fun healthy(event: String) {
        if (paced) {
            val vulkan = !mc.windowSurface().isDXGI
            check(vulkan == label.endsWith("-vulkan"))
            println("WORLD low latency $event active=${Reflex.active} presents=${Reflex.completed} reports=${Reflex.reportedFrames()}")
            check(Reflex.active == vulkan)
            val path = if (vulkan) "Vulkan" else "DXGI"
            check(GpuMonitor.lines().any { it.startsWith("$path · Reflex:") })
            check(if (vulkan) Reflex.completed > presented else Reflex.completed == 0L)
            presented = Reflex.completed
        }
        GpuSmoke.verifyProbe()
        println("WORLD $event ${WorldEffects.status} casters=${WorldEffects.casters} ${mc.window.width}x${mc.window.height}")
        check(WorldEffects.status.removeSuffix(" | no shadows") == "Active: shadow > deferred") { "$event: ${WorldEffects.status}" }
    }
    for ((w, h) in listOf(640 to 480, 1100 to 620, 854 to 480)) {
        // Window.setWindowed restores the window, which would reveal a hidden one.
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
        yield(after(600))
        healthy("resize")
        check(mc.window.width == w && mc.window.height == h) { "Window did not resize" }
        checkHud(true)
    }
    mc.gui.hud.toggle()
    yield(after(300))
    checkHud(false)
    mc.gui.hud.toggle()
    mc.gui.setScreen(Settings(null))
    yield(after(500))
    var fallback = false
    WorldFrame.request { _, _, hud ->
        check(hud == null) { "Blurred menu exposed an incomplete HUD" }
        fallback = true
    }
    yield { fallback }
    mc.gui.setScreen(null)
    yield(after(300))
    checkHud(true)
    if (paced) {
        val previous = Preferences.read("@fsr", "Off")
        Preferences.save("@fsr", "quality")
        select("Sunlight")
        GpuMonitor.toggle()
        yield(after(700))
        check(GpuMonitor.lines().any { "568×320 → 854×480" in it })
        shoot("monitor")
        GpuMonitor.toggle()
        Preferences.save("@fsr", previous)
        select("Sunlight")
    }
    // Minimizing and fullscreen need a visible window: run with -PshowWindow.
    if (java.lang.Boolean.getBoolean("lv.showWindow")) {
        SDLVideo.SDL_MinimizeWindow(mc.window.handle())
        yield(after(1000))
        println("WORLD minimized ${mc.window.isIconified}")
        SDLVideo.SDL_RestoreWindow(mc.window.handle())
        yield(after(1000))
        healthy("restore")
        for (full in listOf(true, false)) {
            mc.window.setFullscreen(full)
            yield(after(2500))
            healthy("fullscreen $full")
        }
    } else println("WORLD minimize and fullscreen skipped, window is hidden")
    repeat(3) {
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null }
        yield { WorldEffects.status.startsWith("Active") }
        yield(after(300))
        healthy("reload")
        checkHud(true)
    }
    select("zip:" + Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize())
    check(WorldEffects.status == "Active: composite > final")
    for (dimension in listOf("the_nether", "overworld")) {
        command("execute in minecraft:$dimension run tp @s 0.5 200 0.5")
        yield { mc.level?.dimension()?.identifier()?.path == dimension && mc.gui.screen() == null }
        yield(after(1500))
        println("WORLD $dimension ${WorldEffects.status}")
        check(WorldEffects.status == "Active: composite > final")
    }
    brokenImage()
    // Leave with an effect running, so shutdown releases live objects.
    select("Sunlight")
    ready = { false }
    println("WORLD life passed")
    mc.stop()
    yield { false }
}

/** An effect that fails while it creates its images must not keep the ones it already has. */
private suspend fun SequenceScope<() -> Boolean>.brokenImage() {
    val card = com.mojang.blaze3d.systems.RenderSystem.getDevice().deviceInfo.name()
    fun memory() = Native.gpu(card).getOrNull(1)?.div(1048576)
    val pack = Path.of("broken-image.zip").toAbsolutePath().normalize()
    ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
        fun file(name: String, bytes: ByteArray) {
            zip.putNextEntry(ZipEntry("shaders/$name"))
            zip.write(bytes)
        }
        file("composite.fsh", ("const int shadowMapResolution = 4096;\n" +
            "varying vec2 texcoord; uniform sampler2D colortex0, colortex5, shadowtex0, shadowtex1; void main() { gl_FragColor = texture2D(colortex0, texcoord) + " +
            "texture2D(colortex5, texcoord) * texture2D(shadowtex0, texcoord) * texture2D(shadowtex1, texcoord); }").toByteArray())
        file("shadow.vsh", "void main() { gl_Position = ftransform(); }".toByteArray())
        file("shadow.fsh", "void main() { gl_FragColor = vec4(1.0); }".toByteArray())
        file("shaders.properties", "texture.composite.colortex5 = broken.png".toByteArray())
        // A valid header without any pixels.
        file("broken.png", java.nio.ByteBuffer.allocate(64).putLong(-0x76afb1b8f2f5e5f6L).putInt(13).putInt(0x49484452)
            .putInt(16).putInt(16).array())
    }
    select("Off")
    yield(after(1500))
    val before = memory()
    repeat(8) {
        WorldEffects.choose("zip:$pack")
        yield { WorldEffects.failure != null || WorldEffects.status.startsWith("Active") }
        check(WorldEffects.failure != null) { "A broken image loaded" }
        yield(after(200))
    }
    yield(after(1500))
    println("WORLD broken image ${WorldEffects.failure} memory=$before..${memory()} MiB of the whole card")
    // Each attempt had made about 200 MiB of shadow maps.
    if (before != null) check(memory()!! - before < 600) { "Failed effects keep their images" }
}

/** Read a diagnostic pack on the first frame of a camera change and while facing an End flash. */
internal suspend fun SequenceScope<() -> Boolean>.uniforms() {
    val pack = Files.createTempFile(Path.of("."), "uniforms-", ".zip")
    val flash = EndFlashState()
    val tick = (600L until 1200L).first {
        flash.tick(it)
        flash.getIntensity(1f) > 0.6f
    }
    try {
        ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
            zip.putNextEntry(ZipEntry("shaders/final.fsh"))
            zip.write("""#version 120
                uniform vec3 relativeEyePosition, endFlashPosition;
                uniform float velocity, endFlashIntensity;
                void main() {
                    vec3 c = vec3(0.0);
                    if (length(endFlashPosition) == 0.0 && endFlashIntensity == 0.0) {
                        if (length(relativeEyePosition) < 0.01 && velocity == 0.0) c.r = 1.0;
                        if (relativeEyePosition.y > 2.0 && relativeEyePosition.z < -3.0) {
                            if (abs(velocity - 4.0) < 0.01) c.g = 1.0;
                            if (velocity == 0.0) c.b = 1.0;
                        }
                    }
                    if (abs(endFlashIntensity - ${flash.getIntensity(1f)}) < 0.001 &&
                        distance(endFlashPosition, vec3(0.0, 0.0, -100.0)) < 0.1) c = vec3(1.0, 1.0, 0.0);
                    gl_FragColor = vec4(c, 1.0);
                }""".trimIndent().toByteArray())
        }
        mc.options.cameraType = CameraType.FIRST_PERSON
        select("zip:" + pack.toAbsolutePath().normalize())
        checkColor("first", 0xff0000)
        mc.options.cameraType = CameraType.THIRD_PERSON_BACK
        yield { true }
        checkColor("moving", 0x00ff00)
        checkColor("still", 0x0000ff)
        // Return to the eyes while paused. The first resumed frame must forget the four-block move.
        WorldEffects.pause()
        mc.options.cameraType = CameraType.FIRST_PERSON
        yield { true }
        WorldEffects.pause()
        yield { true }
        checkColor("resumed", 0xff0000)
        command("execute in minecraft:the_end run tp @s 0.5 200 0.5 ${flash.yAngle} ${flash.xAngle}")
        yield { mc.level?.dimension()?.identifier()?.path == "the_end" && mc.gui.screen() == null }
        command("time set $tick")
        yield(after(1500))
        checkColor("flash", 0xffff00)
        command("execute in minecraft:overworld run tp @s 0.5 200 0.5 0 35")
        yield { mc.level?.dimension()?.identifier()?.path == "overworld" && mc.gui.screen() == null }
        yield(after(1500))
        checkColor("return", 0xff0000)
    } finally {
        mc.options.cameraType = CameraType.FIRST_PERSON
        Files.deleteIfExists(pack)
    }
}

/** Bright dots on pure black. A ring of zeros must not break the sharpening pass. */
private suspend fun SequenceScope<() -> Boolean>.dots() {
    val pack = Files.createTempFile("lv-dots", ".zip")
    try {
        ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
            zip.putNextEntry(ZipEntry("shaders/final.fsh"))
            zip.write("""#version 120
                void main() {
                    vec2 cell = mod(floor(gl_FragCoord.xy), 16.0);
                    gl_FragColor = vec4(cell == vec2(8.0) ? vec3(1.0, 0.5, 0.0) : vec3(0.0), 1.0);
                }""".toByteArray())
        }
        if (!mc.gui.hud.isHidden) mc.gui.hud.toggle()
        for (mode in listOf("quality", "performance")) {
            val source = "zip:" + pack.toAbsolutePath()
            WorldEffects.choose(source)
            Preferences.save("@fsr", mode)
            select(source)
            yield(after(500))
            shoot("dots-$mode")
            // The hand is drawn later, in the lower right.
            val dots = shots.getValue("dots-$mode").toList().chunked(shotWidth).let { it.take(it.size / 2) }.flatMap { it.take(shotWidth / 2) }
            val expected = shotWidth / 2 / (16 * Fsr.modes.getValue(mode)) * (shots.getValue("dots-$mode").size / shotWidth / 2 / (16 * Fsr.modes.getValue(mode)))
            val lit = dots.count { (it shr 16 and 255) > 60 }
            val blue = dots.count { it and 255 > 8 }
            val black = dots.count { it and 0xffffff == 0 } / dots.size.toDouble()
            println("WORLD FSR dots $mode lit=$lit expected dots=$expected blue=$blue black=$black")
            check(lit > expected * 0.8 && blue == 0 && black > 0.9) { "The sharpening pass broke black areas" }
        }
    } finally {
        if (mc.gui.hud.isHidden) mc.gui.hud.toggle()
        WorldEffects.choose("Off")
        Files.deleteIfExists(pack)
    }
}

/** Inspect the game's own presentation and screenshot paths without changing the display mode. */
internal suspend fun SequenceScope<() -> Boolean>.hdr() {
    select("Identity")
    val dxgi = mc.windowSurface().isDXGI
    val target = mc.gameRenderer.mainRenderTarget()
    println("WORLD HDR dxgi=$dxgi target=${target.colorTexture!!.format} size=${target.width}x${target.height}")
    check(dxgi == (label == "hdr-dxgi")) { "Requested output unavailable: $label" }
    val hidden = mc.gui.hud.isHidden
    try {
        for (name in listOf("hud", "world")) {
            if (mc.gui.hud.isHidden != (name == "world")) mc.gui.hud.toggle()
            yield(after(500))
            shoot(name)
            val header = Files.newInputStream(Path.of("../shots/$label-$name.png")).use { it.readNBytes(26) }
            println("WORLD HDR $name PNG bits=${header[24]} type=${header[25]}")
        }
        val hud = shots.getValue("hud")
        val world = shots.getValue("world")
        val center = hud.size / shotWidth / 2 * shotWidth + shotWidth / 2
        val changed = (-8..8).sumOf { y ->
            (-8..8).count { x ->
                val i = center + y * shotWidth + x
                ((hud[i] xor world[i]) and 0xffffff) != 0
            }
        }
        println("WORLD HDR crosshair pixels changed=$changed")
        check(changed > 0)
    } finally {
        if (mc.gui.hud.isHidden != hidden) mc.gui.hud.toggle()
    }
}

internal suspend fun SequenceScope<() -> Boolean>.gtao() {
    command("tick unfreeze")
    command("fill -2 200 6 2 202 6 white_concrete")
    command("tp @s 0.5 200 0.5 0 8")
    yield(after(2200))
    command("tick freeze")
    if (!Client.timing) Client.toggle()
    select("Identity")
    // Let the game's sky color settle after entering the world.
    yield(after(5000))
    for (enabled in listOf(false, true)) {
        Preferences.save("@gtao", enabled.toString())
        select("Identity")
        shoot("ao-$enabled")
        val passes = WorldEffects.passTimes()
        println("WORLD GTAO $enabled $passes")
        check(passes.count { it.first.startsWith("lv/gtao") } == if (enabled) 2 else 0)
    }
    fun darkening(z: Double) = (-12..12).map {
        val x = 0.5 + it / 10.0
        luminance("ao-false", x, 200.0, z) - luminance("ao-true", x, 200.0, z)
    }.average()
    val corner = darkening(5.88)
    val open = darkening(3.8)
    Preferences.save("@gtao", "false")
    select("Identity")
    shoot("control")
    val before = shots.getValue("ao-false")
    val during = shots.getValue("ao-true")
    val after = shots.getValue("control")
    var drift = 0
    var outside = 0
    for (i in 0 until shotWidth * 20) for (shift in 0..16 step 8) {
        val a = before[i] shr shift and 255
        val b = after[i] shr shift and 255
        val value = during[i] shr shift and 255
        drift = maxOf(drift, abs(a - b))
        outside = maxOf(outside, abs(value - value.coerceIn(minOf(a,b), maxOf(a,b))))
    }
    println("WORLD GTAO contact=$corner open=$open skyDrift=$drift skyOutsideRange=$outside")
    check(corner > open + 5 && open in -1.0..5.0 && outside <= 1)
    Preferences.save("@gtao", "true")
    select("Identity")
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
    yield(after(1400))
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(500))
    check(WorldEffects.renderedWidth == 1100 && WorldEffects.passTimes().count { it.first.startsWith("lv/gtao") } == 2)
    val amber = "zip:" + Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize()
    WorldEffects.choose(amber)
    Preferences.save("@gtao", "true")
    select(amber)
    check(!WorldEffects.supportsGtao && WorldEffects.passTimes().none { it.first.startsWith("lv/gtao") })
    WorldEffects.choose("Sunlight")
    Preferences.save("@gtao", "true")
    select("Sunlight")
    check(WorldEffects.passTimes().count { it.first.startsWith("lv/gtao") } == 2)
}

internal suspend fun SequenceScope<() -> Boolean>.smaa() {
    packScene()
    if (!Client.timing) Client.toggle()
    select("Identity")
    Preferences.save("@fsr", "Off")
    Preferences.save("@sharpness", "0")
    for (enabled in listOf(false, true)) {
        Preferences.save("@smaa", enabled.toString())
        select("Identity")
        shoot("world-$enabled")
        val passes = WorldEffects.passTimes()
        println("WORLD SMAA $enabled $passes")
        check(passes.count { it.first.startsWith("lv/smaa") } == if (enabled) 3 else 0)
    }
    check(groundDifference("world-false", "world-true") > 0.0)
    Preferences.save("@sharpness", "50")
    select("Identity")
    check(WorldEffects.passTimes().any { it.first == "lv/sharpen" })
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
    yield(after(1400))
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(500))
    check(WorldEffects.renderedWidth == 1100 && WorldEffects.passTimes().count { it.first.startsWith("lv/smaa") } == 3)
    Preferences.save("@fsr", "quality")
    select("Identity")
    check(WorldEffects.passTimes().none { it.first.startsWith("lv/smaa") })
    Preferences.save("@fsr", "Off")
    Preferences.save("@sharpness", "0")
    Preferences.save("@smaa", "false")

    val pack = Files.createTempFile("lv-diagonal", ".zip")
    try {
        ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
            zip.putNextEntry(ZipEntry("shaders/final.fsh"))
            zip.write("""#version 120
                void main() {
                    float edge = step(gl_FragCoord.x * 0.375 + 40.0, gl_FragCoord.y);
                    gl_FragColor = vec4(vec3(edge), 1.0);
                }""".toByteArray())
        }
        if (!mc.gui.hud.isHidden) mc.gui.hud.toggle()
        val source = "zip:" + pack.toAbsolutePath()
        WorldEffects.choose(source)
        for (enabled in listOf(false, true)) {
            Preferences.save("@smaa", enabled.toString())
            select(source)
            shoot("diagonal-$enabled")
            val pixels = shots.getValue("diagonal-$enabled")
            val mixed = pixels.indices.count { it % shotWidth < shotWidth / 3 && (pixels[it] and 255) in 2..253 }
            println("WORLD SMAA diagonal $enabled mixed=$mixed")
            check(if (enabled) mixed in shotWidth / 10..shotWidth else mixed == 0)
        }
    } finally {
        if (mc.gui.hud.isHidden) mc.gui.hud.toggle()
        WorldEffects.choose("Off")
        Files.deleteIfExists(pack)
    }
    WorldEffects.choose("Identity")
    Preferences.save("@smaa", "true")
    select("Identity")
    check(WorldEffects.passTimes().count { it.first.startsWith("lv/smaa") } == 3)
}

internal suspend fun SequenceScope<() -> Boolean>.fsr() {
    packScene()
    if (!Client.timing) Client.toggle()
    select("Sunlight")
    Preferences.save("@fsr", "Off")
    Preferences.save("@sharpness", "0")
    Preferences.save("@fsrSharpness", "75")
    for ((name, ratio) in Fsr.modes) {
        Preferences.save("@fsr", name)
        select("Sunlight")
        val measured = WorldEffects.renderedWidth
        println("WORLD FSR $name $measured -> ${mc.window.width}")
        check(measured == if (ratio == 1.0) mc.window.width else (mc.window.width / ratio).toInt() / 2 * 2)
        shoot(name)
        check(shots.getValue(name).toSet().size > 1000)
        if (ratio == 1.0) continue
        // Upscaling must stay close to the full-size image and keep its fine detail.
        val difference = groundDifference("Off", name)
        println("WORLD FSR $name difference=$difference gpu=${WorldEffects.gpuMs}ms ${WorldEffects.passTimes()}")
        val detail = distantDetail(name) / distantDetail("Off")
        println("WORLD FSR $name distant detail=$detail")
        // Sodium draws the world with its own sampler.
        check(SodiumSupport.enabled || detail > 0.8) { "Distant textures are blurred: $detail" }
        check(difference < 4.0) { "FSR $name is too far from the full-size image: $difference" }
        check(WorldEffects.passTimes().map { it.first }.containsAll(listOf("lv/upscale", "lv/sharpen")))
    }
    Preferences.save("@fsrSharpness", "0")
    select("Sunlight")
    shoot("easu-only")
    check(WorldEffects.passTimes().any { it.first == "lv/upscale" })
    check(WorldEffects.passTimes().none { it.first == "lv/sharpen" })
    Preferences.save("@fsrSharpness", "75")
    select("Identity")
    Preferences.save("@fsr", "Off")
    for (strength in listOf(0, 50, 100)) {
        Preferences.save("@sharpness", strength.toString())
        select("Identity")
        shoot("rcas-$strength")
        check(WorldEffects.renderedWidth == mc.window.width)
        val passes = WorldEffects.passTimes()
        check(passes.none { it.first == "lv/upscale" })
        check(passes.any { it.first == "lv/sharpen" } == (strength > 0))
        println("WORLD RCAS $strength detail=${distantDetail("rcas-$strength")} $passes")
    }
    check(distantDetail("rcas-100") > distantDetail("rcas-50"))
    check(distantDetail("rcas-50") > distantDetail("rcas-0"))
    Preferences.save("@sharpness", "0")
    dots()
    Preferences.save("@fsr", "performance")
    select("Sunlight")
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
    yield(after(1400))
    check(WorldEffects.renderedWidth == 550)
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    check(WorldEffects.renderedWidth == 550)
    Preferences.save("@fsr", "Off")
    Preferences.save("@sharpness", "75")
    select("Sunlight")
    check(WorldEffects.renderedWidth == 1100)
    SDLVideo.SDL_SetWindowSize(mc.window.handle(), 854, 480)
    yield(after(1400))
    loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    yield(after(500))
    check(WorldEffects.renderedWidth == 854 && WorldEffects.passTimes().any { it.first == "lv/sharpen" })
    Preferences.save("@sharpness", "0")
}
