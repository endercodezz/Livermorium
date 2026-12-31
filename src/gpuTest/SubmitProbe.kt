package dev.livermorium.mixin

import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.backend.vulkan.VulkanCommandEncoder
import com.mojang.renderpearl.backend.vulkan.VulkanDevice
import com.mojang.renderpearl.backend.vulkan.VulkanGpuBuffer
import dev.livermorium.SubmitTimes
import java.util.function.Supplier
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

/** Splits one submission into the queue call, the wait for an older frame and deferred releases. */
@Mixin(VulkanCommandEncoder::class)
abstract class SubmitProbe {
    @Shadow @Final private lateinit var device: VulkanDevice

    @Inject(method = ["submit"], at = [At("HEAD")])
    private fun begin(ci: CallbackInfo) = SubmitTimes.begin()

    @Inject(method = ["submit"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue\$Submission;close()V")])
    private fun queueing(ci: CallbackInfo) = SubmitTimes.mark(0)

    @Inject(method = ["submit"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/backend/vulkan/VulkanQueue\$Submission;close()V", shift = At.Shift.AFTER)])
    private fun queued(ci: CallbackInfo) = SubmitTimes.mark(1)

    @Inject(method = ["submit"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/backend/vulkan/VulkanCommandPool;reset()V")])
    private fun waited(ci: CallbackInfo) = SubmitTimes.mark(2)

    @Inject(method = ["submit"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/backend/vulkan/DestructionQueue;rotate()Z")])
    private fun reset(ci: CallbackInfo) = SubmitTimes.mark(3)

    @Inject(method = ["submit"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/backend/vulkan/DestructionQueue;rotate()Z", shift = At.Shift.AFTER)])
    private fun released(ci: CallbackInfo) = SubmitTimes.mark(4)

    @Inject(method = ["submit"], at = [At("RETURN")])
    private fun end(ci: CallbackInfo) = SubmitTimes.end(device.vma())
}

/** Records large buffers only. Small ones come from existing memory blocks. */
@Mixin(VulkanDevice::class)
abstract class BufferProbe {
    @Inject(method = ["createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuBuffer;"], at = [At("HEAD")])
    private fun begin(label: Supplier<String>?, usage: Int, size: Long, ci: CallbackInfoReturnable<GpuBuffer>) = SubmitTimes.creating()

    @Inject(method = ["createBuffer(Ljava/util/function/Supplier;IJ)Lcom/mojang/renderpearl/backend/vulkan/VulkanGpuBuffer;"], at = [At("RETURN")])
    private fun end(label: Supplier<String>?, usage: Int, size: Long, ci: CallbackInfoReturnable<GpuBuffer>) {
        if (size >= 1 shl 20) SubmitTimes.created(label?.get() ?: "buffer", size)
    }
}

@Mixin(VulkanGpuBuffer.Direct::class)
abstract class ReleaseProbe {
    @Inject(method = ["destroy"], at = [At("HEAD")])
    private fun begin(ci: CallbackInfo) = SubmitTimes.creating()

    @Inject(method = ["destroy"], at = [At("RETURN")])
    private fun end(ci: CallbackInfo) {
        val size = (this as Any as VulkanGpuBuffer).size()
        if (size >= 1 shl 20) SubmitTimes.created("free", size)
    }
}
