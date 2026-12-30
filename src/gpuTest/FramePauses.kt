package dev.livermorium

import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.time.Instant
import jdk.jfr.Recording
import jdk.jfr.consumer.RecordingFile

/** Optional overlap diagnostics. Waits and GC can overlap each other and the measured phases. */
internal class FramePauses {
    private val waits = setOf("jdk.ThreadPark", "jdk.JavaMonitorEnter", "jdk.JavaMonitorWait", "jdk.ThreadSleep")
    private val recording = Recording().apply {
        enable("jdk.GCPhasePause")
        for (event in waits) enable(event).withThreshold(Duration.ofMillis(1)).withoutStackTrace()
        start()
    }

    data class Overlap(val gc: Long, val wait: Long)

    fun finish(): (Long, Long) -> Overlap {
        val wall = Instant.now()
        val mono = System.nanoTime()
        val thread = Thread.currentThread().threadId()
        val file = Files.createTempFile(Path.of("."), "stalls-", ".jfr")
        val pauses = try {
            recording.use {
                it.stop()
                it.dump(file)
            }
            RecordingFile.readAllEvents(file).filter {
                it.eventType.name == "jdk.GCPhasePause" || (it.eventType.name in waits && it.thread?.javaThreadId == thread)
            }
        } finally {
            Files.deleteIfExists(file)
        }
        return { from, to ->
            val start = wall.plusNanos(from - mono)
            val end = wall.plusNanos(to - mono)
            var gc = 0L
            var wait = 0L
            for (event in pauses) {
                if (event.endTime <= start || event.startTime >= end) continue
                val overlap = Duration.between(maxOf(start, event.startTime), minOf(end, event.endTime)).toNanos()
                if (event.eventType.name == "jdk.GCPhasePause") gc += overlap else wait += overlap
            }
            Overlap(gc, wait)
        }
    }
}
