package dev.livermorium

import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import dev.livermorium.mixin.DeviceAccess
import dev.livermorium.mixin.RayDeviceAccess
import org.lwjgl.vulkan.VK
import org.lwjgl.vulkan.VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR
import java.nio.file.Path

/**
 * AMD FSR 3.1 from the library of AMD's SDK. It starts and stops on the game's device but does not upscale yet, so it is
 * off unless `-Dlivermorium.fsr` names a folder with the library. Render thread only.
 */
internal object Fsr3 {
    private val folder: Path? = System.getProperty("livermorium.fsr")?.takeIf { it.isNotEmpty() }?.let { Path.of(it).toAbsolutePath() }
    @JvmField val requested = folder != null

    /**
     * What the library's programs use. It asks the card for 16-bit numbers, never whether the device has them enabled, and
     * does not check for derivatives at all.
     */
    @JvmField val required = FeatureSet("Livermorium FSR", setOf("VK_KHR_compute_shader_derivatives"),
        setOf(VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt16"),
            VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderFloat16"),
            VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR::class.java), "computeDerivativeGroupLinear")))

    /** Starts FSR for a world of [w] by [h] on an output of [outW] by [outH] and stops it again. Returns what ran or an error. */
    fun probe(device: GpuDevice, w: Int, h: Int, outW: Int, outH: Int): String {
        val path = folder ?: return "Error: No FSR library was named"
        val backend = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice ?: return "Error: Vulkan is not in use"
        if (!(backend as RayDeviceAccess).livermoriumFeatures().contains(required)) return "Error: The Vulkan driver lacks a feature that FSR needs"
        val vk = backend.vkDevice()
        val physical = vk.physicalDevice
        return Native.fsrProbe(longArrayOf(VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            physical.instance.address(), physical.address(), vk.address()), path.toString(), intArrayOf(w, h, outW, outH))
    }
}
