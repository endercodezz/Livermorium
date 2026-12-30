package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.IndexType
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.DynamicGpuData.ChunkSectionInfo
import net.minecraft.client.renderer.DynamicGpuData.IndexedDraw
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import dev.livermorium.mixin.TerrainAccess
import org.joml.Matrix4fc
import org.joml.Vector3f
import kotlin.math.abs

/**
 * Terrain inside the light's view, including sections the camera does not see.
 * Buffers are borrowed from the game for the current frame only.
 */
internal class Casters(private val sections: GpuBufferSlice,
    private val groups: List<Group>, val count: Int) {
    class Group(val faces: GpuBufferSlice, val commands: GpuBufferSlice, val count: Int, val sorted: GpuBuffer? = null)

    fun draw(pass: RenderPass) {
        // Later batches can grow the sequential buffer before this pass starts.
        val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
        pass.setVertexBuffer(0, sections)
        for (group in groups) {
            if (group.sorted == null) pass.setIndexBuffer(shared.buffer, shared.type())
            else pass.setIndexBuffer(group.sorted, IndexType.INT)
            draw(pass, group)
        }
    }

    companion object {
        private fun draw(pass: RenderPass, group: Group) {
            val limit = RenderSystem.getDevice().deviceInfo.limits().maxDrawIndirectDrawCount()
            pass.setUniform("lvFaces", group.faces)
            for (first in 0 until group.count step limit) {
                val n = minOf(limit, group.count - first)
                pass.drawIndexedIndirect(group.commands.buffer().slice(
                    group.commands.offset() + first * 20L, n * 20L), n)
            }
        }

        /** Sections the game has already culled and sorted for the camera. */
        fun visible(pass: RenderPass, chunks: ChunkSectionsToRender.DrawIndirect, layer: ChunkSectionLayer) {
            val access = chunks as Any as TerrainAccess
            val shared = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
            for (group in access.livermoriumGroups()[layer].orEmpty()) {
                if (group.drawCount() == 0) continue
                pass.setVertexBuffer(0, access.livermoriumSections())
                pass.setIndexBuffer(group.indexBuffer()?.buffer() ?: shared.getBuffer(), group.indexType() ?: shared.type())
                draw(pass, Group(group.vertexBuffer(), group.indirectCommandBuffer(), group.drawCount()))
            }
        }

        val opaque = listOf(ChunkSectionLayer.SOLID, ChunkSectionLayer.CUTOUT)
        val translucent = listOf(ChunkSectionLayer.TRANSLUCENT)
        /** Terrain offsets count texels of the game's RGBA32_UINT face buffer. */
        private const val TEXEL = 16L

        val available get() = Minecraft.getInstance().levelRenderer.isChunkRenderingUsingMultiDrawIndirect || SodiumSupport.enabled

        /** Must run outside a render pass, after the game has prepared its own chunk draws. */
        fun collect(layers: List<ChunkSectionLayer>, view: Matrix4fc, distance: Float, block: IntArray, offset: FloatArray, distant: Boolean? = null): Casters? {
            if (SodiumSupport.enabled) return SodiumTerrain.shadow(layers, view, distance, block, offset)
            val renderer = Minecraft.getInstance().levelRenderer
            val area = renderer.viewArea() ?: return null
            val dispatcher = renderer.sectionRenderDispatcher() ?: return null
            val infos = ArrayList<ChunkSectionInfo>()
            val draws = LinkedHashMap<GpuBuffer, MutableList<IndexedDraw>>()
            var largest = 0
            val center = Vector3f()
            // Half of a section's diagonal, with room for models that leave their block.
            val reach = distance + 15f
            dispatcher.lock()
            try {
                for (section in area.sections) {
                    val origin = section.renderOrigin
                    center.set(origin.x - block[0] + 8 + offset[0], origin.y - block[1] + 8 + offset[1], origin.z - block[2] + 8 + offset[2])
                    if (distant != null && (center.lengthSquared() > 48f * 48f) != distant) continue
                    view.transformPosition(center)
                    if (abs(center.x) > reach || abs(center.y) > reach || center.z > 15 || center.z < -271) continue
                    val mesh = section.getSectionMesh()
                    for (layer in layers) {
                        val draw = mesh.getSectionDraw(layer) ?: continue
                        val slice = dispatcher.getRenderSectionSlice(mesh, layer) ?: continue
                        // Translucent faces are only sorted for the camera, which does not matter to the light.
                        if (draw.hasCustomIndexBuffer() && layer != ChunkSectionLayer.TRANSLUCENT || draw.indexCount() == 0) continue
                        val start = slice.vertexBufferOffset()
                        draws.getOrPut(slice.vertexBuffer()) { ArrayList() } +=
                            IndexedDraw(draw.indexCount(), 1, 0, 0, infos.size)
                        infos += ChunkSectionInfo(origin.x, origin.y, origin.z, 1f, (start / TEXEL).toInt(),
                            ((start + draw.indexCount() / 6 * layer.vertexBufferFaceSize().toLong()) / TEXEL).toInt())
                        largest = maxOf(largest, draw.indexCount())
                    }
                }
            } finally { dispatcher.unlock() }
            if (infos.isEmpty()) return null
            val data = RenderSystem.getDynamicUniforms()
            val commands = data.writeChunkSectionCommands(draws.values.toList())
            val indices = RenderSystem.getSequentialBuffer(PrimitiveTopology.QUADS)
            indices.getBuffer(largest)
            return Casters(data.writeChunkSectionsInstanced(infos),
                draws.entries.mapIndexed { i, (faces, list) -> Group(faces.slice(), commands[i], list.size) }, infos.size)
        }
    }
}
