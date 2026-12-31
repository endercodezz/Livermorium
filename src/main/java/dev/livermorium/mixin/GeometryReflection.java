package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.ModifyExpressionValue;
import com.mojang.renderpearl.frontend.shaders.SPIRVModule;
import dev.livermorium.Volumes;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

@Mixin(SPIRVModule.class)
abstract class GeometryReflection {
    @ModifyExpressionValue(method = "doReflection", at = @At(value = "INVOKE",
        target = "Lcom/mojang/renderpearl/frontend/shaders/SpvUtil;executionModel(Lcom/mojang/renderpearl/api/pipeline/ShaderType;)I"))
    private int executionModel(int model) {
        return Volumes.middle.get() == (Object)this ? 3 : model; // SpvExecutionModelGeometry
    }
}
