package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import org.lwjgl.system.MemoryStack

/**
 * The game's own limit for cut-out blocks. It prepares the smaller images of their textures for this value,
 * so a lower one fills the gaps in leaves.
 */
private const val CUTOUT = 0.5f

// Values of MC_RENDER_STAGE_* in pipeline/program.rs. The shadow map draws solid and cut-out blocks together as solid ones.
private const val STAGE_SOLID = 8
private const val STAGE_CUTOUT = 10
internal const val STAGE_TRANSLUCENT = 17

/** Values of MC_RENDER_STAGE_* in pipeline/program.rs. */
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

/** A recorded draw with the pipeline state it needs. */
internal class Batch(val shape: FeatureShape, val draw: FeatureDraw, val shine: Boolean)

/** Draws the world with the pack's programs: terrain, sky and objects. */
internal class WorldDraws(private val canvas: Canvas, private val source: Prepared, private val programs: Programs,
    private val resources: Resources, private val targets: Targets, private val state: FrameState) {
    private val dome = if (source.skyBasic == null) null else canvas.own(SkyFrame.dome(canvas.device))
    var sodiumSections = 0

    /** Draw into the pack's current images, tested against the game's depth. */
    private inline fun into(stage: Stage, main: RenderTarget, body: (RenderPass) -> Unit) {
        targets.mipmaps(stage)
        canvas.pass(stage.plan.name, programs.layout(stage), targets.attachments(stage), main.depthTextureView!!, body)
        resources.sync(stage)
    }

    /** Prepare a pass for terrain sections. */
    fun terrain(pass: RenderPass, stage: Stage, layer: Int = STAGE_SOLID) {
        pass.setPipeline(programs[stage])
        resources.bind(pass, stage)
        pass.setUniform("lvBlocks", resources.blocks!!.slice())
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

    /** Draw the game's visible terrain. */
    fun terrain(stage: Stage, main: RenderTarget, visible: ChunkSectionsToRender, layers: List<ChunkSectionLayer>) = canvas.timed(source.label(stage)) {
        val sodium = if (visible is ChunkSectionsToRender.DrawIndirect) null else layers.map { SodiumTerrain.visible(it) }
        into(stage, main) { pass ->
            terrain(pass, stage)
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
    }

    /** Replace the game's sky wherever nothing else was drawn. */
    fun sky(frame: SkyFrame, main: RenderTarget) {
        // Packs expect the fog color behind their sky, not the sky the game has already drawn.
        targets.backdrop(main, frame.fog.x, frame.fog.y, frame.fog.z, resources.white.view)
        val draws = frame.draws(state.view, source.plan.sunRotation, dome, source.plan.hidden)
        for ((textured, group) in draws.groupBy { it.shape.textured }.toSortedMap()) {
            val stage = source.sky(textured)!!
            canvas.timed(source.label(stage)) {
                into(stage, main) { pass ->
                    for (draw in group) {
                        pass.setPipeline(programs[draw.shape])
                        resources.bind(pass, stage, if (!textured) null else if (draw.flash) frame.flashTexture else frame.texture)
                        SkyFrame.draw(pass, draw)
                    }
                }
            }
        }
    }

    /** Draw objects in the game's order. */
    fun objects(list: List<FeatureDraw>, main: RenderTarget) {
        val batches = list.filter { it.use != Use.SPOT }.flatMap { draw ->
            programs.shapes(draw.use, draw.pipeline).map { (shape, shine) -> Batch(shape, draw, shine) } }
        if (batches.isEmpty()) return
        prepare(batches)
        var first = 0
        while (first < batches.size) {
            val stage = batches[first].shape.stage
            var end = first + 1
            while (end < batches.size && batches[end].shape.stage === stage) end++
            val group = batches.subList(first, end)
            canvas.timed(source.label(stage)) { into(stage, main) { features(it, group) } }
            first = end
        }
    }

    /** Growing the shared indices or compiling is not possible inside a pass. */
    fun prepare(batches: List<Batch>) {
        batches.forEach { programs[it.shape] }
        batches.filter { it.draw.indices == null }.maxOfOrNull { it.draw.count }?.let {
            RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS).getBuffer(it)
        }
    }

    /** Draw prepared batches inside an open pass whose attachments fit their stages. */
    fun features(pass: RenderPass, batches: List<Batch>) {
        val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        var last: FeatureShape? = null
        MemoryStack.stackPush().use { stack ->
            val strength = Minecraft.getInstance().options.glintStrength().get().toFloat()
            val constants = stack.malloc(FEATURE_CONSTANTS)
            for (batch in batches) {
                val draw = batch.draw
                val texture = if (batch.shine) draw.glint ?: draw.texture else draw.texture
                if (batch.shape != last || draw.cells != null) {
                    pass.setPipeline(programs[batch.shape])
                    resources.bind(pass, batch.shape.stage, texture)
                    pass.setUniform("lvTags", draw.cells ?: resources.tags!!.slice())
                    last = batch.shape
                } else if (batch.shape.stage.plan.samplers.any { it.name == "atlas" })
                    pass.setUniform("atlas", texture?.first ?: resources.white.view, texture?.second ?: canvas.nearest)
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
}
