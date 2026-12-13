package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FvmapMathTest {

    /** Sample stock G3D table (te_curve format: index, kHz, stock uV, and current uV). */
    private val sampleBootG3d = listOf(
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

    /** Synthetic curve: each level drops [drops] 6.25 mV steps below stock. */
    private fun syntheticCurve(drops: List<Int>, header: String): String = buildString {
        appendLine(header)
        sampleBootG3d.forEachIndexed { i, p ->
            appendLine("$i ${p.rateKhz / 1000} ${p.origUv - drops[i] * HardwareSpec.STEP_UV}")
        }
    }

    private val drops = listOf(5, 4, 4, 3, 3, 2, 2, 2, 1, 1, 1, 0, 0, 0, 0)

    @Test
    fun computeCurveStepsFollowsTheTargets() {
        val curva = FvmapMath.parseCurvaText(syntheticCurve(drops, "# Curva gerada pelo Auto-Sweep ExyVolt vTeste"))
        val steps = FvmapMath.computeCurveSteps(sampleBootG3d, curva)
        assertEquals(drops.map { -it }, steps)
    }

    @Test
    fun computeCurveStepsCapsTheDropAndIgnoresRaises() {
        // Target 30 steps below: te_curve caps at MAX_GPU_DROP_STEPS. Target above stock: 0.
        val curva = sampleBootG3d.mapIndexed { i, p ->
            val target = when (i) {
                0 -> p.origUv - 30 * HardwareSpec.STEP_UV
                1 -> p.origUv + 2 * HardwareSpec.STEP_UV
                else -> p.origUv
            }
            CurvaPoint(i, p.rateKhz / 1000, target)
        }
        val steps = FvmapMath.computeCurveSteps(sampleBootG3d, curva)
        assertEquals(-HardwareSpec.MAX_GPU_DROP_STEPS, steps[0])
        assertEquals(0, steps[1])
    }

    @Test
    fun formatStepsParamKeepsPlainIntegers() {
        assertEquals("0,-3,0,-20", FvmapMath.formatStepsParam(listOf(0, -3, 0, -20)))
    }

    @Test
    fun legacyTestCurveIsNeverCalibrated() {
        // Header written automatically by early versions with the test device's curve.
        val text = syntheticCurve(drops, "# Alvos absolutos (uV) por ponto da G3D (indice MHz uV) - Curva UV validada.")
        val src = FvmapMath.detectCurvaSource(text)
        assertEquals(CurvaOrigin.LEGACY, src.origin)
        assertEquals(false, src.calibrated)
    }

    @Test
    fun sweepAndManualCurvasAreDetectedAsCalibrated() {
        val sweep = syntheticCurve(drops, "# Curva gerada pelo Auto-Sweep ExyVolt v0.0.3-alpha")
        val manual = syntheticCurve(drops, "# Curva G3D salva manualmente na aba Avançado")
        assertEquals(CurvaOrigin.AUTO_SWEEP, FvmapMath.detectCurvaSource(sweep).origin)
        assertEquals(CurvaOrigin.MANUAL, FvmapMath.detectCurvaSource(manual).origin)
        assertEquals(true, FvmapMath.detectCurvaSource(sweep).calibrated)
        assertEquals(true, FvmapMath.detectCurvaSource(manual).calibrated)
        assertEquals(15, FvmapMath.parseCurvaText(sweep).size)
    }

    @Test
    fun unknownHeaderIsNotCalibrated() {
        val src = FvmapMath.detectCurvaSource(syntheticCurve(drops, "# curva copiada de um fórum"))
        assertEquals(CurvaOrigin.CUSTOM, src.origin)
        assertEquals(false, src.calibrated)
    }

    @Test
    fun missingCurvaIsReported() {
        assertEquals(CurvaOrigin.MISSING, FvmapMath.detectCurvaSource(null).origin)
        assertEquals(CurvaOrigin.MISSING, FvmapMath.detectCurvaSource("  ").origin)
    }

    @Test
    fun fingerprintIsStableAndChipSpecific() {
        val fp = FvmapMath.fvmapFingerprint(sampleBootG3d)
        assertEquals(8, fp!!.length)
        // List order does not matter; neither does current voltage (applied curve).
        val shuffledWithUv = sampleBootG3d.reversed().map { it.copy(curUv = it.origUv - 12500) }
        assertEquals(fp, FvmapMath.fvmapFingerprint(shuffledWithUv))
        // Another chip: a single different stock level changes the fingerprint.
        val otherChip = sampleBootG3d.map { if (it.index == 4) it.copy(origUv = it.origUv - 6250) else it }
        assertNotEquals(fp, FvmapMath.fvmapFingerprint(otherChip))
        assertNull(FvmapMath.fvmapFingerprint(emptyList()))
    }

    @Test
    fun fingerprintHeaderRoundTripsThroughDetection() {
        val fp = FvmapMath.fvmapFingerprint(sampleBootG3d)
        val text = buildString {
            appendLine("# Curva gerada pelo Auto-Sweep ExyVolt v0.0.3-alpha")
            appendLine(FvmapMath.fingerprintHeader(sampleBootG3d))
            sampleBootG3d.forEachIndexed { i, p -> appendLine("$i ${p.rateKhz / 1000} ${p.origUv}") }
        }
        val src = FvmapMath.detectCurvaSource(text)
        assertEquals(fp, src.fingerprint)
        assertEquals(true, src.matches(fp))
        assertEquals(false, src.matches("deadbeef"))
        // Curve without fingerprint (older versions) or without fvmap read: unknown match.
        assertNull(FvmapMath.detectCurvaSource(syntheticCurve(drops, "# Curva gerada pelo Auto-Sweep")).matches(fp))
        assertNull(src.matches(null))
    }

    @Test(expected = IllegalArgumentException::class)
    fun probePolicyBlocksPowerRailDbg() {
        ProbePolicy.assertSafeCommand("cat /sys/kernel/debug/exynos-power-rail/power-rail-dbg")
    }

    @Test(expected = IllegalArgumentException::class)
    fun probePolicyBlocksThermalStatus() {
        ProbePolicy.assertSafeCommand("cat /sys/kernel/thermal_status")
    }

    @Test
    fun probePolicyAllowsRegisteredAppDirAndKsuModule() {
        ProbePolicy.registerAppDir("/data/user/0/com.exyvolt.app/files")
        ProbePolicy.assertWritablePath("/data/user/0/com.exyvolt.app/files/exyvolt_data/curva.txt")
        ProbePolicy.assertWritablePath("${HardwareSpec.KSU_MOD_DIR}/module.prop")
        ProbePolicy.assertWritablePath("/sys/kernel/gpu/gpu_max_clock")
    }

    @Test(expected = IllegalArgumentException::class)
    fun probePolicyBlocksUnlistedPath() {
        ProbePolicy.assertWritablePath("/data/system/packages.xml")
    }

    @Test(expected = IllegalArgumentException::class)
    fun probePolicyBlocksSiblingPrefixTrick() {
        // "/files-evil" must not pass via the "/files" prefix
        ProbePolicy.registerAppDir("/data/user/0/com.exyvolt.app/files")
        ProbePolicy.assertWritablePath("/data/user/0/com.exyvolt.app/files-evil/x")
    }

    @Test(expected = IllegalArgumentException::class)
    fun probePolicyBlocksResetSummary() {
        ProbePolicy.assertSafeCommand("cat /proc/reset_summary")
    }

    @Test
    fun parseTeCurveTableSkipsMalformedLines() {
        val raw = """
            S ok 0 pontos gravados
            P G3D 0 980000 750000 750000
            P G3D bad 874000 700000 700000
            P G3D 1 874000 700000 700000
        """.trimIndent()
        val parsed = FvmapMath.parseTeCurveTable(raw)
        assertEquals(2, parsed.points.size)
        assertEquals(listOf(0, 1), parsed.points.map { it.index })
    }
}
