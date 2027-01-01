package dev.livermorium

import dev.livermorium.Headless.Companion.headless
import org.junit.Test
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.system.MemoryUtil.memByteBuffer
import org.lwjgl.util.shaderc.Shaderc.shaderc_compute_shader
import org.lwjgl.vulkan.VK12.*
import org.lwjgl.vulkan.VkBufferCreateInfo
import org.lwjgl.vulkan.VkBufferImageCopy
import org.lwjgl.vulkan.VkCommandBuffer
import org.lwjgl.vulkan.VkCommandBufferAllocateInfo
import org.lwjgl.vulkan.VkCommandBufferBeginInfo
import org.lwjgl.vulkan.VkCommandPoolCreateInfo
import org.lwjgl.vulkan.VkFenceCreateInfo
import org.lwjgl.vulkan.VkImageCreateInfo
import org.lwjgl.vulkan.VkImageMemoryBarrier
import org.lwjgl.vulkan.VkImageViewCreateInfo
import org.lwjgl.vulkan.VkMemoryAllocateInfo
import org.lwjgl.vulkan.VkMemoryBarrier
import org.lwjgl.vulkan.VkMemoryRequirements
import org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties
import org.lwjgl.vulkan.VkSamplerCreateInfo
import org.lwjgl.vulkan.VkSubmitInfo
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.random.Random

/**
 * Edits terrain sections faster than the GPU finishes frames and traces every section in every frame.
 * Each rebuilt section carries its own tag and shape, so anything left of an older one shows up.
 */
class RaySectionTest {
    /** One build of a section. [heights] has a level for each quarter, or zero where the quarter is open. */
    private class Section(val version: Int, val heights: IntArray, val faces: Int, val cutout: Boolean, val slab: Int) {
        val id get() = version * 2L + if (cutout) 1 else 0
    }

    private class Shot(val cells: List<Section?>, val camera: IntArray)

    @Test
    fun oldGeometryDisappears() = withScene { run() }

    @Test
    fun editsUnderMemoryPressure() {
        org.junit.Assume.assumeTrue("Requires room for the full terrain pool", java.lang.Boolean.getBoolean("livermorium.rayPressure"))
        withScene(HEAVY, SIDE * SIDE + IN_FLIGHT) { pressure() }
    }

    private fun withScene(maxFaces: Int = MAX_FACES, slabs: Int = SLABS, test: Rig.() -> Unit) = headless { gpu ->
        val shaders = RayShaders()
        val scene = Native.sceneOpen(gpu.handles, IntArray(0), shaders.decode, shaders.objects,
            arrayOf(compileShader("sections", shaderc_compute_shader, PROGRAM)))
        Rig(gpu, checkNotNull(scene.toLongOrNull()) { scene }, (maxFaces * 2 + 40) * 16, slabs).use(test)
    }

    private class Rig(private val gpu: Headless, private val scene: Long, private val slabBytes: Int, private val slabs: Int) : AutoCloseable {
        private val device = gpu.device
        private val random = Random(7)
        private val cleanup = ArrayDeque<() -> Unit>()
        private val pool: Long
        private val sampler: Long
        private val terrain: List<Pair<Long, ByteBuffer>>
        private val frames: List<Frame>
        private val free = ArrayDeque((0 until slabs).toList())
        private val cells = arrayOfNulls<Section>(SIDE * SIDE)
        /** Versions the last finished frame could see. */
        private var seen = emptySet<Int>()
        private val pending = ArrayDeque<Frame>()
        private val out = LongArray(4)
        private var versions = 0
        private var frame = 0
        private var hits = 0
        private var misses = 0
        private var delayed = 0
        private var peak = 0L

        private inner class Frame(val commands: VkCommandBuffer, val fence: Long, val image: Long, val view: Long, val pixels: Pair<Long, ByteBuffer>) {
            var slot = -1
            var sections = 0
            var poolFull = false
            lateinit var shot: Shot
            /** Terrain no later frame reads. */
            val dropped = ArrayList<Int>()
        }

        init {
            stackPush().use { stack ->
                val at = stack.mallocLong(1)
                ok(vkCreateCommandPool(device, VkCommandPoolCreateInfo.calloc(stack).`sType$Default`()
                    .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT).queueFamilyIndex(gpu.family), null, at))
                pool = at[0]
                cleanup.addFirst { vkDestroyCommandPool(device, pool, null) }
                ok(vkCreateSampler(device, VkSamplerCreateInfo.calloc(stack).`sType$Default`(), null, at))
                sampler = at[0]
                cleanup.addFirst { vkDestroySampler(device, sampler, null) }
            }
            terrain = List(BUFFERS) { buffer(slabs / BUFFERS * slabBytes, VK_BUFFER_USAGE_UNIFORM_TEXEL_BUFFER_BIT) }
            frames = List(IN_FLIGHT) { frame() }
        }

        private fun ok(result: Int) = check(result == VK_SUCCESS) { "Vulkan error $result" }

        private fun memory(needs: VkMemoryRequirements, flags: Int): Long = stackPush().use { stack ->
            val types = VkPhysicalDeviceMemoryProperties.calloc(stack)
            vkGetPhysicalDeviceMemoryProperties(device.physicalDevice, types)
            val type = (0 until types.memoryTypeCount()).first {
                needs.memoryTypeBits() shr it and 1 != 0 && types.memoryTypes(it).propertyFlags() and flags == flags
            }
            val at = stack.mallocLong(1)
            ok(vkAllocateMemory(device, VkMemoryAllocateInfo.calloc(stack).`sType$Default`().allocationSize(needs.size()).memoryTypeIndex(type), null, at))
            at[0].also { memory -> cleanup.addFirst { vkFreeMemory(device, memory, null) } }
        }

        /** A mapped buffer. It is destroyed before its memory. */
        private fun buffer(size: Int, usage: Int): Pair<Long, ByteBuffer> = stackPush().use { stack ->
            val at = stack.mallocLong(1)
            ok(vkCreateBuffer(device, VkBufferCreateInfo.calloc(stack).`sType$Default`().size(size.toLong()).usage(usage), null, at))
            val buffer = at[0]
            val needs = VkMemoryRequirements.calloc(stack)
            vkGetBufferMemoryRequirements(device, buffer, needs)
            val memory = memory(needs, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT or VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)
            cleanup.addFirst { vkDestroyBuffer(device, buffer, null) }
            ok(vkBindBufferMemory(device, buffer, memory, 0))
            val address = stack.mallocPointer(1)
            ok(vkMapMemory(device, memory, 0, VK_WHOLE_SIZE, 0, address))
            buffer to memByteBuffer(address[0], size).order(ByteOrder.nativeOrder())
        }

        private fun frame(): Frame = stackPush().use { stack ->
            val commands = stack.mallocPointer(1)
            ok(vkAllocateCommandBuffers(device, VkCommandBufferAllocateInfo.calloc(stack).`sType$Default`().commandPool(pool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY).commandBufferCount(1), commands))
            val at = stack.mallocLong(1)
            ok(vkCreateFence(device, VkFenceCreateInfo.calloc(stack).`sType$Default`(), null, at))
            val fence = at[0]
            cleanup.addFirst { vkDestroyFence(device, fence, null) }
            val info = VkImageCreateInfo.calloc(stack).`sType$Default`().imageType(VK_IMAGE_TYPE_2D).format(VK_FORMAT_R32G32B32A32_UINT)
                .mipLevels(1).arrayLayers(1).samples(VK_SAMPLE_COUNT_1_BIT).tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_STORAGE_BIT or VK_IMAGE_USAGE_SAMPLED_BIT or VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
            info.extent().set(WIDTH, WIDTH, 1)
            ok(vkCreateImage(device, info, null, at))
            val image = at[0]
            val needs = VkMemoryRequirements.calloc(stack)
            vkGetImageMemoryRequirements(device, image, needs)
            val memory = memory(needs, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
            cleanup.addFirst { vkDestroyImage(device, image, null) }
            ok(vkBindImageMemory(device, image, memory, 0))
            val look = VkImageViewCreateInfo.calloc(stack).`sType$Default`().image(image).viewType(VK_IMAGE_VIEW_TYPE_2D).format(VK_FORMAT_R32G32B32A32_UINT)
            look.subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1)
            ok(vkCreateImageView(device, look, null, at))
            val view = at[0]
            cleanup.addFirst { vkDestroyImageView(device, view, null) }
            Frame(VkCommandBuffer(commands[0], device), fence, image, view, buffer(WIDTH * WIDTH * 16, VK_BUFFER_USAGE_TRANSFER_DST_BIT))
        }

        /** Writes a section the way the game packs one: faces of two texels, then the quads they refer to. */
        private fun build(faces: Int, opaque: Boolean = false): Section {
            val heights = IntArray(4) { if (random.nextInt(3) == 0) 0 else random.nextInt(1, 16) }
            if (heights.all { it == 0 }) heights[random.nextInt(4)] = 9
            val section = Section(++versions, heights, faces, !opaque && random.nextInt(4) == 0, checkNotNull(free.removeFirstOrNull()) { "Out of terrain" })
            val data = terrain[section.slab % BUFFERS].second
            val start = section.slab / BUFFERS * slabBytes
            val tops = heights.indices.filter { heights[it] > 0 }
            for (i in 0 until faces) {
                val at = start + i * 32
                // A byte of 7 is the section's corner and 15 more are one block.
                val place = tops.getOrNull(i)?.let { 7 or (7 + 15 * heights[it] shl 8) or (7 shl 16) }
                    ?: (random.nextInt(16) or (random.nextInt(256) shl 8) or (random.nextInt(240) shl 16))
                data.putInt(at, place).putInt(at + 4, section.version shl 8).putInt(at + 8, 0).putInt(at + 12, 0)
                data.putInt(at + 16, 0).putInt(at + 20, tops.getOrElse(i) { 4 }).putInt(at + 24, 0).putInt(at + 28, 0)
            }
            for (quad in 0..4) for (corner in 0..3) {
                val (x, z, size) = if (quad < 4) Triple(quad % 2 * 8f, quad / 2 * 8f, 8f) else Triple(0f, 0f, 0.1f)
                val at = start + faces * 32 + (quad * 8 + corner * 2) * 16
                data.putFloat(at, x + if (corner == 1 || corner == 2) size else 0f).putFloat(at + 4, 0f)
                    .putFloat(at + 8, z + if (corner >= 2) size else 0f).putFloat(at + 12, 0f).putFloat(at + 16, 0f)
            }
            return section
        }

        private fun put(frame: Frame, cell: Int, section: Section?) {
            cells[cell]?.let { frame.dropped += it.slab }
            cells[cell] = section
        }

        /** Records and submits a frame after [edit]. It waits only when all frames are in flight. */
        private fun submit(full: Boolean = false, edit: (Frame) -> Unit = {}) {
            val now = frames[frame % IN_FLIGHT]
            if (pending.size == IN_FLIGHT) finish()
            now.poolFull = full
            edit(now)
            val camera = intArrayOf(random.nextInt(0, SIDE * 16), random.nextInt(0, 16), random.nextInt(0, SIDE * 16))
            val step = floatArrayOf(0.25f, 0.5f, 0.75f)
            val present = cells.indices.filter { cells[it] != null }.shuffled(random)
            val rows = present.flatMap { cell ->
                val s = checkNotNull(cells[cell])
                val start = (s.slab / BUFFERS * slabBytes) / 16L
                listOf(s.id, terrain[s.slab % BUFFERS].first, start, start + s.faces * 2, s.faces * 2L + if (s.cutout) 1 else 0,
                    cell % SIDE * 16L - camera[0], 0L - camera[1], cell / SIDE * 16L - camera[2])
            }.toLongArray()
            val block = FloatArray(123)
            for (i in 0..2) {
                block[i] = camera[i] + step[i]
                block[120 + i] = -step[i]
            }
            now.shot = Shot(cells.toList(), camera)
            stackPush().use { stack ->
                val cmd = now.commands
                ok(vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(stack).`sType$Default`().flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)))
                val error = Native.sceneRecord(scene, rows, present.size, block, FloatArray(0), 0, LongArray(4), 0, 0, cmd.address(), out)
                now.slot = out[0].toInt()
                check(error.isEmpty()) { error }
                now.sections = out[1].toInt()
                peak = maxOf(peak, out[2])
                val image = VkImageMemoryBarrier.calloc(1, stack)
                image[0].`sType$Default`().dstAccessMask(VK_ACCESS_SHADER_WRITE_BIT).oldLayout(VK_IMAGE_LAYOUT_UNDEFINED).newLayout(VK_IMAGE_LAYOUT_GENERAL)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED).image(now.image)
                    .subresourceRange().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT, VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT, 0, null, null, image)
                val views = LongArray(13) { now.view }
                val traced = Native.sceneScreen(scene, now.slot, longArrayOf(cmd.address(), sampler, sampler, sampler, 0, 0, WIDTH.toLong(), WIDTH.toLong()) + views)
                check(traced.isEmpty()) { traced }
                val copy = VkBufferImageCopy.calloc(1, stack)
                copy[0].imageSubresource().set(VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1)
                copy[0].imageExtent().set(WIDTH, WIDTH, 1)
                vkCmdCopyImageToBuffer(cmd, now.image, VK_IMAGE_LAYOUT_GENERAL, now.pixels.first, copy)
                val host = VkMemoryBarrier.calloc(1, stack)
                host[0].`sType$Default`().srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT).dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                vkCmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, host, null, null)
                ok(vkEndCommandBuffer(cmd))
                ok(vkQueueSubmit(gpu.queue, VkSubmitInfo.calloc(stack).`sType$Default`().pCommandBuffers(stack.pointers(cmd)), now.fence))
            }
            pending.addLast(now)
            frame++
        }

        /** Waits for the oldest frame, compares it and only then gives its objects back. */
        private fun finish() {
            val done = pending.removeFirst()
            ok(vkWaitForFences(device, done.fence, true, 10_000_000_000))
            ok(vkResetFences(device, done.fence))
            compare(done)
            Native.sceneRetire(scene, done.slot)
            free.addAll(done.dropped)
            done.dropped.clear()
        }

        private fun compare(done: Frame) {
            val (waiting, built) = done.shot.cells.withIndex().filter { it.value != null }.partition { (cell, section) ->
                // A section waits for its turn as a whole.
                val found = (0..3).count { ray(done, cell, it)[1] != 0 }
                found == 0 && section!!.version !in seen
            }
            for ((cell, section) in done.shot.cells.withIndex()) for (quarter in 0..3) {
                val (tag, hit, distance) = ray(done, cell, quarter)
                val height = if (section == null || waiting.any { it.index == cell }) 0 else section.heights[quarter]
                val where = "frame ${frame - pending.size - 1}, section $cell, quarter $quarter"
                if (height == 0) {
                    check(hit == 0) { "$where: expected nothing, found version $tag" }
                    misses++
                } else {
                    check(hit != 0) { "$where: version ${section!!.version} is missing" }
                    check(tag == section!!.version) { "$where: expected version ${section.version}, found $tag" }
                    val reach = Float.fromBits(distance)
                    check(abs(reach - (TOP - height)) < 0.01f) { "$where: distance $reach instead of ${TOP - height}" }
                    hits++
                }
            }
            check(done.sections == built.size) { "${done.sections} sections in the scene, ${built.size} traced" }
            fun far(cell: Int) = listOf(cell % SIDE * 16 - done.shot.camera[0], -done.shot.camera[1], cell / SIDE * 16 - done.shot.camera[2])
                .sumOf { (it + 8) * (it + 8) }
            val fresh = built.filter { it.value!!.version !in seen }
            val spent = fresh.sumOf { it.value!!.faces }
            check(spent <= BUDGET) { "$spent faces built in one frame" }
            if (waiting.isNotEmpty()) {
                val nearest = waiting.minOf { far(it.index) }
                check(fresh.all { far(it.index) <= nearest }) { "A distant section was built first" }
                if (done.poolFull) check(fresh.isEmpty()) { "A mesh was built before a range became free" }
                else check(waiting.filter { far(it.index) == nearest }.any { spent + it.value!!.faces > BUDGET }) { "Sections wait although the budget has room" }
            }
            delayed += waiting.size
            seen = built.mapTo(HashSet()) { it.value!!.version }
        }

        private fun ray(done: Frame, cell: Int, quarter: Int): List<Int> {
            val x = cell % SIDE * 2 + quarter % 2
            val y = cell / SIDE * 2 + quarter / 2
            return List(3) { done.pixels.second.getInt((y * WIDTH + x) * 16 + it * 4) }
        }

        fun run() {
            // More faces than one frame may build, so that loading takes several frames.
            submit { now -> cells.indices.forEach { put(now, it, build(random.nextInt(800, MAX_FACES))) } }
            repeat(EDITS) { round ->
                submit { now ->
                    // One section changes in every frame and the rest at random. Some change twice before the frame is drawn.
                    put(now, HOT, build(random.nextInt(4, 200)))
                    if (round % 60 == 59) cells.indices.forEach { put(now, it, build(random.nextInt(800, MAX_FACES))) }
                    else repeat(random.nextInt(24)) {
                        val cell = random.nextInt(cells.size)
                        when (random.nextInt(4)) {
                            0 -> put(now, cell, null)
                            1 -> random.nextInt(cells.size).let { other -> cells[cell] = cells[other].also { cells[other] = cells[cell] } }
                            else -> put(now, cell, build(random.nextInt(4, MAX_FACES)))
                        }
                    }
                }
            }
            repeat(6) { submit() }
            while (pending.isNotEmpty()) finish()
            check(seen == cells.mapNotNullTo(HashSet()) { it?.version }) { "Sections are still missing after the edits" }

            emptyScene()
        }

        /** All meshes have the same size. Measure it once because BLAS sizes depend on the driver. */
        fun pressure() {
            submit { now -> cells.indices.forEach { put(now, it, build(HEAVY, opaque = true)) } }
            val bytes = out[2]
            check(out[1] == 1L && bytes in HEAVY * 80L..BLOCK)
            val capacity = ((POOL / BLOCK) * (BLOCK / bytes)).toInt()
            check(capacity in IN_FLIGHT until cells.size)
            val used = capacity * bytes
            fun expect(count: Int) {
                check(out[1] == count.toLong() && out[2] == used) {
                    "Frame $frame expected $count sections and $used bytes, got ${out[1]} and ${out[2]}"
                }
            }
            for (count in 2..capacity) {
                submit()
                check(out[1] == count.toLong() && out[2] == count * bytes)
            }
            repeat(IN_FLIGHT) {
                submit(full = true)
                expect(capacity)
            }
            while (pending.isNotEmpty()) finish()

            repeat(12) {
                // Each edit removes a resident mesh. Its range stays busy until that submission retires.
                val victims = cells.indices.filter { cells[it]!!.version in seen }.shuffled(random).take(IN_FLIGHT)
                for ((i, cell) in victims.withIndex()) {
                    submit(full = true) { now -> put(now, cell, build(HEAVY, opaque = true)) }
                    expect(capacity - i - 1)
                }
                repeat(IN_FLIGHT) { i ->
                    submit()
                    expect(capacity - IN_FLIGHT + i + 1)
                }
                while (pending.isNotEmpty()) finish()
            }

            // Leave exactly enough room for all surviving requests, including previously missing sections.
            val remove = cells.indices.sortedByDescending { cells[it]!!.version in seen }.take(cells.size - capacity)
            submit(full = true) { now -> remove.forEach { put(now, it, null) } }
            val remaining = out[1].toInt()
            check(remaining < capacity)
            expect(remaining)
            while (pending.isNotEmpty()) finish()
            for (count in remaining + 1..capacity) {
                submit()
                check(out[1] == count.toLong() && out[2] == count * bytes)
            }
            while (pending.isNotEmpty()) finish()
            check(seen == cells.mapNotNullTo(HashSet()) { it?.version })
            println("RAY PRESSURE $bytes bytes per mesh, $capacity resident of ${cells.size}")
            emptyScene()
        }

        private fun emptyScene() {
            submit()
            val full = out[2]
            submit { now -> cells.indices.forEach { put(now, it, null) } }
            check(out[1] == 0L && out[2] == full) { "Memory was released while the GPU could still use it" }
            submit()
            check(out[2] == full) { "Memory was released while the GPU could still use it" }
            while (pending.isNotEmpty()) finish()
            submit()
            check(out[1] == 0L && out[2] == 0L) { "${out[2]} bytes left in an empty scene" }
            finish()
            check(free.size == slabs)
            println("RAY SECTIONS ${gpu.name} | $frame frames, $versions input versions, ${hits + misses} rays: $hits hits, $misses misses, " +
                "$delayed waits for the budget, peak $peak bytes")
        }

        override fun close() {
            vkDeviceWaitIdle(device)
            Native.sceneClose(scene)
            cleanup.forEach { it() }
        }
    }

    companion object {
        private const val SIDE = 16
        private const val WIDTH = SIDE * 2
        private const val IN_FLIGHT = 4
        private const val EDITS = 600
        private const val HOT = 119
        private const val MAX_FACES = 1000
        /** Matches FACES_PER_FRAME in scene/mod.rs. */
        private const val BUDGET = 120_000
        private const val BUFFERS = 4
        private const val SLABS = 2048
        private const val HEAVY = 82_000 // One build per frame. Even the vertices alone exceed the pool across 256 sections.
        private const val BLOCK = 64L shl 20
        private const val POOL = 1536L shl 20
        private const val TOP = 64f

        /** One ray straight down into every quarter of every section. */
        private val PROGRAM = """
            #version 460
            #extension GL_EXT_ray_query : require
            #extension GL_EXT_buffer_reference : require
            #extension GL_EXT_buffer_reference_uvec2 : require
            layout(local_size_x = 8, local_size_y = 8) in;
            layout(set = 0, binding = 0) uniform Frame { vec4 camera; };
            layout(set = 0, binding = 1) uniform accelerationStructureEXT scene;
            layout(buffer_reference, std430, buffer_reference_align = 16) readonly buffer Mesh { uvec4 v[]; };
            layout(set = 0, binding = 2, std430) readonly buffer Sections { uvec2 sections[]; };
            layout(set = 0, binding = 15, rgba32ui) uniform writeonly uimage2D target;
            void main() {
                vec3 origin = vec3(gl_GlobalInvocationID.x * 8.0 + 4.0, $TOP, gl_GlobalInvocationID.y * 8.0 + 4.0) - camera.xyz;
                rayQueryEXT ray;
                rayQueryInitializeEXT(ray, scene, gl_RayFlagsNoneEXT, 0xFFu, origin, 0.0, vec3(0.0, -1.0, 0.0), 100.0);
                while (rayQueryProceedEXT(ray)) rayQueryConfirmIntersectionEXT(ray);
                uvec4 found = uvec4(0u);
                if (rayQueryGetIntersectionTypeEXT(ray, true) != gl_RayQueryCommittedIntersectionNoneEXT) {
                    Mesh mesh = Mesh(sections[rayQueryGetIntersectionInstanceCustomIndexEXT(ray, true)]);
                    uint face = uint(rayQueryGetIntersectionPrimitiveIndexEXT(ray, true)) >> 1;
                    found = uvec4(mesh.v[face * 5u + 4u].x, 1u, floatBitsToUint(rayQueryGetIntersectionTEXT(ray, true)), face);
                }
                imageStore(target, ivec2(gl_GlobalInvocationID.xy), found);
            }
        """.trimIndent()
    }
}
