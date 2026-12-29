package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import com.mojang.renderpearl.api.textures.GpuTextureView
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.SkyRenderer
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.state.level.SkyRenderState
import org.joml.Matrix4f
import org.joml.Vector4f
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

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
    private val running get() = ready && !paused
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
    val casters get() = chain?.casters ?: 0

    /** Projection of the level being drawn, including view bobbing and nausea. */
    internal var levelProjection: Matrix4f? = null

    /** True when the opaque and translucent halves of the world must be drawn in separate passes. */
    val splitsWorld get() = running

    fun choose(name: String) {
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
        paused = !paused
        // Buffers hold the last frame before the pause.
        if (!paused) chain?.forget()
    }

    fun reload() = dirty.set(true)

    fun close() {
        watch = null
        release()
    }

    private fun release() {
        // An unfinished plan still owns a native layout.
        pending?.thenAccept { it.first.close() }
        pending = null
        chain?.close()
        chain = null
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
                val request = Preferences.request(selected, dimension)
                val file = if (selected.startsWith("zip:")) PackWatch(Path.of(selected.drop(4))) else null
                watch = file
                pending = CompletableFuture.supplyAsync {
                    file?.start()
                    val plan = prepare(request)
                    try {
                        plan.blockIds
                        plan.itemIds
                        plan to Utilities()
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
                chain = Chain(device, color.format, plan, utilities)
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
                "pack terrain with this terrain renderer".takeIf { plan.terrain != null && !Casters.available })
            status = "Active: " + (if (plan.names.size <= 4) plan.names.joinToString(" > ") else "${plan.names.size} passes") +
                (if (shadows) "" else " | no shadows") + if (plan.notes.isEmpty()) "" else " | partial support"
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
        try { chain!!.begin(main, strength) } catch (e: Exception) { fail(e) }
    }

    /** Offered each terrain draw of the main world. True when a pack program will draw it instead. */
    fun takes(chunks: ChunkSectionsToRender, layers: Array<ChunkSectionLayer>, waterMask: GpuTextureView?) =
        running && chain!!.takes(chunks, layers, waterMask)

    fun opaque(main: RenderTarget) {
        if (!running) return
        try { chain!!.opaque(main, strength) } catch (e: Exception) { fail(e) }
    }

    fun finish(main: RenderTarget) {
        if (!running) return
        try { chain!!.finish(main) } catch (e: Exception) { fail(e) }
    }
}
