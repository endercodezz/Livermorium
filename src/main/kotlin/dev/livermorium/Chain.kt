package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender

/**
 * GPU objects for one prepared plan and the order of its frame. Created, used and closed on the render thread.
 * RenderPearl delays destruction until submitted frames finish.
 */
internal class Chain private constructor(val device: GpuDevice, val format: GpuFormat, val source: Prepared,
    utilities: Utilities, private val owned: MutableList<AutoCloseable>) : AutoCloseable {
    private val plan = source.plan
    /** Runs once after the buffers are cleared, not every frame. */
    private val setupPasses = source.passes.filter { it.plan.name.startsWith("setup") }
    private val shadowPasses = source.passes.filter { it.plan.name.startsWith("shadowcomp") }
    private val latePasses = source.passes.filter(source::isLate)
    private val opaquePasses = source.passes - (setupPasses + shadowPasses + latePasses).toSet()
    /** The ray programs read the sky these passes draw. */
    private val skyPasses = if (utilities.rays == null) emptyList() else opaquePasses.filter { it.plan.name.startsWith("prepare") }
    private val lightPasses = opaquePasses - skyPasses.toSet()

    private val state = FrameState(plan.sunRotation, plan.shadow?.distance ?: 160f, source.itemIds)
    private val canvas = Canvas(device, format, utilities, owned)
    private val targets = Targets(canvas, source)
    private val shadowImages = ShadowImages(canvas, plan)
    private val resources = Resources(canvas, source, targets, shadowImages)
    private val programs = Programs(canvas, source, resources)
    private val world = WorldDraws(canvas, source, programs, resources, targets, state)
    private val shadow = source.shadow?.let { ShadowMap(canvas, source, it, shadowImages, programs, resources, world, state) }
    private val occlusion = utilities.gtao?.let { Occlusion(canvas, it, state) }
    private val motion = utilities.motion?.let { MotionImage(canvas, it, source.terrain != null, resources.black) }
    private val post = PostProcess(canvas, motion, state)
    private val dynamic = DynamicResolution.create(utilities)?.let { canvas.own(it) }
    private val comparison = Comparison(canvas)
    /** Hardware ray queries for the RTX effect. It reads traced light from colortex7, lit air from 6 and reflections from 8. */
    private val rays = utilities.rays?.let { canvas.own(RayScene(device, it, source.blockIds, listOf(canvas.nearest, canvas.linear, canvas.repeat))) }
    /** Before the world, opaque, finished world and post-processing. */
    private val phases = List(4) { GpuTimer() }

    private var draws = FrameDraws()
    /** Terrain the game prepared this frame and a pack program draws. */
    private var chunks: ChunkSectionsToRender? = null
    /** Set while the game draws its sky, used by [opaque] in the same frame. */
    var sky: SkyFrame? = null
    private var begun = false
    private var inFrame = false
    /** The camera jumped, so nothing of the last frame can be reused. */
    private var jumped = true
    /** The pack replaced part of the game's image this frame. */
    private var replaced = false

    /** The world's size for an output size. */
    fun worldSize(w: Int, h: Int) = post.size(w, h, dynamic?.begin(w, h))
    val posts get() = post.active
    val temporal get() = post.temporal
    val jitterPhases get() = post.phases
    val tracksObjects get() = motion != null
    val motionTexture get() = motion?.image?.texture
    val motionValid get() = motion?.valid == true
    val sodiumSections get() = world.sodiumSections
    /** Sections drawn into the most recent shadow map. */
    val casters get() = shadow?.casters ?: 0
    val rayLamps get() = rays?.lamps ?: 0
    val raySections get() = rays?.sections ?: 0
    val rayBytes get() = rays?.bytes ?: 0
    val rayFaces get() = rays?.faces ?: 0
    /** Rays shade the world, so they need every object that a shadow map would. */
    val traces get() = rays != null
    val gpuMs get() = phases.sumOf { it.ms.toDouble() }.toFloat()
    fun passTimes() = canvas.times()
    fun sharpen(sampler: GpuSampler) = canvas.sharpen(sampler)

    /** Driver compilation is synchronous, so build one pipeline per call. Returns the number left. */
    fun build(): Int {
        for (part in listOf(programs::build, { occlusion?.build() ?: 0 }, { motion?.build() ?: 0 }, post::build)) {
            val left = part()
            if (left > 0) return left
        }
        targets.build()
        return 0
    }

    /** True when a pack program draws this kind of object, so the game must not. */
    fun takes(use: Use): Boolean = when {
        !Casters.available -> false
        use == Use.SPOT -> traces || source.caster != null && "entity" in plan.casts
        // Without the pack's terrain its other buffers stay empty, and it would light these objects wrongly.
        source.terrain == null -> false
        else -> use.plan in source.features
    }

    /** True when the pack draws these layers of the world in this frame. */
    fun takes(sections: ChunkSectionsToRender, layers: Array<ChunkSectionLayer>, mask: GpuTextureView?): Boolean {
        // Translucent layers come after opaque(), and only follow terrain that was taken in the same frame.
        if (ChunkSectionLayer.TRANSLUCENT in layers) return source.water != null && chunks === sections
        if (!begun || source.terrain == null || (sections !is ChunkSectionsToRender.DrawIndirect &&
                !(SodiumSupport.enabled && SodiumTerrain.accepts(sections)))) return false
        chunks = sections
        resources.waterMask = mask
        return true
    }

    /** Accept a new frame of recorded draws. They must stay valid until [opaque] returns. */
    fun record(frame: FrameDraws) { draws = frame }

    /** Start the next frame without history. */
    fun forget() {
        dynamic?.reset()
        state.forget()
        post.forget()
        comparison.forget()
    }

    private fun resize(w: Int, h: Int) {
        if (w == targets.width && h == targets.height) return
        post.release()
        comparison.release()
        occlusion?.resize(w, h)
        motion?.resize(w, h)
        targets.resize(w, h)
        // The next capture resets camera history and clears both sides of every buffer.
        state.forget()
    }

    private fun run(stages: List<Stage>, main: RenderTarget) {
        for (stage in stages) canvas.timed(source.label(stage)) {
            targets.mipmaps(stage)
            val kernel = programs.kernel(stage)
            if (kernel != null) {
                resources.run(kernel, stage)
                return@timed
            }
            val images = if (stage.plan.targets.isEmpty()) listOf(main.colorTextureView!!)
                else stage.plan.targets.map { targets.back(it).levels[0] }
            canvas.fullscreen(stage.plan.name, programs[stage], programs.layout(stage), images) { resources.bind(it, stage) }
            resources.sync(stage)
            stage.plan.flips.forEach(targets::flip)
        }
    }

    /** Camera state and shadow map, before the game draws the world. */
    fun begin(main: RenderTarget, strength: Float) = phases[0].measure {
        if (Client.timing) canvas.skip()
        chunks = null
        world.sodiumSections = 0
        resources.writeTags()
        resize(main.width, main.height)
        jumped = state.capture(main.width, main.height, strength)
        if (motion?.image != null) motion.capture(jumped)
        resources.writeUniforms(state.pack(plan.id))
        if (jumped) resources.clearStorage()
        canvas.timed("lv/clear") {
            targets.clear(all = jumped)
            resources.clearImages(all = jumped)
        }
        resources.phase = 0
        if (jumped) {
            shadow?.forget()
            run(setupPasses, main)
        }
        shadow?.draw(draws)
        run(shadowPasses, main)
        begun = true
    }

    /** Objects must wait until the game's own terrain is alone in the depth image. */
    val splitsTerrain get() = motion?.image != null && begun && chunks == null

    fun terrainDrawn(main: RenderTarget) { motion?.terrainDrawn(main) }

    fun showMotion(main: RenderTarget) { motion?.show(main) }

    /** What rays can hit besides terrain, seen objects first. Decals and shimmer lie on a surface that is already there. */
    private fun solids() = (draws.solid + draws.before + draws.after + draws.unseen).filter {
        it.use in SOLID && it.pipeline.depthStencilState?.writeDepth == true }

    private fun rayInputs(front: Int): RayInputs {
        fun color(index: Int) = targets.front(index).levels[0]
        return RayInputs(targets.depth(0), targets.depth(front), resources.atlas(), color(2), color(3), color(0), color(4), color(1), color(9),
            resources.noise.view)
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
            val exchanged = replaced || opaquePasses.isNotEmpty()
            if (exchanged) canvas.timed("lv/load") { targets.load(main) }
            visible?.let {
                motion?.beforeTerrain(main)
                world.terrain(source.terrain!!, main, it, Casters.opaque)
                motion?.terrainDrawn(main)
            }
            val objects = if (visible != null) draws else FrameDraws()
            world.objects(objects.solid, main)
            targets.copyDepth(main, 2, "lv/world depth", state.depth)
            val (blended, held) = objects.hand.partition { it.use == Use.HAND_BLENDED }
            world.objects(held, main)
            // After terrain, so hidden parts of an expensive sky are never shaded.
            background?.let { world.sky(it, main) }
            targets.copyDepth(main, 0, "lv/opaque depth", state.depth)
            run(skyPasses, main)
            rays?.let {
                canvas.timed("lv/rays") {
                    it.trace(state, solids(), jumped, rayInputs(0), targets.front(7).levels[0], targets.front(6).levels[0],
                        targets.width, targets.height)
                }
            }
            run(lightPasses, main)
            motion?.opaqueDrawn(main)
            world.objects(objects.before, main)
            if (visible != null && source.water != null) world.terrain(source.water, main, visible, Casters.translucent)
            world.objects(objects.after + objects.weather, main)
            world.objects(blended, main)
            if (exchanged) canvas.timed("lv/store") { targets.store(main) }
            occlusion?.draw(main)
            if (replaced) canvas.timed("lv/snapshot") { targets.capture(main) }
        }
        draws = FrameDraws()
        inFrame = true
    }

    /** Composite and final passes over the finished world, before the hand and HUD. */
    fun finish(main: RenderTarget) {
        if (!inFrame) return
        inFrame = false
        motion?.draw(main, chunks != null)
        chunks = null
        if (latePasses.isEmpty()) return
        phases[2].measure {
            resources.phase = 1
            targets.copyDepth(main, 1, "lv/final depth", state.depth)
            if (replaced) canvas.timed("lv/merge") { targets.merge(main) } else canvas.timed("lv/reload") { targets.load(main) }
            rays?.let { canvas.timed("lv/reflections") { it.reflect(rayInputs(1), targets.front(8).levels[0]) } }
            run(latePasses, main)
            val last = latePasses.last().plan
            if (last.dispatch != null || last.targets.isNotEmpty()) canvas.timed("lv/output") { targets.store(main) }
        }
    }

    fun resolveWorld(input: RenderTarget, output: RenderTarget) {
        try { phases[3].measure { post.resolve(input, output) } } finally { dynamic?.end() }
    }

    /** The world bypasses all post-processing passes for this frame. */
    fun skipPost() {
        dynamic?.reset()
        phases[3].ms = 0f
        post.skip()
    }

    fun compare(main: RenderTarget, vanilla: Boolean) = comparison.draw(main, vanilla)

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
        targets.release()
        post.release()
        comparison.release()
        occlusion?.release()
        motion?.close()
        phases.forEach { it.close() }
        canvas.closeTimers()
        owned.asReversed().forEach { it.close() }
    }
}
