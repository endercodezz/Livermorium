package dev.livermorium

import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import dev.livermorium.mixin.RayDeviceAccess
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.slf4j.LoggerFactory

object RaySupport {
    @JvmField val disabled = java.lang.Boolean.getBoolean("livermorium.disableRayQuery")

    // RenderPearl already uses the Vulkan 1.2 feature struct. Reuse it in the pNext chain.
    @JvmField val required = FeatureSet("Livermorium Ray Query", setOf(
        "VK_KHR_acceleration_structure", "VK_KHR_deferred_host_operations", "VK_KHR_ray_query"
    ), setOf(
        VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"),
        VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR::class.java), "accelerationStructure"),
        VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR::class.java), "rayQuery")
    ))

    enum class State { UNKNOWN, UNSUPPORTED, DISABLED, ENABLED }
    private var last = java.lang.ref.WeakReference<VulkanDevice>(null)
    private var state = State.UNKNOWN

    // Only on the render thread. Never cache handles across device replacement.
    internal fun check(device: VulkanDevice): State {
        if (last.get() === device) return state
        last = java.lang.ref.WeakReference(device)
        val log = LoggerFactory.getLogger("Livermorium")
        state = runCatching {
            val supported = required.isSupported(device.vkDevice().physicalDevice)
            val enabled = (device as RayDeviceAccess).livermoriumFeatures().contains(required)
            log.info("Ray Query supported={} enabled={} optOut={}", supported, enabled, disabled)
            when {
                !supported -> State.UNSUPPORTED
                disabled || !enabled -> State.DISABLED
                else -> State.ENABLED
            }
        }.onFailure { log.warn("Cannot check Ray Query", it) }.getOrDefault(State.UNKNOWN)
        return state
    }
}
