package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread
import org.lwjgl.system.MemoryStack
import org.lwjgl.vulkan.VK10.VK_SUCCESS
import org.lwjgl.vulkan.VK12.vkWaitSemaphores
import org.lwjgl.vulkan.VkSemaphoreWaitInfo

/** Measures the time from the input poll to finished GPU work without the driver's latency reports.
 * A thread waits for the game's own submission counter, so it works the same with pacing off.
 */
internal object LatencyProbe {
    /** Nanoseconds of the input poll, the submission and its end on the GPU. */
    class Sample(val input: Long, val submit: Long, val done: Long)

    private val encoder by lazy {
        ((RenderSystem.getDevice() as DeviceAccess).livermoriumBackend() as VulkanDevice).let { it.vkDevice() to it.createCommandEncoder() }
    }
    private val index = VulkanCommandEncoder::class.java.getDeclaredField("currentSubmitIndex").apply { isAccessible = true }
    private val semaphore by lazy {
        VulkanCommandEncoder::class.java.getDeclaredField("submitSemaphore").apply { isAccessible = true }.getLong(encoder.second)
    }
    private val started = ConcurrentHashMap<Long, LongArray>()
    private var input = 0L
    @Volatile private var running = false
    private var watcher: Thread? = null
    val samples = ConcurrentLinkedQueue<Sample>()

    fun start() {
        val device = encoder.first
        val handle = semaphore
        var next = index.getLong(encoder.second)
        running = true
        watcher = thread(name = "Latency probe", priority = Thread.MAX_PRIORITY) {
            while (running) {
                val result = MemoryStack.stackPush().use { stack ->
                    vkWaitSemaphores(device, VkSemaphoreWaitInfo.calloc(stack).`sType$Default`().semaphoreCount(1)
                        .pSemaphores(stack.longs(handle)).pValues(stack.longs(next)), 20_000_000L)
                }
                if (result != VK_SUCCESS) continue
                val now = System.nanoTime()
                started.remove(next)?.let { (input, submit) -> samples.add(Sample(input, submit, now)) }
                next++
            }
        }
    }

    /** Must run before the device goes away. */
    fun stop() {
        running = false
        watcher?.join()
    }

    fun input() { input = System.nanoTime() }

    fun submitting() {
        if (running) started[index.getLong(encoder.second)] = longArrayOf(input, System.nanoTime())
    }
}
