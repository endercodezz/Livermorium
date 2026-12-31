package dev.livermorium

/** One immutable timing sample crosses from the local client to its integrated server.
 * No connection, level, packet or chunk survives in this handoff. */
internal object LocalChunks {
    private data class Timing(val end: Long, val elapsed: Long)
    @Volatile private var timing: Timing? = null

    // Only the client thread writes the accumulator.
    private var count = 0
    private var cost = 0L
    private var last = 0L

    fun reset() {
        timing = null
        count = 0
        cost = 0
    }

    fun handled(start: Long, end: Long) {
        if (end - last >= 1_000_000_000L) reset()
        last = end
        cost += end - start
        if (++count == 8) {
            timing = Timing(end, cost)
            count = 0
            cost = 0
        }
    }

    // The integrated server thread reads a consistent snapshot once per ready batch.
    fun limit(credit: Float, outstanding: Int, previous: Int): Int {
        val sample = timing
        return Native.chunkLimit(credit, outstanding, previous, sample?.elapsed ?: 0L,
            if (sample == null) -1L else System.nanoTime() - sample.end)
    }
}
