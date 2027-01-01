package dev.livermorium.mixin;

import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import dev.livermorium.Dlss;
import dev.livermorium.Fsr3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(VulkanDevice.class)
abstract class UpscalerShutdown {
    // The encoder has waited for the GPU and released every upscaler.
    @Inject(method = "close", at = @At(value = "INVOKE", target = "Lorg/lwjgl/util/vma/Vma;vmaDestroyAllocator(J)V"))
    private void closeUpscalers(CallbackInfo ci) {
        Dlss.closing((VulkanDevice) (Object) this);
        Fsr3.closing((VulkanDevice) (Object) this);
    }
}
