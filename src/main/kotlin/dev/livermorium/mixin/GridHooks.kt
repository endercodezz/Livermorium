package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.v2.WrapWithCondition
import dev.livermorium.SectionGrid
import net.minecraft.client.RotatingSectionStorage
import net.minecraft.client.RotatingSectionStorage.Value
import net.minecraft.client.RotatingSectionStorage.ValueCreator
import net.minecraft.client.SectionUpdateTracker
import net.minecraft.client.renderer.ViewArea
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.client.renderer.chunk.SectionMesh
import net.minecraft.client.renderer.chunk.SectionRenderDispatcher.RenderSection
import net.minecraft.core.SectionPos
import net.minecraft.world.phys.AABB
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyArg
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable

@Mixin(ViewArea::class, SectionUpdateTracker::class)
abstract class GridFactory {
    // The ordinary first reposition still verifies every slot against the actual camera.
    @ModifyArg(method = ["<init>"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/RotatingSectionStorage;<init>(IIILnet/minecraft/client/RotatingSectionStorage\$ValueCreator;)V")], index = 3)
    private fun centered(radius: Int, min: Int, max: Int, creator: ValueCreator<Value>) =
        SectionGrid.centered(radius, creator)
}

@Mixin(RenderSection::class)
abstract class GridSection {
    @Shadow private var bb: AABB? = null

    // A fresh section has no tasks or allocations. Every later assignment still resets it.
    @WrapWithCondition(method = ["setSectionNode"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher\$RenderSection;reset()V")])
    private fun initialized(section: RenderSection) = bb != null

    // These two shared markers have empty close methods and never own GPU allocations.
    @WrapWithCondition(method = ["reset"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/chunk/SectionRenderDispatcher\$RenderSection;releaseSectionMesh(Lnet/minecraft/client/renderer/chunk/SectionMesh;)V")])
    private fun allocated(section: RenderSection, mesh: SectionMesh) =
        mesh !== CompiledSectionMesh.UNCOMPILED && mesh !== CompiledSectionMesh.EMPTY
}

@Mixin(RotatingSectionStorage::class)
abstract class GridMovement {
    @Shadow private lateinit var centerSectionPos: SectionPos
    @Shadow @Final private var radius = 0
    @Shadow @Final private var minY = 0
    @Shadow @Final private var maxY = 0
    @Shadow abstract fun getValue(x: Int, y: Int, z: Int): Value

    @Inject(method = ["repositionCenter"], at = [At("HEAD")], cancellable = true)
    private fun move(next: SectionPos, ci: CallbackInfoReturnable<Boolean>) {
        val old = centerSectionPos
        if (old == next || old.x() == Int.MIN_VALUE) return
        val dx = next.x() - old.x()
        val dz = next.z() - old.z()
        if (dx !in -1..1 || dz !in -1..1) return
        val sample = getValue(old.x(), minY, old.z())
        if (sample !is RenderSection && sample !is SectionUpdateTracker.SectionDirtyState) return
        SectionGrid.shift(old.x(), old.z(), dx, dz, radius) { x, z, newX, newZ ->
            for (y in minY..maxY) {
                getValue(x, y, z).setSectionNode(SectionPos.asLong(newX, y, newZ))
            }
        }
        centerSectionPos = next
        ci.returnValue = true
    }
}
