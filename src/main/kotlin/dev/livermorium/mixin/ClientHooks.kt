package dev.livermorium.mixin

import org.spongepowered.asm.mixin.injection.ModifyVariable
import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.pipeline.RenderTarget
import com.mojang.blaze3d.vertex.SectionBufferBuilder
import com.mojang.renderpearl.api.buffers.GpuBuffer
import com.mojang.renderpearl.api.buffers.GpuBufferSlice
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.textures.FilterMode
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import com.mojang.renderpearl.backend.api.GpuDeviceBackend
import com.mojang.renderpearl.frontend.FrontendGpuDevice
import dev.livermorium.BlockIds
import dev.livermorium.Client
import dev.livermorium.WorldEffects
import dev.livermorium.WorldFrame
import dev.livermorium.WorldObjects
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.render.GuiRenderer
import net.minecraft.client.renderer.CloudRenderer
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.LevelTargetBundle
import net.minecraft.client.renderer.RenderPassLayouts
import net.minecraft.client.renderer.SkyRenderer
import net.minecraft.client.renderer.WeatherEffectRenderer
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.feature.FeatureRenderDispatcher
import net.minecraft.client.renderer.oit.OitStage
import net.minecraft.client.renderer.state.level.SkyRenderState
import net.minecraft.client.renderer.texture.TextureAtlas
import net.minecraft.client.renderer.texture.TextureHandle
import net.minecraft.world.level.block.state.BlockState
import org.joml.Matrix4f
import org.joml.Vector4f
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
import java.util.EnumMap
import java.util.Optional
import java.util.OptionalDouble
import java.util.concurrent.CompletableFuture
import java.util.function.Supplier

@Mixin(GuiRenderer::class)
abstract class HudHooks {
    @Inject(method = ["draw"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/GameRenderer;processBlurEffect()V")])
    private fun blur(ci: CallbackInfo) = WorldFrame.blur()

    @WrapOperation(method = ["draw"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/gui/render/GuiRenderer;executeDrawRange(Ljava/util/function/Supplier;Lcom/mojang/blaze3d/pipeline/RenderTarget;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;II)V")])
    private fun range(renderer: GuiRenderer, label: Supplier<String>, target: RenderTarget, transform: GpuBufferSlice,
        start: Int, end: Int, original: Operation<Void>) {
        original.call(renderer, label, target, transform, start, end)
        WorldFrame.replay(target) { layer -> original.call(renderer, label, layer, transform, start, end) }
    }
}

@Mixin(FrontendGpuDevice::class)
interface DeviceAccess {
    @Accessor("backend")
    fun livermoriumBackend(): GpuDeviceBackend
}

@Mixin(Minecraft::class)
abstract class ClientHooks {
    @Inject(method = ["renderFrame"], at = [At("HEAD")])
    private fun frame(tick: Boolean, ci: CallbackInfo) = Client.frame()

    @Inject(method = ["reloadResourcePacks()Ljava/util/concurrent/CompletableFuture;"], at = [At("RETURN")])
    private fun reload(ci: CallbackInfoReturnable<CompletableFuture<Void>>) = Client.reload(ci.returnValue)

    @Inject(method = ["close"], at = [At("HEAD")])
    private fun close(ci: CallbackInfo) = Client.stop()
}

@Mixin(GameRenderer::class)
abstract class WorldHooks {
    @Inject(method = ["render"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/GameRenderer;applyPostEffects()V", shift = At.Shift.AFTER)])
    private fun beforeHud(ci: CallbackInfo) = WorldFrame.beforeHud(Minecraft.getInstance().gameRenderer.mainRenderTarget())

    @Inject(method = ["render"], at = [At("RETURN")])
    private fun afterHud(ci: CallbackInfo) = WorldFrame.afterHud()

    @WrapOperation(method = ["renderLevel"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/LevelRenderer;render(Lcom/mojang/blaze3d/resource/GraphicsResourceAllocator;ZLnet/minecraft/client/renderer/state/level/CameraRenderState;Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;Z)V")])
    private fun world(renderer: LevelRenderer, pool: com.mojang.blaze3d.resource.GraphicsResourceAllocator, outline: Boolean,
        camera: net.minecraft.client.renderer.state.level.CameraRenderState, fog: GpuBufferSlice, consistent: Boolean,
        original: Operation<Void>) {
        WorldEffects.renderWorld(Minecraft.getInstance().gameRenderer.mainRenderTarget(), consistent) {
            original.call(renderer, pool, outline, camera, fog, consistent)
        }
    }

    @ModifyExpressionValue(method = ["mainRenderTarget", "renderItemInHand"], at = [At("FIELD",
        target = "Lnet/minecraft/client/renderer/GameRenderer;mainRenderTarget:Lcom/mojang/blaze3d/pipeline/RenderTarget;")])
    private fun target(main: com.mojang.blaze3d.pipeline.RenderTarget) = WorldEffects.worldTarget ?: main

    /** The camera state lacks view bobbing, so keep the matrix the level is drawn with. */
    @ModifyArg(method = ["renderLevel"], at = [At("INVOKE",
        target = "Lnet/minecraft/client/renderer/ProjectionMatrixBuffer;getBuffer(Lorg/joml/Matrix4f;)Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;")])
    private fun projection(matrix: Matrix4f): Matrix4f {
        WorldEffects.levelProjection = Matrix4f(matrix)
        return WorldEffects.nextJitter(matrix)
    }

    @Inject(method = ["close"], at = [At("HEAD")])
    private fun release(ci: CallbackInfo) {
        WorldFrame.close()
        WorldEffects.close()
    }
}

@Mixin(LevelRenderer::class)
interface LevelAccess {
    @Accessor("targets")
    fun livermoriumTargets(): LevelTargetBundle

    @Accessor("featureRenderDispatcher")
    fun livermoriumFeatures(): FeatureRenderDispatcher

    @Accessor("cloudRenderer")
    fun livermoriumClouds(): CloudRenderer

    @Invoker("shouldRenderClouds")
    fun livermoriumCloudy(): Boolean

    @Accessor("weatherEffectRenderer")
    fun livermoriumWeather(): WeatherEffectRenderer

    @Invoker("executeClassicTransparency")
    fun livermoriumTransparency(chunks: ChunkSectionsToRender, fog: ChunkSectionsToRender.ImprovedFogTextures?,
        features: FeatureRenderDispatcher.PreparedFrame, pass: RenderPass, waterMask: Boolean)
}

/**
 * Splits the main world pass at the opaque boundary while an effect is active. The game keeps
 * its original single pass otherwise.
 */
@Mixin(LevelRenderer::class)
abstract class LevelHooks {
    @Unique
    private var livermoriumTranslucents: ((RenderPass) -> Unit)? = null

    @Unique
    private var livermoriumSolids: ((RenderPass) -> Unit)? = null

    /** Fixed for a frame, because the game prepares clouds before it draws them. */
    @Unique
    private var livermoriumNoClouds = false

    @Unique
    private fun livermoriumMain() = Minecraft.getInstance().gameRenderer.mainRenderTarget()

    @Inject(method = ["render"], at = [At("HEAD")])
    private fun begin(ci: CallbackInfo) {
        livermoriumNoClouds = WorldEffects.hidesClouds
        WorldObjects.collect(Minecraft.getInstance().gameRenderer)
    }

    @ModifyExpressionValue(method = ["render"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher;prepareFrame(Lnet/minecraft/client/renderer/SubmitNodeStorage;)Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher\$PreparedFrame;")])
    private fun batched(frame: FeatureRenderDispatcher.PreparedFrame) = frame.also(WorldObjects::prepared)

    /** Objects drawn by the pack are left out of the game's own passes. */
    @WrapOperation(method = ["executeSolid"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher\$PreparedFrame;executeSolid(Lcom/mojang/renderpearl/api/commands/RenderPass;)V")])
    private fun solid(frame: FeatureRenderDispatcher.PreparedFrame, pass: RenderPass, original: Operation<Void>) {
        if (WorldEffects.splitsTerrain) livermoriumSolids = { original.call(frame, WorldObjects.filter(it)) }
        else original.call(frame, WorldObjects.filter(pass))
    }

    /** Draws into the main target again after its pass has closed. */
    @Unique
    private fun livermoriumContinue(label: String, main: com.mojang.blaze3d.pipeline.RenderTarget, draw: (RenderPass) -> Unit) =
        RenderSystem.getDevice().createCommandEncoder().createRenderPass({ label }, RenderPassLayouts.COLOR_DEPTH,
            main.colorTextureView!!, Optional.empty(), main.depthTextureView!!, OptionalDouble.empty()).use { pass ->
            RenderSystem.bindDefaultUniforms(pass)
            pass.setUniform("WaterMaskSampler", (this as LevelAccess).livermoriumTargets().waterMask.get().colorTextureView,
                RenderSystem.getSamplerCache().getClampToEdge(FilterMode.NEAREST))
            draw(pass)
        }

    /** Objects the game would have drawn right after its terrain. */
    @Unique
    private fun livermoriumObjects(main: com.mojang.blaze3d.pipeline.RenderTarget) {
        val solids = livermoriumSolids ?: return
        livermoriumSolids = null
        WorldEffects.terrainDrawn(main)
        livermoriumContinue("Main objects", main, solids)
    }

    @Inject(method = ["shouldRenderClouds"], at = [At("HEAD")], cancellable = true)
    private fun clouds(ci: CallbackInfoReturnable<Boolean>) { if (livermoriumNoClouds) ci.returnValue = false }

    /** Last call before the main pass opens, with either transparency mode. */
    @Inject(method = ["prepareTranslucents"], at = [At("RETURN")])
    private fun prepare(ci: CallbackInfo) = WorldEffects.begin(livermoriumMain())

    @Inject(method = ["executeClassicTransparency"], at = [At("HEAD")], cancellable = true)
    private fun postpone(chunks: ChunkSectionsToRender, fog: ChunkSectionsToRender.ImprovedFogTextures?,
        features: FeatureRenderDispatcher.PreparedFrame, pass: RenderPass, waterMask: Boolean, ci: CallbackInfo) {
        if (!WorldEffects.splitsWorld || livermoriumTranslucents != null) return
        livermoriumTranslucents = { (this as LevelAccess).livermoriumTransparency(chunks, fog, features, it, waterMask) }
        ci.cancel()
    }

    /** First call after the main pass closes. */
    @Inject(method = ["executeOutline"], at = [At("HEAD")])
    private fun boundary(ci: CallbackInfo) {
        val main = livermoriumMain()
        livermoriumObjects(main)
        val translucents = livermoriumTranslucents ?: return
        try {
            WorldEffects.opaque(main)
            livermoriumContinue("Main translucent", main) { translucents(WorldObjects.filter(it)) }
        } finally { livermoriumTranslucents = null }
    }

    @ModifyArg(method = ["executeOit"], index = 1, at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/feature/FeatureRenderDispatcher\$PreparedFrame;executeOit(Lnet/minecraft/client/renderer/oit/OitStage;Lcom/mojang/renderpearl/api/commands/RenderPass;)V")])
    private fun filterOit(pass: RenderPass) = WorldObjects.filter(pass, oit = true)

    @Inject(method = ["blitClouds"], at = [At("HEAD")], cancellable = true)
    private fun skipClouds(ci: CallbackInfo) { if (WorldObjects.drawsClouds) ci.cancel() }

    @WrapOperation(method = ["executeOit"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/WeatherEffectRenderer;render(Lnet/minecraft/client/renderer/state/level/WeatherRenderState;Lcom/mojang/renderpearl/api/commands/RenderPass;Lnet/minecraft/client/renderer/oit/OitStage;)V")])
    private fun weather(renderer: WeatherEffectRenderer, state: net.minecraft.client.renderer.state.level.WeatherRenderState,
        pass: RenderPass, stage: OitStage, original: Operation<Void>) {
        if (!WorldObjects.drawsWeather) original.call(renderer, state, pass, stage)
    }

    /** Improved transparency already starts its own pass after the opaque one. */
    @Inject(method = ["executeOit"], at = [At("HEAD")])
    private fun boundaryOit(ci: CallbackInfo) {
        val main = livermoriumMain()
        livermoriumObjects(main)
        WorldEffects.opaque(main)
    }

    @Inject(method = ["render"], at = [At("RETURN")])
    private fun end(ci: CallbackInfo) = WorldEffects.finish(livermoriumMain())
}

@Mixin(ChunkSectionsToRender.DrawIndirect::class)
interface TerrainAccess {
    @Accessor("drawGroupsPerLayer")
    fun livermoriumGroups(): EnumMap<ChunkSectionLayer, List<ChunkSectionsToRender.GpuMultiDrawIndexedIndirect>>

    @Accessor("chunkSectionInfos")
    fun livermoriumSections(): GpuBufferSlice
}

/** Geometry and textures of the game's sky. Borrowed for the frame that draws them. */
@Mixin(SkyRenderer::class)
interface SkyAccess {
    @Accessor("celestialsAtlas") fun livermoriumAtlas(): TextureAtlas
    @Accessor("endSkyTexture") fun livermoriumEndTexture(): TextureHandle
    @Accessor("sunBuffer") fun livermoriumSun(): GpuBuffer
    @Accessor("moonBuffer") fun livermoriumMoon(): GpuBuffer
    @Accessor("starBuffer") fun livermoriumStars(): GpuBuffer
    @Accessor("starIndexCount") fun livermoriumStarCount(): Int
    @Accessor("sunriseBuffer") fun livermoriumSunrise(): GpuBuffer
    @Accessor("endSkyBuffer") fun livermoriumEndSky(): GpuBuffer
    @Accessor("endFlashBuffer") fun livermoriumEndFlash(): GpuBuffer
}

/** The game keeps drawing its sky. A pack with sky programs replaces it after the main pass. */
@Mixin(SkyRenderer::class)
abstract class SkyHooks {
    @Inject(method = ["render"], at = [At("HEAD")])
    private fun sky(state: SkyRenderState, pass: RenderPass, fog: Vector4f, ci: CallbackInfo) {
        @Suppress("CAST_NEVER_SUCCEEDS")
        WorldEffects.sky(this as SkyRenderer, state, fog)
    }
}

/** Leaves terrain to the pack's own programs when it has them. */
@Mixin(ChunkSectionsToRender::class)
abstract class TerrainHooks {
    @Inject(method = ["renderLayers"], at = [At("HEAD")], cancellable = true)
    private fun take(layers: Array<ChunkSectionLayer>, sampler: GpuSampler, pass: RenderPass, atlas: GpuTextureView,
        lightmap: GpuTextureView, fog: ChunkSectionsToRender.ImprovedFogTextures?, wireframe: Boolean, stage: OitStage?,
        waterMask: Boolean, ci: CallbackInfo) {
        if (wireframe) return
        val mask = if (!waterMask) null else (Minecraft.getInstance().levelRenderer as LevelAccess).livermoriumTargets()
            .waterMask.get().colorTextureView
        @Suppress("CAST_NEVER_SUCCEEDS")
        if (WorldEffects.takes(this as ChunkSectionsToRender, layers, mask)) ci.cancel()
    }

    @ModifyVariable(method = ["renderLayers"], at = [At("HEAD")], argsOnly = true)
    private fun sharpen(sampler: GpuSampler): GpuSampler = WorldEffects.terrainSampler(sampler)
}

/** Remembers which block a section compiler thread is working on. */
@Mixin(SectionCompiler::class)
abstract class SectionHooks {
    @ModifyExpressionValue(method = ["compile"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/chunk/RenderSectionRegion;getBlockState(Lnet/minecraft/core/BlockPos;)Lnet/minecraft/world/level/block/state/BlockState;")])
    private fun block(state: BlockState): BlockState = state.also { BlockIds.current.set(it) }
}

/** Stores the block state in a word of each packed face that the game leaves unused. */
@Mixin(SectionBufferBuilder::class)
abstract class FaceHooks {
    @Unique
    private var livermoriumFluid = false

    @Inject(method = ["addFluidQuad"], at = [At("HEAD")])
    private fun fluid(ci: CallbackInfo) { livermoriumFluid = true }

    @Inject(method = ["addFluidQuad"], at = [At("RETURN")])
    private fun solid(ci: CallbackInfo) { livermoriumFluid = false }

    @ModifyArg(method = ["addQuad(Lnet/minecraft/client/resources/model/geometry/BakedQuad;FFFIIJ)V"], index = 0,
        at = [At("INVOKE", target = "Lorg/lwjgl/system/MemoryUtil;memPutInt(JI)V", ordinal = 3)])
    private fun state(address: Long): Long {
        MemoryUtil.memPutInt(address + 4, BlockIds.state(livermoriumFluid))
        return address
    }
}
