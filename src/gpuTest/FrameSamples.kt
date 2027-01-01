package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import java.nio.file.Path
import java.util.Locale

/** Render-thread only. Pair each submission with its own timestamps, outside the frame limiter. */
internal object FrameSamples {
    private class Frame(val start: Long, var cpu: Long = 0, var gpu: Long = 0) {
        val phases = LongArray(Phase.entries.size)
        var chunkCount = 0
        var maxChunk = 0L
    }
    enum class Phase { SUBMIT, PRESENT, BETWEEN, PACKETS, CHUNKS, TASKS, UPDATES, SETUP }

    private var phase = Phase.SUBMIT
    private var since = 0L
    private var events: FramePauses? = null

    fun chunk(begin: Boolean) {
        if (phase == Phase.PACKETS && begin) mark(Phase.CHUNKS)
        else if (phase == Phase.CHUNKS && !begin) mark(Phase.PACKETS)
    }

    fun mark(next: Phase) {
        if (!recording || frames.isEmpty()) return
        val now = System.nanoTime()
        val frame = frames.last()
        val elapsed = now - since
        frame.phases[phase.ordinal] += elapsed
        if (phase == Phase.CHUNKS) {
            frame.chunkCount++
            frame.maxChunk = maxOf(frame.maxChunk, elapsed)
        }
        since = now
        phase = next
    }

    private val frames = ArrayList<Frame>()
    private val device get() = RenderSystem.getDevice()
    private var pool: com.mojang.renderpearl.api.commands.GpuQueryPool? = null
    private var read = 0
    private var recording = false

    fun start() {
        events = if (java.lang.Boolean.getBoolean("lv.stallProfile")) FramePauses() else null
        frames.clear()
        read = 0
        pool = device.createTimestampQueryPool(64)
        recording = true
    }

    fun begin() {
        if (!recording) return
        check(frames.size - read < 32) { "GPU more than 31 frames behind" }
        device.createCommandEncoder().writeTimestamp(pool!!, 2 * (frames.size % 32))
        val now = System.nanoTime()
        if (frames.isNotEmpty()) frames.last().phases[phase.ordinal] += now - since
        frames.add(Frame(now))
    }

    fun end() {
        if (!recording) return
        val frame = frames.last()
        since = System.nanoTime()
        phase = Phase.SUBMIT
        frame.cpu = since - frame.start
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
        val pauses = events?.finish()
        events = null
        var slowWithGc = 0
        var slowWithWait = 0
        Path.of("$name.csv").toFile().bufferedWriter().use { out ->
            val columns = Phase.entries.joinToString(",") { "${it.name.lowercase()}_ns" }
            out.appendLine("start_ns,cpu_render_ns,gpu_ns,$columns,chunk_count,max_chunk_ns" + if (pauses == null) "" else ",gc_ns,wait_ns")
            frames.forEachIndexed { index, frame ->
                out.append("${frame.start},${frame.cpu},${frame.gpu},")
                val next = frames.getOrNull(index + 1)
                if (next == null) {
                    // There is no following render start to close the last interval.
                    out.appendLine(",".repeat(Phase.entries.size + 1 + if (pauses == null) 0 else 2))
                } else {
                    check(frame.cpu + frame.phases.sum() == next.start - frame.start)
                    out.append(frame.phases.joinToString(","))
                    out.append(",${frame.chunkCount},${frame.maxChunk}")
                    if (pauses != null) {
                        val overlap = pauses(frame.start, next.start)
                        if (next.start - frame.start > 1_000_000_000L / 60) {
                            if (overlap.gc > 0) slowWithGc++
                            if (overlap.wait > 0) slowWithWait++
                        }
                        out.append(",${overlap.gc},${overlap.wait}")
                    }
                    out.appendLine()
                }
            }
        }
        if (pauses != null) println("WORLD overlap $name over16.67ms withGC=$slowWithGc withWait=$slowWithWait")
        fun stats(values: List<Long>): String {
            val sorted = values.sorted()
            check(sorted.first() > 0)
            return listOf(50, 95, 99).joinToString("/") {
                "%.3f".format(Locale.ROOT, sorted[sorted.size * it / 100] / 1e6)
            }
        }
        val intervals = frames.zipWithNext { a, b -> b.start - a.start }
        if (WorldSmoke.part == "present") {
            val present = frames.dropLast(1).map { it.phases[Phase.PRESENT.ordinal] }
            val fps = "%.1f".format(Locale.ROOT, 1e9 / intervals.average())
            println("WORLD output $name fps=$fps presentCpuMs=${stats(present)}")
        }
        val longest = intervals.indices.maxBy { intervals[it] }
        fun ms(ns: Long) = "%.3f".format(Locale.ROOT, ns / 1e6)
        val burst = frames.maxBy { it.phases[Phase.CHUNKS.ordinal] }
        println("WORLD chunks $name peakMs=${ms(burst.phases[Phase.CHUNKS.ordinal])} " +
            "count=${burst.chunkCount} maxSingleMs=${ms(burst.maxChunk)}")
        val breakdown = Phase.entries.joinToString(" ") { "${it.name.lowercase()}=${ms(frames[longest].phases[it.ordinal])}" }
        println("WORLD stalls $name over16.67/33.33/50ms=" +
            listOf(60, 30, 20).joinToString("/") { hz -> intervals.count { it > 1_000_000_000L / hz }.toString() } +
            " max=${ms(intervals[longest])} cpu=${ms(frames[longest].cpu)} gpu=${ms(frames[longest].gpu)} $breakdown")
        println("WORLD bench $name n=$read p50/95/99 ms interval=${stats(intervals)} " +
            "cpu=${stats(frames.map { it.cpu })} gpu=${stats(frames.map { it.gpu })}")
    }
}
