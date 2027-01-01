package dev.livermorium

import dev.livermorium.Headless.Companion.headless
import org.junit.Test

/** Runs the real ray probe on a headless device. */
class RayProbeTest {
    @Test
    fun tracesOnARealDevice() = headless { gpu ->
        try {
            val report = RaySupport.trace(gpu.handles + longArrayOf(gpu.queue.address(), gpu.family.toLong()))
            println("RAY PROBE ${gpu.name} | $report | ${RaySupport.metrics}")
            check(report.startsWith("Ray Query ")) { report }
            check(checkNotNull(RaySupport.metrics).let { it.blasBytes > 0 && it.tlasBytes > 0 && it.scratchBytes > 0 && it.rays > 0 })
        } finally { RaySupport.clearMetrics() }
    }
}
