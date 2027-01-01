package dev.livermorium

import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import dev.livermorium.mixin.RayDeviceAccess
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.*
import org.lwjgl.vulkan.NVLowLatency2.*
import org.lwjgl.vulkan.VK10.*
import org.lwjgl.vulkan.VK12.VK_SEMAPHORE_TYPE_TIMELINE
import org.lwjgl.vulkan.VK12.vkWaitSemaphores
import org.slf4j.LoggerFactory

/** Render thread only. The surface lends its device and swapchain until destroySwapchain.
 * The only native object we own is a timeline semaphore for the driver's CPU pacing signal.
 */
object Reflex {
    @JvmField val required = FeatureSet("Livermorium low latency", setOf("VK_NV_low_latency2", "VK_KHR_present_id"),
        setOf(VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "timelineSemaphore"),
            VulkanFeature(VulkanPNextStruct(VkPhysicalDevicePresentIdFeaturesKHR::class.java), "presentId")))
    private val log = LoggerFactory.getLogger("Livermorium")
    private var current: Session? = null
    private var lastId = 0L
    private var failed = false
    internal var completed = 0L
        private set
    internal val active get() = current != null && !failed

    /** Diagnostic readback only. Some drivers return no timestamps for recent frames. */
    internal fun reportedFrames(): Int {
        val s = current ?: return 0
        return MemoryStack.stackPush().use { stack ->
            val info = VkGetLatencyMarkerInfoNV.calloc(stack).`sType$Default`()
            vkGetLatencyTimingsNV(s.device, s.swapchain, info)
            val count = info.timingCount().coerceIn(0, 64)
            if (count == 0) return 0
            val reports = VkLatencyTimingsFrameReportNV.calloc(count, stack)
            for (i in 0 until count) reports[i].`sType$Default`()
            info.timingCount(count).pTimings(reports)
            vkGetLatencyTimingsNV(s.device, s.swapchain, info)
            (0 until info.timingCount().coerceIn(0, count)).count { i ->
                val frame = reports[i]
                frame.presentID() in s.firstId..s.id && frame.simStartTimeUs() > 0 &&
                    frame.inputSampleTimeUs() in frame.simStartTimeUs()..frame.simEndTimeUs() &&
                    frame.renderSubmitStartTimeUs() >= frame.simEndTimeUs() &&
                    frame.renderSubmitEndTimeUs() >= frame.renderSubmitStartTimeUs() &&
                    frame.presentStartTimeUs() >= frame.renderSubmitEndTimeUs() &&
                    frame.presentEndTimeUs() >= frame.presentStartTimeUs()
            }
        }
    }

    @JvmStatic fun supported(device: VulkanDevice) = !failed && current == null &&
        (device as RayDeviceAccess).livermoriumFeatures().contains(required) &&
        device.vkDevice().capabilities.VK_NV_low_latency2

    private fun reject(operation: String, result: Int) {
        failed = true
        log.warn("Disabling Vulkan low latency after {} returned {}", operation, result)
    }

    @JvmStatic fun attach(device: VkDevice, swapchain: Long) {
        MemoryStack.stackPush().use { stack ->
            val type = VkSemaphoreTypeCreateInfo.calloc(stack).`sType$Default`().semaphoreType(VK_SEMAPHORE_TYPE_TIMELINE)
            val info = VkSemaphoreCreateInfo.calloc(stack).`sType$Default`().pNext(type.address())
            val handle = stack.callocLong(1)
            val created = vkCreateSemaphore(device, info, null, handle)
            if (created != VK_SUCCESS) return reject("create semaphore", created)
            val mode = VkLatencySleepModeInfoNV.calloc(stack).`sType$Default`().lowLatencyMode(true)
            val result = vkSetLatencySleepModeNV(device, swapchain, mode)
            if (result != VK_SUCCESS) {
                vkDestroySemaphore(device, handle[0], null)
                return reject("set mode", result)
            }
            current = Session(device, swapchain, handle[0])
            log.info("Vulkan low latency enabled on the game swapchain")
        }
    }

    @JvmStatic fun detach(device: VkDevice, swapchain: Long) {
        val s = current ?: return
        if (device !== s.device || swapchain != s.swapchain) return
        current = null
        MemoryStack.stackPush().use { stack ->
            val result = vkSetLatencySleepModeNV(device, swapchain, VkLatencySleepModeInfoNV.calloc(stack).`sType$Default`())
            if (result != VK_SUCCESS) reject("disable mode", result)
        }
        // Only a timed-out sleep can still own a pending signal. Retire it before destruction.
        if (s.outstanding) s.awaitSignal(-1L)
        vkDestroySemaphore(device, s.semaphore, null)
        log.info("Vulkan low latency detached after {} paced presents", s.presents)
    }

    fun input() {
        val s = current ?: return
        // Minimized or skipped frames can poll input repeatedly before a single present.
        if (failed || s.phase != Phase.IDLE) return
        MemoryStack.stackPush().use { stack ->
            s.id = ++lastId
            val sleep = VkLatencySleepInfoNV.calloc(stack).`sType$Default`().signalSemaphore(s.semaphore).value(s.id)
            val result = vkLatencySleepNV(s.device, s.swapchain, sleep)
            if (result != VK_SUCCESS) return reject("sleep", result)
            val waited = s.awaitSignal(100_000_000L)
            if (waited != VK_SUCCESS) {
                s.outstanding = waited == VK_TIMEOUT
                return reject("wait", waited)
            }
        }
        s.mark(VK_LATENCY_MARKER_SIMULATION_START_NV)
        s.mark(VK_LATENCY_MARKER_INPUT_SAMPLE_NV)
        s.phase = Phase.SIMULATION
    }

    fun render() {
        val s = current ?: return
        if (s.phase != Phase.SIMULATION) return
        s.mark(VK_LATENCY_MARKER_SIMULATION_END_NV)
        s.mark(VK_LATENCY_MARKER_RENDERSUBMIT_START_NV)
        s.phase = Phase.RENDER
    }

    fun submitted() {
        val s = current ?: return
        if (s.phase != Phase.RENDER) return
        s.mark(VK_LATENCY_MARKER_RENDERSUBMIT_END_NV)
        s.phase = Phase.SUBMITTED
    }

    @JvmStatic fun beginPresent(device: VkDevice, swapchain: Long): Long {
        val s = current ?: return 0
        if (s.device !== device || s.swapchain != swapchain || s.phase != Phase.SUBMITTED) return 0
        s.mark(VK_LATENCY_MARKER_PRESENT_START_NV)
        return s.id
    }

    @JvmStatic fun endPresent(result: Int) {
        val s = current ?: return
        s.mark(VK_LATENCY_MARKER_PRESENT_END_NV)
        s.phase = Phase.IDLE
        if (result != VK_SUCCESS && result != KHRSwapchain.VK_SUBOPTIMAL_KHR) return
        s.presents++
        completed++
    }

    private enum class Phase { IDLE, SIMULATION, RENDER, SUBMITTED }

    private class Session(val device: VkDevice, val swapchain: Long, val semaphore: Long) {
        var phase = Phase.IDLE
        val firstId = lastId + 1
        var id = 0L
        var presents = 0L
        var outstanding = false

        fun awaitSignal(timeout: Long): Int = MemoryStack.stackPush().use { stack ->
            val wait = VkSemaphoreWaitInfo.calloc(stack).`sType$Default`().semaphoreCount(1)
                .pSemaphores(stack.longs(semaphore)).pValues(stack.longs(id))
            vkWaitSemaphores(device, wait, timeout)
        }

        fun mark(marker: Int) {
            MemoryStack.stackPush().use { stack ->
                vkSetLatencyMarkerNV(device, swapchain,
                    VkSetLatencyMarkerInfoNV.calloc(stack).`sType$Default`().presentID(id).marker(marker))
            }
        }
    }
}
