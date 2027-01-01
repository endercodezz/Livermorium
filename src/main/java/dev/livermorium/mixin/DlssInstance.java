package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.backend.vulkan.VulkanDebug;
import com.mojang.renderpearl.backend.vulkan.VulkanInstance;
import dev.livermorium.Dlss;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;

import java.util.Set;

@Mixin(VulkanInstance.class)
abstract class DlssInstance {
    @Shadow @Final private Set<String> enabledExtensions;

    // The set is complete here except for the portability extension of macOS.
    // Minecraft 26.4 passes one more argument than 26.4.1, so the target leaves them out.
    @ModifyExpressionValue(method = "<init>", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/backend/vulkan/VulkanDebug;create"))
    private VulkanDebug requestDlss(VulkanDebug debug, @Local Set<String> available) {
        enabledExtensions.addAll(Dlss.instanceExtensions(available));
        return debug;
    }
}
