package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderPipeline
import com.mojang.blaze3d.vertex.VertexFormat
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.pipeline.*
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo
import net.minecraft.client.renderer.DynamicGpuData
import net.minecraft.client.renderer.pipeline.RenderPipelines
import net.minecraft.client.renderer.pipeline.variant.BlockRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.EntityRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.ItemRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant
import net.minecraft.client.renderer.pipeline.variant.TextRenderPipelineVariant
import java.util.Optional

/** Matches LvFeature in glsl/snippets.rs. */
internal const val FEATURE_CONSTANTS = 12

private val HELD = setOf(Use.HAND, Use.HAND_BLENDED, Use.HAND_EYES, Use.HAND_GLINT)

/** Fixed pipeline state the game chose for a batch, combined with a pack program. */
internal data class FeatureShape(val stage: Stage, val format: VertexFormat?, val cull: Boolean, val blend: Optional<BlendFunction>,
    val depth: DepthStencilState)

/** Compiled pipelines of the pack's programs. */
internal class Programs(private val canvas: Canvas, private val source: Prepared, private val resources: Resources) {
    private val plan = source.plan
    private val kernels = HashMap<Stage, Kernel>()
    private val pipelines = HashMap<Stage, CompiledRenderPipeline>()
    private val skies = HashMap<SkyShape, CompiledRenderPipeline>()
    private val features = HashMap<FeatureShape, CompiledRenderPipeline>()

    operator fun get(stage: Stage) = pipelines.getValue(stage)
    operator fun get(sky: SkyShape) = skies.getValue(sky)
    /** Shapes no pipeline of the game declares compile when they first appear, outside a pass. */
    operator fun get(shape: FeatureShape) = features.getOrPut(shape) { compile(shape) }
    /** Null for programs that draw. */
    fun kernel(stage: Stage) = kernels[stage]

    /** Driver compilation is synchronous, so build one pipeline per call. Returns the number left. */
    fun build(): Int {
        val waiting = listOfNotNull(source.shadow, source.terrain, source.water).plus(source.passes).filter { it !in pipelines && it !in kernels }
        waiting.firstOrNull()?.let {
            val dispatch = it.plan.dispatch
            if (dispatch == null) pipelines[it] = compile(it) else {
                dispatch.buffers.forEach(resources::allocate)
                kernels[it] = canvas.own(Kernel(canvas.device, it))
            }
            return waiting.size
        }
        val shapes = SkyShape.entries.filter { source.sky(it.textured) != null && it !in skies }
        shapes.firstOrNull()?.let {
            skies[it] = compile(source.sky(it.textured)!!, it)
            return shapes.size
        }
        val batches = common.filter { it !in features }
        batches.firstOrNull()?.let(::get)
        return batches.size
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
    fun shapes(use: Use, pipeline: RenderPipeline): List<Pair<FeatureShape, Boolean>> = buildList {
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

    /** Null for anything that casts no shadow. Decals and shimmer lie on a surface that already does. */
    fun caster(use: Use, pipeline: RenderPipeline): FeatureShape? {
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

    private fun samplers(plan: PassPlan) = plan.samplers.map {
        CreateInfo.Uniform(it.name, 0, it.binding, UniformType.COMBINED_IMAGE_SAMPLER, null)
    } + plan.storage.map {
        CreateInfo.Uniform(Volumes.BUFFER + it.slot, 0, 48 + it.slot, UniformType.UNIFORM_BUFFER, null)
    } + plan.images.map {
        CreateInfo.Uniform(Volumes.STORE + it.name, 0, it.binding, UniformType.COMBINED_IMAGE_SAMPLER, null) }

    private fun compile(shape: FeatureShape): CompiledRenderPipeline {
        val stage = shape.stage
        val uniforms = listOf(CreateInfo.Uniform("LvUniforms", 0, UNIFORM_BINDING, UniformType.UNIFORM_BUFFER, null),
            CreateInfo.Uniform("lvTags", 0, TERRAIN_BINDING, UniformType.TEXEL_BUFFER,
                if (shape.format == null) GpuFormat.R8_SINT else GpuFormat.RGBA32_SINT),
            CreateInfo.Uniform("LvTransform", 0, BLOCK_BINDING, UniformType.UNIFORM_BUFFER, null)) + samplers(stage.plan)
        // A part the format lacks reads the position, and lvParts tells the shader to ignore it.
        fun attribute(location: Int, name: String, format: GpuFormat) =
            CreateInfo.AttribBinding(0, location, shape.format?.getElement(name)?.offset() ?: 0, format)
        val attributes = if (shape.format == null) emptyList() else listOf(attribute(0, "Position", GpuFormat.RGB32_FLOAT), attribute(1, "Color", GpuFormat.RGBA8_UNORM),
            attribute(2, "UV0", GpuFormat.RG32_FLOAT), attribute(3, "UV1", GpuFormat.RG16_SINT), attribute(4, "UV2", GpuFormat.RG16_SINT),
            attribute(5, "Normal", GpuFormat.RGBA8_SNORM), attribute(6, "Normal", GpuFormat.RGBA8_UINT))
        return canvas.own(canvas.pipeline(stage.plan.name, stage.vertex, stage.fragment, stage) { shaders ->
            CreateInfo("livermorium/" + stage.plan.name, shaders,
                listOfNotNull(shape.format?.let { CreateInfo.VertexBuffer(0, it.vertexSize, 0) }), attributes, uniforms, FEATURE_CONSTANTS, shape.depth, PolygonMode.FILL,
                shape.cull, List(maxOf(1, stage.plan.targets.size)) {
                    ColorTargetState(blend(stage.plan.blend.getOrNull(it), shape.blend), ColorTargetState.WRITE_ALL)
                }, PrimitiveTopology.QUADS, layout(stage).subpass(0))
        })
    }

    private fun compile(stage: Stage, sky: SkyShape? = null): CompiledRenderPipeline {
        val camera = source.isCamera(stage)
        val terrain = stage === source.shadow || camera
        val uniforms = mutableListOf(CreateInfo.Uniform("LvUniforms", 0, UNIFORM_BINDING, UniformType.UNIFORM_BUFFER, null))
        if (terrain) {
            uniforms += CreateInfo.Uniform("lvFaces", 0, TERRAIN_BINDING, UniformType.TEXEL_BUFFER,
                if (SodiumSupport.enabled) GpuFormat.R32_UINT else GpuFormat.RGBA32_UINT)
            uniforms += CreateInfo.Uniform("lvBlocks", 0, BLOCK_BINDING, UniformType.TEXEL_BUFFER, GpuFormat.R32_SINT)
        }
        uniforms += samplers(stage.plan)
        // The final pass writes the game's own target, whose alpha is not the pack's to change.
        val mask = when {
            terrain || sky != null || stage.plan.targets.isNotEmpty() -> ColorTargetState.WRITE_ALL
            stage.plan.name == "final" -> ColorTargetState.WRITE_COLOR
            else -> 0 // A fullscreen storage pass only needs the viewport.
        }
        val layout = layout(stage)
        return canvas.own(canvas.pipeline(stage.plan.name, stage.vertex, stage.fragment, stage) { shaders ->
            CreateInfo("livermorium/" + stage.plan.name, shaders,
                if (terrain) listOf(CreateInfo.VertexBuffer(0, DynamicGpuData.CHUNK_SECTION_UBO_SIZE, 1))
                else listOfNotNull(sky?.vertices),
                if (terrain) buildList {
                    add(CreateInfo.AttribBinding(0, 0, 0, GpuFormat.RGB32_SINT))
                    if (camera) add(CreateInfo.AttribBinding(0, 1, 12, GpuFormat.R32_FLOAT))
                    add(CreateInfo.AttribBinding(0, 2, 16, GpuFormat.RG32_SINT))
                } else sky?.attributes.orEmpty(),
                uniforms, if (terrain) 32 else if (sky != null) SKY_CONSTANTS else 0,
                // The camera passes share the game's reversed depth. Shadow casters are drawn from both sides.
                when {
                    camera -> DepthStencilState.DEFAULT
                    sky != null -> BACKGROUND
                    terrain -> DepthStencilState(CompareOp.LESS_THAN, true)
                    else -> null
                }, PolygonMode.FILL, camera,
                List(maxOf(1, stage.plan.targets.size)) { ColorTargetState(blend(stage.plan.blend.getOrNull(it), Optional.ofNullable(sky?.blend)), mask) },
                sky?.topology ?: PrimitiveTopology.TRIANGLES, layout.subpass(0))
        })
    }

    private fun blend(factors: String?, game: Optional<BlendFunction>): Optional<BlendFunction> {
        if (factors == "GAME") return game
        if (factors.isNullOrEmpty()) return Optional.empty()
        val (color, destination, alpha, last) = factors.split(' ').map { BlendFactor.valueOf(it) }
        return Optional.of(BlendFunction(color, destination, alpha, last))
    }

    fun layout(stage: Stage): RenderPassLayout {
        val name = "Livermorium " + stage.plan.name
        if (stage === source.shadow || stage === source.caster) return RenderPassLayout.simple(name, GpuFormat.RGBA8_UNORM,
            stage.plan.targets.size, GpuFormat.D32_FLOAT)
        val targets = stage.plan.targets.map { source.formats.getValue(it) }
        if (targets.isEmpty()) return RenderPassLayout.simple(name, canvas.format, 1)
        val rest = targets.drop(1).toTypedArray()
        return if (source.isCamera(stage) || source.isSky(stage) || source.isFeature(stage))
            RenderPassLayout.simple(name, targets[0], *rest, GpuFormat.D32_FLOAT)
        else RenderPassLayout.simple(name, targets[0], *rest)
    }
}
