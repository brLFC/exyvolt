package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocAttributionTest {
    /** GPU with [gpuDyn] mW modeled and two CPU clusters totaling [cpuDyn] mW (factor [cpuFactor]). */
    private fun pb(gpuDyn: Double, cpuDyn: Double, battery: Double?, cpuFactor: Double? = null) = PowerBreakdown(
        blocks = listOf(
            BlockPower("CPUCL3", "Prime", 2000, 800.0, 0.5, cpuDyn * 0.25, cpuFactor),
            BlockPower("CPUCL2", "CL2", 2000, 800.0, 0.5, cpuDyn * 0.75, cpuFactor),
            BlockPower("G3D", "GPU", 874, 706.25, 0.9, gpuDyn)
        ),
        batteryMw = battery,
        intervalMs = 2500,
        fromCurve = false
    )

    private fun PowerBreakdown.mw(domain: String) = blocks.single { it.domain == domain }.totalMw
    private fun PowerBreakdown.cpu() = blocks.filter { it.domain != "G3D" }.sumOf { it.totalMw }

    @Test
    fun baseComesOnlyFromReadingsWithTheGpuAndCpuNearlyIdle() {
        // Battery - CPU - light GPU * 0.25.
        assertEquals(1800.0 - 300.0 - 50.0, SocAttribution.baseSample(pb(200.0, 300.0, 1800.0))!!, 1e-9)
        // CPU uses its calibrated factor.
        assertEquals(1800.0 - 600.0 - 50.0, SocAttribution.baseSample(pb(200.0, 300.0, 1800.0, cpuFactor = 2.0))!!, 1e-9)
        assertNull(SocAttribution.baseSample(pb(2000.0, 300.0, 4000.0)))
        assertNull(SocAttribution.baseSample(pb(200.0, 2500.0, 4000.0)))
        assertNull(SocAttribution.baseSample(pb(200.0, 300.0, null)))
        // Never negative.
        assertEquals(0.0, SocAttribution.baseSample(pb(200.0, 1400.0, 1000.0))!!, 1e-9)
    }

    @Test
    fun baseFallsFastAndRisesSlowly() {
        assertEquals(1500.0, SocAttribution.nextBase(null, 1500.0), 1e-9)
        assertEquals(1250.0, SocAttribution.nextBase(1500.0, 1000.0), 1e-9)
        assertEquals(1550.0, SocAttribution.nextBase(1500.0, 2000.0), 1e-9)
    }

    @Test
    fun busyGpuIsTheBatteryMinusBaseAndCpu() {
        // Heavy shader: model reports 4.6 W, battery shows 18 W of GPU draw.
        val out = SocAttribution.measure(pb(4600.0, 500.0, 20_000.0), baseMw = 1500.0, prev = null)
        val gpu = out.blocks.single { it.domain == "G3D" }
        assertEquals(18_000.0, gpu.totalMw, 1e-9)
        assertEquals(18_000.0 / 706.25, gpu.currentA, 1e-9)
        assertTrue(out.gpuMeasured)
        assertTrue(out.batteryMatched)
        assertEquals(1500.0, out.baseMw!!, 1e-9)
        // Rest of device becomes the baseline itself.
        assertEquals(1500.0, out.restMw!!, 1e-9)
        assertFalse(out.overBattery)
        // Light CPU stays untouched.
        assertNull(out.cpuScale)
        assertEquals(500.0, out.cpu(), 1e-9)
    }

    @Test
    fun busyCpuWithIdleGpuTakesTheWholeGap() {
        // Stress-test snapshot: calibrated CPU 11.66 W, idle GPU, battery 19.68 W.
        val stress = pb(40.0, 11_660.0, 19_680.0)
        val out = SocAttribution.measure(stress, baseMw = 1000.0, prev = null)
        val cpu = 19_680.0 - 1000.0 - 40.0
        assertEquals(cpu / 11_660.0, out.cpuScale!!, 1e-9)
        assertEquals(cpu, out.cpu(), 1e-6)
        // All clusters scale proportionally.
        assertEquals(cpu * 0.75, out.mw("CPUCL2"), 1e-6)
        // Idle GPU stays on the model and the displayed remainder is the baseline.
        assertFalse(out.gpuMeasured)
        assertEquals(40.0, out.mw("G3D"), 1e-9)
        assertEquals(1000.0, out.restMw!!, 1e-6)
        // CPU row keeps the same voltage: current scales alongside power.
        assertEquals(out.mw("CPUCL3") / 800.0, out.blocks.single { it.domain == "CPUCL3" }.currentA, 1e-12)
    }

    @Test
    fun cpuEntersAboveTheMeasureLimitAndLeavesBelowTheIdleLimit() {
        val prevMatched = SocAttribution.measure(pb(40.0, 4000.0, 8040.0), 1000.0, null)
        assertEquals(1.75, prevMatched.cpuScale!!, 1e-9)
        // 2 W CPU: below entry threshold, stays on the model.
        val mid = pb(40.0, 2000.0, 5000.0)
        assertTrue(SocAttribution.measure(mid, 1000.0, null) === mid)
        // Already matched on the previous tick, stays active; new scale is smoothed with previous.
        val kept = SocAttribution.measure(mid, 1000.0, prevMatched)
        val raw = (5000.0 - 1000.0 - 40.0) / 2000.0
        assertEquals(1.75 + (raw - 1.75) * SocAttribution.SMOOTH, kept.cpuScale!!, 1e-9)
        // Below 1.5 W returns to the model.
        val low = pb(40.0, 1200.0, 3000.0)
        assertTrue(SocAttribution.measure(low, 1000.0, kept) === low)
    }

    @Test
    fun cpuScaleIsClamped() {
        // Full brightness with a baseline learned in the dark: raw scale would exceed 3x.
        val out = SocAttribution.measure(pb(40.0, 3000.0, 15_000.0), 500.0, null)
        assertEquals(SocAttribution.CPU_SCALE_MAX, out.cpuScale!!, 1e-9)
        // Model above battery: clamped to at least half.
        val over = SocAttribution.measure(pb(40.0, 6000.0, 2500.0), 1000.0, null)
        assertEquals(SocAttribution.CPU_SCALE_MIN, over.cpuScale!!, 1e-9)
    }

    @Test
    fun bothBusySplitTheGapByUncertainty() {
        // Gaming: 3 W calibrated CPU, 3 W modeled GPU, 12 W battery, 1.5 W base -> 4.5 W gap.
        val out = SocAttribution.measure(pb(3000.0, 3000.0, 12_000.0), 1500.0, null)
        val wc = (SocAttribution.CPU_SPREAD * 3000.0).let { it * it }
        val wg = (SocAttribution.GPU_SPREAD * 3000.0).let { it * it }
        val cpu = 3000.0 + 4500.0 * wc / (wc + wg)
        assertEquals(cpu, out.cpu(), 1e-6)
        // CPU absorbs a small share (~8%); GPU takes the rest, and total matches battery - base.
        assertTrue(out.cpuScale!! in 1.10..1.14)
        assertEquals(12_000.0 - 1500.0 - cpu, out.mw("G3D"), 1e-6)
        assertEquals(12_000.0 - 1500.0, out.socMw, 1e-6)
    }

    @Test
    fun measureNeedsBatteryBaseAndLoad() {
        val busy = pb(4600.0, 500.0, 20_000.0)
        assertTrue(SocAttribution.measure(busy, null, null) === busy)
        val charging = pb(4600.0, 5000.0, null)
        assertTrue(SocAttribution.measure(charging, 1500.0, null) === charging)
        // GPU below entry threshold and light CPU: stays on the model.
        val light = pb(600.0, 500.0, 2500.0)
        assertTrue(SocAttribution.measure(light, 1500.0, null) === light)
        assertFalse(light.gpuMeasured)
        assertFalse(light.batteryMatched)
    }

    @Test
    fun alreadyMeasuredGpuStaysMeasuredDownToTheIdleLimitAndIsSmoothed() {
        val prev = SocAttribution.measure(pb(4600.0, 500.0, 5000.0), 1500.0, null)
        assertEquals(3000.0, prev.mw("G3D"), 1e-9)
        // 600 mW modeled: below entry threshold, but matched on previous tick so stays measured.
        val out = SocAttribution.measure(pb(600.0, 500.0, 4000.0), baseMw = 1500.0, prev = prev)
        // Raw reading 2000 mW, smoothed halfway with the previous value.
        assertEquals(2500.0, out.mw("G3D"), 1e-9)
        // Below 400 mW returns to the model.
        val idle = pb(300.0, 500.0, 2500.0)
        assertTrue(SocAttribution.measure(idle, 1500.0, out) === idle)
    }

    @Test
    fun measuredGpuIsNeverNegative() {
        // Battery below base + CPU: GPU clamped to zero, never negative.
        val out = SocAttribution.measure(pb(1000.0, 1200.0, 2000.0), baseMw = 1500.0, prev = null)
        assertEquals(0.0, out.mw("G3D"), 1e-9)
    }
}
