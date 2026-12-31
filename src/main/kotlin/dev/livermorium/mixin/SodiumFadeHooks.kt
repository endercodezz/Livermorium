package dev.livermorium.mixin

import dev.livermorium.SodiumSupport
import dev.livermorium.SodiumTerrain
import net.caffeinemc.mods.sodium.client.render.chunk.UniformBufferManager
import net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegion
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Pseudo
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.ModifyArgs
import org.spongepowered.asm.mixin.injection.invoke.arg.Args

/** Mirror the timestamp Sodium already chose, including its near-camera exemption. */
@Pseudo
@Mixin(targets = ["net.caffeinemc.mods.sodium.client.render.chunk.region.RenderRegionManager"], remap = false)
abstract class SodiumFadeHooks {
    @ModifyArgs(method = ["uploadResults(Lnet/caffeinemc/mods/sodium/client/render/chunk/region/RenderRegion;" +
        "Ljava/util/Collection;Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;)V"],
        require = 0, at = [At("INVOKE", target =
            "Lnet/caffeinemc/mods/sodium/client/render/chunk/UniformBufferManager;writeMeshTimes(III)V")])
    private fun timestamp(args: Args, region: RenderRegion, results: Collection<*>, uniforms: UniformBufferManager) {
        if (SodiumSupport.compatible) SodiumTerrain.uploaded(region, args.get<Int>(1), args.get<Int>(2))
    }
}
