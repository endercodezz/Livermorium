package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod
import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.mojang.renderpearl.api.commands.RenderPass
import com.mojang.renderpearl.api.textures.GpuSampler
import com.mojang.renderpearl.api.textures.GpuTextureView
import dev.livermorium.IrisTimes
import net.minecraft.client.renderer.chunk.ChunkSectionLayer
import net.minecraft.client.renderer.chunk.ChunkSectionsToRender
import net.minecraft.client.renderer.oit.OitStage
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Pseudo
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(ChunkSectionsToRender::class)
abstract class TerrainProbe {
    @WrapMethod(method = ["renderLayers"])
    private fun measure(layers: Array<ChunkSectionLayer>, sampler: GpuSampler, pass: RenderPass, atlas: GpuTextureView,
        lightmap: GpuTextureView, fog: ChunkSectionsToRender.ImprovedFogTextures?, wireframe: Boolean, stage: OitStage?,
        mask: Boolean, original: Operation<Void>) {
        IrisTimes.mark("terrain", pass)
        original.call(layers, sampler, pass, atlas, lightmap, fog, wireframe, stage, mask)
        IrisTimes.mark("terrain", pass)
    }
}

@Pseudo
@Mixin(targets = ["net.irisshaders.iris.pipeline.CompositeRenderer"], remap = false)
abstract class CompositeProbe {
    @Inject(method = ["renderAll"], at = [At("HEAD"), At("RETURN")])
    private fun measure(ci: CallbackInfo) = IrisTimes.mark("fullscreen")
}

@Pseudo
@Mixin(targets = ["net.irisshaders.iris.pipeline.FinalPassRenderer"], remap = false)
abstract class FinalProbe {
    @Inject(method = ["renderFinalPass"], at = [At("HEAD"), At("RETURN")])
    private fun measure(ci: CallbackInfo) = IrisTimes.mark("final")
}
