package dev.livermorium

import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.textures.AddressMode
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.backend.vulkan.*
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import dev.livermorium.mixin.ComputeAccess
import dev.livermorium.mixin.DeviceAccess
import dev.livermorium.mixin.RayDeviceAccess
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.VK10.*
import java.util.OptionalDouble

/** What the game's renderer needs to know about 3D and storage images. Its own API has neither. */
internal object Volumes {
    /** Packs may write images from any stage, in any format and without naming it. */
    @JvmField val features = FeatureSet("Livermorium pack images", setOf(), setOf("vertexPipelineStoresAndAtomics",
        "fragmentStoresAndAtomics", "shaderStorageImageExtendedFormats", "shaderStorageImageWriteWithoutFormat")
        .map { VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, it) }.toSet())

    @JvmField val geometry = FeatureSet("Livermorium shadow geometry", setOf(),
        setOf(VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "geometryShader")))

    /** Only set during synchronous compilation of one pack pipeline on the render thread. */
    @JvmField val middle = ThreadLocal<com.mojang.renderpearl.api.pipeline.SpvModule>()
    @JvmField val bounded = ThreadLocal.withInitial { false }
    const val BUFFER = "storage:"

    /** Different blending for the targets of one program. */
    @JvmField val blending = FeatureSet("Livermorium blending", setOf(),
        setOf(VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "independentBlend")))

    /** Depth of the 3D image, view or sampler being created on this thread, or zero. */
    @JvmField val depth = ThreadLocal.withInitial { 0 }
    /** Mipmap bias of samplers created now. The game has no parameter for it. Render thread. */
    @JvmField var lodBias = 0f

    /** Marks a uniform that binds a storage image. */
    const val STORE = "store:"

    // Values of SpvDim and spvc_resource_type.
    const val SPV_2D = 1
    const val SPV_3D = 2
    const val SPVC_STORAGE_IMAGE = 6
    const val SPVC_SAMPLED_IMAGE = 7

    @JvmStatic fun own(info: CompiledRenderPipeline.CreateInfo) = info.name().startsWith("livermorium/")

    @JvmStatic fun descriptor(type: Int, uniform: CompiledRenderPipeline.CreateInfo.Uniform) =
        when {
            type == VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER && uniform.name().startsWith(STORE) -> VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
            type == VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER && uniform.name().startsWith(BUFFER) -> VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
            else -> type
        }

    fun <T> of(size: Int, block: () -> T): T {
        val old = depth.get()
        depth.set(size)
        return try { block() } finally { depth.set(old) }
    }

    fun supports(device: GpuDevice, set: FeatureSet) =
        ((device as DeviceAccess).livermoriumBackend() as RayDeviceAccess).livermoriumFeatures().contains(set)

    fun supportsVoxelRays(device: GpuDevice): Boolean {
        val backend = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice ?: return false
        if (!supports(device, features)) return false
        return MemoryStack.stackPush().use { stack ->
            val props = VkFormatProperties.malloc(stack)
            vkGetPhysicalDeviceFormatProperties(backend.vkDevice().physicalDevice, VK_FORMAT_R32_UINT, props)
            val required = VK_FORMAT_FEATURE_STORAGE_IMAGE_ATOMIC_BIT or VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
            props.optimalTilingFeatures() and required == required
        }
    }

    fun checkLimits(device: GpuDevice, programs: List<Stage>) = MemoryStack.stackPush().use { stack ->
        val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
        val props = VkPhysicalDeviceProperties.malloc(stack)
        vkGetPhysicalDeviceProperties(backend.vkDevice().physicalDevice, props)
        val limits = props.limits()
        for (stage in programs) {
            val pass = stage.plan
            if (pass.dispatch != null) continue
            require(pass.targets.size <= limits.maxColorAttachments() &&
                pass.images.size <= limits.maxPerStageDescriptorStorageImages() &&
                pass.storage.size <= limits.maxPerStageDescriptorStorageBuffers() &&
                (pass.targets.size + pass.images.size + pass.storage.size).toUInt() <= limits.maxFragmentCombinedOutputResources().toUInt()) {
                "${pass.name}: too many attachments or storage resources for this GPU" }
        }
    }

    /** Make image writes of a finished render pass visible to everything after it. */
    fun sync(device: GpuDevice) = MemoryStack.stackPush().use { Compute.sync(commands(device), it) }

    fun commands(device: GpuDevice): VkCommandBuffer {
        val encoder = ((device as DeviceAccess).livermoriumBackend() as VulkanDevice).createCommandEncoder()
        return (encoder as ComputeAccess).livermoriumCommands()
    }
}

/**
 * A 2D image or, with a [depth], a 3D image that shaders sample and may write. Render thread, outside render passes.
 * The game never sees it as a render target, and destroys it after the last frame that used it.
 */
internal class PackImage(private val device: GpuDevice, label: String, format: GpuFormat, private val width: Int,
    private val height: Int, private val depth: Int, storage: Boolean, clamp: Boolean, blur: Boolean) : AutoCloseable {
    val texture: GpuTexture
    val view: com.mojang.renderpearl.api.textures.GpuTextureView
    val sampler: com.mojang.renderpearl.api.textures.GpuSampler
    private val image get() = (texture as VulkanGpuTexture).vkImage()

    init {
        val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
        val integer = format.name.endsWith("INT")
        var smooth = blur && !integer
        MemoryStack.stackPush().use { stack ->
            if (depth > 256 || depth > 0 && maxOf(width, height) > 256) {
                val props = VkPhysicalDeviceProperties.malloc(stack)
                vkGetPhysicalDeviceProperties(backend.vkDevice().physicalDevice, props)
                require(maxOf(width, height, depth) <= props.limits().maxImageDimension3D()) { "Volume too large for this GPU" }
            }
            val properties = VkFormatProperties.malloc(stack)
            vkGetPhysicalDeviceFormatProperties(backend.vkDevice().physicalDevice, VulkanConst.toVk(format), properties)
            val features = properties.optimalTilingFeatures()
            require(!storage || features and VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT != 0) { "This GPU cannot write $format images" }
            smooth = smooth && features and VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT != 0
        }
        val usage = GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING
        fun create() = Volumes.of(depth) { device.createTexture(label, usage, format, width, height, 1, 1) }
        texture = if (storage) Compute.writable { create() } else create()
        val opened = ArrayList<AutoCloseable>().apply { add(texture) }
        try {
            view = Volumes.of(depth) { device.createTextureView(texture, 0, 1) }
            opened += view
            val address = if (clamp) AddressMode.CLAMP_TO_EDGE else AddressMode.REPEAT
            val filter = if (smooth) FilterMode.LINEAR else FilterMode.NEAREST
            sampler = Volumes.of(depth) { device.createSampler(address, address, filter, filter, 1, OptionalDouble.of(0.0)) }
        } catch (e: Throwable) {
            opened.asReversed().forEach { it.close() }
            throw e
        }
    }

    fun upload(bytes: ByteArray) {
        val data = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
        val staging = try {
            device.createBuffer({ "lv-volume-upload" }, GpuBuffer.USAGE_COPY_SRC, data)
        } finally { MemoryUtil.memFree(data) }
        staging.use {
            MemoryStack.stackPush().use { stack ->
                val commands = Volumes.commands(device)
                Compute.sync(commands, stack)
                val region = VkBufferImageCopy.calloc(1, stack)
                region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1)
                region.imageExtent().set(width, height, maxOf(1, depth))
                vkCmdCopyBufferToImage(commands, (staging as VulkanGpuBuffer).vkBuffer(), image, VK_IMAGE_LAYOUT_GENERAL, region)
                Compute.sync(commands, stack)
            }
        }
    }

    /** Fill with zeros. The caller adds the barriers, because it usually clears several images. */
    fun clear(commands: VkCommandBuffer, stack: MemoryStack) {
        val range = VkImageSubresourceRange.calloc(stack).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1)
        vkCmdClearColorImage(commands, image, VK_IMAGE_LAYOUT_GENERAL, VkClearColorValue.calloc(stack), range)
    }

    override fun close() {
        sampler.close()
        view.close()
        texture.close()
    }
}
