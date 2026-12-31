package dev.livermorium

import java.util.Locale
import org.lwjgl.system.MemoryStack
import org.lwjgl.util.vma.Vma
import org.lwjgl.util.vma.VmaBudget

/** Render-thread only. Explains submissions that take longer than 8 ms. */
internal object SubmitTimes {
    private val names = listOf("prepare", "queue", "wait", "pool", "release", "begin")
    private val times = LongArray(6)
    private val recent = ArrayDeque<Pair<Int, String>>()
    private var frame = 0
    private var last = 0L
    private var started = 0L
    private var bytes = 0L
    private var blocks = 0
    var slow = 0
    val totals = LongArray(6)

    fun begin() { last = System.nanoTime() }

    fun mark(index: Int) {
        val now = System.nanoTime()
        times[index] = now - last
        last = now
    }

    fun creating() { started = System.nanoTime() }

    fun created(name: String, size: Long) {
        recent.add(frame to "$name ${size shr 20}MiB ${ms(System.nanoTime() - started)}ms")
    }

    fun end(vma: Long) {
        mark(5)
        memory(vma)
        frame++
        while (recent.isNotEmpty() && recent.first().first < frame - 4) recent.removeFirst()
        if (times.sum() <= 8_000_000) return
        slow++
        for (i in times.indices) totals[i] += times[i]
        println("WORLD submit " + names.indices.joinToString(" ") { "${names[it]}=${ms(times[it])}" } +
            " recent=" + recent.joinToString("; ") { "[-${frame - 1 - it.first}] ${it.second}" })
    }

    /** VMA counts the device memory blocks it owns, including empty space inside them. */
    private fun memory(vma: Long) = MemoryStack.stackPush().use { stack ->
        val budgets = VmaBudget.calloc(16, stack)
        Vma.vmaGetHeapBudgets(vma, budgets)
        val total = budgets.sumOf { it.statistics().blockBytes() }
        val count = budgets.sumOf { it.statistics().blockCount() }
        if (total != bytes || count != blocks) recent.add(frame to "blocks $blocks->$count ${(total - bytes) shr 20}MiB")
        bytes = total
        blocks = count
    }

    private fun ms(ns: Long) = "%.2f".format(Locale.ROOT, ns / 1e6)
}
