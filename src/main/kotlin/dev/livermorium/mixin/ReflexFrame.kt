package dev.livermorium.mixin

import dev.livermorium.Reflex
import net.minecraft.client.Minecraft
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Minecraft::class)
abstract class ReflexFrame {
    @Inject(method = ["run"], at = [At("INVOKE", target =
        "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V")])
    private fun beforeInput(ci: CallbackInfo) = Reflex.input()

    @Inject(method = ["renderFrame"], at = [At("HEAD")])
    private fun beforeRender(tick: Boolean, ci: CallbackInfo) = Reflex.render()

    @Inject(method = ["renderFrame"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V", shift = At.Shift.AFTER)])
    private fun afterSubmit(tick: Boolean, ci: CallbackInfo) = Reflex.submitted()
}
