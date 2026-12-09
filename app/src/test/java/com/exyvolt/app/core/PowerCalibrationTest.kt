package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerCalibrationTest {
    /**
     * Synthetic A-B-B-A block: battery pays [k] * target dynamic + [kOther] * other domain dynamic
     * + [base]. [bump] is added to both B segments (noise that does not cancel within the block).
     */
    private fun abba(
        block: Int,
        k: Double,
        target: String = "CPUCL3",
        other: String = "CPUCL0",
        targetIdle: Double = 20.0,
        targetLoad: Double = 520.0,
        otherIdle: Double = 30.0,
        otherLoad: Double = 80.0,
        kOther: Double = 1.0,
        base: Double = 900.0,
        bump: Double = 0.0
    ): List<CalSegment> {
        fun seg(loaded: Boolean): CalSegment {
            val t = if (loaded) targetLoad else targetIdle
            val o = if (loaded) otherLoad else otherIdle
            return CalSegment(block, loaded, base + t * k + o * kOther + (if (loaded) bump else 0.0), mapOf(target to t, other to o))
        }
        return listOf(seg(false), seg(true), seg(true), seg(false))
    }

    @Test
    fun recoversTheFactorAndDiscountsTheOtherDomains() {
        val segs = (1..4).flatMap { abba(it, k = 1.25, kOther = 1.10) }
        val f = PowerCalibration.factor("CPUCL3", segs, known = mapOf("CPUCL0" to 1.10))
        assertNotNull(f)
        assertEquals(1.25, f!!.factor, 1e-9)
        assertEquals(4, f.blocks)
        assertEquals(500.0, f.deltaModelMw, 1e-9)
        // Without subtracting the other domain's factor, its contribution remains in the numerator.
        val naive = PowerCalibration.factor("CPUCL3", segs)!!
        assertEquals((500.0 * 1.25 + 50.0 * 1.10 - 50.0) / 500.0, naive.factor, 1e-9)
    }

    @Test
    fun driftBetweenBlocksCancels() {
        // Battery voltage drops slowly (base rises 30 mW per block): each block uses its own A and B.
        val segs = (1..4).flatMap { abba(it, k = 1.4, base = 900.0 + 30.0 * it) }
        assertEquals(1.4, PowerCalibration.factor("CPUCL3", segs)!!.factor, 1e-9)
    }

    @Test
    fun smallLoadOrFewBlocksGiveNoFactor() {
        val weak = (1..4).flatMap { abba(it, k = 1.2, targetLoad = 40.0) }
        assertNull(PowerCalibration.factor("CPUCL3", weak))
        val few = (1..2).flatMap { abba(it, k = 1.2) }
        assertNull(PowerCalibration.factor("CPUCL3", few))
        // Block without an A segment is ignored.
        val broken = (1..3).flatMap { abba(it, k = 1.2) } + abba(4, k = 1.2).filter { it.loaded }
        assertEquals(3, PowerCalibration.blockDeltas("CPUCL3", broken).size)
    }

    @Test
    fun noiseWidensTheInterval() {
        val clean = PowerCalibration.factor("CPUCL3", (1..4).flatMap { abba(it, k = 1.2) })!!
        assertEquals(0.0, clean.ci95, 1e-9)
        val bumps = listOf(40.0, -25.0, 10.0, -35.0)
        val noisy = PowerCalibration.factor("CPUCL3", bumps.flatMapIndexed { i, b -> abba(i + 1, k = 1.2, bump = b) })!!
        assertTrue(noisy.ci95 > 0.0)
        // Mean of bumps = -2.5 mW over a 500 mW dynamic delta.
        assertEquals(1.2 - 2.5 / 500.0, noisy.factor, 1e-9)
    }

    @Test
    fun solveDiscountsTheCpuWorkOfTheGpuLoad() {
        // Under the GPU condition, the render thread loads the CPU (other domain): solve discounts it via the CPU factor.
        val cpu = (1..3).flatMap { abba(it, k = 1.4, target = "CPUCL3", other = "G3D", otherIdle = 0.0, otherLoad = 0.0) }
        val gpu = (1..3).flatMap {
            abba(it, k = 0.37, target = "G3D", other = "CPUCL3", targetIdle = 0.0, targetLoad = 4000.0, otherIdle = 10.0, otherLoad = 210.0, kOther = 1.4)
        }
        val out = PowerCalibration.solve(listOf("CPUCL3" to cpu, "G3D" to gpu)).associateBy { it.domain }
        assertEquals(1.4, out.getValue("CPUCL3").factor, 1e-9)
        assertEquals(0.37, out.getValue("G3D").factor, 1e-9)
        // Implausible factor (e.g. charger plugged in mid-run) is discarded.
        val charging = (1..3).flatMap { abba(it, k = -0.5) }
        assertTrue(PowerCalibration.solve(listOf("CPUCL3" to charging)).isEmpty())
    }

    @Test
    fun combineWeighsByInverseVariance() {
        val a = CalFactor("CPUCL3", 1.0, 0.1, 4, 500.0, 400.0)
        val b = CalFactor("CPUCL3", 2.0, 0.2, 4, 900.0, 450.0)
        val c = PowerCalibration.combine(listOf(a, b))!!
        // Weights 100 and 25: (1*100 + 2*25) / 125 = 1.2.
        assertEquals(1.2, c.factor, 1e-9)
        assertEquals(1.0 / kotlin.math.sqrt(125.0), c.ci95, 1e-9)
        assertEquals(8, c.blocks)
        // Missing CI on one part: simple average.
        val d = PowerCalibration.combine(listOf(a, b.copy(ci95 = Double.NaN)))!!
        assertEquals(1.5, d.factor, 1e-9)
        assertTrue(d.ci95.isNaN())
        assertNull(PowerCalibration.combine(emptyList()))
    }

    @Test
    fun encodeDecodeRoundTripAndRejectsJunk() {
        val cal = PowerCal(
            listOf(CalFactor("CPUCL3", 1.38, 0.09, 3, 1100.0, 800.0), CalFactor("CPUCL0", 1.1, 0.05, 3, 300.0, 270.0)),
            1_796_569_455_000L,
            "6.12.69-android16-6"
        )
        assertEquals(cal, PowerCalibration.decode(PowerCalibration.encode(cal)))
        assertNull(PowerCalibration.decode(null))
        assertNull(PowerCalibration.decode("2|1|k|CPUCL3,1,0,1,1,1"))
        assertNull(PowerCalibration.decode("1|x|k|CPUCL3,1,0,1,1,1"))
        // Implausible factor is dropped; if none remain, nothing is loaded.
        assertNull(PowerCalibration.decode("1|1|k|CPUCL3,9.5,0,4,1,1"))
        val partial = PowerCalibration.decode("1|1|k|CPUCL3,9.5,0,4,1,1;CPUCL0,1.1,NaN,4,1,1")!!
        assertEquals(listOf("CPUCL0"), partial.factors.map { it.domain })
        assertTrue(partial.factors.single().ci95.isNaN())
        assertEquals(DnaMath.Source.COULOMB, partial.source)
        // SAMPLED source (Exynos 1580 s2mf301 fallback) persists and round-trips cleanly.
        val sampled = cal.copy(source = DnaMath.Source.SAMPLED)
        assertEquals(sampled, PowerCalibration.decode(PowerCalibration.encode(sampled)))
    }

    @Test
    fun oldCalibrationsLoseTheGpuFactorAndKeepTheCpu() {
        // GPU is now measured against the battery: old GPU factor is dropped, CPU factors remain.
        val old = PowerCalibration.decode("1|7|k|G3D,0.37,0.02,3,1650,4460;CPUCL3,1.38,0.09,3,1100,800")!!
        assertEquals(listOf("CPUCL3"), old.factors.map { it.domain })
        assertEquals(1.38, old.map.getValue("CPUCL3"), 1e-9)
        assertNull(PowerCalibration.decode("1|7|k|G3D,0.37,0.02,3,1650,4460"))
    }

    @Test
    fun applyScalesTheDynamicPartOfCalibratedBlocks() {
        val pb = PowerBreakdown(
            blocks = listOf(
                BlockPower("G3D", "GPU", 874, 700.0, 0.9, 4000.0),
                BlockPower("CPUCL0", "CL0", 1248, 600.0, 0.2, 60.0)
            ),
            batteryMw = 3000.0,
            intervalMs = 1000,
            fromCurve = false
        )
        // Uncalibrated: raw kernel dynamic power, which here exceeds total battery draw.
        assertEquals(4000.0, pb.blocks[0].totalMw, 1e-9)
        assertTrue(pb.overBattery)
        val out = PowerCalibration.apply(pb, mapOf("G3D" to 0.37))
        // Calibrated: 0.37 * dynamic; current follows. Uncalibrated block stays unchanged.
        assertEquals(1480.0, out.blocks[0].totalMw, 1e-9)
        assertEquals(1480.0 * PowerMath.PMIC_EFFICIENCY / 700.0, out.blocks[0].currentA, 1e-9)
        assertEquals(60.0, out.blocks[1].totalMw, 1e-9)
        assertEquals(setOf("G3D"), out.calibrated)
        assertEquals(1540.0, out.socMw, 1e-9)
        assertEquals(1460.0, out.restMw!!, 1e-9)
        assertFalse(out.overBattery)
        assertTrue(PowerCalibration.apply(pb, emptyMap()) === pb)
    }

    @Test
    fun plausibleRange() {
        assertTrue(PowerCalibration.plausible(CalFactor("G3D", 0.37, 0.0, 3, 0.0, 0.0)))
        assertTrue(PowerCalibration.plausible(CalFactor("CPUCL3", 1.45, 0.4, 3, 0.0, 0.0)))
        assertFalse(PowerCalibration.plausible(CalFactor("G3D", 0.05, 0.0, 3, 0.0, 0.0)))
        assertFalse(PowerCalibration.plausible(CalFactor("G3D", 2.6, 0.0, 3, 0.0, 0.0)))
        assertFalse(PowerCalibration.plausible(CalFactor("G3D", Double.NaN, 0.0, 3, 0.0, 0.0)))
        // CI wider than the factor itself: noise, not a valid measurement.
        assertFalse(PowerCalibration.plausible(CalFactor("CPUCL0", 0.9, 1.1, 3, 0.0, 0.0)))
        // Without CI (legacy saved factor): accepted by range check.
        assertTrue(PowerCalibration.plausible(CalFactor("CPUCL0", 0.9, Double.NaN, 3, 0.0, 0.0)))
    }

    @Test
    fun noisyBlockIsLeftOutOfTheSolve() {
        // CL0 with background activity that does not cancel across blocks: CI exceeds the factor.
        val prime = (1..3).flatMap { abba(it, k = 1.4) }
        val bumps = listOf(400.0, -350.0, 300.0)
        val cl0 = bumps.flatMapIndexed { i, b -> abba(i + 1, k = 1.0, target = "CPUCL0", other = "CPUCL3", otherLoad = 30.0, bump = b) }
        val out = PowerCalibration.solve(listOf("CPUCL3" to prime, "CPUCL0" to cl0)).map { it.domain }
        assertEquals(listOf("CPUCL3"), out)
    }

    @Test
    fun parsesCalibrationSnapshot() {
        val raw = """
            WALL=1796569455.509260
            PS cpu0 100 0 50 1000 0 0 0 0 0 0
            TS policy9 1824000 4321
            GS 874000 98765
            XX linha desconhecida
            CF policy9 1824000
            GF 874000
        """.trimIndent()
        val c = PowerMath.parseCounters(raw)
        assertNotNull(c)
        assertEquals(1_796_569_455_509_260L, c!!.wallUs)
        assertEquals(150L to 1150L, c.cpuJiffies[0])
        assertEquals(4321L, c.policyTime["CPUCL3"]?.get(1_824_000))
        assertEquals(98765L, c.gpuTimeUs[874_000])
        assertEquals(1_824_000, c.curKhz["CPUCL3"])
        assertEquals(874_000, c.curKhz["G3D"])
        assertNull(c.curve)
        assertNull(PowerMath.parseCounters("PS cpu0 1 2 3"))
        assertEquals(1_796_569_455_500_000L, PowerMath.epochToUs("1796569455.5"))
    }

    @Test
    fun burstContaminatedCalibrationBlockIsRejected() {
        // 3 clean blocks (k=1.30) + 1 block with a +2.5 W external burst on A1 (a1 vs a2 asymmetric).
        val clean = (1..3).flatMap { abba(it, k = 1.30) }
        val burstBlock = abba(4, k = 1.30).mapIndexed { i, seg ->
            if (i == 0) seg.copy(batteryMw = seg.batteryMw + 2500.0) else seg
        }
        val deltas = PowerCalibration.blockDeltas("CPUCL3", clean + burstBlock)
        assertEquals(3, deltas.size)
        assertEquals(1.30, PowerCalibration.factor("CPUCL3", clean + burstBlock)!!.factor, 1e-9)
    }
}
