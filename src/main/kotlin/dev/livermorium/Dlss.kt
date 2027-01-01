package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.vulkan.VulkanConst
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets
import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet
import com.mojang.renderpearl.backend.vulkan.init.VulkanFeature
import dev.livermorium.mixin.DeviceAccess
import dev.livermorium.mixin.RayDeviceAccess
import net.fabricmc.loader.api.FabricLoader
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader
import org.lwjgl.vulkan.VK
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkPhysicalDevice
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import kotlin.math.log2

/** [quality] is the number that NVIDIA gives the mode. */
internal enum class DlssMode(val key: String, val quality: Int, ratio: Float) {
    DLAA("dlaa", 5, 1f), QUALITY("dlss_quality", 2, 1.5f), BALANCED("dlss_balanced", 1, 1.724f), PERFORMANCE("dlss_performance", 0, 2f);

    /** Keeps the detail of the output size. NVIDIA suggests one level more, which was further from the full-size image. */
    val lodBias = -log2(ratio)

    companion object { fun of(key: String) = entries.find { it.key == key } }
}

/** DLSS cannot run any more. The effect goes on without it. */
internal class DlssFailure(reason: String) : IllegalStateException(reason)

/**
 * NVIDIA DLSS for the whole game: what the device must offer, and the runtime on it. Render thread only.
 * Only builds made with NVIDIA's SDK contain it. They bring its library, and a player can put a newer one in its place.
 */
internal object Dlss {
    private val log = LoggerFactory.getLogger("Livermorium")
    private const val LIBRARY = "nvngx_dlss.dll"
    private const val NVIDIA = 0x10de
    /** Where a player can put another version of the library. */
    private val own: Path = System.getProperty("livermorium.dlss")?.let(Path::of)?.toAbsolutePath()
        ?: FabricLoader.getInstance().gameDir.toAbsolutePath().resolve("livermorium")
    private var folder = own
    private val data: Path = FabricLoader.getInstance().gameDir.toAbsolutePath().resolve(".tmp/livermorium/dlss")
    private var required: FeatureSet? = null
    private var opened: VulkanDevice? = null
    /** Why DLSS cannot run, or null. */
    var problem: String? = "Not checked yet"
        private set

    val motion by lazy {
        compileShader("dlss-motion.frag", shaderc_fragment_shader,
            checkNotNull(javaClass.getResourceAsStream("dlss/motion.frag")).bufferedReader().use { it.readText() })
    }

    /** True in builds made with NVIDIA's SDK, which have to name NVIDIA. */
    val included by lazy { javaClass.getResource("/natives/windows/$LIBRARY") != null }

    /** Finds the library, and unpacks the one of this build on first use. */
    private fun library(): Path {
        if (Files.isRegularFile(own.resolve(LIBRARY))) return own.also { log.info("DLSS library from {}", own) }
        val hash = javaClass.getResourceAsStream("/natives/windows/nvngx_dlss.sha256")?.use { String(it.readNBytes(64)) }
        val packed = javaClass.getResourceAsStream("/natives/windows/$LIBRARY")
        if (hash == null || packed == null) error("$LIBRARY is missing in $own")
        val libraries = data.resolve("library")
        val target = libraries.resolve(hash.take(16))
        packed.use {
            if (Files.isRegularFile(target.resolve(LIBRARY))) return target
            val start = System.nanoTime()
            Files.createDirectories(target)
            // The library takes its name only once it is complete. Two clients may do this at once.
            val part = Files.createTempFile(target, "part-", ".tmp")
            try {
                Files.copy(it, part, StandardCopyOption.REPLACE_EXISTING)
                try { Files.move(part, target.resolve(LIBRARY), StandardCopyOption.ATOMIC_MOVE) } catch (e: java.io.IOException) {
                    if (!Files.isRegularFile(target.resolve(LIBRARY))) throw e
                }
            } finally { Files.deleteIfExists(part) }
            log.info("DLSS library unpacked in {} ms", (System.nanoTime() - start) / 1_000_000)
        }
        // Libraries of older versions of the mod. One that another client still uses stays.
        libraries.toFile().listFiles().orEmpty().filter { it.name.matches(Regex("[0-9a-f]{16}")) && it.name != target.fileName.toString() }.forEach {
            if (it.resolve(LIBRARY).delete()) it.delete()
        }
        return target
    }

    private fun reject(reason: String) {
        problem = reason.removePrefix("Error: ").take(160)
        required = null
        log.info("DLSS is unavailable: {}", problem)
    }

    private fun ask(instance: Long = 0, physical: Long = 0): Set<String>? {
        val answer = Native.dlssExtensions(folder.toString(), data.toString(), instance, physical)
        if (answer.startsWith("Error:")) return null.also { reject(answer) }
        return answer.split(' ').filterTo(LinkedHashSet()) { it.isNotEmpty() }
    }

    /** Called while the game creates its instance. Returns the extensions to add. */
    @JvmStatic fun instanceExtensions(available: Set<String>): Set<String> {
        if (!Client.isReady()) return emptySet()
        try {
            required = null
            // Ask the native side first, so that a build without DLSS says so.
            Files.createDirectories(data)
            val names = ask() ?: return emptySet()
            val missing = names - available
            if (missing.isNotEmpty()) {
                reject("The Vulkan driver has no ${missing.joinToString()}")
                return emptySet()
            }
            log.info("DLSS instance extensions {}", names)
            problem = null
            return names
        } catch (e: Exception) {
            reject(e.message ?: "Cannot check")
            return emptySet()
        }
    }

    /** Called before the game creates its device on [physical]. Returns what to enable there, if the device has it. */
    @JvmStatic fun deviceFeatures(physical: VkPhysicalDevice): FeatureSet? {
        if (problem != null) return null
        try {
            val vendor = MemoryStack.stackPush().use { stack ->
                VkPhysicalDeviceProperties.calloc(stack).also { VK10.vkGetPhysicalDeviceProperties(physical, it) }.vendorID()
            }
            // Other cards never need the library, so it stays packed.
            if (vendor != NVIDIA) return null.also { reject("It needs a GeForce RTX card") }
            folder = library()
            val names = ask(physical.instance.address(), physical.address()) ?: return null
            log.info("DLSS device extensions {}", names)
            return FeatureSet("Livermorium DLSS", names,
                setOf(VulkanFeature(VulkanFeatureSets.VK12_FEATURES_STRUCT, "bufferDeviceAddress"))).also { required = it }
        } catch (e: Exception) {
            reject(e.message ?: "Cannot check")
            return null
        }
    }

    private fun backend(device: GpuDevice) = (device as? DeviceAccess)?.livermoriumBackend() as? VulkanDevice

    fun available(device: GpuDevice): Boolean {
        val backend = backend(device)
        if (problem == null && (backend == null || required?.let { (backend as RayDeviceAccess).livermoriumFeatures().contains(it) } != true))
            reject(if (backend == null) "Vulkan is not in use" else "The Vulkan driver lacks an extension")
        return problem == null
    }

    /** The saved mode, or null when it is off or cannot run. */
    fun selected(device: GpuDevice) = DlssMode.of(Preferences.read("@fsr", "Off"))?.takeIf { WorldEffects.supportsDlss && available(device) }

    /** Starts NGX once per device. */
    fun open(device: GpuDevice) {
        val backend = checkNotNull(backend(device))
        if (opened === backend) return
        if (opened != null) Native.dlssClose()
        opened = null
        val start = System.nanoTime()
        val vk = backend.vkDevice()
        val physical = vk.physicalDevice
        verify(Native.dlssOpen(longArrayOf(VK.getFunctionProvider().getFunctionAddress("vkGetInstanceProcAddr"),
            physical.instance.address(), physical.address(), vk.address()), folder.toString(), data.toString()))
        opened = backend
        log.info("DLSS started in {} ms", (System.nanoTime() - start) / 1_000_000)
    }

    /** The device has finished all work and is about to be destroyed. */
    @JvmStatic fun closing(device: VulkanDevice) {
        if (opened !== device) return
        opened = null
        Native.dlssClose()
    }

    fun verify(answer: String): String {
        if (!answer.startsWith("Error:")) return answer
        reject(answer)
        throw DlssFailure(answer)
    }
}

/** DLSS on the finished world, before the HUD. It replaces antialiasing and upscaling. */
internal class DlssPass(private val canvas: Canvas, private var mode: DlssMode, private val motion: MotionImage, private val state: FrameState) {
    private val device = canvas.device
    private val backend = (device as DeviceAccess).livermoriumBackend() as VulkanDevice
    private lateinit var vectors: CompiledRenderPipeline
    private var moved: Image? = null
    private var output: PackImage? = null
    private var feature = 0L
    private var shape = LongArray(0)
    private var fresh = true
    private var last = 0L
    private var asked = 0 to 0
    private var answer = 0 to 0

    fun select(next: DlssMode) {
        if (mode == next) return
        mode = next
        asked = 0 to 0
        forget()
    }

    /** Returns the number of steps left. */
    fun build(): Int {
        if (::vectors.isInitialized) return 0
        Dlss.open(device)
        vectors = canvas.own(canvas.utility("dlss motion", Dlss.motion, GpuFormat.RG16_FLOAT))
        return 1
    }

    /** The world's size for an output size. */
    fun size(w: Int, h: Int): Pair<Int, Int> {
        if (mode == DlssMode.DLAA || w < SMALLEST || h < SMALLEST) return w to h
        if (asked != w to h) {
            val (bestW, bestH, minW, minH) = Dlss.verify(Native.dlssSizes(w, h, mode.quality)).split(' ').map { it.toInt() }
            // Even sizes only, see WorldEffects.renderWorld.
            answer = maxOf(bestW and 1.inv(), minW + (minW and 1)) to maxOf(bestH and 1.inv(), minH + (minH and 1))
            asked = w to h
        }
        return answer
    }

    fun forget() { fresh = true }

    private fun prepare(input: RenderTarget, w: Int, h: Int) {
        // Above the 8-bit formats the game keeps linear light.
        val linear = if ("FLOAT" in canvas.format.name) 1L else 0L
        val next = longArrayOf(input.width.toLong(), input.height.toLong(), w.toLong(), h.toLong(), mode.quality.toLong(), linear)
        if (feature != 0L && next.contentEquals(shape)) return
        release()
        moved = Image(device, "lv-dlss-motion", GpuFormat.RG16_FLOAT, input.width, input.height)
        output = PackImage(device, "lv-dlss", GpuFormat.RGBA16_FLOAT, w, h, 0, storage = true, clamp = true, blur = false)
        feature = Dlss.verify(Native.dlssCreate(Volumes.commands(device).address(), next)).toLong()
        shape = next
    }

    /** Draws [input] at the size [w] by [h] into [target]. Returns false when this size is too small for DLSS. */
    fun resolve(input: RenderTarget, target: GpuTextureView, w: Int, h: Int): Boolean {
        val source = motion.image ?: return false
        if (minOf(w, h, input.width, input.height) < SMALLEST || source.width != input.width || source.height != input.height) return false
        prepare(input, w, h)
        val moved = checkNotNull(moved)
        val output = checkNotNull(output)
        canvas.timed("lv/dlss motion") {
            canvas.blit("dlss motion", vectors, moved.view, GpuFormat.RG16_FLOAT, source.view, canvas.nearest, state.handDepth, 0f, 0f, 0f)
        }
        canvas.timed("lv/dlss") {
            val now = System.nanoTime()
            val jitter = WorldEffects.jitterPixels(input.width, input.height)
            val images = listOf(input.colorTextureView!!, input.depthTextureView!!, moved.view, output.view).flatMap {
                val view = it as VulkanGpuTextureView
                listOf(view.vkImageView(), view.texture().vkImage(), VulkanConst.toVk(view.texture().format).toLong())
            }.toLongArray()
            Dlss.verify(Native.dlssRun(feature, Volumes.commands(device).address(), images, floatArrayOf(jitter.first, jitter.second,
                ((now - last) / 1e6f).coerceIn(0.1f, 1000f), if (fresh || !motion.valid) 1f else 0f)))
            last = now
            fresh = false
            canvas.show("dlss output", target, output.view)
        }
        return true
    }

    fun release() {
        val old = feature
        feature = 0
        shape = LongArray(0)
        fresh = true
        // The last frames still use it.
        if (old != 0L) backend.createCommandEncoder().queueForDestroy { Native.dlssRelease(old) }
        moved?.close()
        moved = null
        output?.close()
        output = null
    }

    private companion object { const val SMALLEST = 32 }
}
