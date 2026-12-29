package dev.livermorium

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.CameraType
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.renderer.EndFlashState
import net.minecraft.client.tutorial.TutorialSteps
import net.minecraft.world.level.GameType
import net.minecraft.world.level.LevelSettings
import net.minecraft.world.level.WorldDataConfiguration
import net.minecraft.world.level.levelgen.WorldOptions
import net.minecraft.world.level.levelgen.presets.WorldPresets
import org.joml.Matrix4f
import org.joml.Vector4f
import org.lwjgl.sdl.SDLVideo
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs

/**
 * Only present in the opt-in test client, which has its own working directory.
 * Parts: "image" compares frames, "life" covers window and reload events, "packs" runs local packs,
 * "terrain" repeats the "life" events while local packs draw the terrain,
 * "fade" measures coverage on a newly loaded wall,
 * "sky" checks coverage and direction of pack skies,
 * "items" checks both hands and edits the selected ZIP in place,
 * "uniforms" checks camera motion and a flash in the End,
 * "speed" measures frame time over natural terrain, "power" repeats it at 60 and 144 FPS,
 * "profile" correlates slow frames with JVM pauses and samples pass timings,
 * "reference" shoots the pack scene with every effect off,
 * so another shader mod can draw it.
 */
object WorldSmoke {
    private val part = System.getProperty("lv.worldTest")
    private val label = part + System.getProperty("lv.runSuffix").orEmpty()
    private var frames: ArrayList<Long>? = null
    private var profile: FrameProfile? = null
    private val deadline = System.nanoTime() + 240_000_000_000L
    private val shots = HashMap<String, IntArray>()
    private var shotWidth = 0
    private var ready: () -> Boolean = { true }
    private var busy = false
    private var stepDeadline = Long.MAX_VALUE
    private val script by lazy { steps().iterator() }

    fun tick(mc: Minecraft) {
        frames?.let {
            it.add(System.nanoTime())
            profile?.sample(it.size)
        }
        check(System.nanoTime() < deadline) { "WORLD TEST TIMEOUT ${WorldEffects.status} ${mc.gui.screen()}" }
        check(System.nanoTime() < stepDeadline) { "WORLD STEP TIMEOUT ${WorldEffects.status}" }
        // Opening a world renders loading frames from inside a step.
        if (busy || !ready()) return
        busy = true
        stepDeadline = System.nanoTime() + 60_000_000_000L
        if (script.hasNext()) ready = script.next()
        else {
            println("WORLD $part passed")
            ready = { false }
            stepDeadline = Long.MAX_VALUE
            mc.stop()
        }
        busy = false
    }

    private val mc get() = Minecraft.getInstance()
    private fun after(milliseconds: Long): () -> Boolean {
        val end = System.nanoTime() + milliseconds * 1_000_000
        return { System.nanoTime() > end }
    }
    private fun command(text: String) {
        val server = checkNotNull(mc.singleplayerServer)
        server.execute {
            val player = server.playerList.players.first()
            server.commands.performPrefixedCommand(player.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS), text)
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.select(source: String) {
        WorldEffects.choose(source)
        yield { WorldEffects.failure != null || source == "Off" && WorldEffects.status == "Off" || WorldEffects.status.startsWith("Active") }
        check(WorldEffects.failure == null) { WorldEffects.status }
        check(source == "Off" || WorldEffects.splitsWorld)
        yield(after(700))
        println("WORLD ${Preferences.label(source)} ${WorldEffects.status} casters=${WorldEffects.casters} gpu=${WorldEffects.gpuMs}ms")
        check(source == "Off" || WorldEffects.status.startsWith("Active")) { WorldEffects.status }
    }

    private suspend fun SequenceScope<() -> Boolean>.shoot(name: String) {
        var done = false
        Screenshot.takeScreenshot(mc.gameRenderer.mainRenderTarget()) { image: NativeImage ->
            image.use {
                shots[name] = it.pixels
                shotWidth = it.width
                val folder = Files.createDirectories(Path.of("../shots"))
                it.writeToFile(folder.resolve("$label-$name.png"))
            }
            done = true
        }
        yield { done }
    }

    /** Without the HUD and hand, whose skin is random. Compares with the shot an earlier run left. */
    private suspend fun SequenceScope<() -> Boolean>.shootScene(name: String) {
        val file = Path.of("../shots/$label-$name.png")
        val previous = if (Files.exists(file)) Files.readAllBytes(file) else null
        mc.gui.hud.toggle()
        yield(after(300))
        shoot(name)
        mc.gui.hud.toggle()
        previous?.let { resemble(name, "previous run", it) }
    }

    private fun resemble(name: String, reference: String) {
        val file = Path.of("../shots/$reference.png")
        if (Files.exists(file)) resemble(name, reference, Files.readAllBytes(file))
        else println("WORLD no $reference to compare with")
    }

    /** Reports the sky and the ground apart, because clouds move with the time since the start. */
    private fun resemble(name: String, reference: String, bytes: ByteArray) {
        val x = shots.getValue(name)
        val y = NativeImage.read(bytes).use { it.pixels }
        if (x.size != y.size) return println("WORLD $reference has another size")
        val horizon = x.size / shotWidth * 46 / 100 * shotWidth
        for ((part, range) in listOf("sky" to (0 until horizon), "ground" to (horizon until x.size))) {
            val differences = range.map { i ->
                listOf(16, 8, 0).maxOf { abs((x[i] shr it and 255) - (y[i] shr it and 255)) }
            }
            println("WORLD resemble $name | $reference | $part mean=%.2f over16=%.2f%%".format(java.util.Locale.ROOT,
                differences.average(), differences.count { it > 16 } * 100.0 / differences.size))
        }
    }

    /** Largest channel difference and share of differing pixels. */
    private fun compare(a: String, b: String): Pair<Int, Double> {
        val x = shots.getValue(a)
        val y = shots.getValue(b)
        check(x.size == y.size)
        var largest = 0
        var count = 0
        for (i in x.indices) {
            val d = listOf(16, 8, 0).maxOf { abs((x[i] shr it and 255) - (y[i] shr it and 255)) }
            if (d > 1) count++
            largest = maxOf(largest, d)
        }
        println("WORLD compare $a $b largest=$largest share=${count.toDouble() / x.size}")
        return largest to count.toDouble() / x.size
    }

    private fun luminance(shot: String, x: Double, y: Double, z: Double): Double {
        val camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState
        val p = Vector4f((x - camera.pos.x).toFloat(), (y - camera.pos.y).toFloat(), (z - camera.pos.z).toFloat(), 1f)
        Matrix4f(WorldEffects.levelProjection!!).mul(camera.viewRotationMatrix).transform(p)
        val pixels = shots.getValue(shot)
        val height = pixels.size / shotWidth
        val px = ((p.x / p.w + 1) / 2 * shotWidth).toInt()
        val py = ((1 - p.y / p.w) / 2 * height).toInt()
        check(p.w > 0 && px in 0 until shotWidth && py in 0 until height) { "Point is off screen" }
        return pixels[py * shotWidth + px].let { (it shr 16 and 255) * 0.3 + (it shr 8 and 255) * 0.6 + (it and 255) * 0.1 }
    }

    private suspend fun SequenceScope<() -> Boolean>.scene() {
        yield { mc.gui.overlay() == null && mc.gui.screen() != null }
        mc.options.pauseOnLostFocus = false
        mc.tutorial.setStep(TutorialSteps.NONE)
        mc.options.renderDistance().set(8)
        // Sodium starts with other defaults, which changes leaves and distant blocks.
        mc.options.textureFiltering().set(net.minecraft.client.TextureFilteringMethod.NONE)
        mc.options.cloudRange().set(128)
        val name = "lv-" + System.currentTimeMillis()
        val settings = LevelSettings(name, GameType.CREATIVE, LevelSettings.DifficultySettings.DEFAULT, true, WorldDataConfiguration.DEFAULT)
        mc.createWorldOpenFlows().createFreshLevel(name, settings, WorldOptions(42L, false, false),
            WorldPresets::createNormalWorldDimensions, TitleScreen())
        yield { mc.level != null && mc.gui.overlay() == null && mc.gameRenderer.gameRenderState().shouldRenderLevel }
        command("gamerule advance_time false")
        command("time set 6000")
        command("weather clear")
        command("tp @s 0.5 200 0.5 0 -60")
        yield(after(1500))
        command("fill -40 197 -40 40 199 40 white_concrete")
        command("fill 4 199 4 8 199 8 water")
        command("fill -6 200 6 -4 202 6 red_stained_glass")
        // Above the view, so only the light can see it.
        command("fill -2 212 4 2 212 8 stone")
        command("effect clear @s")
        command("tp @s 0.5 200 0.5 0 -60")
        yield(after(2500))
        command("tick freeze")
        command("tp @s 0.5 200 0.5 0 35")
        yield(after(3000))
    }

    private fun steps(): Sequence<() -> Boolean> = sequence {
        scene()
        when (part) {
            "image" -> image()
            "life" -> life()
            "items" -> items()
            "packs" -> packs()
            "terrain" -> terrain()
            "fade" -> fade()
            "sky" -> sky()
            "speed", "power", "profile" -> speed()
            "uniforms" -> uniforms()
            "reference" -> {
                packScene()
                yield(after(4000))
                shoot("plain")
                shootScene("scene")
                measure("pack scene")
            }
            else -> error("Unknown world test $part")
        }
        select("Off")
    }

    /** Count visible pixels on a new wall outside the 32-block transition zone. */
    private suspend fun SequenceScope<() -> Boolean>.fade() {
        val pack = Files.createTempFile(Path.of("."), "fade-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun shader(file: String, code: String) {
                    zip.putNextEntry(ZipEntry("shaders/$file"))
                    zip.write(("#version 120\n" + code).toByteArray())
                }
                shader("gbuffers_terrain.vsh", "void main() { gl_Position = ftransform(); }")
                shader("gbuffers_terrain.fsh", "void main() { gl_FragColor = vec4(1,0,1,1); }")
                shader("final.fsh", "uniform sampler2D colortex0; varying vec2 texcoord; " +
                    "void main() { gl_FragColor = texture2D(colortex0, texcoord); }")
            }
            mc.options.chunkSectionFadeInTime().set(1.0)
            // Build before the client loads these sections. Editing an already uploaded
            // empty section preserves its original upload time and skips the fade.
            command("forceload add 484 532 516 548")
            yield(after(2000))
            command("fill 488 224 542 512 239 542 stone")
            select("zip:" + pack.toAbsolutePath().normalize())
            check(WorldEffects.notes.isEmpty()) { WorldEffects.notes }
            command("gamemode spectator @s")
            command("tp @s 500.5 200 500.5 0 -35")
            yield { mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState.pos.x > 490 }
            // Readback returns the previous rendered frame on the first tick after teleport.
            yield(after(100))
            suspend fun SequenceScope<() -> Boolean>.coverage(name: String): Int {
                shoot(name)
                val pixels = shots.getValue(name)
                val height = pixels.size / shotWidth
                val count = (height * 2 / 5 * shotWidth until height * 3 / 5 * shotWidth).count { index ->
                    val rgb = pixels[index]
                    (rgb shr 16 and 255) > 180 && (rgb shr 8 and 255) < 30 && (rgb and 255) > 180
                }
                println("WORLD fade $name pixels=$count")
                return count
            }
            var early = 0
            for (i in 0..100) {
                early = coverage("early")
                if (early > 0) break
                yield(after(40))
            }
            yield(after(300))
            val middle = coverage("middle")
            yield(after(1200))
            val full = coverage("full")
            check(early > 0 && early < middle && middle < full) { "Wall coverage: $early $middle $full" }
        } finally {
            WorldEffects.choose("Off")
            Files.deleteIfExists(pack)
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.checkColor(name: String, expected: Int) {
        check(WorldEffects.status == "Active: final") { WorldEffects.status }
        shoot(name)
        val pixels = shots.getValue(name)
        // Sample away from the crosshair and hands. The vignette slightly darkens the scene.
        val rgb = pixels[pixels.size / shotWidth / 3 * shotWidth + shotWidth / 2] and 0xffffff
        println("WORLD $part $name rgb=${rgb.toString(16)}")
        check(listOf(0, 8, 16).all { abs((rgb shr it and 255) - (expected shr it and 255)) <= 16 })
    }

    /** A pack that paints each part of the sky in its own color. Any other color is a gap. */
    private suspend fun SequenceScope<() -> Boolean>.sky() {
        val pack = Files.createTempFile(Path.of("."), "sky-", ".zip")
        val vertex = "varying vec2 uv; void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }"
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun file(name: String, text: String) {
                    zip.putNextEntry(ZipEntry("shaders/$name"))
                    zip.write(text.toByteArray())
                }
                fun shader(name: String, code: String) = file(name, "#version 120\n$code")
                shader("gbuffers_skybasic.vsh", vertex)
                shader("gbuffers_skybasic.fsh", """uniform int renderStage;
                    void main() {
                        if (renderStage == MC_RENDER_STAGE_STARS) discard;
                        gl_FragColor = vec4(0.0, 1.0, 0.0, 1.0);
                    }""")
                // The game's clouds would show up as gaps.
                shader("gbuffers_clouds.fsh", "void main() { discard; gl_FragColor = vec4(1.0); }")
                shader("gbuffers_skytextured.vsh", vertex)
                shader("gbuffers_skytextured.fsh", """uniform int renderStage; uniform sampler2D tex; varying vec2 uv;
                    void main() {
                        vec3 c = vec3(0.0, 0.0, 1.0);
                        if (renderStage == MC_RENDER_STAGE_SUN) c = vec3(1.0, 0.0, 1.0);
                        if (renderStage == MC_RENDER_STAGE_MOON) c = vec3(0.0, 1.0, 1.0);
                        gl_FragColor = vec4(texture2D(tex, uv).a >= 0.0 ? c : vec3(0.0), 1.0);
                    }""")
                // The lower left corner repeats what is drawn where the uniforms put the sun and moon.
                shader("final.fsh", """const float sunPathRotation = -40.0;
                    uniform sampler2D colortex0; uniform mat4 gbufferProjection;
                    uniform vec3 sunPosition, moonPosition; varying vec2 texcoord;
                    vec3 at(vec3 p) { vec4 c = gbufferProjection * vec4(p, 1.0);
                        return c.w > 0.0 ? texture2D(colortex0, c.xy / c.w * 0.5 + 0.5).rgb : vec3(0.0); }
                    void main() {
                        gl_FragColor = texture2D(colortex0, texcoord);
                        if (texcoord.x < 0.2 && texcoord.y < 0.4 && texcoord.y > 0.2) gl_FragColor.rgb = at(sunPosition);
                        if (texcoord.x > 0.8 && texcoord.y < 0.4 && texcoord.y > 0.2) gl_FragColor.rgb = at(moonPosition);
                    }""")
                file("shaders.properties", "blend.gbuffers_skytextured=off")
            }
            fun pixel(shot: String, x: Double, y: Double): Int {
                val pixels = shots.getValue(shot)
                return pixels[(pixels.size / shotWidth * y).toInt() * shotWidth + (shotWidth * x).toInt()]
            }
            fun like(rgb: Int, expected: Int) = listOf(0, 8, 16).all { abs((rgb shr it and 255) - (expected shr it and 255)) < 90 }
            fun expect(shot: String, x: Double, y: Double, expected: Int) = pixel(shot, x, y).let {
                println("WORLD sky $shot rgb=${(it and 0xffffff).toString(16)}")
                check(like(it, expected)) { "$shot: ${it.toUInt().toString(16)}" }
            }
            mc.options.cloudStatus().set(net.minecraft.client.CloudStatus.FANCY)
            command("gamemode spectator @s")
            // The game's improved transparency does not pass validation by itself.
            for (improved in listOfNotNull(false, true.takeIf { System.getenv("VK_INSTANCE_LAYERS") == null })) {
                mc.options.improvedTransparency().set(improved)
                command("time set 6000")
                command("tp @s 0.5 300 0.5 180 0")
                yield(after(1500))
                select("zip:" + pack.toAbsolutePath().normalize())
                check(WorldEffects.notes.isEmpty()) { WorldEffects.notes }
                shoot("horizon-$improved")
                val pixels = shots.getValue("horizon-$improved")
                val rows = pixels.size / shotWidth * 7 / 10 * shotWidth
                val gaps = (0 until rows).count { !like(pixels[it], 0x00ff00) && it % shotWidth in shotWidth / 4 until shotWidth * 3 / 4 }
                println("WORLD sky gaps=$gaps of $rows")
                check(gaps == 0) { "Sky gaps: $gaps" }
            }
            mc.options.improvedTransparency().set(false)
            // The tilted path keeps the sun 50 degrees above the southern horizon.
            command("tp @s 0.5 300 0.5 0 -50")
            yield(after(1500))
            shoot("sun")
            expect("sun", 0.1, 0.7, 0xff00ff)
            command("time set 18000")
            yield(after(1500))
            shoot("moon")
            expect("moon", 0.9, 0.7, 0x00ffff)
            // Blocks stay in front of the sky.
            command("gamemode creative @s")
            command("tp @s 0.5 200 0.5 180 60")
            yield(after(1500))
            shoot("ground")
            check(!like(pixel("ground", 0.5, 0.3), 0x00ff00)) { "The sky covers blocks" }
            command("gamemode spectator @s")
            command("execute in minecraft:the_end run tp @s 0.5 300 0.5 0 -40")
            yield { mc.level?.dimension()?.identifier()?.path == "the_end" && mc.gui.screen() == null }
            yield { WorldEffects.loaded }
            yield(after(2000))
            shoot("end")
            expect("end", 0.5, 0.3, 0x0000ff)
        } finally {
            WorldEffects.choose("Off")
            Files.deleteIfExists(pack)
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.items() {
        val pack = Files.createTempFile(Path.of("."), "held-", ".zip")
        fun save(items: String?) {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                zip.putNextEntry(ZipEntry("shaders/final.fsh"))
                zip.write("""#version 120
                    uniform int heldItemId, heldItemId2;
                    void main() {
                        vec3 c = vec3(0.0);
                        if (heldItemId == 17 && heldItemId2 == 42) c = vec3(1.0, 0.0, 0.0);
                        if (heldItemId == -1 && heldItemId2 == -1) c = vec3(0.0, 1.0, 0.0);
                        if (heldItemId == 0 && heldItemId2 == 0) c = vec3(0.0, 0.0, 1.0);
                        gl_FragColor = vec4(c, 1.0);
                    }""".trimIndent().toByteArray())
                if (items != null) {
                    zip.putNextEntry(ZipEntry("shaders/item.properties"))
                    zip.write(items.toByteArray())
                }
            }
        }
        suspend fun SequenceScope<() -> Boolean>.verify(name: String, color: Int) {
            yield { WorldEffects.loaded }
            yield(after(300))
            checkColor(name, color)
        }
        try {
            command("item replace entity @s weapon.mainhand with torch")
            command("item replace entity @s weapon.offhand with stick")
            save("item.17=torch\nitem.42=minecraft:stick")
            select("zip:" + pack.toAbsolutePath().normalize())
            verify("mapped", 0xff0000)
            command("item replace entity @s weapon.offhand with air")
            save("item.7=stone")
            yield { !WorldEffects.loaded }
            verify("unmapped", 0x00ff00)
            // A failed load must not stop the watch. Expect one error in the log.
            Files.writeString(pack, "incomplete ZIP")
            yield { WorldEffects.failure != null }
            check(!WorldEffects.splitsWorld)
            save(null)
            verify("absent", 0x0000ff)
        } finally {
            Files.deleteIfExists(pack)
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.image() {
        if (!Client.timing) Client.toggle()
        for (improved in listOf(false, true)) {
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
            check(luminance("$mode-depth", 0.5, 200.0, 2.5) > luminance("$mode-depth", 0.5, 200.0, 20.0) + 10) { "Depth is flat" }
            select("Sunlight")
            check(WorldEffects.casters > 0 == WorldEffects.shadows)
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

    private suspend fun SequenceScope<() -> Boolean>.life() {
        select("Sunlight")
        fun healthy(event: String) {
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
        // Leave with an effect running, so shutdown releases live objects.
        select("Sunlight")
        ready = { false }
        println("WORLD life passed")
        mc.stop()
        yield { false }
    }

    /** Read a diagnostic pack on the first frame of a camera change and while facing an End flash. */
    private suspend fun SequenceScope<() -> Boolean>.uniforms() {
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

    /** Resize, reload, both dimensions and shutdown with packs that own terrain passes. */
    private suspend fun SequenceScope<() -> Boolean>.terrain() {
        val packs = listOf("bsl-shaders", "complementary-reimagined").map { Path.of("../packs/$it.zip") }
        check(packs.all(Files::exists)) { "Place packs in .tmp/packs" }
        packScene()
        for (pack in packs) {
            WorldEffects.choose("zip:" + pack.toAbsolutePath().normalize())
            suspend fun SequenceScope<() -> Boolean>.healthy(event: String) {
                yield { WorldEffects.status.let { !it.startsWith("Waiting") && !it.startsWith("Preparing") } }
                yield(after(600))
                println("WORLD $event ${WorldEffects.status} ${mc.window.width}x${mc.window.height}")
                check(WorldEffects.status.startsWith("Active")) { "$event: ${WorldEffects.status}" }
            }
            healthy("select")
            for ((w, h) in listOf(1100 to 620, 854 to 480)) {
                SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
                yield(after(600))
                healthy("resize")
            }
            var loaded = false
            mc.reloadResourcePacks().thenRun { loaded = true }
            yield { loaded && mc.gui.overlay() == null }
            healthy("reload")
            for (dimension in listOf("the_nether", "overworld")) {
                command("execute in minecraft:$dimension run tp @s 0.5 200 0.5")
                yield { mc.level?.dimension()?.identifier()?.path == dimension && mc.gui.screen() == null }
                healthy(dimension)
            }
            for (fancy in listOf(true, false)) {
                mc.options.improvedTransparency().set(fancy)
                healthy("improved transparency $fancy")
                shoot("${pack.fileName.toString().removeSuffix(".zip")}-$fancy")
            }
        }
        // A torch in either hand lights the ground at night.
        command("time set 18000")
        for (pack in packs) {
            val name = pack.fileName.toString().removeSuffix(".zip")
            WorldEffects.choose("zip:" + pack.toAbsolutePath().normalize())
            yield { WorldEffects.status.let { !it.startsWith("Waiting") && !it.startsWith("Preparing") } }
            val light = listOf("none" to "", "main" to "weapon.mainhand", "off" to "weapon.offhand").map { (hand, slot) ->
                command("clear @s")
                if (slot.isNotEmpty()) command("item replace entity @s $slot with torch")
                yield(after(2500))
                shoot("$name-torch-$hand")
                // Packs fade held light by two levels per block, so measure close to the player.
                luminance("$name-torch-$hand", 0.5, 200.0, 3.5)
            }
            println("WORLD $name torch $light")
            check(light.drop(1).all { it > light[0] * 1.2 }) { "$name ignores held light: $light" }
        }
        // Leave while a pack draws the terrain.
        ready = { false }
        println("WORLD terrain passed")
        mc.stop()
        yield { false }
    }

    /** Use the tracker directly for 144 Hz, between two steps of the options slider. */
    private suspend fun SequenceScope<() -> Boolean>.measure(name: String, limit: Int = 260) {
        mc.options.enableVsync().set(false)
        mc.framerateLimitTracker.framerateLimit = limit
        mc.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED)
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1920, 1080)
        if (part == "profile" && name != "warm-up") profile = FrameProfile()
        System.gc()
        val heap = Runtime.getRuntime().let { it.totalMemory() - it.freeMemory() } shr 20
        yield(after(2500))
        check(mc.framerateLimitTracker.framerateLimit == limit)
        println("WORLD begin $name heap=${heap}MB startMs=${System.currentTimeMillis()}")
        frames = ArrayList(20_000)
        yield(after(5000))
        val end = System.currentTimeMillis()
        profile?.report(name, frames!!)
        profile = null
        val times = frames!!.zipWithNext { a, b -> (b - a) / 1e6 }.sorted()
        frames = null
        check(times.size > 60) { "Too few frames: ${times.size}" }
        println("WORLD speed $name ${mc.window.width}x${mc.window.height} frames=${times.size} endMs=$end " +
            "mean=%.3f median=%.3f p95=%.3f p99=%.3f ms gpu=%.3f".format(java.util.Locale.ROOT, times.average(),
                times[times.size / 2], times[times.size * 95 / 100], times[times.size * 99 / 100], WorldEffects.gpuMs))
    }

    /** Hovers above natural terrain. A creative player on foot falls out of the scene. */
    private suspend fun SequenceScope<() -> Boolean>.overlook(x: Int, z: Int) {
        command("gamemode spectator @s")
        command("tp @s $x.5 130 $z.5 0 20")
        yield(after(6000))
        check(abs(mc.player!!.y - 130) < 0.1) { "The player left the viewpoint: ${mc.player!!.y}" }
    }

    private suspend fun SequenceScope<() -> Boolean>.speed() {
        command("tick unfreeze")
        overlook(1500, -1500)
        yield(after(20_000))
        command("tick freeze")
        yield { mc.levelRenderer.hasRenderedAllSections() }
        measure("warm-up")
        shoot("terrain")
        println("WORLD chunks ${mc.level!!.chunkSource.loadedChunksCount} at ${mc.player!!.position()}")
        val packs = listOf("bsl-shaders", "complementary-reimagined")
            .map { "zip:" + Path.of("../packs/$it.zip").toAbsolutePath().normalize() }
        if (part == "profile") {
            if (Client.timing) Client.toggle()
            for (round in 0..4) {
                if (round == 3) Client.toggle()
                for (source in packs) {
                    select(source)
                    measure("${Preferences.label(source)} round $round")
                }
            }
            Client.toggle()
            return
        }
        if (part == "power") {
            check(!Client.timing) { "Disable Frame timing before measuring GPU load" }
            for (source in listOf("Off", "Sunlight") + packs) {
                select(source)
                check(WorldEffects.notes.none { it.startsWith("gbuffers_") }) { WorldEffects.notes }
                for (limit in listOf(60, 144)) measure("${Preferences.label(source)} cap $limit", limit)
            }
            return
        }
        if ("iris" in label) return repeat(3) { measure("Off round $it") }
        // The order repeats, so drift during the run shows up as a difference between rounds.
        repeat(2) { round ->
            for (source in listOf("Off", "Sunlight") + packs) {
                select(source)
                measure("${Preferences.label(source)} round $round")
            }
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.packScene() {
        // Low sun, sky, foliage and depth variation exercise more of a pack than the flat comparison scene.
        command("tick unfreeze")
        command("time set 1500")
        command("fill -40 199 -40 40 199 40 grass_block replace white_concrete")
        // The game picks a random height and crown for its own trees, which would differ in every run.
        for ((x, z) in listOf(-9 to 14, -2 to 20, 9 to 17)) {
            val leaves = "oak_leaves[persistent=true]"
            command("fill ${x - 2} 202 ${z - 2} ${x + 2} 203 ${z + 2} $leaves")
            command("fill ${x - 1} 204 ${z - 1} ${x + 1} 204 ${z + 1} $leaves")
            command("fill ${x - 1} 205 $z ${x + 1} 205 $z $leaves")
            command("fill $x 205 ${z - 1} $x 205 ${z + 1} $leaves")
            command("fill $x 200 $z $x 204 $z oak_log")
        }
        command("fill -14 200 10 -11 204 10 stone_bricks")
        command("tp @s 0.5 200 0.5 0 5")
        yield(after(3000))
        command("tick freeze")
        yield(after(500))
    }

    private suspend fun SequenceScope<() -> Boolean>.packs() {
        if (!Client.timing) Client.toggle()
        packScene()
        shoot("vanilla")
        select("Sunlight")
        shoot("sunlight")
        val folder = Path.of("../packs")
        check(Files.isDirectory(folder)) { "Place packs in .tmp/packs" }
        val packs = Files.list(folder).use { it.filter { p -> p.toString().endsWith(".zip") }.sorted().toList() }
        for (pack in packs) {
            val name = pack.fileName.toString().removeSuffix(".zip")
            WorldEffects.choose("zip:" + pack.toAbsolutePath().normalize())
            yield { WorldEffects.status.let { !it.startsWith("Waiting") && !it.startsWith("Preparing") } }
            // As long as the reference part waits, so slow adaptation has settled alike.
            yield(after(4000))
            println("WORLD $name ${WorldEffects.status} casters=${WorldEffects.casters} gpu=${WorldEffects.gpuMs}ms notes=${WorldEffects.notes}")
            if (WorldEffects.status.startsWith("Active")) {
                shoot(name)
                shootScene("$name-scene")
                resemble("$name-scene", "reference-iris-$name-scene")
            }
        }
    }
}
