package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderPipeline
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.commands.GpuQueryPool
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.IndexType
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.api.pipeline.ShaderType
import net.minecraft.client.renderer.RenderPassLayouts
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.client.renderer.pipeline.RenderPipelines
import net.minecraft.client.renderer.pipeline.variant.ParticleRenderPipelineVariant
import net.minecraft.client.renderer.rendertype.PreparedRenderType
import net.minecraft.world.entity.EntityType
import net.minecraft.world.item.Item
import net.minecraft.world.level.block.state.BlockState
import org.lwjgl.PointerBuffer
import java.nio.ByteBuffer
import java.nio.IntBuffer
import java.util.Collections
import java.util.IdentityHashMap
import java.util.function.Supplier

/** A pose the game copied while it submitted an object, with the tag of that object. */
interface Tagged {
    var livermoriumTag: Int
    /** Who it belongs to for [ObjectMotion]. */
    var livermoriumOwner: Any?
}

interface RenderedItem {
    var livermoriumItem: Item?
}

/** What a draw contains. [plan] is the name the native planner uses. */
internal enum class Use(val plan: String) {
    ENTITY("entity"), ENTITY_BLENDED("entity_blended"), BLOCK("block"), BLOCK_BLENDED("block_blended"),
    PARTICLE("particle"), PARTICLE_BLENDED("particle_blended"), WEATHER("weather"), EYES("eyes"), GLINT("glint"),
    CLOUDS("clouds"), DESTROY("destroy"), BEACON("beacon"), LIGHTNING("lightning"),
    HAND("hand"), HAND_BLENDED("hand_blended"), HAND_EYES("hand_eyes"), HAND_GLINT("hand_glint"),
    /** The round shadow under an entity, which a shadow map replaces. */
    SPOT("");

    /** The same content in the player's hands. */
    fun held() = when (this) {
        ENTITY, BLOCK -> HAND
        ENTITY_BLENDED, BLOCK_BLENDED -> HAND_BLENDED
        EYES -> HAND_EYES
        GLINT -> HAND_GLINT
        else -> this
    }
}

/** One draw the game prepared. Its buffers and textures are borrowed for the current frame. */
internal class FeatureDraw(val use: Use, val pipeline: RenderPipeline, val texture: Pair<GpuTextureView, GpuSampler>?,
    val glint: Pair<GpuTextureView, GpuSampler>?, val transforms: GpuBufferSlice, val vertices: GpuBufferSlice?,
    /** Cells of the clouds, which have no vertices. */
    val cells: GpuBufferSlice?,
    /** Null for the game's shared quad indices, which can move when they grow. */
    val indices: GpuBuffer?, val type: IndexType, val count: Int, val first: Int, val base: Int)

/**
 * Follows the objects the game batches for drawing. The game writes many of them into one draw, so
 * each vertex carries a tag in the unused byte of its normal. Render thread only.
 */
internal object Features {
    const val TAGS = 256
    private data class Ids(val entity: Int, val block: Int, val item: Int, val self: Boolean)
    private val tags = HashMap<Ids, Int>()
    /** Entity, block entity and item id for each tag, then one spare value. */
    val table = IntArray(TAGS * 4)
    /** Tags of the player behind the camera, one bit each. */
    val own = LongArray(TAGS / 64)
    /** The object being submitted. */
    private var submitting = 0
    /** Written next to every normal while the game builds vertices. */
    @JvmField var current = 0
    /** Draw types whose first object was a block entity. */
    private val blocks: MutableSet<PreparedRenderType> = Collections.newSetFromMap(IdentityHashMap())
    private var type: PreparedRenderType? = null
    private var pipeline: RenderPipeline? = null
    private var ids: Prepared? = null

    fun begin(source: Prepared?) {
        ids = source
        tags.clear()
        blocks.clear()
        table.fill(-1)
        own.fill(0)
        table[2] = 0
        submitting = 0
        current = 0
        type = null
        pipeline = null
    }

    private fun tag(entity: Int, block: Int, item: Int = 0, self: Boolean = false): Int {
        val key = Ids(entity, block, item, self)
        return tags[key] ?: if (tags.size == TAGS - 1) 0 else (tags.size + 1).also {
            tags[key] = it
            table[it * 4] = entity
            table[it * 4 + 1] = block
            table[it * 4 + 2] = item
            if (self) own[it / 64] = own[it / 64] or (1L shl it % 64)
        }
    }

    fun entity(type: EntityType<*>, self: Boolean = false) {
        val source = ids ?: return
        submitting = tag((if (self) source.playerId else null) ?: source.entityIds[type] ?: -1, NONE, self = self)
    }

    fun block(state: BlockState) {
        val source = ids ?: return
        submitting = tag(-1, source.blockIds.getOrElse(net.minecraft.world.level.block.Block.BLOCK_STATE_REGISTRY.getId(state)) { -1 })
    }

    fun done() { submitting = 0 }

    /** An item may be part of an entity or block entity. Restore its parent after all layers. */
    inline fun item(item: Item?, submit: () -> Unit) {
        val parent = submitting
        val items = ids?.itemIds
        if (items != null && item != null) {
            val block = if (parent == 0) NONE else table[parent * 4 + 1]
            submitting = tag(table[parent * 4], block, items[item] ?: -1, own[parent / 64] ushr parent % 64 and 1L != 0L)
        }
        try { submit() } finally { submitting = parent }
    }

    @JvmStatic
    fun copied(pose: PoseStack.Pose) { (pose as Any as Tagged).livermoriumTag = submitting }

    @JvmStatic
    fun building(pose: PoseStack.Pose?) { current = (pose as Any? as Tagged?)?.livermoriumTag ?: 0 }

    fun prepared(type: PreparedRenderType) {
        if (current != 0 && table[current * 4 + 1] != NONE) blocks += type
    }

    fun drawing(type: PreparedRenderType?) { this.type = type }

    fun compiled(pipeline: RenderPipeline) { this.pipeline = pipeline }

    /** Null for anything pack programs do not draw, such as text, lines and portals. */
    fun use(held: Boolean, oit: Boolean): Pair<Use, RenderPipeline>? {
        val bound = pipeline ?: return null
        // OIT blends into intermediate bins. Pack buffers need the ordinary color and depth state.
        val pipeline = when {
            !oit -> bound
            type != null -> type!!.pipelineProvider().apply(null) ?: return null
            bound.shaders[ShaderType.VERTEX]?.path == "core/particle" ->
                RenderPipelines.particle(RenderPipelines.ParticleParameters(ParticleRenderPipelineVariant.TRANSLUCENT, null))
            else -> return null
        }
        // Maps use the same textured quads as world labels. Only take them in the hand pass.
        if (held && pipeline.shaders[ShaderType.VERTEX]?.path == "core/text") return Use.HAND to pipeline
        return classify(pipeline, type in blocks)?.let { it to pipeline }
    }

    fun classify(pipeline: RenderPipeline, block: Boolean): Use? {
        val path = pipeline.location.path
        if (path.contains("outline") || pipeline.primitiveTopology != PrimitiveTopology.QUADS) return null
        val blended = pipeline.colorTargetStates.firstOrNull()?.blendFunction()?.isPresent == true
        return when (pipeline.shaders[ShaderType.VERTEX]?.path) {
            "core/particle" -> if (path.contains("weather")) Use.WEATHER else if (blended) Use.PARTICLE_BLENDED else Use.PARTICLE
            "core/rendertype_entity_shadow" -> Use.SPOT
            "core/glint" -> Use.GLINT
            "core/rendertype_crumbling" -> Use.DESTROY
            "core/rendertype_beacon_beam" -> Use.BEACON
            "core/rendertype_lightning" -> Use.LIGHTNING
            "core/clouds" -> Use.CLOUDS
            "core/entity", "core/item", "core/block" -> when {
                "DISSOLVE" in pipeline.shaderDefines.flags -> null
                path.endsWith("eyes") -> Use.EYES
                block -> if (blended) Use.BLOCK_BLENDED else Use.BLOCK
                else -> if (blended) Use.ENTITY_BLENDED else Use.ENTITY
            }
            else -> null
        }
    }

    /** Marks tags of entities, because -1 already means a block without a pack id. */
    private const val NONE = -2
}

/**
 * Takes the game's draws from its own drawing code. Draws [takes] accepts are collected and do not reach
 * [real]. Everything else passes through, so without a pack program the game still draws it.
 */
internal class Recorder(private val real: RenderPass, private val held: Boolean, private val oit: Boolean = false, private val takes: (Use) -> Boolean) :
    RenderPass by real {
    val draws = ArrayList<FeatureDraw>()
    /** The game drew something this recorder did not accept. */
    var passed = false
        private set
    private var texture: Pair<GpuTextureView, GpuSampler>? = null
    private var glint: Pair<GpuTextureView, GpuSampler>? = null
    private var transforms: GpuBufferSlice? = null
    private var vertices: GpuBufferSlice? = null
    private var cloud: GpuBufferSlice? = null
    private var cells: GpuBufferSlice? = null
    private var indices: GpuBuffer? = null
    private var type = IndexType.SHORT

    override fun setUniform(name: String, view: GpuTextureView?, sampler: GpuSampler?) {
        if (view != null && sampler != null) when (name) {
            "Sampler0" -> texture = view to sampler
            "GlintSampler" -> glint = view to sampler
        }
        real.setUniform(name, view, sampler)
    }

    override fun setUniform(name: String, value: GpuBufferSlice) {
        if (name == "DynamicTransforms") transforms = value
        real.setUniform(name, value)
    }

    override fun setUniform(name: String, value: GpuBuffer) {
        if (name == "CloudInfo") cloud = value.slice()
        if (name == "CloudFaces") cells = value.slice()
        real.setUniform(name, value)
    }

    override fun setVertexBuffer(slot: Int, buffer: GpuBufferSlice?) {
        if (slot == 0) vertices = buffer
        real.setVertexBuffer(slot, buffer)
    }

    override fun setIndexBuffer(buffer: GpuBuffer, type: IndexType) {
        indices = buffer
        this.type = type
        real.setIndexBuffer(buffer, type)
    }

    override fun drawIndexed(count: Int, instances: Int, first: Int, base: Int, instance: Int) {
        val found = Features.use(held, oit)
        val use = found?.first?.let { if (held) it.held() else it }
        val image = texture.takeUnless { use == Use.LIGHTNING }
        val clouds = use == Use.CLOUDS
        val block = if (clouds) cloud else transforms
        val missing = if (clouds) cells == null else vertices == null || (image == null && use != Use.LIGHTNING)
        if (use == null || block == null || missing || instances != 1 || !takes(use)) {
            passed = true
            return real.drawIndexed(count, instances, first, base, instance)
        }
        // The real pass only filters. The idle pass already saved these draws.
        if (real !== Idle) return
        val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).buffer
        draws += FeatureDraw(use, found.second, if (clouds) null else image,
            glint.takeIf { "GLINT" in found.second.shaderDefines.flags }, block, if (clouds) null else vertices, if (clouds) cells else null,
            indices.takeIf { it !== shared }, type, count, first, base)
    }

    override fun activeSubpass() = if (oit && real === Idle) OitStage.ACCUMULATE.subpass() else real.activeSubpass()

    override fun close() = real.close()

    companion object {
        /** Collects draws without drawing anything. */
        fun idle(held: Boolean = false, oit: Boolean = false, takes: (Use) -> Boolean) = Recorder(Idle, held, oit, takes)
    }
}

/** Accepts every call and draws nothing. */
private object Idle : RenderPass {
    override fun layout() = RenderPassLayouts.COLOR_DEPTH
    override fun activeSubpass() = RenderPassLayouts.COLOR_DEPTH.subpass(0)
    override fun nextSubpass() = Unit
    override fun pushDebugGroup(label: Supplier<String>) = Unit
    override fun popDebugGroup() = Unit
    override fun writeTimestamp(pool: GpuQueryPool, index: Int) = Unit
    override fun setPipeline(pipeline: CompiledRenderPipeline) = Unit
    override fun setUniform(name: String, view: GpuTextureView?) = Unit
    override fun setUniform(name: String, view: GpuTextureView?, sampler: GpuSampler?) = Unit
    override fun setUniform(name: String, value: GpuBuffer) = Unit
    override fun setUniform(name: String, value: GpuBufferSlice) = Unit
    override fun pushConstants(value: ByteBuffer) = Unit
    override fun setViewport(x: Int, y: Int, width: Int, height: Int) = Unit
    override fun enableScissor(x: Int, y: Int, width: Int, height: Int) = Unit
    override fun disableScissor() = Unit
    override fun setVertexBuffer(slot: Int, buffer: GpuBufferSlice?) = Unit
    override fun setIndexBuffer(buffer: GpuBuffer, type: IndexType) = Unit
    override fun drawIndexed(count: Int, instances: Int, first: Int, base: Int, instance: Int) = Unit
    override fun multiDrawIndexed(parameters: IntBuffer, instances: Int, instance: Int, count: Int) = Unit
    override fun multiDrawIndexed(offsets: PointerBuffer, counts: IntBuffer, vertices: IntBuffer, count: Int) = Unit
    override fun drawIndexedIndirect(commands: GpuBufferSlice, count: Int) = Unit
    override fun <T : Any> drawMultipleIndexed(draws: Collection<RenderPass.Draw<T>>, uniforms: Collection<String>, argument: T) = Unit
    override fun draw(count: Int, instances: Int, first: Int, instance: Int) = Unit
    override fun multiDraw(parameters: IntBuffer, instances: Int, instance: Int, count: Int) = Unit
    override fun multiDraw(first: IntBuffer, counts: IntBuffer, count: Int) = Unit
    override fun drawIndirect(commands: GpuBufferSlice, count: Int) = Unit
    override fun close() = Unit
}
