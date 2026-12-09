package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepGuardsTest {

    // --- 1. Clock residency & cap classification ---

    @Test
    fun clockSnapshotParsesClockStatsAndTimeInState() {
        val raw2600 = """
            CUR=980000
            MIN=980000
            MAX=980000
            SIOP=2147483647
            COOL=0
            TEMP=52400
            RS 980000 1000000
            RS 730000 50000
        """.trimIndent()
        val s26 = SweepGuards.parseClockSnapshot(raw2600)
        assertEquals(980_000, s26.curKhz)
        assertEquals(980_000, s26.maxKhz)
        assertEquals(0, s26.thermalCoolingState)
        assertEquals(52.4, s26.tempC!!, 0.01)
        assertFalse(s26.isSiopCapped(980_000))
        assertEquals(1_000_000L, s26.residencyUs[980_000])

        val raw1480 = """
            CUR=1300000
            MIN=1300000
            MAX=1025000
            SIOP=1025000
            COOL=0
            RM 1300000 100
            RM 1025000 250
        """.trimIndent()
        val s14 = SweepGuards.parseClockSnapshot(raw1480)
        assertTrue(s14.isSiopCapped(1_300_000))
        assertTrue(s14.isMaxCapped(1_300_000))
        assertEquals(250_000L, s14.residencyUs[1_025_000])
    }

    @Test
    fun evaluateClockWindowHoldsWhenResidencyAbove98Pct() {
        val before = SweepGuards.ClockSnapshot(
            curKhz = 980_000, maxKhz = 980_000, siopMaxKhz = Int.MAX_VALUE,
            residencyUs = mapOf(980_000 to 1_000_000L, 903_000 to 500_000L)
        )
        // 990 ms at 980 MHz, 10 ms at 903 MHz -> 99.0% at target (boundary transition noise) -> HELD.
        val after = SweepGuards.ClockSnapshot(
            curKhz = 0, // IFPO right after glFinish must NOT skip residency check or cause false fail
            maxKhz = 980_000, siopMaxKhz = Int.MAX_VALUE,
            residencyUs = mapOf(980_000 to 1_990_000L, 903_000 to 510_000L)
        )
        val v = SweepGuards.evaluateClockWindow(980_000, before, after)
        assertTrue(v.held)
        assertEquals(SweepGuards.ClockStatus.HELD, v.status)
        assertEquals(99.0, v.targetResidencyPct!!, 0.01)
    }

    @Test
    fun evaluateClockWindowCatchesMidBatchThermalThrottleEvenWhenCurReturnsToTarget() {
        val before = SweepGuards.ClockSnapshot(
            curKhz = 980_000, maxKhz = 980_000, siopMaxKhz = Int.MAX_VALUE, thermalCoolingState = 0,
            residencyUs = mapOf(980_000 to 1_000_000L, 730_000 to 200_000L)
        )
        // GPU bounced back to 980 MHz at end, but spent 30% of the batch at 730 MHz under TMU cooling.
        val after = SweepGuards.ClockSnapshot(
            curKhz = 980_000, maxKhz = 980_000, siopMaxKhz = Int.MAX_VALUE, thermalCoolingState = 2,
            residencyUs = mapOf(980_000 to 1_700_000L, 730_000 to 500_000L)
        )
        val v = SweepGuards.evaluateClockWindow(980_000, before, after)
        assertFalse(v.held)
        assertEquals(SweepGuards.ClockStatus.THERMAL_CAP, v.status)
        assertEquals(730_000, v.dominantBelowKhz)
        assertTrue(v.reasonTag().contains("TMU"))
        assertTrue(v.reasonTag().contains("730MHz"))
    }

    @Test
    fun evaluateClockWindowDistinguishesSiopCapFromExternalCap() {
        val before = SweepGuards.ClockSnapshot(curKhz = 1_300_000, maxKhz = 1_025_000, siopMaxKhz = 1_025_000)
        val after = SweepGuards.ClockSnapshot(curKhz = 1_025_000, maxKhz = 1_025_000, siopMaxKhz = 1_025_000)
        val vSiop = SweepGuards.evaluateClockWindow(1_300_000, before, after)
        assertEquals(SweepGuards.ClockStatus.SIOP_CAP, vSiop.status)

        val vExt = SweepGuards.evaluateClockWindow(
            1_300_000,
            before.copy(siopMaxKhz = Int.MAX_VALUE),
            after.copy(siopMaxKhz = Int.MAX_VALUE)
        )
        assertEquals(SweepGuards.ClockStatus.EXTERNAL_CAP, vExt.status)
    }

    @Test
    fun clockSnapshotScriptMatchesChipTimeSource() {
        val s26 = SweepGuards.clockSnapshotScript(ChipProfiles.EXYNOS_2600, "/sys/class/thermal/thermal_zone4/temp")
        assertTrue(s26.contains("/sys/kernel/gpu/gpu_clock_stats"))
        assertTrue(s26.contains("thermal-gpufreq-0"))
        assertTrue(s26.contains("/sys/kernel/gpu/gpu_siop_max_clock"))
        assertTrue(s26.contains("thermal_zone4/temp"))

        val s14 = SweepGuards.clockSnapshotScript(ChipProfiles.EXYNOS_1480)
        assertTrue(s14.contains("10e00000.sgpu/interface/time_in_state"))
        assertFalse(s14.contains("gpu_clock_stats"))
    }

    // --- 2. Multi-layer GPU fault detector ---

    @Test
    fun parseGpuInfoIgnoresCpuPageFaultsAndCapturesHardwareFaults() {
        val line = """"GHG_S":"1","GPF_S":"2","GTO_S":"3","GCF_S":"99","GRH_S":"0","GRF_S":"4","""
        val parsed = SweepGuards.parseGpuInfo(line)
        assertEquals(1, parsed["GHG_S"])
        assertEquals(2, parsed["GPF_S"])
        assertEquals(3, parsed["GTO_S"])
        assertEquals(0, parsed["GRH_S"])
        assertEquals(4, parsed["GRF_S"])
        // GCF_S is normal TTM CPU mmap page fault: must be excluded to prevent false alarms.
        assertFalse("GCF_S" in parsed)
    }

    @Test
    fun diffFaultsDetectsGuardGpuInfoAndDmesgIndependently() {
        val base = SweepGuards.parseFaultSnapshot(
            """
            GF=0
            GS=armada (arm=1): ponto0 980000 kHz 743750 uV
            GI="GHG_S":"0","GPF_S":"0","GTO_S":"0","GCF_S":"5","GRH_S":"0","GRF_S":"0",
            @@DMESG@@
            [  12.000000] [drm:amdgpu_job_timedout] ring gfx_0.0.0 timeout (old)
            """.trimIndent()
        )
        // Same state -> clean.
        assertFalse(SweepGuards.diffFaults(base, base).anyFault)

        // Silent soft_recovery increments GHG_S without te_gguard firing!
        val softRec = base.copy(gpuInfo = base.gpuInfo + ("GHG_S" to 1))
        val dSoft = SweepGuards.diffFaults(base, softRec)
        assertTrue(dSoft.anyFault)
        assertFalse(dSoft.fvmapRestoredByGuard)
        assertEquals(mapOf("GHG_S" to 1), dSoft.gpuInfoDeltas)
        assertTrue(dSoft.summary().contains("GHG_S+1"))

        // New dmesg page fault on chip without gpu_info (e.g., Exynos 1580 / 1480).
        val newPf = base.copy(
            gpuInfo = emptyMap(),
            dmesgFaults = base.dmesgFaults + "[ 512.123456] sgpu 10e00000.sgpu: [gfxhub] page fault (vmid:3)"
        )
        val dPf = SweepGuards.diffFaults(base.copy(gpuInfo = emptyMap()), newPf)
        assertTrue(dPf.anyFault)
        assertFalse(dPf.fvmapRestoredByGuard)
        assertEquals(1, dPf.newDmesgFaults.size)
        assertTrue(dPf.summary().contains("page fault"))

        // te_gguard triggered -> flags fvmapRestoredByGuard so Phase 2 reloads te_curve!
        // When both te_gguard and sgpu dmesg lines exist, summary prefers the sgpu line over redundant te_gguard.
        val gTrig = base.copy(
            guardFired = 1,
            dmesgFaults = base.dmesgFaults +
                "[ 520.000001] te_gguard: recuperacao #1: restaurados=1 clock 461000->408000->461000 ret=0/0 em 95 us" +
                "[ 520.100000] sgpu 23400000.sgpu: amdgpu: GPU reset succeeded, trying to resume"
        )
        val dGuard = SweepGuards.diffFaults(base, gTrig)
        assertTrue(dGuard.anyFault)
        assertTrue(dGuard.fvmapRestoredByGuard)
        assertTrue(dGuard.summary().contains("guarda(+1)"))
        assertTrue(dGuard.summary().contains("GPU reset succeeded"))

        // External HQM counter clear (value decreases) must NOT trigger a false fault.
        val cleared = softRec.copy(gpuInfo = softRec.gpuInfo + ("GHG_S" to 0))
        assertFalse(SweepGuards.diffFaults(softRec, cleared).anyFault)
    }

    @Test
    fun faultSnapshotScriptPassesProbePolicyAndExcludesBenignGuardLogs() {
        val script = SweepGuards.faultSnapshotScript()
        ProbePolicy.assertSafeCommand(script)
        assertTrue(script.contains("/sys/kernel/gpu/gpu_info"))
        assertTrue(script.contains("te_gguard: (armada|removida|manual)"))
    }

    // --- 3. Live fvmap SRAM verification ---

    @Test
    fun verifyCurveUvCatchesSilentStockRevert() {
        val uvTable = """
            S ok
            P G3D 0 1408000 787500 787500
            P G3D 1 1300000 750000 712500
            P G3D 2 1152000 706250 668750
        """.trimIndent()
        assertNull(SweepGuards.verifyCurveUv(uvTable, mapOf(1 to 712_500, 2 to 668_750)))

        // te_gguard silently restored fvmap back to stock 750000 uV while te_curve remained loaded:
        val stockTable = """
            S ok
            P G3D 0 1408000 787500 787500
            P G3D 1 1300000 750000 750000
            P G3D 2 1152000 706250 706250
        """.trimIndent()
        val err = SweepGuards.verifyCurveUv(stockTable, mapOf(1 to 712_500))
        assertNotNull(err)
        assertTrue(err!!.contains("750.0mV!=712.5mV"))
    }

    // --- 4. CLDVFS min + median knee analysis ---

    @Test
    fun cldvfsCatchesSustainedIntermittentMedianDropWithoutFalsePositives() {
        val baseMin = 180.0
        val baseMed = 180.5

        // Clean step: both min and median near 100%.
        val clean = GpuBenchResult(ok = true, frames = 5, divergences = 0, ratePerSec = 5.55, minBatchMs = 180.2, medianBatchMs = 180.7)
        val pClean = SweepGuards.evaluateStepPerf(baseMin, baseMed, clean)
        assertFalse(pClean.suspectCldvfs)

        // Intermittent CLDVFS: 1 lucky sample stays at 98.4% (above 98.0%), but median drops to 96.5% on BOTH passes!
        val droop1 = GpuBenchResult(ok = true, frames = 5, divergences = 0, ratePerSec = 5.46, minBatchMs = 183.0, medianBatchMs = 187.0)
        val droop2 = GpuBenchResult(ok = true, frames = 5, divergences = 0, ratePerSec = 5.45, minBatchMs = 183.2, medianBatchMs = 186.5)
        val p1 = SweepGuards.evaluateStepPerf(baseMin, baseMed, droop1)
        val p2 = SweepGuards.evaluateStepPerf(baseMin, baseMed, droop2)
        assertTrue(p1.minRatioPct >= 98.0)
        assertTrue(p1.suspectCldvfs)
        assertTrue(SweepGuards.isConfirmedCldvfs(p1, p2))
        assertTrue(p1.cldvfsReason(p2).contains("intermitente"))

        // Single-pass OS preemption noise: pass 1 median drops, confirm pass recovers cleanly -> NOT CLDVFS.
        assertFalse(SweepGuards.isConfirmedCldvfs(p1, pClean))
    }

    // --- 5. GpuBenchEngine 64-bit FNV-1a and uniformity helpers ---

    @Test
    fun fnv1a64DetectsSingleBitFlipInLastLaneAndUniformBuffers() {
        val buf = IntArray(65_536) { it * 2654435761L.toInt() xor 0x5A5A5A5A }
        val h1 = GpuBenchEngine.fnv1a64(buf)
        assertFalse(GpuBenchEngine.isUniform(buf))

        // Flip 1 single bit in the very last lane (index 65535 — previously unchecked!).
        buf[65_535] = buf[65_535] xor 1
        val h2 = GpuBenchEngine.fnv1a64(buf)
        assertNotEquals(h1, h2)

        // Uniform/blank framebuffer (e.g., dropped draw leaving only clear color).
        val blank = IntArray(1024) { 0xFF19120D.toInt() }
        assertTrue(GpuBenchEngine.isUniform(blank))
    }
}
