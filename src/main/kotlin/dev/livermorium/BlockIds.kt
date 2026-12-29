package dev.livermorium

import net.minecraft.world.level.block.Block
import net.minecraft.world.level.block.state.BlockState

/** Block state ids for terrain faces. Section compiler threads write, the terrain shader reads. */
object BlockIds {
    @JvmField
    val current: ThreadLocal<BlockState?> = ThreadLocal()

    /** Waterlogged blocks emit fluid faces of their own, which count as the fluid. */
    fun state(fluid: Boolean): Int {
        val state = current.get() ?: return -1
        return Block.BLOCK_STATE_REGISTRY.getId(if (fluid) state.fluidState.createLegacyBlock() else state)
    }
}
