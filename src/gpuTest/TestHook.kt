package dev.livermorium.mixin

import dev.livermorium.GpuSmoke
import net.minecraft.client.Minecraft
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Minecraft::class)
abstract class TestHook {
    @Inject(method = ["renderFrame"], at = [At("HEAD")])
    private fun test(tick: Boolean, ci: CallbackInfo) = GpuSmoke.tick(Minecraft.getInstance())
}
