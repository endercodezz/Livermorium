package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.systems.TimerQuery
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.*
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo
import com.mojang.renderpearl.api.textures.AddressMode
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.api.textures.GpuTextureView
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.texture.TextureAtlas
import org.joml.Vector4f
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.shaderc.Shaderc.*
import java.nio.ByteBuffer
import java.util.Optional
import java.util.OptionalDouble
import java.util.Random

/**
 * The game's own limit for cut-out blocks. It prepares the smaller images of their textures for this value,
 * so a lower one fills the gaps in leaves.
 */
private const val CUTOUT = 0.5f

private const val FULLSCREEN = """#version 450
layout(location=0) out vec2 uv;
void main() {
    vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    uv = p;
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

private const val COPY = """#version 450
layout(set=0, binding=0) uniform sampler2D source;
layout(push_constant) uniform Constants { vec4 scale; };
layout(location=0) in vec2 uv;
layout(location=0) out vec4 color;
void main() { color = textureLod(source, uv, 0.0) * scale; }"""

/** Reversed-Z to the 0..1 depth that packs expect. Untouched background stays exactly one. */
private const val DEPTH = """#version 450
layout(set=0, binding=0) uniform sampler2D source;
layout(push_constant) uniform Constants { vec4 terms; };
layout(location=0) in vec2 uv;
layout(location=0) out vec4 depth;
void main() {
    float d = textureLod(source, uv, 0.0).r;
    float z = terms.y / max(d + terms.x, 1e-9);
    float far = terms.w, near = terms.z;
    float gl = far * (z - near) / (z * (far - near));
    depth = vec4(d <= 0.0 ? 1.0 : clamp(gl, 0.0, 0.99999994));
}"""

/** Adds what the game drew over an 8-bit copy of the frame to the pack's own, wider image. */
private const val MERGE = """#version 450
layout(set=0, binding=0) uniform sampler2D source;
layout(set=0, binding=1) uniform sampler2D before;
layout(set=0, binding=2) uniform sampler2D after;
layout(push_constant) uniform Constants { vec4 scale; };
layout(location=0) in vec2 uv;
layout(location=0) out vec4 color;
void main() {
    vec4 base = textureLod(source, uv, 0.0);
    vec3 change = textureLod(after, uv, 0.0).rgb - textureLod(before, uv, 0.0).rgb;
    color = vec4(max(base.rgb + change * scale.rgb, 0.0), base.a);
}"""

/** SPIR-V for the renderer's own passes, compiled with the pack. */
internal class Utilities {
    val vertex = compileShader("lv.vert", shaderc_vertex_shader, FULLSCREEN)
    val copy = compileShader("copy.frag", shaderc_fragment_shader, COPY)
    val depth = compileShader("depth.frag", shaderc_fragment_shader, DEPTH)
    val merge = compileShader("merge.frag", shaderc_fragment_shader, MERGE)
}

private class Image(device: GpuDevice, label: String, format: GpuFormat, val width: Int, val height: Int, mips: Int = 1) :
    AutoCloseable {
    val texture: GpuTexture = device.createTexture(label, GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_COPY_SRC or
        GpuTexture.USAGE_TEXTURE_BINDING or GpuTexture.USAGE_RENDER_ATTACHMENT, format, width, height, 1, mips)
    val view: GpuTextureView = device.createTextureView(texture, 0, mips)
    /** Render attachments and downsampling address one level at a time. */
    val levels: List<GpuTextureView> = if (mips == 1) listOf(view) else List(mips) { device.createTextureView(texture, it, 1) }

    override fun close() {
        if (levels.size > 1) levels.forEach { it.close() }
        view.close()
        texture.close()
    }
}

private class Buffer(val clear: Boolean, val white: Boolean, var front: Image, var back: Image) : AutoCloseable {
    fun flip() { front = back.also { back = front } }
    override fun close() { front.close(); back.close() }
}

/**
 * GPU objects for one prepared plan. Created, used and closed on the render thread.
 * RenderPearl delays destruction until submitted frames finish.
 */
internal class Chain(val device: GpuDevice, val format: GpuFormat, val source: Prepared, private val utilities: Utilities) :
    AutoCloseable {
    private val plan = source.plan
    private val opaquePasses = source.passes.filter { !it.late }
    private val latePasses = source.passes.filter { it.late }
    private val formats = plan.buffers.associate { it.index to GpuFormat.valueOf(it.format) }
    private val mipmapped = plan.passes.flatMap { it.mipmaps }.toSet()
    private val pipelines = HashMap<Stage, CompiledRenderPipeline>()
    private val copies = HashMap<Pair<GpuFormat, Boolean>, CompiledRenderPipeline>()
    private lateinit var depthPipeline: CompiledRenderPipeline
    private var mergePipeline: CompiledRenderPipeline? = null
    private var backdropPipeline: CompiledRenderPipeline? = null
    private val skyPipelines = HashMap<SkyShape, CompiledRenderPipeline>()
    private val buffers = HashMap<Int, Buffer>()
    private val depths = ArrayList<Image>()
    private var width = 0
    private var height = 0
    private var phase = 0
    private var begun = false
    private var inFrame = false
    /** Terrain the game prepared this frame and a pack program draws. */
    private var chunks: ChunkSectionsToRender.DrawIndirect? = null
    private var waterMask: GpuTextureView? = null
    /** Set while the game draws its sky, used by [opaque] in the same frame. */
    var sky: SkyFrame? = null
    /** The pack replaced part of the game's image this frame. */
    private var replaced = false
    /** The main target as the game last saw it, before it draws translucent objects. */
    private var snapshot: Image? = null
    private val owned = ArrayList<AutoCloseable>()
    private val state = FrameState(plan.sunRotation, plan.shadow?.distance ?: 160f, source.itemIds)
    private val phases = List(3) { GpuTimer() }
    private val passes = linkedMapOf<String, GpuTimer>()
    private val uniforms = own(device.createBuffer({ "Livermorium uniforms" },
        GpuBuffer.USAGE_UNIFORM or GpuBuffer.USAGE_COPY_DST, 16384))
    private val linear = own(device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
        FilterMode.LINEAR, FilterMode.LINEAR, 1, OptionalDouble.empty()))
    private val nearest = own(device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
        FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.of(0.0)))
    private val repeat = own(device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT,
        FilterMode.LINEAR, FilterMode.LINEAR, 1, OptionalDouble.of(0.0)))
    private val terrainSampler = own(device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
        FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty()))
    private val flat = own(Image(device, "lv-flat", GpuFormat.RGBA8_UNORM, 1, 1))
    private val blocks = if (source.shadow == null && source.terrain == null) null else own(device.createBuffer(
        { "Livermorium blocks" }, GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER or GpuBuffer.USAGE_COPY_DST, source.blockIds.size * 4L))
    private val black = own(Image(device, "lv-missing", GpuFormat.RGBA8_UNORM, 1, 1))
    private val white = own(Image(device, "lv-lit", GpuFormat.RGBA8_UNORM, 1, 1))
    private val shadowColors = plan.shadow?.let { shadow -> shadow.pass.targets.associateWith {
        own(Image(device, "lv-shadow-color$it", GpuFormat.RGBA8_UNORM, shadow.size, shadow.size)) } }.orEmpty()
    private val shadowDepth = plan.shadow?.let { own(Image(device, "lv-shadow-depth", GpuFormat.D32_FLOAT, it.size, it.size)) }
    private val custom = ArrayList<Pair<TexturePlan, Image>>()
    private val noise: Image
    /** Sections drawn into the most recent shadow map. */
    var casters = 0
        private set
    val gpuMs get() = phases.sumOf { it.ms.toDouble() }.toFloat()
    fun passTimes() = passes.mapNotNull { (name, timer) ->
        if (timer.used) name to timer.ms else null
    }

    private val draws = source.terrain != null || source.skyTextured != null
    private val dome = if (source.skyBasic == null) null else own(SkyFrame.dome(device))

    private val Stage.sky get() = this === source.skyBasic || this === source.skyTextured
    private val Stage.camera get() = this === source.terrain || this === source.water
    private val Stage.late get() = plan.name.startsWith("composite") || plan.name == "final"
    private fun <T : AutoCloseable> own(item: T): T = item.also { owned += it }

    init {
        val encoder = device.createCommandEncoder()
        encoder.clearColorTexture(black.texture, Vector4f(0f))
        encoder.clearColorTexture(white.texture, Vector4f(1f))
        encoder.clearColorTexture(flat.texture, Vector4f(0.5f, 0.5f, 1f, 1f))
        blocks?.let {
            val data = MemoryUtil.memAlloc(source.blockIds.size * 4)
            try {
                data.asIntBuffer().put(source.blockIds)
                encoder.writeToBuffer(it.slice(), data)
            } finally { MemoryUtil.memFree(data) }
        }
        noise = own(Image(device, "lv-noise", GpuFormat.RGBA8_UNORM, plan.noise, plan.noise))
        val random = ByteArray(plan.noise * plan.noise * 4)
        Random(0).nextBytes(random)
        upload(noise, random)
        for ((texture, bytes) in source.images) {
            NativeImage.read(bytes).use { image ->
                val target = own(Image(device, "lv-custom", GpuFormat.RGBA8_UNORM, image.width, image.height))
                encoder.writeToTexture(target.texture, image.pixelBytes, 0, 0, 0, 0, image.width, image.height)
                custom += texture to target
            }
        }
    }

    private fun upload(image: Image, bytes: ByteArray) {
        val data = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        try {
            device.createCommandEncoder().writeToTexture(image.texture, data, 0, 0, 0, 0, image.width, image.height)
        } finally { MemoryUtil.memFree(data) }
    }

    /** Driver compilation is synchronous, so build one pipeline per call. Returns the number left. */
    fun build(): Int {
        val waiting = listOfNotNull(source.shadow, source.terrain, source.water).plus(source.passes).filter { it !in pipelines }
        val next = waiting.firstOrNull()
        if (next != null) {
            pipelines[next] = compile(next)
            return waiting.size
        }
        val shapes = SkyShape.entries.filter { shape(it) != null && it !in skyPipelines }
        shapes.firstOrNull()?.let {
            skyPipelines[it] = compile(shape(it)!!, it)
            return shapes.size
        }
        if (!::depthPipeline.isInitialized) {
            depthPipeline = utility("depth", utilities.depth, GpuFormat.R32_FLOAT)
            for (format in formats.values.toSet()) copies[format to false] = utility("copy", utilities.copy, format)
            copies[format to true] = utility("output", utilities.copy, format, ColorTargetState.WRITE_COLOR)
            if (source.skyTextured != null) backdropPipeline = utility("backdrop", utilities.copy, formats.getValue(0),
                depth = background)
            if (draws) mergePipeline = utility("merge", utilities.merge, formats.getValue(0),
                samplers = listOf("source", "before", "after"))
        }
        return 0
    }

    private fun shape(shape: SkyShape) = if (shape.textured) source.skyTextured else source.skyBasic

    private fun module(name: String, type: ShaderType, bytes: ByteArray): SpvModule {
        val buffer = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        return try {
            // SpvModule.close owns this allocation after successful validation.
            device.createSpvModule(name, buffer, type, "main")
        } catch (e: Throwable) {
            MemoryUtil.memFree(buffer)
            throw e
        }
    }

    private fun pipeline(name: String, vertex: ByteArray, fragment: ByteArray, info: (List<SpvModule>) -> CreateInfo) =
        module("$name.vert", ShaderType.VERTEX, vertex).use { v ->
            module("$name.frag", ShaderType.FRAGMENT, fragment).use { f ->
                checkNotNull(device.compilePipeline(info(listOf(v, f))).finishCompile()) { "Pipeline $name was rejected" }
            }
        }

    private fun utility(name: String, fragment: ByteArray, target: GpuFormat, mask: Int = ColorTargetState.WRITE_ALL,
        samplers: List<String> = listOf("source"), depth: DepthStencilState? = null) =
        pipeline(name, utilities.vertex, fragment) { shaders ->
            CreateInfo("livermorium/$name", shaders, emptyList(), emptyList(),
                samplers.mapIndexed { i, it -> CreateInfo.Uniform(it, 0, i, UniformType.COMBINED_IMAGE_SAMPLER, null) }, 16, depth,
                PolygonMode.FILL, false, listOf(ColorTargetState(Optional.empty(), mask)), PrimitiveTopology.TRIANGLES,
                (if (depth == null) RenderPassLayout.simple("Livermorium $name", target, 1)
                    else RenderPassLayout.simple("Livermorium $name", target, 1, GpuFormat.D32_FLOAT)).subpass(0))
        }

    private fun layout(stage: Stage): RenderPassLayout {
        val name = "Livermorium " + stage.plan.name
        if (stage === source.shadow) return RenderPassLayout.simple(name, GpuFormat.RGBA8_UNORM,
            stage.plan.targets.size, GpuFormat.D32_FLOAT)
        val targets = stage.plan.targets.map { formats.getValue(it) }
        if (stage.camera || stage.sky) return RenderPassLayout.simple(name, targets[0], *targets.drop(1).toTypedArray(), GpuFormat.D32_FLOAT)
        if (targets.isEmpty()) return RenderPassLayout.simple(name, format, 1)
        return RenderPassLayout.simple(name, targets[0], *targets.drop(1).toTypedArray())
    }

    /** Only pixels that still hold the cleared depth. */
    private val background get() = DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)

    private fun compile(stage: Stage, sky: SkyShape? = null): CompiledRenderPipeline {
        val terrain = stage === source.shadow || stage.camera
        val uniforms = mutableListOf(CreateInfo.Uniform("LvUniforms", 0, UNIFORM_BINDING, UniformType.UNIFORM_BUFFER, null))
        if (terrain) {
            uniforms += CreateInfo.Uniform("lvFaces", 0, TERRAIN_BINDING, UniformType.TEXEL_BUFFER, GpuFormat.RGBA32_UINT)
            uniforms += CreateInfo.Uniform("lvBlocks", 0, BLOCK_BINDING, UniformType.TEXEL_BUFFER, GpuFormat.R32_SINT)
        }
        stage.plan.samplers.mapTo(uniforms) { CreateInfo.Uniform(it.name, 0, it.binding, UniformType.COMBINED_IMAGE_SAMPLER, null) }
        // The final pass writes the game's own target, whose alpha is not the pack's to change.
        val mask = if (!terrain && sky == null && stage.plan.targets.isEmpty()) ColorTargetState.WRITE_COLOR else ColorTargetState.WRITE_ALL
        val layout = layout(stage)
        return pipeline(stage.plan.name, stage.vertex, stage.fragment) { shaders ->
            CreateInfo("livermorium/" + stage.plan.name, shaders,
                if (terrain) listOf(CreateInfo.VertexBuffer(0, DynamicGpuData.CHUNK_SECTION_UBO_SIZE, 1))
                else listOfNotNull(sky?.vertices),
                if (terrain) buildList {
                    add(CreateInfo.AttribBinding(0, 0, 0, GpuFormat.RGB32_SINT))
                    if (stage.camera) add(CreateInfo.AttribBinding(0, 1, 12, GpuFormat.R32_FLOAT))
                    add(CreateInfo.AttribBinding(0, 2, 16, GpuFormat.RG32_SINT))
                } else sky?.attributes.orEmpty(),
                uniforms, if (terrain) 32 else if (sky != null) SKY_CONSTANTS else 0,
                // The camera passes share the game's reversed depth. Shadow casters are drawn from both sides.
                when {
                    stage.camera -> DepthStencilState.DEFAULT
                    sky != null -> background
                    terrain -> DepthStencilState(CompareOp.LESS_THAN, true)
                    else -> null
                }, PolygonMode.FILL, stage.camera,
                List(maxOf(1, stage.plan.targets.size)) { ColorTargetState(blend(stage.plan.blend.getOrNull(it), sky), mask) },
                sky?.topology ?: PrimitiveTopology.TRIANGLES, layout.subpass(0))
        }
    }

    private fun blend(factors: String?, sky: SkyShape?): Optional<BlendFunction> {
        if (factors == "GAME") return Optional.ofNullable(sky?.blend)
        if (factors.isNullOrEmpty()) return Optional.empty()
        val (color, destination, alpha, last) = factors.split(' ').map { BlendFactor.valueOf(it) }
        return Optional.of(BlendFunction(color, destination, alpha, last))
    }

    private fun resize(w: Int, h: Int) {
        if (w == width && h == height) return
        releaseTargets()
        // The renderer does not round a level up to one pixel, so stop at the shorter side.
        val levels = 32 - Integer.numberOfLeadingZeros(minOf(w, h))
        repeat(2) { depths += Image(device, "lv-depth$it", GpuFormat.R32_FLOAT, w, h) }
        for (buffer in plan.buffers) {
            fun image() = Image(device, "lv-colortex${buffer.index}", formats.getValue(buffer.index), w, h,
                if (buffer.index in mipmapped) levels else 1)
            val front = image()
            val back = try { image() } catch (e: Throwable) { front.close(); throw e }
            // OptiFine clears the second buffer to white and the others to black.
            buffers[buffer.index] = Buffer(buffer.clear, buffer.index == 1, front, back)
        }
        if (draws) snapshot = Image(device, "lv-snapshot", format, w, h)
        width = w
        height = h
        // The next capture resets camera history and clears both sides of every buffer.
        state.forget()
    }

    private fun clear(all: Boolean) {
        val encoder = device.createCommandEncoder()
        for (buffer in buffers.values) if (all || buffer.clear) {
            val color = if (buffer.white) Vector4f(1f) else Vector4f(0f)
            encoder.clearColorTexture(buffer.front.texture, color)
            encoder.clearColorTexture(buffer.back.texture, color)
        }
    }

    /** Poll completed queries only. TimerQuery already converts ticks to nanoseconds. */
    private class GpuTimer : AutoCloseable {
        private var query: TimerQuery? = null
        var ms = 0f
        var used = false

        inline fun measure(body: () -> Unit) {
            if (!Client.timing) return body()
            used = true
            val timer = query ?: TimerQuery().also { query = it }
            if (timer.status != TimerQuery.Status.NOT_RECORDING) return body()
            ms = timer.get() / 1e6f
            timer.beginProfile()
            try { body() } finally { timer.endProfile() }
        }

        override fun close() { query?.close() }
    }

    private inline fun timed(stage: Stage, body: () -> Unit) {
        if (!Client.timing) return body()
        // A water fallback can use the same program name as the opaque draw.
        val name = if (stage === source.water && stage.plan.name == source.terrain?.plan?.name)
            "water (${stage.plan.name})" else stage.plan.name
        timed(name, body)
    }

    private inline fun timed(name: String, body: () -> Unit) {
        if (Client.timing) passes.getOrPut(name) { GpuTimer() }.measure(body) else body()
    }

    private inline fun fullscreen(label: String, pipeline: CompiledRenderPipeline, layout: RenderPassLayout,
        targets: List<GpuTextureView>, bind: (RenderPass) -> Unit) {
        val descriptor = RenderPassDescriptor.builder({ "Livermorium $label" }, layout)
        targets.forEach { descriptor.withAttachment(it) }
        device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
            pass.setPipeline(pipeline)
            bind(pass)
            pass.draw(3, 1, 0, 0)
        }
    }

    private fun blit(label: String, pipeline: CompiledRenderPipeline, target: GpuTextureView, format: GpuFormat,
        input: GpuTextureView, sampler: GpuSampler, x: Float, y: Float, z: Float, w: Float) {
        MemoryStack.stackPush().use { stack ->
            val constants: ByteBuffer = stack.malloc(16).putFloat(x).putFloat(y).putFloat(z).putFloat(w).flip()
            fullscreen(label, pipeline, RenderPassLayout.simple("Livermorium $label", format, 1), listOf(target)) {
                it.setUniform("source", input, sampler)
                it.pushConstants(constants)
            }
        }
    }

    private fun copyDepth(main: RenderTarget, index: Int) = blit("depth", depthPipeline, depths[index].view, GpuFormat.R32_FLOAT,
        main.depthTextureView!!, nearest, state.depth[0], state.depth[1], state.depth[2], state.depth[3])

    private fun load(main: RenderTarget) {
        val gain = plan.gain
        val target = buffers.getValue(0).front
        val format = formats.getValue(0)
        blit("load", copies.getValue(format to false), target.levels[0], format, main.colorTextureView!!, nearest, gain, gain, gain, 1f)
    }

    private fun store(main: RenderTarget) {
        val gain = 1 / plan.gain
        blit("store", copies.getValue(format to true), main.colorTextureView!!, format,
            buffers.getValue(0).front.levels[0], nearest, gain, gain, gain, 1f)
    }

    /** A texture cannot be read while attached, so each level is drawn in the back image and copied over. */
    private fun mipmaps(index: Int) {
        val buffer = buffers.getValue(index)
        val format = formats.getValue(index)
        val (front, back) = buffer.front to buffer.back
        for (i in 1 until front.levels.size) {
            blit("mip", copies.getValue(format to false), back.levels[i], format, front.levels[i - 1], linear, 1f, 1f, 1f, 1f)
            device.createCommandEncoder().copyTextureToTexture(back.texture, front.texture, i, 0, 0, 0, 0,
                front.texture.getWidth(i), front.texture.getHeight(i))
        }
    }

    private fun bind(pass: RenderPass, stage: Stage, atlas: Pair<GpuTextureView, GpuSampler>? = null) {
        pass.setUniform("LvUniforms", uniforms.slice(0, uniformSize))
        for (sampler in stage.plan.samplers) {
            val name = sampler.name
            val image = custom.lastOrNull { (t, _) -> t.resource == name && stage.plan.name.startsWith(t.prefix) }?.second
            when {
                image != null -> pass.setUniform(name, image.view, repeat)
                name.startsWith("colortex") -> {
                    val index = name.drop(8).toInt()
                    val buffer = buffers.getValue(index)
                    // Geometry draws into the current image, which cannot be read at the same time.
                    val attached = (stage.camera || stage.sky) && index in stage.plan.targets
                    pass.setUniform(name, (if (attached) buffer.back else buffer.front).view, linear)
                }
                name == "depthtex0" -> pass.setUniform(name, depths[phase].view, nearest)
                name == "depthtex1" -> pass.setUniform(name, depths[0].view, nearest)
                name.startsWith("shadowtex") -> pass.setUniform(name, (shadowDepth ?: white).view, nearest)
                name.startsWith("shadowcolor") ->
                    pass.setUniform(name, (shadowColors[name.drop(11).toInt()] ?: white).view, linear)
                name == "noisetex" -> pass.setUniform(name, noise.view, repeat)
                name == "atlas" && stage.sky -> atlas.let { pass.setUniform(name, it?.first ?: white.view, it?.second ?: nearest) }
                name == "atlas" -> pass.setUniform(name, Minecraft.getInstance().textureManager
                    .getTexture(TextureAtlas.LOCATION_BLOCKS).textureView(), if (stage.camera) terrainSampler else nearest)
                name == "lightmap" -> pass.setUniform(name, Minecraft.getInstance().gameRenderer.levelLightmap(), linear)
                name == "normals" -> pass.setUniform(name, flat.view, nearest)
                name == "watermask" -> pass.setUniform(name, waterMask ?: black.view, nearest)
                else -> pass.setUniform(name, black.view, nearest)
            }
        }
    }
    private var uniformSize = 16L

    private fun run(stages: List<Stage>, main: RenderTarget) {
        for (stage in stages) timed(stage) {
            stage.plan.mipmaps.forEach(::mipmaps)
            val targets = if (stage.plan.targets.isEmpty()) listOf(main.colorTextureView!!)
                else stage.plan.targets.map { buffers.getValue(it).back.levels[0] }
            fullscreen(stage.plan.name, pipelines.getValue(stage), layout(stage), targets) { bind(it, stage) }
            stage.plan.flips.forEach { buffers.getValue(it).flip() }
        }
    }

    private fun shadow(stage: Stage) = timed(stage) {
        val terrain = if (Casters.available) Casters.collect(state.shadowView, source.plan.shadow!!.distance,
            state.block, state.offset) else null
        casters = terrain?.count ?: 0
        val descriptor = RenderPassDescriptor.builder({ "Livermorium shadow" }, layout(stage))
        stage.plan.targets.forEach { descriptor.withAttachment(shadowColors.getValue(it).view, Vector4f(1f)) }
        descriptor.withAttachment(shadowDepth!!.view, 1f)
        device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
            if (terrain == null) return@use
            geometry(pass, stage)
            terrain.draw(pass)
        }
    }

    private fun geometry(pass: RenderPass, stage: Stage) {
        pass.setPipeline(pipelines.getValue(stage))
        bind(pass, stage)
        pass.setUniform("lvBlocks", blocks!!.slice())
        place(pass, -1f)
    }

    /** Set the camera's block and the alpha a fragment must exceed. A negative limit keeps every fragment. */
    private fun place(pass: RenderPass, limit: Float) {
        MemoryStack.stackPush().use { stack ->
            val constants = stack.calloc(32)
            state.block.forEachIndexed { i, v -> constants.putInt(i * 4, v) }
            state.offset.forEachIndexed { i, v -> constants.putFloat(16 + i * 4, v) }
            constants.putFloat(28, limit)
            pass.pushConstants(constants)
        }
    }

    /** Draw the game's visible terrain into the pack's buffers, tested against the game's depth. */
    private fun terrain(stage: Stage, main: RenderTarget, visible: ChunkSectionsToRender.DrawIndirect, layers: List<ChunkSectionLayer>) = timed(stage) {
        stage.plan.mipmaps.forEach(::mipmaps)
        val descriptor = RenderPassDescriptor.builder({ "Livermorium " + stage.plan.name }, layout(stage))
        stage.plan.targets.forEach { descriptor.withAttachment(buffers.getValue(it).front.levels[0]) }
        descriptor.withAttachment(main.depthTextureView!!)
        device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
            geometry(pass, stage)
            for (layer in layers) {
                place(pass, if (layer == ChunkSectionLayer.CUTOUT) CUTOUT else -1f)
                Casters.visible(pass, visible, layer)
            }
        }
    }

    /** Replace the game's sky wherever nothing else was drawn. */
    private fun sky(frame: SkyFrame, main: RenderTarget) {
        // Packs expect the fog color behind their sky, not the sky the game has already drawn.
        timed("lv/backdrop") {
            val layout = RenderPassLayout.simple("Livermorium backdrop", formats.getValue(0), 1, GpuFormat.D32_FLOAT)
            val descriptor = RenderPassDescriptor.builder({ "Livermorium backdrop" }, layout)
            descriptor.withAttachment(buffers.getValue(0).front.levels[0])
            descriptor.withAttachment(main.depthTextureView!!)
            MemoryStack.stackPush().use { stack ->
                val gain = plan.gain
                val color = stack.malloc(16).putFloat(frame.fog.x * gain).putFloat(frame.fog.y * gain)
                    .putFloat(frame.fog.z * gain).putFloat(1f).flip()
                device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
                    pass.setPipeline(backdropPipeline!!)
                    pass.setUniform("source", white.view, nearest)
                    pass.pushConstants(color)
                    pass.draw(3, 1, 0, 0)
                }
            }
        }
        val draws = frame.draws(state.view, plan.sunRotation, dome, plan.hidden)
        for ((textured, group) in draws.groupBy { it.shape.textured }.toSortedMap()) {
            val stage = (if (textured) source.skyTextured else source.skyBasic)!!
            timed(stage) {
                stage.plan.mipmaps.forEach(::mipmaps)
                val descriptor = RenderPassDescriptor.builder({ "Livermorium " + stage.plan.name }, layout(stage))
                stage.plan.targets.forEach { descriptor.withAttachment(buffers.getValue(it).front.levels[0]) }
                descriptor.withAttachment(main.depthTextureView!!)
                device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
                    for (draw in group) {
                        pass.setPipeline(skyPipelines.getValue(draw.shape))
                        bind(pass, stage, if (!textured) null else if (draw.flash) frame.flashTexture else frame.texture)
                        SkyFrame.draw(pass, draw)
                    }
                }
            }
        }
    }

    /** True when the pack draws these layers of the world in this frame. */
    fun takes(sections: ChunkSectionsToRender, layers: Array<ChunkSectionLayer>, mask: GpuTextureView?): Boolean {
        // Translucent layers come after opaque(), and only follow terrain that was taken in the same frame.
        if (ChunkSectionLayer.TRANSLUCENT in layers) return source.water != null && chunks === sections
        if (!begun || source.terrain == null || sections !is ChunkSectionsToRender.DrawIndirect) return false
        chunks = sections
        waterMask = mask
        return true
    }

    /** Start the next frame without history. */
    fun forget() = state.forget()

    /** Camera state and shadow map, before the game draws the world. */
    fun begin(main: RenderTarget, strength: Float) = phases[0].measure {
        if (Client.timing) passes.values.forEach { it.used = false }
        chunks = null
        resize(main.width, main.height)
        val jump = state.capture(main.width, main.height, strength)
        val block = state.pack(plan.id)
        uniformSize = block.size.toLong()
        val data = MemoryUtil.memAlloc(block.size).put(block).flip()
        try {
            device.createCommandEncoder().writeToBuffer(uniforms.slice(0, uniformSize), data)
        } finally { MemoryUtil.memFree(data) }
        timed("lv/clear") { clear(all = jump) }
        phase = 0
        source.shadow?.let(::shadow)
        begun = true
    }

    /** Terrain, sky, prepare and deferred passes, then water. Main holds only opaque geometry and the sky. */
    fun opaque(main: RenderTarget, strength: Float) {
        if (!begun) begin(main, strength)
        begun = false
        phases[1].measure {
            val visible = chunks
            val background = sky?.takeIf(source::draws)
            sky = null
            replaced = visible != null || background != null
            if (replaced || opaquePasses.isNotEmpty()) timed("lv/load") { load(main) }
            visible?.let { terrain(source.terrain!!, main, it, listOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT)) }
            // After terrain, so hidden parts of an expensive sky are never shaded.
            background?.let { sky(it, main) }
            timed("lv/opaque depth") { copyDepth(main, 0) }
            run(opaquePasses, main)
            if (visible != null && source.water != null) terrain(source.water, main, visible, listOf(ChunkSectionLayer.TRANSLUCENT))
            if (replaced || opaquePasses.isNotEmpty()) timed("lv/store") { store(main) }
            if (replaced) timed("lv/snapshot") {
                device.createCommandEncoder().copyTextureToTexture(main.colorTexture!!, snapshot!!.texture, 0, 0, 0, 0, 0, width, height)
            }
        }
        inFrame = true
    }

    /** Keep the pack's range where the game drew nothing since [opaque]. */
    private fun merge(main: RenderTarget) {
        val buffer = buffers.getValue(0)
        val format = formats.getValue(0)
        MemoryStack.stackPush().use { stack ->
            val constants = stack.mallocFloat(4).put(plan.gain).put(plan.gain).put(plan.gain).put(1f).flip()
            fullscreen("merge", mergePipeline!!, RenderPassLayout.simple("Livermorium merge", format, 1), listOf(buffer.back.levels[0])) {
                it.setUniform("source", buffer.front.view, nearest)
                it.setUniform("before", snapshot!!.view, nearest)
                it.setUniform("after", main.colorTextureView!!, nearest)
                it.pushConstants(MemoryUtil.memByteBuffer(constants))
            }
        }
        buffer.flip()
    }

    /** Composite and final passes over the finished world, before the hand and HUD. */
    fun finish(main: RenderTarget) {
        if (!inFrame) return
        inFrame = false
        val drawn = replaced
        chunks = null
        if (latePasses.isEmpty()) return
        phases[2].measure {
            phase = 1
            timed("lv/final depth") { copyDepth(main, 1) }
            timed(if (drawn) "lv/merge" else "lv/reload") { if (drawn) merge(main) else load(main) }
            run(latePasses, main)
            if (latePasses.last().plan.targets.isNotEmpty()) timed("lv/output") { store(main) }
        }
    }

    private fun releaseTargets() {
        snapshot?.close()
        snapshot = null
        depths.forEach { it.close() }
        depths.clear()
        buffers.values.forEach { it.close() }
        buffers.clear()
        width = 0
        height = 0
    }

    override fun close() {
        releaseTargets()
        phases.forEach { it.close() }
        passes.values.forEach { it.close() }
        pipelines.values.forEach { it.close() }
        skyPipelines.values.forEach { it.close() }
        backdropPipeline?.close()
        copies.values.forEach { it.close() }
        if (::depthPipeline.isInitialized) depthPipeline.close()
        mergePipeline?.close()
        owned.asReversed().forEach { it.close() }
    }
}
