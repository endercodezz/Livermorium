package dev.livermorium.mixin

import com.mojang.blaze3d.platform.Window
import dev.livermorium.FrameSamples
import dev.livermorium.GpuSmoke
import dev.livermorium.WorldSmoke
import net.minecraft.client.renderer.rendertype.PreparedRenderType
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import org.spongepowered.asm.mixin.Shadow
import net.minecraft.client.Minecraft
import net.minecraft.client.MouseHandler
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Minecraft::class)
abstract class TestHook {
    @Inject(method = ["renderFrame"], at = [At("INVOKE", target = "Lnet/minecraft/client/Minecraft;pauseIfInactive()V")])
    private fun start(tick: Boolean, ci: CallbackInfo) = FrameSamples.begin()

    @Inject(method = ["renderFrame"], at = [At("INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V")])
    private fun finish(tick: Boolean, ci: CallbackInfo) = FrameSamples.end()

    @Inject(method = ["renderFrame"], at = [At("HEAD")])
    private fun test(tick: Boolean, ci: CallbackInfo) {
        try {
            FrameSamples.poll()
            GpuSmoke.tick(Minecraft.getInstance())
        } catch (e: Throwable) {
            // The crash screen would keep a failed run alive for minutes.
            e.printStackTrace()
            Runtime.getRuntime().halt(1)
        }
    }
}

/** Keeps the test window hidden. Rendering and presentation still use the real GPU. */
@Mixin(Window::class)
abstract class HiddenWindow {
    @Inject(method = ["show"], at = [At("HEAD")], cancellable = true)
    private fun hide(ci: CallbackInfo) {
        if (!java.lang.Boolean.getBoolean("lv.showWindow")) ci.cancel()
    }
}

/** Leaves the cursor to whoever is using the computer. */
@Mixin(MouseHandler::class)
abstract class FreeMouse {
    @Inject(method = ["grabMouse"], at = [At("HEAD")], cancellable = true)
    private fun leave(ci: CallbackInfo) = ci.cancel()
}

@Mixin(QuadParticleRenderState::class)
abstract class ParticleProbe {
    @Shadow private var particleCount = 0

    @Inject(method = ["submit"], at = [At("HEAD")])
    private fun batch(ci: CallbackInfo) {
        WorldSmoke.largestBatch = maxOf(WorldSmoke.largestBatch, particleCount)
    }
}

@Mixin(PreparedRenderType::class)
abstract class DrawProbe {
    @Inject(method = ["draw"], at = [At("HEAD")])
    private fun drawCount(ci: CallbackInfo) { WorldSmoke.draws++ }
}

@Mixin(net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher::class)
abstract class ObjectProbe {
    @Inject(method = ["submit"], at = [At("HEAD")])
    private fun countObjects(ci: CallbackInfo) { WorldSmoke.objects++ }
}
