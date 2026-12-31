// Packs: compute programs, images, colored lights and local archives.
package dev.livermorium

import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.command
import dev.livermorium.WorldSmoke.compare
import dev.livermorium.WorldSmoke.index
import dev.livermorium.WorldSmoke.label
import dev.livermorium.WorldSmoke.luminance
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.resemble
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select
import dev.livermorium.WorldSmoke.shoot
import dev.livermorium.WorldSmoke.shootScene
import dev.livermorium.WorldSmoke.shotWidth
import dev.livermorium.WorldSmoke.shots
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.abs
import net.minecraft.client.CameraType
import org.lwjgl.sdl.SDLVideo

internal suspend fun SequenceScope<() -> Boolean>.compute() {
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

internal suspend fun SequenceScope<() -> Boolean>.kernels() {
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

/** The reference pack: every profile, shadows, tinted light, lamp colors, resize, reload and leaving the world with it on. */
internal suspend fun SequenceScope<() -> Boolean>.pack() {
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
internal suspend fun SequenceScope<() -> Boolean>.packSpeed() {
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
internal suspend fun SequenceScope<() -> Boolean>.packLook() {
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

/** Photon stores blocks in an integer volume from its shadow program and spreads their colors in compute programs. */
internal suspend fun SequenceScope<() -> Boolean>.lights(voxels: Boolean = false) {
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
internal suspend fun SequenceScope<() -> Boolean>.terrain() {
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

internal suspend fun SequenceScope<() -> Boolean>.packScene() {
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
internal suspend fun SequenceScope<() -> Boolean>.castScene() {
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

internal suspend fun SequenceScope<() -> Boolean>.cast() {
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

internal suspend fun SequenceScope<() -> Boolean>.castShots(name: String, compare: (String) -> Unit) {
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

internal suspend fun SequenceScope<() -> Boolean>.packs() {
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
