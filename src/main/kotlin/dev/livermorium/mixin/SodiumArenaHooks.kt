package dev.livermorium.mixin

import com.mojang.renderpearl.api.buffers.GpuBuffer
import dev.livermorium.SodiumSupport
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Pseudo
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.ModifyArg

/** Sodium pools vertex and index arenas together. Request texel access at allocation, before any reuse. */
@Pseudo
@Mixin(targets = ["net.caffeinemc.mods.sodium.client.gpu.arena.ArenaAggregator"], remap = false)
abstract class SodiumArenaHooks {
    @ModifyArg(method = ["getBufferOfSizeAtLeast"], index = 1, require = 0, at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/api/device/GpuDevice;createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/api/buffers/GpuBuffer;")])
    private fun terrainUsage(flags: Int) =
        if (SodiumSupport.enabled) flags or GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER else flags
}
