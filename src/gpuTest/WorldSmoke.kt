package dev.livermorium

import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.TitleScreen
import net.minecraft.world.level.GameType
import net.minecraft.world.level.LevelSettings
import net.minecraft.world.level.WorldDataConfiguration
import net.minecraft.world.level.levelgen.WorldOptions
import net.minecraft.world.level.levelgen.presets.WorldPresets

/** Only present in the opt-in test client, which has its own working directory. */
object WorldSmoke {
    private var started = false
    private var frames = 0
    private val deadline = System.nanoTime() + 100_000_000_000L

    fun tick(mc: Minecraft) {
        if (System.nanoTime() > deadline) {
            error("WORLD TEST TIMEOUT " + mc.gui.screen())
        }
        if (!started && mc.gui.overlay() == null && mc.gui.screen() != null) {
            started = true
            val name = "lv-" + System.currentTimeMillis()
            val settings = LevelSettings(name, GameType.CREATIVE, LevelSettings.DifficultySettings.DEFAULT,
                false, WorldDataConfiguration.DEFAULT)
            mc.createWorldOpenFlows().createFreshLevel(name, settings, WorldOptions(42L, false, false),
                WorldPresets::createNormalWorldDimensions, TitleScreen())
            return
        }
        if (mc.level == null || mc.gui.overlay() != null || !mc.gameRenderer.gameRenderState().shouldRenderLevel) return
        when (++frames) {
            1 -> WorldEffects.choose("Identity")
            80 -> {
                println("WORLD identity " + WorldEffects.status)
                check(WorldEffects.status == "Active: final")
                WorldEffects.choose("Sunlight")
            }
            180 -> {
                println("WORLD sunlight " + WorldEffects.status)
                check(WorldEffects.status == "Active: shadow > deferred")
                mc.reloadResourcePacks()
            }
            260 -> {
                println("WORLD reload " + WorldEffects.status)
                check(WorldEffects.status == "Active: shadow > deferred")
                WorldEffects.choose("zip:" + java.nio.file.Path.of("../../build/packs/Amber.zip").toAbsolutePath().normalize())
            }
            360 -> {
                println("WORLD Amber " + WorldEffects.status)
                check(WorldEffects.status == "Active: composite > final")
                WorldEffects.choose("Off")
            }
            380 -> {
                println("WORLD restored " + WorldEffects.status)
                check(WorldEffects.status == "Off")
                mc.stop()
            }
        }
    }
}
