package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.blaze3d.vertex.PoseStack;
import dev.livermorium.Features;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;

/** Sodium's extended item submissions bypass the vanilla ItemFeatureRenderer hook. */
@Pseudo
@Mixin(targets = "net.caffeinemc.mods.sodium.client.render.frapi.render.ExtendedItemFeatureRenderer", remap = false)
abstract class SodiumItemHooks {
    @ModifyExpressionValue(method = {"bufferMain", "bufferOutline"}, at = @At(value = "INVOKE",
        target = "Lnet/fabricmc/fabric/api/client/renderer/v1/render/submit/ExtendedItemSubmit;pose()Lcom/mojang/blaze3d/vertex/PoseStack$Pose;"))
    private PoseStack.Pose tagItem(PoseStack.Pose pose) {
        Features.building(pose);
        return pose;
    }
}
