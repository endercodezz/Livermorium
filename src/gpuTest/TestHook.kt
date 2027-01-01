package dev.livermorium.mixin

import com.mojang.blaze3d.platform.Window
import dev.livermorium.WorldDraws
import dev.livermorium.FrameSamples
import dev.livermorium.FrameSamples.Phase
import dev.livermorium.GpuSmoke
import dev.livermorium.LatencyProbe
import dev.livermorium.WorldSmoke
import net.minecraft.client.renderer.rendertype.PreparedRenderType
import net.minecraft.client.renderer.state.level.QuadParticleRenderState
import org.spongepowered.asm.mixin.Shadow
import net.minecraft.client.Minecraft
import net.minecraft.client.MouseHandler
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.ModifyArg
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(Minecraft::class)
abstract class TestHook {
    @Inject(method = ["renderFrame"], at = [At("INVOKE", target = "Lnet/minecraft/client/Minecraft;pauseIfInactive()V")])
    private fun start(tick: Boolean, ci: CallbackInfo) = FrameSamples.begin()

    @Inject(method = ["renderFrame"], at = [At("INVOKE", target = "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V")])
    private fun finish(tick: Boolean, ci: CallbackInfo) {
        FrameSamples.end()
        LatencyProbe.submitting()
    }

    @Inject(method = ["run"], at = [At("INVOKE", target =
        "Lcom/mojang/blaze3d/systems/RenderSystem;pollEvents(Lcom/mojang/blaze3d/platform/SDLEventHandler;)V", shift = At.Shift.AFTER)])
    private fun polled(ci: CallbackInfo) = LatencyProbe.input()

    @Inject(method = ["renderFrame"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/CommandEncoder;submit()V", shift = At.Shift.AFTER)])
    private fun submitted(tick: Boolean, ci: CallbackInfo) = FrameSamples.mark(Phase.BETWEEN)

    @Inject(method = ["renderFrame"], at = [At("INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V")])
    private fun presenting(tick: Boolean, ci: CallbackInfo) = FrameSamples.mark(Phase.PRESENT)

    @Inject(method = ["renderFrame"], at = [At("INVOKE", target = "Lcom/mojang/renderpearl/api/device/GpuSurface;present()V", shift = At.Shift.AFTER)])
    private fun presented(tick: Boolean, ci: CallbackInfo) = FrameSamples.mark(Phase.BETWEEN)

    @Inject(method = ["runTick"], at = [At("INVOKE", target = "Lnet/minecraft/network/PacketProcessor;processQueuedPackets()V")])
    private fun packets(tick: Boolean, ci: CallbackInfo) = FrameSamples.mark(Phase.PACKETS)

    @Inject(method = ["runTick"], at = [At("INVOKE", target = "Lnet/minecraft/client/Minecraft;runAllTasks()V")])
    private fun tasks(tick: Boolean, ci: CallbackInfo) = FrameSamples.mark(Phase.TASKS)

    @Inject(method = ["runTick"], at = [At("INVOKE", target = "Lnet/minecraft/client/Minecraft;runAllTasks()V", shift = At.Shift.AFTER)])
    private fun updates(tick: Boolean, ci: CallbackInfo) = FrameSamples.mark(Phase.UPDATES)

    @Inject(method = ["renderFrame"], at = [At("HEAD")])
    private fun test(tick: Boolean, ci: CallbackInfo) {
        try {
            FrameSamples.mark(Phase.SETUP)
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
    @ModifyArg(method = ["draw"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/RenderPass;drawIndexed(IIIII)V")], index = 0)
    private fun countIndices(count: Int) = count.also { WorldSmoke.prepared.add(it) }
}

// Sunlight only replays feature batches for shadows in this scene.
@Mixin(WorldDraws::class)
abstract class FeatureProbe {
    @ModifyArg(method = ["features"], at = [At("INVOKE", target =
        "Lcom/mojang/renderpearl/api/commands/RenderPass;drawIndexed(IIIII)V")], index = 0)
    private fun countIndices(count: Int) = count.also { WorldSmoke.replayed.add(it) }
}

@Mixin(net.minecraft.client.renderer.blockentity.BlockEntityRenderDispatcher::class)
abstract class ObjectProbe {
    @Inject(method = ["submit"], at = [At("HEAD")])
    private fun countObjects(ci: CallbackInfo) { WorldSmoke.objects++ }
}

@Mixin(net.minecraft.client.multiplayer.ClientPacketListener::class)
abstract class ChunkProbe {
    @Inject(method = ["handleChunkBatchFinished"], at = [At("HEAD")])
    private fun batch(packet: net.minecraft.network.protocol.game.ClientboundChunkBatchFinishedPacket, ci: CallbackInfo) {
        WorldSmoke.batchSizes.accumulateAndGet(packet.batchSize(), ::maxOf)
    }

    // The network thread exits at ensureRunningOnSameThread before reaching the first coordinate.
    @Inject(method = ["handleLevelChunkWithLight"], at = [At("INVOKE", target =
        "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket;x()I", ordinal = 0)])
    private fun beginChunk(ci: CallbackInfo) = FrameSamples.chunk(true)

    @Inject(method = ["handleLevelChunkWithLight"], at = [At("RETURN")])
    private fun endChunk(ci: CallbackInfo) = FrameSamples.chunk(false)
}
