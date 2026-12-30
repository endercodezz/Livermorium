package dev.livermorium.mixin

import com.llamalad7.mixinextras.injector.ModifyExpressionValue
import dev.livermorium.PacketBudget
import java.util.Queue
import net.minecraft.client.Minecraft
import net.minecraft.network.PacketProcessor
import net.minecraft.network.protocol.Packet
import net.minecraft.network.protocol.game.ClientboundLevelChunkWithLightPacket
import org.spongepowered.asm.mixin.Final
import org.spongepowered.asm.mixin.Mixin
import org.spongepowered.asm.mixin.Shadow
import org.spongepowered.asm.mixin.Unique
import org.spongepowered.asm.mixin.gen.Accessor
import org.spongepowered.asm.mixin.injection.At
import org.spongepowered.asm.mixin.injection.Inject
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo

@Mixin(targets = ["net.minecraft.network.PacketProcessor\$ListenerAndPacket"])
interface QueuedPacketAccess {
    @Accessor("packet") fun livermoriumPacket(): Packet<*>
}

/** Only the local client's queue may yield. The integrated server uses a separate processor. */
@Mixin(PacketProcessor::class)
abstract class PacketHooks {
    @Shadow @Final private lateinit var packetsToBeHandled: Queue<*>
    @Unique private val livermoriumBudget = PacketBudget()
    @Unique private var livermoriumPacing = false

    @Inject(method = ["processQueuedPackets"], at = [At("HEAD")])
    private fun beginDrain(ci: CallbackInfo) {
        val client = Minecraft.getInstance()
        livermoriumPacing = client.isSameThread && client.packetProcessor() === (this as Any) &&
            client.hasSingleplayerServer() && client.level != null && client.gui.screen() == null
        if (livermoriumPacing) livermoriumBudget.begin() else livermoriumBudget.drained()
    }

    // Stop before polling. The next drain resumes with the same packet and preserves FIFO order.
    @ModifyExpressionValue(method = ["processQueuedPackets"], at = [At("INVOKE", target = "Ljava/util/Queue;isEmpty()Z")])
    private fun yieldBeforeChunk(empty: Boolean): Boolean {
        if (!livermoriumPacing) return empty
        if (empty) {
            livermoriumBudget.drained()
            return true
        }
        val head = packetsToBeHandled.peek() as? QueuedPacketAccess ?: return false
        if (head.livermoriumPacket() !is ClientboundLevelChunkWithLightPacket) return false
        if (!livermoriumBudget.deferChunk(System.nanoTime())) return false
        PacketBudget.yieldsTotal++
        return true
    }
}
