package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyReturnValue;
import com.mojang.renderpearl.backend.vulkan.VulkanConst;
import dev.livermorium.Compute;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import static org.lwjgl.vulkan.VK10.*;

@Mixin(VulkanConst.class)
abstract class StorageUsage {
    @ModifyReturnValue(method = "textureUsageToVk", at = @At("RETURN"))
    private static int image(int usage) {
        return Compute.storage.get() ? usage | VK_IMAGE_USAGE_STORAGE_BIT : usage;
    }

    @ModifyReturnValue(method = "bufferUsageToVk", at = @At("RETURN"))
    private static int buffer(int usage) {
        return Compute.storage.get() ? usage | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT : usage;
    }
}
