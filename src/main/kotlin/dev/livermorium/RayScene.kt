package dev.livermorium

import com.google.common.collect.MapMaker
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import dev.livermorium.mixin.DeviceAccess
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.chunk.SectionMesh
import org.lwjgl.util.shaderc.Shaderc.shaderc_compute_shader
import org.lwjgl.vulkan.VK

/** SPIR-V of the ray programs, compiled off the render thread with the rest of the effect. */
internal class RayShaders {
    private fun source(file: String) = checkNotNull(javaClass.getResourceAsStream("rt/$file"))
        .bufferedReader().use { it.readText() }

    private fun compile(name: String) = compileShader(name, shaderc_compute_shader,
        source(name).replace("//FRAME", source("frame.glsl")))

    val decode = compile("decode.comp")
    val trace = compile("trace.comp")
    val filter = compile("filter.comp")
}

/**
 * World terrain for hardware ray queries. Rust owns the acceleration structures and records them into the game's
 * command buffer. Render thread, outside render passes. The game's buffers are borrowed for the current frame.
 */
internal class RayScene(private val device: GpuDevice, shaders: RayShaders) : AutoCloseable {
    private val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
    private val encoder = backend.createCommandEncoder()
    /** A section gets a new mesh object whenever it is rebuilt, so identity tells whether its structure is current. */
    private val ids = MapMaker().weakKeys().makeMap<SectionMesh, Long>()
    private var next = 0L
    private var rows = LongArray(4096 * ROW)
    private val out = LongArray(3)
    private var images: List<PackImage>? = null
    private var width = 0
    private var height = 0
    private var fresh = true
    var sections = 0
        private set
    var bytes = 0L
        private set
    private val id: Long

    init {
        val vk = backend.vkDevice()
        val physical = vk.physicalDevice
        val answer = Native.sceneOpen(longArrayOf(VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            physical.instance.address(), physical.address(), vk.address()), shaders.decode, shaders.trace, shaders.filter)
        id = checkNotNull(answer.toLongOrNull()) { answer }
    }

    private fun collect(block: IntArray): Int {
        val renderer = Minecraft.getInstance().levelRenderer
        val area = renderer.viewArea() ?: return 0
        val dispatcher = renderer.sectionRenderDispatcher() ?: return 0
        var count = 0
        dispatcher.lock()
        try {
            for (section in area.sections) {
                val mesh = section.getSectionMesh()
                for ((index, layer) in Casters.opaque.withIndex()) {
                    val draw = mesh.getSectionDraw(layer) ?: continue
                    if (draw.indexCount() == 0 || draw.hasCustomIndexBuffer()) continue
                    val slice = dispatcher.getRenderSectionSlice(mesh, layer) ?: continue
                    if (count == MAX_ROWS) return count
                    if ((count + 1) * ROW > rows.size) rows = rows.copyOf(rows.size * 2)
                    val start = slice.vertexBufferOffset()
                    val faces = draw.indexCount() / 6
                    val origin = section.renderOrigin
                    val at = count++ * ROW
                    rows[at] = ids.computeIfAbsent(mesh) { next++ } * 2 + index
                    rows[at + 1] = (slice.vertexBuffer() as VulkanGpuBuffer).vkBuffer()
                    rows[at + 2] = start / 16
                    rows[at + 3] = (start + faces * layer.vertexBufferFaceSize().toLong()) / 16
                    rows[at + 4] = faces * 2L + index
                    rows[at + 5] = (origin.x - block[0]).toLong()
                    rows[at + 6] = (origin.y - block[1]).toLong()
                    rows[at + 7] = (origin.z - block[2]).toLong()
                }
            }
        } finally { dispatcher.unlock() }
        return count
    }

    private fun resize(w: Int, h: Int) {
        if (w == width && h == height) return
        images?.forEach { it.close() }
        images = null
        images = List(2) { PackImage(device, "lv-rays$it", GpuFormat.RGBA16_FLOAT, w, h, 0, storage = true, clamp = true, blur = false) }
        width = w
        height = h
        fresh = true
    }

    /** Fill [result] with light and openness for the opaque image behind [depth]. */
    fun trace(state: FrameState, jump: Boolean, depth: GpuTextureView, atlas: GpuTextureView, nearest: GpuSampler,
            result: GpuTextureView, w: Int, h: Int) {
        resize(w, h)
        val count = collect(state.block)
        val (current, history) = images!!
        fun view(v: GpuTextureView) = (v as VulkanGpuTextureView).vkImageView()
        val error = Native.sceneRecord(id, rows, count, state.rays(jump || fresh), longArrayOf(
            Volumes.commands(device).address(), view(depth), view(atlas), (nearest as VulkanGpuSampler).vkSampler(),
            view(current.view), view(history.view), view(result), w.toLong(), h.toLong()), out)
        // Even a failed recording can reference objects of its slot.
        val slot = out[0].toInt()
        if (slot >= 0) encoder.queueForDestroy { Native.sceneRetire(id, slot) }
        check(error.isEmpty()) { error }
        sections = out[1].toInt()
        bytes = out[2]
        fresh = false
        images = listOf(history, current)
    }

    override fun close() {
        images?.forEach { it.close() }
        images = null
        encoder.queueForDestroy { Native.sceneClose(id) }
    }

    companion object {
        // Match scene.rs.
        private const val ROW = 8
        private const val MAX_ROWS = 65536

        fun supported(device: GpuDevice): Boolean {
            val backend = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice ?: return false
            return !SodiumSupport.enabled && Casters.available && RaySupport.check(backend) == RaySupport.State.ENABLED
        }
    }
}
