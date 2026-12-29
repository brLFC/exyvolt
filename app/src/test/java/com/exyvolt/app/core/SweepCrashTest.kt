package com.exyvolt.app.core

import java.time.LocalDateTime
import java.time.ZoneOffset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SweepCrashTest {

    private fun utc(y: Int, mo: Int, d: Int, h: Int, mi: Int, s: Int) =
        LocalDateTime.of(y, mo, d, h, mi, s).toEpochSecond(ZoneOffset.UTC)

    /** Phase 1 breadcrumb at 650 MHz step -7, recorded at 21:34:00 UTC on 2026-12-04. */
    private val crumbAtS = utc(2026, 12, 4, 21, 34, 0)
    private val phase1 = SweepCrash.Breadcrumb(
        phase = 1, khz = 650_000, mhz = 650, points = "7+8", step = 7, margin = 2, uv = 681_250,
        stage = SweepCrash.STAGE_MEASURE, fingerprint = "abc123", bootHash = "b00700000001", pid = 4242,
        uptimeMs = 100_000L, wallMs = crumbAtS * 1000
    )

    // --- Breadcrumb ---

    @Test
    fun breadcrumbRoundTrips() {
        assertEquals(phase1, SweepCrash.Breadcrumb.parse(phase1.encode()))
        val phase2 = SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = 0, stage = SweepCrash.STAGE_LOAD)
        assertEquals(phase2, SweepCrash.Breadcrumb.parse(phase2.encode()))
        // A newline inside a text field must not inject a new key.
        val odd = phase1.copy(points = "7+8\nfase=2", stage = "a\nb")
        val back = SweepCrash.Breadcrumb.parse(odd.encode())!!
        assertEquals(1, back.phase)
        assertEquals("7+8 fase=2", back.points)
    }

    @Test
    fun stageNamesFromOlderVersionsAreConverted() {
        fun stage(old: String) = SweepCrash.Breadcrumb.parse("v=1\nfase=1\nkhz=650000\nmhz=650\npasso=7\netapa=$old")!!.stage
        assertEquals(SweepCrash.STAGE_MEASURE, stage("medindo"))
        assertEquals(SweepCrash.STAGE_SETTLE, stage("conferindo a guarda"))
        assertEquals(SweepCrash.STAGE_LOAD, stage("carregando a curva"))
        assertEquals(SweepCrash.STAGE_VALIDATE, stage("validação 3D"))
        assertEquals(SweepCrash.STAGE_BASELINE, stage("baseline"))
    }

    @Test
    fun breadcrumbRejectsGarbage() {
        assertNull(SweepCrash.Breadcrumb.parse(""))
        assertNull(SweepCrash.Breadcrumb.parse("v=1\nfase=3\nkhz=650000"))
        assertNull(SweepCrash.Breadcrumb.parse("qualquer coisa"))
        assertNull(SweepCrash.Breadcrumb.parse("idx=7 uv=812500 step=-7"))
    }

    @Test
    fun legacyBreadcrumbIsPhaseOneByMhz() {
        val b = SweepCrash.Breadcrumb.parse("idx=7+8 mhz=650 uv=812500 step=-7\n")!!
        assertTrue(b.legacy)
        assertEquals(1, b.phase)
        assertEquals(650_000, b.khz)
        assertEquals(650, b.mhz)
        assertEquals("7+8", b.points)
        assertEquals(7, b.step)
        assertEquals(812_500, b.uv)
        assertEquals(SweepCrash.STAGE_MEASURE, b.stage)
        assertNull(b.bootHash)
        assertEquals(SweepCrash.STAGE_BASELINE, SweepCrash.Breadcrumb.parse("idx=3 mhz=350 uv=700000 step=-0")!!.stage)
    }

    // --- Caps ---

    @Test
    fun capIsOneStepAboveTheCrash() {
        assertEquals(6, SweepCrash.capFor(phase1))
        assertEquals(0, SweepCrash.capFor(phase1.copy(step = 1)))
        // At stock (step 0) or without a locked clock, there is no culprit step.
        assertNull(SweepCrash.capFor(phase1.copy(step = 0)))
        assertNull(SweepCrash.capFor(phase1.copy(khz = 0)))
        // Phase 2: rebooting drop minus 1, plus the margin Phase 1 subtracts from the last passing step.
        val v = SweepCrash.Breadcrumb(phase = 2, khz = 650_000, mhz = 650, drop = 5, margin = 2)
        assertEquals(6, SweepCrash.capFor(v))
        assertNull(SweepCrash.capFor(v.copy(drop = 0)))
        assertNull(SweepCrash.capFor(v.copy(khz = 0)))
    }

    @Test
    fun crashCapsKeepTheLowestPerClockAndFollowTheTable() {
        val a = SweepCrash.CrashCaps().with(650_000, 6, "fp1").with(650_000, 8, "fp1").with(750_000, 4, "fp1")
        assertEquals("fp1", a.fingerprint)
        assertEquals(mapOf(650_000 to 6, 750_000 to 4), a.caps)
        assertEquals(a, SweepCrash.CrashCaps.parse(a.encode()))
        // Different stock table: old caps no longer apply.
        assertEquals(SweepCrash.CrashCaps("fp2", mapOf(850_000 to 3)), a.with(850_000, 3, "fp2"))
        assertEquals(a, a.forTable("fp1"))
        assertNull(a.forTable("fp2"))
        // Without a stored fingerprint (cap from a legacy breadcrumb), adopt the current table.
        val legacy = SweepCrash.CrashCaps(null, mapOf(650_000 to 6))
        assertEquals(SweepCrash.CrashCaps("fp1", mapOf(650_000 to 6)), legacy.forTable("fp1"))
        // Without any caps, nothing to compare: return as-is.
        assertEquals(SweepCrash.CrashCaps("fp9"), SweepCrash.CrashCaps("fp9").forTable("fp1"))
        // Lookup by kHz, or by MHz * 1000 for MHz-only caps.
        assertEquals(6, a.capFor(650_000, 650))
        assertEquals(6, a.capFor(649_999, 650))
        assertNull(a.capFor(500_000, 500))
    }

    @Test
    fun crashCapsParseSkipsBadLines() {
        val c = SweepCrash.CrashCaps.parse("fp=\n650000=6\nlixo\n-1=3\n750000=-2\n0=1\n850000=x\n")
        assertNull(c.fingerprint)
        assertEquals(mapOf(650_000 to 6), c.caps)
    }

    // --- Reboot reason ---

    @Test
    fun resetCodesAndExtra() {
        assertEquals("watchdog", SweepCrash.describeReset("wpon"))
        assertEquals("kernel panic", SweepCrash.describeReset(" KPON "))
        // A56: DPON with "Watchdog detected hard LOCKUP" in extra.
        assertEquals("probable debug panic (hang caught by the watchdog)", SweepCrash.describeReset("DPON"))
        assertNull(SweepCrash.describeReset("XPON"))
        assertNull(SweepCrash.describeReset(null))
        assertEquals(mapOf("RCNT" to "0"), SweepCrash.parseExtra("RCNT: 0 / PC: - LR: -"))
        val e = SweepCrash.parseExtra("RCNT: 1 / PC: sgpu_ifpo_wait+0x1c LR: dbg_snapshot_expire_watchdog+0x40 / WDGC: sgpu_ib_test")
        assertEquals("1", e["RCNT"])
        assertEquals("sgpu_ifpo_wait+0x1c", e["PC"])
        assertEquals("dbg_snapshot_expire_watchdog+0x40", e["LR"])
        assertEquals("sgpu_ib_test", e["WDGC"])
        assertTrue(SweepCrash.parseExtra(null).isEmpty())
    }

    @Test
    fun bootResetRtcIsUtc() {
        assertEquals(utc(2026, 12, 4, 21, 34, 37), SweepCrash.parseRtc("[ 178] 261204 21:34:37"))
        assertNull(SweepCrash.parseRtc("no time"))
    }

    @Test
    fun sectionsStopAtEnd() {
        val s = SweepCrash.sections("antes\n@@a\nx\ny\n@@b\n@@end\ndepois\n")
        assertEquals("x\ny\n", s["a"])
        assertEquals("", s["b"])
        assertFalse(s.values.any { it.contains("antes") || it.contains("depois") })
    }

    private val header = "[ IDX] RTC / RR (CNT) / KEY / M / VCELL ( BAT)(C) / TMU[TRIP],BAT / DT / SLOT / BOOTING SEQUENCE"

    private fun rebootRaw(
        reason: String,
        history: List<Pair<String, Long>>,
        resets: List<Triple<Int, String, String>>,
        kmsg: List<String> = emptyList(),
        extra: String = "RCNT: 0 / PC: - LR: -"
    ) = buildString {
        appendLine("@@reset_reason"); appendLine(reason)
        appendLine("@@reset_rwc"); appendLine("3")
        appendLine("@@store_lastkmsg"); appendLine("1")
        appendLine("@@pwrsrc"); appendLine("OFFSRC: - / ONSRC: PWRON / RSTSTAT: SWRESET")
        appendLine("@@extra"); appendLine(extra)
        appendLine("@@props")
        appendLine("sys.boot.reason=${history.firstOrNull()?.first.orEmpty()}")
        appendLine("ro.boot.bootreason=reboot")
        appendLine("sys.boot.reason.last=")
        appendLine("@@history")
        history.forEach { (r, t) -> appendLine("$r,$t") }
        appendLine("@@auto_comment"); appendLine()
        appendLine("@@boot_reset")
        appendLine(header)
        resets.forEach { (idx, rtc, rr) -> appendLine("[ $idx] $rtc / $rr ( 0) / ___ / N / 3643mV( 10%)(-) / 36[0],29 / 2 / a / BL") }
        appendLine("@@last_kmsg")
        kmsg.forEach { appendLine(it) }
        appendLine("@@end")
    }

    @Test
    fun rebootInfoParsesEverySection() {
        val raw = rebootRaw(
            "WPON",
            history = listOf("reboot,watchdog" to crumbAtS + 50, "reboot,userrequested" to crumbAtS - 3600),
            resets = listOf(Triple(179, "261204 21:34:37", "WP"), Triple(178, "261204 20:00:00", "RP")),
            kmsg = listOf("[10675.073220] [2: kworker/2: 681] sgpu: IB test failed")
        )
        val info = SweepCrash.RebootInfo.parse(raw)
        assertEquals("WPON", info.resetReason)
        assertEquals("3", info.resetCount)
        assertEquals("OFFSRC: - / ONSRC: PWRON / RSTSTAT: SWRESET", info.pwrsrc)
        assertEquals(mapOf("RCNT" to "0"), info.extra)
        assertEquals("reboot,watchdog", info.bootReason)
        assertEquals(listOf(SweepCrash.BootHistoryEntry("reboot,watchdog", crumbAtS + 50), SweepCrash.BootHistoryEntry("reboot,userrequested", crumbAtS - 3600)), info.history)
        assertNull(info.autoComment)
        assertEquals(header, info.bootResetHeader)
        assertEquals(2, info.bootResets.size)
        assertEquals(179, info.bootResets[0].idx)
        assertEquals("WPON", info.bootResets[0].code)
        assertEquals(utc(2026, 12, 4, 21, 34, 37), info.bootResets[0].epochS)
        assertEquals("RPON", info.bootResets[1].code)
        assertEquals(1, info.kmsg.size)
        // Without sys.boot.reason, fall back to ro.boot.bootreason.
        assertEquals("reboot", SweepCrash.RebootInfo(props = mapOf("sys.boot.reason" to " ", "ro.boot.bootreason" to "reboot")).bootReason)
    }

    @Test
    fun watchdogAfterTheCrumbRecordsTheCap() {
        val info = SweepCrash.RebootInfo.parse(
            rebootRaw(
                "WPON",
                history = listOf("reboot,watchdog" to crumbAtS + 50, "reboot,userrequested" to crumbAtS - 3600),
                resets = listOf(Triple(179, "261204 21:34:37", "WP"), Triple(178, "261204 20:00:00", "RP")),
                kmsg = listOf("[10675.073220] [2: kworker/2: 681] sgpu: IB test failed")
            )
        )
        val v = SweepCrash.judge(phase1, info, crumbAtS * 1000)
        assertEquals(1, v.bootsSince)
        assertEquals("WPON", v.code)
        assertEquals("reboot,watchdog", v.androidReason)
        assertFalse(v.userRequested)
        assertEquals(6, v.cap)
        assertTrue(v.latestIsInterrupting)
        assertEquals(1, v.gpuSignals.size)
        assertTrue(v.gpuSignals[0].startsWith("last_kmsg:"))
    }

    @Test
    fun userRequestedRebootRecordsNoCap() {
        val info = SweepCrash.RebootInfo.parse(
            rebootRaw(
                "RPON",
                history = listOf("reboot,userrequested" to crumbAtS + 50),
                resets = listOf(Triple(179, "261204 21:34:37", "RP"))
            )
        )
        val v = SweepCrash.judge(phase1, info, crumbAtS * 1000)
        assertTrue(v.userRequested)
        assertNull(v.cap)
        // Android says userrequested, but the bootloader logged a watchdog: err on the side of capping.
        val wd = SweepCrash.RebootInfo.parse(
            rebootRaw(
                "WPON",
                history = listOf("reboot,userrequested" to crumbAtS + 50),
                resets = listOf(Triple(179, "261204 21:34:37", "WP"))
            )
        )
        val v2 = SweepCrash.judge(phase1, wd, crumbAtS * 1000)
        assertFalse(v2.userRequested)
        assertEquals(6, v2.cap)
    }

    @Test
    fun secondRebootPointsAtTheFirstOneAfterTheCrumb() {
        val info = SweepCrash.RebootInfo.parse(
            rebootRaw(
                "RPON",
                // History entries are ordered newest to oldest.
                history = listOf("reboot,userrequested" to crumbAtS + 400, "reboot,watchdog" to crumbAtS + 50),
                resets = listOf(Triple(180, "261204 21:40:30", "RP"), Triple(179, "261204 21:34:37", "WP")),
                kmsg = listOf("[12.0] sgpu: algo do boot errado")
            )
        )
        val v = SweepCrash.judge(phase1, info, crumbAtS * 1000)
        assertEquals(2, v.bootsSince)
        assertEquals("WPON", v.code)
        assertEquals("reboot,watchdog", v.androidReason)
        assertFalse(v.userRequested)
        assertEquals(6, v.cap)
        // reset_reason, extra, and last_kmsg describe the latest reboot, not the one that interrupted Sweep.
        assertFalse(v.latestIsInterrupting)
        assertTrue(v.gpuSignals.isEmpty())
    }

    @Test
    fun noTimedHistoryFallsBackToTheCurrentReason() {
        val v = SweepCrash.judge(phase1, SweepCrash.RebootInfo(resetReason = "kpon"), crumbAtS * 1000)
        assertNull(v.bootsSince)
        assertEquals("KPON", v.code)
        assertEquals(6, v.cap)
        assertTrue(v.latestIsInterrupting)
        // Without a readable breadcrumb, nothing to cap.
        assertNull(SweepCrash.judge(null, SweepCrash.RebootInfo(resetReason = "WPON"), crumbAtS * 1000).cap)
    }

    @Test
    fun gpuSignalsComeFromExtraAndKmsg() {
        val info = SweepCrash.RebootInfo(
            extra = SweepCrash.parseExtra("RCNT: 1 / PC: sgpu_ifpo_wait+0x1c LR: - / WDGC: sgpu_ib_test"),
            kmsg = listOf("[1.0] wlan: nada", "[2.0] amdgpu: ring gfx timeout")
        )
        val s = SweepCrash.gpuSignals(info)
        assertEquals(listOf("WDGC: sgpu_ib_test", "PC: sgpu_ifpo_wait+0x1c", "last_kmsg: [2.0] amdgpu: ring gfx timeout"), s)
        assertTrue(SweepCrash.gpuSignals(SweepCrash.RebootInfo(kmsg = listOf("[1.0] wlan: timeout"))).isEmpty())
    }

    // --- Reboot vs. app death ---

    @Test
    fun classifyByBootHashThenClocks() {
        val now = 2_000_000_000_000L
        // Different boot.
        assertEquals(SweepCrash.Outcome.REBOOT, SweepCrash.classify(phase1, 0, "b00700000002", 4242, 50_000, now))
        // Same boot and same process: this process's own Sweep.
        assertEquals(SweepCrash.Outcome.OWN, SweepCrash.classify(phase1, 0, "b00700000001", 4242, 50_000, now))
        // Same boot, different process: the app was killed.
        assertEquals(SweepCrash.Outcome.APP_DIED, SweepCrash.classify(phase1, 0, "b00700000001", 777, 50_000, now))

        // Without the hash (unreadable boot_id): both clocks derive the boot time.
        val noHash = phase1.copy(bootHash = null, uptimeMs = 100_000L, wallMs = 1_000_100_000L)
        assertEquals(SweepCrash.Outcome.REBOOT, SweepCrash.classify(noHash, 0, null, 777, 50_000, 2_000_050_000L))
        assertEquals(SweepCrash.Outcome.REBOOT, SweepCrash.classify(noHash, 0, null, 777, 300_000, 1_000_400_000L + 60_000))
        assertEquals(SweepCrash.Outcome.APP_DIED, SweepCrash.classify(noHash, 0, null, 777, 200_000, 1_000_200_500L))

        // Legacy breadcrumb: only the file modification timestamp is available.
        val legacy = SweepCrash.Breadcrumb.parse("idx=7 mhz=650 uv=812500 step=-7")!!
        val bootWall = now - 60_000
        assertEquals(SweepCrash.Outcome.REBOOT, SweepCrash.classify(legacy, bootWall - 3_600_000, "x", 777, 60_000, now))
        assertEquals(SweepCrash.Outcome.APP_DIED, SweepCrash.classify(legacy, bootWall + 10_000, "x", 777, 60_000, now))
        assertEquals(SweepCrash.Outcome.REBOOT, SweepCrash.classify(null, bootWall - 3_600_000, "x", 777, 60_000, now))
    }

    @Test
    fun bootIdHashIsShortAndHidesTheId() {
        val id = "8c5b3e5e-1c2d-4f5a-9b1e-0d6f2a7c4e11"
        val h = SweepCrash.hashBootId(id)
        assertEquals(12, h.length)
        assertTrue(h.matches(Regex("[0-9a-f]{12}")))
        assertEquals(h, SweepCrash.hashBootId("$id\n"))
        assertNotEquals(h, SweepCrash.hashBootId("8c5b3e5e-1c2d-4f5a-9b1e-0d6f2a7c4e12"))
        assertFalse(id.contains(h))
    }

    // --- Report ---

    @Test
    fun interruptionRoundTrips() {
        val i = SweepCrash.Interruption(true, "O aparelho reiniciou", "WPON (watchdog)", "Limite gravado", "linha 1\n-----\nlinha 3", 1234L)
        assertEquals(i, SweepCrash.Interruption.decode(i.encode()))
        val bare = SweepCrash.Interruption(false, "The app closed", null, null, "x")
        assertEquals(bare, SweepCrash.Interruption.decode(bare.encode()))
        assertNull(SweepCrash.Interruption.decode("lixo"))
        assertNull(SweepCrash.Interruption.decode("rebooted=1\n-----\nx"))
    }

    @Test
    fun rebootReportCarriesReasonCapAndPartialLog() {
        val info = SweepCrash.RebootInfo.parse(
            rebootRaw(
                "WPON",
                history = listOf("reboot,watchdog" to crumbAtS + 50),
                resets = listOf(Triple(179, "261204 21:34:37", "WP"))
            )
        )
        val v = SweepCrash.judge(phase1, info, crumbAtS * 1000)
        val r = SweepCrash.buildReport(
            phase1, SweepCrash.Outcome.REBOOT, crumbAtS * 1000, v, info, null,
            listOf("650MHz step -7 ok", "mac 01:23:45:67:89:ab"), "9.9.9"
        )
        assertTrue(r.rebooted)
        assertEquals(crumbAtS * 1000, r.atMs)
        assertTrue(r.summary.contains("650 MHz at step -7"))
        assertEquals("WPON (watchdog) · reboot,watchdog", r.reason)
        assertTrue(r.capNote!!.contains("650 MHz") && r.capNote!!.contains("-6"))
        assertTrue(r.report.contains("--- last reboot ---"))
        assertTrue(r.report.contains("reset_reason: WPON (watchdog)"))
        assertTrue(r.report.contains("--- bootloader reboots (newest first) ---"))
        assertTrue(r.report.contains("(none: no last_kmsg"))
        assertTrue(r.report.contains("650MHz step -7 ok"))
        // Report goes through the support-log sanitizer.
        assertFalse(r.report.contains("01:23:45:67:89:ab"))
        assertFalse(r.report.contains("b00700000001"))
    }

    @Test
    fun sameBootReportShowsWhatTheAppSaw() {
        val same = SweepCrash.sameBootText("2", "@@dmesg\nsgpu: reset ok\n@@events\n@@crash\n@@end\n")
        assertTrue(same.contains("te_gguard triggers: 2"))
        assertTrue(same.contains("GPU dmesg:\n  sgpu: reset ok"))
        assertTrue(same.contains("process death (events):\n  (none)"))
        val r = SweepCrash.buildReport(phase1, SweepCrash.Outcome.APP_DIED, crumbAtS * 1000, null, null, same, emptyList(), "9.9.9")
        assertFalse(r.rebooted)
        assertTrue(r.summary.startsWith("The app closed"))
        assertNull(r.reason)
        assertNull(r.capNote)
        assertTrue(r.report.contains("--- GPU and app (same boot) ---"))
        assertFalse(r.report.contains("--- last reboot ---"))
        assertTrue(r.report.contains("(empty)"))
    }

    @Test
    fun scriptsStayReadOnly() {
        listOf(SweepCrash.rebootInfoScript(), SweepCrash.sameBootScript("com.exyvolt.app")).forEach { s ->
            ProbePolicy.assertSafeCommand(s)
            listOf("rmmod", "insmod", "echo 1 >", "reset_summary", "unique_id", "boot_id", "/proc/cmdline")
                .forEach { assertFalse("script contains $it", s.contains(it)) }
            assertFalse(s.contains('§'))
            assertTrue(s.trimStart().startsWith("(") && s.trimEnd().endsWith(")"))
        }
        assertTrue(SweepCrash.rebootInfoScript().contains("@@last_kmsg"))
    }
}
