package dev.livermorium

import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import com.mojang.renderpearl.api.textures.GpuTextureView
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.client.renderer.SkyRenderer
import net.minecraft.client.renderer.SubmitNodeStorage
import net.minecraft.client.renderer.entity.state.AvatarRenderState
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.world.phys.Vec3
import net.minecraft.world.level.chunk.status.ChunkStatus
import net.minecraft.core.SectionPos
import net.minecraft.world.entity.Entity
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.commands.RenderPass
import dev.livermorium.mixin.HandAccess
import dev.livermorium.mixin.LevelAccess
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.state.level.SkyRenderState
import org.joml.Matrix4f
import org.joml.Vector4f
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

/** Entities behind the camera are read every frame, so a crowded farm must not stall it. */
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

/** Owns the selected effect and decides when its passes run inside the game's frame. */
object WorldEffects {
    private val log = LoggerFactory.getLogger("Livermorium")
    private val dirty = AtomicBoolean()
    private var watch: PackWatch? = null
    private var pending: CompletableFuture<Pair<Prepared, Utilities>>? = null
    private var prepared: Pair<Prepared, Utilities>? = null
    private var chain: Chain? = null
    private var ready = false
    private var dimension = ""
    /** Keeps the effect loaded but shows the vanilla image. Not saved. */
    var paused = false
        private set
    var split = false
        set(value) {
            field = value
            vanillaFrame = false
            chain?.forget()
        }
    private var vanillaFrame = false
    private val running get() = ready && !paused && !vanillaFrame
    var selected = "Off"
        private set
    var status = "Off"
        private set
    private var progress = ui("Off")
    val displayStatus get() = progress.string
    var failure: String? = null
        private set
    val loaded get() = ready && !dirty.get()
    /** What the selected pack asks for that this version does not run. */
    var notes = emptyList<String>()
        private set
    var strength = 1f
    /** False when another mod draws terrain, so the selected effect runs with an empty shadow map. */
    var shadows = true
        private set
    val gpuMs get() = chain?.takeIf { running }?.gpuMs ?: 0f
    internal fun passTimes() = chain?.takeIf { running && Client.timing }?.passTimes().orEmpty()
    val sodiumSections get() = chain?.sodiumSections ?: 0
    val casters get() = chain?.casters ?: 0

    /** Projection of the level being drawn, including view bobbing and nausea. */
    internal var levelProjection: Matrix4f? = null
    private val jitter = Jitter()
    /** The last frame left out the effect's own post passes, so nothing would average the next one either. */
    private var bypassed = false
    /** The game asks for its projection before [renderWorld], so the offset of the frame is chosen here. */
    internal fun nextJitter(matrix: Matrix4f): Matrix4f {
        if (running && !split && !bypassed && chain!!.temporal) jitter.next(renderedWidth, renderedHeight) else jitter.stop()
        return jitter.shift(matrix)
    }
    /** [matrix] moved like the game's projection of this frame. */
    internal fun jittered(matrix: Matrix4f) = jitter.shift(matrix)
    /** ZIP packs bring their own antialiasing, and RTX has its own history. */
    val supportsTaa get() = selected != "Off" && selected != Preferences.RTX && !selected.startsWith("zip:")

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
    val handDone get() = running && handTaken && hand == null

    /** Terrain on RT cores through Vulkan ray queries. */
    val canTraceHardware get() = RayScene.supported(RenderSystem.getDevice())
    val raySections get() = chain?.raySections ?: 0
    val rayBytes get() = chain?.rayBytes ?: 0
    /** Quads of mobs, players and block entities that rays can hit. */
    val rayFaces get() = chain?.rayFaces ?: 0
    val canTrace get() = Casters.available && Volumes.supportsVoxelRays(RenderSystem.getDevice())

    /** The saved ray mode of Sunlight, or "false" when this GPU or renderer cannot run it. */
    val rays get() = Preferences.read("@rays", "false").takeIf { it in rayModes } ?: "false"
    val rayModes get() = listOfNotNull("false", "true".takeIf { canTrace })
    val supportsGtao get() = selected == "Identity" || selected == "Sunlight"
    val rayLamps get() = chain?.rayLamps ?: 0

    // Extraction precedes the comparison frame selection. Keep potential casters for either half.
    private fun casts(what: String) = ready && !paused && Casters.available &&
        chain!!.run { traces || source.caster != null && what in source.plan.casts }

    /** How far from the camera an object outside the view still matters. Rays use the distance of the RTX lighting. */
    private val reach get() = (chain!!.source.plan.shadow?.distance?.toDouble() ?: 96.0) + 16

    // A wall only proves camera occlusion. Keep the original caster even outside the
    // offscreen search radius, without consuming the budget for offscreen objects.
    val wallShadows get() = loaded && !paused && !split && casts("entity") && casts("block")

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
        Features.begin(chain?.source?.takeIf { running })
        if (!running) return extracting()
        try {
            val state = renderer.gameRenderState().levelRenderState
            chain!!.record(draws)
            if (chain!!.takes(Use.HAND)) {
                val recorder = Recorder.idle(held = true, takes = chain!!::takes)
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
        } catch (e: Exception) { fail(e) } finally { extracting() }
        // Only the main world counts, not the hand and shadow casters batched above.
        if (running && chain!!.tracksObjects) ObjectMotion.begin()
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
        if (running) Recorder(pass, false, oit, chain!!::takes) else pass

    val drawsClouds get() = running && chain!!.takes(Use.CLOUDS)
    val drawsWeather get() = running && chain!!.takes(Use.WEATHER)

    private fun recordWorld() {
        val frame = frame ?: return
        this.frame = null
        val source = chain!!.source
        if (!Casters.available || source.features.isEmpty() && source.caster == null && !chain!!.traces) return
        fun wanted(use: Use) = chain!!.takes(use) || ((source.caster != null || chain!!.traces) && use in SOLID)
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

    /** True when the opaque and translucent halves of the world must be drawn in separate passes. */
    val splitsWorld get() = running

    fun choose(name: String) {
        if (name != selected) split = false
        selected = name
        paused = false
        notes = emptyList()
        failure = null
        progress = ui(if (name == "Off") "Off" else "waiting")
        strength = Preferences.read("strength", "1.0").toFloatOrNull()?.takeIf { it in 0f..1f } ?: 1f
        status = if (name == "Off") "Off" else "Waiting for world"
        dirty.set(true)
    }

    /** Call between frames. */
    fun pause() {
        if (selected == "Off") return
        split = false
        paused = !paused
        // Buffers hold the last frame before the pause.
        if (!paused) chain?.forget()
    }

    fun reload() = dirty.set(true)

    private var small: RenderTarget? = null
    var worldTarget: RenderTarget? = null
        private set
    /** Terrain textures of a smaller world need sharper mipmaps. */
    fun terrainSampler(sampler: GpuSampler) = chain?.takeIf { worldTarget != null }?.sharpen(sampler) ?: sampler
    var renderedWidth = 0
        private set
    private var renderedHeight = 0

    /** Only the level uses this target. Restore the display target before 3D HUD and UI draws. */
    fun renderWorld(output: RenderTarget, consistentDepth: Boolean, draw: () -> Unit) {
        update(output)
        val active = chain
        val ratio = active?.ratio ?: 1.0
        if (!running || split || consistentDepth || active == null || output.width < 4 || output.height < 4) {
            renderedWidth = output.width
            renderedHeight = output.height
            bypassed = true
            active?.skipPost()
            draw()
            jitter.stop()
            return
        }
        bypassed = false
        if (ratio == 1.0) {
            renderedWidth = output.width
            renderedHeight = output.height
            draw()
            jitter.stop()
            if (chain === active && active.nativePost) {
                try { active.resolveWorld(output, output) } catch (e: Exception) { fail(e) }
            }
            return
        }
        // Even sizes only. With an odd width the seam of the game's sky disc can fall on the middle column.
        val w = (output.width / ratio).toInt() and 1.inv()
        val h = (output.height / ratio).toInt() and 1.inv()
        val target = try {
            if (small?.width != w || small?.height != h) {
                small?.destroyBuffers()
                small = null
                small = com.mojang.blaze3d.pipeline.MainTarget(w, h)
            }
            checkNotNull(small)
        } catch (e: Exception) {
            fail(e)
            draw()
            return
        }
        renderedWidth = target.width
        renderedHeight = target.height
        worldTarget = target
        try { draw() } finally {
            worldTarget = null
            jitter.stop()
        }
        if (chain === active) {
            try { active.resolveWorld(target, output); return } catch (e: Exception) { fail(e) }
        }
        target.blitAndBlendToTexture(output.colorTextureView!!)
    }

    fun close() {
        small?.destroyBuffers()
        small = null
        watch = null
        release()
    }

    private fun release() {
        // An unfinished plan still owns a native layout.
        pending?.thenAccept { it.first.close() }
        pending = null
        chain?.close()
        chain = null
        ObjectMotion.clear()
        ready = false
        prepared?.first?.close()
        prepared = null
        notes = emptyList()
    }

    private fun fail(e: Throwable) {
        // Keep watching so a corrected ZIP can recover without a manual reload.
        release()
        val cause = generateSequence(e) { it.cause }.last()
        status = cause.message.orEmpty().lineSequence().first().removePrefix("Error: ").take(90)
        failure = cause.message.orEmpty().take(1024)
        progress = ui("failed")
        log.error("Effect disabled, retaining vanilla output", e)
    }

    /** The pack draws its own clouds or wants none. */
    val hidesClouds get() = running && "clouds" in chain!!.source.plan.hidden

    /** The game draws its sky for the coming main image. */
    fun sky(renderer: SkyRenderer, state: SkyRenderState, fog: Vector4f) {
        if (running) chain!!.sky = SkyFrame(renderer, state, fog)
    }

    /** Advance loading. Runs once per level frame, outside any render pass. */
    fun update(main: RenderTarget) {
        vanillaFrame = split && ready && !paused && !vanillaFrame
        chain?.sky = null
        try {
            val current = Minecraft.getInstance().level?.dimension()?.identifier()?.toString() ?: "minecraft:overworld"
            if (dimension != current) {
                dimension = current
                dirty.set(true)
            }
            if (dirty.getAndSet(false) || (pending == null && watch?.poll() == true)) {
                close()
                failure = null
                progress = ui(if (selected == "Off") "Off" else "preparing")
                status = if (selected == "Off") "Off" else "Preparing"
                if (selected == "Off") return
                val ratio = Fsr.modes[Preferences.read("@fsr", "Off")] ?: 1.0
                val sharpness = Fsr.strength(ratio > 1.0)
                val taa = supportsTaa && Preferences.read("@taa", "false") == "true"
                val smaa = !taa && ratio == 1.0 && Preferences.read("@smaa", "false") == "true"
                val gtao = supportsGtao && Preferences.read("@gtao", "false") == "true"
                val motion = Motion.enabled || taa
                val mode = rays
                val traced = selected == Preferences.RTX
                require(!traced || canTraceHardware) { "This GPU, driver or renderer has no hardware ray tracing" }
                val request = Preferences.request(selected, dimension) + if (selected == "Sunlight") "\u001f@rays=$mode" else ""
                val file = if (selected.startsWith("zip:")) PackWatch(Path.of(selected.drop(4))) else null
                watch = file
                pending = CompletableFuture.supplyAsync {
                    file?.start()
                    val plan = prepare(request)
                    try {
                        plan.blockTable
                        plan.itemIds
                        plan.entityIds
                        plan to Utilities(if (ratio > 1.0 || sharpness > 0) Fsr(ratio, sharpness) else null,
                            if (traced) RayShaders() else null, if (smaa) Smaa else null, if (gtao) XeGtao else null,
                            if (motion) Motion else null, if (taa) Taa else null)
                    } catch (e: Throwable) {
                        plan.close()
                        throw e
                    }
                }
            }
            pending?.let {
                if (!it.isDone) return
                pending = null
                prepared = it.join()
            }
            val (plan, utilities) = prepared ?: return
            if (main.width <= 0 || main.height <= 0) return
            val device = RenderSystem.getDevice()
            val color = checkNotNull(main.colorTexture)
            if (chain?.device !== device || chain?.format != color.format) {
                chain?.close()
                chain = null
                ready = false
                require((device as? DeviceAccess)?.livermoriumBackend() is VulkanDevice) { "Vulkan required" }
                require(color.usage() and GpuTexture.USAGE_TEXTURE_BINDING != 0 &&
                    main.depthTexture!!.usage() and GpuTexture.USAGE_TEXTURE_BINDING != 0) { "World targets cannot be sampled" }
                chain = Chain.open(device, color.format, plan, utilities)
            }
            if (ready) return
            val left = chain!!.build()
            if (left > 0) {
                progress = ui("left", left)
                status = "Preparing, $left pipelines left"
                return
            }
            ready = true
            shadows = plan.plan.shadow == null || Casters.available
            notes = plan.notes + listOfNotNull("shadows with this terrain renderer".takeIf { !shadows },
                "pack terrain with this terrain renderer".takeIf { plan.terrain != null && !Casters.available },
                "Sodium block states beyond 65534".takeIf {
                    SodiumSupport.enabled && plan.terrain != null && plan.blockIds.size > 65535
                })
            status = "Active: " + (if (plan.names.size <= 4) plan.names.joinToString(" > ") else "${plan.names.size} passes") +
                (if (shadows) "" else " | no shadows") + if (notes.isEmpty()) "" else " | partial support"
            progress = ui("active", if (plan.names.size <= 4) plan.names.joinToString(" > ") else ui("passes", plan.names.size))
            if (!shadows) progress.append(" | ").append(ui("no_shadows"))
            if (notes.isNotEmpty()) progress.append(" | ").append(ui("partial"))
            log.info("World effects {} | {} | {} | {}", Preferences.label(selected), color.format, status, plan.names)
            notes.forEach { log.warn("Not supported in {}: {}", Preferences.label(selected), it) }
        } catch (e: Exception) { fail(e) }
    }

    /** Before the main world pass: capture the camera and draw the shadow map. */
    fun begin(main: RenderTarget) {
        if (!running) return
        try {
            recordWorld()
            chain!!.begin(main, strength)
        } catch (e: Exception) { fail(e) }
    }

    /** Offered each terrain draw of the main world. True when a pack program will draw it instead. */
    fun takes(chunks: ChunkSectionsToRender, layers: Array<ChunkSectionLayer>, waterMask: GpuTextureView?) =
        running && chain!!.takes(chunks, layers, waterMask)

    /** True when the game must draw its objects after [terrainDrawn] instead of right behind the terrain. */
    val splitsTerrain get() = running && chain!!.splitsTerrain

    /** The main pass closed with the sky and the game's opaque terrain in it. */
    fun terrainDrawn(main: RenderTarget) {
        if (!running) return
        try { chain!!.terrainDrawn(main) } catch (e: Exception) { fail(e) }
    }

    /** The motion image of the last frame, borrowed until the next one. */
    internal val motionTexture get() = chain?.takeIf { running }?.motionTexture
    val motionValid get() = running && chain!!.motionValid

    fun opaque(main: RenderTarget) {
        if (!running) return
        try { chain!!.opaque(main, strength) } catch (e: Exception) { fail(e) }
    }

    fun finish(main: RenderTarget) {
        if (!ready || paused) return
        try {
            if (!vanillaFrame) {
                chain!!.finish(main)
                if (Motion.view) chain!!.showMotion(main)
            }
            if (split) chain!!.compare(main, vanillaFrame)
        } catch (e: Exception) { fail(e) }
    }
}
