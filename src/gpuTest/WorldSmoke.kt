package dev.livermorium

import com.mojang.blaze3d.platform.NativeImage
import net.minecraft.client.Minecraft
import net.minecraft.client.Screenshot
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.client.tutorial.TutorialSteps
import net.minecraft.world.level.GameType
import net.minecraft.world.level.LevelSettings
import net.minecraft.world.level.WorldDataConfiguration
import net.minecraft.world.level.levelgen.WorldOptions
import net.minecraft.world.level.levelgen.presets.WorldPresets
import org.joml.Matrix4f
import org.joml.Vector4f
import java.nio.file.Files
import java.nio.file.Path
import kotlin.math.abs

/**
 * Only present in the opt-in test client, which has its own working directory.
 * Parts: "image" compares frames, "life" covers window and reload events, "packs" runs local packs,
 * "terrain" repeats the "life" events while local packs draw the terrain,
 * "fade" measures coverage on a newly loaded wall,
 * "sky" checks coverage and direction of pack skies,
 * "items" checks both hands and edits the selected ZIP in place,
 * "motion" moves the last frame along the motion image and compares it with the next one,
 * "moving" traces a falling block, a piston, particles and water,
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
    val part = System.getProperty("lv.worldTest")
    val label = part + System.getProperty("lv.runSuffix").orEmpty()
    var frames: ArrayList<Long>? = null
    internal var profile: FrameProfile? = null
    private val deadline = System.nanoTime() + 240_000_000_000L
    val shots = HashMap<String, IntArray>()
    var shotWidth = 0
    var ready: () -> Boolean = { true }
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

    val mc get() = Minecraft.getInstance()
    fun after(milliseconds: Long): () -> Boolean {
        val end = System.nanoTime() + milliseconds * 1_000_000
        return { System.nanoTime() > end }
    }
    fun command(text: String) {
        val server = checkNotNull(mc.singleplayerServer)
        server.execute {
            val player = server.playerList.players.first()
            server.commands.performPrefixedCommand(player.createCommandSourceStack().withSuppressedOutput()
                .withPermission(net.minecraft.server.permissions.PermissionSet.ALL_PERMISSIONS), text)
        }
    }

    suspend fun SequenceScope<() -> Boolean>.select(source: String) {
        WorldEffects.choose(source)
        yield { WorldEffects.failure != null || source == "Off" && WorldEffects.status == "Off" || WorldEffects.status.startsWith("Active") }
        check(WorldEffects.failure == null) { WorldEffects.status }
        check(source == "Off" || WorldEffects.splitsWorld)
        yield(after(700))
        println("WORLD ${Preferences.label(source)} ${WorldEffects.status} casters=${WorldEffects.casters} gpu=${WorldEffects.gpuMs}ms")
        check(source == "Off" || WorldEffects.status.startsWith("Active")) { WorldEffects.status }
    }

    suspend fun SequenceScope<() -> Boolean>.shoot(name: String) {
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
    suspend fun SequenceScope<() -> Boolean>.shootScene(name: String) {
        val file = Path.of("../shots/$label-$name.png")
        val previous = if (Files.exists(file)) Files.readAllBytes(file) else null
        mc.gui.hud.toggle()
        yield(after(300))
        shoot(name)
        mc.gui.hud.toggle()
        previous?.let { resemble(name, "previous run", it) }
    }

    fun resemble(name: String, reference: String) {
        val file = Path.of("../shots/$reference.png")
        if (Files.exists(file)) resemble(name, reference, Files.readAllBytes(file))
        else println("WORLD no $reference to compare with")
    }

    /** Reports the sky and the ground apart, because clouds move with the time since the start. */
    fun resemble(name: String, reference: String, bytes: ByteArray) {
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
    fun compare(a: String, b: String): Pair<Int, Double> {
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

    fun luminance(shot: String, x: Double, y: Double, z: Double) = shots.getValue(shot)[index(x, y, z)]
        .let { (it shr 16 and 255) * 0.3 + (it shr 8 and 255) * 0.6 + (it and 255) * 0.1 }

    /** Pixel that shows a point of the world. */
    fun index(x: Double, y: Double, z: Double): Int {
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
            "fsr3" -> fsr3()
            "fsr3time" -> fsr3Time()
            "fsr3effects" -> fsr3Effects()
            "latency" -> latency()
            "present" -> presentation()
            "reflex" -> reflex()
            "dynamic" -> dynamicResolution()
            "smaa" -> smaa()
            "taa" -> taa()
            "dlss" -> dlss()
            "dlsszip" -> dlssZip()
            "moving" -> moving()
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
            "speed", "power", "profile", "heavy" -> speed()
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
}
