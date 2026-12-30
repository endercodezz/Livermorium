package dev.livermorium

import net.fabricmc.loader.api.FabricLoader

internal object Optimizations {
    val chunkBudget = java.lang.Boolean.getBoolean("livermorium.chunkBudget") &&
        listOf("sodium", "vulkanmod", "bobby", "c2me", "nvidium").none(FabricLoader.getInstance()::isModLoaded)
}
