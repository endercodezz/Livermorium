package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import com.llamalad7.mixinextras.sugar.Local
import dev.livermorium.Optimizations
import net.minecraft.client.Camera
import net.minecraft.client.SectionUpdateTracker
import net.minecraft.client.renderer.extract.LevelExtractor
import net.minecraft.core.SectionPos
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo
import kotlin.math.abs

/** Limit initial region copies. Existing meshes and edits keep their normal update priority. */
@Mixin(LevelExtractor::class)
abstract class ChunkHooks {
    @Unique private var livermoriumRemaining = 0

    @Inject(method = ["extract"], at = [At("HEAD")])
    private fun resetBudget(ci: CallbackInfo) {
        livermoriumRemaining = 8
    }

    // Only uncompiled sections go through hasAllNeighbors. Returning false keeps the dirty
    // flag set for the next extraction, with no retained region, position or worker task.
    @ModifyExpressionValue(method = ["extract"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/SectionUpdateTracker;hasAllNeighbors(Lnet/minecraft/client/multiplayer/ClientLevel;J)Z")])
    private fun budget(ready: Boolean, @Local(argsOnly = true) camera: Camera,
        @Local dirty: SectionUpdateTracker.SectionDirtyState): Boolean {
        if (!ready || !Optimizations.chunkBudget || dirty.isDirtyFromPlayer) return ready
        val node = dirty.sectionNode
        val eye = camera.blockPosition()
        if (abs(SectionPos.x(node) - (eye.x shr 4)) <= 2 && abs(SectionPos.z(node) - (eye.z shr 4)) <= 2) return true
        if (livermoriumRemaining == 0) return false
        livermoriumRemaining--
        return true
    }
}
