package dev.livermorium

import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile

/** One diagnostic round in the hidden client. Never block on a GPU query or write during the sample. */
internal class FrameProfile {
    private val recording = Recording().apply {
        enable("jdk.GCPhasePause")
        start()
    }
    private val gpu = ArrayList<Float>()
    private val passes = linkedMapOf<String, MutableList<Float>>()

    fun sample(frame: Int) {
        if (!Client.timing || frame % 8 != 0) return
        gpu.add(WorldEffects.gpuMs)
        for ((name, ms) in WorldEffects.passTimes()) passes.getOrPut(name) { ArrayList() }.add(ms)
    }

    fun report(name: String, frames: List<Long>) {
        val now = Instant.now()
        val end = System.nanoTime()
        val file = Files.createTempFile(Path.of("."), "pauses-", ".jfr")
        val pauses = try {
            recording.use {
                it.stop()
                it.dump(file)
            }
            RecordingFile.readAllEvents(file).filter { it.eventType.name == "jdk.GCPhasePause" }
        } finally {
            Files.deleteIfExists(file)
        }
        val slow = frames.zipWithNext().filter { (a, b) -> b - a >= 5_000_000L }
        val overlap = slow.count { (a, b) ->
            pauses.any { it.startTime < now.plusNanos(b - end) && it.endTime > now.plusNanos(a - end) }
        }
        println("WORLD profile $name frames>=5ms=${slow.size} withGC=$overlap " +
            "maxMs=${frames.zipWithNext { a, b -> b - a }.max() / 1e6}")
        if (Client.timing) {
            check(passes.keys.containsAll(listOf("shadow", "gbuffers_terrain", "gbuffers_water", "final"))) { passes.keys }
            val means = passes.mapValues { it.value.average() }
            println("WORLD GPU $name samples=${gpu.size} mean=${gpu.average()} " +
                "p95=${gpu.sorted()[gpu.size * 95 / 100]} passes=$means")
        }
    }
}
