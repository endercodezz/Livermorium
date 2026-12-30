package dev.livermorium

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.*
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import dev.livermorium.mixin.ComputeAccess
import dev.livermorium.mixin.DeviceAccess
import dev.livermorium.mixin.RayDeviceAccess
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.EXTPipelineRobustness.*
import org.lwjgl.vulkan.VK10.*
import kotlin.math.ceil

internal object Compute {
    /**
     * Pack indices can point anywhere, so the driver has to keep them inside the bound buffer.
     * Requested per pipeline, because the device-wide feature would slow the game's own shaders.
     */
    @JvmField val robustness = FeatureSet("Livermorium bounded storage", setOf("VK_EXT_pipeline_robustness"),
        setOf(VulkanFeature(VulkanPNextStruct(VkPhysicalDevicePipelineRobustnessFeaturesEXT::class.java), "pipelineRobustness")))

    /** Only allocations explicitly marked by the active chain get storage usage. */
    @JvmField val storage = ThreadLocal.withInitial { false }
    fun <T> writable(block: () -> T): T {
        val old = storage.get()
        storage.set(true)
        return try { block() } finally { storage.set(old) }
    }

    /** Fill whole buffers with zeros. Render thread, outside render passes. */
    fun zero(device: GpuDevice, buffers: Collection<GpuBuffer>) {
        val encoder = ((device as DeviceAccess).livermoriumBackend() as VulkanDevice).createCommandEncoder()
        val commands = (encoder as ComputeAccess).livermoriumCommands()
        for (buffer in buffers) vkCmdFillBuffer(commands, (buffer as VulkanGpuBuffer).vkBuffer(), 0, VK_WHOLE_SIZE, 0)
        MemoryStack.stackPush().use { sync(commands, it) }
    }

    /** Dispatches, fills and draws around this call never overlap. */
    fun sync(commands: VkCommandBuffer, stack: MemoryStack) = vkCmdPipelineBarrier(commands,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0,
        VkMemoryBarrier.calloc(1, stack).`sType$Default`().srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
            .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT or VK_ACCESS_MEMORY_WRITE_BIT), null, null)
}

/**
 * One compute program. Render thread, outside render passes. The game owns the device, encoder and command buffer.
 * Descriptors borrow chain resources until the encoder retires the submission.
 */
internal class Kernel(device: GpuDevice, private val stage: Stage) : AutoCloseable {
    private val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
    private val vk = backend.vkDevice()
    private val encoder = backend.createCommandEncoder()
    private val plan = stage.plan
    private val dispatch = checkNotNull(plan.dispatch)
    private val types = buildMap {
        put(0, VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER)
        for (s in plan.samplers) put(s.binding, VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
        for (i in plan.images) put(i.binding, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
        for (i in plan.targets.indices) put(32 + i, VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
        for (b in dispatch.buffers) put(48 + b.slot, VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
    }
    private var setLayout = 0L
    private var layout = 0L
    private var pipeline = 0L

    private fun checkVk(result: Int) = check(result == VK_SUCCESS) { "${plan.name} Vulkan error $result" }

    init {
        try {
            MemoryStack.stackPush().use { stack ->
                val props = VkPhysicalDeviceProperties.malloc(stack)
                vkGetPhysicalDeviceProperties(vk.physicalDevice, props)
                val limits = props.limits()
                require(dispatch.local.indices.all { dispatch.local[it] <= limits.maxComputeWorkGroupSize(it) } &&
                    dispatch.local.reduce(Int::times) <= limits.maxComputeWorkGroupInvocations()) { "${plan.name}: workgroup too large for this GPU" }
                require(stage.shared <= limits.maxComputeSharedMemorySize()) {
                    "${plan.name}: needs ${stage.shared} bytes of shared memory, this GPU has ${limits.maxComputeSharedMemorySize()}" }
                require(plan.targets.size + plan.images.size <= limits.maxPerStageDescriptorStorageImages() &&
                    dispatch.buffers.size <= limits.maxPerStageDescriptorStorageBuffers()) { "${plan.name}: too many images or buffers for this GPU" }
                val bounded = (backend as RayDeviceAccess).livermoriumFeatures().contains(Compute.robustness)
                require(bounded || dispatch.buffers.isEmpty()) { "${plan.name}: storage buffers need VK_EXT_pipeline_robustness" }
                val result = stack.mallocLong(1)
                val bindings = VkDescriptorSetLayoutBinding.calloc(types.size, stack)
                types.entries.forEachIndexed { i, (slot, type) ->
                    bindings[i].binding(slot).descriptorType(type).descriptorCount(1).stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                }
                checkVk(vkCreateDescriptorSetLayout(vk, VkDescriptorSetLayoutCreateInfo.calloc(stack)
                    .`sType$Default`().pBindings(bindings), null, result))
                setLayout = result[0]
                checkVk(vkCreatePipelineLayout(vk, VkPipelineLayoutCreateInfo.calloc(stack)
                    .`sType$Default`().pSetLayouts(stack.longs(setLayout)), null, result))
                layout = result[0]
                val code = MemoryUtil.memAlloc(stage.fragment.size).put(stage.fragment).flip()
                try {
                    checkVk(vkCreateShaderModule(vk, VkShaderModuleCreateInfo.calloc(stack)
                        .`sType$Default`().pCode(code), null, result))
                } finally { MemoryUtil.memFree(code) }
                val module = result[0]
                try {
                    val info = VkComputePipelineCreateInfo.calloc(1, stack)
                    info[0].`sType$Default`().layout(layout).stage(VkPipelineShaderStageCreateInfo.calloc(stack)
                        .`sType$Default`().stage(VK_SHADER_STAGE_COMPUTE_BIT).module(module).pName(stack.UTF8("main")))
                    if (bounded) info[0].pNext(VkPipelineRobustnessCreateInfoEXT.calloc(stack).`sType$Default`()
                        .storageBuffers(VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_ROBUST_BUFFER_ACCESS_EXT)
                        .uniformBuffers(VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_ROBUST_BUFFER_ACCESS_EXT)
                        .vertexInputs(VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_DEVICE_DEFAULT_EXT)
                        .images(VK_PIPELINE_ROBUSTNESS_IMAGE_BEHAVIOR_DEVICE_DEFAULT_EXT))
                    checkVk(vkCreateComputePipelines(vk, 0L, info, null, result))
                    pipeline = result[0]
                } finally { vkDestroyShaderModule(vk, module, null) }
            }
        } catch (error: Throwable) {
            close()
            throw error
        }
    }

    fun run(width: Int, height: Int, uniform: GpuBuffer, size: Long, buffers: Map<Int, GpuBuffer>,
            target: (Int) -> GpuTextureView, store: (String) -> GpuTextureView, sample: (String) -> Pair<GpuTextureView, GpuSampler>) {
        val groups = if (dispatch.groups[0] != 0) dispatch.groups else intArrayOf(
            ceil(width * dispatch.scale[0].toDouble() / dispatch.local[0]).toInt(),
            ceil(height * dispatch.scale[1].toDouble() / dispatch.local[1]).toInt(), 1)
        var work = 1L
        for (i in 0..2) {
            require(groups[i] in 1..65535) { "Compute dispatch too large" }
            work *= groups[i].toLong() * dispatch.local[i]
            require(work <= 64L * 1024 * 1024) { "Compute dispatch too large" }
        }
        MemoryStack.stackPush().use { stack ->
            val result = stack.mallocLong(1)
            val counts = types.values.groupingBy { it }.eachCount()
            val sizes = VkDescriptorPoolSize.calloc(counts.size, stack)
            counts.entries.forEachIndexed { i, (type, count) -> sizes[i].type(type).descriptorCount(count) }
            checkVk(vkCreateDescriptorPool(vk, VkDescriptorPoolCreateInfo.calloc(stack).`sType$Default`()
                .maxSets(1).pPoolSizes(sizes), null, result))
            val pool = result[0]
            encoder.queueForDestroy { vkDestroyDescriptorPool(vk, pool, null) }
            checkVk(vkAllocateDescriptorSets(vk, VkDescriptorSetAllocateInfo.calloc(stack).`sType$Default`()
                .descriptorPool(pool).pSetLayouts(stack.longs(setLayout)), result))
            val set = result[0]
            val writes = VkWriteDescriptorSet.calloc(types.size, stack)
            types.entries.forEachIndexed { i, (slot, type) ->
                val write = writes[i].`sType$Default`().dstSet(set).dstBinding(slot).descriptorType(type).descriptorCount(1)
                if (slot == 0 || slot >= 48) {
                    val buffer = if (slot == 0) uniform else buffers.getValue(slot - 48)
                    write.pBufferInfo(VkDescriptorBufferInfo.calloc(1, stack).buffer((buffer as VulkanGpuBuffer).vkBuffer())
                        .range(if (slot == 0) size else buffer.size()))
                } else {
                    val info = VkDescriptorImageInfo.calloc(1, stack).imageLayout(VK_IMAGE_LAYOUT_GENERAL)
                    val view = if (slot >= 40) store(plan.images.first { it.binding == slot }.name)
                        else if (slot >= 32) target(plan.targets[slot - 32]) else {
                        val (image, sampler) = sample(plan.samplers.first { it.binding == slot }.name)
                        info.sampler((sampler as VulkanGpuSampler).vkSampler())
                        image
                    }
                    write.pImageInfo(info.imageView((view as VulkanGpuTextureView).vkImageView()))
                }
            }
            vkUpdateDescriptorSets(vk, writes, null)
            val cmd = (encoder as ComputeAccess).livermoriumCommands()
            Compute.sync(cmd, stack)
            vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline)
            vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, stack.longs(set), null)
            vkCmdDispatch(cmd, groups[0], groups[1], groups[2])
            Compute.sync(cmd, stack)
        }
    }

    override fun close() {
        encoder.queueForDestroy {
            if (pipeline != 0L) vkDestroyPipeline(vk, pipeline, null)
            if (layout != 0L) vkDestroyPipelineLayout(vk, layout, null)
            if (setLayout != 0L) vkDestroyDescriptorSetLayout(vk, setLayout, null)
        }
    }
}
