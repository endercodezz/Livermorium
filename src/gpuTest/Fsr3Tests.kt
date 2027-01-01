package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import dev.livermorium.WorldSmoke.after
import dev.livermorium.WorldSmoke.mc
import dev.livermorium.WorldSmoke.ready
import dev.livermorium.WorldSmoke.select

/** Starts and stops FSR 3.1 on the game's device between frames that are still on the GPU. */
internal suspend fun SequenceScope<() -> Boolean>.fsr3() {
    packScene()
    select("Sunlight")
    val device = RenderSystem.getDevice()
    for ((w, h, outW, outH) in listOf(listOf(427, 240, 854, 480), listOf(1280, 720, 1920, 1080), listOf(1920, 1080, 3840, 2160),
        listOf(1280, 720, 1920, 1080))) {
        val report = Fsr3.probe(device, w, h, outW, outH)
        println("WORLD FSR3 $report")
        check(report.startsWith("FSR 3.1.")) { report }
        yield(after(300))
        check(WorldEffects.loaded && WorldEffects.failure == null) { WorldEffects.status }
    }
    check(Fsr3.probe(device, 1920, 1080, 1280, 720) == "Error: Invalid image size")
    var loaded = false
    mc.reloadResourcePacks().thenRun { loaded = true }
    yield { loaded && mc.gui.overlay() == null && WorldEffects.loaded }
    println("WORLD FSR3 ${Fsr3.probe(device, 1280, 720, 1920, 1080)}")
    yield(after(500))
    ready = { false }
    println("WORLD fsr3 passed")
    mc.stop()
    yield { false }
}
