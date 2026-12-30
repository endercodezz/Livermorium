package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import java.nio.file.Path
import java.util.Locale

/** Render-thread only. Pair each submission with its own timestamps, outside the frame limiter. */
internal object FrameSamples {
    private class Frame(val start: Long, var cpu: Long = 0, var gpu: Long = 0)
    private val frames = ArrayList<Frame>()
    private val device get() = RenderSystem.getDevice()
    private var pool: com.mojang.renderpearl.api.commands.GpuQueryPool? = null
    private var read = 0
    private var recording = false

    fun start() {
        frames.clear()
        read = 0
        pool = device.createTimestampQueryPool(64)
        recording = true
    }

    fun begin() {
        if (!recording) return
        check(frames.size - read < 32) { "GPU more than 31 frames behind" }
        device.createCommandEncoder().writeTimestamp(pool!!, 2 * (frames.size % 32))
        frames.add(Frame(System.nanoTime()))
    }

    fun end() {
        if (!recording) return
        val frame = frames.last()
        frame.cpu = System.nanoTime() - frame.start
        device.createCommandEncoder().writeTimestamp(pool!!, 2 * (frames.lastIndex % 32) + 1)
    }

    fun poll(): Boolean {
        val queries = pool ?: return true
        while (read < frames.size && (!recording || frames.size - read >= 6)) {
            val (a, b) = queries.getValues(2 * (read % 32), 2)
            if (a.isEmpty || b.isEmpty) break
            frames[read++].gpu = ((b.asLong - a.asLong) * device.deviceInfo.timestampPeriod()).toLong()
        }
        return read == frames.size
    }

    fun stop() { recording = false }

    fun report(name: String) {
        check(read == frames.size && read > 60)
        pool!!.close()
        pool = null
        Path.of("$name.csv").toFile().bufferedWriter().use { out ->
            out.appendLine("start_ns,cpu_render_ns,gpu_ns")
            frames.forEach { out.appendLine("${it.start},${it.cpu},${it.gpu}") }
        }
        fun stats(values: List<Long>): String {
            val sorted = values.sorted()
            check(sorted.first() > 0)
            return listOf(50, 95, 99).joinToString("/") {
                "%.3f".format(Locale.ROOT, sorted[sorted.size * it / 100] / 1e6)
            }
        }
        val intervals = frames.zipWithNext { a, b -> b.start - a.start }
        val longest = intervals.indices.maxBy { intervals[it] }
        fun ms(ns: Long) = "%.3f".format(Locale.ROOT, ns / 1e6)
        println("WORLD stalls $name over16.67/33.33/50ms=" +
            listOf(60, 30, 20).joinToString("/") { hz -> intervals.count { it > 1_000_000_000L / hz }.toString() } +
            " max=${ms(intervals[longest])} cpu=${ms(frames[longest].cpu)} gpu=${ms(frames[longest].gpu)}")
        println("WORLD bench $name n=$read p50/95/99 ms interval=${stats(intervals)} " +
            "cpu=${stats(frames.map { it.cpu })} gpu=${stats(frames.map { it.gpu })}")
    }
}
