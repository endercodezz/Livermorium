package dev.livermorium.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.livermorium.Reflex;
import java.util.Set;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(VulkanFeatureSets.class)
abstract class ReflexFeatures {
    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void latency(CallbackInfoReturnable<Set<FeatureSet>> result) {
        result.getReturnValue().add(Reflex.required);
    }
}
