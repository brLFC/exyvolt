package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SocAttributionTest {

    private fun pb(
        gpuActive: Double,
        gpuMhz: Int = 874,
        gpuMv: Double = 706.25,
        gpuDyn: Double = 4000.0,
        cpuDyn: Double = 500.0,
        cpuActive: Double = 0.25,
        battery: Double? = 9000.0,
        cpuFactor: Double? = 1.0,
        source: PowerSource = if (battery != null) PowerSource.COULOMB else PowerSource.ESTIMATE_CHARGING,
        backlight: Double? = 0.30
    ) = PowerBreakdown(
        blocks = listOf(
            BlockPower("G3D", "GPU", gpuMhz, gpuMv, gpuActive, gpuDyn, coreCount = 1),
            BlockPower("CPUCL3", "Prime", 2400, 850.0, cpuActive, cpuDyn * 0.4, cpuFactor, coreCount = 1),
            BlockPower("CPUCL2", "CL2", 2000, 800.0, cpuActive, cpuDyn * 0.6, cpuFactor, coreCount = 3)
        ),
        batteryMw = battery,
        intervalMs = 1000,
        fromCurve = false,
        source = source,
        backlightFraction = backlight
    )

    private fun PowerBreakdown.mw(domain: String) = blocks.single { it.domain == domain }.totalMw
    private fun PowerBreakdown.cpu() = blocks.filter { it.domain != "G3D" }.sumOf { it.totalMw }

    @Test
    fun exactConservationOfEnergyHoldsAcrossEveryWorkload() {
        val cases = listOf(
            // Idle screen
            pb(gpuActive = 0.01, cpuDyn = 120.0, cpuActive = 0.05, battery = 1100.0),
            // Sudden 1.8 W modem TX burst while SoC is idle
            pb(gpuActive = 0.01, cpuDyn = 120.0, cpuActive = 0.05, battery = 2900.0),
            // Heavy 1440p GPU shader on Exynos 2600
            pb(gpuActive = 0.98, gpuMhz = 730, gpuMv = 612.5, cpuDyn = 900.0, cpuActive = 0.2, battery = 9000.0),
            // Heavy all-core CPU benchmark, GPU idle
            pb(gpuActive = 0.0, cpuDyn = 8000.0, cpuActive = 0.95, battery = 14000.0),
            // Light 3D where prior overpredicts total battery draw
            pb(gpuActive = 0.80, gpuMhz = 874, gpuMv = 706.25, cpuDyn = 400.0, cpuActive = 0.1, battery = 2400.0)
        )
        for (sample in cases) {
            val out = SocAttribution.reconcile(sample, baseMw = 1000.0, profile = ChipProfiles.EXYNOS_2600)
            assertEquals(sample.batteryMw!!, out.socMw + out.restMw!!, 1e-3)
            assertFalse(out.overBattery)
            assertTrue(out.blocks.all { it.totalMw >= 0.0 })
            assertTrue(out.restMw!! >= 0.0)
        }
    }

    @Test
    fun heavyGpuAbsorbsShaderIntensityWhileIdleGpuStaysCleanUnderModemBurst() {
        // Heavy 3D game: GPU active 95%, battery 9.0 W, CPU ~1.0 W, base 1.2 W -> GPU absorbs ~6.8 W.
        val game = pb(gpuActive = 0.95, gpuMhz = 730, gpuMv = 612.5, cpuDyn = 1000.0, battery = 9000.0)
        val outGame = SocAttribution.reconcile(game, baseMw = 1200.0, profile = ChipProfiles.EXYNOS_2600)
        assertTrue(outGame.gpuMeasured)
        assertTrue(outGame.mw("G3D") in 6000.0..7200.0)
        assertTrue(outGame.cpu() in 900.0..1200.0)
        assertEquals(9000.0, outGame.socMw + outGame.restMw!!, 1e-3)

        // Sudden +1.5 W modem TX burst while SoC is idle: Rest absorbs the burst, NOT idle GPU/CPU!
        val burst = pb(gpuActive = 0.01, gpuMhz = 226, gpuMv = 487.5, cpuDyn = 120.0, cpuActive = 0.04, battery = 2700.0)
        val outBurst = SocAttribution.reconcile(burst, baseMw = 1000.0, profile = ChipProfiles.EXYNOS_2600)
        assertFalse(outBurst.gpuMeasured)
        assertTrue(outBurst.mw("G3D") < 50.0)
        assertTrue(outBurst.cpu() < 250.0)
        assertTrue(outBurst.restMw!! > 2400.0)
    }

    @Test
    fun exynos1480ScaleInvariantGpuReconcilesEvenWithTinyDtCoefficient() {
        // On Exynos 1480 (s5e8845), DT gpu power-coefficient is 625 (21x smaller than E2600's 13360),
        // so raw dynMw tops out at 396 mW at 1300 MHz 100% load. MAP must still attribute real GPU W!
        val e1480Game = PowerBreakdown(
            blocks = listOf(
                BlockPower("G3D", "GPU", 1300, 750.0, active = 0.95, dynMw = 376.0, coreCount = 1),
                BlockPower("CPUCL1", "Big", 2200, 880.0, active = 0.25, dynMw = 650.0, dynFactor = 1.0, coreCount = 4),
                BlockPower("CPUCL0", "CL0", 1400, 700.0, active = 0.20, dynMw = 150.0, dynFactor = 1.0, coreCount = 4)
            ),
            batteryMw = 5500.0,
            intervalMs = 1000,
            fromCurve = false,
            source = PowerSource.TRAPEZOIDAL
        )
        val out = SocAttribution.reconcile(e1480Game, baseMw = 900.0, profile = ChipProfiles.EXYNOS_1480)
        assertTrue(out.gpuMeasured)
        assertTrue("Expected GPU ~3.7 W on E1480, got ${out.mw("G3D")}", out.mw("G3D") in 3300.0..4100.0)
        assertEquals(5500.0, out.socMw + out.restMw!!, 1e-3)
    }

    @Test
    fun brightnessCompensatedBaseTrackerAdaptsImmediatelyToPanelBacklight() {
        val tracker = SocAttribution.BaseTracker()
        // Learn quiet idle baseline at 10% backlight (battery 1000 mW, tiny SoC load).
        val quietLow = pb(gpuActive = 0.0, cpuDyn = 80.0, cpuActive = 0.03, battery = 1000.0, backlight = 0.10)
        tracker.observe(quietLow, ChipProfiles.EXYNOS_2600)
        val baseLow = tracker.estimateBaseMw(quietLow)
        assertEquals(920.0, baseLow, 1e-6)

        // User raises brightness to 90% (+0.80 * 1200 mW = +960 mW) while launching a heavy GPU load.
        // Base immediately shifts by +960 mW instead of dumping screen power onto the GPU!
        val loadBright = pb(gpuActive = 0.90, cpuDyn = 600.0, cpuActive = 0.25, battery = 6000.0, backlight = 0.90)
        assertNull(tracker.observe(loadBright, ChipProfiles.EXYNOS_2600)) // not quiet -> does not pollute base
        val baseBright = tracker.estimateBaseMw(loadBright)
        assertEquals(920.0 + 0.80 * SocAttribution.OLED_FULL_MW, baseBright, 1e-6)
    }

    @Test
    fun coulombHasZeroEmaLagWhileTrapezoidalSmoothsSteadyAdc() {
        val prev = SocAttribution.reconcile(
            pb(gpuActive = 0.90, battery = 9000.0, source = PowerSource.COULOMB),
            baseMw = 1000.0
        )
        // Drop to 4 W on COULOMB: snaps in 1 tick (zero EMA lag!).
        val curCoulomb = pb(gpuActive = 0.45, battery = 4000.0, source = PowerSource.COULOMB)
        val outCoulomb = SocAttribution.reconcile(curCoulomb, baseMw = 1000.0, prev = prev)
        val outCoulombNoPrev = SocAttribution.reconcile(curCoulomb, baseMw = 1000.0, prev = null)
        assertEquals(outCoulombNoPrev.mw("G3D"), outCoulomb.mw("G3D"), 1e-9)

        // Small steady ripple on TRAPEZOIDAL ADC is gently smoothed while preserving exact sum == battery.
        val prevTrap = SocAttribution.reconcile(
            pb(gpuActive = 0.90, battery = 6000.0, source = PowerSource.TRAPEZOIDAL),
            baseMw = 1000.0
        )
        val nextTrap = pb(gpuActive = 0.90, battery = 6300.0, source = PowerSource.TRAPEZOIDAL)
        val rawTrap = SocAttribution.reconcile(nextTrap, baseMw = 1000.0, prev = null)
        val smoothTrap = SocAttribution.reconcile(nextTrap, baseMw = 1000.0, prev = prevTrap)
        assertTrue(smoothTrap.mw("G3D") > prevTrap.mw("G3D") && smoothTrap.mw("G3D") < rawTrap.mw("G3D"))
        assertEquals(6300.0, smoothTrap.socMw + smoothTrap.restMw!!, 1e-3)
    }

    @Test
    fun chargingModeUsesScaleInvariantGpuPriorAndClearsBatteryMatch() {
        val charging = pb(gpuActive = 0.80, gpuMhz = 730, gpuMv = 643.75, battery = null, source = PowerSource.ESTIMATE_CHARGING)
        val out = SocAttribution.reconcile(charging, baseMw = 1000.0, profile = ChipProfiles.EXYNOS_2600)
        assertEquals(PowerSource.ESTIMATE_CHARGING, out.source)
        assertFalse(out.batteryMatched)
        assertFalse(out.gpuMeasured)
        assertNull(out.restMw)
        assertEquals(SocAttribution.gpuPriorMw(charging.blocks.first(), ChipProfiles.EXYNOS_2600), out.mw("G3D"), 1e-6)
    }
}
