package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.blaze3d.pipeline.PipelineCache
import com.mojang.blaze3d.pipeline.RenderPipeline
import com.mojang.blaze3d.vertex.BufferBuilder
import com.mojang.blaze3d.vertex.ByteBufferBuilder
import com.mojang.blaze3d.vertex.VertexConsumer
import com.mojang.blaze3d.vertex.VertexFormat
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.device.GpuDevice
import com.mojang.renderpearl.api.pipeline.PrimitiveTopology
import com.mojang.blaze3d.vertex.PoseStack
import com.mojang.renderpearl.api.commands.CommandEncoder
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.pipeline.CompiledRenderPipeline
import com.mojang.renderpearl.api.pipeline.RenderPassLayout
import com.mojang.renderpearl.api.textures.GpuTextureView
import dev.livermorium.Features
import dev.livermorium.Identified
import dev.livermorium.ObjectMotion
import dev.livermorium.RaySupport
import dev.livermorium.RenderedItem
import dev.livermorium.Tagged
import dev.livermorium.Walls
import dev.livermorium.WorldObjects
import net.minecraft.client.Camera
import net.minecraft.client.DeltaTracker
import net.minecraft.client.particle.ParticleEngine
import net.minecraft.client.particle.QuadParticleGroup
import net.minecraft.client.particle.SingleQuadParticle
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.culling.Frustum
import net.minecraft.client.renderer.extract.LevelExtractor
import net.minecraft.client.renderer.state.level.LevelRenderState
import net.minecraft.world.entity.Entity
import net.minecraft.client.renderer.StagedVertexBuffer
import net.minecraft.client.renderer.SubmitNodeCollection
import net.minecraft.client.renderer.SubmitNodeCollector
import net.minecraft.client.renderer.block.MovingBlockRenderState
import net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher
import net.minecraft.client.renderer.blockentity.state.BlockEntityRenderState
import net.minecraft.client.renderer.entity.EntityRenderDispatcher
import net.minecraft.client.renderer.entity.state.EntityRenderState
import net.minecraft.client.renderer.feature.BlockModelFeatureRenderer
import net.minecraft.client.renderer.feature.CustomFeatureRenderer
import net.minecraft.client.renderer.feature.FeatureFrameContext
import net.minecraft.client.renderer.feature.ItemFeatureRenderer
import net.minecraft.client.renderer.feature.ModelFeatureRenderer
import net.minecraft.client.renderer.feature.MovingBlockFeatureRenderer
import net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer
import net.minecraft.client.renderer.item.ItemModelResolver
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.client.renderer.rendertype.PreparedRenderType
import net.minecraft.client.renderer.rendertype.RenderType
import net.minecraft.client.renderer.state.level.CameraRenderState
import net.minecraft.client.renderer.state.level.ParticlesRenderState
import net.minecraft.client.renderer.state.level.PlayerRenderState
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import net.minecraft.world.entity.ItemOwner
import net.minecraft.world.item.Item
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.item.ItemStack
import net.minecraft.world.level.Level
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.block.state.BlockState
import org.lwjgl.system.MemoryUtil
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.gen.Invoker
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyArg
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.util.function.Supplier

/** Every submitted object holds a copy of its pose, so the copy remembers which object it was. */
@Mixin(PoseStack.Pose::class)
abstract class PoseHooks : Tagged {
    @Unique
    private var livermoriumObject = 0

    override var livermoriumTag: Int
        get() = livermoriumObject
        set(value) { livermoriumObject = value }

    @Unique
    override var livermoriumOwner: Any? = null

    @Inject(method = ["copy"], at = [At("RETURN")])
    private fun copied(ci: CallbackInfoReturnable<PoseStack.Pose>) {
        Features.copied(ci.returnValue)
        ObjectMotion.copied(ci.returnValue)
    }
}

@Mixin(EntityRenderDispatcher::class)
abstract class EntityHooks {
    @Inject(method = ["submit"], at = [At("HEAD")])
    private fun begin(state: EntityRenderState, camera: CameraRenderState, x: Double, y: Double, z: Double, poses: PoseStack,
        output: SubmitNodeCollector, ci: CallbackInfo) = WorldObjects.submitting(state)

    @Inject(method = ["submit"], at = [At("RETURN")])
    private fun end(state: EntityRenderState, camera: CameraRenderState, x: Double, y: Double, z: Double, poses: PoseStack,
        output: SubmitNodeCollector, ci: CallbackInfo) {
        Features.done()
        ObjectMotion.done()
    }

    @Inject(method = ["extractEntity"], at = [At("RETURN")])
    private fun extracted(entity: Entity, partial: Float, ci: CallbackInfoReturnable<EntityRenderState>) {
        (ci.returnValue as Identified).livermoriumId = entity.id
    }
}

@Mixin(EntityRenderState::class)
abstract class EntityStateHooks : Identified {
    @Unique
    private var livermoriumEntity = -1

    override var livermoriumId: Int
        get() = livermoriumEntity
        set(value) { livermoriumEntity = value }
}

/** Entities outside the view can still cast a shadow into it. */
@Mixin(LevelExtractor::class)
abstract class ExtractHooks {
    @Inject(method = ["extractVisibleEntities"], at = [At("HEAD")])
    private fun begin(camera: Camera, frustum: Frustum, delta: DeltaTracker, output: LevelRenderState, ci: CallbackInfo) =
        WorldObjects.extracting()

    // Sodium fills the visible list and cancels the method before vanilla's return hook.
    @WrapMethod(method = ["extractVisibleBlockEntities"])
    private fun blocks(camera: Camera, partial: Float, output: LevelRenderState, original: Operation<Void>) {
        Walls.visibleBlocks = Walls.enabled
        try {
            original.call(camera, partial, output)
        } finally {
            Walls.visibleBlocks = false
        }
        WorldObjects.unseenBlocks(camera.position(), partial, output.blockEntityRenderStates)
    }

    @WrapOperation(method = ["extractVisibleEntities"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/extract/LevelExtractor;isEntityVisible(Lnet/minecraft/world/entity/Entity;Lnet/minecraft/client/renderer/culling/Frustum;DDDFJ)Z")])
    private fun hidden(extractor: LevelExtractor, entity: Entity, frustum: Frustum, x: Double, y: Double, z: Double, partial: Float,
        fade: Long, original: Operation<Boolean>): Boolean {
        val visible = original.call(extractor, entity, frustum, x, y, z, partial, fade)
        if (!visible) WorldObjects.unseen(entity, partial, x, y, z)
        return visible && !Walls.hidden(entity, partial)
    }

    @Inject(method = ["extractVisibleEntities"], at = [At("RETURN")])
    private fun end(camera: Camera, frustum: Frustum, delta: DeltaTracker, output: LevelRenderState, ci: CallbackInfo) =
        WorldObjects.extracted(delta.getGameTimeDeltaPartialTick(true))
}

@Mixin(BlockEntityRenderState::class)
interface BlockEntityAccess {
    @Accessor("blockState") fun livermoriumBlock(): BlockState
}

@Mixin(BlockEntityRenderDispatcher::class)
abstract class BlockEntityHooks {
    @Inject(method = ["tryExtractRenderState"], at = [At("HEAD")], cancellable = true)
    private fun cull(block: BlockEntity, partial: Float, overlay: ModelFeatureRenderer.CrumblingOverlay?, outline: Boolean,
        ci: CallbackInfoReturnable<BlockEntityRenderState>) {
        if (!outline && overlay == null && Walls.hidden(block)) ci.returnValue = null
    }

    @Inject(method = ["tryExtractRenderState"], at = [At("RETURN")], cancellable = true)
    private fun shadow(block: BlockEntity, partial: Float, overlay: ModelFeatureRenderer.CrumblingOverlay?, outline: Boolean,
        ci: CallbackInfoReturnable<BlockEntityRenderState>) {
        if (!outline && overlay == null && Walls.hidden(block, ci.returnValue ?: return)) ci.returnValue = null
    }

    @Inject(method = ["submit"], at = [At("HEAD")])
    private fun begin(state: BlockEntityRenderState, poses: PoseStack, output: SubmitNodeCollector, camera: CameraRenderState,
        ci: CallbackInfo) {
        Features.block((state as BlockEntityAccess).livermoriumBlock())
        ObjectMotion.block(state.blockPos.asLong())
    }

    @Inject(method = ["submit"], at = [At("RETURN")])
    private fun end(state: BlockEntityRenderState, poses: PoseStack, output: SubmitNodeCollector, camera: CameraRenderState,
        ci: CallbackInfo) {
        Features.done()
        ObjectMotion.done()
    }
}

@Mixin(ModelFeatureRenderer::class)
abstract class ModelHooks {
    @Inject(method = ["prepareModel"], at = [At("HEAD")])
    private fun begin(submit: ModelFeatureRenderer.Submit<*>, ci: CallbackInfo) {
        Features.building(submit.pose())
        ObjectMotion.building(submit.pose(), submit.model())
    }
}

@Mixin(ItemModelResolver::class)
abstract class ItemModelHooks {
    @Inject(method = ["updateForTopItem"], at = [At("RETURN")])
    private fun resolved(state: ItemStackRenderState, stack: ItemStack, context: ItemDisplayContext, level: Level?,
        owner: ItemOwner?, seed: Int, ci: CallbackInfo) {
        (state as RenderedItem).livermoriumItem = if (stack.isEmpty) null else stack.item
    }
}

@Mixin(ItemStackRenderState::class)
abstract class ItemStateHooks : RenderedItem {
    @Unique private var livermoriumType: Item? = null
    override var livermoriumItem: Item?
        get() = livermoriumType
        set(value) { livermoriumType = value }

    @Inject(method = ["clear"], at = [At("HEAD")])
    private fun reset(ci: CallbackInfo) { livermoriumType = null }

    @WrapMethod(method = ["submit"])
    private fun submit(poses: PoseStack, output: SubmitNodeCollector, light: Int, overlay: Int, outline: Int,
        original: Operation<Void>) {
        Features.item(livermoriumType) { original.call(poses, output, light, overlay, outline) }
    }
}

@Mixin(ItemFeatureRenderer::class)
abstract class ItemHooks {
    @Inject(method = ["prepareSubmit"], at = [At("HEAD")])
    private fun begin(submit: ItemFeatureRenderer.Submit, ci: CallbackInfo) {
        Features.building(submit.pose())
        ObjectMotion.building(submit.pose(), submit.quads().firstOrNull())
    }
}

@Mixin(BlockModelFeatureRenderer::class)
abstract class BlockModelHooks {
    @WrapOperation(method = ["buildGroup"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/BlockModelFeatureRenderer\$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;")])
    private fun begin(submit: BlockModelFeatureRenderer.Submit, original: Operation<RenderType>): RenderType {
        Features.building(submit.pose())
        ObjectMotion.building(submit.pose(), submit.modelParts().firstOrNull())
        return original.call(submit)
    }
}

@Mixin(SubmitNodeCollection::class)
abstract class MovingBlockSubmits {
    @Inject(method = ["submitMovingBlock"], at = [At("HEAD")])
    private fun moving(poses: PoseStack, state: MovingBlockRenderState, outline: Int, ci: CallbackInfo) = ObjectMotion.moving(state)
}

@Mixin(MovingBlockFeatureRenderer::class)
abstract class MovingBlockHooks {
    @WrapOperation(method = ["buildGroup"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/MovingBlockFeatureRenderer\$Submit;movingBlockRenderState()Lnet/minecraft/client/renderer/block/MovingBlockRenderState;")])
    private fun begin(submit: MovingBlockFeatureRenderer.Submit, original: Operation<MovingBlockRenderState>): MovingBlockRenderState =
        original.call(submit).also { ObjectMotion.buildingBlock(it, it.blockState) }
}

@Mixin(ParticleEngine::class)
abstract class ParticleHooks {
    @Inject(method = ["extract"], at = [At("HEAD")])
    private fun begin(output: ParticlesRenderState, frustum: Frustum, camera: Camera, partial: Float, ci: CallbackInfo) =
        ObjectMotion.reading()
}

@Mixin(QuadParticleGroup::class)
abstract class ParticleGroupHooks {
    @WrapOperation(method = ["extractRenderState"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/particle/SingleQuadParticle;extract(Lnet/minecraft/client/renderer/state/level/QuadParticleRenderState;Lnet/minecraft/client/Camera;F)V")])
    private fun extract(particle: SingleQuadParticle, output: QuadParticleRenderState, camera: Camera, partial: Float,
        original: Operation<Void>) {
        ObjectMotion.particle(particle)
        try { original.call(particle, output, camera, partial) } finally { ObjectMotion.particle(null) }
    }
}

@Mixin(QuadParticleRenderState::class)
abstract class ParticleStateHooks {
    @Inject(method = ["add"], at = [At("HEAD")])
    private fun add(layer: SingleQuadParticle.Layer, x: Float, y: Float, z: Float, qx: Float, qy: Float, qz: Float, qw: Float,
        scale: Float, u0: Float, u1: Float, v0: Float, v1: Float, color: Int, light: Int, ci: CallbackInfo) =
        ObjectMotion.quad(x, y, z, qx, qy, qz, qw, scale)
}

@Mixin(CustomFeatureRenderer::class)
abstract class CustomHooks {
    @WrapOperation(method = ["buildGroup"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/CustomFeatureRenderer\$Submit;renderType()Lnet/minecraft/client/renderer/rendertype/RenderType;")])
    private fun begin(submit: CustomFeatureRenderer.Submit, original: Operation<RenderType>): RenderType {
        Features.building(submit.pose())
        ObjectMotion.building(submit.pose(), submit.customGeometryRenderer().javaClass)
        return original.call(submit)
    }
}

@Mixin(RenderTypeFeatureRenderer::class)
abstract class BatchHooks {
    @Inject(method = ["prepareGroup"], at = [At("HEAD")])
    private fun begin(context: FeatureFrameContext, submits: List<*>, ordered: Boolean, ci: CallbackInfo) = reset()

    @Inject(method = ["prepareGroup"], at = [At("RETURN")])
    private fun end(context: FeatureFrameContext, submits: List<*>, ordered: Boolean, ci: CallbackInfo) = reset()

    @Unique
    private fun reset() {
        Features.building(null)
        ObjectMotion.building(null, null)
    }
}

@Mixin(StagedVertexBuffer.Draw::class)
interface StagedDrawAccess {
    @Accessor("format") fun livermoriumFormat(): VertexFormat
    @Accessor("primitiveTopology") fun livermoriumTopology(): PrimitiveTopology
    @Accessor("vertexBufferSlices") fun livermoriumSlices(): List<ByteBufferBuilder.Result>
    @Accessor("vertexCount") fun livermoriumCount(): Int
}

@Mixin(BufferBuilder::class)
interface BuilderAccess {
    @Accessor("vertices") fun livermoriumVertices(): Int
}

/** Every object's vertices pass through one staging buffer before they reach the GPU. */
@Mixin(StagedVertexBuffer::class)
abstract class StagingHooks {
    // Rays read the vertices of mobs right where the game put them.
    @ModifyArg(method = ["<init>"], index = 1, at = [At("INVOKE", ordinal = 1, target =
        "Lnet/minecraft/client/renderer/StagedVertexBuffer\$GpuBufferPool;<init>(Ljava/util/function/Supplier;I)V")])
    private fun readable(usage: Int) = if (RaySupport.disabled) usage else usage or GpuBuffer.USAGE_UNIFORM_TEXEL_BUFFER

    @Inject(method = ["getVertexBuilder"], at = [At("RETURN")])
    private fun append(draw: StagedVertexBuffer.Draw, ci: CallbackInfoReturnable<VertexConsumer>) = ObjectMotion.appending(draw) {
        (draw as Any as StagedDrawAccess).livermoriumCount() + (ci.returnValue as BuilderAccess).livermoriumVertices()
    }

    @Inject(method = ["uploadDrawsToBuffers"], at = [At("HEAD")])
    private fun upload(device: GpuDevice, draws: List<StagedVertexBuffer.Draw>, vertices: GpuBuffer, indices: GpuBuffer?,
        vertexSize: Int, indexSize: Int, ci: CallbackInfo) = ObjectMotion.uploading(draws)
}

@Mixin(targets = ["net.minecraft.client.renderer.feature.RenderTypeFeatureRenderer\$Group"])
abstract class GroupHooks {
    @ModifyExpressionValue(method = ["getOrAddDraw"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/rendertype/RenderType;prepare()Lnet/minecraft/client/renderer/rendertype/PreparedRenderType;")])
    private fun prepared(type: PreparedRenderType) = type.also(Features::prepared)
}

@Mixin(PreparedRenderType::class)
abstract class DrawHooks {
    @Inject(method = ["draw"], at = [At("HEAD")])
    private fun begin(info: StagedVertexBuffer.ExecuteInfo, pass: RenderPass, pipeline: RenderPipeline, ci: CallbackInfo) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        Features.drawing(this as PreparedRenderType)
    }

    @Inject(method = ["draw"], at = [At("RETURN")])
    private fun end(info: StagedVertexBuffer.ExecuteInfo, pass: RenderPass, pipeline: RenderPipeline, ci: CallbackInfo) =
        Features.drawing(null)
}

/** Compiled pipelines do not say what they were made from. The game looks each one up right before it binds it. */
@Mixin(PipelineCache::class)
abstract class PipelineHooks {
    @Inject(method = ["get(Lcom/mojang/blaze3d/pipeline/RenderPipeline;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout\$Subpass;)Lcom/mojang/renderpearl/api/pipeline/CompiledRenderPipeline;"],
        at = [At("HEAD")])
    private fun found(pipeline: RenderPipeline, subpass: RenderPassLayout.Subpass, ci: CallbackInfoReturnable<CompiledRenderPipeline>) =
        Features.compiled(pipeline)
}

/** The last byte of a packed normal is padding. */
@Mixin(BufferBuilder::class)
abstract class NormalHooks {
    @ModifyArg(method = ["setNormal(FFF)Lcom/mojang/blaze3d/vertex/VertexConsumer;", "addVertex(FFFIFFIIFFF)V"], index = 0,
        at = [At("INVOKE", target = "Lcom/mojang/blaze3d/vertex/BufferBuilder;putNormals(JFFF)V")])
    private fun tag(address: Long): Long {
        MemoryUtil.memPutByte(address + 3, Features.current.toByte())
        return address
    }
}

@Mixin(GameRenderer::class)
interface HandAccess {
    @Invoker("renderItemInHand")
    fun livermoriumHand(camera: CameraRenderState, player: PlayerRenderState, depth: GpuTextureView)
}

/** A pack draws the hand together with the world. The game's own hand comes after every pack pass. */
@Mixin(GameRenderer::class)
abstract class HandHooks {
    @WrapOperation(method = ["renderItemInHand"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/CommandEncoder;createRenderPass(Ljava/util/function/Supplier;Lcom/mojang/renderpearl/api/pipeline/RenderPassLayout;Lcom/mojang/renderpearl/api/textures/GpuTextureView;[Lcom/mojang/renderpearl/api/textures/GpuTextureView;)Lcom/mojang/renderpearl/api/commands/RenderPass;")])
    private fun pass(encoder: CommandEncoder, label: Supplier<String>, layout: RenderPassLayout, color: GpuTextureView,
        more: Array<GpuTextureView>, original: Operation<RenderPass>): RenderPass =
        WorldObjects.handPass { original.call(encoder, label, layout, color, more) }

    @Inject(method = ["renderItemInHand"], at = [At("HEAD")], cancellable = true)
    private fun skip(camera: CameraRenderState, player: PlayerRenderState, depth: GpuTextureView, ci: CallbackInfo) {
        if (WorldObjects.handDone) ci.cancel()
    }
}
