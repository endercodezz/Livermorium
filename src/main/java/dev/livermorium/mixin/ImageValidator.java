package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.frontend.shaders.PipelineValidator;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The native gate has already checked these programs. Present their images as the kinds this validator knows. */
@Mixin(PipelineValidator.class)
abstract class ImageValidator {
    @ModifyExpressionValue(method = "validatePipelineCreateInfo", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/pipeline/SpvModule$Reflection$Type;dimensions()I"))
    private static int dimensions(int dimensions, @Local(argsOnly = true) CompiledRenderPipeline.CreateInfo info) {
        return Volumes.own(info) && dimensions == Volumes.SPV_3D ? Volumes.SPV_2D : dimensions;
    }

    @ModifyExpressionValue(method = "validatePipelineCreateInfo", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/pipeline/SpvModule$Reflection$Descriptor;resourceType()I"))
    private static int resource(int type, @Local(argsOnly = true) CompiledRenderPipeline.CreateInfo info) {
        return Volumes.own(info) && type == Volumes.SPVC_STORAGE_IMAGE ? Volumes.SPVC_SAMPLED_IMAGE : type;
    }
}
