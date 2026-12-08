package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CoreTextTest {

    @Test
    fun encodeDecodeRoundTripPreservesNestedTypesAndEscapes() {
        val cases = listOf(
            CoreText.Raw("plain | text \\ with\nnewlines\rand pipes"),
            CoreText.Res(CoreTextKey.SWEEP_DETAIL_P1_STEP, 797, "650.00", 4),
            CoreText.Res(
                CoreTextKey.CRASH_SUM_REBOOTED,
                CoreText.Res(CoreTextKey.CRASH_AT_P2_DROP, 980, 3, " (725.00 mV)")
            ),
            CoreText.Joined(
                listOf(
                    CoreText.Res(CoreTextKey.CRASH_RESET_CODE_DESC, "DPON", CoreText.Res(CoreTextKey.CRASH_RESET_DPON)),
                    CoreText.Raw("watchdog|reset"),
                    CoreText.Res(CoreTextKey.CRASH_GPU_SIGNALS)
                ),
                " · "
            ),
            CoreText.Res(CoreTextKey.SHELL_TIMEOUT, 30L)
        )
        for (original in cases) {
            val encoded = CoreText.encode(original)
            assertTrue("Encoded CoreText must be single-line: $encoded", '\n' !in encoded && '\r' !in encoded)
            assertEquals(original, CoreText.decode(encoded))
        }
        assertNull(CoreText.decode("bad"))
        assertNull(CoreText.decode("K:NON_EXISTENT_KEY"))
    }

    @Test
    fun sweepCrashInterruptionPersistsLocalizedFieldsAndFallsBackForLegacyFiles() {
        val crumb = SweepCrash.Breadcrumb(
            phase = 1,
            khz = 980_000,
            mhz = 980,
            points = "0",
            step = 4,
            margin = 0,
            uv = 718_750,
            stage = SweepCrash.STAGE_MEASURE
        )
        val verdict = SweepCrash.Verdict(
            bootsSince = 1,
            code = "DPON",
            androidReason = "watchdog",
            userRequested = false,
            cap = 3,
            gpuSignals = listOf("sgpu job timeout"),
            latestIsInterrupting = true
        )
        val intr = SweepCrash.buildReport(
            crumb = crumb,
            outcome = SweepCrash.Outcome.REBOOT,
            writtenMs = 1_700_000_000_000L,
            verdict = verdict,
            info = null,
            sameBoot = null,
            partialLog = emptyList(),
            appVersion = "0.0.2-beta"
        )
        val decoded = SweepCrash.Interruption.decode(intr.encode())
        assertNotNull(decoded)
        assertEquals(intr.summaryUi, decoded!!.summaryUi)
        assertEquals(intr.reasonUi, decoded.reasonUi)
        assertEquals(intr.capNoteUi, decoded.capNoteUi)

        // Legacy file without *_ui lines falls back gracefully to CoreText.Raw.
        val legacy = "rebooted=1\nsummary=Legacy summary\nreason=DPON\ncap=Cap note\n-----\nreport body"
        val legacyDecoded = SweepCrash.Interruption.decode(legacy)
        assertNotNull(legacyDecoded)
        assertEquals(CoreText.Raw("Legacy summary"), legacyDecoded!!.summaryUi)
        assertEquals(CoreText.Raw("DPON"), legacyDecoded.reasonUi)
        assertEquals(CoreText.Raw("Cap note"), legacyDecoded.capNoteUi)
    }

    @Test
    fun localizedCoreHelpersProduceExpectedKeys() {
        // SiopSync
        val offImmediate = SiopSync.uiMessage(true, SiopSync.Restart(true, "100", "200", "100", true))
        assertEquals(CoreText.Res(CoreTextKey.SIOP_OFF_IMMEDIATE), offImmediate)
        val offLimited = SiopSync.uiMessage(true, SiopSync.Restart(true, "100", "200", "70", true))
        assertTrue(offLimited is CoreText.Joined && offLimited.parts.size == 2)

        // FuelGaugeProbe
        assertEquals(
            CoreText.Res(CoreTextKey.FG_UNPLUG_CHARGER_DNA),
            FuelGaugeProbe.parseBatteryProblemUi("ST=Charging\nON=1\n", forDna = true)
        )
        assertEquals(
            CoreText.Res(CoreTextKey.FG_NOT_DISCHARGING, "Not charging"),
            FuelGaugeProbe.parseBatteryProblemUi("ST=Not charging\nON=0\n", forDna = false)
        )
        assertNull(FuelGaugeProbe.parseBatteryProblemUi("ST=Discharging\nON=0\n", forDna = false))

        // KmiMath
        val insmodUi = KmiMath.explainInsmodFailureUi("te_curve", "te_curve: disagrees about version of symbol get_fvmap_base")
        assertEquals(CoreText.Res(CoreTextKey.KMI_INSMOD_CRC, "te_curve", "get_fvmap_base"), insmodUi)

        // ModuleOutput
        val modUi = ModuleOutput.summaryUi("te_asv", emptyMap(), listOf("te_asv G G3D 5", "te_asv G MIF 6"))
        assertEquals(CoreText.Res(CoreTextKey.MODOUT_ASV_GROUPS, 2), modUi)

        // ProbePolicy localized exception keeps IllegalArgumentException inheritance
        val exc = runCatching { ProbePolicy.assertSafeCommand("cat /proc/reset_summary") }.exceptionOrNull()
        assertTrue(exc is IllegalArgumentException && exc is LocalizedThrowable)
        assertEquals(
            CoreText.Res(CoreTextKey.SHELL_POLICY_READ_BLOCKED, "/proc/reset_summary"),
            (exc as LocalizedThrowable).uiText
        )
    }
}
