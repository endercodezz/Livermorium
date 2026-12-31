package dev.livermorium

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.commands.RenderPassDescriptor
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import org.joml.Matrix4f
import org.joml.Vector4f

/** Images of the shadow map. Empty for packs without one. */
internal class ShadowImages(canvas: Canvas, plan: Plan) {
    val colors = plan.shadow?.let { shadow -> shadow.pass.targets.associateWith {
        canvas.own(Image(canvas.device, "lv-shadow-color$it", GpuFormat.RGBA8_UNORM, shadow.size, shadow.size)) } }.orEmpty()
    val depth = plan.shadow?.let { canvas.own(Image(canvas.device, "lv-shadow-depth", GpuFormat.D32_FLOAT, it.size, it.size)) }
    /** The map before glass and water, which packs compare with the full one to tint light. */
    val solid = plan.shadow?.takeIf { "translucent" in plan.casts }?.let {
        canvas.own(Image(canvas.device, "lv-solid-shadow", GpuFormat.D32_FLOAT, it.size, it.size)) }
}

/** Draws terrain and objects as the light sees them. */
internal class ShadowMap(private val canvas: Canvas, private val source: Prepared, private val stage: Stage, private val images: ShadowImages,
    private val programs: Programs, private val resources: Resources, private val world: WorldDraws, private val state: FrameState) {
    private val plan = source.plan
    private val shadow = plan.shadow!!
    // The Performance preset keeps a copy of distant opaque terrain only. Near sections,
    // moving objects and translucent casters still draw against it every frame.
    // A program that also writes images has to see every section each time.
    private val distantMaps = if (shadow.size == 1024 && shadow.pass.images.isEmpty() && shadow.distance == 80f &&
        Preferences.read("@quality", "custom") == "performance" && !SodiumSupport.enabled)
        (images.colors.values + images.depth!!).map { image ->
            image to canvas.own(Image(canvas.device, "lv-distant", image.texture.format, image.width, image.height))
        } else emptyList()
    private var distantAge = 0
    private var distantCount = 0
    private val distantOrigin = IntArray(3)
    private val distantView = Matrix4f()
    /** Sections drawn into the most recent map. */
    var casters = 0
        private set

    fun forget() { distantAge = 0 }

    private fun collect(layers: List<ChunkSectionLayer>, distant: Boolean? = null) = if (!Casters.available) null else
        Casters.collect(layers, state.shadowView, shadow.distance, state.block, state.offset, distant)

    private inline fun pass(clear: Boolean, body: (RenderPass) -> Unit) {
        val descriptor = RenderPassDescriptor.builder({ "Livermorium shadow" }, programs.layout(stage))
        for (target in stage.plan.targets) images.colors.getValue(target).view.let {
            if (clear) descriptor.withAttachment(it, Vector4f(1f)) else descriptor.withAttachment(it)
        }
        images.depth!!.view.let { if (clear) descriptor.withAttachment(it, 1f) else descriptor.withAttachment(it) }
        canvas.device.createCommandEncoder().createRenderPass(descriptor.build()).use(body)
    }

    private fun drawDistant() {
        val refresh = distantAge !in 1..3 || !state.block.contentEquals(distantOrigin) || !state.shadowView.equals(distantView, 0.0002f)
        if (refresh) {
            val far = collect(Casters.opaque, true)
            distantCount = far?.count ?: 0
            pass(true) {
                if (far != null) {
                    world.terrain(it, stage)
                    far.draw(it)
                }
            }
            state.block.copyInto(distantOrigin)
            distantView.set(state.shadowView)
            distantAge = 0
        }
        for ((live, saved) in distantMaps) {
            if (refresh) canvas.copy(live.texture, saved.texture, live.width, live.height)
            else canvas.copy(saved.texture, live.texture, live.width, live.height)
        }
        distantAge++
    }

    fun draw(draws: FrameDraws) = canvas.timed(source.label(stage)) {
        val cached = distantMaps.isNotEmpty() && Casters.available
        if (cached) drawDistant()
        val opaque = collect(Casters.opaque, if (cached) false else null)
        val clear = if (images.solid == null) null else collect(Casters.translucent)
        casters = (opaque?.count ?: 0) + if (cached) distantCount else 0
        // Glass on an entity counts as solid. Packs only tint light that passes through blocks.
        val objects = if (casters == 0) emptyList() else draws.unseen + (draws.solid + draws.before + draws.after).filter {
            "entity" in plan.casts || it.use == Use.BLOCK || it.use == Use.BLOCK_BLENDED }
        val batches = objects.mapNotNull { draw -> programs.caster(draw.use, draw.pipeline)?.let { Batch(it, draw, false) } }
        world.prepare(batches)
        pass(!cached) {
            if (opaque != null) {
                world.terrain(it, stage)
                opaque.draw(it)
            }
            world.features(it, batches)
        }
        images.solid?.let { solid ->
            canvas.copy(images.depth!!.texture, solid.texture, solid.width, solid.height)
            if (clear != null) pass(false) {
                world.terrain(it, stage, STAGE_TRANSLUCENT)
                clear.draw(it)
            }
        }
        resources.sync(stage)
    }
}
