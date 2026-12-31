package dev.livermorium

import com.google.common.collect.MapMaker
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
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

    private fun compile(name: String): ByteArray {
        val lines = source(name).replace("//SCENE", "//FRAME\n" + source("scene.glsl"))
            .replace("//FRAME", source("frame.glsl").replace("//SKY", source("sky.glsl"))).lines()
        // Extensions have to come first.
        val (extensions, rest) = lines.drop(1).partition { it.startsWith("#extension") }
        return compileShader(name, shaderc_compute_shader, (lines.take(1) + extensions + rest).joinToString("\n"))
    }

    val decode = compile("decode.comp")
    val objects = compile("object.comp")
    /** In the order of the constants in [RayScene]. */
    val screens = listOf("light.comp", "blur.comp", "join.comp", "reflect.comp").map(::compile).toTypedArray()
}

/** What a ray program reads besides the scene, by the binding order of rt/frame.glsl. */
internal class RayInputs(val depth: GpuTextureView, val front: GpuTextureView, val atlas: GpuTextureView, val shapes: GpuTextureView,
    val materials: GpuTextureView, val colors: GpuTextureView, val glass: GpuTextureView, val surface: GpuTextureView,
    val sky: GpuTextureView, val noise: GpuTextureView)

/**
 * World terrain and objects for hardware ray queries. Rust owns the acceleration structures and records them into the game's
 * command buffer. Render thread, outside render passes. The game's buffers are borrowed for the current frame.
 */
internal class RayScene(private val device: GpuDevice, shaders: RayShaders, table: IntArray, samplers: List<GpuSampler>) : AutoCloseable {
    private val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
    private val encoder = backend.createCommandEncoder()
    /** For nearest, smooth and repeating reads. */
    private val samplers = samplers.map { (it as VulkanGpuSampler).vkSampler() }
    private val lights = RayLights(table)
    /** A section gets a new mesh object whenever it is rebuilt, so identity tells whether its structure is current. */
    private val ids = MapMaker().weakKeys().makeMap<SectionMesh, Long>()
    private var next = 0L
    private var rows = LongArray(4096 * ROW)
    private val out = LongArray(4)
    /** Tags of the own player, then batches of quads, then texture views. */
    private val objects = LongArray(OWN + MAX_OBJECTS * OBJECT + SKINS)
    /** Light and its companion of this frame, then of the last one, then two for filtering. */
    private var images = emptyList<PackImage>()
    private var width = 0
    private var height = 0
    private var fresh = true
    /** The recorded frame whose objects are still in use by this submission, or -1. */
    private var slot = -1
    var sections = 0
        private set
    var bytes = 0L
        private set
    val lamps get() = lights.count
    /** Quads of mobs, players and block entities in the last frame. */
    var faces = 0
        private set
    private val id: Long

    init {
        val vk = backend.vkDevice()
        val physical = vk.physicalDevice
        val answer = Native.sceneOpen(longArrayOf(VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            physical.instance.address(), physical.address(), vk.address()), table, shaders.decode, shaders.objects, shaders.screens)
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

    /** Write [draws] into [objects]. Returns the number of batches and of textures. */
    private fun collect(draws: List<FeatureDraw>, atlas: GpuTextureView): Pair<Int, Int> {
        Features.own.copyInto(objects)
        val skins = LinkedHashMap<Long, Int>()
        val blocks = view(atlas)
        var count = 0
        for (draw in draws) {
            if (count == MAX_OBJECTS) break
            val vertices = draw.vertices ?: continue
            val format = draw.pipeline.getVertexFormatBinding(0) ?: continue
            val buffer = vertices.buffer() as? VulkanGpuBuffer ?: continue
            if (buffer.usage() and GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER == 0 || format.getElement("Position")?.offset() != 0) continue
            val image = view((draw.texture ?: continue).first)
            val skin = if (image == blocks) 0 else skins[image] ?: if (skins.size == SKINS) continue else
                (skins.size + 1).also { skins[image] = it }
            val flags = draw.pipeline.shaderDefines.flags
            fun place(name: String, used: Boolean = true) = format.getElement(name)?.takeIf { used }?.let { it.offset() / 4 } ?: 63
            // Sorting only changes the order of whole quads. The shared indices follow the vertices.
            val first = draw.base + if (draw.indices == null) draw.first / 6 * 4 else 0
            val at = OWN + count++ * OBJECT
            objects[at] = buffer.vkBuffer()
            objects[at + 1] = (vertices.offset() + first.toLong() * format.vertexSize) / 4
            objects[at + 2] = format.vertexSize / 4L
            objects[at + 3] = draw.count / 6L
            objects[at + 4] = listOf(place("UV0"), place("Color"), place("UV1", "NO_OVERLAY" !in flags),
                place("UV2", "EMISSIVE" !in flags), place("Normal")).foldRight(0L) { part, all -> all shl 6 or part.toLong() }
            objects[at + 5] = skin.toLong()
        }
        skins.keys.forEachIndexed { i, image -> objects[OWN + count * OBJECT + i] = image }
        return count to skins.size
    }

    private fun resize(w: Int, h: Int) {
        if (w == width && h == height) return
        val old = images
        images = emptyList()
        old.forEach { it.close() }
        images = List(6) { PackImage(device, "lv-rays$it", GpuFormat.RGBA16_FLOAT, w, h, 0, storage = true, clamp = true, blur = false) }
        width = w
        height = h
        fresh = true
    }

    private fun view(v: GpuTextureView) = (v as VulkanGpuTextureView).vkImageView()

    private class Pass(val program: Int, val constant: Int, val a: GpuTextureView, val b: GpuTextureView, val outA: GpuTextureView, val outB: GpuTextureView)

    private fun run(inputs: RayInputs, passes: List<Pass>) {
        val data = ArrayList<Long>(4 + passes.size * 17)
        data += Volumes.commands(device).address()
        data += samplers
        for (pass in passes) {
            data += listOf(pass.program.toLong(), pass.constant.toLong(), width.toLong(), height.toLong())
            inputs.run { listOf(depth, front, atlas, shapes, materials, colors, glass, pass.a, pass.b, sky, noise, pass.outA, pass.outB) }
                .mapTo(data, ::view)
        }
        val error = Native.sceneScreen(id, slot, data.toLongArray())
        check(error.isEmpty()) { error }
    }

    /** Fill [light] with arriving light and visible sun, and [air] with the sunlit share of the view, for the opaque image. */
    fun trace(state: FrameState, draws: List<FeatureDraw>, jump: Boolean, inputs: RayInputs, light: GpuTextureView, air: GpuTextureView, w: Int, h: Int) {
        retire()
        resize(w, h)
        val count = collect(state.block)
        lights.update(state.block)
        val (batches, skins) = collect(draws, inputs.atlas)
        val error = Native.sceneRecord(id, rows, count, state.rays(jump || fresh, lights.count > 0), lights.data, lights.count,
            objects, batches, skins, Volumes.commands(device).address(), out)
        // Even a failed recording can reference objects of its slot.
        slot = out[0].toInt()
        check(error.isEmpty()) { error }
        sections = out[1].toInt()
        bytes = out[2]
        faces = out[3].toInt()
        val (now, info, past, pastInfo) = images.map { it.view }
        val (first, second) = images.drop(4).map { it.view }
        run(inputs, listOf(Pass(LIGHT, 0, past, pastInfo, now, info), Pass(BLUR, 1, now, info, first, second),
            Pass(BLUR, 2, first, info, second, first), Pass(BLUR, 4, second, info, first, second),
            Pass(BLUR, 8, first, info, second, first), Pass(JOIN, 0, second, info, light, air)))
        fresh = false
        images = images.run { listOf(this[2], this[3], this[0], this[1], this[4], this[5]) }
    }

    /** Fill [target] with what water, glass, metal and wet ground reflect. Follows [trace] in the same frame. */
    fun reflect(inputs: RayInputs, target: GpuTextureView) {
        if (slot >= 0) run(inputs, listOf(Pass(REFLECT, 0, inputs.surface, inputs.surface, target, images[4].view)))
        retire()
    }

    /** The structures stay until everything recorded so far has left the GPU. */
    private fun retire() {
        val used = slot
        slot = -1
        if (used >= 0) encoder.queueForDestroy { Native.sceneRetire(id, used) }
    }

    override fun close() {
        retire()
        images.forEach { it.close() }
        images = emptyList()
        encoder.queueForDestroy { Native.sceneClose(id) }
    }

    companion object {
        // Match scene/mod.rs.
        private const val ROW = 8
        private const val OWN = 4
        private const val OBJECT = 6
        private const val MAX_OBJECTS = 1024
        private const val SKINS = 64
        private const val MAX_ROWS = 65536
        private const val LIGHT = 0
        private const val BLUR = 1
        private const val JOIN = 2
        private const val REFLECT = 3

        fun supported(device: GpuDevice): Boolean {
            val backend = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice ?: return false
            return !SodiumSupport.enabled && Casters.available && RaySupport.check(backend) == RaySupport.State.ENABLED
        }
    }
}
