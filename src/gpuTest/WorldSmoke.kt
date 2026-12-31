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
 * "motion" moves the last frame along the motion image and compares it with the next one,
 * "kernels" checks 3D and integer images, raw volumes and buffer sizes,
 * "lights" runs Photon with and without colored lights across dimensions, resize and reload,
 * "compute" checks shared memory, storage buffers, atomics and setup across resize and reload,
 * "uniforms" checks camera motion and a flash in the End,
 * "features" checks entities, block entities, the hand and their shadows,
 * "cast" shoots them with every local pack,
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

    val batchSizes = java.util.concurrent.atomic.AtomicInteger()
    var largestBatch = 0
    data class DrawCounts(var calls: Int = 0, var indices: Int = 0) {
        fun add(count: Int) {
            calls++
            indices += count
        }

        override fun toString() = "$calls/$indices"
    }

    var prepared = DrawCounts()
    var replayed = DrawCounts()
    var objects = 0

    fun tick(mc: Minecraft) {
        frames?.let {
            it.add(System.nanoTime())
            profile?.sample(it.size)
            if (part == "speed" && "iris-" in label) IrisTimes.frame(it.size)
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

    private fun luminance(shot: String, x: Double, y: Double, z: Double) = shots.getValue(shot)[index(x, y, z)]
        .let { (it shr 16 and 255) * 0.3 + (it shr 8 and 255) * 0.6 + (it and 255) * 0.1 }

    /** Pixel that shows a point of the world. */
    private fun index(x: Double, y: Double, z: Double): Int {
        val camera = mc.gameRenderer.gameRenderState().levelRenderState.cameraRenderState
        val p = Vector4f((x - camera.pos.x).toFloat(), (y - camera.pos.y).toFloat(), (z - camera.pos.z).toFloat(), 1f)
        Matrix4f(WorldEffects.levelProjection!!).mul(camera.viewRotationMatrix).transform(p)
        val height = shots.values.last().size / shotWidth
        val px = ((p.x / p.w + 1) / 2 * shotWidth).toInt()
        val py = ((1 - p.y / p.w) / 2 * height).toInt()
        check(p.w > 0 && px in 0 until shotWidth && py in 0 until height) { "Point is off screen" }
        return py * shotWidth + px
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
        if (label.endsWith("-sodium") || label.endsWith("-base")) {
            val sodium = net.fabricmc.loader.api.FabricLoader.getInstance().isModLoaded("sodium")
            check(sodium == label.endsWith("-sodium")) { "Unexpected Sodium configuration: $label" }
            if (part == "life") {
                check(Walls.supported == !sodium && Optimizations.poses == !sodium && Optimizations.chunkBudget == !sodium)
                check(Optimizations.localChunks == !sodium && Optimizations.sectionGrid == !sodium)
                val workers = Thread.getAllStackTraces().keys.filter { it.name.startsWith("Worker-Main") }.map { it.priority }
                check(workers.isNotEmpty() && workers.all { it == if (sodium) 5 else 3 }) { "Worker priorities $workers" }
            }
        }
        when (part) {
            "bench", "walls", "poses" -> bench()
            "grid" -> grid()
            "stalls" -> stalls()
            "batches" -> batches()
            "image" -> image()
            "life" -> life()
            "compute" -> compute()
            "kernels" -> kernels()
            "lights" -> lights()
            "rays" -> rays()
            "rtx" -> rtx()
            "rtxload" -> rtxLoad()
            "rtxlook" -> rtxLook()
            "pack" -> pack()
            "packlook" -> packLook()
            "packspeed" -> packSpeed()
            "fsr" -> fsr()
            "smaa" -> smaa()
            "taa" -> taa()
            "motion" -> motion()
            "gtao" -> gtao()
            "hdr" -> hdr()
            "voxels" -> lights(voxels = true)
            "items" -> items()
            "packs" -> packs()
            "terrain" -> terrain()
            "fade" -> fade()
            "materials" -> materials()
            "sky" -> sky()
            "features" -> features()
            "cast" -> cast()
            "speed", "power", "profile", "stalls" -> speed()
            "uniforms" -> uniforms()
            "reference" -> {
                packScene()
                yield(after(4000))
                shoot("plain")
                shootScene("scene")
                castScene()
                yield(after(3000))
                castShots("cast") {}
                // Last, because it changes the size of the window.
                measure("pack scene")
            }
            else -> error("Unknown world test $part")
        }
        select("Off")
    }

    private suspend fun SequenceScope<() -> Boolean>.checkBatches(effect: String) {
        val types = listOf("chest", "oak_sign", "ender_chest", "red_shulker_box", "white_banner", "bell", "decorated_pot")
        for (scene in types.map { listOf(it) } + listOf(types)) {
            var single = DrawCounts()
            var replay = DrawCounts()
            for (size in listOf(1, 13)) {
                command("fill -6 200 11 6 200 23 air")
                for ((row, type) in scene.withIndex()) {
                    val z = 11 + row * 2
                    // Sign boards belong to terrain. Only the glyphs go through the dispatcher.
                    val block = if (type == "oak_sign")
                        """oak_sign[rotation=8]{front_text:{messages:["BATCH","","",""]}}""" else type
                    command("fill -6 200 $z ${size - 7} 200 $z $block")
                }
                yield(after(900))
                objects = 0
                prepared = DrawCounts()
                replayed = DrawCounts()
                yield { true }
                val sample = "$effect ${scene.joinToString()} size=$size objects=$objects prepared=$prepared replayed=$replayed"
                println("WORLD batches $sample")
                check(objects == scene.size * size && prepared.indices > 0) { sample }
                // Text stays with the game. The pack has no shadow pass and Sunlight has no block program.
                val expectReplay = effect != "Off" && scene.any { it != "oak_sign" }
                check((replayed.indices > 0) == expectReplay) { sample }
                if (size == 1) {
                    single = prepared.copy()
                    replay = replayed.copy()
                } else {
                    check(prepared.calls == single.calls && prepared.indices == single.indices * size) { sample }
                    check(replayed.calls == replay.calls && replayed.indices == replay.indices * size) { sample }
                }
            }
        }
    }

    /** Check the game's grouping and frustum rejection before considering a second batcher. */
    private suspend fun SequenceScope<() -> Boolean>.batches() {
        select("Off")
        command("gamemode spectator @s")
        command("tp @s 0.5 206 0.5 0 15")
        yield(after(2000))
        mc.gui.hud.toggle()
        checkBatches("Off")
        select("Sunlight")
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
        yield(after(1000))
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
        checkBatches("Sunlight")
        val pack = Files.createTempFile(Path.of("."), "batches-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun file(name: String, code: String) {
                    zip.putNextEntry(ZipEntry("shaders/$name"))
                    zip.write(code.toByteArray())
                }
                file("gbuffers_terrain.vsh", "#version 120\nvoid main(){gl_Position=ftransform();}")
                file("gbuffers_terrain.fsh", "#version 120\nvoid main(){gl_FragColor=vec4(0.5);}")
                file("gbuffers_block.vsh", "#version 120\nvoid main(){gl_Position=ftransform();}")
                file("gbuffers_block.fsh", "#version 120\nvoid main(){gl_FragColor=vec4(0.,1.,0.,1.);}")
                file("final.fsh", "#version 120\nuniform sampler2D colortex0; varying vec2 texcoord; " +
                    "void main(){gl_FragColor=texture2D(colortex0,texcoord);}")
            }
            select("zip:" + pack.toAbsolutePath().normalize())
            checkBatches("Pack")
            select("Off")
        } finally {
            Files.deleteIfExists(pack)
        }
        mc.particleEngine.clearParticles()
        largestBatch = 0
        for (z in listOf(-14.0, 14.0)) repeat(512) {
            checkNotNull(mc.particleEngine.createParticle(net.minecraft.core.particles.ParticleTypes.FLAME,
                0.5, 203.0, z, 0.0, 0.0, 0.0)).lifetime = 500
        }
        mc.particleEngine.tick()
        yield(after(500))
        println("WORLD particles front=512 back=512 largestBatch=$largestBatch")
        check(largestBatch == 512)
    }

    /** Pack changes must remap existing meshes, including fluid and translucent faces. */
    private suspend fun SequenceScope<() -> Boolean>.materials() {
        mc.options.improvedTransparency().set(false)
        command("tick unfreeze")
        command("tp @s 0.5 200 0.5 0 10")
        yield(after(1600))
        command("tick freeze")
        val pack = Files.createTempFile(Path.of("."), "materials-", ".zip")
        try {
            for (swap in listOf(false, true)) {
                ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                    fun file(name: String, code: String) {
                        zip.putNextEntry(ZipEntry("shaders/$name"))
                        zip.write(code.toByteArray())
                    }
                    val floor = if (swap) 72 else 71
                    val glass = if (swap) 71 else 72
                    file("block.properties", "block.$floor=white_concrete\nblock.$glass=red_stained_glass\nblock.73=water")
                    for (name in listOf("gbuffers_terrain", "gbuffers_water")) {
                        file("$name.vsh", "#version 120\nattribute vec4 mc_Entity; varying float id; " +
                            "void main(){ id=mc_Entity.x; gl_Position=ftransform(); }")
                        file("$name.fsh", "#version 120\nvarying float id; void main(){ " +
                            "gl_FragColor=vec4(abs(id-71.)<0.1?1.:0.,abs(id-72.)<0.1?1.:0.,abs(id-73.)<0.1?1.:0.,1.); }")
                    }
                    file("final.fsh", "#version 120\nuniform sampler2D colortex0; varying vec2 texcoord; " +
                        "void main(){gl_FragColor=texture2D(colortex0,texcoord);}")
                }
                select("zip:" + pack.toAbsolutePath().normalize())
                val name = if (swap) "swapped" else "first"
                shoot(name)
                val pixels = shots.getValue(name)
                fun rgb(x: Double, y: Double, z: Double) = pixels[index(x, y, z)] and 0xffffff
                val floor = rgb(0.5, 200.0, 5.0)
                val glass = rgb(-4.5, 201.0, 6.0)
                val water = rgb(5.5, 199.9, 6.0)
                println("WORLD materials $name floor=%06x glass=%06x water=%06x".format(floor, glass, water))
                // Translucent draws can attenuate the primary color slightly.
                fun matches(rgb: Int, expected: Int) = listOf(0, 8, 16).all {
                    abs((rgb shr it and 255) - (expected shr it and 255)) < 12
                }
                check(matches(floor, if (swap) 0x00ff00 else 0xff0000))
                check(matches(glass, if (swap) 0xff0000 else 0x00ff00))
                check(matches(water, 0x0000ff))
            }
        } finally {
            WorldEffects.choose("Off")
            Files.deleteIfExists(pack)
        }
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

    private suspend fun SequenceScope<() -> Boolean>.compute() {
        val pack = Files.createTempFile(Path.of("."), "dispatch-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun file(name: String, text: String) {
                    zip.putNextEntry(ZipEntry("shaders/$name"))
                    zip.write(text.toByteArray())
                }
                file("shaders.properties", "bufferObject.0 = 256\nbufferObject.1 = 16")
                val runs = "layout(std430, binding=1) buffer Runs { uint runs[]; };"
                file("setup.csh", """
                    layout(local_size_x=1) in;
                    const ivec3 workGroups = ivec3(1,1,1);
                    $runs
                    void main() { atomicAdd(runs[0], 1u); }
                """)
                val buffer = "layout(std430, binding=0) buffer Data { uint value[64]; };"
                file("composite.csh", """
                    layout(local_size_x=64) in;
                    const ivec3 workGroups = ivec3(1,1,1);
                    $buffer
                    $runs
                    layout(r32ui) uniform uimage2D colorimg2;
                    shared uint count;
                    void main() {
                        imageAtomicAdd(colorimg2, ivec2(0), 1u);
                        // Far outside the buffer. The driver must drop these.
                        runs[50000000u + gl_LocalInvocationIndex * 4096u] = 7u;
                        if (gl_LocalInvocationIndex == 0u) count = 0u;
                        barrier();
                        atomicAdd(count, 1u);
                        barrier();
                        value[gl_LocalInvocationIndex] = count;
                    }
                """)
                file("composite_a.csh", """
                    layout(local_size_x=8,local_size_y=8) in;
                    const vec2 workGroupsRender = vec2(1.0);
                    $buffer
                    $runs
                    layout(r32ui) uniform readonly uimage2D colorimg2;
                    layout(rgba8) uniform writeonly image2D colorimg0;
                    layout(rgba8) uniform writeonly image2D colorimg1;
                    uniform float viewWidth;
                    void main() {
                        ivec2 p = ivec2(gl_GlobalInvocationID.xy);
                        if (any(greaterThanEqual(p, imageSize(colorimg0)))) return;
                        imageStore(colorimg0,p,vec4(float(value[p.x%64])/64.0,0.0,0.0,1.0));
                        // Setup ran once since the buffers were cleared, and every atomic of this frame arrived.
                        bool exact = runs[0] == 1u && imageLoad(colorimg2, ivec2(0)).r == 64u;
                        imageStore(colorimg1,p,vec4(0.0,float(p.x)/viewWidth,exact ? 0.25 : 1.0,0.0));
                    }
                """)
                file("final.fsh", """
                    uniform sampler2D colortex0, colortex1;
                    varying vec2 texcoord;
                    void main(){ gl_FragColor = texture2D(colortex0,texcoord) + texture2D(colortex1,texcoord); }
                """)
            }
            select("zip:" + pack.toAbsolutePath().normalize())
            suspend fun SequenceScope<() -> Boolean>.verify(name: String) {
                shoot(name)
                val pixels = shots.getValue(name)
                for (dx in listOf(-40, 40)) {
                    val p = pixels[pixels.size / shotWidth / 2 * shotWidth + shotWidth / 2 + dx]
                    println("WORLD $name $dx ${p.toUInt().toString(16)}")
                    check((p shr 16 and 255) > 248 && abs((p shr 8 and 255) - (128 + dx * 255 / shotWidth)) < 6 &&
                        (p and 255) in 60..68) { "$name failed at $dx: ${p.toUInt().toString(16)}" }
                }
            }
            verify("dispatch")
            for ((w, h) in listOf(640 to 480, 854 to 480)) {
                SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
                yield(after(600))
                check(mc.window.width == w && mc.window.height == h) { "Window did not resize" }
                verify("dispatch-$w")
            }
            var loaded = false
            mc.reloadResourcePacks().thenRun { loaded = true }
            yield { loaded && mc.gui.overlay() == null }
            yield { WorldEffects.status.startsWith("Active") }
            yield(after(300))
            verify("dispatch-reload")
            select("Off")
        } finally { Files.deleteIfExists(pack) }
    }

    private suspend fun SequenceScope<() -> Boolean>.kernels() {
        val pack = Files.createTempFile(Path.of("."), "volume-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun file(name: String, text: String) {
                    zip.putNextEntry(ZipEntry("shaders/$name"))
                    zip.write(text.toByteArray())
                }
                file("shaders.properties", """
                    image.field = density rgba rgba8 unsigned_byte true false 8 8 8
                    image.ids = id_sampler red_integer r8ui unsigned_byte true false 4 5 6
                    image.table = table_sampler rgba rgba16f half_float false false 3 2
                    texture.composite.ramp2d = ramp.dat TEXTURE_2D R8 4 2 RED UNSIGNED_BYTE
                    texture.composite.colortex5 = ramp.dat TEXTURE_3D R8 2 2 2 RED UNSIGNED_BYTE
                    texture.composite.colortex6.1 = edge.dat TEXTURE_3D R8 2 2 2 RED UNSIGNED_BYTE
                    size.buffer.colortex2 = 0.5 0.25
                    size.buffer.colortex3 = 40 30
                """.trimIndent())
                file("edge.dat.mcmeta", """{ "texture": { "blur": false, "clamp": true } }""")
                zip.putNextEntry(ZipEntry("shaders/edge.dat"))
                zip.write(byteArrayOf(0, 0, 0, 0, -128, -128, -128, -128))
                // Written once and kept. The other images are cleared every frame.
                file("setup.csh", """
                    layout(local_size_x=3) in;
                    const ivec3 workGroups = ivec3(1);
                    writeonly uniform image2D table;
                    void main() { imageStore(table, ivec2(gl_LocalInvocationID.x, 1), vec4(gl_LocalInvocationID.x * 100.0)); }
                """)
                // An integer image written by a vertex shader, through a function parameter.
                file("deferred1.vsh", """
                    writeonly uniform uimage3D ids;
                    void put(writeonly uimage3D target, uint id) { imageStore(target, ivec3(3, 4, 5), uvec4(id)); }
                    void main() { gl_Position = ftransform(); put(ids, 200u); }
                """)
                file("deferred1.fsh", """
                    /* RENDERTARGETS: 2 */
                    void main() { gl_FragData[0] = vec4(gl_FragCoord.xy, 0.0, 1.0); }
                """)
                file("deferred2.fsh", """
                    /* RENDERTARGETS: 3 */
                    void main() { gl_FragData[0] = vec4(1.0); }
                """)
                zip.putNextEntry(ZipEntry("shaders/ramp.dat"))
                zip.write(byteArrayOf(0, 0, 0, 0, -128, -128, -128, -128))
                file("deferred.csh", """
                    layout(local_size_x=4,local_size_y=4,local_size_z=4) in;
                    const ivec3 workGroups = ivec3(2,2,2);
                    layout(rgba8) uniform writeonly image3D field;
                    void main() {
                        vec3 v = vec3(gl_GlobalInvocationID) / 7.0;
                        imageStore(field, ivec3(gl_GlobalInvocationID), vec4(v,1.0));
                    }
                """)
                file("composite.csh", """
                    layout(local_size_x=8,local_size_y=8) in;
                    const vec2 workGroupsRender = vec2(1.0);
                    layout(rgba8) uniform writeonly image2D colorimg0;
                    uniform sampler3D density;
                    uniform sampler3D colortex5;
                    uniform sampler3D colortex6;
                    uniform usampler3D id_sampler;
                    uniform sampler2D table_sampler, ramp2d;
                    uniform sampler2D colortex2, colortex3;
                    uniform float viewWidth, viewHeight;
                    void main() {
                        vec4 v = texture(density,vec3(1.0,0.0,0.5));
                        v.g = texture(colortex5,vec3(0.5)).r;
                        // One failed check turns one bit of the blue channel on.
                        int bad = 0;
                        if (texelFetch(id_sampler, ivec3(3,4,5), 0).r != 200u) bad |= 1;
                        if (texelFetch(id_sampler, ivec3(3,4,4), 0).r != 0u) bad |= 2;
                        if (texelFetch(table_sampler, ivec2(2,1), 0).r != 200.0) bad |= 4;
                        // Without a filtering file a volume repeats on every axis.
                        if (texture(colortex5, vec3(0.5,0.5,1.25)).r > 0.01) bad |= 8;
                        if (texture(colortex6, vec3(0.5,0.5,1.25)).r < 0.49) bad |= 16;
                        if (texture(colortex6, vec3(0.5,0.5,0.45)).r > 0.01) bad |= 32;
                        ivec2 part = ivec2(viewWidth * 0.5, viewHeight * 0.25);
                        if (textureSize(colortex2, 0) != part || textureSize(colortex3, 0) != ivec2(40, 30)) bad |= 64;
                        if (abs(texelFetch(ramp2d, ivec2(1,1), 0).r - 0.502) > 0.01) bad |= 128;
                        if (bad != 0) v = vec4(0.0, 0.0, float(bad) / 255.0, 1.0);
                        imageStore(colorimg0,ivec2(gl_GlobalInvocationID.xy),v);
                    }
                """)
                file("final.fsh", "uniform sampler2D colortex0; void main(){gl_FragColor=texture2D(colortex0,vec2(0.5));}")
            }
            select("zip:" + pack.toAbsolutePath().normalize())
            shoot("volume")
            // Sample beside the crosshair and away from the corner vignette.
            val pixels = shots.getValue("volume")
            val center = pixels.size / shotWidth / 2 * shotWidth + shotWidth / 2
            for (dy in -16..16) for (dx in -56..-24) {
                val pixel = pixels[center + dy * shotWidth + dx]
                check((pixel shr 16 and 255) > 248 && (pixel shr 8 and 255) in 60..68 && (pixel and 255) in 124..132) {
                    "Volume interpolation failed at $dx,$dy: ${pixel.toUInt().toString(16)}"
                }
            }
            select("Off")
        } finally { Files.deleteIfExists(pack) }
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

    private suspend fun SequenceScope<() -> Boolean>.life() {
        WorldEffects.choose("Sunlight")
        Preferences.save("@quality", "performance")
        Preferences.save("@limit", "60")
        select("Sunlight")
        check(mc.framerateLimitTracker.framerateLimit <= 60)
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

    /** Hardware rays: exact block and slab shadows, world edits, then resize, reload and FSR. */
    private suspend fun SequenceScope<() -> Boolean>.rtx() {
        packScene()
        command("fill 4 200 3 4 200 6 smooth_stone_slab")
        command("fill 4 200 7 4 200 9 stone")
        yield(after(1500))
        if (SodiumSupport.enabled) {
            // Refused with a reason, and the game's own image stays.
            WorldEffects.choose("RTX")
            yield { WorldEffects.failure != null }
            println("WORLD rtx with Sodium: ${WorldEffects.failure}")
            return
        }
        check(WorldEffects.canTraceHardware)
        if (!Client.timing) Client.toggle()
        Preferences.save("@fsr", "Off")
        fun light(shot: String, x: Double, z: Double) = (shots.getValue(shot)[index(x, 200.0, z)] shr 8) and 255
        suspend fun SequenceScope<() -> Boolean>.mode(name: String, shot: String) {
            select(name)
            yield(after(2000))
            println("WORLD rtx $shot gpu=${WorldEffects.gpuMs}ms sections=${WorldEffects.raySections} bytes=${WorldEffects.rayBytes} ${WorldEffects.passTimes()}")
            shoot(shot)
            for ((x, z) in listOf(3.6 to 4.5, 2.9 to 4.5, 2.8 to 8.5, 2.2 to 8.5)) println("WORLD rtx $shot $x,$z ${light(shot, x, z)}")
        }
        mode("Sunlight", "raster")
        mode("RTX", "rtx")
        check(WorldEffects.raySections > 20)
        check(light("rtx", 3.6, 4.5) + 12 < light("rtx", 2.9, 4.5)) { "No slab shadow, or too long" }
        check(light("rtx", 2.8, 8.5) + 12 < light("rtx", 2.2, 8.5)) { "No block shadow, or too long" }
        // The structure of an edited section must follow the edit.
        command("fill 4 200 3 4 200 9 air")
        yield(after(2000))
        shoot("removed")
        check(light("removed", 2.8, 8.5) > light("rtx", 2.8, 8.5) + 12) { "The shadow of a removed block remains" }
        check(WorldEffects.rayFaces in 1..200) { "Expected only the player in the ray scene, got ${WorldEffects.rayFaces}" }
        val alone = WorldEffects.rayFaces
        command("summon pig -1.5 200 5.5 {NoAI:1b,Silent:1b,PersistenceRequired:1b}")
        yield(after(1500))
        shoot("pig")
        println("WORLD rtx pig ${light("pig", -2.6, 5.5)} without ${light("removed", -2.6, 5.5)}")
        check(light("pig", -2.6, 5.5) + 8 < light("removed", -2.6, 5.5)) { "The pig casts no shadow" }
        check(WorldEffects.rayFaces > alone) { "The pig is not in the ray scene" }
        // A frozen world would keep the client's copy in place.
        command("tick unfreeze")
        command("kill @e[type=pig]")
        yield(after(1800))
        command("summon pig -1.5 200 9.5 {NoAI:1b,Silent:1b,PersistenceRequired:1b}")
        yield(after(700))
        shoot("walked")
        check(light("walked", -2.6, 5.5) > light("pig", -2.6, 5.5) + 8) { "The shadow stays where the pig was" }
        mirror()
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
        yield(after(1400))
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
        yield(after(1500))
        shoot("reloaded")
        Preferences.save("@fsr", "quality")
        select("RTX")
        check(WorldEffects.renderedWidth == 732 && WorldEffects.raySections > 20)
        shoot("fsr")
        for (dimension in listOf("the_nether", "the_end", "overworld")) {
            command("execute in minecraft:$dimension run tp @s 0.5 200 0.5")
            yield { mc.level?.dimension()?.identifier()?.path == dimension && mc.gui.screen() == null }
            yield(after(2500))
            println("WORLD rtx $dimension ${WorldEffects.status} sections=${WorldEffects.raySections}")
            check(WorldEffects.status.startsWith("Active")) { WorldEffects.status }
            shoot("rtx-$dimension")
        }
        helpers()
        Preferences.save("@fsr", "Off")
        select("Sunlight")
    }

    /** What stands behind the camera, and the player's own body, show in a wall of iron. */
    private suspend fun SequenceScope<() -> Boolean>.mirror() {
        command("kill @e[type=!player]")
        command("fill -4 200 5 5 204 5 iron_block")
        command("gamemode spectator @s")
        command("tp @s 0.5 200 0.5 0 0")
        yield(after(1800))
        command("kill @e[type=!player]")
        yield(after(1500))
        shoot("mirror-empty")
        check(WorldEffects.rayFaces == 0) { "Nothing should be left, got ${WorldEffects.rayFaces}" }
        command("summon pig 2.5 200 -1.5 {NoAI:1b,Silent:1b,PersistenceRequired:1b}")
        yield(after(1800))
        shoot("mirror-pig")
        command("tp @e[type=pig] 2.5 -500 -1.5")
        command("kill @e[type=!player]")
        command("gamemode creative @s")
        command("effect give @s invisibility infinite 0 true")
        yield(after(1800))
        command("kill @e[type=!player]")
        yield(after(600))
        shoot("mirror-hidden")
        command("effect clear @s")
        yield(after(1800))
        shoot("mirror-self")
        // Only the wall. The hand and the hotbar are below it.
        fun changed(shot: String, base: String): Int {
            val before = shots.getValue(base)
            return shots.getValue(shot).withIndex().count { (i, c) -> i < before.size * 2 / 3 &&
                abs((c shr 8 and 255) - (before[i] shr 8 and 255)) > 24 }
        }
        val pig = changed("mirror-pig", "mirror-empty")
        val self = changed("mirror-self", "mirror-hidden")
        println("WORLD rtx mirror pig=$pig self=$self")
        check(pig in 100..4000) { "The pig behind the camera shows in $pig pixels" }
        check(self in 200..6000) { "The player shows in $self pixels" }
        command("fill -4 200 5 5 204 5 air")
        command("tp @s 0.5 200 0.5 0 35")
        command("time set 1500")
        command("tick freeze")
        yield(after(500))
    }

    /** The GPU overlay and the zoom key, on top of the running effect. */
    private suspend fun SequenceScope<() -> Boolean>.helpers() {
        val wide = mc.gameRenderer.mainCamera().fov
        Controls.zoom.setDown(true)
        yield(after(500))
        val narrow = mc.gameRenderer.mainCamera().fov
        check(abs(narrow * Controls.ZOOM - wide) < wide * 0.1) { "Zoom changed the view from $wide to $narrow" }
        check(!mc.options.smoothCamera)
        shoot("zoom")
        Controls.zoom.setDown(false)
        yield(after(500))
        check(abs(mc.gameRenderer.mainCamera().fov - wide) < 0.1f)
        GpuMonitor.toggle()
        yield(after(1800))
        val lines = GpuMonitor.lines()
        println("WORLD monitor $lines")
        check(lines.size >= 5)
        shoot("monitor")
        GpuMonitor.toggle()
        check(!GpuMonitor.shown)
    }

    /** Scenes to judge by eye at 1920x1080: a room, a pond at noon and sunset, a night camp and generated land. */
    private suspend fun SequenceScope<() -> Boolean>.showcase() {
        mc.options.renderDistance().set(12)
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1920, 1080)
        if (!mc.gui.hud.isHidden) mc.gui.hud.toggle()
        packScene()
        command("fill 14 199 -14 30 206 0 smooth_quartz")
        command("fill 15 200 -13 29 205 -1 air")
        command("fill 15 199 -13 29 199 -1 polished_deepslate")
        command("fill 14 201 -10 14 204 -4 air")
        command("fill 18 200 -12 19 201 -12 gold_block")
        command("fill 24 200 -12 25 202 -12 iron_block")
        command("setblock 21 200 -12 sea_lantern")
        command("setblock 28 200 -12 verdant_froglight")
        command("setblock 28 200 -3 pearlescent_froglight")
        command("setblock 16 200 -2 soul_lantern")
        command("fill 22 200 -7 22 200 -7 lantern")
        command("fill 29 201 -9 29 203 -6 red_stained_glass")
        // A pond with a stone edge, a torch-lit hut and some flowers.
        command("fill -30 199 -26 -4 199 -6 water")
        command("fill -30 197 -26 -4 198 -6 sand")
        command("fill -32 200 -34 -8 203 -28 stone_bricks")
        command("fill -26 200 -24 -24 204 -22 mossy_stone_bricks")
        command("fill -14 200 -27 -13 200 -27 iron_block")
        for (x in listOf(-28, -22, -16, -10)) command("setblock $x 202 -27 wall_torch[facing=south]")
        for ((x, z) in listOf(-3 to -8, -2 to -11, -3 to -15, -1 to -9)) command("setblock $x 200 $z poppy")
        for ((x, z) in listOf(-2 to -7, -1 to -13, -3 to -18, 0 to -10)) command("setblock $x 200 $z short_grass")
        command("summon cow -5 200 -4 {NoAI:1b,Silent:1b,PersistenceRequired:1b,Rotation:[150f,0f]}")
        command("setblock 6 200 -20 campfire")
        command("setblock 9 200 -22 torch")
        command("setblock 3 200 -23 soul_torch")
        command("fill 4 200 -26 8 202 -26 oak_planks")
        if (!Client.timing) Client.toggle()
    }

    private suspend fun SequenceScope<() -> Boolean>.view(name: String, time: Int, place: String, wait: Long = 2600) {
        command("time set $time")
        command("tp @s $place")
        yield(after(wait))
        shoot(name)
        println("WORLD look $name gpu=${WorldEffects.gpuMs}ms ${WorldEffects.passTimes()}")
    }

    private suspend fun SequenceScope<() -> Boolean>.rtxLook() {
        showcase()
        select("RTX")
        println("WORLD look notes=${WorldEffects.notes}")
        view("trees", 1500, "0.5 200 0.5 0 5")
        view("pond", 3000, "-10.5 201 -1.5 160 12")
        mc.options.cameraType = CameraType.THIRD_PERSON_BACK
        view("player", 3000, "-10.5 200 -4.5 160 14")
        mc.options.cameraType = CameraType.FIRST_PERSON
        view("sunset", 12100, "4.5 201 -16.5 100 4")
        view("night", 18000, "3.5 201 -14.5 170 8")
        view("room", 6000, "16.5 200.2 -4.5 -125 8")
        view("roomnight", 18000, "16.5 200.2 -4.5 -125 8")
        command("gamemode spectator @s")
        view("land0", 2200, "1000 140 1000 45 25", 9000)
        command("execute positioned 1000 0 1000 positioned over motion_blocking run tp @s ~ ~4 ~ 45 6")
        yield(after(1500))
        for ((name, time, yaw) in listOf(Triple("land1", 2200, 45), Triple("land2", 12300, 80), Triple("land3", 6000, 200)))
            view(name, time, "~ ~ ~ $yaw 6")
        for ((i, at) in listOf(-900 to 300, 300 to -1400, -2500 to -1800).withIndex()) {
            command("tp @s ${at.first} 160 ${at.second}")
            yield(after(6000))
            command("execute positioned ${at.first} 0 ${at.second} positioned over motion_blocking run tp @s ~ ~5 ~ 45 10")
            view("wild$i", 2000, "~ ~ ~ ${60 + i * 90} 10")
        }
        check(WorldEffects.failure == null)
    }

    /** Red, green and blue of the pixel that shows a point of the floor. */
    private fun floor(shot: String, x: Double, z: Double) = shots.getValue(shot)[index(x, 200.0, z)]
        .let { listOf(it shr 16 and 255, it shr 8 and 255, it and 255) }

    /** The reference pack: every profile, shadows, tinted light, lamp colors, resize, reload and leaving the world with it on. */
    private suspend fun SequenceScope<() -> Boolean>.pack() {
        val pack = Preferences.PACK
        if (!Client.timing) Client.toggle()
        if (!mc.gui.hud.isHidden) mc.gui.hud.toggle()
        command("tick unfreeze")
        command("time set 2000")
        command("fill -8 200 1 8 212 12 air")
        command("fill 4 199 4 8 199 8 white_concrete")
        command("fill 1 200 3 1 203 8 stone")
        yield(after(1500))
        for (profile in listOf("LOW", "MEDIUM", "HIGH", "ULTRA")) {
            // Settings belong to the selected effect.
            WorldEffects.choose(pack)
            Preferences.save("PROFILE", profile)
            select(pack)
            check(WorldEffects.notes.isEmpty()) { WorldEffects.notes }
            yield(after(1200))
            shoot("profile-$profile")
            val dark = floor("profile-$profile", 0.0, 5.5)
            val lit = floor("profile-$profile", 2.5, 2.2)
            println("WORLD pack $profile dark=$dark lit=$lit gpu=${WorldEffects.gpuMs} ${WorldEffects.passTimes()}")
            check(dark.sum() * 1.3 < lit.sum()) { "No shadow with $profile: $dark $lit" }
            check(WorldEffects.passTimes().any { it.first == "shadowcomp.csh" } == (profile == "HIGH" || profile == "ULTRA"))
        }
        Preferences.save("PROFILE", "HIGH")
        // A cloud over the floor would hide the tint.
        Preferences.save("CLOUD_SHADOWS", "false")
        select(pack)

        command("fill 1 200 3 1 203 8 air")
        command("time set 6000")
        yield(after(1500))
        shoot("clear")
        command("fill -8 212 -8 8 212 16 red_stained_glass")
        yield(after(1500))
        shoot("glass")
        val plain = floor("clear", 0.0, 4.5)
        val tinted = floor("glass", 0.0, 4.5)
        println("WORLD pack glass $plain $tinted")
        check(tinted[0] > tinted[1] * 1.3 && plain[0] < plain[1] * 1.1) { "Glass does not color the light" }
        command("fill -8 212 -8 8 212 16 air")

        command("time set 18000")
        for ((lamp, strong, weak) in listOf(Triple("verdant_froglight", 1, 0), Triple("soul_lantern", 2, 0), Triple("lantern", 0, 2))) {
            command("setblock 0 200 5 $lamp")
            yield(after(1800))
            shoot("lamp-$lamp")
            val light = floor("lamp-$lamp", 1.6, 4.5)
            println("WORLD pack $lamp $light")
            check(light[strong] > light[weak] * 1.15) { "$lamp gives $light" }
        }

        shoot("before")
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
        yield(after(1400))
        check(WorldEffects.renderedWidth == 1100)
        shoot("resized")
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
        yield(after(2000))
        shoot("reloaded")
        // The color of the lamp has to come back too, so this also checks that the grid fills again.
        val light = floor("reloaded", 1.6, 4.5)
        println("WORLD pack reloaded $light")
        check(light[0] > light[2] * 1.15 && WorldEffects.failure == null) { "After the reload $light" }
        val settings = PackSettings(Settings(null))
        mc.gui.setScreen(settings)
        yield(after(1200))
        shoot("menu")
        mc.gui.setScreen(null)
        ready = { false }
        println("WORLD pack passed")
        // Leave while the pack draws.
        mc.stop()
        yield { false }
    }

    /** Frame and pass times of the reference pack in the view of the "speed" test. Runs alone. */
    private suspend fun SequenceScope<() -> Boolean>.packSpeed() {
        command("tick unfreeze")
        overlook(1500, -1500)
        yield(after(15_000))
        command("tick freeze")
        yield { mc.levelRenderer.hasRenderedAllSections() }
        if (Client.timing) Client.toggle()
        measure("warm-up")
        repeat(2) { round ->
            for (profile in listOf("Off", "LOW", "MEDIUM", "HIGH", "ULTRA")) {
                if (profile == "Off") select("Off") else {
                    WorldEffects.choose(Preferences.PACK)
                    Preferences.save("PROFILE", profile)
                    select(Preferences.PACK)
                }
                measure("$profile round $round")
            }
        }
        Client.toggle()
        for (profile in listOf("LOW", "MEDIUM", "HIGH", "ULTRA")) {
            Preferences.save("PROFILE", profile)
            select(Preferences.PACK)
            yield(after(2500))
            println("WORLD packspeed $profile gpu=${WorldEffects.gpuMs} ${WorldEffects.passTimes()}")
            shoot(profile)
        }
        Client.toggle()
        Preferences.save("PROFILE", "HIGH")
    }

    /** The reference pack in the scenes of its documentation. "-PrunSuffix=day", "night", "wild" and "worlds" split the work. */
    private suspend fun SequenceScope<() -> Boolean>.packLook() {
        showcase()
        // Ordinary torches next to colored lamps, a lamp behind a wall and leaves over a path.
        command("fill 4 200 -30 10 203 -30 stone_bricks")
        val group = label.substringAfterLast('-')
        select("Livermorium")
        println("WORLD look notes=${WorldEffects.notes}")
        if ("day" in group) {
            view("trees", 1500, "0.5 200 0.5 0 5")
            view("pond", 3000, "-10.5 201 -1.5 160 12")
            view("glass", 3000, "24.5 200.2 -9.5 -60 12")
            view("sunset", 12100, "4.5 201 -16.5 100 4")
            view("room", 6000, "16.5 200.2 -4.5 -125 8")
        }
        if ("night" in group) {
            view("night", 18000, "3.5 201 -14.5 170 8")
            view("roomnight", 18000, "16.5 200.2 -4.5 -125 8")
            view("aurora", 18000, "-10.5 201 -1.5 160 -22", 3500)
            view("moon", 15000, "0.5 201 -1.5 -90 -20")
        }
        if ("wild" in group) {
            command("gamemode spectator @s")
            for ((i, at) in listOf(1000 to 1000, -900 to 300, 300 to -1400, -2500 to -1800).withIndex()) {
                command("tp @s ${at.first} 160 ${at.second}")
                yield(after(6000))
                command("execute positioned ${at.first} 0 ${at.second} positioned over motion_blocking run tp @s ~ ~7 ~ 45 10")
                view("wild$i", listOf(2200, 2000, 11900, 23300)[i], "~ ~ ~ ${60 + i * 90} 8")
                view("late$i", listOf(12300, 6000, 4000, 1000)[i], "~ ~ ~ ${150 + i * 90} 8")
            }
        }
        if ("under" in group) {
            command("gamemode spectator @s")
            command("tp @s 1000 160 1000")
            yield(after(6000))
            view("under", 4000, "1000 56 1000 45 -12")
            view("abyss", 6000, "1000 50 1000 130 10")
        }
        if ("rain" in group) {
            command("tick unfreeze")
            command("weather rain")
            view("rain", 4000, "4.5 201 -16.5 100 14", 9000)
            command("weather clear")
            yield(after(4500))
            view("rainbow", 1300, "0.5 201 -10.5 90 -8", 300)
        }
        if ("worlds" in group) {
            command("gamemode spectator @s")
            for ((world, place) in listOf("the_nether" to "8 70 8 40 10", "the_end" to "60 75 0 90 8")) {
                command("execute in minecraft:$world run tp @s $place")
                yield(after(9000))
                check(WorldEffects.failure == null) { WorldEffects.status }
                view(world, 6000, "~ ~ ~ ~ ~", 2500)
            }
        }
        check(WorldEffects.failure == null)
    }

    /** Generated terrain at 1920x1080 and 16 chunks: build progress, memory, GPU time and an image to look at. */
    private suspend fun SequenceScope<() -> Boolean>.rtxLoad() {
        mc.options.renderDistance().set(16)
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1920, 1080)
        command("tick unfreeze")
        command("time set 2000")
        command("gamemode spectator @s")
        command("tp @s 1000 160 1000 45 25")
        yield(after(12000))
        command("execute positioned 1000 0 1000 positioned over motion_blocking run tp @s ~ ~10 ~ 45 15")
        if (!Client.timing) Client.toggle()
        select("Sunlight")
        yield(after(4000))
        println("WORLD rtx load at ${mc.player!!.position()}")
        check(mc.player!!.x > 900 && mc.player!!.y != 160.0) { "The player did not reach the ground" }
        val card = com.mojang.blaze3d.systems.RenderSystem.getDevice().deviceInfo.name()
        fun memory() = Native.gpu(card).getOrNull(1)?.div(1048576)
        select("Off")
        yield(after(3000))
        println("WORLD rtx load Off memory=${memory()} MiB of the whole card")
        for (mode in listOf("Sunlight", "RTX")) {
            select(mode)
            repeat(4) {
                yield(after(1500))
                println("WORLD rtx load $mode frame=${Client.frameMs}ms gpu=${WorldEffects.gpuMs}ms sections=${WorldEffects.raySections} " +
                    "bytes=${WorldEffects.rayBytes} ${WorldEffects.passTimes()}")
            }
            println("WORLD rtx load $mode memory=${memory()} MiB of the whole card")
            shoot("load-$mode")
        }
        check(WorldEffects.raySections > 300)
        // The same view with a crowd in front of the camera.
        for (x in 0 until 15) for (z in 0 until 10)
            command("execute at @s rotated ~ 0 run summon cow ^${x * 1.5 - 10.5} ^1 ^${8 + z * 2} {NoAI:1b,Silent:1b,NoGravity:1b,PersistenceRequired:1b}")
        yield(after(3000))
        repeat(4) {
            yield(after(1500))
            println("WORLD rtx crowd faces=${WorldEffects.rayFaces} gpu=${WorldEffects.gpuMs}ms ${WorldEffects.passTimes()}")
        }
        shoot("crowd")
        check(WorldEffects.rayFaces > 5000) { "Only ${WorldEffects.rayFaces} faces of 150 cows" }
        command("kill @e[type=cow]")
    }

    /** Traced shadows must darken blocks the shadow map leaves lit, without treating slabs as full cubes. */
    private suspend fun SequenceScope<() -> Boolean>.rays() {
        packScene()
        // The sun is in the east. A full cube's shadow ends about 1.4 blocks west of it, a slab's about 0.7.
        command("fill 4 200 3 4 200 6 smooth_stone_slab")
        command("fill 4 200 7 4 200 9 stone")
        yield(after(1500))
        select("Sunlight")
        check(WorldEffects.canTrace)
        if (!Client.timing) Client.toggle()
        Preferences.save("@fsr", "Off")
        for (mode in listOf("raster", "traced", "restored")) {
            Preferences.save("@rays", (mode == "traced").toString())
            select("Sunlight")
            yield(after(1500))
            println("WORLD rays $mode gpu=${WorldEffects.gpuMs}ms")
            shoot(mode)
        }
        val before = shots.getValue("raster")
        val after = shots.getValue("restored")
        val traced = shots.getValue("traced")
        fun green(pixel: Int) = pixel shr 8 and 255
        val darker = before.indices.count {
            green(traced[it]) + 12 < minOf(green(before[it]), green(after[it]))
        }
        println("WORLD voxel RT darkened $darker pixels")
        check(darker > 100)
        fun light(shot: String, x: Double, z: Double) = green(shots.getValue(shot)[index(x, 200.0, z)])
        for ((x, z) in listOf(3.2 to 4.5, 3.4 to 8.5, 2.8 to 8.5, 2.2 to 8.5))
            println("WORLD rays $x,$z raster=${light("raster", x, z)} traced=${light("traced", x, z)}")
        check(light("traced", 3.2, 4.5) + 12 > light("raster", 3.2, 4.5)) { "A slab casts the shadow of a full block" }
        check(light("traced", 2.8, 8.5) + 12 < light("raster", 2.8, 8.5)) { "A full block casts no traced shadow" }
        Preferences.save("@rays", "true")
        Preferences.save("@fsr", "quality")
        select("Sunlight")
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
        yield(after(1400))
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
        check(WorldEffects.renderedWidth == 732)
        shoot("combined")
        Preferences.save("@rays", "false")
        Preferences.save("@fsr", "Off")
        select("Sunlight")
    }

    /** Mean channel difference in the lower half, where the ground is and no clouds move. */
    private fun groundDifference(a: String, b: String): Double {
        val x = shots.getValue(a)
        val y = shots.getValue(b)
        return (x.size / 2 until x.size).sumOf { i ->
            listOf(16, 8, 0).sumOf { abs((x[i] shr it and 255) - (y[i] shr it and 255)) } / 3.0
        } / (x.size - x.size / 2)
    }

    /** Mean step between neighboring pixels where the grass begins to use smaller mipmaps. */
    private fun distantDetail(shot: String): Double {
        val pixels = shots.getValue(shot)
        val height = pixels.size / shotWidth
        return (height * 58 / 100 until height * 70 / 100).flatMap { y ->
            (shotWidth * 2 / 5 until shotWidth * 3 / 5).map { x -> y * shotWidth + x }
        }.map { abs((pixels[it] shr 8 and 255) - (pixels[it + 1] shr 8 and 255)) }.average()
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
    private suspend fun SequenceScope<() -> Boolean>.hdr() {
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

    private suspend fun SequenceScope<() -> Boolean>.gtao() {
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

    /** One frame of the world and its motion image. Rows run from the bottom up, as the game stores them. */
    private class MotionFrame(val width: Int, val height: Int, val valid: Boolean, val colors: IntArray, val motion: FloatArray) {
        fun x(i: Int) = motion[i * 3]
        fun y(i: Int) = motion[i * 3 + 1]
        fun known(i: Int) = motion[i * 3 + 2] == 1f
        val longest get() = colors.indices.maxOf { maxOf(abs(x(it)), abs(y(it))) }
        val share get() = colors.indices.count(::known).toDouble() / colors.size
        fun green(i: Int) = colors[i] shr 8 and 255
        /** Where anything moves, for failure messages. */
        fun motionSummary() = colors.indices.filter { x(it) != 0f || y(it) != 0f }.let { m ->
            if (m.isEmpty()) "nothing" else "$longest over ${m.size} pixels, x=${m.minOf { it % width }}..${m.maxOf { it % width }} " +
                "y=${m.minOf { it / width }}..${m.maxOf { it / width }} of ${width}x$height"
        }
    }

    /** Copies the last rendered frame. The world target must have the size of the window. */
    private fun readMotion(done: (MotionFrame) -> Unit) {
        val device = com.mojang.blaze3d.systems.RenderSystem.getDevice()
        val color = mc.gameRenderer.mainRenderTarget().colorTexture!!
        val image = checkNotNull(WorldEffects.motionTexture) { "No motion image: ${WorldEffects.status}" }
        val valid = WorldEffects.motionValid
        val w = image.getWidth(0)
        val h = image.getHeight(0)
        check(w == WorldEffects.renderedWidth) { "Motion is $w wide, the world ${WorldEffects.renderedWidth}" }
        val native = color.getWidth(0) == w
        fun buffer(size: Long) = device.createBuffer({ "motion test" },
            com.mojang.renderpearl.api.buffers.GpuBuffer.USAGE_MAP_READ or com.mojang.renderpearl.api.buffers.GpuBuffer.USAGE_COPY_DST, size)
        val vectors = buffer(w * h * 8L)
        val pixels = buffer(color.getWidth(0) * color.getHeight(0) * 4L)
        device.createCommandEncoder().copyTextureToBuffer(image, vectors, 0L, 0)
        device.createCommandEncoder().copyTextureToBuffer(color, pixels, 0L, 0)
        com.mojang.blaze3d.systems.RenderSystem.queueFencedTask {
            val colors = IntArray(w * h)
            val motion = FloatArray(w * h * 3)
            pixels.use { it.map(true, false).use { view -> if (native) for (i in colors.indices) colors[i] = view.data().getInt(i * 4) } }
            vectors.use { it.map(true, false).use { view ->
                for (i in colors.indices) for (k in 0..2) motion[i * 3 + k] = java.lang.Float.float16ToFloat(view.data().getShort(i * 8 + k * 2))
            } }
            check(motion.all { it.isFinite() })
            done(MotionFrame(w, h, valid, colors, motion))
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.motionFrames(count: Int, change: () -> Unit = {}): List<MotionFrame> {
        val frames = arrayOfNulls<MotionFrame>(count)
        for (i in 0 until count) {
            readMotion { frames[i] = it }
            if (i == 1) change()
            yield { true }
        }
        yield { frames.all { it != null } }
        return frames.map { it!! }
    }

    /** The client owns its player, so a change made here shows up whole in one frame. */
    private fun look(x: Double, y: Double, z: Double, yaw: Float, pitch: Float) {
        val player = mc.player!!
        player.snapTo(x, y, z, yaw, pitch)
        player.setYHeadRot(yaw)
    }

    /** The frame just drawn is the first with new images or after a break. It has no history, the next one does. */
    private suspend fun SequenceScope<() -> Boolean>.freshMotion(event: String) {
        val frames = motionFrames(3)
        println("WORLD motion after $event valid=${frames.map { it.valid }}")
        check(frames.map { it.valid } == listOf(false, true, true) && frames.all { it.longest == 0f }) { "$event kept old history" }
        check(frames[0].share == 0.0 && frames[2].share > 0.8)
    }

    private suspend fun SequenceScope<() -> Boolean>.motion() {
        packScene()
        command("gamemode spectator @s")
        command("summon pig 1.5 200 5.5 {NoAI:1b,Silent:1b,Rotation:[90f,0f]}")
        command("summon armor_stand -1.5 200 5.5 {ShowArms:1b,Rotation:[180f,0f],equipment:{mainhand:{id:\"diamond_sword\"},chest:{id:\"iron_chestplate\"}}}")
        command("setblock 3 200 6 chest[facing=north]")
        command("tick unfreeze")
        yield(after(1000))
        command("tick freeze")
        mc.gui.hud.toggle()
        mc.options.bobView().set(false)
        look(0.5, 200.0, 0.5, 0f, 12f)
        select("Identity")
        check(WorldEffects.motionTexture == null)
        yield(after(500))
        shoot("without")
        Motion.enabled = true

        /** Every frame is still except the one that shows [change], and that one maps back onto its predecessor. */
        suspend fun SequenceScope<() -> Boolean>.follow(name: String, mob: Boolean = false, change: () -> Unit): MotionFrame {
            val frames = motionFrames(7, change)
            val moving = frames.indices.filter { frames[it].longest > 0f }
            check(moving.size == 1 && moving[0] > 0) { "$name moved in frames $moving" }
            val now = frames[moving[0]]
            val last = frames[moving[0] - 1]
            check(frames.all { it.valid })
            fun error(sx: Int, sy: Int): Double {
                var sum = 0.0
                var count = 0
                for (y in 0 until now.height) for (x in 0 until now.width) {
                    val i = y * now.width + x
                    val px = x + now.x(i)
                    val py = y + now.y(i)
                    // Compare all variants over the same pixels.
                    if (!now.known(i) || mob && now.x(i) == 0f && now.y(i) == 0f || px < 1 || py < 1 || px >= now.width - 2 || py >= now.height - 2) continue
                    val qx = (x + sx * now.x(i)).coerceIn(0f, now.width - 2f)
                    val qy = (y + sy * now.y(i)).coerceIn(0f, now.height - 2f)
                    val fx = qx - qx.toInt()
                    val fy = qy - qy.toInt()
                    val j = qy.toInt() * now.width + qx.toInt()
                    val old = (last.green(j) * (1 - fx) + last.green(j + 1) * fx) * (1 - fy) +
                        (last.green(j + now.width) * (1 - fx) + last.green(j + now.width + 1) * fx) * fy
                    sum += abs(old - now.green(i))
                    count++
                }
                check(if (mob) count in now.colors.size / 400..now.colors.size / 20 else count > now.colors.size / 4) { "$name compared only $count pixels" }
                return sum / count
            }
            val right = error(1, 1)
            val wrong = listOf(error(0, 0), error(-1, 1), error(1, -1), error(-1, -1))
            println("WORLD motion $name longest=${now.longest} known=${now.share} error=$right still,x,y,both=$wrong")
            // A pure pan or tilt leaves one axis almost still, so only its own flips must be worse.
            check(right * 1.5 < wrong[0] && right * 1.5 < wrong[3]) { "$name does not map onto the last frame" }
            if ("tilt" in name || "move" in name) check(right * 1.5 < wrong[2]) { "$name is upside down" }
            if ("pan" in name || "move" in name) check(right * 1.5 < wrong[1]) { "$name is mirrored" }
            return now
        }

        suspend fun SequenceScope<() -> Boolean>.suite(name: String, source: String) {
            look(0.5, 200.0, 0.5, 0f, 12f)
            select(source)
            yield(after(500))
            shoot("$name-world")
            val still = motionFrames(3).onEach { check(it.valid && it.longest == 0f) { "$name moves while still: ${it.motionSummary()}" } }.last()
            // A pig is no terrain. The ground beside it is.
            fun known(x: Double, y: Double, z: Double): Boolean {
                val i = index(x, y, z)
                return still.known((still.height - 1 - i / shotWidth) * shotWidth + i % shotWidth)
            }
            // Mobs, their items and chests were in the last frame too.
            for ((what, x, y, z) in listOf(listOf("pig", 1.5, 200.5, 5.5), listOf("armor stand", -1.5, 201.1, 5.5), listOf("chest", 3.5, 200.4, 6.1)))
                check(known(x as Double, y as Double, z as Double)) { "$name: the $what has no motion" }
            check(known(-0.5, 200.0, 5.5) && known(0.5, 200.0, 4.0)) { "$name: the ground has no motion" }
            println("WORLD motion $name known=${still.share}")
            // Water and glass drawn by a pack stay unknown.
            check(still.share > if (name == "pack") 0.8 else 0.999)
            follow("$name pan") { look(0.5, 200.0, 0.5, 1.5f, 12f) }
            follow("$name tilt") { look(0.5, 200.0, 0.5, 1.5f, 13.5f) }
            follow("$name move") { look(0.7, 200.25, 0.8, 0.5f, 12.5f) }
            // Only the pig moves and turns, not one of the wild ones below. The camera and everything else stay still.
            val pig = mc.level!!.entitiesForRendering().filter { it is net.minecraft.world.entity.animal.pig.Pig }
                .minBy { it.distanceToSqr(1.5, 200.0, 5.5) } as net.minecraft.world.entity.LivingEntity
            fun pig(x: Double, y: Double, yaw: Float) {
                pig.snapTo(x, y, 5.5, yaw, 0f)
                pig.yBodyRot = yaw
                pig.yBodyRotO = yaw
                pig.yHeadRot = yaw
                pig.yHeadRotO = yaw
            }
            val moved = follow("$name mob move", mob = true) { pig(1.35, 200.12, 94f) }
            check(moved.share > if (name == "pack") 0.8 else 0.999)
            pig(1.5, 200.0, 90f)
            yield(after(100))
            // Far enough to be a cut.
            val cut = motionFrames(7) { look(0.5, 240.0, 0.5, 0f, 40f) }
            check(cut.count { !it.valid } == 1 && cut.all { it.longest == 0f }) { "$name: a camera cut kept its history" }
            check(cut.first { !it.valid }.share == 0.0)
            look(0.5, 200.0, 0.5, 0f, 12f)
            yield(after(500))
        }

        suite("identity", "Identity")
        // Objects moved to a pass of their own, which must not change the image.
        val change = groundDifference("without", "identity-world")
        println("WORLD motion image change=$change")
        check(change < 0.01) { "The motion image changed the world by $change" }
        // The game's own improved transparency fails validation.
        if (!label.endsWith("-val")) {
            val fancy = mc.options.improvedTransparency()
            val oit = mc.gameRenderer.useImprovedTransparency()
            fancy.set(!fancy.get())
            yield(after(1500))
            check(mc.gameRenderer.useImprovedTransparency() != oit)
            suite("transparency", "Identity")
            fancy.set(!fancy.get())
            yield(after(1500))
        }
        // A program for terrain only: the pack draws it after the objects the game keeps.
        val pack = Files.createTempFile(Path.of("."), "motion-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun shader(file: String, code: String) {
                    zip.putNextEntry(ZipEntry("shaders/$file"))
                    zip.write(("#version 120\n" + code).toByteArray())
                }
                shader("gbuffers_terrain.vsh", "varying vec2 uv; varying vec4 tint; void main() { gl_Position = ftransform(); " +
                    "uv = (gl_TextureMatrix[0] * gl_MultiTexCoord0).xy; tint = gl_Color; }")
                shader("gbuffers_terrain.fsh", "uniform sampler2D texture; varying vec2 uv; varying vec4 tint; " +
                    "void main() { gl_FragColor = texture2D(texture, uv) * tint; }")
                shader("final.fsh", "uniform sampler2D colortex0; varying vec2 texcoord; " +
                    "void main() { gl_FragColor = texture2D(colortex0, texcoord); }")
            }
            suite("pack", "zip:" + pack.toAbsolutePath().normalize())
        } finally {
            WorldEffects.choose("Off")
            Files.deleteIfExists(pack)
        }

        if (!Client.timing) Client.toggle()
        select("Sunlight")
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
        val resized = ArrayList<MotionFrame>()
        yield { mc.window.width == 1100 && WorldEffects.renderedWidth == 1100 }
        freshMotion("resize")
        yield(after(800))
        resized += motionFrames(2)
        check(resized.all { it.valid && it.width == 1100 && it.height == 620 && it.longest == 0f })
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
        yield(after(800))
        WorldEffects.reload()
        yield { true }
        check(WorldEffects.motionTexture == null)
        yield { WorldEffects.motionTexture != null }
        freshMotion("reload")
        // Resuming must not reach back to the frame before the pause.
        WorldEffects.pause()
        look(0.5, 200.0, 0.5, 20f, 12f)
        yield(after(300))
        check(WorldEffects.motionTexture == null)
        WorldEffects.pause()
        yield { true }
        freshMotion("pause")
        follow("sunlight pan") { look(0.5, 200.0, 0.5, 21.5f, 12f) }
        println("WORLD motion passes ${WorldEffects.passTimes().filter { "motion" in it.first }}")
        check(WorldEffects.passTimes().count { it.first == "lv/motion" || it.first == "lv/object motion" } == 2)
        Preferences.save("@fsr", "quality")
        select("Sunlight")
        motionFrames(2).forEach { check(it.valid && it.width < 1100 && it.longest == 0f && it.share > 0.8) }
        Preferences.save("@fsr", "Off")
        select("Sunlight")
        Motion.view = true
        look(0.5, 200.0, 0.5, 0f, 12f)
        yield(after(500))
        shoot("view-still")
        var yaw = 0f
        repeat(4) { yaw += 0.4f; look(0.5, 200.0, 0.5, yaw, 12f); yield { true } }
        shoot("view-pan")
        Motion.view = false
        Motion.enabled = false
        select("Sunlight")
        check(WorldEffects.motionTexture == null && WorldEffects.passTimes().none { "motion" in it.first })
        // Leave with the image alive, so shutdown releases it.
        Motion.enabled = true
        select("Sunlight")
        ready = { false }
        println("WORLD motion passed")
        mc.stop()
        yield { false }
    }

    private suspend fun SequenceScope<() -> Boolean>.smaa() {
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

    /** Average difference of the green channel and the share of pixels that differ by more than 24. */
    private fun difference(a: MotionFrame, b: MotionFrame): Pair<Double, Double> {
        val d = a.colors.indices.map { abs(a.green(it) - b.green(it)) }
        return d.average() to d.count { it > 24 }.toDouble() / d.size
    }

    /** Pixels between a black and a white one above and below that are neither. */
    private fun steps(frame: MotionFrame): Int {
        val w = frame.width
        return (w until frame.colors.size - w).count { i ->
            val a = frame.green(i - w)
            val b = frame.green(i + w)
            minOf(a, b) < 45 && maxOf(a, b) > 120 && frame.green(i) in 50..115
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.taa() {
        packScene()
        command("tick unfreeze")
        command("gamemode spectator @s")
        command("fill -12 200 16 12 214 16 white_concrete")
        command("fill -4 203 14 4 208 14 black_concrete")
        command("fill -6 200 9 -6 206 9 iron_bars")
        command("summon pig 2.5 200 6.5 {NoAI:1b,Silent:1b,Rotation:[90f,0f]}")
        yield(after(1500))
        command("tick freeze")
        mc.gui.hud.toggle()
        mc.options.bobView().set(false)
        if (!Client.timing) Client.toggle()
        suspend fun SequenceScope<() -> Boolean>.settle(effect: String, taa: Boolean) {
            WorldEffects.choose(effect)
            Preferences.save("@taa", taa.toString())
            select(effect)
            check(WorldEffects.passTimes().any { it.first == "lv/taa" } == taa) { WorldEffects.passTimes() }
        }
        suspend fun SequenceScope<() -> Boolean>.read(frames: Int = 0): MotionFrame {
            repeat(frames) { yield { true } }
            var result: MotionFrame? = null
            readMotion { result = it }
            yield { result != null }
            return result!!
        }
        val yaw = 14f
        look(0.5, 201.0, 0.5, yaw, -8f)
        // The motion image is also the way to read a frame back, so keep it on for the run without antialiasing.
        Motion.enabled = true
        settle("Identity", false)
        val raw = read(5)
        shoot("off")
        settle("Identity", true)
        val still = read(60)
        val next = read(1)
        shoot("on")
        println("WORLD TAA steps off=${steps(raw)} on=${steps(still)} flicker=${difference(still, next)} change=${difference(raw, still)} ${WorldEffects.passTimes()}")
        check(steps(still) > 60 && steps(raw) * 4 < steps(still)) { "Edges stay hard" }
        check(difference(still, next).let { it.first < 0.25 && it.second < 0.0005 }) { "A still image flickers" }

        // While the camera turns, every frame has to look like the same view at rest.
        for (i in 24 downTo 0) {
            look(0.5, 201.0, 0.5, yaw + i * 0.7f, -8f)
            yield { true }
        }
        val turning = read()
        for (i in 24 downTo 0) {
            look(0.5 + i * 0.05, 201.0, 0.5, yaw, -8f)
            yield { true }
        }
        val walking = read()
        println("WORLD TAA turning=${difference(turning, still)} walking=${difference(walking, still)}")
        check(difference(turning, still).let { it.first < difference(raw, still).first * 1.6 && it.second < 0.03 }) { "Turning smears the image" }
        check(difference(walking, still).let { it.first < difference(raw, still).first * 1.6 && it.second < 0.03 }) { "Walking smears the image" }

        // A mob that leaves must not stay in the history.
        val pig = mc.level!!.entitiesForRendering().filter { it is net.minecraft.world.entity.animal.pig.Pig }.minBy { it.distanceToSqr(2.5, 200.0, 6.5) }
        pig.snapTo(-1.5, 200.0, 6.5, 90f, 0f)
        val soon = read(8)
        val late = read(80)
        println("WORLD TAA trail=${difference(soon, late)} pig=${difference(still, late)}")
        check(difference(still, late).second > 0.01 && difference(soon, late).second < 0.002) { "The mob leaves a trail" }

        // No history after a jump: the first frame is the plain image.
        look(0.5, 201.0, 60.5, yaw + 180, -8f)
        yield { true }
        val jumped = read()
        look(0.5, 201.0, 0.5, yaw, -8f)
        yield { true }
        val back = read()
        val settled = read(60)
        println("WORLD TAA jump=${difference(back, settled)} away=${difference(jumped, settled)}")
        check(difference(back, settled).second < 0.03) { "The jump kept old history" }

        for (effect in listOf("Sunlight", Preferences.PACK)) {
            settle(effect, false)
            yield(after(2500))
            shoot("$effect-off")
            settle(effect, true)
            yield(after(2500))
            shoot("$effect-on")
            println("WORLD TAA $effect ${WorldEffects.passTimes().filter { it.first.startsWith("lv/") }}")
        }
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
        yield(after(1400))
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
        yield(after(1500))
        check(WorldEffects.renderedWidth == 1100 && WorldEffects.passTimes().any { it.first == "lv/taa" })
        shoot("resized")
        Preferences.save("@fsr", "quality")
        select(Preferences.PACK)
        yield(after(1500))
        check(WorldEffects.renderedWidth < 1100 && WorldEffects.passTimes().any { it.first == "lv/taa" })
        shoot("fsr")
        Preferences.save("@fsr", "Off")
        settle("Identity", true)
        WorldEffects.split = true
        yield(after(600))
        check(WorldEffects.passTimes().none { it.first == "lv/taa" })
        WorldEffects.split = false
        WorldEffects.pause()
        yield(after(300))
        WorldEffects.pause()
        yield(after(600))
        check(WorldEffects.passTimes().any { it.first == "lv/taa" } && WorldEffects.failure == null)
        val amber = "zip:" + Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize()
        if (Files.exists(Path.of(amber.drop(4)))) {
            WorldEffects.choose(amber)
            Preferences.save("@taa", "true")
            select(amber)
            check(!WorldEffects.supportsTaa && WorldEffects.passTimes().none { it.first == "lv/taa" })
        }
        Motion.enabled = false
        // The hand hangs on the camera, so turning must not smear it.
        mc.gui.hud.toggle()
        command("gamemode creative @s")
        command("item replace entity @s weapon.mainhand with diamond_sword")
        settle(Preferences.PACK, true)
        yield(after(1500))
        shoot("hand-still")
        for (i in 0 until 24) {
            look(0.5, 201.0, 0.5, yaw + i * 1.5f, -8f)
            yield { true }
        }
        shoot("hand-turning")
        mc.gui.setScreen(GraphicsSettings(PackSettings(Settings(null))))
        yield(after(500))
        shoot("menu")
        mc.gui.setScreen(null)
        ready = { false }
        println("WORLD taa passed")
        // Leave while it runs.
        mc.stop()
        yield { false }
    }

    private suspend fun SequenceScope<() -> Boolean>.fsr() {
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

    /** Photon stores blocks in an integer volume from its shadow program and spreads their colors in compute programs. */
    private suspend fun SequenceScope<() -> Boolean>.lights(voxels: Boolean = false) {
        val pack = Path.of(if (voxels) "../packs/rethinking-voxels.zip" else "../packs/photon-shader.zip")
        check(Files.exists(pack)) { "Place ${pack.fileName} in .tmp/packs" }
        val source = "zip:" + pack.toAbsolutePath().normalize()
        if (!Client.timing) Client.toggle()
        packScene()
        suspend fun SequenceScope<() -> Boolean>.healthy(event: String) {
            yield { WorldEffects.status.let { !it.startsWith("Waiting") && !it.startsWith("Preparing") } }
            yield(after(2500))
            println("WORLD $event ${WorldEffects.status} ${mc.window.width}x${mc.window.height} casters=${WorldEffects.casters} " +
                "gpu=${WorldEffects.gpuMs}ms notes=${WorldEffects.notes}")
            check(WorldEffects.status.startsWith("Active")) { "$event: ${WorldEffects.status}" }
        }
        WorldEffects.choose(source)
        healthy("day")
        shootScene("day")
        command("time set 18000")
        // Red and blue lights on a neutral floor.
        command("fill -20 199 -20 20 199 20 white_concrete")
        command("setblock -4 200 6 redstone_torch")
        command("setblock 4 200 6 soul_lantern")
        yield(after(1500))
        // Compare the red-to-blue ratio beside each light on the same white floor.
        fun tint(shot: String): Double {
            fun red(x: Double) = shots.getValue(shot)[index(x, 200.0, 5.0)].let {
                (it shr 16 and 255).toDouble() / maxOf(1, it and 255) }
            return (red(-3.5) / red(4.5)).also { println("WORLD tint $shot $it") }
        }
        if (voxels) {
            healthy("night")
            shootScene("night")
            check(WorldEffects.casters > 0)
            check(tint("night") > 1.5) { "Missing voxel lighting" }
        } else {
            val ratios = listOf("false", "true").map { colored ->
                Preferences.save("COLORED_LIGHTS", colored)
                WorldEffects.choose(source)
                healthy("colored lights $colored")
                shootScene("night-$colored")
                // Packs replace the frame with a message when they miss a feature.
                val sky = shots.getValue("night-$colored")[shotWidth / 2 + shotWidth * 20].let { it and 255 }
                check(sky < 160) { "The night sky is $sky bright" }
                tint("night-$colored")
            }
            check(ratios[1] > ratios[0] * 1.2) { "Lights have no color of their own: $ratios" }
        }
        for ((w, h) in listOf(1100 to 620, 854 to 480)) {
            SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
            yield(after(600))
            healthy("resize")
        }
        var loaded = false
        mc.reloadResourcePacks().thenRun { loaded = true }
        yield { loaded && mc.gui.overlay() == null }
        healthy("reload")
        for (dimension in listOf("the_nether", "the_end", "overworld")) {
            command("execute in minecraft:$dimension run tp @s 0.5 200 0.5 0 5")
            yield { mc.level?.dimension()?.identifier()?.path == dimension && mc.gui.screen() == null }
            healthy(dimension)
            shoot(dimension)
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
                if (label.endsWith("-sodium")) {
                    println("WORLD Sodium sections=${WorldEffects.sodiumSections} casters=${WorldEffects.casters}")
                    check(WorldEffects.sodiumSections > 0 && WorldEffects.casters > 0)
                }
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
        if (part == "speed" && "iris-" in label) IrisTimes.report(name)
        profile?.report(name, frames!!)
        profile = null
        val times = frames!!.zipWithNext { a, b -> (b - a) / 1e6 }.sorted()
        frames = null
        check(times.size > 60) { "Too few frames: ${times.size}" }
        println("WORLD speed $name ${mc.window.width}x${mc.window.height} frames=${times.size} endMs=$end " +
            "mean=%.3f median=%.3f p95=%.3f p99=%.3f ms gpu=%.3f".format(java.util.Locale.ROOT, times.average(),
                times[times.size / 2], times[times.size * 95 / 100], times[times.size * 99 / 100], WorldEffects.gpuMs))
    }

    private suspend fun SequenceScope<() -> Boolean>.sample(name: String, fly: Boolean = false, stepAnimation: (() -> Unit)? = null) {
        val chunks = mc.level!!.chunkSource.loadedChunksCount
        var step = 0
        val copies = Optimizations.distantCopies
        val yields = PacketBudget.yieldsTotal
        val deferred = Optimizations.deferredCopies
        FrameSamples.start()
        val start = System.nanoTime()
        yield {
            stepAnimation?.invoke()
            val elapsed = (System.nanoTime() - start) / 1_000_000
            if (fly && elapsed / 100 > step) {
                step = (elapsed / 100).toInt().coerceAtMost(50)
                command("tp @s 1500.5 130 ${1500 + step * 4}.5 0 20")
            }
            elapsed >= 5000
        }
        FrameSamples.stop()
        yield { FrameSamples.poll() }
        FrameSamples.report(name)
        if (PacketBudget.enabled) println("WORLD $name packetYields=${PacketBudget.yieldsTotal - yields}")
        if (Optimizations.chunkBudget) println("WORLD $name distant=${Optimizations.distantCopies - copies} " +
            "deferred=${Optimizations.deferredCopies - deferred}")
        println("WORLD $name chunks=$chunks->${mc.level!!.chunkSource.loadedChunksCount} at ${mc.player!!.position()}")
    }

    /** Walk across positive and negative section boundaries, then teleport and rebuild. */
    private suspend fun SequenceScope<() -> Boolean>.grid() {
        select("Off")
        mc.gui.hud.toggle()
        command("gamemode spectator @s")
        // The animated water texture can freeze on different frames between clients.
        command("fill 4 199 4 8 199 8 white_concrete")
        command("fill -16 200 10 16 204 10 stone")
        command("fill -1 200 10 1 203 10 air")
        val route = listOf(0 to 0, 1 to 0, 0 to -1, -1 to 0, -1 to -1, 0 to 0, 5 to -5, 0 to 0)
        for ((i, step) in route.withIndex()) {
            val (x, z) = step
            command("tp @s ${16 * x + 0.5} 206 ${16 * z + 0.5} 0 22")
            yield(after(if (i == 0 || i == route.lastIndex) 2500 else 700))
            val area = checkNotNull(mc.levelRenderer.viewArea())
            val center = area.cameraSectionPos
            check(center.x() == x && center.z() == z)
            var count = 0
            // The 26.4.1 iterator stops one slot early. The Java forEach visits the entire array.
            area.sections.forEach(java.util.function.Consumer { section ->
                val origin = section.renderOrigin
                check(area.getRenderSectionAt(origin) === section)
                check(section.sectionNode == net.minecraft.core.SectionPos.asLong(origin.x shr 4, origin.y shr 4, origin.z shr 4))
                count++
            })
            check(count == area.size()) { "Checked $count of ${area.size()} slots" }
            println("WORLD grid step=$i center=$center verified=$count")
            if (i == 0 || i == 5 || i == route.lastIndex) {
                shoot("step-$i")
                if (i != 0) check(compare("step-0", "step-$i").first <= 1)
            }
        }
        command("fill -1 200 10 1 203 10 stone")
        yield(after(1800))
        shoot("edit")
        check(compare("step-0", "edit").second > 0.001)
    }

    /** Load four new places at both distances and alternate the worker priority between places. */
    private suspend fun SequenceScope<() -> Boolean>.stalls() {
        select("Off")
        mc.options.enableVsync().set(false)
        mc.framerateLimitTracker.framerateLimit = 260
        mc.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED)
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1920, 1080)
        command("gamemode spectator @s")
        command("tick unfreeze")
        yield(after(2000))
        for (i in 0 until 8) {
            val low = (i / 2 % 2 == 1) != label.endsWith("-swap")
            Thread.getAllStackTraces().keys.filter { it.name.startsWith("Worker-Main") }.forEach { it.priority = if (low) 3 else 5 }
            mc.options.renderDistance().set(if (i % 2 == 0) 16 else 32)
            mc.options.broadcastOptions()
            command("tp @s ${1500 + 3000 * (i / 2)}.5 130 1500.5 0 20")
            SubmitTimes.slow = 0
            SubmitTimes.totals.fill(0)
            val name = "load-$i-${if (i % 2 == 0) 16 else 32}-${if (low) "low" else "normal"}"
            sample(name)
            println("WORLD submits $name slow=${SubmitTimes.slow} " +
                "prepare/queue/wait/pool/release/begin ms=" + SubmitTimes.totals.joinToString("/") { "${it / 1_000_000}" })
            yield(after(1000))
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.bench() {
        select("Off")
        mc.options.enableVsync().set(false)
        mc.framerateLimitTracker.framerateLimit = 260
        mc.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED)
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1920, 1080)
        command("gamemode spectator @s")
        command("tp @s 0.5 205 0.5 0 16")
        for (x in -8..7) for (z in 9..20) command("summon cow $x 200 $z {NoAI:1b,Silent:1b}")
        yield { mc.level!!.entitiesForRendering().count { it.type == net.minecraft.world.entity.EntityTypes.COW } >= 192 }
        yield(after(3000))
        check(mc.window.width == 1920 && mc.window.height == 1080)
        if (part == "poses") {
            check(Optimizations.poses)
            mc.gui.hud.toggle()
            command("tp @s 0.5 206 -10.5 0 14")
            command("fill -10 200 5 10 200 7 chest")
            yield(after(2500))
            for (active in listOf(false, true)) {
                Optimizations.poses = active
                Optimizations.animals = 0
                Optimizations.chests = 0
                yield(after(500))
                shoot("poses-$active")
                sample("poses-$active")
                println("WORLD reused poses $active animals=${Optimizations.animals} chests=${Optimizations.chests}")
                check((Optimizations.animals > 0) == active && (Optimizations.chests > 0) == active)
            }
            check(compare("poses-false", "poses-true").first <= 1)
            command("fill -10 200 5 10 200 7 air")
            command("summon pig 0 200 8 {NoAI:1b,Silent:1b}")
            command("tick unfreeze")
            yield(after(1200))
            val herd = mc.level!!.entitiesForRendering().filterIsInstance<net.minecraft.world.entity.LivingEntity>()
                .filter { it.type == net.minecraft.world.entity.EntityTypes.COW || it.type == net.minecraft.world.entity.EntityTypes.PIG }
                .filter { it.y >= 199 }
            check(herd.size == 193) { "Herd size ${herd.size}" }
            // Drive different walk cycles in place once per client tick to keep distances reproducible.
            var tick = -1L
            val walk = {
                val now = mc.level!!.gameTime
                if (tick != now) {
                    tick = now
                    for ((i, animal) in herd.withIndex()) {
                        val speed = 0.2f + i * 0.001f
                        animal.walkAnimation.setSpeed(speed)
                        animal.walkAnimation.update(speed, 1f, 1f)
                    }
                }
            }
            for (near in listOf(true, false)) {
                if (!near) {
                    command("tp @s 0.5 210 -42.5 0 9")
                    yield(after(2000))
                }
                for (active in listOf(false, true)) {
                    Optimizations.poses = active
                    Optimizations.strides = 0
                    Optimizations.samples = 0
                    val name = "stride-${if (near) "near" else "far"}-$active"
                    sample(name, stepAnimation = walk)
                    println("WORLD $name samples=${Optimizations.samples} reused=${Optimizations.strides}")
                    check((Optimizations.strides > 0) == (active && !near))
                    check((Optimizations.samples > 0) == (active && !near))
                }
            }
            command("tick freeze")
            SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
            yield(after(1200))
            var loaded = false
            mc.reloadResourcePacks().thenRun { loaded = true }
            yield { loaded && mc.gui.overlay() == null }
            yield(after(1500))
            // A small change should hold the last sample. A jump must refresh it immediately.
            for ((phase, offset) in listOf("initial" to 0f, "small" to 0.01f, "jump" to 0.4f)) {
                for ((i, animal) in herd.withIndex()) {
                    val speed = 0.2f + i * 0.001f + offset
                    animal.walkAnimation.stop()
                    animal.walkAnimation.setSpeed(speed)
                    animal.walkAnimation.update(speed, 1f, 1f)
                }
                for (active in listOf(false, true)) {
                    Optimizations.poses = active
                    Optimizations.strides = 0
                    yield(after(300))
                    shoot("$phase-$active")
                    check((Optimizations.strides > 0) == active)
                }
                val delta = compare("$phase-false", "$phase-true")
                if (phase == "small") check(delta.second < 0.001) else check(delta.first <= 1)
            }
            check(compare("initial-true", "small-true").first <= 1)
            check(compare("initial-true", "jump-true").second > 0.0)
            return
        }
        if (part == "walls") {
            check(Walls.supported)
            mc.gui.hud.toggle()
            command("fill -8 200 11 8 200 11 chest")
            yield(after(1500))
            for (scene in listOf("open", "solid", "hole")) {
                if (scene == "solid") command("fill -16 200 7 16 210 7 stone")
                if (scene == "hole") command("fill -1 201 7 1 207 7 air")
                yield(after(1500))
                for (active in listOf(false, true)) {
                    Walls.enabled = active
                    Walls.mobs = 0
                    Walls.blocks = 0
                    yield(after(500))
                    shoot("$scene-$active")
                    sample("$scene-$active")
                    println("WORLD culled $scene $active mobs=${Walls.mobs} blocks=${Walls.blocks}")
                    if (active && scene == "solid") check(Walls.mobs > 0 && Walls.blocks > 0)
                    if (!active || scene == "open") check(Walls.mobs == 0 && Walls.blocks == 0)
                }
                check(compare("$scene-false", "$scene-true").first <= 1)
            }
            select("Sunlight")
            for (active in listOf(false, true)) {
                Walls.enabled = active
                Walls.mobs = 0
                Walls.blocks = 0
                yield(after(700))
                shoot("sun-$active")
                sample("sun-$active")
                println("WORLD culled sun $active mobs=${Walls.mobs} blocks=${Walls.blocks}")
                check(WorldEffects.casters > 0 && (Walls.mobs > 0) == active && (Walls.blocks > 0) == active)
            }
            check(compare("sun-false", "sun-true").first <= 1)

            // Aim each hidden object's shadow through the opening onto the white floor.
            command("tp @e[type=cow] 100 200 100")
            command("fill -8 200 11 8 200 11 air")
            command("time set 1500")
            SDLVideo.SDL_SetWindowSize(mc.window.handle(), 1100, 620)
            yield(after(1500))
            var loaded = false
            mc.reloadResourcePacks().thenRun { loaded = true }
            yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
            yield(after(2000))
            shoot("floor")
            val angle = mc.gameRenderer.gameRenderState().levelRenderState.skyRenderState.sunAngle
            val height = 200 + (6 / abs(kotlin.math.tan(angle))).toInt()
            for (kind in listOf("chest", "cow")) {
                if (kind == "chest") command("setblock 6 $height 12 chest")
                else {
                    command("setblock 6 $height 12 air")
                    command("summon cow 6.5 $height 12.5 {NoAI:1b,Silent:1b}")
                }
                yield(after(1200))
                for (active in listOf(false, true)) {
                    Walls.enabled = active
                    Walls.blocks = 0
                    Walls.mobs = 0
                    yield(after(500))
                    shoot("$kind-$active")
                    val skipped = if (kind == "chest") Walls.blocks else Walls.mobs
                    val floor = shots.getValue("floor")
                    val shaded = shots.getValue("$kind-$active")
                    val dark = floor.indices.count { (floor[it] shr 8 and 255) - (shaded[it] shr 8 and 255) > 24 }
                    println("WORLD hidden $kind $active height=$height skipped=$skipped shadow=$dark")
                    check((skipped > 0) == active && dark > 100)
                }
                check(compare("$kind-false", "$kind-true").first <= 1)
            }
            return
        }
        if (label.endsWith("-budget")) check(Optimizations.chunkBudget)
        val initialYields = PacketBudget.yieldsTotal
        sample("crowd")
        command("fill -16 200 7 16 210 7 stone")
        yield(after(2000))
        shoot("wall")
        sample("wall")
        command("tick unfreeze")
        for (distance in listOf(16, 32)) {
            batchSizes.set(0)
            mc.options.renderDistance().set(distance)
            mc.options.broadcastOptions()
            command("tp @s 1500.5 130 1500.5 0 20")
            sample("load-$distance")
            yield(after(20000))
            check(mc.options.effectiveRenderDistance >= distance)
            sample("view-$distance")
            val settled = mc.level!!.chunkSource.loadedChunksCount
            if (Optimizations.localChunks) {
                // A count alone can include stale chunks from before the teleport.
                val view = net.minecraft.server.level.ChunkTrackingView.of(mc.player!!.chunkPosition(), distance)
                var expected = 0
                var missing = 0
                view.forEach { pos ->
                    expected++
                    if (mc.level!!.chunkSource.getChunk(pos.x, pos.z,
                            net.minecraft.world.level.chunk.status.ChunkStatus.FULL, false) == null) missing++
                }
                println("WORLD coverage distance=$distance expected=$expected missing=$missing")
                check(expected > 0 && missing == 0)
            }
            sample("flight-$distance", true)
            check(mc.player!!.z > 1660)
            val peak = batchSizes.get()
            println("WORLD delivery distance=$distance local=${Optimizations.localChunks} maxBatch=$peak settled=$settled")
            if (Optimizations.localChunks) check(peak in 1..32) { "Unexpected full chunk batch size $peak" }
        }
        if (PacketBudget.enabled) check(PacketBudget.yieldsTotal > initialYields) {
            "The workload did not exercise packet pacing"
        }
        if (Optimizations.chunkBudget) check(Optimizations.distantCopies > 0 && Optimizations.deferredCopies > 0)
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
        if (part == "stalls") {
            select(packs.last())
            repeat(4) { sample("complementary-$it") }
            return
        }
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

    /** Entities, block entities, an item in the hand and tinted glass in the light of a low sun. */
    private suspend fun SequenceScope<() -> Boolean>.castScene() {
        command("tick unfreeze")
        command("time set 3000")
        command("fill -8 200 2 8 204 9 air")
        val still = "NoAI:1b,Silent:1b,PersistenceRequired:1b"
        command("summon pig -3.5 200 6.5 {$still,Rotation:[150f,0f]}")
        command("summon spider 3.5 200 7.5 {$still,Rotation:[160f,0f]}")
        command("summon slime 5.5 200 5.5 {$still,Size:1,Rotation:[180f,0f]}")
        command("summon armor_stand 0.5 200 7.5 {ShowArms:1b,Rotation:[180f,0f],equipment:{" +
            listOf("head" to "helmet", "chest" to "chestplate", "legs" to "leggings", "feet" to "boots").joinToString(",") { (slot, item) ->
                "$slot:{id:diamond_$item,count:1,components:{enchantment_glint_override:true}}" } + "}}")
        command("setblock -1 200 5 chest[facing=north]")
        command("setblock 2 200 5 oak_sign[rotation=8]")
        command("setblock -2 200 8 red_banner[rotation=8]")
        command("fill -7 200 5 -7 202 7 red_stained_glass")
        command("fill -8 200 9 -6 202 9 blue_stained_glass")
        command("item replace entity @s weapon.mainhand with diamond_sword[enchantment_glint_override=true]")
        command("tp @s 0.5 200 0.5 0 12")
        yield(after(2500))
        command("tick freeze")
        yield(after(1000))
    }

    private suspend fun SequenceScope<() -> Boolean>.cast() {
        packScene()
        castScene()
        shoot("vanilla")
        val packs = Files.list(Path.of("../packs")).use { it.filter { p -> p.toString().endsWith(".zip") }.sorted().toList() }
        for (pack in packs) {
            val name = pack.fileName.toString().removeSuffix(".zip")
            WorldEffects.choose("zip:" + pack.toAbsolutePath().normalize())
            yield { WorldEffects.status.let { !it.startsWith("Waiting") && !it.startsWith("Preparing") } }
            yield(after(4000))
            println("WORLD $name ${WorldEffects.status} gpu=${WorldEffects.gpuMs}ms notes=${WorldEffects.notes}")
            if (!WorldEffects.status.startsWith("Active")) continue
            castShots(name) { resemble("$name$it", "reference-iris-$name-cast$it") }
        }
    }

    private suspend fun SequenceScope<() -> Boolean>.castShots(name: String, compare: (String) -> Unit) {
        shoot(name)
        compare("")
        command("tp @s 0.5 200 -2.5 0 25")
        yield(after(1500))
        shoot("$name-low")
        compare("-low")
        mc.options.cameraType = CameraType.THIRD_PERSON_FRONT
        yield(after(1500))
        shoot("$name-player")
        compare("-player")
        mc.options.cameraType = CameraType.FIRST_PERSON
        command("weather rain")
        command("tick unfreeze")
        yield(after(6500))
        shoot("$name-rain")
        compare("-rain")
        command("weather clear")
        command("tp @s 0.5 200 0.5 0 12")
        // Rain fades over five seconds of game time, and the next pack must not see any.
        yield(after(6000))
        command("tick freeze")
    }

    /** Every kind of object in a color of its own, chosen by the ids a pack gives it. */
    private suspend fun SequenceScope<() -> Boolean>.features() {
        val pack = Files.createTempFile(Path.of("."), "features-", ".zip")
        try {
            ZipOutputStream(Files.newOutputStream(pack)).use { zip ->
                fun file(name: String, text: String) {
                    zip.putNextEntry(ZipEntry("shaders/$name"))
                    zip.write(text.toByteArray())
                }
                fun shader(name: String, code: String) {
                    file("$name.vsh", "#version 120\nvarying vec2 uv; void main() { gl_Position = ftransform(); uv = gl_MultiTexCoord0.xy; }")
                    file("$name.fsh", "#version 120\nuniform sampler2D tex; varying vec2 uv; uniform int entityId, blockEntityId, currentRenderedItemId, heldItemId;\n" +
                        "void main() { vec4 t = texture2D(tex, uv); vec3 c = vec3(1.0); $code gl_FragColor = vec4(c, t.a); }")
                }
                shader("gbuffers_terrain", "c = vec3(0.5);")
                shader("gbuffers_entities", "c = entityId == 11 ? vec3(1.0, 0.0, 0.0) : entityId == 12 ? vec3(1.0, 1.0, 0.0) : " +
                    "entityId == 13 && currentRenderedItemId == 32 ? vec3(1.0, 0.0, 1.0) : vec3(0.0);")
                shader("gbuffers_block", "c = blockEntityId == 21 ? vec3(0.0, 1.0, 0.0) : vec3(0.0);")
                shader("gbuffers_beaconbeam", "c = vec3(0.0, 1.0, 1.0); t.a = 1.0;")
                shader("gbuffers_damagedblock", "c = vec3(1.0, 0.0, 1.0); t.a = 1.0;")
                shader("gbuffers_lightning", "c = vec3(1.0, 0.5, 0.0); t.a = 1.0;")
                file("shaders.properties", "blend.gbuffers_damagedblock=off\nblend.gbuffers_lightning=off")
                shader("gbuffers_clouds", "c = vec3(1.0, 0.0, 1.0); t.a = 1.0;")
                shader("gbuffers_weather", "c = vec3(0.0, 1.0, 1.0); t.a = 1.0;")
                shader("gbuffers_hand", "c = currentRenderedItemId == 31 || heldItemId == 33 ? vec3(0.0, 0.0, 1.0) : vec3(0.0);")
                file("final.fsh", "#version 120\nuniform sampler2D colortex0; varying vec2 texcoord; void main() { gl_FragColor = texture2D(colortex0, texcoord); }")
                file("entity.properties", "entity.11=pig\nentity.12=minecraft:slime\nentity.13=item")
                file("item.properties", "item.31=diamond_sword\nitem.32=stone\nitem.33=filled_map")
                file("block.properties", "block.21=chest")
            }
            mc.options.improvedTransparency().set(false)
            castScene()
            command("summon item 1.5 201 4.5 {Item:{id:\"minecraft:stone\",count:1},NoGravity:1b,PickupDelay:32767s}")
            select("zip:" + pack.toAbsolutePath().normalize())
            shoot("colors")
            check(WorldEffects.notes.isEmpty()) { WorldEffects.notes }
            fun expect(name: String, x: Double, y: Double, z: Double, color: Int) {
                val found = shots.getValue("colors")[index(x, y, z)] and 0xffffff
                println("WORLD $name %06x".format(found))
                check(listOf(0, 8, 16).all { abs((found shr it and 255) - (color shr it and 255)) < 12 }) { "$name has the wrong color" }
            }
            expect("pig", -3.5, 200.6, 6.5, 0xff0000)
            expect("slime", 5.5, 200.25, 5.5, 0xffff00)
            expect("armor stand", 0.5, 201.2, 7.4, 0x000000)
            expect("chest", -0.5, 200.4, 5.05, 0x00ff00)
            val sword = shots.getValue("colors").count { it and 0xffff00 == 0 && it and 0xff > 240 }
            val stone = shots.getValue("colors").count { it and 0xffffff == 0xff00ff }
            println("WORLD rendered items sword=$sword stone=$stone")
            check(sword > 2000 && stone > 100) { "Missing held or dropped item material" }
            command("kill @e[type=item,distance=..6]")
            command("tick unfreeze")
            command("item replace entity @s weapon.mainhand with filled_map[map_id=0]")
            command("tp @s 0.5 200 0.5 0 42")
            yield(after(1000))
            shoot("map")
            check(shots.getValue("map").count { it and 0xf8f8f8 == 0xf8 } > 25000) { "The held map is missing" }
            command("item replace entity @s weapon.mainhand with air")
            command("tp @s 0.5 200 0.5 180 0")
            command("fill 1 199 -7 3 199 -5 iron_block")
            command("setblock 2 200 -6 beacon")
            command("setblock -2 200 -6 stone")
            yield(after(5000))
            command("tick freeze")
            command("summon lightning_bolt 0.5 200 -6.5")
            mc.level!!.destroyBlockProgress(9876, net.minecraft.core.BlockPos(-2, 200, -6), 6)
            yield(after(600))
            shoot("special")
            fun special(shot: String) {
                fun pixels(color: Int) = shots.getValue(shot).count { it and 0xf8f8f8 == color }
                val lightning = pixels(0xf88000) + pixels(0xf87800)
                println("WORLD $shot beacon ${pixels(0xf8f8)} damage ${pixels(0xf800f8)} lightning $lightning")
                check(pixels(0xf8f8) > 100) { "The beacon beam is missing" }
                check(pixels(0xf800f8) > 100) { "The damage overlay is missing" }
                check(lightning > 100) { "Lightning is missing" }
            }
            special("special")
            if (System.getenv("VK_INSTANCE_LAYERS") == null) {
                mc.options.improvedTransparency().set(true)
                yield(after(800))
                check(mc.gameRenderer.useImprovedTransparency())
                shoot("special-oit")
                special("special-oit")
                command("tp @s 0.5 200 0.5 0 12")
                yield(after(600))
                shoot("slime-oit")
                val slime = shots.getValue("slime-oit")[index(5.5, 200.25, 5.5)]
                check(slime and 0xf0f0f0 == 0xf0f000) { "The translucent slime lost its pack color" }
            }
            mc.level!!.destroyBlockProgress(9876, net.minecraft.core.BlockPos(-2, 200, -6), -1)
            command("setblock 2 200 -6 air")
            command("setblock -2 200 -6 air")
            command("tick unfreeze")
            // Clouds are at 192.33, below the scene.
            command("tp @s 60.5 190 0.5 0 -10")
            command("gamemode spectator")
            yield(after(2000))
            shoot("clouds")
            check(shots.getValue("clouds").count { it and 0xf8f8f8 == 0xf800f8 } > 5000) { "The clouds are missing" }
            command("gamemode creative")
            command("weather rain")
            command("tick unfreeze")
            command("tp @s 0.5 200 0.5 0 -20")
            yield(after(4000))
            shoot("rain")
            fun share(color: Int) = shots.getValue("rain").count { p -> listOf(0, 8, 16).all { abs((p shr it and 255) - (color shr it and 255)) < 12 } }
            println("WORLD rain ${share(0x00ffff)} pixels")
            check(share(0x00ffff) > 1000) { "The rain is missing" }
            command("weather clear")
        } finally {
            mc.options.improvedTransparency().set(false)
            Files.deleteIfExists(pack)
        }
        // The ghast stands behind the camera and its shadow falls in front of it.
        command("kill @e[type=!player]")
        command("fill -8 200 2 8 204 9 air")
        command("time set 1000")
        command("item replace entity @s weapon.mainhand with air")
        command("tp @s 0.5 200 0.5 90 45")
        yield(after(2500))
        select("Sunlight")
        shoot("lit")
        // Place the chest in a different section. Aim its shadow about three blocks ahead.
        val level = mc.gameRenderer.gameRenderState().levelRenderState
        val height = 200 + (21 / abs(kotlin.math.tan(level.skyRenderState.sunAngle))).toInt()
        command("setblock 18 $height 0 chest")
        yield(after(1500))
        shoot("chest-shadow")
        check(level.blockEntityRenderStates.none { it.blockPos == net.minecraft.core.BlockPos(18, height, 0) }) {
            "The chest is still in the game's visible set"
        }
        val chest = shots.getValue("chest-shadow")
        val lit = shots.getValue("lit")
        val shadow = lit.indices.count { (lit[it] shr 8 and 255) - (chest[it] shr 8 and 255) > 24 }
        println("WORLD chest behind camera shades $shadow pixels")
        check(shadow > 100) { "A chest behind the camera casts no shadow" }
        command("setblock 18 $height 0 air")
        command("summon ghast 6.5 203 0.5 {NoAI:1b,Silent:1b,PersistenceRequired:1b}")
        command("tick unfreeze")
        yield(after(1500))
        shoot("shaded")
        val dark = shots.getValue("lit").zip(shots.getValue("shaded").toList()).count { (a, b) -> (a shr 8 and 255) - (b shr 8 and 255) > 24 }
        println("WORLD shadow from behind covers $dark pixels")
        check(dark > shots.getValue("lit").size / 200) { "An entity behind the camera casts no shadow" }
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
