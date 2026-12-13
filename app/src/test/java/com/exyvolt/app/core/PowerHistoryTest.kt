package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerHistoryTest {

    private fun sampleBreakdown(
        gpuMw: Double,
        cpuMw: Double,
        batMw: Double?,
        baseMw: Double? = 1200.0,
        src: PowerSource = if (batMw != null) PowerSource.COULOMB else PowerSource.ESTIMATE_CHARGING
    ): PowerBreakdown = PowerBreakdown(
        blocks = listOf(
            BlockPower("G3D", "GPU", mhz = 797, mv = 762.5, active = 0.85, dynMw = gpuMw, measuredMw = gpuMw),
            BlockPower("CPUCL2", "Prime", mhz = 2800, mv = 810.0, active = 0.40, dynMw = cpuMw * 0.6, measuredMw = cpuMw * 0.6, coreCount = 1),
            BlockPower("CPUCL0", "Little", mhz = 1500, mv = 650.0, active = 0.50, dynMw = cpuMw * 0.4, measuredMw = cpuMw * 0.4, coreCount = 3)
        ),
        batteryMw = batMw,
        intervalMs = 1000L,
        fromCurve = true,
        baseMw = if (batMw != null) baseMw else null,
        source = src
    )

    @Test
    fun fromBreakdownSeparatesGpuAndCpuAndPreservesMetadata() {
        val pb = sampleBreakdown(gpuMw = 4200.0, cpuMw = 1800.0, batMw = 7200.0, baseMw = 1200.0)
        val pt = PowerHistory.fromBreakdown(pb, gpuTempC = 44.5, timestampMs = 10_000L)
        assertEquals(7.2, pt.batteryW!!, 1e-6)
        assertEquals(4.2, pt.gpuW, 1e-6)
        assertEquals(1.8, pt.cpuW, 1e-6)
        assertEquals(1.2, pt.restW!!, 1e-6)
        assertEquals(44.5, pt.gpuTempC!!, 1e-6)
        assertEquals(797, pt.gpuMhz)
        assertEquals(762.5, pt.gpuMv, 1e-6)
        assertEquals(85, pt.gpuActivePct)
        assertEquals(PowerSource.COULOMB, pt.source)
    }

    @Test
    fun appendEnforcesRingBufferCapacityAndKeepsNewestEntries() {
        var list = emptyList<PowerHistoryPoint>()
        for (i in 1..75) {
            val pt = PowerHistory.fromBreakdown(
                sampleBreakdown(gpuMw = i * 100.0, cpuMw = 500.0, batMw = i * 100.0 + 1500.0),
                gpuTempC = 35.0 + i * 0.1,
                timestampMs = i * 1000L
            )
            list = PowerHistory.append(list, pt, maxSize = PowerHistory.SPARKLINE_CAPACITY)
        }
        assertEquals(60, list.size)
        assertEquals(16_000L, list.first().timestampMs)
        assertEquals(75_000L, list.last().timestampMs)
    }

    @Test
    fun appendResetsWindowAfterLongPauseGap() {
        val p1 = PowerHistory.fromBreakdown(sampleBreakdown(2000.0, 1000.0, 4000.0), gpuTempC = 40.0, timestampMs = 1_000L)
        val p2 = PowerHistory.fromBreakdown(sampleBreakdown(2500.0, 1000.0, 4500.0), gpuTempC = 41.0, timestampMs = 2_000L)
        var list = PowerHistory.append(listOf(p1), p2)
        assertEquals(2, list.size)

        // After a >30 s background pause, stale samples are dropped so sparklines do not draw vertical cliffs.
        val afterPause = PowerHistory.fromBreakdown(sampleBreakdown(1000.0, 500.0, 2200.0), gpuTempC = 36.0, timestampMs = 62_000L)
        list = PowerHistory.append(list, afterPause)
        assertEquals(1, list.size)
        assertEquals(62_000L, list.single().timestampMs)
    }

    @Test
    fun summarizeComputesAveragesAndPeaksAndHandlesChargingNulls() {
        assertNull(PowerHistory.summarize(emptyList()))
        val p1 = PowerHistory.fromBreakdown(sampleBreakdown(2000.0, 1000.0, 4000.0), gpuTempC = 40.0, timestampMs = 1000L)
        val p2 = PowerHistory.fromBreakdown(sampleBreakdown(6000.0, 2000.0, null), gpuTempC = 50.0, timestampMs = 2000L)
        val s = PowerHistory.summarize(listOf(p1, p2))!!
        assertEquals(2, s.count)
        assertEquals(4.0, s.avgBatW!!, 1e-6)
        assertEquals(4.0, s.peakBatW!!, 1e-6)
        assertEquals(4.0, s.avgGpuW, 1e-6)
        assertEquals(6.0, s.peakGpuW, 1e-6)
        assertEquals(1.5, s.avgCpuW, 1e-6)
        assertEquals(2.0, s.peakCpuW, 1e-6)
        assertEquals(45.0, s.avgTempC!!, 1e-6)
        assertEquals(50.0, s.peakTempC!!, 1e-6)
    }

    @Test
    fun toCsvUsesUsDecimalsAndRelativeElapsedSeconds() {
        val p1 = PowerHistory.fromBreakdown(sampleBreakdown(3500.0, 1250.0, 6000.0, baseMw = 1250.0), gpuTempC = 42.3, timestampMs = 100_000L)
        val p2 = PowerHistory.fromBreakdown(sampleBreakdown(4000.0, 1500.0, null), gpuTempC = null, timestampMs = 101_500L)
        val csv = PowerHistory.toCsv(listOf(p1, p2), chipLabel = "Exynos 2600")
        val lines = csv.trim().lines()
        assertEquals("# ExyVolt Telemetry Session (Exynos 2600)", lines[0])
        assertEquals("elapsed_s,battery_w,gpu_w,cpu_w,other_w,gpu_temp_c,gpu_mhz,gpu_mv,gpu_load_pct,source", lines[1])
        assertEquals("0.00,6.000,3.500,1.250,1.250,42.3,797,762.5,85,COULOMB", lines[2])
        assertEquals("1.50,,4.000,1.500,,,797,762.5,85,ESTIMATE_CHARGING", lines[3])
        assertTrue(lines.size == 4)
    }
}
