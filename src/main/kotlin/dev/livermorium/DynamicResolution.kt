package dev.livermorium

import com.mojang.blaze3d.systems.TimerQuery
import net.minecraft.client.Minecraft

/** Render-thread owner of one asynchronous timestamp pair, from level drawing through resolve. */
internal class DynamicResolution private constructor(private val fps: Int, private var level: Int) : AutoCloseable {
    private val timer = TimerQuery()
    private val samples = LongArray(24)
    private var count = 0
    private var recording = false
    private var pending = false
    private var next = 0L
    private var width = 0
    private var height = 0

    fun reset() {
        count = 0
        pending = false
        next = System.nanoTime() + 500_000_000L
    }

    fun begin(w: Int, h: Int): Int {
        val mc = Minecraft.getInstance()
        if (width != w || height != h || mc.gui.screen() != null || mc.gui.overlay() != null || mc.window.isIconified) {
            width = w
            height = h
            reset()
            return level
        }
        val now = System.nanoTime()
        if (now < next || timer.status != TimerQuery.Status.NOT_RECORDING) return level
        if (pending) {
            pending = false
            samples[count++] = timer.get()
            if (count == samples.size) {
                count = 0
                val choice = Native.resolutionStep(fps, level, samples)
                if (choice != level) {
                    level = choice
                    reset()
                    return level
                }
            }
        }
        next = now + 50_000_000L
        timer.beginProfile()
        recording = true
        return level
    }

    fun end() {
        if (recording) {
            timer.endProfile()
            recording = false
            pending = true
        }
    }

    override fun close() {
        end()
        timer.close()
    }

    companion object {
        val targets = listOf(0, 30, 60, 90, 120, 144, 165, 240)
        val ratios = listOf("quality", "balanced", "performance").map { Fsr.modes.getValue(it) }
        val modes = listOf(DlssMode.QUALITY, DlssMode.BALANCED, DlssMode.PERFORMANCE)
        val fsr3 = listOf(Fsr3Mode.QUALITY, Fsr3Mode.BALANCED, Fsr3Mode.PERFORMANCE)
        fun target() = Preferences.read("@targetFps", "0").toIntOrNull()?.takeIf { it in targets } ?: 0

        fun create(utilities: Utilities): DynamicResolution? {
            val fps = target()
            if (fps == 0) return null
            val start = utilities.dlss?.let { modes.indexOf(it) } ?: utilities.fsr3?.let { fsr3.indexOf(it) }
                ?: ratios.indexOf(utilities.fsr?.ratio ?: 1.0)
            return if (start < 0) null else DynamicResolution(fps, start)
        }
    }
}
