package dev.livermorium;

import java.util.List;
import java.util.Set;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

/** The compact encoder's local slots and the region upload method are version-specific. */
public final class SodiumMixinGate implements IMixinConfigPlugin {
    @Override
    public boolean shouldApplyMixin(String target, String mixin) {
        if (mixin.startsWith("dev.livermorium.mixin.Reflex")) return Boolean.getBoolean("livermorium.reflex");
        // Avoid adding fields and animation callbacks when pose reuse is disabled.
        if (mixin.startsWith("dev.livermorium.mixin.Stride")) return Optimizations.INSTANCE.getPoses();
        if (mixin.equals("dev.livermorium.mixin.WorkerPriority")) return Optimizations.INSTANCE.getQuietWorkers();
        if (mixin.startsWith("dev.livermorium.mixin.LocalChunk")) return Optimizations.INSTANCE.getLocalChunks();
        if (mixin.startsWith("dev.livermorium.mixin.Grid") && !mixin.endsWith("Probe")) return Optimizations.INSTANCE.getSectionGrid();
        return !target.startsWith("net.caffeinemc.mods.sodium.") || SodiumSupport.INSTANCE.getCompatible();
    }

    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> mine, Set<String> others) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
    @Override public void postApply(String target, ClassNode node, String mixin, IMixinInfo info) {}
}
