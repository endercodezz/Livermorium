package dev.livermorium.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanGpuTextureView;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import static org.lwjgl.vulkan.VK10.VK_IMAGE_VIEW_TYPE_3D;

@Mixin(VulkanGpuTextureView.class)
abstract class VolumeView {
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkImageViewCreateInfo;viewType(I)Lorg/lwjgl/vulkan/VkImageViewCreateInfo;"))
    private int type(int type) {
        return Volumes.depth.get() > 0 ? VK_IMAGE_VIEW_TYPE_3D : type;
    }
}
