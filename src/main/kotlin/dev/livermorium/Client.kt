package dev.livermorium

import com.mojang.blaze3d.platform.InputConstants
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

class Livermorium : ClientModInitializer {
    override fun onInitializeClient() = Client.start()
}

internal fun compileDiagnosticShader() = compileShader("lv.frag", shaderc_fragment_shader,
    "#version 450\nlayout(location=0) out vec4 c; void main(){ c=vec4(1.0); }")

internal fun compileShader(name: String, stage: Int, source: String): ByteArray {
    val compiler = shaderc_compiler_initialize()
    check(compiler != 0L)
    // Whole programs can exceed the native stack that string arguments are copied to.
    val text = MemoryUtil.memUTF8(source, false)
    val label = MemoryUtil.memUTF8(name)
    val entry = MemoryUtil.memUTF8("main")
    try {
        val spv = shaderc_compile_into_spv(compiler, text, stage, label, entry, 0L)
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
        shaderc_compiler_release(compiler)
        listOf(text, label, entry).forEach { MemoryUtil.memFree(it) }
    }
}

object Client {
    private val log = LoggerFactory.getLogger("Livermorium")
    private val loader = FabricLoader.getInstance()
    private val config = loader.configDir.resolve("livermorium.properties")
    private var active = false
    private var ready = false
    private var pressed = false
    private var pausePressed = false
    private var width = -1
    private var height = -1
    private var last = 0L
    private val samples = LongArray(60)
    private var count = 0
    private val invalidate = java.util.concurrent.atomic.AtomicBoolean(true)
    private var scan: CompletableFuture<String>? = null
    var timing = false
        private set
    var stats = "Timing off"
        private set
    var result = "No tests run"
        private set

    fun start() {
        timing = runCatching { Files.readString(config).trim() == "timing=true" }.getOrDefault(false)
        ready = runCatching { Native.load(loader.gameDir.resolve(".tmp/livermorium")) }
            .onFailure { log.error("Native engine unavailable", it) }.isSuccess
        if (ready) Preferences.restore()
        active = true
        if (!ready) result = "Native library unavailable (see log)"
        log.info("Livermorium 0.2.0 | native={} | F9 settings | F8 effect on or off", ready)
    }

    fun isReady() = ready

    fun toggle() {
        val next = !timing
        runCatching {
            Files.createDirectories(config.parent)
            Files.writeString(config, "timing=$next\n")
            timing = next
            invalidate.set(true)
        }.onFailure { result = "Cannot save settings" }
    }

    fun frame() {
        if (!active) return
        val mc = Minecraft.getInstance()
        val down = mc.isWindowActive && InputConstants.isKeyDown(InputConstants.KEY_F9)
        if (down && !pressed && mc.gui.overlay() == null) {
            val parent = mc.gui.screen()
            if (parent == null || parent is TitleScreen || parent is PauseScreen) {
                mc.gui.setScreen(Settings(parent))
            }
        }
        pressed = down
        val pause = mc.isWindowActive && InputConstants.isKeyDown(InputConstants.KEY_F8)
        if (pause && !pausePressed && ready && mc.level != null && mc.gui.screen() == null) {
            WorldEffects.pause()
            val name = Preferences.label(WorldEffects.selected)
            mc.gui.hud.setOverlayMessage(Component.literal(when {
                WorldEffects.selected == "Off" -> "No effect selected. Press F9 to choose one"
                WorldEffects.paused -> "$name off"
                else -> "$name on"
            }), false)
        }
        pausePressed = pause
        scan?.let {
            if (it.isDone) {
                result = it.getNow("Scan failed")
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
                result = "Cannot open shaderpacks"
            }
    }

    fun inspect() {
        if (!ready || scan != null) return
        val folder = Preferences.folder
        result = "Scanning..."
        scan = CompletableFuture.supplyAsync {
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
            "Scanned $total ZIPs | $failures errors (see log)"
        }.exceptionally {
            log.error("Scan failed", it)
            "Scan failed (see log)"
        }
    }

    fun probe() {
        if (!ready) return
        result = runCatching {
            val backend = (RenderSystem.getDevice() as? DeviceAccess)?.livermoriumBackend()
            val vk = (backend as? VulkanDevice)?.vkDevice() ?: error("Vulkan backend unavailable")
            val physical = vk.physicalDevice
            Native.probe(longArrayOf(vk.address(), physical.address(),
                physical.capabilities.vkGetPhysicalDeviceMemoryProperties,
                vk.capabilities.vkCreateShaderModule, vk.capabilities.vkDestroyShaderModule), compileDiagnosticShader())
        }.onFailure { log.warn("Vulkan probe failed", it) }.getOrElse { it.message ?: "Probe failed" }
        log.info("Vulkan probe | {}", result)
    }

    fun stop() {
        active = false
        scan?.cancel(false)
        if (ready) Native.stop()
        ready = false
    }
}
