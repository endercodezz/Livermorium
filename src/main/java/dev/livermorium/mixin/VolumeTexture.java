package dev.livermorium.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuTexture;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_TYPE_3D;

/** The game only creates 2D images. */
@Mixin(VulkanGpuTexture.class)
abstract class VolumeTexture {
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkImageCreateInfo;imageType(I)Lorg/lwjgl/vulkan/VkImageCreateInfo;"))
    private int type(int type) {
        return Volumes.depth.get() > 0 ? VK_IMAGE_TYPE_3D : type;
    }

    @ModifyArg(method = "<init>", index = 2, at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkExtent3D;set(III)Lorg/lwjgl/vulkan/VkExtent3D;"))
    private int depth(int depth) {
        return Math.max(depth, Volumes.depth.get());
    }
}
