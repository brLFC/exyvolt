package com.exyvolt.app.ui

import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.CurvaPoint
import com.exyvolt.app.core.FvPoint
import com.exyvolt.app.core.FvmapMath
import com.exyvolt.app.core.HardwareSpec
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CurveCardsTest {

    private fun readResource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream(name)!!.bufferedReader().use { it.readText() }

    @Test
    fun buildOscPointsUsesRealChipFvmapAcrossAllSupportedChips() {
        val e2600G3d = (ChipProfiles.EXYNOS_2600.referenceG3d.reversed() + (180 to 531_250)).mapIndexed { idx, (mhz, uv) ->
            FvPoint("G3D", idx, mhz * 1000, uv, uv)
        }
        val cases = listOf(
            ChipProfiles.EXYNOS_2600 to e2600G3d,
            ChipProfiles.EXYNOS_2400 to FvmapMath.parseTeCurveTable(readResource("e2400/te_curve_table.txt")).points.filter { it.domain == "G3D" },
            ChipProfiles.EXYNOS_1580 to FvmapMath.parseTeCurveTable(readResource("e1580/te_curve_table.txt")).points.filter { it.domain == "G3D" }
        )
        for ((profile, g3d) in cases) {
            val curva = g3d.map { p -> CurvaPoint(p.index, p.rateKhz / 1000, (p.origUv - 2 * HardwareSpec.STEP_UV).coerceAtLeast(HardwareSpec.FLOOR_UV)) }
            val (pts, isReal) = buildOscPoints(g3d, emptyList(), curva, profile)
            assertTrue("${profile.name} should use real chip fvmap instead of reference fallback", isReal)
            assertTrue("${profile.name} should have >= 2 points", pts.size >= 2)
            assertTrue("${profile.name} should exclude levels below gpuMinKhz", pts.all { it.mhz >= profile.gpuMinKhz / 1000 })
            assertTrue("${profile.name} should be sorted ascending by MHz", pts.zipWithNext().all { (a, b) -> a.mhz <= b.mhz })
            assertTrue("${profile.name} UV should not drop below floor", pts.all { it.uvMv >= HardwareSpec.FLOOR_UV / 1000.0 })
        }
    }

    @Test
    fun buildOscPointsFallsBackToReferenceWhenTableIsIncomplete() {
        val partial = listOf(FvPoint("G3D", 0, 980_000, 750_000, 750_000))
        val (pts, isReal) = buildOscPoints(partial, emptyList(), emptyList(), ChipProfiles.EXYNOS_2600)
        assertFalse(isReal)
        assertEquals(ChipProfiles.EXYNOS_2600.referenceG3d.size, pts.size)
    }
}
