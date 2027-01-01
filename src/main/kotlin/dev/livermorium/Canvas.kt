package dev.livermorium

import com.mojang.blaze3d.systems.TimerQuery
import com.mojang.renderpearl.api.GpuFormat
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
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader
import org.lwjgl.util.shaderc.Shaderc.shaderc_vertex_shader
import java.util.Optional
import java.util.OptionalDouble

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
internal class Utilities(val fsr: Fsr? = null, val rays: RayShaders? = null, val smaa: Smaa? = null,
    val gtao: XeGtao? = null, val motion: Motion? = null, val taa: Taa? = null, val dlss: DlssMode? = null,
    val fsr3: Fsr3Mode? = null, val lodBias: Float = 0f) {
    val vertex = compileShader("lv.vert", shaderc_vertex_shader, FULLSCREEN)
    val copy = compileShader("copy.frag", shaderc_fragment_shader, COPY)
    val depth = compileShader("depth.frag", shaderc_fragment_shader, DEPTH)
    val merge = compileShader("merge.frag", shaderc_fragment_shader, MERGE)
}

internal val GpuFormat.integer get() = name.endsWith("INT")

internal class Image(device: GpuDevice, label: String, format: GpuFormat, val width: Int, val height: Int, mips: Int = 1) :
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

/** Two images that take turns: [front] is read while [back] is written. */
internal class ImagePair(var front: Image, var back: Image) : AutoCloseable {
    fun flip() { front = back.also { back = front } }
    override fun close() { front.close(); back.close() }

    companion object {
        inline fun of(create: () -> Image): ImagePair {
            val front = create()
            val back = try { create() } catch (e: Throwable) { front.close(); throw e }
            return ImagePair(front, back)
        }
    }
}

/** Poll completed queries only. TimerQuery already converts ticks to nanoseconds. */
internal class GpuTimer : AutoCloseable {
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

/**
 * What every part of a [Chain] draws with: samplers, timers, pipelines and fullscreen passes. Render thread only.
 * Everything given to [own] closes with the chain, the newest first.
 */
internal class Canvas(val device: GpuDevice, val format: GpuFormat, val utilities: Utilities,
    private val owned: MutableList<AutoCloseable>) {
    private val timers = linkedMapOf<String, GpuTimer>()
    private val copies = HashMap<GpuFormat, CompiledRenderPipeline>()
    private lateinit var output: CompiledRenderPipeline
    // Cache one sampler set per upscaling preset. A change never invalidates a submitted draw.
    private val samplers = HashMap<Float, MutableMap<Int, GpuSampler>>()
    private var sharp = samplers.getOrPut(utilities.lodBias) { HashMap() }
    var lodBias = utilities.lodBias
        set(value) {
            if (field == value) return
            field = value
            sharp = samplers.getOrPut(value) { HashMap() }
        }

    fun <T : AutoCloseable> own(item: T): T = item.also { owned += it }

    val linear = own(device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
        FilterMode.LINEAR, FilterMode.LINEAR, 1, OptionalDouble.empty()))
    val nearest = own(device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
        FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.of(0.0)))
    val repeat = own(device.createSampler(AddressMode.REPEAT, AddressMode.REPEAT,
        FilterMode.LINEAR, FilterMode.LINEAR, 1, OptionalDouble.of(0.0)))
    /** For the block atlas, with and without the mipmap bias that upscaling needs. */
    val terrain = own(terrainSampler())
    val sharpTerrain get() = sharp.getOrPut(-1) { biased(lodBias) { own(terrainSampler()) } }

    private fun terrainSampler() = device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE,
        FilterMode.NEAREST, FilterMode.NEAREST, 1, OptionalDouble.empty())

    /** The same terrain sampler with the mipmap bias that upscaling needs. */
    fun sharpen(sampler: GpuSampler): GpuSampler {
        if (lodBias == 0f) return sampler
        return sharp.getOrPut(sampler.maxAnisotropy) {
            biased(lodBias) {
                own(device.createSampler(sampler.addressModeU, sampler.addressModeV, sampler.minFilter, sampler.magFilter,
                    sampler.maxAnisotropy, sampler.maxLod))
            }
        }
    }

    private inline fun <T> biased(bias: Float, create: () -> T): T {
        Volumes.lodBias = bias
        return try { create() } finally { Volumes.lodBias = 0f }
    }

    inline fun timed(name: String, body: () -> Unit) {
        if (Client.timing) timers.getOrPut(name) { GpuTimer() }.measure(body) else body()
    }

    fun times() = timers.mapNotNull { (name, timer) -> if (timer.used) name to timer.ms else null }
    /** Leave these passes, or all of them, out of [times] until they run again. */
    fun skip(names: Collection<String> = timers.keys) = names.forEach { timers[it]?.used = false }
    fun closeTimers() = timers.values.forEach { it.close() }

    fun upload(image: Image, bytes: ByteArray) {
        val data = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        try {
            device.createCommandEncoder().writeToTexture(image.texture, data, 0, 0, 0, 0, image.width, image.height)
        } finally { MemoryUtil.memFree(data) }
    }

    /** Copy a whole image of the same size. */
    fun copy(from: GpuTexture, to: GpuTexture, width: Int, height: Int) =
        device.createCommandEncoder().copyTextureToTexture(from, to, 0, 0, 0, 0, 0, width, height)

    /** Open a pass over [targets] and, for geometry, a depth image. */
    inline fun pass(label: String, layout: RenderPassLayout, targets: List<GpuTextureView>, depth: GpuTextureView? = null,
        body: (RenderPass) -> Unit) {
        val descriptor = RenderPassDescriptor.builder({ "Livermorium $label" }, layout)
        targets.forEach { descriptor.withAttachment(it) }
        depth?.let { descriptor.withAttachment(it) }
        device.createCommandEncoder().createRenderPass(descriptor.build()).use(body)
    }

    inline fun fullscreen(label: String, pipeline: CompiledRenderPipeline, layout: RenderPassLayout,
        targets: List<GpuTextureView>, bind: (RenderPass) -> Unit) = pass(label, layout, targets) {
        it.setPipeline(pipeline)
        bind(it)
        it.draw(3, 1, 0, 0)
    }

    fun blit(label: String, pipeline: CompiledRenderPipeline, target: GpuTextureView, format: GpuFormat,
        input: GpuTextureView, sampler: GpuSampler, x: Float, y: Float, z: Float, w: Float) {
        MemoryStack.stackPush().use { stack ->
            val constants = stack.malloc(16).putFloat(x).putFloat(y).putFloat(z).putFloat(w).flip()
            fullscreen(label, pipeline, RenderPassLayout.simple("Livermorium $label", format, 1), listOf(target)) {
                it.setUniform("source", input, sampler)
                it.pushConstants(constants)
            }
        }
    }

    /** Build the pipelines of [copy] and [show]. */
    fun buildCopies(formats: Set<GpuFormat>) {
        for (format in formats) copies[format] = own(utility("copy", utilities.copy, format))
        output = own(utility("output", utilities.copy, format, ColorTargetState.WRITE_COLOR))
    }

    /** Draw [input] times [gain] into one of the pack's images. */
    fun copy(label: String, target: GpuTextureView, format: GpuFormat, input: GpuTextureView, sampler: GpuSampler = nearest, gain: Float = 1f) =
        blit(label, copies.getValue(format), target, format, input, sampler, gain, gain, gain, 1f)

    /** Draw [input] times [gain] into an image of the game, whose alpha stays. */
    fun show(label: String, target: GpuTextureView, input: GpuTextureView, gain: Float = 1f) =
        blit(label, output, target, format, input, nearest, gain, gain, gain, 1f)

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

    fun pipeline(name: String, vertex: ByteArray, fragment: ByteArray, stage: Stage? = null, info: (List<SpvModule>) -> CreateInfo) =
        module("$name.vert", ShaderType.VERTEX, vertex).use { v ->
            module("$name.frag", ShaderType.FRAGMENT, fragment).use { f ->
                // RenderPearl exposes two stage names. Its Vulkan backend consumes the middle module synchronously.
                stage?.geometry?.let { module("$name.geom", ShaderType.VERTEX, it) }.use { geometry ->
                    Volumes.middle.set(geometry)
                    Volumes.bounded.set(stage?.plan?.storage?.isNotEmpty() == true)
                    try {
                        checkNotNull(device.compilePipeline(info(listOf(v, f))).finishCompile()) { "Pipeline $name was rejected" }
                    } finally {
                        Volumes.middle.remove()
                        Volumes.bounded.remove()
                    }
                }
            }
        }

    /** A fullscreen program of the renderer itself. */
    fun utility(name: String, fragment: ByteArray, target: GpuFormat, mask: Int = ColorTargetState.WRITE_ALL,
        samplers: List<String> = listOf("source"), depth: DepthStencilState? = null, blend: BlendFunction? = null,
        constants: Int = 16) =
        pipeline(name, utilities.vertex, fragment) { shaders ->
            CreateInfo("livermorium/$name", shaders, emptyList(), emptyList(),
                samplers.mapIndexed { i, it -> CreateInfo.Uniform(it, 0, i, UniformType.COMBINED_IMAGE_SAMPLER, null) }, constants, depth,
                PolygonMode.FILL, false, listOf(ColorTargetState(Optional.ofNullable(blend), mask)), PrimitiveTopology.TRIANGLES,
                (if (depth == null) RenderPassLayout.simple("Livermorium $name", target, 1)
                    else RenderPassLayout.simple("Livermorium $name", target, 1, GpuFormat.D32_FLOAT)).subpass(0))
        }
}
