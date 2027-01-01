package dev.livermorium.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanFeatureSets;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.livermorium.Compute;
import dev.livermorium.Fsr3;
import dev.livermorium.RaySupport;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

@Mixin(VulkanFeatureSets.class)
abstract class RayFeatureHooks {
    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void requestRayQuery(CallbackInfoReturnable<Set<FeatureSet>> result) {
        if (!RaySupport.disabled) result.getReturnValue().add(RaySupport.required);
    }

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void requestBoundedStorage(CallbackInfoReturnable<Set<FeatureSet>> result) {
        result.getReturnValue().add(Compute.robustness);
    }

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void requestPackImages(CallbackInfoReturnable<Set<FeatureSet>> result) {
        result.getReturnValue().add(Volumes.geometry);
        result.getReturnValue().add(Volumes.features);
        result.getReturnValue().add(Volumes.blending);
    }

    @Inject(method = "optionalFeatureSets", at = @At("RETURN"))
    private static void requestFsr(CallbackInfoReturnable<Set<FeatureSet>> result) {
        if (Fsr3.requested) result.getReturnValue().add(Fsr3.required);
    }
}
