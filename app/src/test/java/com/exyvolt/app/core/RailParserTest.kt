package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RailParserTest {

    private fun mv(steps: Int) = "%.2f".format(steps * RailParser.STEP_MV)

    /** ESCA regulator table (2600, 1580), including dmesg timestamp prefix. */
    private val esca = listOf(
        "[  812.004211] te_rail: inicio (so leitura)",
        "[  812.004260] te_rail: sec=0x6000 off=0x9a40",
        "[  812.004301] te_rail R VDD_MIF ch=0 vsel=0x0121/0xff en=0x0120 base=48 ofs=0 cur=112 max=176 min=72 req=1 cold_en=0 cold=0 cold_v=0 ema=0x00000000 ppc=0x00000000 sync=0x00000000",
        "[  812.004330] te_rail Q VDD_MIF 0 type=0 id=0 volt=112",
        "[  812.004402] te_rail R VDD_G3D ch=2 vsel=0x0141/0xff en=0x0140 base=48 ofs=0 cur=104 max=160 min=64 req=4 cold_en=1 cold=4 cold_v=8 ema=0x00000000 ppc=0x00000000 sync=0x00000000",
        "[  812.004431] te_rail Q VDD_G3D 0 type=0 id=45 volt=100",
        "[  812.004460] te_rail Q VDD_G3D 1 type=1 id=0 volt=104",
        "[  812.004489] te_rail Q VDD_G3D 2 type=1 id=1 volt=0",
        "[  812.004518] te_rail Q VDD_G3D 3 type=2 id=3 volt=120",
        "[  812.004600] te_rail: fim"
    )

    /** Requested voltage per rail in ACPM (2400). */
    private val acpm = listOf(
        "[  95.120001] te_rail: inicio (so leitura)",
        "[  95.120050] te_rail V VDD_CPUCL0 volt=88 id=35 dom=DVFS_IP_CPUCL0 own=1",
        "[  95.120071] te_rail V VDD_ALIVE volt=0 id=0 dom=DVFS_MIF own=0",
        "[  95.120090] te_rail V VDD_G3D volt=104 id=45 dom=DVFS_IP_G3D own=1",
        "[  95.120110] te_rail V VDD_MM volt=80 id=9 dom=? own=0",
        "[  95.120130] te_rail V VDD_INT volt=96 id=0 dom=DVFS_MIF own=0",
        "[  95.120200] te_rail: fim"
    )

    @Test
    fun escaRegulatorTable() {
        val rails = RailParser.parse(esca)
        assertEquals(listOf("VDD_MIF", "VDD_G3D"), rails.map { it.name })

        val g3d = rails[1]
        assertEquals(650.0, g3d.curMv, 1e-9)
        assertEquals(400.0, g3d.minMv!!, 1e-9)
        assertEquals(1000.0, g3d.maxMv!!, 1e-9)
        assertEquals("on(+4)", g3d.coldInfo)
        // Only type 1 requests with non-zero voltage are cross-locks: zero voltage and power-off (type 2) are not.
        assertEquals(listOf("id=0:${mv(104)}mV"), g3d.crossLocks)
        assertNull(g3d.holder)

        assertEquals("off(0)", rails[0].coldInfo)
        assertTrue(rails[0].crossLocks.isEmpty())
        assertEquals(650.0, RailParser.gpuRailMv(rails)!!, 1e-9)
    }

    @Test
    fun acpmRequestedVoltages() {
        val rails = RailParser.parse(acpm)
        assertEquals(listOf("VDD_CPUCL0", "VDD_ALIVE", "VDD_G3D", "VDD_MM", "VDD_INT"), rails.map { it.name })
        rails.forEach {
            assertNull("${it.name}: ACPM does not publish the minimum", it.minMv)
            assertNull("${it.name}: ACPM does not publish the maximum", it.maxMv)
            assertNull("${it.name}: ACPM does not publish the cold offset", it.coldInfo)
            assertTrue(it.crossLocks.isEmpty())
        }

        val cl0 = rails[0]
        assertEquals(550.0, cl0.curMv, 1e-9)
        assertEquals("DVFS_IP_CPUCL0", cl0.holder)
        assertTrue(cl0.holderOwn)

        // No active request: 0 V and no rail holder.
        assertEquals(0.0, rails[1].curMv, 1e-9)
        assertNull(rails[1].holder)

        // Domain unnamed in device tree: falls back to numeric id.
        assertEquals("id=9", rails[3].holder)

        // INT held by MIF floor lock.
        assertEquals(600.0, rails[4].curMv, 1e-9)
        assertEquals("DVFS_MIF", rails[4].holder)
        assertFalse(rails[4].holderOwn)

        assertEquals(650.0, RailParser.gpuRailMv(rails)!!, 1e-9)
    }

    @Test
    fun gpuRailOnlyWhenTheGpuSetsIt() {
        fun g3d(line: String) = RailParser.gpuRailMv(RailParser.parse(listOf(line)))
        // Held by MIF floor lock or idle request: voltage says nothing about the GPU curve.
        assertNull(g3d("te_rail V VDD_G3D volt=112 id=0 dom=DVFS_MIF own=0"))
        assertNull(g3d("te_rail V VDD_G3D volt=72 id=56 dom=IDLE_VOLT_ID own=1"))
        // No request (GPU powered off).
        assertNull(g3d("te_rail V VDD_G3D volt=0 id=45 dom=DVFS_IP_G3D own=1"))
        assertEquals(631.25, g3d("te_rail V VDD_G3D volt=101 id=45 dom=DVFS_IP_G3D own=1")!!, 1e-9)
        // Missing GPU rail in the reading.
        assertNull(RailParser.gpuRailMv(RailParser.parse(acpm.filterNot { "VDD_G3D" in it })))
    }

    @Test
    fun linesWithoutRailsGiveNothing() {
        assertTrue(RailParser.parse(listOf("te_rail: inicio (so leitura)", "te_rail: sem fvmap", "te_rail: fim")).isEmpty())
        assertTrue(RailParser.parse(listOf("te_rail: deslocamento fora do esperado, parando")).isEmpty())
        assertTrue(RailParser.parse(emptyList()).isEmpty())
    }
}
