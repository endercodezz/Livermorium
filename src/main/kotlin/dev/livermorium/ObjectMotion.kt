package dev.livermorium

import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import dev.livermorium.mixin.StagedDrawAccess
import org.joml.Quaternionf
import org.joml.Vector3f
import org.lwjgl.system.MemoryUtil
import java.nio.ByteBuffer
import java.util.IdentityHashMap

/** Bounds the copies. Objects beyond it have unknown motion. */
private const val MAX_VERTICES = 1 shl 20

/** Positions of two frames, matched by key. Not thread safe. */
internal class VertexHistory(private val limit: Int = MAX_VERTICES) {
    private class Range(val start: Int, val count: Int)
    private class Frame {
        var positions = FloatArray(0)
        val ranges = LinkedHashMap<Any, Range>()
        var vertices = 0
    }

    private var current = Frame()
    private var last = Frame()
    /** Three numbers for each vertex of the current frame. */
    val positions get() = current.positions

    fun begin() {
        last = current.also { current = last }
        current.ranges.clear()
        current.vertices = 0
    }

    /** Room for [count] vertices as an index into [positions], or -1 when there is none or the key is taken. */
    fun add(key: Any, count: Int): Int {
        val frame = current
        if (count <= 0 || count > limit - frame.vertices || frame.ranges.putIfAbsent(key, Range(frame.vertices, count)) != null) return -1
        val start = frame.vertices * 3
        frame.vertices += count
        val needed = frame.vertices * 3
        if (needed > frame.positions.size) frame.positions = frame.positions.copyOf(maxOf(needed, minOf(frame.positions.size * 2, limit * 3), 4096))
        return start
    }

    /** Pairs of current and last positions for everything both frames hold with the same shape. The caller frees them. */
    fun pairs(): ByteBuffer? {
        val matches = current.ranges.mapNotNull { (key, now) -> last.ranges[key]?.takeIf { it.count == now.count }?.let { now to it } }
        val count = matches.sumOf { it.first.count }
        if (count == 0) return null
        val data = MemoryUtil.memAlloc(count * STRIDE)
        for ((now, before) in matches) for (i in 0 until now.count) {
            for (k in 0..2) data.putFloat(current.positions[(now.start + i) * 3 + k])
            for (k in 0..2) data.putFloat(last.positions[(before.start + i) * 3 + k])
        }
        return data.flip()
    }

    fun clear() {
        current = Frame()
        last = Frame()
    }

    companion object { const val STRIDE = 24 }
}

/** An entity the game extracted keeps its id, which render states lack. */
interface Identified { var livermoriumId: Int }

/** Corners of a particle in the order of the game. */
private val CORNERS = listOf(1f to -1f, 1f to 1f, -1f to 1f, -1f to -1f)

/**
 * Follows the vertices of each entity, block entity and particle from one frame to the next. The game builds them on
 * the CPU every frame, so their old positions hold walking, turning heads and swinging arms too.
 * Particles are noted while the game reads the world, everything else while it prepares the main world. Render thread only.
 */
internal object ObjectMotion {
    private data class Owner(val block: Boolean, val id: Long)
    private data class Shape(val owner: Owner, val model: Int)
    /** One model of an object. The same model can be drawn again as another layer. */
    private class Build(val shape: Shape, val order: Int) { var pieces = 0 }
    private data class Key(val shape: Shape, val order: Int, val piece: Int)
    /** One of several quads of the same particle. */
    private data class Quad(val particle: Any, val index: Int)
    /** Vertices of a draw from [start] up to the next section. */
    private class Section(val build: Build?, val key: Key?, val start: Int)

    private val history = VertexHistory()
    private val draws = IdentityHashMap<Any, ArrayList<Section>>()
    private val orders = HashMap<Shape, Int>()
    /** The game keeps no pose object for falling blocks and pistons. */
    private val blocks = IdentityHashMap<Any, Owner>()
    private val particles = ArrayList<Any>()
    private var corners = FloatArray(0)
    private var particle: Any? = null
    private var quad = 0
    private val corner = Vector3f()
    private val turn = Quaternionf()
    private var recording = false
    private var owner: Owner? = null
    private var build: Build? = null

    fun begin() {
        history.begin()
        end()
        for ((i, key) in particles.withIndex()) {
            val to = history.add(key, 4)
            if (to >= 0) corners.copyInto(history.positions, to, i * 12, i * 12 + 12)
        }
        particles.clear()
        recording = true
    }

    fun end() {
        recording = false
        draws.clear()
        orders.clear()
        blocks.clear()
        owner = null
        build = null
    }

    fun clear() {
        end()
        particles.clear()
        history.clear()
    }

    /** The game reads its particles for the next frame. */
    fun reading() = particles.clear()

    /** The quads that follow belong to [particle]. */
    fun particle(particle: Any?) {
        this.particle = particle?.takeIf { WorldEffects.coming?.tracksObjects == true }
        quad = 0
    }

    fun quad(x: Float, y: Float, z: Float, qx: Float, qy: Float, qz: Float, qw: Float, scale: Float) {
        val particle = particle ?: return
        var to = particles.size * 12
        if (to + 12 > MAX_VERTICES * 3) return
        if (to + 12 > corners.size) corners = corners.copyOf(maxOf(corners.size * 2, 3072))
        particles += if (quad == 0) particle else Quad(particle, quad)
        quad++
        turn.set(qx, qy, qz, qw)
        for ((right, up) in CORNERS) {
            corner.set(right, up, 0f).rotate(turn).mul(scale).add(x, y, z)
            for (k in 0..2) corners[to++] = corner[k]
        }
    }

    fun entity(id: Int) { if (recording) owner = if (id < 0) null else Owner(false, id.toLong()) }
    fun block(position: Long) { if (recording) owner = Owner(true, position) }
    fun done() { owner = null }

    fun copied(pose: PoseStack.Pose) { if (recording) (pose as Any as Tagged).livermoriumOwner = owner }

    fun moving(block: Any) { if (recording) owner?.let { blocks[block] = it } }

    /** The game starts to write the vertices of a submitted [model]. */
    fun building(pose: PoseStack.Pose?, model: Any?) = start((pose as Any? as Tagged?)?.livermoriumOwner as Owner?, model)
    fun buildingBlock(block: Any, model: Any?) = start(blocks[block], model)

    private fun start(owner: Owner?, model: Any?) {
        if (!recording) return
        build = owner?.let {
            val shape = Shape(it, System.identityHashCode(model))
            Build(shape, orders.merge(shape, 1, Int::plus)!!)
        }
    }

    /** The game is about to append to [draw], which already holds [count] vertices. */
    fun appending(draw: Any, count: () -> Int) {
        if (!recording) return
        val build = build
        val sections = draws[draw] ?: if (build == null) return else ArrayList<Section>().also { draws[draw] = it }
        if (sections.isNotEmpty() && sections.last().build === build) return
        sections += Section(build, build?.let { Key(it.shape, it.order, it.pieces++) }, count())
    }

    /** All vertices are written and still in memory. */
    fun uploading(all: List<Any>) {
        if (!recording) return
        for (draw in all) {
            val sections = draws[draw] ?: continue
            val access = draw as StagedDrawAccess
            if (access.livermoriumTopology() != PrimitiveTopology.QUADS) continue
            val format = access.livermoriumFormat()
            val stride = format.vertexSize
            val offset = format.getElement("Position")!!.offset()
            val slices = access.livermoriumSlices()
            var slice = 0
            var first = 0
            for ((i, section) in sections.withIndex()) {
                val end = sections.getOrNull(i + 1)?.start ?: access.livermoriumCount()
                var to = history.add(section.key ?: continue, end - section.start)
                if (to < 0) continue
                for (vertex in section.start until end) {
                    while (vertex >= first + slices[slice].size() / stride) first += slices[slice++].size() / stride
                    val data = slices[slice].byteBuffer()
                    val at = data.position() + (vertex - first) * stride + offset
                    for (k in 0..2) history.positions[to++] = data.getFloat(at + k * 4)
                }
            }
        }
    }

    fun pairs() = history.pairs()
}
