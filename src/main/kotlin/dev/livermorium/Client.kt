package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.PauseScreen
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.network.chat.Component
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.shaderc.Shaderc.*
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.FutureTask

class Livermorium : ClientModInitializer {
    override fun onInitializeClient() = Client.start()
}

internal fun compileDiagnosticShader() = compileShader("lv.frag", shaderc_fragment_shader,
    "#version 450\nlayout(location=0) out vec4 c; void main(){ c=vec4(1.0); }")

/** The compiler follows nested expressions on its thread's stack. The planner bounds how deep they get. */
private const val COMPILER_STACK = 64L shl 20

internal fun compileShader(name: String, stage: Int, source: String): ByteArray {
    val task = FutureTask { compile(name, stage, source) }
    Thread(null, task, "Livermorium shader compiler", COMPILER_STACK).apply { isDaemon = true }.start()
    return try { task.get() } catch (e: ExecutionException) { throw e.cause ?: e }
}

private fun compile(name: String, stage: Int, source: String): ByteArray {
    val compiler = shaderc_compiler_initialize()
    check(compiler != 0L)
    // Whole programs can exceed the native stack that string arguments are copied to.
    val options = shaderc_compile_options_initialize()
    val text = MemoryUtil.memUTF8(source, false)
    val label = MemoryUtil.memUTF8(name)
    val entry = MemoryUtil.memUTF8("main")
    try {
        check(options != 0L)
        shaderc_compile_options_set_target_env(options, shaderc_target_env_vulkan,
            if (stage == shaderc_compute_shader) shaderc_env_version_vulkan_1_2 else shaderc_env_version_vulkan_1_1)
        val spv = shaderc_compile_into_spv(compiler, text, stage, label, entry, options)
        check(spv != 0L)
        try {
            check(shaderc_result_get_compilation_status(spv) == shaderc_compilation_status_success) {
                val message = shaderc_result_get_error_message(spv).orEmpty()
                val line = Regex(":(\\d+): error").find(message)?.groupValues?.get(1)?.toInt()
                message.trim() + line?.let { " near: " + source.lines().getOrNull(it - 1)?.trim()?.take(160) }.orEmpty()
            }
            val buffer = checkNotNull(shaderc_result_get_bytes(spv))
            val bytes = ByteArray(buffer.remaining())
            buffer.get(bytes)
            return bytes
        } finally { shaderc_result_release(spv) }
    } finally {
        if (options != 0L) shaderc_compile_options_release(options)
        shaderc_compiler_release(compiler)
        listOf(text, label, entry).forEach { MemoryUtil.memFree(it) }
    }
}

object Client {
    private val log = LoggerFactory.getLogger("Livermorium")
    private val loader = FabricLoader.getInstance()
    private val config = loader.configDir.resolve("livermorium.properties")
    val version: String = loader.getModContainer("livermorium").orElse(null)?.metadata?.version?.friendlyString ?: "?"
    private var active = false
    private var ready = false
    private var toggleHeld = false
    private var monitorHeld = false
    private var width = -1
    private var height = -1
    private var last = 0L
    private val samples = LongArray(60)
    private var count = 0
    private val invalidate = java.util.concurrent.atomic.AtomicBoolean(true)
    private var scan: CompletableFuture<Component>? = null
    private var saved = false
    /** The overlay shows pass times, so it measures them too. */
    val timing get() = saved || GpuMonitor.shown
    var stats = "Timing off"
        private set
    var result: Component = ui("idle")
        private set

    fun start() {
        saved = runCatching { Files.readString(config).trim() == "timing=true" }.getOrDefault(false)
        ready = runCatching { Native.load(loader.gameDir.resolve(".tmp/livermorium")) }
            .onFailure { log.error("Native engine unavailable", it) }.isSuccess
        if (ready) Preferences.restore()
        active = true
        if (!ready) result = ui("native")
        log.info("Livermorium {} | native={}", version, ready)
    }

    fun isReady() = ready

    fun toggle() {
        val next = !saved
        runCatching {
            Files.createDirectories(config.parent)
            Files.writeString(config, "timing=$next\n")
            saved = next
            invalidate.set(true)
        }.onFailure { result = ui("save_error") }
    }

    fun openFromMenu(window: Long): Boolean {
        if (!active) return false
        val mc = Minecraft.getInstance()
        if (window != mc.window.handle() || !mc.isWindowActive || mc.gui.overlay() != null) return false
        val parent = mc.gui.screen()
        if (parent !is TitleScreen && parent !is PauseScreen) return false
        mc.gui.setScreen(Settings(parent))
        return true
    }

    var frameMs = 0f
        private set
    private var sampleStart = 0L
    private var frames = 0

    fun frame() {
        if (!active) return
        val mc = Minecraft.getInstance()
        val time = System.nanoTime()
        if (mc.level == null || time - sampleStart >= 500_000_000L) {
            frameMs = if (frames > 0 && time - sampleStart < 2_000_000_000L)
                (time - sampleStart) / (frames * 1e6f) else 0f
            frames = 0
            sampleStart = time
        }
        if (mc.level != null) frames++
        val gameplay = mc.isWindowActive && mc.gui.overlay() == null && mc.gui.screen() == null
        if (Controls.settings.consumeClick() && gameplay) mc.gui.setScreen(Settings(null))
        val monitor = Controls.monitor.consumeClick() && !monitorHeld
        while (Controls.monitor.consumeClick()) { /* coalesce buffered repeats */ }
        monitorHeld = Controls.monitor.isDown
        if (monitor && gameplay && ready && mc.level != null) GpuMonitor.toggle()
        // Ignore keyboard repeat, but keep quick presses released between frames.
        val toggle = Controls.toggle.consumeClick() && !toggleHeld
        while (Controls.toggle.consumeClick()) { /* coalesce buffered repeats */ }
        toggleHeld = Controls.toggle.isDown
        if (toggle && gameplay && ready && mc.level != null && mc.gui.screen() == null) {
            WorldEffects.pause()
            val name = effectName(WorldEffects.selected)
            mc.gui.hud.setOverlayMessage(when {
                WorldEffects.selected == "Off" && Controls.settings.isUnbound -> ui("bind_settings")
                WorldEffects.selected == "Off" -> ui("choose", Controls.settings.translatedKeyMessage)
                WorldEffects.paused -> ui("off", name)
                else -> ui("on", name)
            }, false)
        }
        scan?.let {
            if (it.isDone) {
                result = it.join()
                scan = null
            }
        }
        if (!ready) return
        val w = mc.window.width
        val h = mc.window.height
        if (invalidate.get() || w != width || h != height) {
            invalidate.set(false)
            width = w
            height = h
            last = 0
            count = 0
            stats = Native.submit(w, h, true, longArrayOf())
            RenderSystem.tryGetDevice()?.deviceInfo?.let {
                log.info("{} | {} | {} | {} | {}", it.backendName(), it.name(), it.driverInfo(), it.features(), stats)
            }
        }
        if (!timing || w <= 0 || h <= 0) return
        val now = System.nanoTime()
        if (last != 0L) samples[count++] = now - last
        last = now
        if (count == samples.size) {
            stats = Native.submit(w, h, false, samples)
            count = 0
        }
    }

    fun reload(future: CompletableFuture<Void>) {
        future.whenComplete { _, _ ->
            invalidate.set(true)
            WorldEffects.reload()
        }
    }

    fun openFolder() {
        runCatching { com.mojang.blaze3d.Blaze3D.openPath(Files.createDirectories(Preferences.folder)) }
            .onFailure {
                log.warn("Cannot open shaderpacks", it)
                result = ui("folder_error")
            }
    }

    fun install(files: List<java.nio.file.Path>) {
        if (!ready || scan != null) return
        val source = files.singleOrNull()
        if (source == null) {
            result = ui("single")
            return
        }
        result = ui("scanning")
        scan = CompletableFuture.supplyAsync<Component> {
            ui(importPack(source, Preferences.folder))
        }.exceptionally {
            log.warn("Cannot install shader pack", it)
            ui("install_error")
        }
    }

    fun inspect() {
        if (!ready || scan != null) return
        val folder = Preferences.folder
        result = ui("scanning")
        scan = CompletableFuture.supplyAsync<Component> {
            Files.createDirectories(folder)
            var failures = 0
            val total = Files.list(folder).use { paths ->
                paths.filter { it.fileName.toString().endsWith(".zip", true) && Files.isRegularFile(it) }
                    .limit(32).map { path ->
                        val report = Native.inspect(path.toAbsolutePath().toString())
                        if (report.startsWith("Error:")) failures++
                        log.info("Pack {} | {}", path.fileName, report.replace(Regex("[\\p{Cntrl}]"), " "))
                        1
                    }.toList().size
            }
            ui("scanned", total, failures)
        }.exceptionally {
            log.error("Scan failed", it)
            ui("scan_error")
        }
    }

    fun probe(): String {
        RenderSystem.assertOnRenderThread()
        RaySupport.clearMetrics()
        if (!ready) return result.string
        val report = runCatching {
            val backend = (RenderSystem.getDevice() as? DeviceAccess)?.livermoriumBackend()
            val device = backend as? VulkanDevice ?: error("Vulkan backend unavailable")
            val vk = device.vkDevice()
            val physical = vk.physicalDevice
            val module = Native.probe(longArrayOf(vk.address(), physical.address(),
                physical.capabilities.vkGetPhysicalDeviceMemoryProperties,
                vk.capabilities.vkCreateShaderModule, vk.capabilities.vkDestroyShaderModule), compileDiagnosticShader())
            if (module.startsWith("Error:") || RaySupport.check(device) != RaySupport.State.ENABLED) module
            else RaySupport.test(device) + " | " + module
        }.onFailure { log.warn("Vulkan probe failed", it) }.getOrElse { it.message ?: "Probe failed" }
        log.info("Vulkan probe | {}", report)
        result = if (report.startsWith("Ray Query [")) ui("ray.passed", report.substringAfter(" | "))
            else Component.literal(report)
        return report
    }

    fun stop() {
        active = false
        scan?.cancel(false)
        if (ready) Native.stop()
        ready = false
    }
}
