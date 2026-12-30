package dev.livermorium

/** Client thread only. After two yields drain normally so later packets cannot starve. */
internal class PacketBudget {
    companion object {
        val enabled = java.lang.Boolean.getBoolean("lv.packetBudget")
        var yieldsTotal = 0L
    }

    private var start = 0L
    private var chunks = 0
    private var yields = 0

    fun begin() { chunks = 0 }

    fun deferChunk(now: Long): Boolean {
        if (chunks++ == 0) start = now
        if (yields >= 2 || now - start < 2_000_000L) return false
        yields++
        return true
    }

    fun drained() { yields = 0 }
}
