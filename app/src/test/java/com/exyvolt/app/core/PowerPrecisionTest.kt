package com.exyvolt.app.core

import org.junit.Assert.*
import org.junit.Test

class PowerPrecisionTest {
    private val gpu = listOf(PowerCoeffs("G3D", 13360, emptyList()))
    private val boot = mapOf("G3D" to listOf(300000 to 500000, 900000 to 750000))
    private val a = PowerCounters(0, emptyMap(), emptyMap(), mapOf(300000 to 0L, 900000 to 0L),
        mapOf("G3D" to 300000), null)
    private val b = a.copy(wallUs = 1000000L, gpuTimeUs = mapOf(300000 to 500000L, 900000 to 500000L))

    @Test
    fun gpuIntegratesDynamicCostAtEachFrequencyInsteadOfMultiplyingAverages() {
        val block = PowerMath.breakdown(a, b, gpu, boot, null)!!.blocks.single()
        assertEquals(600, block.mhz)
        assertEquals(625.0, block.mv, 0.001)
        val expected = (300.0 * 500 * 500 + 900.0 * 750 * 750) / 2
        assertEquals(expected, block.meanFv2!!, 1e-7)
        for (chip in ChipProfiles.ALL) {
            val vmax = chip.referenceG3d.maxOf { it.second } / 1000.0
            val power = chip.gpuNominalMaxMw * expected / (chip.gpuMaxKhz / 1000.0 * vmax * vmax)
            assertEquals(power, SocAttribution.gpuPriorMw(block, chip), 1e-6)
        }
    }

    @Test
    fun staleCountersAndVoltageTransitionsDoNotFabricateIntervals() {
        assertNull(PowerMath.breakdown(b, a.copy(wallUs = 2000000L), gpu, boot, null))
        val changed = b.copy(curve = listOf(FvPoint("G3D", 0, 900000, 750000, 743750)))
        assertNull(PowerMath.breakdown(a, changed, gpu, boot, null))
        val parsed = PowerMath.parseCounters("WALL=10.0\nGS 300 4000\nGM 900 1")!!
        assertEquals(mapOf(300000 to 4000L, 900000 to 1000L), parsed.gpuTimeUs)
    }

    @Test
    fun tinyBatteryDrawAndIdleAfterLoadHaveNoPhantomPower() {
        val tracker = SocAttribution.BaseTracker()
        val high = SocAttribution.attribute(PowerMath.breakdown(a, b, gpu, boot, 5000.0)!!, tracker)
        val idle = PowerMath.breakdown(b, b.copy(wallUs = 2000000L), gpu, boot, 72.0)!!
        val out = SocAttribution.attribute(idle, tracker, prev = high)
        assertEquals(0.0, out.socMw, 1e-6)
        assertEquals(72.0, out.restMw!!, 1e-6)
        val invalid = SocAttribution.attribute(idle.copy(batteryMw = Double.NaN), tracker)
        assertNull(invalid.batteryMw)
        assertNull(invalid.restMw)
    }

    @Test
    fun scaleNeedsThreeVotesAndCanCorrectAnEarlierSelection() {
        val tracker = PowerMath.ScaleTracker()
        assertNull(tracker.observe(1.0))
        assertNull(tracker.observe(2.0))
        assertNull(tracker.observe(2.0))
        assertEquals(2.0, tracker.observe(2.0)!!, 0.0)
        assertEquals(2.0, tracker.observe(1.0)!!, 0.0)
        assertEquals(2.0, tracker.observe(1.0)!!, 0.0)
        assertEquals(1.0, tracker.observe(1.0)!!, 0.0)
    }
}
