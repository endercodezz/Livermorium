package dev.livermorium.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPass;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(VulkanRenderPass.class)
abstract class ImageDescriptors {
    @ModifyArg(method = "pushDescriptors", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkWriteDescriptorSet;descriptorType(I)Lorg/lwjgl/vulkan/VkWriteDescriptorSet;"))
    private int type(int type, @Local CompiledRenderPipeline.CreateInfo.Uniform uniform) {
        return Volumes.descriptor(type, uniform);
    }
}
