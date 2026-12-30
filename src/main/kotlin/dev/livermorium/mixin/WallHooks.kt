package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.wrapoperation.Operation
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation
import dev.livermorium.Occupancy
import dev.livermorium.Walls
import net.minecraft.client.renderer.chunk.CompiledSectionMesh
import net.minecraft.client.renderer.chunk.SectionCompiler
import net.minecraft.client.renderer.chunk.VisGraph
import net.minecraft.client.renderer.chunk.VisibilitySet
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.injection.At
import java.util.BitSet

@Mixin(VisGraph::class)
interface GraphAccess {
    @Accessor("bitSet") fun livermoriumSolid(): BitSet
}

@Mixin(CompiledSectionMesh::class)
interface MeshAccess {
    @Accessor("visibilitySet") fun livermoriumVisibility(): VisibilitySet
}

@Mixin(VisibilitySet::class)
abstract class VisibilityHooks : Occupancy {
    override var livermoriumBlocks: BitSet? = null
}

@Mixin(SectionCompiler::class)
abstract class WallHooks {
    // The compiler flood fill overwrites the solid mask. Publish a snapshot with this exact mesh.
    @WrapOperation(method = ["compile"], at = [At("INVOKE", target =
        "Lnet/minecraft/client/renderer/chunk/VisGraph;resolve()Lnet/minecraft/client/renderer/chunk/VisibilitySet;")])
    private fun resolve(graph: VisGraph, original: Operation<VisibilitySet>): VisibilitySet {
        if (!Walls.supported) return original.call(graph)
        val mask = (graph as GraphAccess).livermoriumSolid()
        val snapshot = if (mask.isEmpty) null else mask.clone() as BitSet
        return original.call(graph).also { (it as Occupancy).livermoriumBlocks = snapshot }
    }
}
