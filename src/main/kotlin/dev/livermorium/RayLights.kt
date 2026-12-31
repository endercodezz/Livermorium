package dev.livermorium

import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap
import net.minecraft.client.Minecraft
import net.minecraft.core.SectionPos
import net.minecraft.world.level.block.Block
import net.minecraft.world.level.chunk.LevelChunkSection
import net.minecraft.world.level.chunk.status.ChunkStatus

/**
 * Lamps around the camera, which the ray programs sample with real shadows. Render thread.
 * Sections are read again in turn, a few per frame, so a new torch shines within a fraction of a second.
 */
internal class RayLights(private val table: IntArray) {
    /** Eight floats per lamp: position from the camera's block and material, then reach and size. */
    val data = FloatArray(MAX * 8)
    var count = 0
        private set
    /** World position, material, reach and size of the lamps in each section that has any. */
    private val known = Long2ObjectOpenHashMap<IntArray>()
    private var turn = 0
    private var level: Any? = null

    fun update(camera: IntArray) {
        val world = Minecraft.getInstance().level ?: return
        if (level !== world) {
            level = world
            known.clear()
        }
        val center = IntArray(3) { SectionPos.blockToSectionCoord(camera[it]) }
        var full = 0
        repeat(SIDE * SIDE * SIDE) {
            if (full >= FULL_PER_FRAME || it >= LOOKS_PER_FRAME) return@repeat
            val at = turn++ % (SIDE * SIDE * SIDE)
            val x = center[0] + at % SIDE - RADIUS
            val y = center[1] + at / SIDE % SIDE - RADIUS
            val z = center[2] + at / SIDE / SIDE - RADIUS
            val chunk = world.chunkSource.getChunk(x, z, ChunkStatus.FULL, false)
            val section = chunk?.takeIf { y in it.minSectionY..it.maxSectionY }?.getSection(chunk.getSectionIndexFromSectionY(y))
            val key = SectionPos.asLong(x, y, z)
            if (section == null || section.hasOnlyAir() || !section.maybeHas { it.lightEmission > 0 }) known.remove(key)
            else {
                full++
                val lamps = read(section, x shl 4, y shl 4, z shl 4)
                if (lamps.isEmpty()) known.remove(key) else known.put(key, lamps)
            }
        }
        val near = ArrayList<IntArray>()
        val entries = known.long2ObjectEntrySet().fastIterator()
        while (entries.hasNext()) {
            val entry = entries.next()
            val key = entry.longKey
            if (maxOf(kotlin.math.abs(SectionPos.x(key) - center[0]), kotlin.math.abs(SectionPos.y(key) - center[1]),
                    kotlin.math.abs(SectionPos.z(key) - center[2])) > RADIUS) entries.remove()
            else near += entry.value
        }
        var total = near.sumOf { it.size / STRIDE }
        if (total > MAX) {
            // The nearest sections win.
            near.sortBy { square(it[0] - camera[0]) + square(it[1] - camera[1]) + square(it[2] - camera[2]) }
            total = MAX
        }
        count = 0
        for (lamps in near) for (i in lamps.indices step STRIDE) {
            if (count == total) return
            val to = count++ * 8
            for (axis in 0..2) data[to + axis] = lamps[i + axis] - camera[axis] + 0.5f
            data[to + 3] = lamps[i + 3].toFloat()
            data[to + 4] = lamps[i + 4].toFloat()
            data[to + 5] = if (lamps[i + 5] == 1) 0.9f else 0.34f
        }
    }

    private fun square(v: Int) = v.toLong() * v

    private fun read(section: LevelChunkSection, x: Int, y: Int, z: Int): IntArray {
        val found = ArrayList<Int>()
        for (i in 0 until 4096) {
            val state = section.getBlockState(i and 15, i shr 8, i shr 4 and 15)
            if (state.lightEmission == 0) continue
            val material = table.getOrElse(Block.getId(state)) { 0 }
            // Rays find lava by themselves, because it covers whole lakes.
            if (material and 255 == LAVA) continue
            if (found.size >= MAX_PER_SECTION * STRIDE) break
            found += listOf(x + (i and 15), y + (i shr 8), z + (i shr 4 and 15), material and 255, state.lightEmission,
                if (state.canOcclude()) 1 else 0)
        }
        return found.toIntArray()
    }

    private companion object {
        /** Matches scene/mod.rs. */
        const val MAX = 512
        const val RADIUS = 3
        const val SIDE = RADIUS * 2 + 1
        const val STRIDE = 6
        const val MAX_PER_SECTION = 128
        const val LOOKS_PER_FRAME = 60
        const val FULL_PER_FRAME = 4
        const val LAVA = 4
    }
}
