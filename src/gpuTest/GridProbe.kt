package dev.livermorium.mixin

import net.minecraft.client.renderer.LevelRenderer
import net.minecraft.client.renderer.extract.LevelExtractor
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(LevelRenderer::class)
abstract class GridProbe {
    @Unique private val times = LongArray(5)

    @Inject(method = ["invalidateCompiledGeometry"], at = [At("HEAD")])
    private fun start(ci: CallbackInfo) { times[0] = System.nanoTime() }

    @Inject(method = ["invalidateCompiledGeometry"], at = [At("NEW", target = "net/minecraft/client/renderer/ViewArea")])
    private fun cleared(ci: CallbackInfo) { times[1] = System.nanoTime() }

    @Inject(method = ["invalidateCompiledGeometry"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/SectionOcclusionGraph;waitAndReset(Lnet/minecraft/client/renderer/ViewArea;)V")])
    private fun built(ci: CallbackInfo) { times[2] = System.nanoTime() }

    @Inject(method = ["invalidateCompiledGeometry"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/ViewArea;repositionCamera(Lnet/minecraft/core/SectionPos;)Z")])
    private fun ready(ci: CallbackInfo) { times[3] = System.nanoTime() }

    @Inject(method = ["invalidateCompiledGeometry"], at = [At("RETURN")])
    private fun placed(ci: CallbackInfo) {
        times[4] = System.nanoTime()
        println("WORLD grid clear/build/graph/place ms=" + (1..4).joinToString("/") { ((times[it] - times[it - 1]) / 1e6).toString() })
    }
}

@Mixin(LevelExtractor::class)
abstract class TrackerProbe {
    @Unique private var start = 0L

    @Inject(method = ["allChanged"], at = [At("HEAD")])
    private fun begin(ci: CallbackInfo) { start = System.nanoTime() }

    @Inject(method = ["allChanged"], at = [At("RETURN")])
    private fun end(ci: CallbackInfo) {
        println("WORLD tracker ms=${(System.nanoTime() - start) / 1e6}")
    }
}
