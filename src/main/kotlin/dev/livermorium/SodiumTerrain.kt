package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import net.caffeinemc.mods.sodium.client.gpu.arena.BufferSegment
import net.caffeinemc.mods.sodium.client.render.SodiumWorldRenderer
import net.caffeinemc.mods.sodium.client.render.chunk.LocalSectionIndex
import net.caffeinemc.mods.sodium.client.render.chunk.RenderSectionManager
import net.caffeinemc.mods.sodium.client.render.chunk.data.SectionRenderDataStorage
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion
import net.caffeinemc.mods.sodium.client.render.chunk.terrain.DefaultTerrainRenderPasses
import net.caffeinemc.mods.sodium.client.util.SodiumChunkSection
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.DynamicGpuData.ChunkSectionInfo
import net.minecraft.client.renderer.DynamicGpuData.IndexedDraw
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import org.joml.Matrix4fc
import org.joml.Vector3f
import java.util.WeakHashMap
import kotlin.math.abs

/** Loaded only for the pinned compact layout. Borrow the current allocations on the render thread
 * after Sodium prepares the frame. Never retain a segment or arena across frames or reloads. */
internal object SodiumTerrain {
    private val managerField = SodiumWorldRenderer::class.java.getDeclaredField("renderSectionManager").apply { isAccessible = true }
    private val vertices = SectionRenderDataStorage::class.java.getDeclaredField("vertexAllocations").apply { isAccessible = true }
    private val elements = SectionRenderDataStorage::class.java.getDeclaredField("elementAllocations").apply { isAccessible = true }
    private val manager get() = managerField.get(SodiumWorldRenderer.instance()) as RenderSectionManager?

    // Render thread only. Region IDs are reused, so tie each table to the actual region's lifetime.
    private val times = WeakHashMap<RenderRegion, IntArray>()

    fun uploaded(region: RenderRegion, section: Int, relativeMillis: Int) {
        val starts = times.getOrPut(region) { IntArray(RenderRegion.REGION_SIZE) { -1 } }
        starts[section] = relativeMillis
    }

    fun accepts(chunks: ChunkSectionsToRender) = chunks is SodiumChunkSection && manager != null

    fun visible(layer: ChunkSectionLayer): Casters? {
        val lists = manager?.renderLists ?: return null
        val reverse = layer == ChunkSectionLayer.TRANSLUCENT
        val batch = Batch((Minecraft.getInstance().options.chunkSectionFadeInTime().get() * 1000).toFloat())
        for (list in lists.iterator(reverse)) {
            val indices = list.sectionsWithGeometryIterator(reverse) ?: continue
            batch.add(list.region, layer, reverse) { accept ->
                while (indices.hasNext()) accept(indices.nextByteAsInt())
            }
        }
        return batch.finish()
    }

    fun shadow(layers: List<ChunkSectionLayer>, view: Matrix4fc, distance: Float, block: IntArray, offset: FloatArray): Casters? {
        val regions = manager?.regions?.loadedRegions ?: return null
        val batch = Batch()
        val center = Vector3f()
        for (region in regions) {
            center.set(region.originX - block[0] + offset[0] + 64, region.originY - block[1] + offset[1] + 32,
                region.originZ - block[2] + offset[2] + 64)
            view.transformPosition(center)
            // A 128 x 64 x 128 region has a bounding radius of 96 blocks.
            if (abs(center.x) > distance + 98 || abs(center.y) > distance + 98 || center.z !in -354f..98f) continue
            for (layer in layers) batch.add(region, layer, false) { accept ->
                for (i in 0 until RenderRegion.REGION_SIZE) accept(i)
            }
        }
        return batch.finish()
    }

    private class Group(val faces: GpuBuffer, val sorted: GpuBuffer?) {
        val draws = ArrayList<IndexedDraw>()
    }

    // Shadow draws use full coverage, just like the vanilla caster path.
    private class Batch(val fadeMillis: Float = 0f) {
        val now = System.currentTimeMillis()
        val infos = ArrayList<ChunkSectionInfo>()
        val groups = ArrayList<Group>()
        var largest = 0

        inline fun add(region: RenderRegion, layer: ChunkSectionLayer, sorted: Boolean, visit: ((Int) -> Unit) -> Unit) {
            val pass = when (layer) {
                ChunkSectionLayer.SOLID -> DefaultTerrainRenderPasses.SOLID
                ChunkSectionLayer.CUTOUT -> DefaultTerrainRenderPasses.CUTOUT
                ChunkSectionLayer.TRANSLUCENT -> DefaultTerrainRenderPasses.TRANSLUCENT
            }
            val storage = region.getStorage(pass) ?: return
            val resources = region.resources ?: return
            val buffer = resources.geometryBuffer
            check(buffer.usage() and GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER != 0)
            val starts = if (fadeMillis > 0f) times[region] else null
            val elapsed = now - region.creationTime
            val meshes = vertices.get(storage) as Array<*>
            val order = if (sorted) elements.get(storage) as Array<*>? else null
            visit { i ->
                val mesh = meshes[i] as BufferSegment? ?: return@visit
                val index = order?.get(i) as BufferSegment?
                val indices = if (index == null) null else resources.indexBuffer
                check(mesh.length % 4 == 0L && mesh.offset + mesh.length <= buffer.size() / 20) {
                    "Invalid compact mesh at ${mesh.offset} length ${mesh.length} in ${buffer.size()} bytes"
                }
                val count = (mesh.length / 4 * 6).toInt()
                if (index == null) largest = maxOf(largest, count)
                else check(index.length >= count && index.offset + count <= indices!!.size() / 4)
                // Preserve back-to-front order across regions, even if they share an arena.
                val group = groups.lastOrNull()?.takeIf { it.faces === buffer && it.sorted === indices }
                    ?: Group(buffer, indices).also(groups::add)
                group.draws += IndexedDraw(count, 1, index?.offset?.toInt() ?: 0, 0, infos.size)
                val start = starts?.get(i) ?: -1
                val visibility = if (start < 0) 1f else ((elapsed - start) / fadeMillis).coerceIn(0f, 1f)
                infos += ChunkSectionInfo(region.originX + LocalSectionIndex.unpackX(i) * 16,
                    region.originY + LocalSectionIndex.unpackY(i) * 16, region.originZ + LocalSectionIndex.unpackZ(i) * 16,
                    visibility, (mesh.offset * 5).toInt(), -1)
            }
        }

        fun finish(): Casters? {
            if (infos.isEmpty()) return null
            val data = RenderSystem.getDynamicUniforms()
            val commands = data.writeChunkSectionCommands(groups.map { it.draws })
            val indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
            indices.getBuffer(maxOf(largest, 6))
            return Casters(data.writeChunkSectionsInstanced(infos), groups.mapIndexed { i, group ->
                Casters.Group(group.faces.slice(), commands[i], group.draws.size, group.sorted)
            }, infos.size)
        }
    }
}
