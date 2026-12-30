package dev.livermorium

/** One extraction on the client thread. Charge elapsed time only after the first distant copy. */
internal class ChunkBudget {
    private var start = 0L
    private var admitted = 0

    fun reset() { admitted = 0 }

    fun admit(now: Long): Boolean {
        if (admitted == 0) start = now
        // Guarantee progress after a pause and bound the subsequent burst of worker submissions.
        if (admitted >= 32 || (admitted >= 2 && now - start >= 500_000L)) return false
        admitted++
        return true
    }
}
