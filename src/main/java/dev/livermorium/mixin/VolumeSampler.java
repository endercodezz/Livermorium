package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSampler;
import dev.livermorium.Volumes;
import org.lwjgl.vulkan.VkSamplerCreateInfo;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/** The game leaves the third axis at its default, which repeats. */
@Mixin(VulkanGpuSampler.class)
abstract class VolumeSampler {
    @WrapOperation(method = "<init>", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkSamplerCreateInfo;addressModeV(I)Lorg/lwjgl/vulkan/VkSamplerCreateInfo;"))
    private VkSamplerCreateInfo third(VkSamplerCreateInfo info, int mode, Operation<VkSamplerCreateInfo> original) {
        VkSamplerCreateInfo result = original.call(info, mode);
        return Volumes.depth.get() > 0 ? result.addressModeW(mode) : result;
    }
}
