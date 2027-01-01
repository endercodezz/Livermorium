// Frame time.
package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.batchSizes
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.compare
import dev.livermorium.WorldSmoke.frames
import dev.livermorium.WorldSmoke.label
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.part
import dev.livermorium.WorldSmoke.profile
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shots
import java.nio.file.Path
import kotlin.math.abs
import org.lwjgl.sdl.SDLVideo

/** Use the tracker directly for 144 Hz, between two steps of the options slider. */
internal suspend fun SequenceScope<() -> Boolean>.measure(name: String, limit: Int = 260) {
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
    if (part == "heavy" && name != "warm-up") {
        check(mc.window.width == 1920 && mc.window.height == 1080)
        check(WorldEffects.loaded && WorldEffects.failure == null) { WorldEffects.status }
        println("WORLD heavy $name input=${WorldEffects.renderedWidth} chunks=${mc.level!!.chunkSource.loadedChunksCount} " +
            "fps=%.2f".format(java.util.Locale.ROOT, 1000.0 / times.average()))
    }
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

/** Same Vulkan renderer and camera, with only the game's output path changed between launches. */
internal suspend fun SequenceScope<() -> Boolean>.presentation() {
    Reflex.choose(ReflexMode.OFF)
    mc.options.enableVsync().set(false)
    mc.options.inactivityFpsLimit().set(net.minecraft.client.InactivityFpsLimit.MINIMIZED)
    mc.invalidateSurfaceConfiguration()
    packScene()
    select(Preferences.PACK)
    mc.framerateLimitTracker.framerateLimit = 260
    for ((w, h) in listOf(1920 to 1080, 3840 to 2160)) {
        SDLVideo.SDL_SetWindowSize(mc.window.handle(), w, h)
        yield { mc.window.width == w && mc.window.height == h }
        yield(after(3000))
        repeat(3) { round ->
            fun verify() {
                check(mc.windowSurface().isDXGI == label.endsWith("-dxgi")) { "Unexpected output for $label" }
                check(mc.window.width == w && mc.window.height == h)
                check(!Reflex.active && !mc.options.enableVsync().get())
                check(WorldEffects.status.startsWith("Active")) { WorldEffects.status }
            }
            verify()
            sample("$label-${w}x$h-$round")
            verify()
        }
    }
}

/** Walk across positive and negative section boundaries, then teleport and rebuild. */
internal suspend fun SequenceScope<() -> Boolean>.grid() {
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
internal suspend fun SequenceScope<() -> Boolean>.stalls() {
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

internal suspend fun SequenceScope<() -> Boolean>.bench() {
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
internal suspend fun SequenceScope<() -> Boolean>.overlook(x: Int, z: Int) {
    command("gamemode spectator @s")
    command("tp @s $x.5 130 $z.5 0 20")
    yield(after(6000))
    check(abs(mc.player!!.y - 130) < 0.1) { "The player left the viewpoint: ${mc.player!!.y}" }
}

private suspend fun SequenceScope<() -> Boolean>.heavyPacks() {
    check(!Client.timing) { "Disable Frame timing before measuring pack throughput" }
    val available = Dlss.available(com.mojang.blaze3d.systems.RenderSystem.getDevice())
    val modes = if (available) listOf("Off", "dlss_quality") else listOf("Off")
    if (!available) println("WORLD heavy native only: ${Dlss.problem}")
    val names = listOf("photon-shader", "rethinking-voxels")
    // Reverse both orders to give each configuration an early and a late sample.
    repeat(2) { round ->
        for (name in if (round == 0) names else names.reversed()) {
            val path = Path.of("../packs/$name.zip").toAbsolutePath().normalize()
            check(java.nio.file.Files.isRegularFile(path)) { "Missing test pack: $path" }
            val source = "zip:$path"
            for (mode in if (round == 0) modes else modes.reversed()) {
                WorldEffects.choose(source)
                Preferences.save("@fsr", mode)
                select(source)
                check(WorldEffects.casters > 0) { "Missing shadow casters for $name" }
                val width = WorldEffects.renderedWidth
                check(if (mode == "Off") width == 1920 else width in 1270..1290 && Dlss.problem == null) {
                    "$name $mode at $width: ${Dlss.problem}"
                }
                measure("$name $mode round $round")
                check(WorldEffects.renderedWidth == width && WorldEffects.casters > 0)
                if (round == 0) shoot("$name-$mode")
            }
        }
    }
}

internal suspend fun SequenceScope<() -> Boolean>.speed() {
    if (part == "heavy") select("Off")
    command("tick unfreeze")
    overlook(1500, -1500)
    yield(after(20_000))
    command("tick freeze")
    yield { mc.levelRenderer.hasRenderedAllSections() }
    measure("warm-up")
    shoot("terrain")
    println("WORLD chunks ${mc.level!!.chunkSource.loadedChunksCount} at ${mc.player!!.position()}")
    if (part == "heavy") return heavyPacks()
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
