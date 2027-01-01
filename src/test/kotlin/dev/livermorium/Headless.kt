package dev.livermorium

import org.junit.Assume.assumeTrue
import org.lwjgl.PointerBuffer
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryStack.stackPush
import org.lwjgl.vulkan.KHRAccelerationStructure.VK_KHR_ACCELERATION_STRUCTURE_EXTENSION_NAME
import org.lwjgl.vulkan.KHRDeferredHostOperations.VK_KHR_DEFERRED_HOST_OPERATIONS_EXTENSION_NAME
import org.lwjgl.vulkan.KHRRayQuery.VK_KHR_RAY_QUERY_EXTENSION_NAME
import org.lwjgl.vulkan.VK
import org.lwjgl.vulkan.VK12.*
import org.lwjgl.vulkan.VkApplicationInfo
import org.lwjgl.vulkan.VkDevice
import org.lwjgl.vulkan.VkDeviceCreateInfo
import org.lwjgl.vulkan.VkDeviceQueueCreateInfo
import org.lwjgl.vulkan.VkExtensionProperties
import org.lwjgl.vulkan.VkInstance
import org.lwjgl.vulkan.VkInstanceCreateInfo
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceAccelerationStructureFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.lwjgl.vulkan.VkPhysicalDeviceRayQueryFeaturesKHR
import org.lwjgl.vulkan.VkPhysicalDeviceVulkan12Features
import org.lwjgl.vulkan.VkQueue
import org.lwjgl.vulkan.VkQueueFamilyProperties
import java.nio.file.Path

/** A device with ray queries and the queue to use, alive only inside [headless]. */
internal class Headless(val device: VkDevice, val queue: VkQueue, val family: Int, val name: String) {
    /** Loader function, instance, physical device and device, in the order the native calls expect. */
    val handles get() = device.physicalDevice.let { longArrayOf(VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
        it.instance.address(), it.address(), device.address()) }

    companion object {
        private val extensions = listOf(VK_KHR_ACCELERATION_STRUCTURE_EXTENSION_NAME,
            VK_KHR_DEFERRED_HOST_OPERATIONS_EXTENSION_NAME, VK_KHR_RAY_QUERY_EXTENSION_NAME)
        private val library by lazy { Native.load(Path.of(".tmp").toAbsolutePath()) }

        /**
         * Runs [block] without a game client or a window. The game's device only exists inside a running client,
         * so tests own a small instance and device. They are skipped without ray queries.
         */
        fun headless(block: (Headless) -> Unit) {
            assumeTrue("No Vulkan loader", runCatching { VK.getInstanceVersionSupported() }.getOrDefault(0) >= VK_API_VERSION_1_2)
            stackPush().use { stack ->
                val app = VkApplicationInfo.calloc(stack).`sType$Default`().apiVersion(VK_API_VERSION_1_2)
                val handle = stack.mallocPointer(1)
                val info = VkInstanceCreateInfo.calloc(stack).`sType$Default`().pApplicationInfo(app)
                assumeTrue("No Vulkan instance", vkCreateInstance(info, null, handle) == VK_SUCCESS)
                val instance = VkInstance(handle[0], info)
                try {
                    val physical = devices(instance, stack).firstOrNull(::supportsRays)
                    assumeTrue("No device with ray queries", physical != null)
                    open(checkNotNull(physical), stack, block)
                } finally { vkDestroyInstance(instance, null) }
            }
        }

        private fun open(physical: VkPhysicalDevice, stack: MemoryStack, block: (Headless) -> Unit) {
            val family = family(physical, stack)
            val rays = VkPhysicalDeviceRayQueryFeaturesKHR.calloc(stack).`sType$Default`().rayQuery(true)
            val structures = VkPhysicalDeviceAccelerationStructureFeaturesKHR.calloc(stack).`sType$Default`()
                .accelerationStructure(true).pNext(rays.address())
            val core = VkPhysicalDeviceVulkan12Features.calloc(stack).`sType$Default`()
                .bufferDeviceAddress(true).pNext(structures.address())
            val queues = VkDeviceQueueCreateInfo.calloc(1, stack)
            queues[0].`sType$Default`().queueFamilyIndex(family).pQueuePriorities(stack.floats(1f))
            val names: PointerBuffer = stack.mallocPointer(extensions.size)
            extensions.forEach { names.put(stack.UTF8(it)) }
            val info = VkDeviceCreateInfo.calloc(stack).`sType$Default`().pNext(core.address())
                .pQueueCreateInfos(queues).ppEnabledExtensionNames(names.flip())
            val handle = stack.mallocPointer(1)
            check(vkCreateDevice(physical, info, null, handle) == VK_SUCCESS)
            val device = VkDevice(handle[0], physical, info)
            try {
                vkGetDeviceQueue(device, family, 0, handle)
                val queue = VkQueue(handle[0], device)
                library
                block(Headless(device, queue, family, name(physical, stack)))
            } finally { vkDestroyDevice(device, null) }
        }

        private fun devices(instance: VkInstance, stack: MemoryStack): List<VkPhysicalDevice> {
            val count = stack.mallocInt(1)
            vkEnumeratePhysicalDevices(instance, count, null)
            if (count[0] == 0) return emptyList()
            val handles = stack.mallocPointer(count[0])
            vkEnumeratePhysicalDevices(instance, count, handles)
            return List(count[0]) { VkPhysicalDevice(handles[it], instance) }
        }

        private fun supportsRays(physical: VkPhysicalDevice): Boolean {
            val count = IntArray(1)
            vkEnumerateDeviceExtensionProperties(physical, null as String?, count, null)
            // Hundreds of entries do not fit on the thread's memory stack.
            return VkExtensionProperties.calloc(count[0]).use { found ->
                vkEnumerateDeviceExtensionProperties(physical, null as String?, count, found)
                found.map { it.extensionNameString() }.containsAll(extensions)
            }
        }

        private fun family(physical: VkPhysicalDevice, stack: MemoryStack): Int {
            val count = stack.mallocInt(1)
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, null)
            val families = VkQueueFamilyProperties.calloc(count[0], stack)
            vkGetPhysicalDeviceQueueFamilyProperties(physical, count, families)
            // The game traces on its graphics queue.
            val wanted = VK_QUEUE_GRAPHICS_BIT or VK_QUEUE_COMPUTE_BIT
            return families.indexOfFirst { it.queueFlags() and wanted == wanted }.also { check(it >= 0) }
        }

        private fun name(physical: VkPhysicalDevice, stack: MemoryStack): String {
            val properties = VkPhysicalDeviceProperties.calloc(stack)
            vkGetPhysicalDeviceProperties(physical, properties)
            return properties.deviceNameString()
        }
    }
}
