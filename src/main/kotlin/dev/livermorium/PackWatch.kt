package dev.livermorium

import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executor
import java.util.concurrent.ForkJoinPool

/** One watch per load. Dropping it also discards any outstanding check for the old pack. */
internal class PackWatch(private val path: Path, private val executor: Executor = ForkJoinPool.commonPool()) {
    private data class Stamp(val modified: FileTime, val size: Long, val key: Any?)

    private fun read(): Stamp? = try {
        val file = Files.readAttributes(path, BasicFileAttributes::class.java)
        if (file.isRegularFile) Stamp(file.lastModifiedTime(), file.size(), file.fileKey() ?: file.creationTime()) else null
    } catch (_: IOException) {
        // A save may briefly remove the original or lock it against reads.
        null
    }

    private var previous: Stamp? = null
    private var changed = false
    private var next = System.nanoTime()
    private var pending: CompletableFuture<Stamp?>? = null

    /** On the loading worker, before opening the ZIP so edits during compilation are seen. */
    fun start() {
        previous = read()
    }

    /** On the render thread after loading finishes. Wait for two matching samples after a change. */
    fun poll(now: Long = System.nanoTime()): Boolean {
        val job = pending
        if (job != null) {
            if (!job.isDone) return false
            pending = null
            val current = job.join()
            if (current != previous) {
                previous = current
                changed = true
            } else if (changed && current != null) {
                changed = false
                return true
            }
        }
        if (now - next >= 0) {
            next = now + 500_000_000L
            pending = CompletableFuture.supplyAsync(::read, executor)
        }
        return false
    }
}
