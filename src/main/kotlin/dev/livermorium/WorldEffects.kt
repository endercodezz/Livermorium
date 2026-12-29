package dev.livermorium

import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.pipeline.TextureTarget
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.systems.TimerQuery
import com.mojang.renderpearl.api.GpuFormat
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.*
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline.CreateInfo
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuTexture
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import dev.livermorium.mixin.DeviceAccess
import org.lwjgl.system.MemoryStack
import org.lwjgl.system.MemoryUtil
import org.lwjgl.util.shaderc.Shaderc.*
import org.lwjgl.vulkan.VK10
import org.lwjgl.vulkan.VkPhysicalDeviceProperties
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicBoolean

private const val VERTEX = """#version 450
void main() {
    vec2 p = vec2((gl_VertexIndex << 1) & 2, gl_VertexIndex & 2);
    gl_Position = vec4(p * 2.0 - 1.0, 0.0, 1.0);
}"""

internal data class Stage(val name: String, val target: Int, val code: ByteArray)

internal fun prepare(source: String): List<Stage> {
    val plan = Native.plan(source)
    require(!plan.startsWith("Error:")) { plan }
    return plan.split('\u001e').map { record ->
        val (name, index, glsl) = record.split('\n', limit = 3)
        Stage(name, index.toInt(), compileShader("$name.frag", shaderc_fragment_shader, glsl))
    }
}

private fun module(device: GpuDevice, name: String, type: ShaderType, bytes: ByteArray): SpvModule {
    val buffer = MemoryUtil.memAlloc(bytes.size).put(bytes).flip()
    return try {
        // SPIRVModule.close owns this allocation after successful validation.
        device.createSpvModule(name, buffer, type, "main")
    } catch (e: Throwable) {
        MemoryUtil.memFree(buffer)
        throw e
    }
}

private class Chain(val device: GpuDevice, val format: GpuFormat, val stages: List<Stage>) : AutoCloseable {
    private val layout = RenderPassLayout.simple("Livermorium", format, 1)
    private val pipelines = mutableListOf<CompiledRenderPipeline>()
    private val targets = mutableListOf<TextureTarget>()
    private var timer: TimerQuery? = null
    private val period = MemoryStack.stackPush().use { stack ->
        val physical = ((device as DeviceAccess).livermoriumBackend() as VulkanDevice).vkDevice().physicalDevice
        val props = VkPhysicalDeviceProperties.malloc(stack)
        VK10.vkGetPhysicalDeviceProperties(physical, props)
        props.limits().timestampPeriod()
    }

    fun build() {
        val uniforms = listOf("colortex0", "depthtex0").mapIndexed { index, name ->
            CreateInfo.Uniform(name, 0, index, UniformType.COMBINED_IMAGE_SAMPLER, null)
        }
        module(device, "lv.vert", ShaderType.VERTEX, compileShader("lv.vert", shaderc_vertex_shader, VERTEX)).use { vertex ->
            for (stage in stages) {
                module(device, stage.name, ShaderType.FRAGMENT, stage.code).use { fragment ->
                    val info = CreateInfo("livermorium/" + stage.name, listOf(vertex, fragment),
                        emptyList(), emptyList(), uniforms, 16, null, PolygonMode.FILL, false,
                        listOf(ColorTargetState.DEFAULT), PrimitiveTopology.TRIANGLES, layout.subpass(0))
                    pipelines += checkNotNull(device.compilePipeline(info).finishCompile())
                }
            }
        }
    }

    fun draw(main: RenderTarget, strength: Float): Float? {
        val w = main.width
        val h = main.height
        if (targets.isEmpty() || targets[0].width != w || targets[0].height != h) {
            targets.forEach { it.destroyBuffers() }
            targets.clear()
            repeat(minOf(2, stages.size)) { targets += TextureTarget("livermorium-$it", w, h, format, null) }
        }
        val sampler = RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST)
        val encoder = device.createCommandEncoder()
        if (Client.timing && timer == null) timer = TimerQuery()
        val profile = timer?.takeIf { Client.timing && it.status == TimerQuery.Status.NOT_RECORDING }
        val time = profile?.get()?.let { it * period / 1_000_000f }
        profile?.beginProfile()
        try {
            MemoryStack.stackPush().use { stack ->
                val constants = stack.malloc(16).putFloat(w.toFloat()).putFloat(h.toFloat())
                    .putFloat((System.nanoTime() % 3600000000000L) / 1e9f).putFloat(strength).flip()
                var input = main
                for ((i, stage) in stages.withIndex()) {
                    val output = targets[stage.target]
                    check(output !== input)
                    encoder.createRenderPass({ "Livermorium " + stage.name }, layout, output.colorTextureView!!).use { pass ->
                        pass.setPipeline(pipelines[i])
                        pass.setUniform("colortex0", input.colorTextureView!!, sampler)
                        pass.setUniform("depthtex0", main.depthTextureView!!, sampler)
                        pass.pushConstants(constants)
                        pass.draw(3, 1, 0, 0)
                    }
                    input = output
                }
                main.copyColorFrom(input)
            }
        } finally { profile?.endProfile() }
        return time
    }

    override fun close() {
        timer?.close()
        targets.forEach { it.destroyBuffers() }
        pipelines.forEach { it.close() }
    }
}

object WorldEffects {
    private val log = LoggerFactory.getLogger("Livermorium")
    private val dirty = AtomicBoolean()
    private var pending: CompletableFuture<List<Stage>>? = null
    private var stages: List<Stage>? = null
    private var chain: Chain? = null
    var selected = "Off"
        private set
    var status = "Off"
        private set
    var strength = 1f
    var gpuMs = 0f
        private set

    fun choose(name: String) {
        selected = name
        dirty.set(true)
    }

    fun reload() = dirty.set(true)

    fun close() {
        pending?.cancel(false)
        pending = null
        stages = null
        chain?.close()
        chain = null
        gpuMs = 0f
    }

    fun render(main: RenderTarget) {
        try {
            if (dirty.getAndSet(false)) {
                close()
                status = if (selected == "Off") "Off" else "Preparing"
                val source = selected
                if (source != "Off") pending = CompletableFuture.supplyAsync { prepare(source) }
            }
            pending?.let {
                if (!it.isDone) return
                stages = it.join()
                pending = null
            }
            val plan = stages ?: return
            if (main.width <= 0 || main.height <= 0) return
            val device = RenderSystem.getDevice()
            val color = checkNotNull(main.colorTexture)
            val required = GpuTexture.USAGE_COPY_DST or GpuTexture.USAGE_TEXTURE_BINDING
            require(color.usage() and required == required && main.depthTexture!!.usage() and GpuTexture.USAGE_TEXTURE_BINDING != 0)
            if (chain?.device !== device || chain?.format != color.format) {
                chain?.close()
                chain = null
                require((device as? DeviceAccess)?.livermoriumBackend() is VulkanDevice) { "Vulkan required" }
                chain = Chain(device, color.format, plan)
                chain!!.build()
                status = "Active: " + plan.joinToString(" > ") { it.name }
                log.info("World effects {} | {} | {}", selected, color.format, status)
            }
            chain!!.draw(main, strength)?.let { gpuMs = it }
        } catch (e: Throwable) {
            close()
            status = (e.cause ?: e).message.orEmpty().lineSequence().first().take(70)
            log.error("Effect disabled, retaining vanilla output", e)
        }
    }
}
