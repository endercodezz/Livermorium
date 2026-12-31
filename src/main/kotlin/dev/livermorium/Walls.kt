package dev.livermorium

import dev.livermorium.mixin.MeshAccess
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.core.BlockPos
import net.minecraft.util.Util
import net.minecraft.world.entity.Entity
import net.minecraft.world.entity.EntityTypes
import net.minecraft.world.entity.Mob
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.entity.BlockEntityTypes
import net.minecraft.world.phys.AABB
import java.util.BitSet
import kotlin.math.abs
import kotlin.math.floor

interface Occupancy {
    var livermoriumBlocks: BitSet?
}

/** Only the immutable switch is used by mesh workers. Camera tests stay on the client thread. */
internal object Walls {
    val supported = java.lang.Boolean.getBoolean("livermorium.walls") &&
        listOf("entityculling", "moreculling", "sodium", "vulkanmod").none(FabricLoader.getInstance()::isModLoaded)
    var enabled = supported
    var visibleBlocks = false
    private val sunlight get() = WorldEffects.selected == "Sunlight"
    var mobs = 0
    var blocks = 0
    private val pos = BlockPos.MutableBlockPos()

    fun hidden(entity: Entity, partial: Float): Boolean {
        if (!enabled || entity !is Mob || entity.scale > 1f) return false
        when (entity.type) {
            EntityTypes.COW, EntityTypes.PIG, EntityTypes.CHICKEN, EntityTypes.SHEEP -> Unit
            else -> return false
        }
        if (entity.hasCustomName() || entity.isPassenger || entity.isVehicle || entity.leashData != null ||
            Minecraft.getInstance().shouldEntityAppearGlowing(entity)) return false
        if (!hidden(entity.getInterpolatedBoundingBox(partial).inflate(1.0))) return false
        if (sunlight && !WorldEffects.keepMob(entity, partial)) return false
        mobs++
        return true
    }

    fun hidden(block: BlockEntity, state: BlockEntityRenderState? = null): Boolean {
        // Cull before extraction for ordinary frames. Sunlight needs the completed state.
        if (!visibleBlocks || sunlight != (state != null)) return false
        when (block.type) {
            BlockEntityTypes.CHEST, BlockEntityTypes.TRAPPED_CHEST, BlockEntityTypes.SIGN -> Unit
            else -> return false
        }
        if (!hidden(AABB(block.blockPos).inflate(1.0))) return false
        if (state != null && !WorldEffects.keepBlock(state)) return false
        blocks++
        return true
    }

    private fun hidden(box: AABB): Boolean {
        val mc = Minecraft.getInstance()
        if (mc.wireframe) return false
        when (WorldEffects.selected) {
            "Off", "Identity", "Depth", "Monochrome" -> Unit
            "Sunlight" -> if (!WorldEffects.wallShadows) return false
            else -> return false
        }
        val camera = mc.gameRenderer.mainCamera()
        if (mc.level?.getBlockState(camera.blockPosition())?.isSolidRender != false) return false
        val eye = camera.position()
        val x = box.minX - eye.x
        val z = box.minZ - eye.z
        val xx = box.maxX - eye.x
        val zz = box.maxZ - eye.z
        return if (abs(x + xx) > abs(z + zz))
            covered(true, eye.x, eye.z, eye.y, x, xx, z, zz, box.minY - eye.y, box.maxY - eye.y)
        else covered(false, eye.z, eye.x, eye.y, z, zz, x, xx, box.minY - eye.y, box.maxY - eye.y)
    }

    // Project the whole padded box onto a vertical slice. A hole anywhere in the
    // rectangle invalidates this slice, even when all eight corner rays are blocked.
    private fun covered(alongX: Boolean, depth: Double, side: Double, y: Double, a: Double, b: Double,
        left: Double, right: Double, bottom: Double, top: Double): Boolean {
        val sign = if (a > 0) 1 else -1
        val near = if (sign > 0) a else -b
        if (near < 2) return false
        val far = maxOf(abs(a), abs(b))
        val client = Minecraft.getInstance()
        val area = client.levelRenderer.viewArea() ?: return false
        val now = Util.getMillis()
        val fade = Util.toMillis(client.options.chunkSectionFadeInTime().get())
        for (i in 2..12) {
            val plane = floor(depth).toInt() + sign * i
            val distance = abs(plane + 0.5 - depth)
            if (distance >= near) break
            val u = distance / near
            val v = distance / far
            val low = floor(y + minOf(bottom * u, bottom * v) - 0.01).toInt()
            val high = floor(y + maxOf(top * u, top * v) + 0.01).toInt()
            val first = floor(side + minOf(left * u, left * v) - 0.01).toInt()
            val last = floor(side + maxOf(right * u, right * v) + 0.01).toInt()
            if (last - first > 8 || high - low > 8) break
            var solid = true
            scan@ for (h in low..high) for (s in first..last) {
                if (alongX) pos.set(plane, h, s) else pos.set(s, h, plane)
                val section = area.getRenderSectionAt(pos) ?: return false
                val mesh = section.getSectionMesh() as? CompiledSectionMesh
                val index = (pos.x and 15) or ((pos.z and 15) shl 4) or ((h and 15) shl 8)
                if (mesh == null || section.getVisibility(now, fade) < 1f ||
                    mesh.isEmpty(ChunkSectionLayer.SOLID) || !mesh.isVertexBufferUploaded(ChunkSectionLayer.SOLID) ||
                    ((mesh as MeshAccess).livermoriumVisibility() as Occupancy).livermoriumBlocks?.get(index) != true) {
                    solid = false
                    break@scan
                }
            }
            if (solid) return true
        }
        return false
    }
}
