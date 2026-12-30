package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.ModifyReturnValue
import com.mojang.blaze3d.platform.FramerateLimitTracker
import dev.livermorium.Preferences
import dev.livermorium.WorldEffects
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At

@Mixin(FramerateLimitTracker::class)
abstract class LimitHooks {
    @ModifyReturnValue(method = ["getFramerateLimit"], at = [At("RETURN")])
    private fun limit(original: Int): Int {
        if (!WorldEffects.loaded || WorldEffects.paused || Preferences.read("@quality", "custom") != "performance") return original
        val cap = Preferences.read("@limit", "0").toIntOrNull() ?: return original
        return if (cap in 30..240) minOf(original, cap) else original
    }
}
