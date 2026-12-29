package dev.livermorium.mixin

import com.mojang.renderpearl.backend.api.GpuDeviceBackend
import com.mojang.renderpearl.frontend.FrontendGpuDevice
import dev.livermorium.Client
import dev.livermorium.WorldEffects
import net.minecraft.client.renderer.GameRenderer
import net.minecraft.client.Minecraft
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable
import java.util.concurrent.CompletableFuture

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
    @Inject(method = ["render"], at = [At("INVOKE",
        target = "Lnet/minecraft/client/renderer/GameRenderer;applyPostEffects()V",
        shift = At.Shift.AFTER)])
    private fun world(ci: CallbackInfo) =
        WorldEffects.render(Minecraft.getInstance().gameRenderer.mainRenderTarget())

    @Inject(method = ["close"], at = [At("HEAD")])
    private fun release(ci: CallbackInfo) = WorldEffects.close()
}
