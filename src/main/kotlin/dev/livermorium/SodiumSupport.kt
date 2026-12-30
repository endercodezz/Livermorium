package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import net.fabricmc.loader.api.FabricLoader

internal object SodiumSupport {
    val compatible = FabricLoader.getInstance().run {
        getModContainer("sodium").orElse(null)?.metadata?.version?.friendlyString == "0.9.4+mc26.4" &&
            !isModLoaded("iris") && !isModLoaded("nvidium") && !isModLoaded("vulkanmod")
    }

    val enabled get() = compatible && RenderSystem.getDevice().deviceInfo.features().run {
        multiDrawIndirect() && nonZeroFirstInstance()
    }
}
