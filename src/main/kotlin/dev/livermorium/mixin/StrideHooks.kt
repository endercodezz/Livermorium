package dev.livermorium.mixin

import dev.livermorium.Optimizations
import dev.livermorium.Stride
import dev.livermorium.Striding
import net.minecraft.client.Minecraft
import net.minecraft.client.model.QuadrupedModel
import net.minecraft.client.model.animal.cow.CowModel
import net.minecraft.client.model.animal.pig.PigModel
import net.minecraft.client.model.geom.ModelPart
import net.minecraft.client.renderer.entity.LivingEntityRenderer
import net.minecraft.client.renderer.entity.state.CowRenderState
import net.minecraft.client.renderer.entity.state.LivingEntityRenderState
import net.minecraft.client.renderer.entity.state.PigRenderState
import net.minecraft.world.entity.LivingEntity
import net.minecraft.world.entity.animal.cow.Cow
import net.minecraft.world.entity.animal.pig.Pig
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Cow::class, Pig::class, CowRenderState::class, PigRenderState::class)
abstract class StrideStorage : Striding {
    override var livermoriumStride: Stride? = null
}

@Mixin(LivingEntityRenderer::class)
abstract class StrideExtraction {
    @Inject(method = ["extractRenderState(Lnet/minecraft/world/entity/LivingEntity;Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;F)V"],
        at = [At("RETURN")])
    private fun stride(entity: LivingEntity, state: LivingEntityRenderState, partial: Float, ci: CallbackInfo) {
        if (state !is Striding) return
        state.livermoriumStride = null
        if (!Optimizations.poses || entity !is Striding || state.distanceToCameraSq < 48 * 48 ||
            state.walkAnimationSpeed <= 0f || state.isBaby || state.scale > 1f ||
            Minecraft.getInstance().gameRenderer.mainCamera().fov < 60f) return
        state.livermoriumStride = entity.livermoriumStride ?: Stride().also { entity.livermoriumStride = it }
    }
}

@Mixin(QuadrupedModel::class)
abstract class StrideHooks {
    @Shadow protected lateinit var rightHindLeg: ModelPart
    @Shadow protected lateinit var leftHindLeg: ModelPart
    @Shadow protected lateinit var rightFrontLeg: ModelPart
    @Shadow protected lateinit var leftFrontLeg: ModelPart

    // The game has already reset the model and updated the head. These two models
    // only apply the two diagonal leg rotations after this point.
    @Inject(method = ["setupAnim(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;)V"],
        at = [At("FIELD", target = "Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;walkAnimationPos:F")],
        cancellable = true)
    private fun stride(state: LivingEntityRenderState, ci: CallbackInfo) {
        val pose = (state as? Striding)?.livermoriumStride ?: return
        if (javaClass != CowModel::class.java && javaClass != PigModel::class.java) return
        if (!pose.reuse(state.ageInTicks, state.walkAnimationPos, state.walkAnimationSpeed)) return
        rightHindLeg.xRot = pose.right
        leftFrontLeg.xRot = pose.right
        leftHindLeg.xRot = pose.left
        rightFrontLeg.xRot = pose.left
        Optimizations.strides++
        ci.cancel()
    }

    @Inject(method = ["setupAnim(Lnet/minecraft/client/renderer/entity/state/LivingEntityRenderState;)V"], at = [At("RETURN")])
    private fun remember(state: LivingEntityRenderState, ci: CallbackInfo) {
        val pose = (state as? Striding)?.livermoriumStride ?: return
        if (javaClass != CowModel::class.java && javaClass != PigModel::class.java) return
        pose.right = rightHindLeg.xRot
        pose.left = leftHindLeg.xRot
        Optimizations.samples++
    }
}
