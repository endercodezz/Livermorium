package dev.livermorium.mixin

import dev.livermorium.Client
import dev.livermorium.Controls
import net.minecraft.client.KeyMapping
import net.minecraft.client.KeyboardHandler
import net.minecraft.client.MouseHandler
import net.minecraft.client.Options
import net.minecraft.client.input.KeyEvent
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.input.MouseButtonInfo
import com.mojang.blaze3d.platform.InputConstants
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Mutable
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Options::class)
abstract class ControlsHooks {
    @Shadow @Final @Mutable
    lateinit var keyMappings: Array<KeyMapping>

    @Inject(method = ["<init>"], at = [At("INVOKE", target = "Lnet/minecraft/client/Options;load()V")])
    private fun register(ci: CallbackInfo) {
        keyMappings += arrayOf(Controls.settings, Controls.toggle, Controls.monitor, Controls.zoom)
    }
}

// Screens intercept input before Minecraft updates gameplay key mappings.
@Mixin(KeyboardHandler::class)
abstract class MenuKeyboard {
    @Inject(method = ["keyPress"], at = [At("HEAD")], cancellable = true)
    private fun press(window: Long, action: Int, event: KeyEvent, ci: CallbackInfo) {
        if (action == InputConstants.PRESS && Controls.settings.matches(event) && Client.openFromMenu(window)) ci.cancel()
    }
}

@Mixin(MouseHandler::class)
abstract class MenuMouse {
    @Inject(method = ["onButton"], at = [At("HEAD")], cancellable = true)
    private fun press(window: Long, info: MouseButtonInfo, action: Int, ci: CallbackInfo) {
        if (action == InputConstants.PRESS && Controls.settings.matchesMouse(MouseButtonEvent(0.0, 0.0, info))
            && Client.openFromMenu(window)) ci.cancel()
    }
}
