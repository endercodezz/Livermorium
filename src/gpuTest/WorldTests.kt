// What the game draws: batches, materials, new chunks, skies, objects and items.
package dev.livermorium

import dev.livermorium.WorldSmoke.DrawCounts
import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.index
import dev.livermorium.WorldSmoke.largestBatch
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.objects
import dev.livermorium.WorldSmoke.part
import dev.livermorium.WorldSmoke.prepared
import dev.livermorium.WorldSmoke.replayed
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shotWidth
import dev.livermorium.WorldSmoke.shots
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import org.lwjgl.sdl.SDLVideo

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
internal suspend fun SequenceScope<() -> Boolean>.batches() {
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
internal suspend fun SequenceScope<() -> Boolean>.materials() {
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
internal suspend fun SequenceScope<() -> Boolean>.fade() {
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

internal suspend fun SequenceScope<() -> Boolean>.checkColor(name: String, expected: Int) {
    check(WorldEffects.status == "Active: final") { WorldEffects.status }
    shoot(name)
    val pixels = shots.getValue(name)
    // Sample away from the crosshair and hands. The vignette slightly darkens the scene.
    val rgb = pixels[pixels.size / shotWidth / 3 * shotWidth + shotWidth / 2] and 0xffffff
    println("WORLD $part $name rgb=${rgb.toString(16)}")
    check(listOf(0, 8, 16).all { abs((rgb shr it and 255) - (expected shr it and 255)) <= 16 })
}

/** A pack that paints each part of the sky in its own color. Any other color is a gap. */
internal suspend fun SequenceScope<() -> Boolean>.sky() {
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

internal suspend fun SequenceScope<() -> Boolean>.items() {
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

/** Every kind of object in a color of its own, chosen by the ids a pack gives it. */
internal suspend fun SequenceScope<() -> Boolean>.features() {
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
