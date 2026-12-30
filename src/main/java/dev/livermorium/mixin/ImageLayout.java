package dev.livermorium.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(VulkanRenderPipeline.class)
abstract class ImageLayout {
    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;descriptorType(I)Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;"))
    private static int type(int type, @Local CompiledRenderPipeline.CreateInfo.Uniform uniform) {
        return Volumes.descriptor(type, uniform);
    }
}
