package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.renderpearl.backend.vulkan.VulkanDevice;
import com.mojang.renderpearl.backend.vulkan.VulkanGpuSurface;
import dev.livermorium.Reflex;
import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/** RenderPearl owns every handle and performs all creation, presentation and destruction. */
@Mixin(VulkanGpuSurface.class)
abstract class ReflexSurface {
    @Shadow @Final private VulkanDevice device;
    @Shadow private long swapchain;

    @WrapOperation(method = "configure", at = @At(value = "INVOKE", target =
        "Lorg/lwjgl/vulkan/KHRSwapchain;vkCreateSwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;Lorg/lwjgl/vulkan/VkSwapchainCreateInfoKHR;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private int configureLatency(VkDevice vk, VkSwapchainCreateInfoKHR info, VkAllocationCallbacks allocator,
                                 LongBuffer handle, Operation<Integer> create) {
        if (!Reflex.supported(device) || info.pNext() != 0 || info.oldSwapchain() != 0)
            return create.call(vk, info, allocator, handle);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            var latency = VkSwapchainLatencyCreateInfoNV.calloc(stack).sType$Default().latencyModeEnable(true);
            int result = create.call(vk, info.pNext(latency.address()), allocator, handle);
            if (result == VK10.VK_SUCCESS) {
                Reflex.attach(vk, handle.get(handle.position()));
                return result;
            }
            if (result == VK10.VK_ERROR_DEVICE_LOST) return result;
        } finally {
            info.pNext(0L);
        }
        return create.call(vk, info, allocator, handle);
    }

    @Inject(method = "destroySwapchain", at = @At(value = "INVOKE", target =
        "Lorg/lwjgl/vulkan/KHRSwapchain;vkDestroySwapchainKHR(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkAllocationCallbacks;)V"))
    private void releaseLatency(CallbackInfo ci) {
        Reflex.detach(device.vkDevice(), swapchain);
    }

    @WrapOperation(method = "present", at = @At(value = "INVOKE", target =
        "Lorg/lwjgl/vulkan/KHRSwapchain;vkQueuePresentKHR(Lorg/lwjgl/vulkan/VkQueue;Lorg/lwjgl/vulkan/VkPresentInfoKHR;)I"))
    private int presentFrame(VkQueue queue, VkPresentInfoKHR info, Operation<Integer> present) {
        long id = Reflex.beginPresent(device.vkDevice(), swapchain);
        if (id == 0) return present.call(queue, info);
        long previous = info.pNext();
        int result = VK10.VK_ERROR_UNKNOWN;
        try (MemoryStack stack = MemoryStack.stackPush()) {
            if (previous == 0 && info.swapchainCount() == 1) {
                var tag = VkPresentIdKHR.calloc(stack).sType$Default().swapchainCount(1).pPresentIds(stack.longs(id));
                info.pNext(tag.address());
            }
            result = present.call(queue, info);
            return result;
        } finally {
            info.pNext(previous);
            Reflex.endPresent(result);
        }
    }
}
