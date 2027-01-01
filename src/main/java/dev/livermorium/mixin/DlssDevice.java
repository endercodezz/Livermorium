package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanBackend;
import com.mojang.renderpearl.backend.vulkan.VulkanPhysicalDevice;
import com.mojang.renderpearl.backend.vulkan.init.FeatureSet;
import dev.livermorium.Dlss;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

@Mixin(VulkanBackend.class)
abstract class DlssDevice {
    // What DLSS needs depends on the chosen device, so the optional sets are complete only now.
    @ModifyExpressionValue(method = "createDevice(Ljava/lang/String;ILcom/mojang/renderpearl/api/device/GpuDebugOptions;)Lcom/mojang/renderpearl/api/device/GpuDevice;",
        at = @At(value = "INVOKE", target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanBackend;findPhysicalDevice(Lcom/mojang/renderpearl/backend/vulkan/VulkanInstance;Ljava/util/Set;Ljava/util/Set;)Lcom/mojang/renderpearl/backend/vulkan/VulkanPhysicalDevice;"))
    private VulkanPhysicalDevice requestDlss(VulkanPhysicalDevice device, @Local(ordinal = 2) Set<FeatureSet> optional) {
        FeatureSet features = Dlss.deviceFeatures(device.vkPhysicalDevice());
        if (features != null) optional.add(features);
        return device;
    }
}
