package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PowerMathTest {

    private val gpu = PowerCoeffs("G3D", 13360, emptyList())
    private val prime = PowerCoeffs("CPUCL3", 1127, listOf(9))

    @Test
    fun dynCostMatchesKernelShifts() {
        // Same bit shifts as the kernel: GPU at 980 MHz / 743.75 mV ~= 6.3 W; Prime at 3901 MHz ~= 5 W.
        assertEquals(6275L, PowerMath.dynCostMw(gpu, 980_000, 743_750))
        assertEquals(4976L, PowerMath.dynCostMw(prime, 3_901_000, 1_143_750))
    }

    @Test
    fun interpCeilFollowsTheOppRule() {
        // fvmap points: between levels, linear interpolation rounded up to a 6.25 mV step.
        val cl1 = listOf(1_113_000 to 606_250, 1_497_000 to 662_500)
        assertEquals(612_500, PowerMath.interpCeil(cl1, 1_152_000))
        val cl3 = listOf(960_000 to 543_750, 1_536_000 to 631_250)
        assertEquals(562_500, PowerMath.interpCeil(cl3, 1_056_000))
        assertEquals(543_750, PowerMath.interpCeil(cl3, 800_000))
        assertEquals(631_250, PowerMath.interpCeil(cl3, 1_536_000))
        assertNull(PowerMath.interpCeil(emptyList(), 1_000))
    }

    private fun counters(
        wallUs: Long,
        busy: Long,
        total: Long,
        primeTis: Map<Int, Long>,
        gpuUs: Map<Int, Long>,
        curve: List<FvPoint>? = null
    ) = PowerCounters(
        wallUs = wallUs,
        cpuJiffies = mapOf(9 to (busy to total)),
        policyTime = mapOf("CPUCL3" to primeTis),
        gpuTimeUs = gpuUs,
        curKhz = mapOf("CPUCL3" to 3_901_000, "G3D" to 980_000),
        curve = curve
    )

    @Test
    fun breakdownFromTwoSamples() {
        val boot = mapOf(
            "CPUCL3" to listOf(960_000 to 543_750, 3_901_000 to 1_143_750),
            "G3D" to listOf(226_000 to 487_500, 980_000 to 743_750)
        )
        // 2 s: Prime 50% busy, all time at 3901 MHz; GPU active 1 s at 980 MHz.
        val a = counters(0, 1_000, 2_000, mapOf(3_901_000 to 100L), mapOf(980_000 to 0L))
        val b = counters(2_000_000, 1_100, 2_200, mapOf(3_901_000 to 300L), mapOf(980_000 to 1_000_000L))
        val pb = PowerMath.breakdown(a, b, listOf(gpu, prime), boot, 9_000.0)
        assertNotNull(pb)
        pb!!
        assertEquals(listOf("G3D", "CPUCL3"), pb.blocks.map { it.domain })
        val g = pb.blocks[0]
        assertEquals(0.5, g.active, 1e-9)
        assertEquals(0.5 * 6275, g.dynMw, 1e-6)
        assertEquals(980, g.mhz)
        assertEquals(743.75, g.mv, 1e-9)
        val p = pb.blocks[1]
        assertEquals(0.5, p.active, 1e-9)
        assertEquals(0.5 * 4976, p.dynMw, 1e-6)
        // Uncalibrated, W is kernel dynamic only: model leakage is never included.
        assertEquals(p.dynMw, p.totalMw, 1e-12)
        assertEquals(0.5 * (6275 + 4976), pb.socMw, 1e-6)
        assertEquals(p.totalMw / p.mv, p.currentA, 1e-12)
        assertEquals(2000L, pb.intervalMs)
        assertFalse(pb.fromCurve)
        assertEquals(9_000.0 - pb.socMw, pb.restMw!!, 1e-9)
        assertFalse(pb.overBattery)
    }

    @Test
    fun modelAboveTheBatteryIsFlagged() {
        val boot = mapOf("G3D" to listOf(226_000 to 487_500, 980_000 to 743_750))
        val a = counters(0, 0, 0, emptyMap(), mapOf(980_000 to 0L))
        val b = counters(1_000_000, 0, 0, emptyMap(), mapOf(980_000 to 1_000_000L))
        // GPU active full time at 980 MHz (6.3 W modeled) while 4 W leaves the battery.
        val pb = PowerMath.breakdown(a, b, listOf(gpu), boot, 4_000.0)!!
        assertTrue(pb.overBattery)
        assertEquals(0.0, pb.restMw!!, 1e-9)
        // Once calibrated, GPU fits within battery draw.
        val cal = PowerCalibration.apply(pb, mapOf("G3D" to 0.37))
        assertFalse(cal.overBattery)
        // While charging, there is no discharge draw to compare against.
        assertFalse(PowerMath.breakdown(a, b, listOf(gpu), boot, null)!!.overBattery)
    }

    @Test
    fun breakdownUsesTeCurveVoltageWhenLoaded() {
        val boot = mapOf("G3D" to listOf(226_000 to 487_500, 980_000 to 743_750))
        val curve = listOf(FvPoint("G3D", 0, 980_000, 743_750, 731_250), FvPoint("G3D", 1, 226_000, 487_500, 487_500))
        val a = counters(0, 0, 0, emptyMap(), mapOf(980_000 to 0L), curve)
        val b = counters(1_000_000, 0, 0, emptyMap(), mapOf(980_000 to 1_000_000L), curve)
        val pb = PowerMath.breakdown(a, b, listOf(gpu), boot, null)!!
        assertEquals(731.25, pb.blocks.single().mv, 1e-9)
        assertTrue(pb.fromCurve)
        assertNull(pb.restMw)
    }

    @Test
    fun breakdownRejectsBadIntervals() {
        val a = counters(0, 0, 0, emptyMap(), emptyMap())
        assertNull(PowerMath.breakdown(a, a.copy(wallUs = 100_000), listOf(gpu), emptyMap(), null))
        assertNull(PowerMath.breakdown(a, a.copy(wallUs = 120_000_000), listOf(gpu), emptyMap(), null))
    }

    @Test
    fun parsesProcStatAndCoeffs() {
        val ps = PowerMath.parseProcStat(listOf("PS cpu0 100 5 50 800 20 3 2 0 0 0", "PS cpu 1 2 3 4 5 6 7 8"))
        assertEquals(mapOf(0 to (160L to 980L)), ps)

        val raw = """
            D cpu0 power-coefficient 000001c1
            D cpu0 sibling-cpus 0-2
            D cpu1 sibling-cpus 3-5
            D cpu3 power-coefficient 00000467
            D cpu3 sibling-cpus 9
            D gpu power-coefficient 00003430
        """.trimIndent()
        val c = PowerMath.parseCoeffs(raw, HardwareSpec.CPU_CLUSTERS)
        // Domain without a power coefficient (cpu1) is omitted.
        assertEquals(listOf("CPUCL0", "CPUCL3", "G3D"), c.map { it.domain })
        assertEquals(PowerCoeffs("CPUCL0", 449, listOf(0, 1, 2)), c[0])
        assertEquals(PowerCoeffs("CPUCL3", 1127, listOf(9)), c[1])
        assertEquals(PowerCoeffs("G3D", 13360, emptyList()), c[2])
        assertEquals(listOf(3, 4, 5), PowerMath.parseCpuList("3-5"))
        assertNull(PowerMath.parseCpuList("x"))
    }
}
