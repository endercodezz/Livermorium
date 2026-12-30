package dev.livermorium

import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.renderpearl.api.commands.GpuQueryPool
import com.mojang.renderpearl.api.commands.RenderPass

/** Test client only. Sample whole frames, including every call of each measured stage. */
object IrisTimes {
    private var pool: GpuQueryPool? = null
    private val names = ArrayList<String>()
    private val totals = mutableMapOf<String, Double>()
    private var samples = 0
    private var active = false
    private val shadow by lazy {
        Class.forName("net.irisshaders.iris.shadows.ShadowRenderingState").getMethod("areShadowsCurrentlyBeingRendered")
    }

    fun mark(name: String, pass: RenderPass? = null) {
        if (!active) return
        val queries = pool ?: return
        val key = if (pass != null && shadow.invoke(null) == true) "shadow" else name
        check(names.size < queries.size())
        if (pass != null) pass.writeTimestamp(queries, names.size)
        else RenderSystem.getDevice().createCommandEncoder().writeTimestamp(queries, names.size)
        names.add(key)
    }

    fun frame(index: Int) {
        active = false
        val device = RenderSystem.getDevice()
        pool?.let { queries ->
            if (names.isNotEmpty()) {
                val values = queries.getValues(0, names.size)
                if (values.any { it.isEmpty }) return
                for (i in names.indices step 2) {
                    check(names[i] == names[i + 1])
                    val ms = (values[i + 1].asLong - values[i].asLong) * device.deviceInfo.timestampPeriod() / 1e6
                    totals.merge(names[i], ms, Double::plus)
                }
                samples++
                names.clear()
            }
        }
        if (index % 16 == 0) {
            if (pool == null) pool = device.createTimestampQueryPool(64)
            active = true
        }
    }

    fun report(name: String) {
        active = false
        pool?.close()
        pool = null
        names.clear()
        println("WORLD Iris GPU $name samples=$samples ms=" + totals.mapValues { it.value / samples })
        check(samples > 0 && totals.keys.containsAll(listOf("terrain", "fullscreen", "final"))) { totals }
        totals.clear()
        samples = 0
    }
}
