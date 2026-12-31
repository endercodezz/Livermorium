package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition
import dev.livermorium.Optimizations
import net.minecraft.client.model.Model
import net.minecraft.client.model.animal.cow.CowModel
import net.minecraft.client.model.animal.pig.PigModel
import net.minecraft.client.model.`object`.chest.ChestModel
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Reuse only consecutive identical poses in a single batch. Each instance still supplies its
 * own transform, light, tint and overlay. StrideHooks handles distant leg movement separately. */
@Mixin(ModelFeatureRenderer::class)
abstract class AnimationHooks {
    @Unique private var livermoriumModel: Model<*>? = null
    @Unique private var livermoriumState: Any? = null

    @Inject(method = ["buildGroup"], at = [At("HEAD"), At("RETURN")])
    private fun clearPose(ci: CallbackInfo) {
        livermoriumModel = null
        livermoriumState = null
    }

    @WrapWithCondition(method = ["prepareModel"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/model/Model;setupAnim(Ljava/lang/Object;)V")])
    private fun animate(model: Model<*>, state: Any?): Boolean {
        if (!Optimizations.poses) return true
        val same = livermoriumModel === model
        val last = livermoriumState
        livermoriumModel = model
        livermoriumState = state
        if (!same) return true
        if (model.javaClass == ChestModel::class.java && state is Float && state == last) {
            Optimizations.chests++
            return false
        }
        // These two vanilla models inherit QuadrupedModel's four animation inputs.
        if ((model.javaClass == CowModel::class.java || model.javaClass == PigModel::class.java) &&
            state is LivingEntityRenderState && last is LivingEntityRenderState &&
            state.distanceToCameraSq >= 16 * 16 && state.xRot == last.xRot && state.yRot == last.yRot &&
            state.walkAnimationSpeed == last.walkAnimationSpeed && state.walkAnimationPos == last.walkAnimationPos) {
            Optimizations.animals++
            return false
        }
        return true
    }
}
