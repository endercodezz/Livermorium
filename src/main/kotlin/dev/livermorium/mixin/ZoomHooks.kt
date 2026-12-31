package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.llamalad7.mixinextras.injector.ModifyReturnValue
import dev.livermorium.Controls
import dev.livermorium.GpuMonitor
import net.minecraft.client.Camera
import net.minecraft.client.MouseHandler
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.Hud
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

/** Narrows the view while the zoom key is held. The hand keeps its own field of view. */
@Mixin(Camera::class)
abstract class ZoomHooks {
    @ModifyReturnValue(method = ["calculateFov"], at = [At("RETURN")])
    private fun zoom(fov: Float) = if (Controls.zooming) fov / Controls.ZOOM else fov
}

/** The game's cinematic camera steadies the narrow view. The player's own setting stays as it is. */
@Mixin(MouseHandler::class)
abstract class ZoomMouse {
    @ModifyExpressionValue(method = ["turnPlayer"], at = [At("FIELD", target = "Lnet/minecraft/client/Options;smoothCamera:Z")])
    private fun steady(on: Boolean) = on || Controls.zooming
}

@Mixin(Hud::class)
abstract class MonitorHooks {
    @Inject(method = ["extractRenderState"], at = [At("RETURN")])
    private fun monitor(g: GuiGraphicsExtractor, ci: CallbackInfo) = GpuMonitor.draw(g)
}
