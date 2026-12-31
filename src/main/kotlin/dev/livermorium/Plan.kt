package dev.livermorium

import com.google.gson.Gson
import com.mojang.renderpearl.api.GpuFormat
import net.minecraft.core.registries.BuiltInRegistries
import net.minecraft.resources.Identifier
import net.minecraft.world.entity.EntityType
import net.minecraft.world.item.Item
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.block.state.properties.Property
import org.lwjgl.util.shaderc.Shaderc.*
import java.util.concurrent.Callable
import java.util.concurrent.ForkJoinPool

/** Binding of the per-frame uniform block. Samplers follow the terrain data. */
internal const val UNIFORM_BINDING = 0
internal const val TERRAIN_BINDING = 1
internal const val BLOCK_BINDING = 2

// Filled by Gson from the native planner. Property names are the wire format.
/** A resource and where a program expects it. */
internal class SamplerPlan(val name: String, val binding: Int)
/** A storage buffer of the pack, bound at 48 + [slot]. */
internal class StoragePlan(val slot: Int, val bytes: Int)
/** Fixed [groups], or zeros and a [scale] of the screen. */
internal class DispatchPlan(val local: IntArray, val groups: IntArray, val scale: FloatArray, val buffers: List<StoragePlan>)
/** With a [dispatch], [fragment] holds a compute program and [targets] the images it writes in place. */
internal class PassPlan(val geometry: String, val storage: List<StoragePlan>, val dispatch: DispatchPlan?, val name: String, val vertex: String, val fragment: String, val samplers: List<SamplerPlan>,
    val images: List<SamplerPlan>, val targets: List<Int>, val mipmaps: List<Int>, val flips: List<Int>,
    val blend: List<String>)
internal class ShadowPlan(val pass: PassPlan, val size: Int, val distance: Float)
/** One program and the kinds of [Use] it draws. */
internal class FeaturePlan(val uses: List<String>, val pass: PassPlan)
internal class BlockPlan(val id: Int, val name: String, val states: List<String>)
internal class ItemPlan(val id: Int, val name: String)
internal class BufferPlan(val index: Int, val format: String, val width: Int, val height: Int, val scale: FloatArray,
    val clear: Boolean) {
    /** Fixed size, or a part of the screen. */
    fun width(screen: Int) = if (width > 0) width else maxOf(1, (screen * scale[0]).toInt())
    fun height(screen: Int) = if (height > 0) height else maxOf(1, (screen * scale[1]).toInt())
}
/** A storage image of the pack. [depth] is zero for a 2D image. */
internal class ImagePlan(val name: String, val width: Int, val height: Int, val depth: Int, val format: String, val clear: Boolean)
internal class TexturePlan(val resource: String, val prefix: String, val path: String,
    val width: Int, val height: Int, val depth: Int, val format: String, val clamp: Boolean, val blur: Boolean) {
    fun decode(bytes: ByteArray): ByteArray {
        if (format.isEmpty()) return image(bytes)
        val stride = when (format) {
            "R8_UNORM" -> 1
            "RGBA8_UNORM" -> 4
            "RGB16_FLOAT" -> 6
            "RGBA16_FLOAT" -> 8
            else -> error("Unknown volume format")
        }
        val count = width * height * maxOf(1, depth)
        require(bytes.size == count * stride) { "Wrong byte count for $path" }
        if (stride != 6) return bytes
        // RenderPearl uses RGBA for an RGB half-float texture. Fill alpha with 1.0.
        return ByteArray(count * 8).also { rgba ->
            repeat(count) { i ->
                bytes.copyInto(rgba, i * 8, i * 6, i * 6 + 6)
                rgba[i * 8 + 7] = 0x3c
            }
        }
    }
}
internal class Plan(val id: Long, val gain: Float, val shadow: ShadowPlan?, val terrain: PassPlan?, val water: PassPlan?,
    val skyBasic: PassPlan?, val skyTextured: PassPlan?, val features: List<FeaturePlan>, val caster: PassPlan?,
    val casts: List<String>, val entities: List<ItemPlan>, val hidden: List<String>,
    val blocks: List<BlockPlan>, val items: List<ItemPlan>?, val passes: List<PassPlan>,
    val buffers: List<BufferPlan>, val textures: List<TexturePlan>, val images: List<ImagePlan>, val noise: Int, val sunRotation: Float,
    val notes: List<String>)

/** Validated SPIR-V. Compute programs also need [shared] bytes of workgroup memory. */
internal class Stage(val plan: PassPlan, val vertex: ByteArray, val fragment: ByteArray, val shared: Int = 0, val geometry: ByteArray? = null)

/** A plan with validated SPIR-V. Owns the native uniform layout until [close]. */
internal class Prepared(val plan: Plan, val shadow: Stage?, val terrain: Stage?, val water: Stage?,
    val skyBasic: Stage?, val skyTextured: Stage?, val features: Map<String, Stage>, val caster: Stage?, val passes: List<Stage>,
    val images: Map<TexturePlan, ByteArray>, val notes: List<String>, private val rays: Boolean) : AutoCloseable {
    /** Whether the pack draws this sky. The End has no untextured part. */
    fun draws(sky: SkyFrame) = skyTextured != null && (sky.end || skyBasic != null)
    fun sky(textured: Boolean) = if (textured) skyTextured else skyBasic

    /** Every program, the ones that draw into the frame first. */
    val stages = passes + features.values + listOfNotNull(shadow, caster, terrain, water, skyBasic, skyTextured)
    private val featureStages = features.values.toSet()
    fun isCamera(stage: Stage) = stage === terrain || stage === water
    fun isSky(stage: Stage) = stage === skyBasic || stage === skyTextured
    fun isFeature(stage: Stage) = stage in featureStages || stage === caster
    /** Runs over the finished world. */
    fun isLate(stage: Stage) = stage.plan.name.startsWith("composite") || stage.plan.name == "final"
    /** Name in the timings. A water fallback can use the same program as the opaque terrain. */
    fun label(stage: Stage) = if (stage === water && stage.plan.name == terrain?.plan?.name) "water (${stage.plan.name})" else stage.plan.name

    /** Formats of the color buffers. */
    val formats by lazy { plan.buffers.associate { it.index to GpuFormat.valueOf(it.format) } }

    /** Pack id per block state, or -1. Needs the game's registries. */
    val blockIds by lazy {
        val ids = blockIds(plan.blocks)
        // The ray programs and their pack also need the light level, which the game already knows.
        if (rays) for (i in ids.indices) ids[i] = maxOf(ids[i], 0) or ((Block.stateById(i).lightEmission) shl 8)
        ids
    }
    /** What the terrain shaders read: the id in the low 24 bits, the block's own light level above. */
    val blockTable by lazy {
        IntArray(blockIds.size) { (blockIds[it] and 0xffffff) or (Block.stateById(it).lightEmission shl 24) }
    }
    val itemIds by lazy {
        plan.items?.let { entries ->
            val ids = HashMap<Item, Int>()
            for (entry in entries) {
                val name = Identifier.tryParse(entry.name) ?: continue
                val item = BuiltInRegistries.ITEM.getOptional(name).orElse(null) ?: continue
                ids.putIfAbsent(item, entry.id)
            }
            ids
        }
    }
    val entityIds by lazy {
        val ids = HashMap<EntityType<*>, Int>()
        for (entry in plan.entities) {
            val name = Identifier.tryParse(entry.name) ?: continue
            BuiltInRegistries.ENTITY_TYPE.getOptional(name).ifPresent { ids.putIfAbsent(it, entry.id) }
        }
        ids
    }
    /** Packs may give the player's own model an id of its own. */
    val playerId by lazy { plan.entities.firstOrNull { it.name.removePrefix("minecraft:") == "current_player" }?.id }
    val names get() = listOfNotNull(shadow).plus(passes).map { it.plan.name }
    override fun close() = Native.release(plan.id)
}

private fun stage(pass: PassPlan, terrain: Boolean): Stage {
    var fragment = 1L shl UNIFORM_BINDING
    (pass.samplers + pass.images).forEach { fragment = fragment or (1L shl it.binding) }
    pass.dispatch?.let { d ->
        for (i in pass.targets.indices) fragment = fragment or (1L shl (32 + i))
        for (ssbo in d.buffers) fragment = fragment or (1L shl (48 + ssbo.slot))
        val code = compileShader(pass.name, shaderc_compute_shader, pass.fragment)
        val limits = d.local + d.buffers.flatMap { listOf(48 + it.slot, it.bytes) }
        val verdict = Native.validateCompute(code, fragment, limits)
        check(verdict.startsWith("valid ")) { "${pass.name}: ${verdict.removePrefix("Error: ")}" }
        return Stage(pass, byteArrayOf(), code, verdict.removePrefix("valid ").toInt())
    }
    val sizes = IntArray(8)
    for (buffer in pass.storage) {
        sizes[buffer.slot] = buffer.bytes
        fragment = fragment or (1L shl (48 + buffer.slot))
    }
    // A sampler may appear in either stage, terrain data only in vertex stages that decode it.
    val vertex = if (terrain) fragment or (1L shl TERRAIN_BINDING) or (1L shl BLOCK_BINDING) else fragment
    fun compile(extension: String, kind: Int, source: String, bindings: Long): ByteArray {
        val name = "${pass.name}.$extension"
        val code = compileShader(name, kind, source)
        val model = when (kind) {
            shaderc_vertex_shader -> 0
            shaderc_geometry_shader -> 3
            else -> 4
        }
        val verdict = Native.validateRaster(code, bindings, model, sizes)
        check(verdict == "valid") { "$name: ${verdict.removePrefix("Error: ")}" }
        return code
    }
    return Stage(pass, compile("vert", shaderc_vertex_shader, pass.vertex, vertex),
        compile("frag", shaderc_fragment_shader, pass.fragment, fragment),
        geometry = pass.geometry.takeIf { it.isNotEmpty() }?.let { compile("geom", shaderc_geometry_shader, it, fragment) })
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

private fun blockIds(blocks: List<BlockPlan>): IntArray {
    val ids = IntArray(Block.BLOCK_STATE_REGISTRY.size()) { -1 }
    for (entry in blocks) {
        val name = Identifier.tryParse(entry.name) ?: continue
        val block = BuiltInRegistries.BLOCK.getOptional(name).orElse(null) ?: continue
        for (state in block.stateDefinition.possibleStates) {
            val matches = entry.states.all { rule ->
                val (key, value) = rule.split('=', limit = 2)
                val property = block.stateDefinition.getProperty(key)
                property != null && name(state, property) == value
            }
            // The first entry that names a state wins.
            val index = Block.BLOCK_STATE_REGISTRY.getId(state)
            if (matches && index in ids.indices && ids[index] < 0) ids[index] = entry.id
        }
    }
    return ids
}

private fun <T : Comparable<T>> name(state: BlockState, property: Property<T>) = property.getName(state.getValue(property))

/** Plan, compile and validate off the rendering thread. */
internal fun prepare(request: String): Prepared {
    val text = Native.plan(request)
    require(!text.startsWith("Error:")) { text }
    val plan = Gson().fromJson(text, Plan::class.java)
    try {
        val tasks = ForkJoinPool.commonPool().invokeAll(
            (listOf(plan.shadow?.pass, plan.terrain, plan.water, plan.skyBasic, plan.skyTextured, plan.caster) +
                plan.features.map { it.pass }).map { Callable { it?.let { pass -> stage(pass, true) } } } +
                plan.passes.map { Callable { stage(it, false) } })
        fun result(index: Int) =
            try { tasks[index].get() } catch (e: java.util.concurrent.ExecutionException) { throw e.cause ?: e }
        val shadow = result(0)
        val notes = plan.notes.toMutableList()
        // Without a working terrain or sky program the game keeps drawing its own.
        fun optional(index: Int, name: String?) = try { result(index) } catch (e: IllegalStateException) {
            notes += "$name: ${e.message.orEmpty().lineSequence().first().take(200)}"
            null
        }
        val terrain = optional(1, plan.terrain?.name)
        val water = optional(2, plan.water?.name)?.takeIf { terrain != null }
        val skyBasic = optional(3, plan.skyBasic?.name)
        val skyTextured = optional(4, plan.skyTextured?.name)
        val caster = optional(5, "shadows of entities")?.takeIf { shadow != null }
        val features = HashMap<String, Stage>()
        plan.features.forEachIndexed { i, feature ->
            optional(6 + i, feature.pass.name)?.let { stage -> feature.uses.forEach { features[it] = stage } }
        }
        val source = request.substringBefore('\u001f').removePrefix("zip:")
        return Prepared(plan, shadow, terrain, water, skyBasic, skyTextured, features, caster,
            List(plan.passes.size) { checkNotNull(result(it + 6 + plan.features.size)) },
            plan.textures.associateWith { it.decode(Native.asset(source, it.path)) }, notes,
            source.substringBefore('\u001f') == Preferences.RTX)
    } catch (e: Throwable) {
        Native.release(plan.id)
        throw e
    }
}
