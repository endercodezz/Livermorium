package dev.livermorium.mixin;

import com.mojang.renderpearl.backend.vulkan.DescriptorPool;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkDescriptorPoolSize;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import static org.lwjgl.vulkan.VK10.*;

/** Room for storage images in raster programs. The game opens another pool when one runs out. */
@Mixin(DescriptorPool.class)
abstract class ImagePool {
    @ModifyArg(method = "<init>", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkDescriptorPoolCreateInfo;pPoolSizes(Lorg/lwjgl/vulkan/VkDescriptorPoolSize$Buffer;)Lorg/lwjgl/vulkan/VkDescriptorPoolCreateInfo;"))
    private VkDescriptorPoolSize.Buffer sizes(VkDescriptorPoolSize.Buffer game) {
        // The constructor's own stack frame is still open.
        VkDescriptorPoolSize.Buffer sizes = VkDescriptorPoolSize.calloc(game.remaining() + 2, MemoryStack.stackGet());
        sizes.put(game.duplicate());
        sizes.get().type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(256);
        sizes.get().type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(256);
        return sizes.flip();
    }
}
