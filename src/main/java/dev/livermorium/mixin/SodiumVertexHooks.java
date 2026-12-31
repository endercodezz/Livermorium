package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import dev.livermorium.BlockIds;
import dev.livermorium.SodiumSupport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

/** Four bits per corner in the two unused high pairs of Sodium's 30-bit position words. */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.chunk.vertex.format.impl.CompactChunkVertex", remap = false)
abstract class SodiumVertexHooks {
    // Sodium masks the material to one byte. Keep the tag local to this encoder invocation.
    @ModifyVariable(method = "lambda$getEncoder$0", at = @At("HEAD"), argsOnly = true, ordinal = 0, require = 0)
    private static int taggedMaterial(int material) {
        if (!SodiumSupport.INSTANCE.getCompatible()) return material;
        int state = BlockIds.INSTANCE.state(false);
        int tag = state >= 0 && state < 65535 ? state + 1 : 0;
        return (material & 0xffff) | (tag << 16);
    }

    @ModifyExpressionValue(method = "lambda$getEncoder$0", require = 0, at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/impl/CompactChunkVertex;packPositionHi(III)I"))
    private static int high(int word, @Local(index = 7) int corner, @Local(argsOnly = true, ordinal = 0) int material) {
        return word | ((material >>> (16 + 4 * corner)) << 30);
    }

    @ModifyExpressionValue(method = "lambda$getEncoder$0", require = 0, at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/client/render/chunk/vertex/format/impl/CompactChunkVertex;packPositionLo(III)I"))
    private static int low(int word, @Local(index = 7) int corner, @Local(argsOnly = true, ordinal = 0) int material) {
        return word | ((material >>> (18 + 4 * corner)) << 30);
    }
}
