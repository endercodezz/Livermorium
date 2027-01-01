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
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.math.atan
import kotlin.math.log2
import kotlin.math.roundToInt

/** The scales that AMD gives the modes. */
internal enum class Fsr3Mode(val key: String, val ratio: Float) {
    NATIVE("fsr3_native", 1f), QUALITY("fsr3_quality", 1.5f), BALANCED("fsr3_balanced", 1.7f), PERFORMANCE("fsr3_performance", 2f);

    /** Keeps the detail of the output size. AMD suggests one level more, which was further from the full-size image. */
    val lodBias = -log2(ratio)

    companion object { fun of(key: String) = entries.find { it.key == key } }
}

/**
 * AMD FSR 3.1 from the library of AMD's SDK. The mod does not bring that library and has no button for it yet, so it is off
 * unless `-Dlivermorium.fsr` names a folder with the library. Render thread only.
 */
internal object Fsr3 {
    private val log = LoggerFactory.getLogger("Livermorium")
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

    private var opened: VulkanDevice? = null
    private val told = HashSet<String>()
    /** Why FSR 3.1 cannot run, or null. */
    var problem: String? = if (requested) null else "No FSR library was named"
        private set

    private fun backend(device: GpuDevice) = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice

    private fun reject(reason: String) {
        problem = reason.removePrefix("Error: ").take(160)
        log.warn("FSR 3.1 is unavailable: {}", problem)
    }

    /** The saved mode, or null when it is off or cannot run. */
    fun selected(device: GpuDevice): Fsr3Mode? {
        val mode = Fsr3Mode.of(Preferences.read("@fsr", "Off")) ?: return null
        if (problem != null || WorldEffects.selected == "Off") return null
        val backend = backend(device)
        if (backend == null) reject("Vulkan is not in use")
        else if (!(backend as RayDeviceAccess).livermoriumFeatures().contains(required)) reject("The Vulkan driver lacks a feature")
        return mode.takeIf { problem == null }
    }

    /** Loads the library once per device. */
    fun open(device: GpuDevice) {
        val backend = checkNotNull(backend(device))
        if (opened === backend) return
        if (opened != null) Native.fsrClose()
        opened = null
        val vk = backend.vkDevice()
        val physical = vk.physicalDevice
        val version = verify(Native.fsrOpen(longArrayOf(VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            physical.instance.address(), physical.address(), vk.address()), folder.toString()))
        opened = backend
        log.info("FSR {}", version)
    }

    /** Returns the id of a new upscaler. */
    fun create(shape: LongArray): Long {
        val start = System.nanoTime()
        val (id, version, bytes) = verify(Native.fsrCreate(shape)).split(' ')
        log.info("FSR {} for {} in {} ms with {} MiB", version, shape.toList(), (System.nanoTime() - start) / 1_000_000, bytes.toLong() shr 20)
        return id.toLong()
    }

    /** The library repeats its warnings every frame. */
    fun report(messages: String) {
        if (messages.isNotEmpty() && told.size < 32 && told.add(messages)) log.warn("FSR 3.1: {}", messages)
    }

    /** The device has finished all work and is about to be destroyed. */
    @JvmStatic fun closing(device: VulkanDevice) {
        if (opened !== device) return
        opened = null
        Native.fsrClose()
    }

    fun verify(answer: String): String {
        if (!answer.startsWith("Error:")) return answer
        reject(answer)
        throw UpscalerFailure(answer)
    }
}

/** FSR 3.1 in the frame. */
internal class Fsr3Pass(canvas: Canvas, private val mode: Fsr3Mode, motion: MotionImage, state: FrameState) :
    UpscalerPass(canvas, "fsr3", motion, state) {
    /** AMD's number: eight for every rendered pixel's share of the output. */
    override val phases = (8 * mode.ratio * mode.ratio).roundToInt()

    override fun open() = Fsr3.open(device)

    override fun size(w: Int, h: Int): Pair<Int, Int> {
        if (mode == Fsr3Mode.NATIVE) return w to h
        val small = ((w / mode.ratio).roundToInt() and 1.inv()) to ((h / mode.ratio).roundToInt() and 1.inv())
        return if (minOf(small.first, small.second) < SMALLEST) w to h else small
    }

    override fun shape(w: Int, h: Int, outW: Int, outH: Int, linear: Long) =
        longArrayOf(w.toLong(), h.toLong(), outW.toLong(), outH.toLong(), linear)
    override fun create(commands: Long, shape: LongArray) = Fsr3.create(shape)
    override fun run(feature: Long, commands: Long, images: LongArray, values: FloatArray) = Fsr3.report(Fsr3.verify(
        Native.fsrRun(feature, commands, images, values + floatArrayOf(state.depth[2], state.depth[3], 2 * atan(state.tanHalfFov[1])))))
    override fun destroy(feature: Long) = Native.fsrRelease(feature)
}
