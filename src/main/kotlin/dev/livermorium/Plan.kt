package dev.livermorium

import com.google.gson.Gson
import org.lwjgl.util.shaderc.Shaderc.*
import java.util.concurrent.Callable
import java.util.concurrent.ForkJoinPool

/** Binding of the per-frame uniform block. Samplers follow the terrain faces. */
internal const val UNIFORM_BINDING = 0
internal const val TERRAIN_BINDING = 1

// Filled by Gson from the native planner. Property names are the wire format.
internal class SamplerPlan(val name: String, val binding: Int)
internal class PassPlan(val name: String, val vertex: String, val fragment: String, val samplers: List<SamplerPlan>,
    val targets: List<Int>, val mipmaps: List<Int>, val flips: List<Int>)
internal class ShadowPlan(val pass: PassPlan, val size: Int, val distance: Float)
internal class BufferPlan(val index: Int, val format: String, val clear: Boolean)
internal class TexturePlan(val resource: String, val prefix: String, val path: String)
internal class Plan(val id: Long, val gain: Float, val shadow: ShadowPlan?, val passes: List<PassPlan>,
    val buffers: List<BufferPlan>, val textures: List<TexturePlan>, val noise: Int, val sunRotation: Float,
    val notes: List<String>)

internal class Stage(val plan: PassPlan, val vertex: ByteArray, val fragment: ByteArray)

/** A plan with validated SPIR-V. Owns the native uniform layout until [close]. */
internal class Prepared(val plan: Plan, val shadow: Stage?, val passes: List<Stage>, val images: Map<TexturePlan, ByteArray>) :
    AutoCloseable {
    val names get() = listOfNotNull(shadow).plus(passes).map { it.plan.name }
    override fun close() = Native.release(plan.id)
}

private fun stage(pass: PassPlan, terrain: Boolean): Stage {
    var fragment = 1L shl UNIFORM_BINDING
    pass.samplers.forEach { fragment = fragment or (1L shl it.binding) }
    // A sampler may appear in either stage, the terrain faces only in the shadow vertex stage.
    val vertex = if (terrain) fragment or (1L shl TERRAIN_BINDING) else fragment
    fun compile(extension: String, kind: Int, source: String, bindings: Long): ByteArray {
        val name = "${pass.name}.$extension"
        val code = compileShader(name, kind, source)
        val verdict = Native.validate(code, bindings)
        check(verdict == "valid") { "$name: ${verdict.removePrefix("Error: ")}" }
        return code
    }
    return Stage(pass, compile("vert", shaderc_vertex_shader, pass.vertex, vertex),
        compile("frag", shaderc_fragment_shader, pass.fragment, fragment))
}

/** Bound the decoded size before any image decoder sees pack bytes. */
private fun image(bytes: ByteArray): ByteArray {
    require(bytes.size > 24) { "Invalid pack image" }
    val header = java.nio.ByteBuffer.wrap(bytes)
    require(header.getLong(0) == -0x76afb1b8f2f5e5f6L && header.getInt(16) in 1..4096 && header.getInt(20) in 1..4096) {
        "Pack images must be PNG files up to 4096x4096"
    }
    return bytes
}

/** Plan, compile and validate off the rendering thread. */
internal fun prepare(request: String): Prepared {
    val text = Native.plan(request)
    require(!text.startsWith("Error:")) { text }
    val plan = Gson().fromJson(text, Plan::class.java)
    try {
        val tasks = ForkJoinPool.commonPool().invokeAll(
            listOfNotNull(plan.shadow?.pass).map { Callable { stage(it, true) } } +
                plan.passes.map { Callable { stage(it, false) } })
        val stages = tasks.map { task ->
            try { task.get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        }
        val shadow = stages.firstOrNull().takeIf { plan.shadow != null }
        val source = request.substringBefore('\u001f').removePrefix("zip:")
        return Prepared(plan, shadow, if (shadow == null) stages else stages.drop(1),
            plan.textures.associateWith { image(Native.asset(source, it.path)) })
    } catch (e: Throwable) {
        Native.release(plan.id)
        throw e
    }
}
