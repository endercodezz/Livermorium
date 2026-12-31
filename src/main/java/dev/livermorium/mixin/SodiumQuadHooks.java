package dev.livermorium.mixin;

import dev.livermorium.Features;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

/** Both item encoders bypass BufferBuilder when the destination accepts packed vertices. */
@Pseudo
@Mixin(targets = {"net.caffeinemc.mods.sodium.client.render.immediate.model.BakedModelEncoder",
    "net.caffeinemc.mods.sodium.client.render.model.QuadEncoder"}, remap = false)
abstract class SodiumQuadHooks {
    @ModifyArg(method = "writeQuadVertices", index = 9, at = @At(value = "INVOKE",
        target = "Lnet/caffeinemc/mods/sodium/api/vertex/format/common/EntityVertex;write(JFFFIFFIII)V"))
    private static int tagNormal(int normal) {
        int tag = Features.current;
        return tag == 0 ? normal : (normal & 0x00ffffff) | (tag << 24);
    }
}
