package dev.livermorium.mixin;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import java.util.concurrent.ForkJoinWorkerThread;
import net.minecraft.util.Util;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;

/**
 * Chunk workers can occupy every core. At normal priority they also delay the graphics driver's threads,
 * so the render thread waits for finished GPU work. The pool replaces idle threads, so set each new one.
 */
@Mixin(Util.class)
abstract class WorkerPriority {
    @WrapOperation(method = "lambda$makeExecutor$0", at = @At(value = "INVOKE",
        target = "Ljava/util/concurrent/ForkJoinWorkerThread;setName(Ljava/lang/String;)V"))
    private static void livermorium$yieldToRendering(ForkJoinWorkerThread thread, String name, Operation<Void> original) {
        original.call(thread, name);
        thread.setPriority(Thread.NORM_PRIORITY - 2);
    }
}
