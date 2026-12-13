package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import kotlin.random.Random

class SweepPlanTest {

    private val step = HardwareSpec.STEP_UV
    private val e2600 = ChipProfiles.EXYNOS_2600
    private val e2400 = ChipProfiles.EXYNOS_2400

    private fun fixture(name: String): String = File("src/test/resources/e2400/$name").readText()

    /** Stock G3D table from the S24+ read by te_curve (validation log). */
    private val s24G3d: List<FvPoint> by lazy {
        FvmapMath.parseTeCurveTable(fixture("te_curve_table.txt")).points.filter { it.domain == "G3D" }.sortedBy { it.index }
    }

    /** GPU OPP table built by the S24+ kernel at boot (kHz -> uV). */
    private val s24BootG3d: List<Pair<Int, Int>> by lazy {
        val cpuDirs = e2400.clusters.associate { "cpu${it.cpus.substringBefore('-')}" to it.domainName }
        SiliconMath.parseBootOpp(fixture("boot_opp.txt"), cpuDirs).getValue("G3D")
    }

    /** Stock G3D table from the S26+ (same table used in other 2600 tests). */
    private val s26G3d = listOf(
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

    private fun s24Plan() = SweepPlan.forChip(e2400, s24G3d, e2400.gpuFreqsKhz)

    private val e1580 = ChipProfiles.EXYNOS_1580

    /** Stock G3D table from the A56 read by te_curve (validation log). */
    private val a56G3d: List<FvPoint> by lazy {
        FvmapMath.parseTeCurveTable(File("src/test/resources/e1580/te_curve_table.txt").readText()).points
            .filter { it.domain == "G3D" }.sortedBy { it.index }
    }

    /** GPU OPP table built by the A56 kernel at boot (kHz -> uV). */
    private val a56BootG3d: List<Pair<Int, Int>> by lazy {
        val cpuDirs = e1580.clusters.associate { "cpu${it.cpus.substringBefore('-')}" to it.domainName }
        SiliconMath.parseBootOpp(File("src/test/resources/e1580/boot_opp.txt").readText(), cpuDirs).getValue("G3D")
    }

    private fun a56Plan() = SweepPlan.forChip(e1580, a56G3d, e1580.gpuFreqsKhz)

    /** Voltage at [khz] under curve [uv] using the driver's interpolation rule. */
    private fun voltage(g3d: List<FvPoint>, uv: List<Int>, khz: Int): Int =
        PowerMath.interpCeil(g3d.mapIndexed { i, p -> p.rateKhz to uv[i] }, khz)!!

    @Test
    fun exynos2600PlanKeepsThePointwiseSweep() {
        val plan = SweepPlan.forChip(e2600, s26G3d, e2600.gpuFreqsKhz)
        assertTrue(plan is SweepPlan.PointSweep)
        assertEquals(listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 13), plan.targets.map { it.points.single() })
        assertEquals(listOf(980, 903, 874, 797, 730, 653, 605, 557, 509, 461, 226), plan.targets.map { it.mhz })
        plan.targets.forEach { t ->
            // Same switching clocks as before: 980 hops through 903 and 226 through 298; in Phase 2 only 226 differs.
            val alt = when (t.khz) {
                980000 -> 903000
                226000 -> 298000
                else -> 226000
            }
            assertEquals("${t.mhz}", alt, t.altKhz)
            assertEquals("${t.mhz}", if (t.khz == 226000) 298000 else 226000, t.validationAltKhz)
            // CLDVFS at >= 509 MHz: checks throughput with 0 margin; below that, 2-step margin.
            val loop = t.mhz >= 509
            assertEquals("${t.mhz}", loop, t.ratioCheck)
            assertEquals("${t.mhz}", if (loop) 0 else 2, t.margin)
            assertEquals("${t.mhz}", s26G3d[t.points.single()].origUv, t.stockUv)
            assertEquals("${t.mhz}", minOf(12, (t.stockUv - plan.gpuFloorUv) / step), t.maxSteps)
            assertEquals(List(15) { if (it == t.points.single()) -3 else 0 }, plan.testVector(t, 3))
        }
    }

    @Test
    fun exynos2600CurveDerivesTheUnmeasuredPointsLikeBefore() {
        val plan = SweepPlan.forChip(e2600, s26G3d)
        val limits = mapOf(
            980000 to 8, 903000 to 6, 874000 to 5, 797000 to 4, 730000 to 4, 653000 to 3,
            605000 to 3, 557000 to 2, 509000 to 2, 461000 to 3, 226000 to 2
        )
        val uv = plan.solve(limits)
        plan.targets.forEach { t ->
            val i = t.points.single()
            assertEquals("${t.mhz}", s26G3d[i].origUv - limits.getValue(t.khz) * step, uv[i])
        }
        // 10..12 inherit from 461 MHz (518750) without exceeding stock; 14 inherits from 226 MHz.
        assertEquals(listOf(518750, 518750, 518750), uv.subList(10, 13))
        assertEquals(uv[13], uv[14])
        assertEquals(listOf(-8, -6, -5, -4, -4, -3, -3, -2, -2, -3, -2, -1, 0, -2, -2), plan.steps(uv))
        // With no passing steps, everything stays at stock.
        assertEquals(s26G3d.map { it.origUv }, plan.solve(emptyMap()))
    }

    @Test
    fun exynos2400PlanMeasuresEveryDriverClock() {
        val plan = s24Plan()
        assertTrue(plan is SweepPlan.SegmentSweep)
        assertEquals(e2400.gpuFreqsKhz.sortedDescending(), plan.targets.map { it.khz })
        assertEquals(
            mapOf(
                1095000 to listOf(1), 1000000 to listOf(1, 2), 900000 to listOf(2, 3), 800000 to listOf(4, 5),
                700000 to listOf(5, 6), 650000 to listOf(5, 6), 600000 to listOf(6, 7), 545000 to listOf(7),
                500000 to listOf(7, 8), 450000 to listOf(8, 9), 400000 to listOf(8, 9), 350000 to listOf(9),
                315000 to listOf(9, 10), 252000 to listOf(10)
            ),
            plan.targets.associate { it.khz to it.points }
        )
        // 0 (1109 MHz) and 11 (80 MHz) lie outside the driver range: no test touches them.
        assertFalse(plan.targets.any { 0 in it.points || 11 in it.points })
        plan.targets.forEach { t ->
            assertTrue("${t.mhz}", t.ratioCheck)
            assertEquals("${t.mhz}", 2, t.margin)
            // Never below the dynamic per-chip GPU Vmin floor on any lowered point.
            t.points.forEach { p -> assertTrue("${t.mhz}", s24G3d[p].origUv - t.maxSteps * step >= plan.gpuFloorUv) }
        }
        assertEquals(5, plan.targets.first { it.khz == 252000 }.maxSteps)
        assertEquals(12, plan.targets.first { it.khz == 1095000 }.maxSteps)
    }

    @Test
    fun exynos2400TargetsStartAtTheBootOppVoltage() {
        val boot = s24BootG3d.toMap()
        s24Plan().targets.forEach { t -> assertEquals("${t.mhz}", boot.getValue(t.khz), t.stockUv) }
    }

    @Test
    fun exynos2400TestDropsTheClockExactlyOneStepPerStep() {
        val plan = s24Plan()
        val stock = s24G3d.map { it.origUv }
        plan.targets.forEach { t ->
            for (st in 0..t.maxSteps) {
                val uv = stock.zip(plan.testVector(t, st)) { o, d -> o + d * step }
                // Whether interpolated (like the kernel OPP) or using the upper point, drop is st steps.
                assertEquals("${t.mhz} -$st", t.stockUv - st * step, voltage(s24G3d, uv, t.khz))
                assertEquals("${t.mhz} -$st", s24G3d[t.points.first()].origUv - st * step, uv[t.points.first()])
                // Switching clock does not depend on lowered points: GPU visits it at stock voltage.
                listOf(t.altKhz, t.validationAltKhz).forEach { alt ->
                    assertEquals("${t.mhz} alt ${alt / 1000}", voltage(s24G3d, stock, alt), voltage(s24G3d, uv, alt))
                }
            }
        }
    }

    @Test
    fun altClocksNeverShareTheLoweredPoints() {
        listOf(
            SweepPlan.forChip(e2600, s26G3d, e2600.gpuFreqsKhz) to s26G3d,
            s24Plan() to s24G3d,
            a56Plan() to a56G3d
        ).forEach { (plan, g3d) ->
            plan.targets.forEach { t ->
                listOf(t.altKhz, t.validationAltKhz).forEach { alt ->
                    assertTrue("${t.mhz} alt ${alt / 1000}", alt != t.khz)
                    val altPoints = SweepPlan.definingPoints(g3d, alt)!!
                    assertTrue("${t.mhz} alt ${alt / 1000}", altPoints.none { it in t.points })
                }
            }
        }
        val alts = s24Plan().targets.associate { it.khz to it.altKhz }
        assertEquals(252000, alts[1095000])
        assertEquals(500000, alts[315000])
        assertEquals(350000, alts[252000])
    }

    @Test
    fun exynos2400CurveNeverGoesBelowWhatEachClockPassed() {
        val plan = s24Plan()
        val rnd = Random(2400)
        repeat(500) {
            val limits = plan.targets.associate { it.khz to rnd.nextInt(0, 13) }
            val uv = plan.solve(limits)
            plan.targets.forEach { t ->
                val l = limits.getValue(t.khz)
                assertTrue("${t.mhz} $limits", voltage(s24G3d, uv, t.khz) >= t.stockUv - l * step)
                // Also holds if firmware uses one of the points directly instead of interpolating.
                t.points.forEach { p -> assertTrue("${t.mhz} p$p", uv[p] >= s24G3d[p].origUv - l * step) }
            }
            assertEquals(s24G3d[0].origUv, uv[0])
            assertEquals(s24G3d[11].origUv, uv[11])
            uv.forEachIndexed { i, v ->
                val drop = s24G3d[i].origUv - v
                assertTrue("p$i", drop >= 0 && drop % step == 0 && drop / step <= HardwareSpec.MAX_GPU_DROP_STEPS)
                assertTrue("p$i", v >= HardwareSpec.FLOOR_UV)
            }
            // Table remains monotonic decreasing where stock was (11 is already higher than 10 at stock).
            for (i in 0 until 10) assertTrue("p$i $limits", uv[i] >= uv[i + 1])
        }
    }

    @Test
    fun exynos2400UniformLimitsLowerEveryUsedPoint() {
        val plan = s24Plan()
        val uv = plan.solve(plan.targets.associate { it.khz to 3 })
        assertEquals(listOf(0, -3, -3, -3, -3, -3, -3, -3, -3, -3, -3, 0), plan.steps(uv))
        plan.targets.forEach { t -> assertEquals("${t.mhz}", t.stockUv - 3 * step, plan.voltageAt(t, uv)) }
        // More passing steps than the dynamic floor allows: point 10 (493.75 mV) drops 5 steps and stops at 462.5 mV.
        val deep = plan.solve(plan.targets.associate { it.khz to 12 })
        assertEquals(plan.gpuFloorUv, deep[10])
        assertEquals(-5, plan.steps(deep)[10])
    }

    @Test
    fun exynos2400ValidationBumpOnlyRaisesVoltages() {
        val plan = s24Plan()
        val limits = plan.targets.associate { it.khz to 5 }.toMutableMap()
        limits[450000] = 2
        val before = plan.solve(limits)
        val t = plan.targets.first { it.khz == 500000 }
        assertEquals(525000, plan.voltageAt(t, before))
        // What Phase 2 does when a clock fails: lift its most-lowered point by 1 step.
        val applied = plan.appliedDrop(t, before)
        assertEquals(5, applied)
        limits[t.khz] = minOf(limits.getValue(t.khz), applied - 1)
        val after = plan.solve(limits)
        assertEquals(4, plan.appliedDrop(t, after))
        assertEquals(531250, plan.voltageAt(t, after))
        plan.targets.forEach { o -> assertTrue("${o.mhz}", plan.voltageAt(o, after) >= plan.voltageAt(o, before)) }
        // Failed completely: clock returns to stock, lifting neighbors that share the same points.
        limits[t.khz] = 0
        val stock = plan.solve(limits)
        assertEquals(t.stockUv, plan.voltageAt(t, stock))
        t.points.forEach { p -> assertEquals(s24G3d[p].origUv, stock[p]) }
    }

    @Test
    fun exynos1580PlanMeasuresTheClocksInsideTheTable() {
        val plan = a56Plan()
        assertTrue(plan is SweepPlan.SegmentSweep)
        // 102, 252, and 356 MHz are below the lowest point (450): no points to drop, no test.
        assertEquals(e1580.gpuFreqsKhz.filter { it >= 450000 }.sortedDescending(), plan.targets.map { it.khz })
        assertEquals(
            mapOf(
                1300000 to listOf(1), 1250000 to listOf(1, 2), 1200000 to listOf(1, 2), 1152000 to listOf(2),
                1100000 to listOf(2, 3), 1025000 to listOf(3), 960000 to listOf(4), 864000 to listOf(5),
                750000 to listOf(6), 648000 to listOf(7), 544000 to listOf(8), 450000 to listOf(9)
            ),
            plan.targets.associate { it.khz to it.points }
        )
        // Point 0 (1408 MHz) is above the driver range: no test touches it.
        assertFalse(plan.targets.any { 0 in it.points })
        plan.targets.forEach { t ->
            assertTrue("${t.mhz}", t.ratioCheck)
            assertEquals("${t.mhz}", 2, t.margin)
            val expectedMax = minOf(
                SweepPlan.MAX_SWEEP_STEPS,
                t.points.minOf { p -> (a56G3d[p].origUv - plan.gpuFloorUv) / step }
            )
            assertEquals("${t.mhz}", expectedMax, t.maxSteps)
            t.points.forEach { p -> assertTrue("${t.mhz}", a56G3d[p].origUv - t.maxSteps * step >= plan.gpuFloorUv) }
        }
        // All clocks switch via 450 MHz; 450 itself switches via 544.
        val alts = plan.targets.associate { it.khz to it.altKhz }
        assertEquals(setOf(450000), (alts - 450000).values.toSet())
        assertEquals(544000, alts[450000])
    }

    @Test
    fun exynos1580TargetsStartAtTheBootOppVoltage() {
        val boot = a56BootG3d.toMap()
        a56Plan().targets.forEach { t -> assertEquals("${t.mhz}", boot.getValue(t.khz), t.stockUv) }
    }

    @Test
    fun exynos1580TestDropsTheClockExactlyOneStepPerStep() {
        val plan = a56Plan()
        val stock = a56G3d.map { it.origUv }
        plan.targets.forEach { t ->
            for (st in 0..t.maxSteps) {
                val uv = stock.zip(plan.testVector(t, st)) { o, d -> o + d * step }
                assertEquals("${t.mhz} -$st", t.stockUv - st * step, voltage(a56G3d, uv, t.khz))
                listOf(t.altKhz, t.validationAltKhz).forEach { alt ->
                    assertEquals("${t.mhz} alt ${alt / 1000}", voltage(a56G3d, stock, alt), voltage(a56G3d, uv, alt))
                }
            }
        }
    }

    @Test
    fun exynos1580CurveNeverGoesBelowWhatEachClockPassed() {
        val plan = a56Plan()
        val rnd = Random(1580)
        repeat(500) {
            val limits = plan.targets.associate { it.khz to rnd.nextInt(0, 13) }
            val uv = plan.solve(limits)
            plan.targets.forEach { t ->
                val l = limits.getValue(t.khz)
                assertTrue("${t.mhz} $limits", voltage(a56G3d, uv, t.khz) >= t.stockUv - l * step)
                t.points.forEach { p -> assertTrue("${t.mhz} p$p", uv[p] >= a56G3d[p].origUv - l * step) }
            }
            // 1408 MHz stays at stock, and the table stays monotonic decreasing.
            assertEquals(a56G3d[0].origUv, uv[0])
            for (i in 0 until 9) assertTrue("p$i $limits", uv[i] >= uv[i + 1])
            uv.forEach { assertTrue(it >= HardwareSpec.FLOOR_UV) }
        }
    }

    @Test
    fun curvaTxtFromThePlanIsAcceptedOnlyOnTheSameTable() {
        val plan = s24Plan()
        val uv = plan.solve(plan.targets.associate { it.khz to 4 })
        val txt = plan.curvaText("0.0.6-alpha", uv)
        val src = FvmapMath.detectCurvaSource(txt)
        assertEquals(CurvaOrigin.AUTO_SWEEP, src.origin)
        assertEquals(true, src.matches(FvmapMath.fvmapFingerprint(s24G3d)))
        assertEquals(false, src.matches(FvmapMath.fvmapFingerprint(s26G3d)))
        val curva = FvmapMath.parseCurvaText(txt, e2400.gpuLevels)
        assertEquals(12, curva.size)
        assertEquals(s24G3d.map { it.rateKhz / 1000 }, curva.map { it.mhz })
        assertEquals(plan.steps(uv), FvmapMath.computeCurveSteps(s24G3d, curva))
    }

    @Test
    fun planRefusesATableOrClockListThatDoesNotMatch() {
        assertThrows(IllegalArgumentException::class.java) { SweepPlan.forChip(e2400, s24G3d.take(11)) }
        assertThrows(IllegalArgumentException::class.java) { SweepPlan.forChip(e2400, s26G3d) }
        val e = assertThrows(IllegalArgumentException::class.java) {
            SweepPlan.forChip(e2400, s24G3d, e2400.gpuFreqsKhz - 315000)
        }
        assertTrue(e.message!!, e.message!!.contains("315 MHz"))
        // Empty list = failed to read: fall back to the profile's clocks.
        assertEquals(14, SweepPlan.forChip(e2400, s24G3d).targets.size)
    }

    @Test
    fun pointSweepClampsDropsToCapAndFloor() {
        val plan = SweepPlan.forChip(e2600, s26G3d) as SweepPlan.PointSweep
        val extreme = mapOf(
            s26G3d.first().rateKhz to -5,
            s26G3d[13].rateKhz to 999
        )
        val solved = plan.solve(extreme)
        // Negative drop must never raise voltage above stock.
        assertEquals(s26G3d.first().origUv, solved[0])
        // Huge drop must clamp to MAX_GPU_DROP_STEPS and never drop below FLOOR_UV.
        assertTrue(solved[13] >= HardwareSpec.FLOOR_UV)
        assertTrue(s26G3d[13].origUv - solved[13] <= HardwareSpec.MAX_GPU_DROP_STEPS * HardwareSpec.STEP_UV)
        // Derived index 14 must also respect FLOOR_UV.
        assertTrue(solved[14] >= HardwareSpec.FLOOR_UV)
    }

    @Test
    fun pointSweepEnforcesMonotonicityAndNonCldvfsMargin() {
        val plan = SweepPlan.forChip(e2600, s26G3d) as SweepPlan.PointSweep
        val t653 = plan.targets.first { it.khz == 653_000 }
        // 653 MHz has margin=0 when CLDVFS actually stops it, but falls back to 2 steps if CLDVFS never engaged.
        assertEquals(0, SweepPlan.effectiveMargin(t653, stoppedByCldvfs = true))
        assertEquals(2, SweepPlan.effectiveMargin(t653, stoppedByCldvfs = false))
        val t461 = plan.targets.first { it.khz == 461_000 }
        assertEquals(2, SweepPlan.effectiveMargin(t461, stoppedByCldvfs = false))

        // Reproduces live Exynos 2600 case: 653 MHz (-10 -> 550 mV on 612.5 mV stock) dropping below
        // 605 MHz (-4 -> 581.25 mV) must be clamped up to 581.25 mV so V/F never inverts.
        val limits = mapOf(
            980_000 to 7, 903_000 to 6, 874_000 to 6, 797_000 to 4, 730_000 to 4,
            653_000 to 10, 605_000 to 4, 557_000 to 6, 509_000 to 6, 461_000 to 6, 226_000 to 4
        )
        val solved = plan.solve(limits)
        for (i in 0 until solved.size - 1) {
            assertTrue("non-monotonic at $i: ${solved[i]} < ${solved[i + 1]}", solved[i] >= solved[i + 1])
        }
        assertEquals(581_250, solved[6]) // 605 MHz
        assertEquals(581_250, solved[5]) // 653 MHz clamped to >= 605 MHz
    }

    @Test
    fun exynos1480SegmentSweepMapsAllNineDriverClocksOneToOne() {
        val e1480 = ChipProfiles.EXYNOS_1480
        // Real 13-level G3D fvmap from SM-A556E validation log (indices 1..9 match driver clocks 1:1).
        val s1480G3d = FvmapMath.parseTeCurveTable(
            java.io.File("src/test/resources/e1480/te_curve_table.txt").readText()
        ).points.filter { it.domain == "G3D" }.sortedBy { it.index }
        assertEquals(13, s1480G3d.size)
        val plan = SweepPlan.forChip(e1480, s1480G3d) as SweepPlan.SegmentSweep
        assertEquals(9, plan.targets.size)
        // Every driver clock hits a single exact fvmap point (indices 9 down to 1).
        plan.targets.forEach { t ->
            assertEquals("clock ${t.mhz} MHz", 1, t.points.size)
            assertTrue(t.points.single() in 1..9)
        }
        val solved = plan.solve(plan.targets.associate { it.khz to 4 })
        assertEquals(13, solved.size)
        // Unreachable levels (1408 MHz at idx 0, 336/252/102 MHz at idx 10..12) stay untouched or monotonic.
        assertEquals(s1480G3d[0].origUv, solved[0])
        for (i in 0 until 12) assertTrue("non-monotonic at $i", solved[i] >= solved[i + 1])
        solved.forEach { assertTrue(it >= plan.gpuFloorUv) }
    }

    @Test
    fun dynamicGpuFloorProtectsAllFourChipsAndBlocksA55ApmCrash() {
        // Exynos 2600 low-Vmin ASV bin (462.5 mV bottom stock) keeps 450.0 mV absolute floor.
        val lowBin2600 = listOf(FvPoint("G3D", 0, 226_000, 462_500, 462_500))
        assertEquals(450_000, HardwareSpec.gpuFloorUv(lowBin2600))
        // Mid-ASV S26+ (487.5 mV bottom stock) -> 456.25 mV.
        assertEquals(456_250, HardwareSpec.gpuFloorUv(s26G3d))
        // S24+ (493.75 mV bottom stock) -> 462.50 mV.
        assertEquals(462_500, HardwareSpec.gpuFloorUv(s24G3d))
        // A56 / Exynos 1580 (525.0 mV bottom stock) -> 493.75 mV.
        assertEquals(493_750, HardwareSpec.gpuFloorUv(a56G3d))

        // A55 / Exynos 1480 (531.25 mV flat Vmin across 450..102 MHz) -> 500.0 mV floor:
        // 544 MHz (550 mV stock) stops at -8 (500.0 mV) and never enters -10 (487.5 mV APM crash).
        val s1480G3d = FvmapMath.parseTeCurveTable(
            File("src/test/resources/e1480/te_curve_table.txt").readText()
        ).points.filter { it.domain == "G3D" }.sortedBy { it.index }
        assertEquals(500_000, HardwareSpec.gpuFloorUv(s1480G3d))
        val plan = SweepPlan.forChip(ChipProfiles.EXYNOS_1480, s1480G3d)
        assertEquals(500_000, plan.gpuFloorUv)
        assertEquals(8, plan.targets.first { it.khz == 544_000 }.maxSteps)
        assertEquals(5, plan.targets.first { it.khz == 450_000 }.maxSteps)
        val deep = plan.solve(plan.targets.associate { it.khz to 12 })
        assertTrue(deep.all { it >= 500_000 })
    }
}
