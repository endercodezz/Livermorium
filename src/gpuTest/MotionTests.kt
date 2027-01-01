// The motion image and antialiasing over time.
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

/** One frame of the world and its motion image. Rows run from the bottom up, as the game stores them. */
internal class MotionFrame(val width: Int, val height: Int, val valid: Boolean, val colors: IntArray, val motion: FloatArray) {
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
internal fun readMotion(done: (MotionFrame) -> Unit) {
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
internal fun look(x: Double, y: Double, z: Double, yaw: Float, pitch: Float) {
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

internal suspend fun SequenceScope<() -> Boolean>.motion() {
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

/** Average difference of the green channel and the share of pixels that differ by more than 24. */
internal fun difference(a: MotionFrame, b: MotionFrame): Pair<Double, Double> {
    val d = a.colors.indices.map { abs(a.green(it) - b.green(it)) }
    return d.average() to d.count { it > 24 }.toDouble() / d.size
}

/** Pixels between a black and a white one above and below that are neither. */
internal fun steps(frame: MotionFrame): Int {
    val w = frame.width
    return (w until frame.colors.size - w).count { i ->
        val a = frame.green(i - w)
        val b = frame.green(i + w)
        minOf(a, b) < 45 && maxOf(a, b) > 120 && frame.green(i) in 50..115
    }
}

internal suspend fun SequenceScope<() -> Boolean>.taa() {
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
