package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class DnaMathTest {

    private val lsbMax77775 = 0.5 * 2 * 5 / 65536.0 // mAh per QH:QL unit (multiplier 2, fg_resistor 5)

    /**
     * Synthetic sampler output: counter stepping down by [stepLsb] every 351.6 ms (MAX77775 update
     * cadence), sampled every [periodUs] us, matching real fg_data (QH and QL in lowercase hex).
     */
    private fun syntheticOutput(
        start: Long = 0x05AC_F8B8L,
        stepLsb: Int = 648,
        periodUs: Long = 70_000,
        durationUs: Long = 4_500_000,
        vcellRaw: Int = 0xC3EA,
        currentUa: Int = -506_000,
        gpuKhz: Int = 653_000,
        phaseUs: Long = 120_000
    ): String = buildString {
        appendLine("B 41000")
        var t = 0L
        while (t < durationUs) {
            val updates = ((t + phaseUs) / 351_600L).toInt()
            val c = (start - updates.toLong() * stepLsb) and 0xFFFF_FFFFL
            val qh = (c shr 16).toInt()
            val ql = (c and 0xFFFF).toInt()
            appendLine("S $t ${t + 48_000} 0x09:0x${"%04x".format(vcellRaw)} 0x4d:0x${"%04x".format(qh)} 0x4e:0x${"%04x".format(ql)} c:$currentUa f:$gpuKhz")
            t += periodUs
        }
        appendLine("E 43500")
    }

    @Test
    fun parsesSamplerOutput() {
        val seg = DnaMath.parseSegment(syntheticOutput())
        assertEquals(41000, seg.tempStartMilliC)
        assertEquals(43500, seg.tempEndMilliC)
        val first = seg.samples.first()
        assertEquals(24_000L, first.tUs) // read midpoint
        assertEquals(0x05AC_F8B8L, first.counter)
        assertEquals((0xC3EA * 78.125).toInt(), first.vcellUv)
        assertEquals(-506_000, first.currentRaw)
        assertEquals(653_000, first.gpuKhz)
    }

    @Test
    fun samplesWithoutFuelGaugeStillParse() {
        val seg = DnaMath.parseSegment("B \nS 10 20 c:-300000 f:226000\nE ")
        assertNull(seg.tempStartMilliC)
        assertNull(seg.samples.single().counter)
        assertEquals(-300_000, seg.samples.single().currentRaw)
    }

    @Test
    fun counterDeltaHandlesWrap() {
        assertEquals(512L, DnaMath.counterDelta(0xFFFF_FF00L, 0x0000_0100L))
        assertEquals(-512L, DnaMath.counterDelta(0x0000_0100L, 0xFFFF_FF00L))
        assertEquals(-648L, DnaMath.counterDelta(0x05AC_F8B8L, 0x05AC_F630L))
    }

    @Test
    fun tornReadIsDropped() {
        val seg = DnaMath.parseSegment(syntheticOutput())
        val samples = seg.samples.toMutableList()
        // QH read before update and QL after wrap: +65536 jump.
        val bad = samples[10]
        samples[10] = bad.copy(counter = (bad.counter!! + 65_536L) and 0xFFFF_FFFFL)
        val clean = DnaMath.dropTornReads(samples)
        assertEquals(samples.size - 1, clean.size)
        assertTrue(clean.none { it.tUs == bad.tUs })
    }

    @Test
    fun regressionRecoversTheCurrentFromTheStaircase() {
        // 648 units every 351.6 ms = 1843 units/s = ~506 mA.
        // At fixed 70 ms polling (5 * 70 = 350 ms vs 351.6 ms), worst-case beat-frequency aliasing
        // across 4.5 s is ~70 ms / 4.2 s (~1.7%); transition-edge OLS stays strictly inside 2%.
        val expectedRate = 648 / 0.3516
        for (phase in listOf(0L, 40_000L, 90_000L, 175_000L, 200_000L, 290_000L, 330_000L)) {
            val seg = DnaMath.parseSegment(syntheticOutput(phaseUs = phase))
            val rate = DnaMath.counterRatePerSecond(seg.samples)!!
            assertTrue("phase $phase: $rate vs $expectedRate", abs(rate - expectedRate) / expectedRate < 0.02)
        }
    }

    @Test
    fun transitionEdgeRegressionIsInvariantToPlateauTruncation() {
        // Trimming leading/trailing duplicate reads within the first or last flat plateau must not
        // alter the estimated rate at all (eliminating ±1.5–2.3% plateau-phase slope bias).
        val seg = DnaMath.parseSegment(syntheticOutput(phaseUs = 10_000L))
        val fullRate = DnaMath.counterRatePerSecond(seg.samples)!!
        val firstVal = seg.samples.first().counter
        val lastVal = seg.samples.last().counter
        val leadDups = seg.samples.takeWhile { it.counter == firstVal }.size
        val trailDups = seg.samples.takeLastWhile { it.counter == lastVal }.size
        assertTrue("need leading plateau duplicates", leadDups >= 3)
        assertTrue("need trailing plateau duplicates", trailDups >= 3)

        val trimmedStart = seg.samples.drop(leadDups - 1)
        val trimmedEnd = seg.samples.dropLast(trailDups - 1)
        val trimmedBoth = seg.samples.drop(leadDups - 1).dropLast(trailDups - 1)
        assertEquals(fullRate, DnaMath.counterRatePerSecond(trimmedStart)!!, 1e-9)
        assertEquals(fullRate, DnaMath.counterRatePerSecond(trimmedEnd)!!, 1e-9)
        assertEquals(fullRate, DnaMath.counterRatePerSecond(trimmedBoth)!!, 1e-9)
    }

    @Test
    fun abbaTempDeltaCancelsLinearChassisWarming() {
        // Die warms +1.0 C/segment linearly, while UV runs 0.8 C cooler than stock.
        val dt = DnaMath.blockTempDelta(a1 = 60.0, b1 = 60.2, b2 = 61.2, a2 = 63.0)
        assertEquals(-0.8, dt, 1e-9)
    }

    @Test
    fun regressionSurvivesCounterWrap() {
        val seg = DnaMath.parseSegment(syntheticOutput(start = 0x0000_0800L))
        val rate = DnaMath.counterRatePerSecond(seg.samples)!!
        assertTrue(abs(rate - 648 / 0.3516) / (648 / 0.3516) < 0.03)
    }

    @Test
    fun segmentPowerUsesTheCounterWhenScaled() {
        val seg = DnaMath.parseSegment(syntheticOutput())
        val p = DnaMath.segmentPower(seg.samples, lsbMax77775, null)!!
        assertEquals(DnaMath.Source.COULOMB, p.source)
        assertEquals(506.0, p.currentMa, 15.0)
        assertEquals(0xC3EA * 78.125 / 1e6, p.voltageV, 1e-6)
        assertEquals(p.currentMa * p.voltageV, p.powerMw, 1e-9)
    }

    @Test
    fun segmentPowerFallsBackToDriverCurrent() {
        val seg = DnaMath.parseSegment(syntheticOutput())
        val p = DnaMath.segmentPower(seg.samples, null, null)!!
        assertEquals(DnaMath.Source.SAMPLED, p.source)
        assertEquals(506.0, p.currentMa, 1e-9)
    }

    @Test
    fun scaleCalibrationPicksTheMatchingMultiplier() {
        val rate = 648 / 0.3516
        assertEquals(lsbMax77775, DnaMath.pickLsbMah(rate, 506.0, 5)!!, 1e-12)
        // Older PMIC revision (multiplier 1): real current would be half.
        assertEquals(lsbMax77775 / 2, DnaMath.pickLsbMah(rate, 253.0, 5)!!, 1e-12)
        // Without fg_resistor in device tree, common candidates still find the scale.
        assertEquals(lsbMax77775, DnaMath.pickLsbMah(rate, 500.0, null)!!, 1e-12)
        // Nothing matches (+/-30%) or current too low: do not guess a scale.
        assertNull(DnaMath.pickLsbMah(rate, 900.0, 5))
        assertNull(DnaMath.pickLsbMah(rate, 10.0, 5))
    }

    @Test
    fun statsUseStudentT() {
        val s = DnaMath.stats(listOf(1.0, 2.0, 3.0, 4.0, 5.0))
        assertEquals(5, s.n)
        assertEquals(3.0, s.mean, 1e-12)
        assertEquals(1.5811388, s.sd, 1e-6)
        assertEquals(2.776 * 1.5811388 / Math.sqrt(5.0), s.ci95, 1e-6)
        assertEquals(1.96, DnaMath.tCritical95(100), 0.0)
        assertTrue(DnaMath.stats(listOf(7.0)).ci95.isNaN())
    }

    @Test
    fun abbaBlocksCancelLinearDrift() {
        assertEquals(listOf(false, true, true, false, false, true, true, false), DnaMath.abbaOrder(2))
        // Stock 1000 mW, curve 900 mW, and everything drifts up 10 mW per segment (warming).
        val saving = DnaMath.blockSaving(a1 = 1000.0, b1 = 910.0, b2 = 920.0, a2 = 1030.0)
        assertEquals(100.0, saving, 1e-12)
    }

    @Test
    fun verdictFollowsTheInterval() {
        fun st(mean: Double, ci: Double, n: Int = 6) = DnaMath.Stats(n, mean, 1.0, ci)
        assertEquals(DnaMath.Verdict.SAVES, DnaMath.verdict(st(120.0, 40.0), 0))
        assertEquals(DnaMath.Verdict.NO_DIFFERENCE, DnaMath.verdict(st(20.0, 40.0), 0))
        assertEquals(DnaMath.Verdict.COSTS_MORE, DnaMath.verdict(st(-80.0, 40.0), 0))
        assertEquals(DnaMath.Verdict.INCONCLUSIVE, DnaMath.verdict(st(120.0, 40.0, n = 2), 0))
        assertEquals(DnaMath.Verdict.UNSTABLE, DnaMath.verdict(st(120.0, 40.0), 3))
    }

    private val g3d = listOf(
        FvPoint("G3D", 0, 980000, 743750, 743750),
        FvPoint("G3D", 1, 903000, 712500, 712500),
        FvPoint("G3D", 2, 874000, 706250, 706250),
        FvPoint("G3D", 3, 797000, 668750, 668750),
        FvPoint("G3D", 4, 730000, 643750, 643750),
        FvPoint("G3D", 5, 653000, 612500, 612500),
        FvPoint("G3D", 6, 605000, 606250, 606250),
        FvPoint("G3D", 7, 557000, 587500, 587500),
        FvPoint("G3D", 8, 509000, 562500, 562500),
        FvPoint("G3D", 9, 461000, 537500, 537500),
        FvPoint("G3D", 10, 408000, 531250, 531250),
        FvPoint("G3D", 11, 356000, 525000, 525000),
        FvPoint("G3D", 12, 298000, 518750, 518750),
        FvPoint("G3D", 13, 226000, 487500, 487500),
        FvPoint("G3D", 14, 180000, 487500, 487500)
    )

    @Test
    fun lockLevelAvoidsTheTopAndPrefersTheBiggestSaving() {
        val steps = listOf(-8, -6, -5, -4, -4, -3, -3, -2, -2, -1, -1, 0, 0, 0, 0)
        val avail = g3d.map { it.rateKhz }.toSet()
        val idx = DnaMath.chooseLockLevel(g3d, steps, avail)!!
        val khz = g3d[idx].rateKhz
        assertTrue(khz in DnaMath.LOCK_MIN_KHZ..DnaMath.LOCK_MAX_KHZ)
        assertEquals(797000, khz) // 4 steps at 797 MHz save more than 4 steps at 730 MHz
    }

    @Test
    fun lockLevelNeedsALoweredLevel() {
        assertNull(DnaMath.chooseLockLevel(g3d, List(15) { 0 }, emptySet()))
        // Only top level lowered: still usable (no alternative in the preferred band).
        val onlyTop = List(15) { if (it == 0) -3 else 0 }
        assertEquals(0, DnaMath.chooseLockLevel(g3d, onlyTop, emptySet()))
    }

    @Test
    fun neighborIsTheLevelBelowOrAbove() {
        val levels = listOf(226000, 298000, 356000, 653000, 980000)
        assertEquals(356000, DnaMath.neighborKhz(653000, levels))
        assertEquals(298000, DnaMath.neighborKhz(226000, levels))
        assertNull(DnaMath.neighborKhz(700000, levels))
        assertNotNull(DnaMath.neighborKhz(980000, levels))
    }

    @Test
    fun sampledDriverPowerUsesPerSampleLoadedVoltageWhenPresent() {
        // Without fg_data (e.g. Exynos 1580 s2mf301), dna_sample.sh emits v:<uV> alongside c:<uA>.
        val raw = """
            B 32000
            S 0 1000 c:-1000000 v:3800000 f:864000
            S 100000 101000 c:-2000000 v:3600000 f:864000
            E 33000
        """.trimIndent()
        val parsed = DnaMath.parseSegment(raw)
        assertEquals(2, parsed.samples.size)
        assertEquals(3_800_000, parsed.samples[0].vbatUv)
        assertEquals(3_600_000, parsed.samples[1].vbatUv)
        // Mean instantaneous power: (1000 mA * 3.8 V + 2000 mA * 3.6 V) / 2 = (3800 + 7200) / 2 = 5500 mW.
        // Using idle fallback voltage (4.2 V) would have wrongly reported 6300 mW.
        val seg = DnaMath.segmentPower(parsed.samples, lsbMah = null, fallbackVoltageV = 4.2, rawInMa = false)!!
        assertEquals(DnaMath.Source.SAMPLED, seg.source)
        assertEquals(5500.0, seg.powerMw, 1e-6)
        assertEquals(3.7, seg.voltageV, 1e-6)
    }

    @Test
    fun clockOptionsListsAllLoweredDriverClocksAndMarksRecommended() {
        val steps = listOf(-8, -6, -5, -4, -4, -3, -3, -2, -2, -1, -1, 0, 0, 0, 0)
        val avail = g3d.map { it.rateKhz }.filter { it >= 226_000 }.toSet()
        val opts = DnaMath.clockOptions(g3d, steps, avail)
        assertEquals(11, opts.size)
        assertEquals(980, opts.first().mhz)
        assertEquals(408, opts.last().mhz)
        val rec = opts.filter { it.recommended }
        assertEquals(1, rec.size)
        assertEquals(797_000, rec.single().khz)
        assertEquals(50.0, opts.first().dropMv, 1e-6)
    }

    @Test
    fun resolveLockLevelHonorsManualClockAndRejectsUnloweredOrMissing() {
        val steps = listOf(-8, -6, -5, -4, -4, -3, -3, -2, -2, -1, -1, 0, 0, 0, 0)
        val avail = g3d.map { it.rateKhz }.toSet()
        // Auto matches chooseLockLevel (797 MHz, index 3)
        assertEquals(3, DnaMath.resolveLockLevel(g3d, steps, avail, requestedKhz = null))
        // Explicit top clock (980 MHz, index 0) is allowed when lowered
        assertEquals(0, DnaMath.resolveLockLevel(g3d, steps, avail, requestedKhz = 980_000))
        // Unlowered clock (226 MHz, step 0) is rejected
        assertNull(DnaMath.resolveLockLevel(g3d, steps, avail, requestedKhz = 226_000))
        // Clock absent from driver table is rejected
        assertNull(DnaMath.resolveLockLevel(g3d, steps, avail - 980_000, requestedKhz = 980_000))
    }

    @Test
    fun clockOptionsFromCurveMatchesFvmapSteps() {
        val curva = g3d.map { p ->
            val target = if (p.rateKhz >= 605_000) p.origUv - 4 * HardwareSpec.STEP_UV else p.origUv
            CurvaPoint(p.index, p.rateKhz / 1000, target)
        }
        val opts = DnaMath.clockOptionsFromCurve(g3d, curva, g3d.map { it.rateKhz }.toSet())
        assertEquals(listOf(980, 903, 874, 797, 730, 653, 605), opts.map { it.mhz })
        assertTrue(opts.all { it.dropSteps == -4 })
        assertEquals(797, opts.single { it.recommended }.mhz)
    }

    @Test
    fun burstGuardRejectsAsymmetricExternalSpikesNeutralBetweenStockAndUv() {
        // Real Block 1 from 20261209-1547 E2600 log: A1 spiked +3 W above A2 (12217 vs 9237 mW).
        assertTrue(DnaMath.isBurstContaminated(a1 = 12216.9, b1 = 9173.7, b2 = 8977.3, a2 = 9237.3))
        // Symmetric opposite spike on B2 (UV) is rejected identically.
        assertTrue(DnaMath.isBurstContaminated(a1 = 8700.0, b1 = 8200.0, b2 = 11200.0, a2 = 8750.0))
        // Clean real Block 7 & 8 (small intra-pair spread): kept cleanly.
        assertTrue(!DnaMath.isBurstContaminated(a1 = 8723.4, b1 = 8287.3, b2 = 8253.2, a2 = 8752.6))
        assertTrue(!DnaMath.isBurstContaminated(a1 = 8949.4, b1 = 8344.6, b2 = 8106.1, a2 = 8824.0))
    }

    @Test
    fun parsesSegmentCpuActivePercentage() {
        val raw = """
            B 55000
            CB cpu  1000 0 500 8000 500 0 0 0 0 0
            S 0 1000 c:-1000000 v:3800000 f:730000
            CE cpu  1150 0 600 8700 550 0 0 0 0 0
            E 56000
        """.trimIndent()
        // Delta busy = 150 + 100 = 250; delta idle = 700 + 50 = 750; total = 1000 -> 25.0%.
        val parsed = DnaMath.parseSegment(raw)
        assertEquals(25.0, parsed.cpuActivePct!!, 1e-6)
    }

    @Test
    fun exynos2400InterpolatedClocksAndExynos1480SafeBandWork() {
        // Exynos 2400: fvmap points (648, 710, 806, 883, 937, 1095 MHz) sit between driver clocks
        // (650, 700, 800, 900, 1000, 1095 MHz). All lowered driver clocks must appear via interpCeil!
        val e2400G3d = ChipProfiles.EXYNOS_2400.referenceG3d.reversed().mapIndexed { i, (mhz, uv) ->
            FvPoint("G3D", i, mhz * 1000, uv, uv)
        }
        val steps2400 = List(e2400G3d.size) { -4 }
        val avail2400 = ChipProfiles.EXYNOS_2400.gpuFreqsKhz.toSet()
        val opts2400 = DnaMath.clockOptions(e2400G3d, steps2400, avail2400)
        // Intermediate clocks like 800, 900, 1000 MHz are now selectable!
        assertTrue(opts2400.any { it.khz == 800_000 && it.index == -1 })
        assertTrue(opts2400.any { it.khz == 900_000 && it.index == -1 })
        assertTrue(opts2400.any { it.khz == 1_000_000 && it.index == -1 })
        val auto2400 = DnaMath.resolveLockTarget(e2400G3d, steps2400, avail2400, null)!!
        assertEquals(800_000, auto2400.khz) // 82% of 1095 MHz = 897 MHz -> picks 800 MHz instead of old 545 MHz!

        // Exynos 1480: max clock 1300 MHz -> safe band extends to 1066 MHz (82%), so 1025 MHz is in safe band!
        val e1480G3d = ChipProfiles.EXYNOS_1480.referenceG3d.reversed().mapIndexed { i, (mhz, uv) ->
            FvPoint("G3D", i, mhz * 1000, uv, uv)
        }
        val steps1480 = List(e1480G3d.size) { -4 }
        val avail1480 = ChipProfiles.EXYNOS_1480.gpuFreqsKhz.toSet()
        val auto1480 = DnaMath.resolveLockTarget(e1480G3d, steps1480, avail1480, null)!!
        assertEquals(1_025_000, auto1480.khz)
        assertTrue(!DnaMath.isHighClock(1_025_000, 1_300_000))
        assertTrue(DnaMath.isHighClock(1_152_000, 1_300_000))
    }

    @Test
    fun pickEfficiencyMapClocksSelectsThreeWellSpacedDescendingPoints() {
        val g3d = ChipProfiles.EXYNOS_2600.referenceG3d.reversed().mapIndexed { i, (mhz, uv) ->
            FvPoint("G3D", i, mhz * 1000, uv, uv)
        }
        val steps = List(g3d.size) { -4 }
        val opts = DnaMath.clockOptions(g3d, steps, ChipProfiles.EXYNOS_2600.gpuFreqsKhz.toSet())
        val picked = DnaMath.pickEfficiencyMapClocks(opts)
        assertEquals(3, picked.size)
        // Descending order (High -> Mid -> Low) so the peak clock runs first while cold.
        assertTrue(picked[0].khz > picked[1].khz && picked[1].khz > picked[2].khz)
        assertEquals(opts.single { it.recommended }.khz, picked[1].khz)
        // Edge cases: empty / 1..3 points return all descending without duplicates.
        assertTrue(DnaMath.pickEfficiencyMapClocks(emptyList()).isEmpty())
        val two = DnaMath.pickEfficiencyMapClocks(opts.take(2))
        assertEquals(2, two.size)
        assertTrue(two[0].khz > two[1].khz)
    }
}
