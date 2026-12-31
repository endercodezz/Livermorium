package dev.livermorium.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline;
import com.mojang.renderpearl.backend.vulkan.VulkanRenderPipeline;
import dev.livermorium.Volumes;
import com.mojang.renderpearl.api.pipeline.SpvModule;
import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.VkGraphicsPipelineCreateInfo;
import org.lwjgl.vulkan.VkPipelineRobustnessCreateInfoEXT;
import java.util.List;
import static org.lwjgl.vulkan.VK10.VK_SHADER_STAGE_GEOMETRY_BIT;
import static org.lwjgl.vulkan.EXTPipelineRobustness.*;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

@Mixin(VulkanRenderPipeline.class)
abstract class ImageLayout {
    // Let RenderPearl create and retire all three shader modules on its own device.
    @ModifyExpressionValue(method = "compile", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline$CreateInfo;shaders()Ljava/util/List;"))
    private static List<SpvModule> stages(List<SpvModule> stages) {
        SpvModule geometry = Volumes.middle.get();
        return geometry == null ? stages : List.of(stages.get(0), geometry, stages.get(1));
    }

    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkPipelineShaderStageCreateInfo;stage(I)Lorg/lwjgl/vulkan/VkPipelineShaderStageCreateInfo;"))
    private static int stage(int type, @Local SpvModule shader) {
        return shader == Volumes.middle.get() ? VK_SHADER_STAGE_GEOMETRY_BIT : type;
    }

    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;stageFlags(I)Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;"))
    private static int visibility(int flags) {
        return Volumes.middle.get() == null ? flags : flags | VK_SHADER_STAGE_GEOMETRY_BIT;
    }

    // The enclosing compile call owns the stack frame through vkCreateGraphicsPipelines.
    @ModifyArg(method = "compile", index = 2, at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VK12;vkCreateGraphicsPipelines(Lorg/lwjgl/vulkan/VkDevice;JLorg/lwjgl/vulkan/VkGraphicsPipelineCreateInfo$Buffer;Lorg/lwjgl/vulkan/VkAllocationCallbacks;Ljava/nio/LongBuffer;)I"))
    private static VkGraphicsPipelineCreateInfo.Buffer protect(VkGraphicsPipelineCreateInfo.Buffer info) {
        if (Volumes.bounded.get()) {
            info.get(0).pNext(VkPipelineRobustnessCreateInfoEXT.calloc(MemoryStack.stackGet()).sType$Default()
                .storageBuffers(VK_PIPELINE_ROBUSTNESS_BUFFER_BEHAVIOR_ROBUST_BUFFER_ACCESS_EXT));
        }
        return info;
    }


    @ModifyArg(method = "compile", at = @At(value = "INVOKE",
        target = "Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;descriptorType(I)Lorg/lwjgl/vulkan/VkDescriptorSetLayoutBinding;"))
    private static int type(int type, @Local CompiledRenderPipeline.CreateInfo.Uniform uniform) {
        return Volumes.descriptor(type, uniform);
    }
}
