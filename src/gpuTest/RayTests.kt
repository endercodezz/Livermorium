// Hardware rays.
package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.index
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shotWidth
import dev.livermorium.WorldSmoke.shots
import kotlin.math.abs
import net.minecraft.client.CameraType
import org.lwjgl.sdl.SDLVideo

/** Hardware rays: exact block and slab shadows, world edits, then resize, reload and FSR. */
internal suspend fun SequenceScope<() -> Boolean>.rtx() {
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
internal suspend fun SequenceScope<() -> Boolean>.showcase() {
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

internal suspend fun SequenceScope<() -> Boolean>.view(name: String, time: Int, place: String, wait: Long = 2600) {
    command("time set $time")
    command("tp @s $place")
    yield(after(wait))
    shoot(name)
    println("WORLD look $name gpu=${WorldEffects.gpuMs}ms ${WorldEffects.passTimes()}")
}

internal suspend fun SequenceScope<() -> Boolean>.rtxLook() {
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
internal fun floor(shot: String, x: Double, z: Double) = shots.getValue(shot)[index(x, 200.0, z)]
    .let { listOf(it shr 16 and 255, it shr 8 and 255, it and 255) }

/** Generated terrain at 1920x1080 and 16 chunks: build progress, memory, GPU time and an image to look at. */
internal suspend fun SequenceScope<() -> Boolean>.rtxLoad() {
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
internal suspend fun SequenceScope<() -> Boolean>.rays() {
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
internal fun groundDifference(a: String, b: String): Double {
    val x = shots.getValue(a)
    val y = shots.getValue(b)
    return (x.size / 2 until x.size).sumOf { i ->
        listOf(16, 8, 0).sumOf { abs((x[i] shr it and 255) - (y[i] shr it and 255)) } / 3.0
    } / (x.size - x.size / 2)
}

/** Mean step between neighboring pixels where the grass begins to use smaller mipmaps. */
internal fun distantDetail(shot: String): Double {
    val pixels = shots.getValue(shot)
    val height = pixels.size / shotWidth
    return (height * 58 / 100 until height * 70 / 100).flatMap { y ->
        (shotWidth * 2 / 5 until shotWidth * 3 / 5).map { x -> y * shotWidth + x }
    }.map { abs((pixels[it] shr 8 and 255) - (pixels[it + 1] shr 8 and 255)) }.average()
}
