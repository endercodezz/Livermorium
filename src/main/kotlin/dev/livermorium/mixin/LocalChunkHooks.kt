package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import dev.livermorium.Client
import dev.livermorium.LocalChunks
import net.minecraft.client.multiplayer.ClientPacketListener
import net.minecraft.network.Connection
import net.minecraft.server.network.PlayerChunkSender
import net.minecraft.world.level.chunk.LevelChunk
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(ClientPacketListener::class)
abstract class LocalChunkTiming {
    @Shadow abstract fun getConnection(): Connection
    @Unique private var livermoriumStart = 0L

    @Inject(method = ["clearLevel"], at = [At("HEAD")])
    private fun resetTimer(ci: CallbackInfo) = LocalChunks.reset()

    // After the network thread has handed off to the client thread.
    @Inject(method = ["handleLevelChunkWithLight"], at = [At("INVOKE", target =
        "Lnet/minecraft/network/protocol/game/ClientboundLevelChunkWithLightPacket;x()I", ordinal = 0)])
    private fun startTimer(ci: CallbackInfo) {
        if (getConnection().isMemoryConnection) livermoriumStart = System.nanoTime()
    }

    @Inject(method = ["handleLevelChunkWithLight"], at = [At("RETURN")])
    private fun stopTimer(ci: CallbackInfo) {
        if (livermoriumStart == 0L) return
        LocalChunks.handled(livermoriumStart, System.nanoTime())
        livermoriumStart = 0L
    }
}

@Mixin(PlayerChunkSender::class)
abstract class LocalChunkSender {
    @Shadow @Final private var memoryConnection = false
    @Shadow private var batchQuota = 0f
    @Shadow private var unacknowledgedBatches = 0
    @Unique private var livermoriumLimit = 16

    // The first list contains ready chunks sorted by distance. Only its returned
    // prefix is removed from pendingChunks, serialized and counted for the ACK.
    @ModifyExpressionValue(method = ["collectChunksToSend"], at = [At("INVOKE",
        target = "Ljava/util/stream/Stream;toList()Ljava/util/List;", ordinal = 0)])
    private fun localBatch(ready: List<LevelChunk>): List<LevelChunk> {
        if (!memoryConnection || ready.isEmpty() || !Client.isReady()) return ready
        val limit = LocalChunks.limit(batchQuota, unacknowledgedBatches, livermoriumLimit)
        if (limit <= 0) return ready
        livermoriumLimit = limit
        return if (ready.size <= limit) ready else ready.subList(0, limit)
    }
}
