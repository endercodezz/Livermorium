package dev.livermorium

import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import com.mojang.renderpearl.backend.vulkan.init.VulkanPNextStruct
import dev.livermorium.mixin.DeviceAccess
import dev.livermorium.mixin.RayDeviceAccess
import net.fabricmc.loader.api.FabricLoader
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
 * AMD FSR 3.1 from the library of AMD's SDK. Windows builds made with that SDK contain it, and a player can put another
 * version in its place. Render thread only, except for [prepare].
 */
internal object Fsr3 {
    private val log = LoggerFactory.getLogger("Livermorium")
    private val bundled = Bundled("fsr", "/natives/windows", listOf("amd_fidelityfx_loader_vk.dll", "amd_fidelityfx_upscaler_vk.dll"))
    /** Where a player can put another version of the library. */
    private val own: Path = (System.getProperty("livermorium.fsr")?.takeIf { it.isNotEmpty() }?.let(Path::of)
        ?: FabricLoader.getInstance().gameDir.resolve("livermorium")).toAbsolutePath()
    /** There is a library to run, so the device has to offer what it uses. */
    @JvmField val requested = bundled.complete(own) || bundled.included
    private val library by lazy { if (bundled.complete(own)) own else bundled.unpack() }

    /** Unpacks the library on the worker thread that prepares the effect. [open] reports a failure. */
    fun prepare() { try { library } catch (e: Exception) { log.debug("FSR library", e) } }

    /**
     * What the library's programs use. It asks the card for 16-bit numbers, never whether the device has them enabled, and
     * does not check for derivatives at all.
     */
    @JvmField val required = FeatureSet("Livermorium FSR", setOf("VK_KHR_compute_shader_derivatives"),
        setOf(VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderInt16"),
            VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageExtendedFormats"),
            VulkanFeature(VulkanFeatureSets.VK10_FEATURES_STRUCT, "shaderStorageImageWriteWithoutFormat"),
            VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "shaderFloat16"),
            VulkanFeature(VulkanPNextStruct(VkPhysicalDeviceComputeShaderDerivativesFeaturesKHR::class.java), "computeDerivativeGroupLinear")))

    private var opened: VulkanDevice? = null
    private val told = HashSet<String>()
    /** Why FSR 3.1 cannot run, or null. */
    var problem: String? = if (requested) null else "This build does not contain it"
        private set

    private fun backend(device: GpuDevice) = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice

    private fun reject(reason: String) {
        problem = reason.removePrefix("Error: ").take(160)
        log.warn("FSR 3.1 is unavailable: {}", problem)
    }

    fun available(device: GpuDevice): Boolean {
        if (problem != null) return false
        val backend = backend(device)
        if (backend == null) reject("Vulkan is not in use")
        else if (!(backend as RayDeviceAccess).livermoriumFeatures().contains(required)) reject("The Vulkan driver lacks a feature")
        return problem == null
    }

    /** The saved mode, or null when it is off or cannot run. */
    fun selected(device: GpuDevice) =
        Fsr3Mode.of(Preferences.read("@fsr", "Off"))?.takeIf { WorldEffects.selected != "Off" && available(device) }

    /** Loads the library once per device. */
    fun open(device: GpuDevice) {
        val backend = checkNotNull(backend(device))
        if (opened === backend) return
        if (opened != null) Native.fsrClose()
        opened = null
        val folder = try { library } catch (e: Exception) {
            reject(e.message ?: "Cannot unpack the library")
            throw UpscalerFailure(problem.orEmpty())
        }
        log.info("FSR library from {}", folder)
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
internal class Fsr3Pass(canvas: Canvas, private var mode: Fsr3Mode, motion: MotionImage, state: FrameState) :
    UpscalerPass(canvas, "fsr3", motion, state) {
    /** AMD's number: eight for every rendered pixel's share of the output. */
    override val phases get() = (8 * mode.ratio * mode.ratio).roundToInt()

    override fun select(level: Int): Float {
        val next = DynamicResolution.fsr3[level]
        if (mode != next) {
            mode = next
            forget()
        }
        return mode.lodBias
    }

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
