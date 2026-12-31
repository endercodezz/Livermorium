package dev.livermorium

import net.fabricmc.loader.api.FabricLoader

internal object Optimizations {
    var poses = java.lang.Boolean.getBoolean("livermorium.poses") &&
        listOf("immediatelyfast", "entity_model_features", "moreculling", "sodium", "entityculling")
            .none(FabricLoader.getInstance()::isModLoaded)
    var animals = 0L
    var strides = 0L
    var samples = 0L
    var chests = 0L

    // Client-thread counters count attempts, including retries in later frames.
    var distantCopies = 0L
    var deferredCopies = 0L
    private val vanillaChunks = listOf("sodium", "vulkanmod", "bobby", "c2me", "nvidium")
        .none(FabricLoader.getInstance()::isModLoaded)
    val sectionGrid = java.lang.Boolean.getBoolean("livermorium.sectionGrid") && vanillaChunks
    val quietWorkers = java.lang.Boolean.getBoolean("livermorium.quietWorkers") && vanillaChunks
    val localChunks = java.lang.Boolean.getBoolean("livermorium.localChunks") && vanillaChunks
    val chunkBudget = java.lang.Boolean.getBoolean("livermorium.chunkBudget") && vanillaChunks
}
