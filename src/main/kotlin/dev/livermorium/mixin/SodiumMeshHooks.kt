package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import dev.livermorium.BlockIds
import dev.livermorium.SodiumSupport
import net.caffeinemc.mods.sodium.client.render.chunk.compile.ChunkBuildBuffers
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.BlockRenderer
import net.caffeinemc.mods.sodium.client.render.chunk.compile.pipeline.FluidRenderer
import net.caffeinemc.mods.sodium.client.render.chunk.translucent_sorting.TranslucentGeometryCollector
import net.caffeinemc.mods.sodium.client.world.LevelSlice
import net.minecraft.client.renderer.block.dispatch.BlockStateModel
import net.minecraft.core.BlockPos
import net.minecraft.world.level.block.state.BlockState
import net.minecraft.world.level.material.FluidState
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Pseudo
import org.spongepowered.asm.mixin.injection.At

/** Scope the source state to the synchronous mesh writer on each Sodium worker. */
@Pseudo
@Mixin(targets = ["net.caffeinemc.mods.sodium.client.render.chunk.compile.tasks.ChunkBuilderMeshingTask"], remap = false)
abstract class SodiumMeshHooks {
    @WrapOperation(method = ["execute"], require = 0, at = [At("INVOKE", target =
        "Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/pipeline/BlockRenderer;renderModel(" +
        "Lnet/minecraft/client/renderer/block/dispatch/BlockStateModel;Lnet/minecraft/world/level/block/state/BlockState;" +
        "Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;)V")])
    private fun model(renderer: BlockRenderer, model: BlockStateModel, state: BlockState, pos: BlockPos,
        local: BlockPos, original: Operation<Void>) {
        val previous = BlockIds.current.get()
        if (SodiumSupport.compatible) BlockIds.current.set(state)
        try { original.call(renderer, model, state, pos, local) }
        finally { BlockIds.current.set(previous) }
    }

    @WrapOperation(method = ["execute"], require = 0, at = [At("INVOKE", target =
        "Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/pipeline/FluidRenderer;render(" +
        "Lnet/caffeinemc/mods/sodium/client/world/LevelSlice;Lnet/minecraft/world/level/block/state/BlockState;" +
        "Lnet/minecraft/world/level/material/FluidState;Lnet/minecraft/core/BlockPos;Lnet/minecraft/core/BlockPos;" +
        "Lnet/caffeinemc/mods/sodium/client/render/chunk/translucent_sorting/TranslucentGeometryCollector;" +
        "Lnet/caffeinemc/mods/sodium/client/render/chunk/compile/ChunkBuildBuffers;)V")])
    private fun fluid(renderer: FluidRenderer, level: LevelSlice, state: BlockState, fluid: FluidState, pos: BlockPos,
        local: BlockPos, collector: TranslucentGeometryCollector?, buffers: ChunkBuildBuffers, original: Operation<Void>) {
        val previous = BlockIds.current.get()
        if (SodiumSupport.compatible) BlockIds.current.set(fluid.createLegacyBlock())
        try { original.call(renderer, level, state, fluid, pos, local, collector, buffers) }
        finally { BlockIds.current.set(previous) }
    }
}
