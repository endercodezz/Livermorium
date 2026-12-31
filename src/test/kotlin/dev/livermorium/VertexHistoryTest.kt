package dev.livermorium

import org.junit.Test
import org.lwjgl.system.MemoryUtil

class VertexHistoryTest {
    private fun VertexHistory.put(key: Any, vararg x: Float): Boolean {
        val at = add(key, x.size)
        if (at < 0) return false
        x.forEachIndexed { i, v -> positions[at + i * 3] = v }
        return true
    }

    /** The first coordinate of each current and last vertex. */
    private fun VertexHistory.read() = pairs()?.let { data ->
        try { List(data.remaining() / VertexHistory.STRIDE) { data.getFloat(it * 24) to data.getFloat(it * 24 + 12) } }
        finally { MemoryUtil.memFree(data) }
    }.orEmpty()

    @Test
    fun objectsAreMatchedInAnyOrder() {
        val history = VertexHistory()
        history.begin()
        check(history.put("pig", 1f, 2f) && history.put("cow", 5f) && history.read().isEmpty())
        history.begin()
        check(history.put("cow", 6f) && history.put("new", 9f) && history.put("pig", 3f, 4f))
        check(history.read() == listOf(6f to 5f, 3f to 1f, 4f to 2f)) { history.read() }
    }

    @Test
    fun changedOrMissingObjectsHaveNoHistory() {
        val history = VertexHistory()
        history.begin()
        history.put("pig", 1f, 2f)
        history.put("cow", 5f)
        history.begin()
        history.put("pig", 1f, 2f, 3f)
        check(history.read().isEmpty())
        history.begin()
        // The cow was gone for a frame.
        history.put("cow", 7f)
        check(history.read().isEmpty())
        history.clear()
        check(history.read().isEmpty())
    }

    @Test
    fun duplicatesAndCrowdsAreLeftOut() {
        val history = VertexHistory(limit = 3)
        repeat(2) {
            history.begin()
            check(history.put("pig", 1f, 2f) && !history.put("pig", 8f) && !history.put("herd", 1f, 2f) && history.put("cow", 4f))
        }
        check(history.read().size == 3)
    }
}
