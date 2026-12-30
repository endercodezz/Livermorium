package dev.livermorium.mixin;

import dev.livermorium.Features;
import dev.livermorium.SodiumSupport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Sodium writes model cuboids directly, bypassing the game's BufferBuilder normal hook. */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.immediate.model.EntityRenderer", remap = false)
abstract class SodiumModelHooks {
    @ModifyArg(method = "writeVertex(JIJJI)J", index = 1, require = 0, at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/api/memory/MemoryIntrinsics;putInt(JI)V"))
    private static int tagNormal(int normal) {
        int tag = Features.current;
        if (tag == 0 || !SodiumSupport.INSTANCE.getCompatible()) return normal;
        return (normal & 0x00ffffff) | (tag << 24);
    }
}
