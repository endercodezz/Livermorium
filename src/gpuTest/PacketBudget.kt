package dev.livermorium

/** Client thread only. Bound the delay to later packets by eventually draining the queue normally. */
internal class PacketBudget {
    companion object {
        private val mode = System.getProperty("lv.packetBudget")
        val enabled = mode != null
        var yieldsTotal = 0L
    }

    private var firstYield = 0L
    private var start = 0L
    private var chunks = 0
    private var yields = 0

    fun begin() { chunks = 0 }

    fun deferChunk(now: Long): Boolean {
        if (chunks++ == 0) start = now
        if (now - start < 2_000_000L) return false
        if (mode == "timed") {
            // Give fast clients up to one tick of wall time to absorb a burst across frames.
            if (yields == 0) firstYield = now
            if (now - firstYield >= 50_000_000L) return false
        } else if (yields >= 2) return false
        yields++
        return true
    }

    fun drained() { yields = 0 }
}
