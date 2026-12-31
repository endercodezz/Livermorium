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
import com.mojang.blaze3d.vertex.VertexFormat
import com.mojang.blaze3d.pipeline.RenderPipeline
import net.minecraft.client.renderer.pipeline.variant.BlockRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.EntityRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.ItemRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.RenderPipelines
import net.minecraft.client.renderer.pipeline.variant.TextRenderPipelineVariant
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
internal class Utilities(val fsr: Fsr? = null, val rays: RayShaders? = null, val smaa: Smaa? = null,
    val gtao: XeGtao? = null, val motion: Motion? = null, val taa: Taa? = null) {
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

/** What the game batched this frame, in its own drawing order. */
internal class FrameDraws {
    var hand = emptyList<FeatureDraw>()
    var solid = emptyList<FeatureDraw>()
    /** Translucent draws on both sides of the translucent terrain. */
    var before = emptyList<FeatureDraw>()
    var after = emptyList<FeatureDraw>()
    /** Clouds, then rain and snow. */
    var weather = emptyList<FeatureDraw>()
    /** Objects only the light sees: the player in first person and entities behind the camera. */
    var unseen = emptyList<FeatureDraw>()
}

/** Matches LvFeature in glsl.rs. */
private const val FEATURE_CONSTANTS = 12

/** Distance in blocks within which only a hand squeezed by [HAND_DEPTH] can be. */
private const val HAND_REACH = 0.12f

private val HELD = setOf(Use.HAND, Use.HAND_BLENDED, Use.HAND_EYES, Use.HAND_GLINT)

// Values of MC_RENDER_STAGE_* in pipeline.rs. The shadow map draws solid and cut-out blocks together as solid ones.
private const val STAGE_SOLID = 8
private const val STAGE_CUTOUT = 10
private const val STAGE_TRANSLUCENT = 17

/** Values of MC_RENDER_STAGE_* in pipeline.rs. */
private fun stage(use: Use) = when (use) {
    Use.ENTITY, Use.ENTITY_BLENDED, Use.EYES, Use.GLINT, Use.SPOT, Use.LIGHTNING -> 11
    Use.BLOCK, Use.BLOCK_BLENDED, Use.BEACON -> 12
    Use.DESTROY -> 13
    Use.HAND, Use.HAND_EYES, Use.HAND_GLINT -> 16
    Use.PARTICLE, Use.PARTICLE_BLENDED -> 19
    Use.CLOUDS -> 20
    Use.WEATHER -> 21
    Use.HAND_BLENDED -> 23
}

private val GpuFormat.integer get() = name.endsWith("INT")

/** Fixed pipeline state the game chose for a batch, combined with a pack program. */
private data class FeatureShape(val stage: Stage, val format: VertexFormat?, val cull: Boolean, val blend: Optional<BlendFunction>,
    val depth: DepthStencilState)

/**
 * GPU objects for one prepared plan. Created, used and closed on the render thread.
 * RenderPearl delays destruction until submitted frames finish.
 */
internal class Chain private constructor(val device: GpuDevice, val format: GpuFormat, val source: Prepared,
    private val utilities: Utilities, private val owned: MutableList<AutoCloseable>) : AutoCloseable {
    private val plan = source.plan
    /** Runs once after the buffers are cleared, not every frame. */
    private val setupPasses = source.passes.filter { it.plan.name.startsWith("setup") }
    private val shadowPasses = source.passes.filter { it.plan.name.startsWith("shadowcomp") }
    private val opaquePasses = source.passes.filter { !it.late } - setupPasses.toSet() - shadowPasses.toSet()
    /** The ray programs read the sky these passes draw. */
    private val skyPasses = if (utilities.rays == null) emptyList() else opaquePasses.filter { it.plan.name.startsWith("prepare") }
    private val latePasses = source.passes.filter { it.late }
    private val formats = plan.buffers.associate { it.index to GpuFormat.valueOf(it.format) }
    private val mipmapped = plan.passes.flatMap { it.mipmaps }.toSet()
    private val kernels = HashMap<Stage, Kernel>()
    private val storageBuffers = HashMap<Int, GpuBuffer>()
    private val writable = source.passes.flatMap { stage ->
        if (stage.plan.dispatch != null) stage.plan.targets else stage.plan.images.mapNotNull { colorStore(it.name) }
    }.toSet() + if (utilities.rays != null) setOf(6, 7, 8) else emptySet()
    private fun colorStore(name: String) = if (name.startsWith("colorimg")) name.substringBefore('.').drop(8).toInt() else null
    private val pipelines = HashMap<Stage, CompiledRenderPipeline>()
    private val copies = HashMap<Pair<GpuFormat, Boolean>, CompiledRenderPipeline>()
    val ratio get() = utilities.fsr?.ratio ?: 1.0
    private lateinit var easu: CompiledRenderPipeline
    private lateinit var rcas: CompiledRenderPipeline
    private var reconstructed: Image? = null

    val nativePost get() = ratio == 1.0 && (utilities.fsr != null || utilities.smaa != null || utilities.taa != null)
    val temporal get() = utilities.taa != null
    private lateinit var taaPipeline: CompiledRenderPipeline
    /** The antialiased image of the last frame and the one being written. */
    private var history: Buffer? = null
    private var historyValid = false
    private lateinit var horizonPipeline: CompiledRenderPipeline
    private lateinit var occlusionPipeline: CompiledRenderPipeline
    private var occlusion: Image? = null
    private lateinit var motionPipeline: CompiledRenderPipeline
    private lateinit var motionView: CompiledRenderPipeline
    private val reprojection = Reprojection()
    /** Motion in render pixels, then one where it is known. See motion.frag. */
    private var motion: Image? = null
    private lateinit var objectPipeline: CompiledRenderPipeline
    /** Current and last position of every known vertex. */
    private var objectVertices: GpuBuffer? = null
    val tracksObjects get() = utilities.motion != null
    private var terrainDepth: Image? = null
    /** Only for packs that draw terrain, which comes after the objects left to the game. */
    private var earlierDepth: Image? = null
    val motionTexture get() = motion?.texture
    val motionValid get() = motion != null && reprojection.valid
    private lateinit var edgePipeline: CompiledRenderPipeline
    private lateinit var weightPipeline: CompiledRenderPipeline
    private lateinit var blendPipeline: CompiledRenderPipeline
    private lateinit var area: Image
    private lateinit var search: Image
    private var edges: Image? = null
    private var weights: Image? = null

    private fun smooth(main: RenderTarget, result: Image, copyBack: Boolean) {
        val w = main.width
        val h = main.height
        val edge = checkNotNull(edges)
        val weight = checkNotNull(weights)
        val color = main.colorTextureView!!
        MemoryStack.stackPush().use { stack ->
            val metrics = stack.malloc(16).putFloat(1f / w).putFloat(1f / h).putFloat(w.toFloat()).putFloat(h.toFloat()).flip()
            timed("lv/smaa edges") {
                fullscreen("edges", edgePipeline, RenderPassLayout.simple("edges", GpuFormat.RG8_UNORM, 1), listOf(edge.view)) {
                    it.setUniform("source", color, linear)
                    it.pushConstants(metrics.rewind())
                }
            }
            timed("lv/smaa weights") {
                fullscreen("weights", weightPipeline, RenderPassLayout.simple("weights", GpuFormat.RGBA8_UNORM, 1), listOf(weight.view)) {
                    it.setUniform("source", edge.view, linear)
                    it.setUniform("area", area.view, linear)
                    it.setUniform("search", search.view, linear)
                    it.pushConstants(metrics.rewind())
                }
            }
            timed("lv/smaa blend") {
                fullscreen("blend", blendPipeline, RenderPassLayout.simple("blend", format, 1), listOf(result.view)) {
                    it.setUniform("source", color, linear)
                    it.setUniform("weights", weight.view, linear)
                    it.pushConstants(metrics.rewind())
                }
                if (copyBack) device.createCommandEncoder().copyTextureToTexture(
                    result.texture, main.colorTexture!!, 0, 0, 0, 0, 0, w, h)
            }
        }
    }

    /** Replaces the jittered world in [main] with its average over time. */
    private fun accumulate(main: RenderTarget) {
        val vectors = motion ?: return
        val w = main.width
        val h = main.height
        if (vectors.width != w || vectors.height != h) return
        val images = history?.takeIf { it.front.width == w && it.front.height == h } ?: run {
            history?.close()
            history = null
            historyValid = false
            val front = Image(device, "lv-history", GpuFormat.RGBA16_FLOAT, w, h)
            val back = try { Image(device, "lv-history", GpuFormat.RGBA16_FLOAT, w, h) } catch (e: Throwable) { front.close(); throw e }
            Buffer(clear = false, white = false, front, back).also { history = it }
        }
        timed("lv/taa") {
            MemoryStack.stackPush().use { stack ->
                val usable = historyValid && reprojection.valid
                // Packs squeeze the hand in front of everything closer than this many blocks.
                val hand = state.depth[1] / HAND_REACH - state.depth[0]
                val constants = stack.malloc(16).putFloat(if (usable) 1f else 0f).putFloat(hand).putFloat(0f).putFloat(0f).flip()
                fullscreen("taa", taaPipeline, RenderPassLayout.simple("Livermorium taa", GpuFormat.RGBA16_FLOAT, 1),
                    listOf(images.back.view)) {
                    it.setUniform("source", main.colorTextureView!!, nearest)
                    it.setUniform("motion", vectors.view, nearest)
                    // The first frame has nothing to read, but the shader still names the image.
                    it.setUniform("history", (if (usable) images.front else vectors).view, linear)
                    it.pushConstants(constants)
                }
            }
            images.flip()
            blit("taa output", copies.getValue(format to true), main.colorTextureView!!, format, images.front.view, nearest, 1f, 1f, 1f, 1f)
        }
        historyValid = true
    }

    fun resolveWorld(input: RenderTarget, output: RenderTarget) {
        val fsr = utilities.fsr
        val w = output.width
        val h = output.height
        val sharpen = fsr?.takeIf { it.strength > 0 }
        if ((utilities.smaa != null || sharpen != null) && (reconstructed?.width != w || reconstructed?.height != h)) {
            releasePostTargets()
            reconstructed = Image(device, "lv-post", format, w, h)
            if (utilities.smaa != null) {
                edges = Image(device, "lv-edges", GpuFormat.RG8_UNORM, w, h)
                weights = Image(device, "lv-weights", GpuFormat.RGBA8_UNORM, w, h)
            }
        }
        phases[3].measure {
            if (utilities.taa != null) accumulate(input)
            if (utilities.smaa != null) smooth(input, checkNotNull(reconstructed), sharpen == null)
            if (!nativePost) timed("lv/upscale") {
                blit("EASU", easu, reconstructed?.view ?: output.colorTextureView!!, format, input.colorTextureView!!, nearest,
                    input.width.toFloat(), input.height.toFloat(), w.toFloat(), h.toFloat())
            }
            if (sharpen != null) timed("lv/sharpen") {
                val source = checkNotNull(reconstructed)
                // At native size the world is already in the destination. Never sample the active attachment.
                if (nativePost && utilities.smaa == null) device.createCommandEncoder().copyTextureToTexture(
                    input.colorTexture!!, source.texture, 0, 0, 0, 0, 0, w, h)
                blit("RCAS", rcas, output.colorTextureView!!, format, source.view, nearest,
                    sharpen.stops, 0f, 0f, 0f)
            }
        }
    }

    /** The world bypasses all post-processing passes for this frame. */
    fun skipPost() {
        phases[3].ms = 0f
        historyValid = false
        listOf("lv/taa", "lv/upscale", "lv/sharpen", "lv/smaa edges", "lv/smaa weights", "lv/smaa blend").forEach { passes[it]?.used = false }
    }

    private val sharp = HashMap<Int, GpuSampler>()

    /** The same terrain sampler with the mipmap bias that upscaling needs. */
    fun sharpen(sampler: GpuSampler): GpuSampler {
        val fsr = utilities.fsr ?: return sampler
        return sharp.getOrPut(sampler.maxAnisotropy) {
            biased(fsr.lodBias) {
                own(device.createSampler(sampler.addressModeU, sampler.addressModeV, sampler.minFilter, sampler.magFilter,
                    sampler.maxAnisotropy, sampler.maxLod))
            }
        }
    }

    private inline fun <T> biased(bias: Float, create: () -> T): T {
        Volumes.lodBias = bias
        return try { create() } finally { Volumes.lodBias = 0f }
    }

    private lateinit var depthPipeline: CompiledRenderPipeline
    private var mergePipeline: CompiledRenderPipeline? = null
    private var backdropPipeline: CompiledRenderPipeline? = null
    private val featurePipelines = HashMap<FeatureShape, CompiledRenderPipeline>()
    private val skyPipelines = HashMap<SkyShape, CompiledRenderPipeline>()
    private val buffers = HashMap<Int, Buffer>()
    private val depths = HashMap<Int, Image>()
    private var width = 0
    private var height = 0
    private var phase = 0
    private var begun = false
    private var inFrame = false
    /** Terrain the game prepared this frame and a pack program draws. */
    private var chunks: ChunkSectionsToRender? = null
    private var waterMask: GpuTextureView? = null
    /** Set while the game draws its sky, used by [opaque] in the same frame. */
    var sky: SkyFrame? = null
    /** The pack replaced part of the game's image this frame. */
    private var replaced = false
    /** The main target as the game last saw it, before it draws translucent objects. */
    private var snapshot: Image? = null
    private val state = FrameState(plan.sunRotation, plan.shadow?.distance ?: 160f, source.itemIds)
    private val phases = List(4) { GpuTimer() }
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
    private val sharpPack by lazy(LazyThreadSafetyMode.NONE) { biased(utilities.fsr?.lodBias ?: 0f) {
        own(device.createSampler(AddressMode.CLAMP_TO_EDGE, AddressMode.CLAMP_TO_EDGE, FilterMode.NEAREST, FilterMode.NEAREST, 1,
            OptionalDouble.empty()))
    } }
    private val flat = own(Image(device, "lv-flat", GpuFormat.RGBA8_UNORM, 1, 1))
    private val blocks = if (source.shadow == null && source.terrain == null) null else own(device.createBuffer(
        { "Livermorium blocks" }, GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER or GpuBuffer.USAGE_COPY_DST, source.blockIds.size * 4L))
    private val black = own(Image(device, "lv-missing", GpuFormat.RGBA8_UNORM, 1, 1))
    private val white = own(Image(device, "lv-lit", GpuFormat.RGBA8_UNORM, 1, 1))
    private val shadowColors = plan.shadow?.let { shadow -> shadow.pass.targets.associateWith {
        own(Image(device, "lv-shadow-color$it", GpuFormat.RGBA8_UNORM, shadow.size, shadow.size)) } }.orEmpty()
    private val shadowDepth = plan.shadow?.let { own(Image(device, "lv-shadow-depth", GpuFormat.D32_FLOAT, it.size, it.size)) }
    /** The shadow map before glass and water, which packs compare with the full one to tint light. */
    private val solidShadow = plan.shadow?.takeIf { "translucent" in plan.casts }?.let {
        own(Image(device, "lv-solid-shadow", GpuFormat.D32_FLOAT, it.size, it.size)) }
    private val tags = if (source.features.isEmpty() && source.caster == null) null else own(device.createBuffer(
        { "Livermorium tags" }, GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER or GpuBuffer.USAGE_COPY_DST, Features.TAGS * 16L))
    // The table often stays identical for many frames. Its GPU buffer lives as long as this chain.
    private var uploadedTags: IntArray? = null
    private val depthInputs = buildSet {
        val world = setupPasses + shadowPasses + opaquePasses + source.features.values + listOfNotNull(source.terrain, source.water,
            source.skyBasic, source.skyTextured, source.shadow, source.caster)
        fun read(stage: Stage, current: Int) {
            for (sampler in stage.plan.samplers) when (sampler.name) {
                "depthtex0" -> add(current)
                "depthtex1" -> add(0)
                "depthtex2" -> add(2)
            }
        }
        world.forEach { read(it, 0) }
        latePasses.forEach { read(it, 1) }
    }
    private var draws = FrameDraws()
    /** Raw 3D textures and the pack's own images, by the names programs bind. */
    private val images = HashMap<String, PackImage>()
    private val custom = ArrayList<Pair<TexturePlan, Image>>()
    private val noise: Image
    var sodiumSections = 0
        private set
    /** Sections drawn into the most recent shadow map. */
    var casters = 0
        private set
    val gpuMs get() = phases.sumOf { it.ms.toDouble() }.toFloat()
    fun passTimes() = passes.mapNotNull { (name, timer) ->
        if (timer.used) name to timer.ms else null
    }

    private val replaces = source.terrain != null || source.skyTextured != null
    private val dome = if (source.skyBasic == null) null else own(SkyFrame.dome(device))

    private val Stage.sky get() = this === source.skyBasic || this === source.skyTextured
    private val Stage.camera get() = this === source.terrain || this === source.water
    private val featureStages = source.features.values.toSet()
    private val Stage.feature get() = this in featureStages || this === source.caster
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
                data.asIntBuffer().put(source.blockTable)
                encoder.writeToBuffer(it.slice(), data)
            } finally { MemoryUtil.memFree(data) }
        }
        noise = own(Image(device, "lv-noise", GpuFormat.RGBA8_UNORM, plan.noise, plan.noise))
        val random = ByteArray(plan.noise * plan.noise * 4)
        Random(0).nextBytes(random)
        upload(noise, random)
        for ((texture, bytes) in source.images) {
            if (texture.format.isNotEmpty()) {
                val type = if (texture.format == "RGB16_FLOAT") GpuFormat.RGBA16_FLOAT else GpuFormat.valueOf(texture.format)
                images[texture.resource] = own(PackImage(device, "lv-volume", type, texture.width, texture.height, texture.depth,
                    storage = false, texture.clamp, texture.blur)).apply { upload(bytes) }
                continue
            }
            NativeImage.read(bytes).use { image ->
                val target = own(Image(device, "lv-custom", GpuFormat.RGBA8_UNORM, image.width, image.height))
                encoder.writeToTexture(target.texture, image.pixelBytes, 0, 0, 0, 0, image.width, image.height)
                custom += texture to target
            }
        }
        val programs = source.passes + source.features.values + listOfNotNull(source.shadow, source.caster,
            source.terrain, source.water, source.skyBasic, source.skyTextured)
        val storage = programs.flatMap { it.plan.storage }
        require(storage.isEmpty() || Volumes.supports(device, Compute.robustness)) { "Graphics storage needs VK_EXT_pipeline_robustness" }
        require(source.shadow?.geometry == null || Volumes.supports(device, Volumes.geometry)) { "Shadow geometry shaders unavailable" }
        Volumes.checkLimits(device, programs)
        for (buffer in storage) allocateStorage(buffer)
        val mixed = (listOfNotNull(source.terrain, source.water, source.skyBasic, source.skyTextured) + source.features.values)
            .firstOrNull { it.plan.blend.distinct().size > 1 }
        require(mixed == null || Volumes.supports(device, Volumes.blending)) {
            "${mixed?.plan?.name}: this GPU blends all targets alike" }
        require(plan.images.isEmpty() || Volumes.supports(device, Volumes.features)) { "This GPU cannot write images from every shader stage" }
        for (image in plan.images) images[image.name] = own(PackImage(device, "lv-" + image.name, GpuFormat.valueOf(image.format),
            image.width, image.height, image.depth, storage = true, clamp = true, blur = true))
    }

    /** Hardware ray queries for the RTX effect. It reads traced light from colortex7, lit air from 6 and reflections from 8. */
    private val rays = utilities.rays?.let { own(RayScene(device, it, source.blockIds, listOf(nearest, linear, repeat))) }
    val rayLamps get() = rays?.lamps ?: 0

    private fun rayInputs(front: Int): RayInputs {
        fun color(index: Int) = buffers.getValue(index).front.levels[0]
        return RayInputs(depths.getValue(0).view, depths.getValue(front).view, Minecraft.getInstance().textureManager
            .getTexture(TextureAtlas.LOCATION_BLOCKS).textureView(), color(2), color(3), color(0), color(4), color(1), color(9), noise.view)
    }
    private var jumped = true
    val raySections get() = rays?.sections ?: 0
    val rayBytes get() = rays?.bytes ?: 0
    val rayFaces get() = rays?.faces ?: 0
    /** Rays shade the world, so they need every object that a shadow map would. */
    val traces get() = rays != null

    private fun clearImages(all: Boolean) {
        val cleared = plan.images.filter { all || it.clear }
        if (cleared.isEmpty()) return
        val commands = Volumes.commands(device)
        MemoryStack.stackPush().use { stack ->
            Compute.sync(commands, stack)
            cleared.forEach { images.getValue(it.name).clear(commands, stack) }
            Compute.sync(commands, stack)
        }
    }

    private fun allocateStorage(buffer: StoragePlan) {
        if (buffer.slot !in storageBuffers) storageBuffers[buffer.slot] =
            Compute.writable { own(device.createBuffer({ "lv-storage" }, GpuBuffer.USAGE_COPY_DST or GpuBuffer.USAGE_UNIFORM, buffer.bytes.toLong())) }
    }

    private fun stores(plan: PassPlan) = plan.storage.map {
        CreateInfo.Uniform(Volumes.BUFFER + it.slot, 0, 48 + it.slot, UniformType.UNIFORM_BUFFER, null)
    } + plan.images.map {
        CreateInfo.Uniform(Volumes.STORE + it.name, 0, it.binding, UniformType.COMBINED_IMAGE_SAMPLER, null) }

    private fun upload(image: Image, bytes: ByteArray) {
        val data = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        try {
            device.createCommandEncoder().writeToTexture(image.texture, data, 0, 0, 0, 0, image.width, image.height)
        } finally { MemoryUtil.memFree(data) }
    }

    /** Driver compilation is synchronous, so build one pipeline per call. Returns the number left. */
    fun build(): Int {
        val waiting = listOfNotNull(source.shadow, source.terrain, source.water).plus(source.passes).filter { it !in pipelines && it !in kernels }
        val next = waiting.firstOrNull()
        if (next != null) {
            val dispatch = next.plan.dispatch
            if (dispatch == null) pipelines[next] = compile(next) else {
                dispatch.buffers.forEach(::allocateStorage)
                kernels[next] = own(Kernel(device, next))
            }
            return waiting.size
        }
        val shapes = SkyShape.entries.filter { shape(it) != null && it !in skyPipelines }
        shapes.firstOrNull()?.let {
            skyPipelines[it] = compile(shape(it)!!, it)
            return shapes.size
        }
        val batches = common.filter { it !in featurePipelines }
        batches.firstOrNull()?.let {
            featurePipelines[it] = compile(it)
            return batches.size
        }
        utilities.gtao?.let {
            if (!::horizonPipeline.isInitialized) {
                horizonPipeline = own(utility("horizon", it.horizon, GpuFormat.RG8_UNORM))
                return 2
            }
            if (!::occlusionPipeline.isInitialized) {
                val multiply = BlendFunction(BlendFactor.ZERO, BlendFactor.SRC_COLOR, BlendFactor.ZERO, BlendFactor.ONE)
                occlusionPipeline = own(utility("occlusion", it.filter, format, ColorTargetState.WRITE_COLOR, blend = multiply))
                return 1
            }
        }
        utilities.motion?.let {
            if (!::motionPipeline.isInitialized) {
                motionPipeline = own(utility("motion", it.motion, GpuFormat.RGBA16_FLOAT, samplers = listOf("source", "terrain", "before"),
                    constants = 80))
                return 3
            }
            if (!::objectPipeline.isInitialized) {
                objectPipeline = own(pipeline("object motion", it.objectVertex, it.objectFragment) { shaders ->
                    CreateInfo("livermorium/object motion", shaders, listOf(CreateInfo.VertexBuffer(0, VertexHistory.STRIDE, 0)),
                        listOf(CreateInfo.AttribBinding(0, 0, 0, GpuFormat.RGB32_FLOAT), CreateInfo.AttribBinding(0, 1, 12, GpuFormat.RGB32_FLOAT)),
                        listOf(CreateInfo.Uniform("source", 0, 0, UniformType.COMBINED_IMAGE_SAMPLER, null)), 128, null, PolygonMode.FILL, false,
                        listOf(ColorTargetState(Optional.empty(), ColorTargetState.WRITE_ALL)), PrimitiveTopology.TRIANGLES, motionLayout.subpass(0))
                })
                return 2
            }
            if (!::motionView.isInitialized) {
                motionView = own(utility("motion view", it.colors, format, ColorTargetState.WRITE_COLOR))
                return 1
            }
        }
        utilities.taa?.let {
            if (!::taaPipeline.isInitialized) {
                taaPipeline = own(utility("taa", it.resolve, GpuFormat.RGBA16_FLOAT, samplers = listOf("source", "motion", "history")))
                return 3
            }
        }
        utilities.smaa?.let {
            if (!::edgePipeline.isInitialized) {
                edgePipeline = own(utility("edges", it.edges, GpuFormat.RG8_UNORM))
                return 3
            }
            if (!::weightPipeline.isInitialized) {
                area = own(Image(device, "lv-area", GpuFormat.RG8_UNORM, 160, 560))
                search = own(Image(device, "lv-search", GpuFormat.R8_UNORM, 64, 16))
                upload(area, it.area)
                upload(search, it.search)
                weightPipeline = own(utility("weights", it.weights, GpuFormat.RGBA8_UNORM, samplers = listOf("source", "area", "search")))
                return 2
            }
            if (!::blendPipeline.isInitialized) {
                blendPipeline = own(utility("blend", it.blend, format, samplers = listOf("source", "weights")))
                return 1
            }
        }
        if (!::depthPipeline.isInitialized) {
            utilities.fsr?.let {
                if (it.ratio > 1.0) easu = own(utility("EASU", it.easu, format))
                if (it.strength > 0) rcas = own(utility("RCAS", it.rcas, format))
            }
            depthPipeline = utility("depth", utilities.depth, GpuFormat.R32_FLOAT)
            // Integer images belong to compute programs alone and are never copied or drawn.
            for (format in formats.values.filterNot { it.integer }.toSet()) copies[format to false] = utility("copy", utilities.copy, format)
            copies[format to true] = utility("output", utilities.copy, format, ColorTargetState.WRITE_COLOR)
            if (source.skyTextured != null) backdropPipeline = utility("backdrop", utilities.copy, formats.getValue(0),
                depth = background)
            if (replaces) mergePipeline = utility("merge", utilities.merge, formats.getValue(0),
                samplers = listOf("source", "before", "after"))
        }
        return 0
    }

    /** Everything the game itself declares, so nothing compiles while the player looks around. */
    private val common by lazy {
        val pipelines = EntityRenderPipelineVariant.values().map { RenderPipelines.entity(RenderPipelines.EntityParameters(it, null)) } +
            ItemRenderPipelineVariant.values().map { RenderPipelines.item(RenderPipelines.ItemParameters(it, null)) } +
            BlockRenderPipelineVariant.values().map { RenderPipelines.block(RenderPipelines.BlockParameters(it, null)) } +
            ParticleRenderPipelineVariant.values().map { RenderPipelines.particle(RenderPipelines.ParticleParameters(it, null)) } +
            listOf(RenderPipelines.crumbling(null),
                RenderPipelines.additiveVisualEffect(RenderPipelines.AdditiveVisualEffectParameters(PrimitiveTopology.QUADS, null))) +
            listOf(true, false).map { RenderPipelines.beaconBeam(RenderPipelines.BeaconBeamParameters(it, null)) } +
            listOf(true, false).map { RenderPipelines.clouds(RenderPipelines.CloudParameters(it)) }
        pipelines.flatMapTo(LinkedHashSet()) { pipeline ->
            listOf(false, true).mapNotNull { Features.classify(pipeline, it) }.distinct().flatMap { use ->
                listOf(use, use.held()).distinct().flatMap { shapes(it, pipeline).map { (shape) -> shape } } +
                    listOfNotNull(caster(use, pipeline))
            }
        }.apply {
            val map = RenderPipelines.text(RenderPipelines.TextParameters(TextRenderPipelineVariant.WORLD, null))
            shapes(Use.HAND, map).forEach { add(it.first) }
        }.toList()
    }

    /** The draw itself, then the shimmer of enchanted items, which the game folds into the same draw. */
    private fun shapes(use: Use, pipeline: RenderPipeline): List<Pair<FeatureShape, Boolean>> = buildList {
        val format = pipeline.getVertexFormatBinding(0)
        if (format == null && use != Use.CLOUDS) return@buildList
        val shine = use == Use.GLINT || use == Use.HAND_GLINT
        // Only where the item itself was drawn, not on the transparent parts of its texture.
        val shimmer = DepthStencilState(CompareOp.EQUAL, false)
        source.features[use.plan]?.let { add(FeatureShape(it, format, pipeline.isCull,
            pipeline.colorTargetStates.firstOrNull()?.blendFunction() ?: Optional.empty(),
            if (shine) shimmer else pipeline.depthStencilState ?: DepthStencilState(CompareOp.ALWAYS_PASS, false)) to shine) }
        if (shine || "GLINT" !in pipeline.shaderDefines.flags) return@buildList
        val held = use in HELD
        source.features[(if (held) Use.HAND_GLINT else Use.GLINT).plan]?.let {
            add(FeatureShape(it, format, pipeline.isCull, Optional.of(BlendFunction.GLINT), shimmer) to true) }
    }

    /** What rays can hit besides terrain, seen objects first. Decals and shimmer lie on a surface that is already there. */
    private fun solids() = (draws.solid + draws.before + draws.after + draws.unseen).filter {
        it.use in SOLID && it.pipeline.depthStencilState?.writeDepth == true }

    /** Null for anything that casts no shadow. Decals and shimmer lie on a surface that already does. */
    private fun caster(use: Use, pipeline: RenderPipeline): FeatureShape? {
        val stage = source.caster ?: return null
        val wanted = when (use) {
            Use.ENTITY, Use.ENTITY_BLENDED -> true
            Use.BLOCK, Use.BLOCK_BLENDED -> "block" in plan.casts
            else -> false
        }
        if (!wanted || pipeline.depthStencilState?.writeDepth != true) return null
        return FeatureShape(stage, pipeline.getVertexFormatBinding(0) ?: return null, false, Optional.empty(),
            DepthStencilState(CompareOp.LESS_THAN, true))
    }

    private fun compile(shape: FeatureShape): CompiledRenderPipeline {
        val stage = shape.stage
        val uniforms = mutableListOf(CreateInfo.Uniform("LvUniforms", 0, UNIFORM_BINDING, UniformType.UNIFORM_BUFFER, null),
            CreateInfo.Uniform("lvTags", 0, TERRAIN_BINDING, UniformType.TEXEL_BUFFER,
                if (shape.format == null) GpuFormat.R8_SINT else GpuFormat.RGBA32_SINT),
            CreateInfo.Uniform("LvTransform", 0, BLOCK_BINDING, UniformType.UNIFORM_BUFFER, null))
        stage.plan.samplers.mapTo(uniforms) { CreateInfo.Uniform(it.name, 0, it.binding, UniformType.COMBINED_IMAGE_SAMPLER, null) }
        uniforms += stores(stage.plan)
        // A part the format lacks reads the position, and lvParts tells the shader to ignore it.
        fun attribute(location: Int, name: String, format: GpuFormat) =
            CreateInfo.AttribBinding(0, location, shape.format?.getElement(name)?.offset() ?: 0, format)
        val attributes = if (shape.format == null) emptyList() else listOf(attribute(0, "Position", GpuFormat.RGB32_FLOAT), attribute(1, "Color", GpuFormat.RGBA8_UNORM),
            attribute(2, "UV0", GpuFormat.RG32_FLOAT), attribute(3, "UV1", GpuFormat.RG16_SINT), attribute(4, "UV2", GpuFormat.RG16_SINT),
            attribute(5, "Normal", GpuFormat.RGBA8_SNORM), attribute(6, "Normal", GpuFormat.RGBA8_UINT))
        return pipeline(stage.plan.name, stage.vertex, stage.fragment, stage) { shaders ->
            CreateInfo("livermorium/" + stage.plan.name, shaders,
                listOfNotNull(shape.format?.let { CreateInfo.VertexBuffer(0, it.vertexSize, 0) }), attributes, uniforms, FEATURE_CONSTANTS, shape.depth, PolygonMode.FILL,
                shape.cull, List(maxOf(1, stage.plan.targets.size)) {
                    ColorTargetState(blend(stage.plan.blend.getOrNull(it), shape.blend), ColorTargetState.WRITE_ALL)
                }, PrimitiveTopology.QUADS, layout(stage).subpass(0))
        }
    }

    /** True when a pack program draws this kind of object, so the game must not. */
    fun takes(use: Use): Boolean = when {
        !Casters.available -> false
        use == Use.SPOT -> traces || source.caster != null && "entity" in plan.casts
        // Without the pack's terrain its other buffers stay empty, and it would light these objects wrongly.
        source.terrain == null -> false
        else -> use.plan in source.features
    }

    /** Accept a new frame of recorded draws. They must stay valid until [opaque] returns. */
    fun record(frame: FrameDraws) { draws = frame }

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

    private fun pipeline(name: String, vertex: ByteArray, fragment: ByteArray, stage: Stage? = null, info: (List<SpvModule>) -> CreateInfo) =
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

    private fun utility(name: String, fragment: ByteArray, target: GpuFormat, mask: Int = ColorTargetState.WRITE_ALL,
        samplers: List<String> = listOf("source"), depth: DepthStencilState? = null, blend: BlendFunction? = null,
        constants: Int = 16) =
        pipeline(name, utilities.vertex, fragment) { shaders ->
            CreateInfo("livermorium/$name", shaders, emptyList(), emptyList(),
                samplers.mapIndexed { i, it -> CreateInfo.Uniform(it, 0, i, UniformType.COMBINED_IMAGE_SAMPLER, null) }, constants, depth,
                PolygonMode.FILL, false, listOf(ColorTargetState(Optional.ofNullable(blend), mask)), PrimitiveTopology.TRIANGLES,
                (if (depth == null) RenderPassLayout.simple("Livermorium $name", target, 1)
                    else RenderPassLayout.simple("Livermorium $name", target, 1, GpuFormat.D32_FLOAT)).subpass(0))
        }

    private fun layout(stage: Stage): RenderPassLayout {
        val name = "Livermorium " + stage.plan.name
        if (stage === source.shadow || stage === source.caster) return RenderPassLayout.simple(name, GpuFormat.RGBA8_UNORM,
            stage.plan.targets.size, GpuFormat.D32_FLOAT)
        val targets = stage.plan.targets.map { formats.getValue(it) }
        if (stage.camera || stage.sky || stage.feature) return RenderPassLayout.simple(name, targets[0], *targets.drop(1).toTypedArray(), GpuFormat.D32_FLOAT)
        if (targets.isEmpty()) return RenderPassLayout.simple(name, format, 1)
        return RenderPassLayout.simple(name, targets[0], *targets.drop(1).toTypedArray())
    }

    /** Only pixels that still hold the cleared depth. */
    private val background get() = DepthStencilState(CompareOp.GREATER_THAN_OR_EQUAL, false)

    private fun compile(stage: Stage, sky: SkyShape? = null): CompiledRenderPipeline {
        val terrain = stage === source.shadow || stage.camera
        val uniforms = mutableListOf(CreateInfo.Uniform("LvUniforms", 0, UNIFORM_BINDING, UniformType.UNIFORM_BUFFER, null))
        if (terrain) {
            uniforms += CreateInfo.Uniform("lvFaces", 0, TERRAIN_BINDING, UniformType.TEXEL_BUFFER,
                if (SodiumSupport.enabled) GpuFormat.R32_UINT else GpuFormat.RGBA32_UINT)
            uniforms += CreateInfo.Uniform("lvBlocks", 0, BLOCK_BINDING, UniformType.TEXEL_BUFFER, GpuFormat.R32_SINT)
        }
        stage.plan.samplers.mapTo(uniforms) { CreateInfo.Uniform(it.name, 0, it.binding, UniformType.COMBINED_IMAGE_SAMPLER, null) }
        uniforms += stores(stage.plan)
        // The final pass writes the game's own target, whose alpha is not the pack's to change.
        val mask = when {
            terrain || sky != null || stage.plan.targets.isNotEmpty() -> ColorTargetState.WRITE_ALL
            stage.plan.name == "final" -> ColorTargetState.WRITE_COLOR
            else -> 0 // A fullscreen storage pass only needs the viewport.
        }
        val layout = layout(stage)
        return pipeline(stage.plan.name, stage.vertex, stage.fragment, stage) { shaders ->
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
                List(maxOf(1, stage.plan.targets.size)) { ColorTargetState(blend(stage.plan.blend.getOrNull(it), Optional.ofNullable(sky?.blend)), mask) },
                sky?.topology ?: PrimitiveTopology.TRIANGLES, layout.subpass(0))
        }
    }

    private fun blend(factors: String?, game: Optional<BlendFunction>): Optional<BlendFunction> {
        if (factors == "GAME") return game
        if (factors.isNullOrEmpty()) return Optional.empty()
        val (color, destination, alpha, last) = factors.split(' ').map { BlendFactor.valueOf(it) }
        return Optional.of(BlendFunction(color, destination, alpha, last))
    }

    private fun resize(w: Int, h: Int) {
        if (w == width && h == height) return
        releaseTargets()
        if (utilities.gtao != null) occlusion = Image(device, "lv-gtao", GpuFormat.RG8_UNORM, w, h)
        if (utilities.motion != null) {
            motion = Image(device, "lv-motion", GpuFormat.RGBA16_FLOAT, w, h)
            terrainDepth = Image(device, "lv-terrain-depth", GpuFormat.D32_FLOAT, w, h)
            if (source.terrain != null) earlierDepth = Image(device, "lv-earlier-depth", GpuFormat.D32_FLOAT, w, h)
        }
        depthInputs.forEach { depths[it] = Image(device, "lv-depth$it", GpuFormat.R32_FLOAT, w, h) }
        for (buffer in plan.buffers) {
            val width = buffer.width(w)
            val height = buffer.height(h)
            // The renderer does not round a level up to one pixel, so stop at the shorter side.
            val levels = 32 - Integer.numberOfLeadingZeros(minOf(width, height))
            fun allocate() = Image(device, "lv-colortex${buffer.index}", formats.getValue(buffer.index), width, height,
                if (buffer.index in mipmapped) levels else 1)
            fun image() = if (buffer.index in writable) Compute.writable { allocate() } else allocate()
            val front = image()
            val back = try { image() } catch (e: Throwable) { front.close(); throw e }
            // OptiFine clears the second buffer to white and the others to black.
            buffers[buffer.index] = Buffer(buffer.clear, buffer.index == 1 && !formats.getValue(1).integer, front, back)
        }
        if (replaces) snapshot = Image(device, "lv-snapshot", format, w, h)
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

    private fun copyDepth(main: RenderTarget, index: Int) = blit("depth", depthPipeline, depths.getValue(index).view, GpuFormat.R32_FLOAT,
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
        for (buffer in stage.plan.storage) pass.setUniform(Volumes.BUFFER + buffer.slot, storageBuffers.getValue(buffer.slot))
        for (image in stage.plan.images) {
            val view = colorStore(image.name)?.let { buffers.getValue(it).front.levels[0] } ?: images.getValue(image.name).view
            pass.setUniform(Volumes.STORE + image.name, view, nearest)
        }
        for (sampler in stage.plan.samplers) {
            val name = sampler.name
            val image = images[name]
            val texture = custom.lastOrNull { (t, _) -> t.resource == name && stage.plan.name.startsWith(t.prefix) }
            when {
                image != null -> pass.setUniform(name, image.view, image.sampler)
                texture != null -> pass.setUniform(name, texture.second.view, repeat)
                name.startsWith("colortex") -> {
                    val index = name.drop(8).toInt()
                    val buffer = buffers.getValue(index)
                    // Geometry draws into the current image, which cannot be read at the same time.
                    val attached = (stage.camera || stage.sky || stage.feature) && index in stage.plan.targets
                    pass.setUniform(name, (if (attached) buffer.back else buffer.front).view, linear)
                }
                name == "depthtex0" -> pass.setUniform(name, depths.getValue(phase).view, nearest)
                name == "depthtex1" -> pass.setUniform(name, depths.getValue(0).view, nearest)
                name == "depthtex2" -> pass.setUniform(name, depths.getValue(2).view, nearest)
                name == "shadowtex1" && solidShadow != null -> pass.setUniform(name, solidShadow.view, nearest)
                name.startsWith("shadowtex") -> pass.setUniform(name, (shadowDepth ?: white).view, nearest)
                name.startsWith("shadowcolor") ->
                    pass.setUniform(name, (shadowColors[name.drop(11).toInt()] ?: white).view, linear)
                name == "noisetex" -> pass.setUniform(name, noise.view, repeat)
                name == "atlas" && (stage.sky || stage.feature) -> atlas.let { pass.setUniform(name, it?.first ?: white.view, it?.second ?: nearest) }
                name == "atlas" -> pass.setUniform(name, Minecraft.getInstance().textureManager
                    .getTexture(TextureAtlas.LOCATION_BLOCKS).textureView(),
                    if (!stage.camera) nearest else if (WorldEffects.worldTarget != null) sharpPack else terrainSampler)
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
            val kernel = kernels[stage]
            if (kernel != null) {
                kernel.run(width, height, uniforms, uniformSize, storageBuffers,
                    { buffers.getValue(it).front.levels[0] }, { images.getValue(it).view }) { name ->
                    val image = images[name]
                    val texture = custom.lastOrNull { (t, _) -> t.resource == name && stage.plan.name.startsWith(t.prefix) }
                    when {
                        image != null -> image.view to image.sampler
                        texture != null -> texture.second.view to repeat
                        name.startsWith("colortex") -> buffers.getValue(name.drop(8).toInt()).front.view to linear
                        name.startsWith("depthtex") -> depths.getValue(when (name) {
                            "depthtex0" -> phase
                            "depthtex1" -> 0
                            else -> 2
                        }).view to nearest
                        name == "shadowtex1" -> (solidShadow ?: shadowDepth ?: white).view to nearest
                        name.startsWith("shadowtex") -> (shadowDepth ?: white).view to nearest
                        name.startsWith("shadowcolor") -> (shadowColors[name.drop(11).toInt()] ?: white).view to linear
                        name == "noisetex" -> noise.view to repeat
                        else -> black.view to nearest
                    }
                }
                return@timed
            }
            val targets = if (stage.plan.targets.isEmpty()) listOf(main.colorTextureView!!)
                else stage.plan.targets.map { buffers.getValue(it).back.levels[0] }
            fullscreen(stage.plan.name, pipelines.getValue(stage), layout(stage), targets) { bind(it, stage) }
            if (stage.plan.images.isNotEmpty() || stage.plan.storage.isNotEmpty()) Volumes.sync(device)
            stage.plan.flips.forEach { buffers.getValue(it).flip() }
        }
    }

    // The Performance preset keeps a copy of distant opaque terrain only. Near sections,
    // moving objects and translucent casters still draw against it every frame.
    // A program that also writes images has to see every section each time.
    private val distantMaps = if (plan.shadow?.size == 1024 && plan.shadow.pass.images.isEmpty() && plan.shadow.distance == 80f &&
        Preferences.read("@quality", "custom") == "performance" && !SodiumSupport.enabled)
        (shadowColors.values + shadowDepth!!).map { image ->
            image to own(Image(device, "lv-distant", image.texture.format, image.width, image.height))
        } else emptyList()
    private var distantAge = 0
    private var distantCount = 0
    private val distantOrigin = IntArray(3)
    private val distantView = org.joml.Matrix4f()

    private fun shadow(stage: Stage) = timed(stage) {
        fun collect(layers: List<ChunkSectionLayer>, distant: Boolean? = null) = if (!Casters.available) null else
            Casters.collect(layers, state.shadowView, source.plan.shadow!!.distance, state.block, state.offset, distant)
        fun pass(clear: Boolean, body: (RenderPass) -> Unit) {
            val descriptor = RenderPassDescriptor.builder({ "Livermorium shadow" }, layout(stage))
            for (target in stage.plan.targets) shadowColors.getValue(target).view.let {
                if (clear) descriptor.withAttachment(it, Vector4f(1f)) else descriptor.withAttachment(it)
            }
            shadowDepth!!.view.let { if (clear) descriptor.withAttachment(it, 1f) else descriptor.withAttachment(it) }
            device.createCommandEncoder().createRenderPass(descriptor.build()).use(body)
        }
        val cached = distantMaps.isNotEmpty() && Casters.available
        if (cached) {
            val refresh = distantAge !in 1..3 || !state.block.contentEquals(distantOrigin) ||
                !state.shadowView.equals(distantView, 0.0002f)
            if (refresh) {
                val far = collect(Casters.opaque, true)
                distantCount = far?.count ?: 0
                pass(true) {
                    if (far != null) {
                        geometry(it, stage)
                        far.draw(it)
                    }
                }
                state.block.copyInto(distantOrigin)
                distantView.set(state.shadowView)
                distantAge = 0
            }
            val encoder = device.createCommandEncoder()
            for ((live, saved) in distantMaps) {
                val from = if (refresh) live else saved
                val to = if (refresh) saved else live
                encoder.copyTextureToTexture(from.texture, to.texture, 0, 0, 0, 0, 0, live.width, live.height)
            }
            distantAge++
        }
        val solid = collect(Casters.opaque, if (cached) false else null)
        val clear = if (solidShadow == null) null else collect(Casters.translucent)
        casters = (solid?.count ?: 0) + if (cached) distantCount else 0
        // Glass on an entity counts as solid. Packs only tint light that passes through blocks.
        val objects = if (casters == 0) emptyList() else draws.unseen + (draws.solid + draws.before + draws.after).filter {
            "entity" in plan.casts || it.use == Use.BLOCK || it.use == Use.BLOCK_BLENDED }
        val shapes = objects.mapNotNull { draw -> caster(draw.use, draw.pipeline)?.let { Batch(it, draw, false) } }
        // Growing the shared indices or compiling is not possible inside a pass.
        prepare(shapes)
        pass(!cached) {
            if (solid != null) {
                geometry(it, stage)
                solid.draw(it)
            }
            features(it, shapes)
        }
        if (solidShadow != null) {
            device.createCommandEncoder().copyTextureToTexture(shadowDepth!!.texture, solidShadow.texture, 0, 0, 0, 0, 0,
                solidShadow.width, solidShadow.height)
            if (clear != null) pass(false) {
                geometry(it, stage, STAGE_TRANSLUCENT)
                clear.draw(it)
            }
        }
        if (stage.plan.images.isNotEmpty() || stage.plan.storage.isNotEmpty()) Volumes.sync(device)
    }

    /** A recorded draw with the pipeline state it needs. */
    private class Batch(val shape: FeatureShape, val draw: FeatureDraw, val shine: Boolean)

    private fun batches(draws: List<FeatureDraw>) = draws.filter { it.use != Use.SPOT }.flatMap { draw ->
        shapes(draw.use, draw.pipeline).map { (shape, shine) -> Batch(shape, draw, shine) } }

    private fun prepare(batches: List<Batch>) {
        for (batch in batches) if (batch.shape !in featurePipelines) featurePipelines[batch.shape] = compile(batch.shape)
        batches.filter { it.draw.indices == null }.maxOfOrNull { it.draw.count }?.let {
            RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(it)
        }
    }

    /** Draw batches inside an open pass whose attachments fit their stages. */
    private fun features(pass: RenderPass, batches: List<Batch>) {
        val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        var last: FeatureShape? = null
        MemoryStack.stackPush().use { stack ->
            val strength = Minecraft.getInstance().options.glintStrength().get().toFloat()
            val constants = stack.malloc(FEATURE_CONSTANTS)
            for (batch in batches) {
                val draw = batch.draw
                val texture = if (batch.shine) draw.glint ?: draw.texture else draw.texture
                if (batch.shape != last || draw.cells != null) {
                    pass.setPipeline(featurePipelines.getValue(batch.shape))
                    bind(pass, batch.shape.stage, texture)
                    pass.setUniform("lvTags", draw.cells ?: tags!!.slice())
                    last = batch.shape
                } else if (batch.shape.stage.plan.samplers.any { it.name == "atlas" })
                    pass.setUniform("atlas", texture?.first ?: white.view, texture?.second ?: nearest)
                pass.setUniform("LvTransform", draw.transforms)
                constants.putInt(0, parts(batch)).putInt(4, stage(draw.use)).putFloat(8, if (batch.shine) strength else -1f)
                pass.pushConstants(constants)
                if (draw.vertices != null) pass.setVertexBuffer(0, draw.vertices)
                if (draw.indices == null) pass.setIndexBuffer(shared.buffer, shared.type()) else pass.setIndexBuffer(draw.indices, draw.type)
                pass.drawIndexed(draw.count, 1, draw.first, draw.base, 0)
            }
        }
    }

    /** Bits of lvParts in feature.glsl. */
    private fun parts(batch: Batch): Int {
        val flags = batch.draw.pipeline.shaderDefines.flags
        val format = batch.shape.format ?: return 0
        var parts = 0
        if (format.contains("UV0")) parts = parts or 1
        if (format.contains("Color")) parts = parts or 2
        if (format.contains("UV1") && "NO_OVERLAY" !in flags && !batch.shine) parts = parts or 4
        if (format.contains("UV2") && "EMISSIVE" !in flags) parts = parts or 8
        if (format.contains("Normal")) parts = parts or 16
        if (batch.shine || "APPLY_TEXTURE_MATRIX" in flags) parts = parts or 32
        return parts
    }

    /** Draw objects into the pack's buffers in the game's order, tested against the game's depth. */
    private fun objects(list: List<FeatureDraw>, main: RenderTarget) {
        val batches = batches(list)
        if (batches.isEmpty()) return
        prepare(batches)
        var first = 0
        while (first < batches.size) {
            val stage = batches[first].shape.stage
            var end = first + 1
            while (end < batches.size && batches[end].shape.stage === stage) end++
            val group = batches.subList(first, end)
            timed(stage) {
                stage.plan.mipmaps.forEach(::mipmaps)
                val descriptor = RenderPassDescriptor.builder({ "Livermorium " + stage.plan.name }, layout(stage))
                stage.plan.targets.forEach { descriptor.withAttachment(buffers.getValue(it).front.levels[0]) }
                descriptor.withAttachment(main.depthTextureView!!)
                device.createCommandEncoder().createRenderPass(descriptor.build()).use { features(it, group) }
                if (stage.plan.images.isNotEmpty() || stage.plan.storage.isNotEmpty()) Volumes.sync(device)
            }
            first = end
        }
    }

    private fun geometry(pass: RenderPass, stage: Stage, layer: Int = STAGE_SOLID) {
        pass.setPipeline(pipelines.getValue(stage))
        bind(pass, stage)
        pass.setUniform("lvBlocks", blocks!!.slice())
        place(pass, -1f, layer)
    }

    /** Set the camera's block, the pack's render stage and the alpha a fragment must exceed. A negative limit keeps every fragment. */
    private fun place(pass: RenderPass, limit: Float, layer: Int) {
        MemoryStack.stackPush().use { stack ->
            val constants = stack.calloc(32)
            state.block.forEachIndexed { i, v -> constants.putInt(i * 4, v) }
            state.offset.forEachIndexed { i, v -> constants.putFloat(16 + i * 4, v) }
            constants.putInt(12, layer)
            constants.putFloat(28, limit)
            pass.pushConstants(constants)
        }
    }

    /** Draw the game's visible terrain into the pack's buffers, tested against the game's depth. */
    private fun terrain(stage: Stage, main: RenderTarget, visible: ChunkSectionsToRender, layers: List<ChunkSectionLayer>) = timed(stage) {
        stage.plan.mipmaps.forEach(::mipmaps)
        val descriptor = RenderPassDescriptor.builder({ "Livermorium " + stage.plan.name }, layout(stage))
        stage.plan.targets.forEach { descriptor.withAttachment(buffers.getValue(it).front.levels[0]) }
        descriptor.withAttachment(main.depthTextureView!!)
        val sodium = if (visible is ChunkSectionsToRender.DrawIndirect) null else layers.map { SodiumTerrain.visible(it) }
        device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
            geometry(pass, stage)
            for ((i, layer) in layers.withIndex()) {
                place(pass, if (layer == ChunkSectionLayer.CUTOUT) CUTOUT else -1f, when (layer) {
                    ChunkSectionLayer.CUTOUT -> STAGE_CUTOUT
                    ChunkSectionLayer.TRANSLUCENT -> STAGE_TRANSLUCENT
                    else -> STAGE_SOLID
                })
                if (visible is ChunkSectionsToRender.DrawIndirect) Casters.visible(pass, visible, layer)
                else sodium!![i]?.let {
                    it.draw(pass)
                    sodiumSections += it.count
                }
            }
        }
        if (stage.plan.images.isNotEmpty() || stage.plan.storage.isNotEmpty()) Volumes.sync(device)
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
                if (stage.plan.images.isNotEmpty() || stage.plan.storage.isNotEmpty()) Volumes.sync(device)
            }
        }
    }

    /** True when the pack draws these layers of the world in this frame. */
    fun takes(sections: ChunkSectionsToRender, layers: Array<ChunkSectionLayer>, mask: GpuTextureView?): Boolean {
        // Translucent layers come after opaque(), and only follow terrain that was taken in the same frame.
        if (ChunkSectionLayer.TRANSLUCENT in layers) return source.water != null && chunks === sections
        if (!begun || source.terrain == null || (sections !is ChunkSectionsToRender.DrawIndirect &&
                !(SodiumSupport.enabled && SodiumTerrain.accepts(sections)))) return false
        chunks = sections
        waterMask = mask
        return true
    }

    /** Start the next frame without history. */
    fun forget() {
        state.forget()
        historyValid = false
        previousVanilla = null
    }

    private var comparison: Image? = null
    private var previousVanilla: Boolean? = null
    private var previousCamera: net.minecraft.world.phys.Vec3? = null

    // Each frame contributes its own half. Keep the other half from the previous frame on the GPU.
    fun compare(main: RenderTarget, vanilla: Boolean) {
        val w = main.width
        val h = main.height
        if (w < 2 || h < 1) return
        if (comparison?.width != w || comparison?.height != h) {
            comparison?.close()
            comparison = Image(device, "lv-comparison", format, w, h)
            previousVanilla = null
        }
        val camera = Minecraft.getInstance().gameRenderer.gameRenderState().levelRenderState.cameraRenderState.pos
        val saved = comparison!!.texture
        val color = main.colorTexture!!
        val encoder = device.createCommandEncoder()
        val half = w / 2
        val x = if (vanilla) 0 else half
        encoder.copyTextureToTexture(color, saved, 0, x, 0, x, 0, if (vanilla) half else w - half, h)
        if (previousVanilla == !vanilla && camera.distanceToSqr(previousCamera!!) < 1024.0) {
            val other = half - x
            encoder.copyTextureToTexture(saved, color, 0, other, 0, other, 0, if (vanilla) w - half else half, h)
        }
        previousCamera = camera
        previousVanilla = vanilla
    }

    /** Camera state and shadow map, before the game draws the world. */
    fun begin(main: RenderTarget, strength: Float) = phases[0].measure {
        if (Client.timing) passes.values.forEach { it.used = false }
        chunks = null
        sodiumSections = 0
        tags?.let {
            if (Features.table.contentEquals(uploadedTags)) return@let
            val data = MemoryUtil.memAlloc(Features.TAGS * 16)
            try {
                data.asIntBuffer().put(Features.table)
                device.createCommandEncoder().writeToBuffer(it.slice(), data)
                uploadedTags = Features.table.copyInto(uploadedTags ?: IntArray(Features.table.size))
            } finally { MemoryUtil.memFree(data) }
        }
        resize(main.width, main.height)
        val jump = state.capture(main.width, main.height, strength)
        jumped = jump
        if (motion != null) reprojection.capture(jump)
        val block = state.pack(plan.id)
        uniformSize = block.size.toLong()
        val data = MemoryUtil.memAlloc(block.size).put(block).flip()
        try {
            device.createCommandEncoder().writeToBuffer(uniforms.slice(0, uniformSize), data)
        } finally { MemoryUtil.memFree(data) }
        if (jump && storageBuffers.isNotEmpty()) Compute.zero(device, storageBuffers.values)
        timed("lv/clear") {
            clear(all = jump)
            clearImages(all = jump)
        }
        phase = 0
        if (jump) distantAge = 0
        if (jump) run(setupPasses, main)
        source.shadow?.let(::shadow)
        run(shadowPasses, main)
        begun = true
    }

    /** Objects must wait until the game's own terrain is alone in the depth image. */
    val splitsTerrain get() = motion != null && begun && chunks == null

    fun terrainDrawn(main: RenderTarget) = keep(main, terrainDepth)

    private fun keep(main: RenderTarget, depth: Image?) {
        if (depth != null) device.createCommandEncoder().copyTextureToTexture(main.depthTexture!!, depth.texture, 0, 0, 0, 0, 0, width, height)
    }

    private val motionLayout by lazy(LazyThreadSafetyMode.NONE) { RenderPassLayout.simple("Livermorium motion", GpuFormat.RGBA16_FLOAT, 1) }

    /** Overwrites the camera's motion where an object seen in both frames is in front. */
    private fun moveObjects(main: RenderTarget, target: Image) {
        if (!reprojection.valid) return
        val pairs = ObjectMotion.pairs() ?: return
        try {
            timed("lv/object motion") {
                val size = pairs.remaining().toLong()
                val buffer = objectVertices?.takeIf { it.size() >= size } ?: run {
                    objectVertices?.close()
                    objectVertices = null
                    device.createBuffer({ "Livermorium object motion" }, GpuBuffer.USAGE_VERTEX or GpuBuffer.USAGE_COPY_DST,
                        maxOf(65536L, size + size / 2)).also { objectVertices = it }
                }
                val count = (size / VertexHistory.STRIDE).toInt() / 4 * 6
                device.createCommandEncoder().writeToBuffer(buffer.slice(0, size), pairs)
                val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
                val indices = shared.getBuffer(count)
                MemoryStack.stackPush().use { stack ->
                    val constants = stack.malloc(128)
                    // Both move by the offset of this frame. It cancels out in the motion and lands on the drawn pixels.
                    WorldEffects.jittered(reprojection.now).get(0, constants)
                    WorldEffects.jittered(reprojection.before).get(64, constants)
                    val descriptor = RenderPassDescriptor.builder({ "Livermorium object motion" }, motionLayout)
                    descriptor.withAttachment(target.view)
                    device.createCommandEncoder().createRenderPass(descriptor.build()).use { pass ->
                        pass.setPipeline(objectPipeline)
                        pass.setUniform("source", main.depthTextureView!!, nearest)
                        pass.pushConstants(constants)
                        pass.setVertexBuffer(0, buffer.slice(0, size))
                        pass.setIndexBuffer(indices, shared.type())
                        pass.drawIndexed(count, 1, 0, 0, 0)
                    }
                }
            }
        } finally { MemoryUtil.memFree(pairs) }
    }

    private fun move(main: RenderTarget, target: Image) = timed("lv/motion") {
        if (!reprojection.valid) {
            device.createCommandEncoder().clearColorTexture(target.texture, Vector4f(0f))
            return@timed
        }
        MemoryStack.stackPush().use { stack ->
            val constants = stack.calloc(80)
            reprojection.previous.get(0, constants)
            constants.putFloat(64, reprojection.infinity)
            fullscreen("motion", motionPipeline, motionLayout, listOf(target.view)) {
                it.setUniform("source", main.depthTextureView!!, nearest)
                it.setUniform("terrain", terrainDepth!!.view, nearest)
                it.setUniform("before", (if (chunks != null) earlierDepth!! else black).view, nearest)
                it.pushConstants(constants)
            }
        }
    }

    /** Eight pixels of motion reach full color. */
    fun showMotion(main: RenderTarget) {
        motion?.let { blit("motion view", motionView, main.colorTextureView!!, format, it.view, nearest, 1 / 16f, 1 / 16f, 0f, 0f) }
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
            visible?.let {
                keep(main, earlierDepth)
                terrain(source.terrain!!, main, it, Casters.opaque)
                keep(main, terrainDepth)
            }
            val objects = if (visible != null) draws else FrameDraws()
            objects(objects.solid, main)
            if (2 in depthInputs) timed("lv/world depth") { copyDepth(main, 2) }
            val (blended, held) = objects.hand.partition { it.use == Use.HAND_BLENDED }
            objects(held, main)
            // After terrain, so hidden parts of an expensive sky are never shaded.
            background?.let { sky(it, main) }
            if (0 in depthInputs) timed("lv/opaque depth") { copyDepth(main, 0) }
            run(skyPasses, main)
            rays?.let {
                timed("lv/rays") {
                    it.trace(state, solids(), jumped, rayInputs(0), buffers.getValue(7).front.levels[0], buffers.getValue(6).front.levels[0], width, height)
                }
            }
            run(opaquePasses - skyPasses.toSet(), main)
            objects(objects.before, main)
            if (visible != null && source.water != null) terrain(source.water, main, visible, Casters.translucent)
            objects(objects.after + objects.weather, main)
            objects(blended, main)
            if (replaced || opaquePasses.isNotEmpty()) timed("lv/store") { store(main) }
            motion?.let {
                move(main, it)
                moveObjects(main, it)
            }
            // Only Identity and Sunlight use this path. The game draws translucent surfaces afterwards.
            occlusion?.let { ao ->
                timed("lv/gtao horizon") {
                    blit("horizon", horizonPipeline, ao.view, GpuFormat.RG8_UNORM, main.depthTextureView!!, nearest,
                        state.depth[0], state.depth[1], state.tanHalfFov[0], state.tanHalfFov[1])
                }
                timed("lv/gtao filter") {
                    blit("occlusion", occlusionPipeline, main.colorTextureView!!, format, ao.view, nearest, 0f, 0f, 0f, 0f)
                }
            }
            if (replaced) timed("lv/snapshot") {
                device.createCommandEncoder().copyTextureToTexture(main.colorTexture!!, snapshot!!.texture, 0, 0, 0, 0, 0, width, height)
            }
        }
        draws = FrameDraws()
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
            if (1 in depthInputs) timed("lv/final depth") { copyDepth(main, 1) }
            timed(if (drawn) "lv/merge" else "lv/reload") { if (drawn) merge(main) else load(main) }
            rays?.let { timed("lv/reflections") { it.reflect(rayInputs(1), buffers.getValue(8).front.levels[0]) } }
            run(latePasses, main)
            if (latePasses.last().plan.dispatch != null || latePasses.last().plan.targets.isNotEmpty()) timed("lv/output") { store(main) }
        }
    }

    private fun releasePostTargets() {
        edges?.close()
        edges = null
        weights?.close()
        weights = null
        reconstructed?.close()
        reconstructed = null
    }

    private fun releaseTargets() {
        occlusion?.close()
        occlusion = null
        motion?.close()
        motion = null
        history?.close()
        history = null
        historyValid = false
        terrainDepth?.close()
        terrainDepth = null
        earlierDepth?.close()
        earlierDepth = null
        releasePostTargets()
        comparison?.close()
        comparison = null
        previousVanilla = null
        snapshot?.close()
        snapshot = null
        depths.values.forEach { it.close() }
        depths.clear()
        buffers.values.forEach { it.close() }
        buffers.clear()
        width = 0
        height = 0
    }

    companion object {
        /** A pack can fail halfway, for example with a broken image. Everything made before that is released. */
        fun open(device: GpuDevice, format: GpuFormat, source: Prepared, utilities: Utilities): Chain {
            val owned = ArrayList<AutoCloseable>()
            try {
                return Chain(device, format, source, utilities, owned)
            } catch (e: Throwable) {
                owned.asReversed().forEach { it.close() }
                throw e
            }
        }
    }

    override fun close() {
        releaseTargets()
        objectVertices?.close()
        objectVertices = null
        phases.forEach { it.close() }
        passes.values.forEach { it.close() }
        pipelines.values.forEach { it.close() }
        skyPipelines.values.forEach { it.close() }
        featurePipelines.values.forEach { it.close() }
        backdropPipeline?.close()
        copies.values.forEach { it.close() }
        if (::depthPipeline.isInitialized) depthPipeline.close()
        mergePipeline?.close()
        owned.asReversed().forEach { it.close() }
    }
}
