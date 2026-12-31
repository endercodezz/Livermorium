package dev.livermorium

import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class Smoke {
    @org.junit.Test
    fun shader() {
        check(compileDiagnosticShader().take(4) == listOf<Byte>(3, 2, 35, 7))
    }

    @org.junit.Test
    fun nativeBridge() {
        val temp = Path.of(".tmp").toAbsolutePath()
        Native.load(temp)
        try {
            check(Native.chunkLimit(64f, 0, 32, 2_000_000, 0) == 16)
            check(Native.chunkLimit(Float.NaN, 0, 32, 0, 0) == 0)
            check("p95 1.00" in Native.submit(800, 600, true, LongArray(60) { 1_000_000 }))
            check("gen 2 | 0 frames" in Native.submit(801, 600, false, longArrayOf()))
            check(Native.probe(LongArray(5), byteArrayOf()).startsWith("Error:"))
            check(Native.trace(LongArray(6), ByteArray(20), LongArray(5)).startsWith("Error:"))
            check(Native.trace(LongArray(5), ByteArray(20), LongArray(5)).startsWith("Error:"))
            check(Native.trace(LongArray(6), ByteArray(20), LongArray(4)) == "Error: Invalid ray probe batch")
            val pack = Files.createTempFile(temp, "fixture-", ".zip")
            try {
                ZipOutputStream(Files.newOutputStream(pack)).use {
                    it.putNextEntry(ZipEntry("shaders/final.fsh"))
                    it.write("uniform float time;".toByteArray())
                }
                check("1 uniform lines" in Native.inspect(pack.toString()))
                val folder = Files.createTempDirectory(temp, "import-")
                val installed = folder.resolve(pack.fileName)
                try {
                    check(importPack(pack, folder) == "installed")
                    check(Files.mismatch(pack, installed) == -1L)
                    Files.writeString(pack, "broken")
                    check(importPack(pack, folder) == "duplicate")
                    check("1 uniform lines" in Native.inspect(installed.toString()))
                    Files.delete(installed)
                    check(importPack(pack, folder) == "invalid")
                    check(importPack(folder, folder) == "invalid")
                    check(Files.list(folder).use { it.count() } == 0L)
                } finally {
                    Files.deleteIfExists(installed)
                    Files.delete(folder)
                }
            } finally { Files.deleteIfExists(pack) }
            println("JNI smoke passed")
            val amber = "zip:build/packs/Amber.zip"
            prepare(amber).use {
                check(it.plan.items == null)
                check(it.names == listOf("composite", "final"))
                check(it.plan.gain == 1f && it.plan.notes.isEmpty())
            }
            check("RED 0.8 0.6 0.8 1.0" in Native.plan("options:build/packs/Amber.zip").lines())
            for ((setting, expected) in listOf("RED=0.6" to "0.6", "RED=bad" to "0.8")) {
                val plan = Native.plan("$amber\u001fminecraft:overworld\u001f$setting")
                check("vec3 ( $expected" in plan)
            }
            prepare("Sunlight").use { check(it.names == listOf("shadow", "deferred")) }
            for (world in listOf("overworld", "the_nether", "the_end")) for (profile in listOf("LOW", "MEDIUM", "HIGH", "ULTRA"))
                prepare("Livermorium\u001fminecraft:$world\u001fPROFILE=$profile").use {
                    check(it.terrain != null && it.water != null && it.shadow != null && it.notes.isEmpty()) { it.notes }
                }
            check(RayShaders().screens.size == 4)
            for (world in listOf("overworld", "the_nether", "the_end")) prepare("RTX\u001fminecraft:$world").use {
                check(it.terrain != null && it.water != null && it.shadow == null && it.notes.isEmpty()) { it.notes }
            }
            for (name in listOf("Identity", "Depth", "Monochrome")) prepare(name).use { check(it.names == listOf("final")) }
            check(Native.validate(ByteArray(64), 0).startsWith("Error:"))
            check(runCatching { Native.uniforms(-1, FloatArray(1)) }.exceptionOrNull() is IllegalStateException)
            check(runCatching { Native.asset("build/packs/Amber.zip", "../missing") }.isFailure)
            terrainPack(temp)
            computePack(temp)
            localPacks(temp.resolve("packs"))
        } finally { Native.stop() }
    }

    /** A pack that draws blocks itself, with a block id and a blended water target. */
    private fun terrainPack(temp: Path) {
        val file = Files.createTempFile(temp, "terrain", ".zip")
        try {
            val vertex = """#version 120
                attribute vec4 mc_Entity; varying vec2 uv; varying vec4 tint; varying float water;
                void main() { uv = gl_MultiTexCoord0.xy; tint = gl_Color; water = mc_Entity.x == 8.0 ? 1.0 : 0.0;
                    gl_Position = gl_ProjectionMatrix * gl_ModelViewMatrix * gl_Vertex; }"""
            val fragment = """#version 120
                uniform sampler2D texture; varying vec2 uv; varying vec4 tint; varying float water;
                void main() { /* DRAWBUFFERS:01 */ gl_FragData[0] = texture2D(texture, uv) * tint; gl_FragData[1] = vec4(water); }"""
            val files = mapOf("block.properties" to "block.8=minecraft:water\n", "gbuffers_terrain.vsh" to vertex,
                "item.properties" to "#if MC_VERSION >= 12000\nitem.17=torch mod:lamp\n#else\nitem.1=stone\n#endif\n",
                "gbuffers_terrain.fsh" to fragment, "gbuffers_water.vsh" to vertex, "gbuffers_water.fsh" to fragment,
                "final.fsh" to """#version 120
                    uniform sampler2D colortex1; varying vec2 texcoord;
                    uniform int heldItemId, heldItemId2;
                    void main() { gl_FragColor = texture2D(colortex1, texcoord) * float(heldItemId + heldItemId2); }""")
            ZipOutputStream(Files.newOutputStream(file)).use { zip ->
                for ((name, text) in files) {
                    zip.putNextEntry(ZipEntry("shaders/$name"))
                    zip.write(text.trimIndent().toByteArray())
                }
            }
            prepare("zip:$file\u001fminecraft:overworld").use {
                check(it.notes.isEmpty() && it.names == listOf("final")) { it.notes }
                check(checkNotNull(it.terrain).plan.targets == listOf(0, 1) && checkNotNull(it.water).plan.blend.size == 2)
                check(it.plan.blocks.single().let { block -> block.id == 8 && block.name == "minecraft:water" })
                check(it.plan.items?.map { item -> item.name to item.id } == listOf("minecraft:torch" to 17, "mod:lamp" to 17))
            }
        } finally { Files.delete(file) }
    }

    /** Real SPIR-V from the compiler has to pass the gate, and undersized buffers must not. */
    private fun computePack(temp: Path) {
        fun run(bytes: Int, shared: Int): Result<Unit> {
            val file = Files.createTempFile(temp, "compute", ".zip")
            try {
                val files = mapOf("shaders.properties" to "bufferObject.3 = $bytes",
                    "final.fsh" to "uniform sampler2D colortex1; void main() { gl_FragColor = texture2D(colortex1, vec2(0.5)); }",
                    "composite.csh" to """
                        layout(local_size_x=8, local_size_y=8) in;
                        const vec2 workGroupsRender = vec2(0.5);
                        layout(std430, binding=3) buffer Data { mat3 turn; vec3 color[2]; uint tail[]; } data;
                        layout(rgba16f) uniform image2D colorimg1;
                        layout(r32i) uniform iimage2D colorimg2;
                        uniform float viewWidth;
                        shared vec4 cells[$shared];
                        void main() {
                            cells[gl_LocalInvocationIndex % $shared] = vec4(viewWidth);
                            memoryBarrierShared();
                            barrier();
                            atomicMax(data.tail[0], gl_WorkGroupSize.x);
                            imageAtomicAdd(colorimg2, ivec2(0), 1);
                            data.color[1] = data.turn * cells[0].rgb;
                            imageStore(colorimg1, ivec2(gl_GlobalInvocationID.xy), vec4(data.color[1], 1.0));
                        }""")
                ZipOutputStream(Files.newOutputStream(file)).use { zip ->
                    for ((name, text) in files) {
                        zip.putNextEntry(ZipEntry("shaders/$name"))
                        zip.write(text.trimIndent().toByteArray())
                    }
                }
                return runCatching {
                    prepare("zip:$file\u001fminecraft:overworld").use {
                        check(it.names == listOf("composite.csh", "final") && it.passes.first().shared == shared * 16)
                        val dispatch = checkNotNull(it.plan.passes.first().dispatch)
                        check(dispatch.local.toList() == listOf(8, 8, 1) && dispatch.scale.toList() == listOf(0.5f, 0.5f))
                        check(dispatch.buffers.single().let { b -> b.slot == 3 && b.bytes == bytes })
                    }
                }
            } finally { Files.delete(file) }
        }
        // mat3 takes 48 bytes, two padded colors 32 and one element of the tail 4.
        run(84, 64).getOrThrow()
        check("needs 84 bytes" in run(80, 64).exceptionOrNull()?.message.orEmpty())
        check("Shared memory" in run(84, 4097).exceptionOrNull()?.message.orEmpty())
    }

    /** Packs are not redistributed, so this part only runs where a developer placed them. */
    private fun localPacks(folder: Path) {
        if (!Files.isDirectory(folder)) return
        val packs = Files.list(folder).use { paths -> paths.filter { it.toString().endsWith(".zip") }.sorted().toList() }
        for (pack in packs) for (dimension in listOf("overworld", "the_nether", "the_end")) {
            val report = runCatching {
                prepare("zip:$pack\u001fminecraft:$dimension").use { "${it.names} | ${listOfNotNull(it.terrain, it.water).map { stage -> stage.plan.name }} | ${it.notes}" }
            }.getOrElse { "FAILED ${it.toString().take(600)}" }
            println("PACK ${pack.fileName} $dimension | $report")
        }
    }
}
