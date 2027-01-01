package dev.livermorium

import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import dev.livermorium.mixin.RayDeviceAccess
import org.lwjgl.util.shaderc.Shaderc.shaderc_compute_shader
import org.lwjgl.vulkan.VK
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
        VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderSampledImageArrayNonUniformIndexing"),
        VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceAccelerationStructureFeaturesKHR::class.java), "accelerationStructure"),
        VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceRayQueryFeaturesKHR::class.java), "rayQuery")
    ))

    enum class State { UNKNOWN, UNSUPPORTED, DISABLED, ENABLED }
    private var last = java.lang.ref.WeakReference<VulkanDevice>(null)
    private var state = State.UNKNOWN
    internal data class Feature(val name: String, val supported: Boolean, val enabled: Boolean)
    internal var features = emptyList<Feature>()
        private set
    internal data class Metrics(val blasBytes: Long, val tlasBytes: Long, val scratchBytes: Long,
                                val blasNs: Long, val tlasNs: Long, val rays: Long)
    internal var metrics: Metrics? = null
        private set

    internal fun clearMetrics() { metrics = null }

    // Only on the render thread. Never cache handles across device replacement.
    internal fun check(device: VulkanDevice): State {
        if (last.get() === device) return state
        clearMetrics()
        features = emptyList()
        last = java.lang.ref.WeakReference(device)
        val log = LoggerFactory.getLogger("Livermorium")
        state = runCatching {
            val physical = device.vkDevice().physicalDevice
            val selected = (device as RayDeviceAccess).livermoriumFeatures()
            val supported = required.isSupported(physical)
            val enabled = selected.contains(required)
            val available = if (supported) required.features() else required.supportedFeatures(physical)
            features = required.features().sortedBy { it.name() }.map {
                Feature(it.name(), it in available, it in selected.features())
            }
            log.info("Ray Query supported={} enabled={} optOut={}", supported, enabled, disabled)
            when {
                !supported -> State.UNSUPPORTED
                disabled || !enabled -> State.DISABLED
                else -> State.ENABLED
            }
        }.onFailure { log.warn("Cannot check Ray Query", it) }.getOrDefault(State.UNKNOWN)
        return state
    }

    // Synchronous render-thread diagnostic, outside RenderPearl queue submission.
    // No pack source, frame resources or borrowed pointers survive this call.
    internal fun test(device: VulkanDevice): String {
        require(check(device) == State.ENABLED)
        val vk = device.vkDevice()
        val physical = vk.physicalDevice
        val queue = device.graphicsQueue()
        val report = trace(longArrayOf(
            VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            physical.instance.address(), physical.address(), vk.address(),
            queue.vkQueue().address(), queue.queueFamilyIndex().toLong()
        ))
        metrics?.let { LoggerFactory.getLogger("Livermorium").info("Ray probe {}", it) }
        return report
    }

    // The caller owns the device and keeps its queue idle. The headless test passes its own.
    internal fun trace(handles: LongArray): String {
        val code = compileShader("ray-test.comp", shaderc_compute_shader, """
            #version 460
            #extension GL_EXT_ray_query : require
            layout(local_size_x=1) in;
            struct Ray { vec3 origin; float near; vec3 direction; float far; };
            struct Hit { uint instance; uint primitive; float distance; };
            layout(set=0,binding=0) uniform accelerationStructureEXT scene;
            layout(set=0,binding=1,std430) readonly buffer Input { Ray rays[]; };
            layout(set=0,binding=2,std430) writeonly buffer Output { Hit hits[]; };
            layout(set=0,binding=3,rgba8) writeonly uniform image2D picture;
            layout(push_constant) uniform Target { uint width; };
            void main() {
                uint lane = gl_GlobalInvocationID.x;
                Ray r = rays[lane];
                rayQueryEXT ray;
                rayQueryInitializeEXT(ray, scene, gl_RayFlagsOpaqueEXT, 255u,
                    r.origin, r.near, r.direction, r.far);
                while (rayQueryProceedEXT(ray)) {}
                Hit hit = Hit(0xffffffffu, 0u, 0.0);
                vec4 color = vec4(0.0, 0.0, 0.0, 1.0);
                if (rayQueryGetIntersectionTypeEXT(ray, true) == gl_RayQueryCommittedIntersectionTriangleEXT) {
                    hit = Hit(uint(rayQueryGetIntersectionInstanceCustomIndexEXT(ray, true)),
                        uint(rayQueryGetIntersectionPrimitiveIndexEXT(ray, true)),
                        rayQueryGetIntersectionTEXT(ray, true));
                    // Two triangles make one side of a block.
                    color = vec4(float(hit.instance) / 255.0, float(hit.primitive / 2u) / 255.0, 1.0, 1.0);
                }
                hits[lane] = hit;
                if (width != 0u) imageStore(picture, ivec2(lane % width, lane / width), color);
            }
        """.trimIndent())
        val values = LongArray(6)
        val report = Native.trace(handles, code, values)
        if (!report.startsWith("Error:")) {
            metrics = Metrics(values[0], values[1], values[2], values[3], values[4], values[5])
        }
        return report
    }
}
