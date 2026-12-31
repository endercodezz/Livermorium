package dev.livermorium

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.commands.RenderPass
import dev.livermorium.mixin.HandAccess
import dev.livermorium.mixin.LevelAccess
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.entity.state.AvatarRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Entity
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.world.phys.Vec3

private const val MAX_UNSEEN = 256

/** Objects that can cast a shadow even when the pack has no program for their image. */
internal val SOLID = setOf(Use.ENTITY, Use.ENTITY_BLENDED, Use.BLOCK, Use.BLOCK_BLENDED)

// Visit each chunk once, starting near the camera so distant casters cannot exhaust the budget first.
internal inline fun visitShadowChunks(cx: Int, cz: Int, radius: Int, visit: (Int, Int) -> Unit) {
    visit(cx, cz)
    for (r in 1..radius) {
        for (x in cx - r..cx + r) {
            visit(x, cz - r)
            visit(x, cz + r)
        }
        for (z in cz - r + 1 until cz + r) {
            visit(cx - r, z)
            visit(cx + r, z)
        }
    }
}

/** Collects the objects of every frame for the effect: what the game batched, the hand, and casters outside the view. */
object WorldObjects {
    private var draws = FrameDraws()
    private var frame: FeatureRenderDispatcher.PreparedFrame? = null
    /** States of objects outside the view that may still cast a shadow into it, and the player last. */
    private val unseen = ArrayList<EntityRenderState>()
    private val hiddenBlocks = ArrayList<BlockEntityRenderState>()
    private var wallMobs = 0
    private val storage = SubmitNodeStorage()
    /** Set while the game's hand code runs early, to collect the hand for the pack. */
    private var hand: Recorder? = null
    private var handTaken = false
    /** The pack has already drawn the hand of this frame. */
    val handDone get() = WorldEffects.live != null && handTaken && hand == null

    /** Whether the light wants this kind of object, in either half of a comparison. */
    private fun casts(what: String) = Casters.available &&
        WorldEffects.coming?.run { traces || source.caster != null && what in source.plan.casts } == true

    /** How far from the camera an object outside the view still matters. Rays use the distance of the RTX lighting. */
    private val reach get() = (WorldEffects.coming?.source?.plan?.shadow?.distance?.toDouble() ?: 96.0) + 16

    // A wall only proves camera occlusion. Keep the original caster even outside the
    // offscreen search radius, without consuming the budget for offscreen objects.
    val wallShadows get() = WorldEffects.loaded && !WorldEffects.paused && !WorldEffects.split && casts("entity") && casts("block")

    fun keepMob(entity: Entity, partial: Float): Boolean {
        if (wallMobs >= MAX_UNSEEN) return false
        unseen += Minecraft.getInstance().levelRenderer.entityRenderDispatcher().extractEntity(entity, partial)
        wallMobs++
        return true
    }

    fun keepBlock(state: BlockEntityRenderState): Boolean {
        if (hiddenBlocks.size >= MAX_UNSEEN) return false
        hiddenBlocks += state
        return true
    }

    /** Offered each entity the game leaves out of the main image, while it reads the world for the next frame. */
    fun unseen(entity: Entity, partial: Float, x: Double, y: Double, z: Double) {
        if (!casts("entity") || entity === Minecraft.getInstance().player || !entity.shouldRender(x, y, z)) return
        val reach = reach
        if (entity.distanceToSqr(x, y, z) > reach * reach || unseen.size - wallMobs >= MAX_UNSEEN) return
        unseen += Minecraft.getInstance().levelRenderer.entityRenderDispatcher().extractEntity(entity, partial)
    }

    /** The game does not extract the player it looks through. */
    fun extracted(partial: Float) {
        val mc = Minecraft.getInstance()
        val player = mc.player ?: return
        if (!casts("player") || player.isSpectator) return
        val shown = mc.gameRenderer.mainCamera().let { it.isDetached || it.entity() !== player || player.isSleeping }
        if (!shown || !casts("entity")) unseen += mc.levelRenderer.entityRenderDispatcher().extractEntity(player, partial)
    }

    /** During client extraction, sections behind the camera may have no compiled mesh yet. Never load chunks. */
    fun unseenBlocks(camera: Vec3, partial: Float, visible: List<BlockEntityRenderState>) {
        if (!casts("block")) return
        val mc = Minecraft.getInstance()
        val chunks = mc.level?.chunkSource ?: return
        val dispatcher = mc.levelRenderer.blockEntityRenderDispatcher()
        val seen = visible.mapTo(HashSet()) { it.blockPos }
        hiddenBlocks.mapTo(seen) { it.blockPos }
        val limit = hiddenBlocks.size + MAX_UNSEEN
        val reach = reach
        val radius = minOf(mc.options.effectiveRenderDistance, kotlin.math.ceil(reach / 16).toInt())
        val cx = SectionPos.blockToSectionCoord(camera.x)
        val cz = SectionPos.blockToSectionCoord(camera.z)
        visitShadowChunks(cx, cz, radius) { x, z ->
            val chunk = chunks.getChunk(x, z, ChunkStatus.FULL, false) ?: return@visitShadowChunks
            for (block in chunk.blockEntities.values) {
                val pos = block.blockPos
                if (block.isRemoved || !pos.closerToCenterThan(camera, reach) || pos in seen) continue
                val state = dispatcher.tryExtractRenderState<_, BlockEntityRenderState>(block, partial, null, false) ?: continue
                hiddenBlocks += state
                if (hiddenBlocks.size >= limit) return
            }
        }
    }

    fun extracting() {
        wallMobs = 0
        unseen.clear()
        hiddenBlocks.clear()
    }

    fun submitting(state: EntityRenderState) {
        Features.entity(state.entityType, state is AvatarRenderState && state.id == Minecraft.getInstance().player?.id)
        ObjectMotion.entity((state as Identified).livermoriumId)
    }

    /** Before the game batches the world: collect the hand and what only the light sees. */
    fun collect(renderer: GameRenderer) {
        draws = FrameDraws()
        frame = null
        handTaken = false
        val chain = WorldEffects.live
        Features.begin(chain?.source)
        if (chain == null) return extracting()
        try {
            val state = renderer.gameRenderState().levelRenderState
            chain.record(draws)
            if (chain.takes(Use.HAND)) {
                val recorder = Recorder.idle(held = true, takes = chain::takes)
                hand = recorder
                try {
                    (renderer as HandAccess).livermoriumHand(state.cameraRenderState, state.playerRenderState,
                        renderer.mainRenderTarget().depthTextureView!!)
                } finally { hand = null }
                // Keep the whole hand with the game if any layer needs an unsupported program.
                if (recorder.draws.isNotEmpty() && !recorder.passed) {
                    draws.hand = recorder.draws
                    handTaken = true
                }
            }
            if (unseen.isNotEmpty() || hiddenBlocks.isNotEmpty()) draws.unseen = shadows(state.cameraRenderState)
        } catch (e: Exception) { WorldEffects.fail(e) } finally { extracting() }
        // Only the main world counts, not the hand and shadow casters batched above.
        if (WorldEffects.live?.tracksObjects == true) ObjectMotion.begin()
    }

    private fun shadows(camera: CameraRenderState): List<FeatureDraw> {
        val renderer = Minecraft.getInstance().levelRenderer
        val poses = PoseStack()
        for (state in unseen) renderer.entityRenderDispatcher().submit(state, camera, state.x - camera.pos.x, state.y - camera.pos.y,
            state.z - camera.pos.z, poses, storage)
        for (state in hiddenBlocks) {
            val pos = state.blockPos
            poses.pushPose()
            poses.translate(pos.x - camera.pos.x, pos.y - camera.pos.y, pos.z - camera.pos.z)
            renderer.blockEntityRenderDispatcher().submit(state, poses, storage, camera)
            poses.popPose()
        }
        val recorder = Recorder.idle { true }
        (renderer as LevelAccess).livermoriumFeatures().prepareFrame(storage).use {
            it.executeSolid(recorder)
            it.executeTranslucent(recorder)
        }
        return recorder.draws
    }

    fun handPass(original: () -> RenderPass): RenderPass = hand ?: original()

    /** The game batched the world. Its draws are read again when the main pass is about to open. */
    internal fun prepared(frame: FeatureRenderDispatcher.PreparedFrame) {
        this.frame = frame
        ObjectMotion.end()
    }

    /** Hides from [pass] what the pack draws itself. */
    fun filter(pass: RenderPass, oit: Boolean = false): RenderPass =
        WorldEffects.live?.let { Recorder(pass, false, oit, it::takes) } ?: pass

    val drawsClouds get() = WorldEffects.live?.takes(Use.CLOUDS) == true
    val drawsWeather get() = WorldEffects.live?.takes(Use.WEATHER) == true

    /** Read the batched world again for the programs of [chain], just before the frame begins. */
    internal fun record(chain: Chain) {
        val frame = frame ?: return
        this.frame = null
        val source = chain.source
        if (!Casters.available || source.features.isEmpty() && source.caster == null && !chain.traces) return
        fun wanted(use: Use) = chain.takes(use) || ((source.caster != null || chain.traces) && use in SOLID)
        fun record(body: (RenderPass) -> Unit) = Recorder.idle(takes = ::wanted).also(body).draws
        draws.solid = record(frame::executeSolid)
        if (Minecraft.getInstance().gameRenderer.useImprovedTransparency()) {
            // The same geometry runs in all three OIT stages. Capture it once, after water.
            val recorder = Recorder.idle(oit = true, takes = ::wanted)
            frame.executeOit(OitStage.ACCUMULATE, recorder)
            draws.after = recorder.draws
        } else {
            draws.before = record(frame::executeTranslucent)
            draws.after = record(frame::executeTranslucentAfterTerrain)
        }
        val access = Minecraft.getInstance().levelRenderer as LevelAccess
        draws.weather = record {
            val state = Minecraft.getInstance().gameRenderer.gameRenderState()
            if (drawsClouds && access.livermoriumCloudy()) access.livermoriumClouds().render(state.optionsRenderState.cloudStatus, it)
            if (drawsWeather) access.livermoriumWeather().render(state.levelRenderState.weatherRenderState, it, null)
        }
    }
}
