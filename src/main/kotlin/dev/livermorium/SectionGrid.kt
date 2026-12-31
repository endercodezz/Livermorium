package dev.livermorium

import net.minecraft.client.Minecraft
import net.minecraft.client.RotatingSectionStorage.Value
import net.minecraft.client.RotatingSectionStorage.ValueCreator
import net.minecraft.core.SectionPos

/** Only the game owns the grid and its meshes. These helpers remap slot coordinates. */
object SectionGrid {
    fun axis(slot: Int, center: Int, radius: Int): Int {
        val start = center - radius
        return start + Math.floorMod(slot - start, 2 * radius + 1)
    }

    fun <T : Value> centered(radius: Int, original: ValueCreator<T>): ValueCreator<T> {
        val center = SectionPos.of(Minecraft.getInstance().gameRenderer.mainCamera().position())
        return ValueCreator { index, pos ->
            val x = axis(SectionPos.x(pos), center.x(), radius)
            val z = axis(SectionPos.z(pos), center.z(), radius)
            original.createValue(index, SectionPos.asLong(x, SectionPos.y(pos), z))
        }
    }

    /** Move the outgoing columns to their wrapped positions. Both axes may change
     * at a corner. Visit it once, while the grid still uses the old center. */
    inline fun shift(x: Int, z: Int, dx: Int, dz: Int, radius: Int, move: (Int, Int, Int, Int) -> Unit) {
        val width = 2 * radius + 1
        val lowZ = z - radius
        val highZ = z + radius
        for (oldX in x - radius..x + radius) {
            val newX = when {
                oldX < x + dx - radius -> oldX + width
                oldX > x + dx + radius -> oldX - width
                else -> oldX
            }
            val from = if (newX != oldX || dz >= 0) lowZ else highZ + dz + 1
            val to = if (newX != oldX || dz < 0) highZ else lowZ + dz - 1
            for (oldZ in from..to) {
                val newZ = when {
                    oldZ < lowZ + dz -> oldZ + width
                    oldZ > highZ + dz -> oldZ - width
                    else -> oldZ
                }
                move(oldX, oldZ, newX, newZ)
            }
        }
    }
}
