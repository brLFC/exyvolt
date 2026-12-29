package com.exyvolt.app.core

import androidx.compose.runtime.Immutable
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import kotlin.math.abs

/**
 * Recovery and crash reporting for an Auto-Sweep interrupted by a device reboot or process death.
 *
 * In `sgpu`, hangs that GPU recovery cannot resolve reboot the device immediately: e.g., an IB test
 * failure after reset (Exynos 1580 triggers watchdog directly where 2400/2600 retry) and IFPO/RLC
 * timeouts that reboot without invoking `amdgpu_device_gpu_recover`, so `te_gguard` never runs.
 * Without persistence, the next Sweep would repeat the exact same crashing step.
 *
 * Before every step, the engine writes a [Breadcrumb] and calls `sync`. If it survives into a new
 * boot, the app builds an [Interruption] report (reset reason, bootloader table, filtered last_kmsg,
 * partial Sweep log) and records a per-clock cap ([CrashCaps]) so future Sweeps stop one step higher.
 */
object SweepCrash {

    const val STAGE_BASELINE = "baseline"
    const val STAGE_MEASURE = "measuring"
    const val STAGE_SETTLE = "checking the guard"
    const val STAGE_LOAD = "loading the curve"
    const val STAGE_VALIDATE = "3D validation"

    /** Stage names written up to 0.0.7-beta, in case the app is updated with a breadcrumb pending. */
    private val OLD_STAGES = mapOf(
        "medindo" to STAGE_MEASURE,
        "conferindo a guarda" to STAGE_SETTLE,
        "carregando a curva" to STAGE_LOAD,
        "validação 3D" to STAGE_VALIDATE
    )

    private fun mv(uv: Int, locale: Locale = Locale.US) = "%.2f".format(locale, uv / 1000.0)

    private fun String.oneLine() = replace('\n', ' ').replace('\r', ' ').trim()

    private fun keyValues(lines: Sequence<String>): Map<String, String> = lines.mapNotNull { ln ->
        val i = ln.indexOf('=')
        if (i <= 0) null else ln.substring(0, i).trim() to ln.substring(i + 1).trim()
    }.toMap()

    /**
     * Exact position of the Sweep. Phase 1: [step] is the step under test (0 = stock). Phase 2: [drop]
     * is the step drop applied to the clock's deepest point. [khz] == 0 means no clock locked (full
     * curve being loaded). Boot hash (SHA-256 of boot_id, never raw), PID, and clocks distinguish a
     * device reboot from process death.
     */
    @Immutable
    data class Breadcrumb(
        val phase: Int,
        val khz: Int,
        val mhz: Int,
        val points: String = "",
        val step: Int = 0,
        val drop: Int = 0,
        val margin: Int = 0,
        val uv: Int = 0,
        val stage: String = "",
        val fingerprint: String? = null,
        val bootHash: String? = null,
        val pid: Int? = null,
        val uptimeMs: Long? = null,
        val wallMs: Long? = null,
        /** Legacy breadcrumb format: Phase 1 only, without kHz, margin, or timestamps. */
        val legacy: Boolean = false
    ) {
        fun encode(): String = buildString {
            appendLine("v=1")
            bootHash?.let { appendLine("boot=$it") }
            pid?.let { appendLine("pid=$it") }
            uptimeMs?.let { appendLine("up=$it") }
            wallMs?.let { appendLine("t=$it") }
            fingerprint?.let { appendLine("fp=$it") }
            appendLine("fase=$phase")
            appendLine("khz=$khz")
            appendLine("mhz=$mhz")
            appendLine("pontos=${points.oneLine()}")
            appendLine("passo=$step")
            appendLine("queda=$drop")
            appendLine("margem=$margin")
            appendLine("uv=$uv")
            appendLine("etapa=${stage.oneLine()}")
        }

        companion object {
            fun parse(text: String): Breadcrumb? {
                val t = text.trim()
                if (t.isEmpty()) return null
                if (t.startsWith("idx=")) return parseLegacy(t)
                val kv = keyValues(t.lineSequence())
                val phase = kv["fase"]?.toIntOrNull()?.takeIf { it == 1 || it == 2 } ?: return null
                return Breadcrumb(
                    phase = phase,
                    khz = kv["khz"]?.toIntOrNull() ?: 0,
                    mhz = kv["mhz"]?.toIntOrNull() ?: 0,
                    points = kv["pontos"].orEmpty(),
                    step = kv["passo"]?.toIntOrNull() ?: 0,
                    drop = kv["queda"]?.toIntOrNull() ?: 0,
                    margin = kv["margem"]?.toIntOrNull() ?: 0,
                    uv = kv["uv"]?.toIntOrNull() ?: 0,
                    stage = kv["etapa"].orEmpty().let { OLD_STAGES[it] ?: it },
                    fingerprint = kv["fp"]?.takeIf { it.isNotEmpty() },
                    bootHash = kv["boot"]?.takeIf { it.isNotEmpty() },
                    pid = kv["pid"]?.toIntOrNull(),
                    uptimeMs = kv["up"]?.toLongOrNull(),
                    wallMs = kv["t"]?.toLongOrNull()
                )
            }

            /** Single-line legacy format: "idx=7+8 mhz=650 uv=812500 step=-7". */
            private fun parseLegacy(t: String): Breadcrumb? {
                val kv = keyValues(t.split(Regex("\\s+")).asSequence())
                val mhz = kv["mhz"]?.toIntOrNull()?.takeIf { it > 0 } ?: return null
                val step = kv["step"]?.removePrefix("-")?.toIntOrNull() ?: return null
                return Breadcrumb(
                    phase = 1,
                    khz = mhz * 1000,
                    mhz = mhz,
                    points = kv["idx"].orEmpty(),
                    step = step,
                    uv = kv["uv"]?.toIntOrNull() ?: 0,
                    stage = if (step == 0) STAGE_BASELINE else STAGE_MEASURE,
                    legacy = true
                )
            }
        }
    }

    enum class Outcome {
        /** New boot: device rebooted while Auto-Sweep was running. */
        REBOOT,
        /** Same boot, different process: app died or was killed mid-run. */
        APP_DIED,
        /** Breadcrumb belongs to the Sweep currently running in this process: nothing to recover. */
        OWN
    }

    /**
     * Classifies reboot vs process death using boot_id hash; falls back to boot wall-time computed
     * from breadcrumb clocks, or file mtime ([writtenMs]) for legacy breadcrumbs.
     */
    fun classify(crumb: Breadcrumb?, writtenMs: Long, bootHash: String?, pid: Int, nowUptimeMs: Long, nowWallMs: Long): Outcome {
        val nowBootWall = nowWallMs - nowUptimeMs
        val rebooted = when {
            crumb?.bootHash != null && bootHash != null -> crumb.bootHash != bootHash
            crumb?.uptimeMs != null && crumb.wallMs != null ->
                crumb.uptimeMs > nowUptimeMs || abs((crumb.wallMs - crumb.uptimeMs) - nowBootWall) > 10_000L
            else -> writtenMs < nowBootWall - 5_000L
        }
        return when {
            rebooted -> Outcome.REBOOT
            crumb?.pid != null && crumb.pid == pid -> Outcome.OWN
            else -> Outcome.APP_DIED
        }
    }

    /** Short hash of boot_id to compare boots without storing the raw identifier. */
    fun hashBootId(id: String): String =
        MessageDigest.getInstance("SHA-256").digest("exyvolt-boot:${id.trim()}".toByteArray())
            .take(6).joinToString("") { "%02x".format(it) }

    /** boot_id is world-readable without root; returns null if unavailable. */
    fun readBootHash(path: String = "/proc/sys/kernel/random/boot_id"): String? =
        runCatching { File(path).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }?.let(::hashBootId)

    /**
     * Phase 1 max step cap implied by a reboot at this breadcrumb; null if no cap applies.
     * Phase 1: hang blocks measurement, so the breadcrumb's step is blamed and capped one step above.
     * Phase 2: crashing drop minus 1, plus the safety margin Phase 1 subtracts from the passing step.
     */
    fun capFor(b: Breadcrumb): Int? = when {
        b.khz <= 0 -> null
        b.phase == 1 -> if (b.step > 0) b.step - 1 else null
        b.phase == 2 -> if (b.drop > 0) b.drop - 1 + b.margin else null
        else -> null
    }

    /** Per-clock (kHz) Phase 1 step caps recorded from prior reboots, bound to stock fvmap fingerprint. */
    @Immutable
    data class CrashCaps(val fingerprint: String? = null, val caps: Map<Int, Int> = emptyMap()) {
        fun encode(): String = buildString {
            appendLine("fp=${fingerprint.orEmpty()}")
            caps.toSortedMap().forEach { (k, v) -> appendLine("$k=$v") }
        }

        /** Merges a reboot cap (keeps the stricter limit); clears caps if stock fingerprint changed. */
        fun with(khz: Int, cap: Int, fp: String?): CrashCaps {
            if (fp != null && fingerprint != null && fp != fingerprint) return CrashCaps(fp, mapOf(khz to cap))
            val merged = caps.toMutableMap()
            merged[khz] = minOf(merged[khz] ?: cap, cap)
            return CrashCaps(fingerprint ?: fp, merged)
        }

        /** Caps applicable to table [fp]; null if recorded for a different table. */
        fun forTable(fp: String?): CrashCaps? = when {
            caps.isEmpty() -> this
            fingerprint == null || fp == null -> CrashCaps(fingerprint ?: fp, caps)
            fingerprint == fp -> this
            else -> null
        }

        /** Legacy breadcrumbs recorded MHz only, so fall back to MHz * 1000. */
        fun capFor(khz: Int, mhz: Int): Int? = caps[khz] ?: caps[mhz * 1000]

        companion object {
            fun parse(text: String): CrashCaps {
                var fp: String? = null
                val caps = mutableMapOf<Int, Int>()
                keyValues(text.lineSequence()).forEach { (k, v) ->
                    if (k == "fp") {
                        fp = v.ifEmpty { null }
                    } else {
                        val khz = k.toIntOrNull()
                        val cap = v.toIntOrNull()
                        if (khz != null && khz > 0 && cap != null && cap >= 0) caps[khz] = cap
                    }
                }
                return CrashCaps(fp, caps)
            }
        }
    }

    // --- Reset reason ---

    private val NORMAL_CODES = setOf("RPON", "NPON")

    /**
     * Reset reason code passed by the bootloader (`/proc/reset_reason`). Confirmed meanings come from
     * Samsung sec_debug; probable ones are labeled accordingly, and unknown codes stay raw.
     */
    fun describeReset(code: String?): String? = when (code?.trim()?.uppercase(Locale.US)) {
        "KPON" -> "kernel panic"
        "WPON" -> "watchdog"
        "DPON" -> "probable debug panic (hang caught by the watchdog)"
        "RPON" -> "system reboot"
        "NPON" -> "normal power-on"
        "MPON" -> "probable forced reboot with the buttons"
        "TPON" -> "probable thermal shutdown"
        "SPON" -> "probable voltage drop (SMPL)"
        else -> null
    }

    /** Localizable counterpart of [describeReset] for UI display. */
    fun describeResetUi(code: String?): CoreText? = when (code?.trim()?.uppercase(Locale.US)) {
        "KPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_KPON)
        "WPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_WPON)
        "DPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_DPON)
        "RPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_RPON)
        "NPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_NPON)
        "MPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_MPON)
        "TPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_TPON)
        "SPON" -> CoreText.Res(CoreTextKey.CRASH_RESET_SPON)
        else -> null
    }

    private val EXTRA_KEY = Regex("""\b(RCNT|PC|LR|BUG|BUS|PANIC|SMU|WDGC):""")

    /** Parses `/proc/extra`: "RCNT: n / PC: ... LR: ... [BUG: ...] [PANIC: ...] [WDGC: watchdog caller]". */
    fun parseExtra(raw: String?): Map<String, String> {
        val text = raw?.replace('\n', ' ')?.trim().orEmpty()
        val keys = EXTRA_KEY.findAll(text).toList()
        val out = linkedMapOf<String, String>()
        keys.forEachIndexed { i, m ->
            val end = if (i + 1 < keys.size) keys[i + 1].range.first else text.length
            val v = text.substring(m.range.last + 1, end).trim().trimEnd('/').trim()
            if (v.isNotEmpty() && v != "-") out.putIfAbsent(m.groupValues[1], v)
        }
        return out
    }

    data class BootHistoryEntry(val reason: String, val epochS: Long)

    /** Single row of `/proc/boot_reset` (bootloader reset table, newest first). */
    data class BootResetEntry(val idx: Int?, val epochS: Long?, val rr: String?, val line: String) {
        /** "WP" -> "WPON", matching `/proc/reset_reason`. */
        val code: String? get() = rr?.firstOrNull()?.let { "${it.uppercaseChar()}PON" }
    }

    private val RTC_FORMAT: DateTimeFormatter = DateTimeFormatter.ofPattern("yyMMdd HH:mm:ss", Locale.US)
    private val RTC_RE = Regex("""(\d{6})\s+(\d{2}:\d{2}:\d{2})""")
    private val IDX_RE = Regex("""^\[\s*(\d+)\]""")

    /** Table RTC timestamps are UTC (verified against device boot time). */
    fun parseRtc(text: String): Long? = RTC_RE.find(text)?.let { m ->
        runCatching { LocalDateTime.parse("${m.groupValues[1]} ${m.groupValues[2]}", RTC_FORMAT).toEpochSecond(ZoneOffset.UTC) }.getOrNull()
    }

    /** Parsed output of [rebootInfoScript] describing the last reboot. */
    @Immutable
    data class RebootInfo(
        val resetReason: String? = null,
        val resetCount: String? = null,
        val storeLastKmsg: String? = null,
        val pwrsrc: String? = null,
        val extraRaw: String? = null,
        val extra: Map<String, String> = emptyMap(),
        val props: Map<String, String> = emptyMap(),
        val history: List<BootHistoryEntry> = emptyList(),
        val autoComment: String? = null,
        val bootResetHeader: String? = null,
        val bootResets: List<BootResetEntry> = emptyList(),
        val kmsg: List<String> = emptyList()
    ) {
        val bootReason: String?
            get() = props["sys.boot.reason"]?.takeIf { it.isNotBlank() } ?: props["ro.boot.bootreason"]?.takeIf { it.isNotBlank() }

        companion object {
            fun parse(raw: String): RebootInfo {
                val s = sections(raw)
                fun one(name: String) = s[name]?.trim()?.oneLine()?.takeIf { it.isNotEmpty() }
                val history = s["history"].orEmpty().lines().mapNotNull { ln ->
                    val parts = ln.trim().split(',')
                    val epoch = parts.lastOrNull()?.trim()?.toLongOrNull()
                    if (parts.size < 2 || epoch == null) null else BootHistoryEntry(parts.dropLast(1).joinToString(","), epoch)
                }
                val table = s["boot_reset"].orEmpty().lines().filter { it.isNotBlank() }
                val header = table.firstOrNull { it.contains("IDX") }
                val rrCol = header?.split(" / ")?.indexOfFirst { it.trim().startsWith("RR") }?.takeIf { it >= 0 } ?: 1
                val resets = table.filter { it != header && IDX_RE.containsMatchIn(it) }.map { ln ->
                    val cols = ln.split(" / ")
                    BootResetEntry(
                        idx = IDX_RE.find(ln)?.groupValues?.get(1)?.toIntOrNull(),
                        epochS = parseRtc(cols.first()),
                        rr = cols.getOrNull(rrCol)?.trim()?.takeWhile { it.isLetter() }?.takeIf { it.isNotEmpty() },
                        line = ln.trimEnd()
                    )
                }
                val extraRaw = one("extra")
                return RebootInfo(
                    resetReason = one("reset_reason"),
                    resetCount = one("reset_rwc"),
                    storeLastKmsg = one("store_lastkmsg"),
                    pwrsrc = one("pwrsrc"),
                    extraRaw = extraRaw,
                    extra = parseExtra(extraRaw),
                    props = keyValues(s["props"].orEmpty().lineSequence()),
                    history = history,
                    autoComment = s["auto_comment"]?.trim()?.takeIf { it.isNotEmpty() },
                    bootResetHeader = header?.trimEnd(),
                    bootResets = resets,
                    kmsg = s["last_kmsg"].orEmpty().lines().filter { it.isNotBlank() }
                )
            }
        }
    }

    private val SECTION_RE = Regex("^@@([a-z_]+)$")

    /** Splits script output into "@@name" sections. */
    fun sections(raw: String): Map<String, String> {
        val out = linkedMapOf<String, StringBuilder>()
        var cur: StringBuilder? = null
        raw.lineSequence().forEach { ln ->
            val m = SECTION_RE.find(ln.trim())
            if (m != null) {
                cur = if (m.groupValues[1] == "end") null else StringBuilder().also { out[m.groupValues[1]] = it }
            } else {
                cur?.appendLine(ln)
            }
        }
        return out.mapValues { it.value.toString() }
    }

    private val GPU_RE = Regex("(?i)sgpu|amdgpu|ifpo|gpupwrack|gpu_ready|\\brlc|te_gguard|gpu reset|ib test|hw defect")

    /** Indicators that the last reboot originated in the GPU (watchdog caller, panic, tail of last_kmsg). */
    fun gpuSignals(info: RebootInfo): List<String> {
        val out = mutableListOf<String>()
        for (k in listOf("WDGC", "PANIC", "BUG", "PC", "LR", "SMU")) {
            info.extra[k]?.takeIf { GPU_RE.containsMatchIn(it) }?.let { out += "$k: ${it.take(160)}" }
        }
        info.autoComment?.lineSequence()?.firstOrNull { GPU_RE.containsMatchIn(it) }?.let { out += "auto_comment: ${it.trim().take(160)}" }
        info.kmsg.takeLast(20).lastOrNull { GPU_RE.containsMatchIn(it) }?.let { out += "last_kmsg: ${it.trim().take(160)}" }
        return out.take(4)
    }

    /** Summary of the reboot that interrupted Auto-Sweep. */
    data class Verdict(
        /** Reboots since the breadcrumb (null if no timestamped history is available). */
        val bootsSince: Int?,
        val code: String?,
        val androidReason: String?,
        val userRequested: Boolean,
        val cap: Int?,
        val gpuSignals: List<String>,
        /** True when the latest reboot is the one that interrupted Sweep (reset_reason/extra/last_kmsg match it). */
        val latestIsInterrupting: Boolean
    )

    /**
     * Identifies the reboot that stopped Sweep: the first boot after the breadcrumb from Android boot
     * history or bootloader reset table. Skips recording a cap only for user-requested reboots.
     */
    fun judge(crumb: Breadcrumb?, info: RebootInfo, writtenMs: Long): Verdict {
        val sinceS = writtenMs / 1000 - 1
        val hist = info.history.filter { it.epochS >= sinceS }.sortedBy { it.epochS }
        val resets = info.bootResets.filter { (it.epochS ?: Long.MIN_VALUE) >= sinceS }.sortedBy { it.epochS }
        val bootsSince = when {
            hist.isNotEmpty() -> hist.size
            resets.isNotEmpty() -> resets.size
            else -> null
        }
        val latest = bootsSince == null || bootsSince == 1
        val code = resets.firstOrNull()?.code ?: if (latest) info.resetReason?.uppercase(Locale.US) else null
        val androidReason = hist.firstOrNull()?.reason ?: if (latest) info.bootReason else null
        val saysUser = androidReason?.contains("userrequested", ignoreCase = true) == true
        val userRequested = saysUser && (code == null || code in NORMAL_CODES)
        val cap = if (userRequested || crumb == null) null else capFor(crumb)
        return Verdict(bootsSince, code, androidReason, userRequested, cap, if (latest) gpuSignals(info) else emptyList(), latest)
    }

    // --- Report ---

    /** Interruption report: card summary plus full sanitized text for copy/support log. */
    @Immutable
    data class Interruption(
        val rebooted: Boolean,
        val summary: String,
        val reason: String?,
        val capNote: String?,
        val report: String,
        /** Device wall-clock timestamp (ms) when the breadcrumb was written. */
        val atMs: Long? = null,
        /** Localizable counterparts for UI rendering (persisted alongside legacy lines). */
        val summaryUi: CoreText = CoreText.Raw(summary),
        val reasonUi: CoreText? = reason?.let { CoreText.Raw(it) },
        val capNoteUi: CoreText? = capNote?.let { CoreText.Raw(it) }
    ) {
        fun encode(): String = buildString {
            appendLine("rebooted=${if (rebooted) 1 else 0}")
            atMs?.let { appendLine("t=$it") }
            appendLine("summary=${summary.oneLine()}")
            reason?.let { appendLine("reason=${it.oneLine()}") }
            capNote?.let { appendLine("cap=${it.oneLine()}") }
            appendLine("summary_ui=${CoreText.encode(summaryUi)}")
            reasonUi?.let { appendLine("reason_ui=${CoreText.encode(it)}") }
            capNoteUi?.let { appendLine("cap_ui=${CoreText.encode(it)}") }
            appendLine(SEPARATOR)
            append(report)
        }

        companion object {
            private const val SEPARATOR = "-----"

            fun decode(text: String): Interruption? {
                val i = text.indexOf("\n$SEPARATOR\n")
                if (i < 0) return null
                val kv = keyValues(text.substring(0, i).lineSequence())
                val summary = kv["summary"]?.takeIf { it.isNotEmpty() } ?: return null
                val reason = kv["reason"]?.takeIf { it.isNotEmpty() }
                val capNote = kv["cap"]?.takeIf { it.isNotEmpty() }
                return Interruption(
                    rebooted = kv["rebooted"] == "1",
                    summary = summary,
                    reason = reason,
                    capNote = capNote,
                    report = text.substring(i + SEPARATOR.length + 2),
                    atMs = kv["t"]?.toLongOrNull()?.takeIf { it > 0 },
                    summaryUi = kv["summary_ui"]?.let(CoreText::decode) ?: CoreText.Raw(summary),
                    reasonUi = kv["reason_ui"]?.let(CoreText::decode) ?: reason?.let { CoreText.Raw(it) },
                    capNoteUi = kv["cap_ui"]?.let(CoreText::decode) ?: capNote?.let { CoreText.Raw(it) }
                )
            }
        }
    }

    private fun uvPart(b: Breadcrumb, locale: Locale = Locale.US) = if (b.uv > 0) " (${mv(b.uv, locale)} mV)" else ""

    private fun atPhrase(b: Breadcrumb): String = when {
        b.phase == 2 && b.khz <= 0 -> "Phase 2, while loading the full curve"
        b.phase == 2 && b.drop > 0 -> "Phase 2, 3D validation at ${b.mhz} MHz with -${b.drop} steps${uvPart(b)}"
        b.phase == 2 -> "Phase 2, 3D validation at ${b.mhz} MHz at stock voltage"
        b.step <= 0 -> "Phase 1, ${b.mhz} MHz with the GPU at stock voltage"
        b.stage == STAGE_SETTLE -> "Phase 1, ${b.mhz} MHz, checking the guard after step -${b.step}"
        else -> "Phase 1, ${b.mhz} MHz at step -${b.step}${uvPart(b)}"
    }

    private fun atPhraseUi(b: Breadcrumb): CoreText = when {
        b.phase == 2 && b.khz <= 0 -> CoreText.Res(CoreTextKey.CRASH_AT_P2_LOAD)
        b.phase == 2 && b.drop > 0 -> CoreText.Res(CoreTextKey.CRASH_AT_P2_DROP, b.mhz, b.drop, uvPart(b, Locale.getDefault()))
        b.phase == 2 -> CoreText.Res(CoreTextKey.CRASH_AT_P2_STOCK, b.mhz)
        b.step <= 0 -> CoreText.Res(CoreTextKey.CRASH_AT_P1_STOCK, b.mhz)
        b.stage == STAGE_SETTLE -> CoreText.Res(CoreTextKey.CRASH_AT_P1_SETTLE, b.mhz, b.step)
        else -> CoreText.Res(CoreTextKey.CRASH_AT_P1_STEP, b.mhz, b.step, uvPart(b, Locale.getDefault()))
    }

    /** Single-line summary of the breadcrumb (excludes boot hash and PID). */
    fun where(b: Breadcrumb): String = buildList {
        add("Phase ${b.phase}")
        if (b.mhz > 0) add("${b.mhz} MHz")
        if (b.points.isNotEmpty()) add("points ${b.points}")
        if (b.phase == 1) add(if (b.step > 0) "step -${b.step}" else "stock") else if (b.drop > 0) add("-${b.drop} steps")
        if (b.uv > 0) add("${mv(b.uv)} mV")
        if (b.stage.isNotEmpty()) add(b.stage)
        if (b.margin > 0) add("margin ${b.margin}")
    }.joinToString(" · ")

    fun summaryOf(crumb: Breadcrumb?, outcome: Outcome, userRequested: Boolean): String {
        val at = crumb?.let(::atPhrase) ?: "unknown point"
        return when {
            outcome == Outcome.APP_DIED -> "The app closed during Auto-Sweep ($at). The GPU returned to stock."
            userRequested -> "Auto-Sweep stopped on a reboot requested by the user ($at)."
            else -> "The device rebooted during Auto-Sweep ($at)."
        }
    }

    fun summaryUiOf(crumb: Breadcrumb?, outcome: Outcome, userRequested: Boolean): CoreText {
        val at = crumb?.let(::atPhraseUi) ?: CoreText.Res(CoreTextKey.CRASH_AT_UNKNOWN)
        return CoreText.Res(
            when {
                outcome == Outcome.APP_DIED -> CoreTextKey.CRASH_SUM_APP_DIED
                userRequested -> CoreTextKey.CRASH_SUM_USER_REBOOT
                else -> CoreTextKey.CRASH_SUM_REBOOTED
            },
            at
        )
    }

    fun capNote(crumb: Breadcrumb?, verdict: Verdict): String = when {
        verdict.userRequested -> "No cap: the user requested the reboot."
        crumb == null -> "No cap: the Sweep breadcrumb was unreadable."
        verdict.cap != null -> "Cap saved: at ${crumb.mhz} MHz, the next Auto-Sweeps stop at -${verdict.cap}."
        crumb.phase == 2 && crumb.khz <= 0 -> "No cap: the reboot came while loading the curve, with no clock under test."
        else -> "No cap: the reboot came with the GPU at stock voltage, outside the undervolt."
    }

    fun capNoteUi(crumb: Breadcrumb?, verdict: Verdict): CoreText = when {
        verdict.userRequested -> CoreText.Res(CoreTextKey.CRASH_CAP_USER)
        crumb == null -> CoreText.Res(CoreTextKey.CRASH_CAP_UNREADABLE)
        verdict.cap != null -> CoreText.Res(CoreTextKey.CRASH_CAP_SAVED, crumb.mhz, verdict.cap)
        crumb.phase == 2 && crumb.khz <= 0 -> CoreText.Res(CoreTextKey.CRASH_CAP_P2_LOAD)
        else -> CoreText.Res(CoreTextKey.CRASH_CAP_STOCK)
    }

    fun reasonLine(v: Verdict): String? = buildList {
        v.code?.let { c -> add(describeReset(c)?.let { "$c ($it)" } ?: c) }
        v.androidReason?.takeIf { it.isNotBlank() }?.let { add(it) }
        if (v.gpuSignals.isNotEmpty()) add("GPU signals in the kernel")
    }.joinToString(" · ").ifEmpty { null }

    fun reasonLineUi(v: Verdict): CoreText? {
        val parts = buildList<CoreText> {
            v.code?.let { c ->
                val desc = describeResetUi(c)
                add(if (desc != null) CoreText.Res(CoreTextKey.CRASH_RESET_CODE_DESC, c, desc) else CoreText.Raw(c))
            }
            v.androidReason?.takeIf { it.isNotBlank() }?.let { add(CoreText.Raw(it)) }
            if (v.gpuSignals.isNotEmpty()) add(CoreText.Res(CoreTextKey.CRASH_GPU_SIGNALS))
        }
        return when (parts.size) {
            0 -> null
            1 -> parts.first()
            else -> CoreText.Joined(parts, " · ")
        }
    }

    private fun fmtLocal(ms: Long): String = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ms))

    /**
     * Builds the interruption report. [info] and [verdict] exist only on reboot; [sameBoot] (GPU and
     * app death details) exists only within the same boot. Sanitized via [SupportLog.sanitize].
     */
    fun buildReport(
        crumb: Breadcrumb?,
        outcome: Outcome,
        writtenMs: Long,
        verdict: Verdict?,
        info: RebootInfo?,
        sameBoot: String?,
        partialLog: List<String>,
        appVersion: String
    ): Interruption {
        val userRequested = verdict?.userRequested == true
        val summary = summaryOf(crumb, outcome, userRequested)
        val reason = verdict?.let(::reasonLine)
        val capNote = verdict?.let { capNote(crumb, it) }
        val text = buildString {
            appendLine("ExyVolt $appVersion · Auto-Sweep interrupted")
            appendLine(summary)
            appendLine("breadcrumb written: ${fmtLocal(writtenMs)}")
            crumb?.let { appendLine("where: ${where(it)}") }
            if (crumb?.legacy == true) appendLine("(breadcrumb from an older app version: no kHz or margin; the time is the file's)")
            if (verdict != null) {
                appendLine("reboots since the breadcrumb: ${verdict.bootsSince ?: "?"}")
                reason?.let { appendLine("reason: $it") }
                verdict.gpuSignals.forEach { appendLine("GPU signal: $it") }
                capNote?.let { appendLine(it) }
            }
            if (info != null) {
                appendLine()
                appendLine("--- last reboot ---")
                if (verdict?.latestIsInterrupting == false) {
                    appendLine("(the device rebooted again later: this data is from the last reboot, not the one that stopped the Sweep)")
                }
                info.resetReason?.let { appendLine("reset_reason: $it${describeReset(it)?.let { d -> " ($d)" }.orEmpty()}") }
                info.resetCount?.let { appendLine("reset_rwc: $it") }
                info.storeLastKmsg?.let { appendLine("store_lastkmsg: $it") }
                info.extraRaw?.let { appendLine("extra: $it") }
                info.pwrsrc?.let { appendLine("pwrsrc: $it") }
                info.props.forEach { (k, v) -> if (v.isNotBlank()) appendLine("$k=$v") }
                if (info.history.isNotEmpty()) {
                    appendLine("Android history: " + info.history.take(6).joinToString(" · ") { "${it.reason} ${fmtLocal(it.epochS * 1000)}" })
                }
                info.autoComment?.let { appendLine("auto_comment: ${it.oneLine().take(600)}") }
                if (info.bootResets.isNotEmpty()) {
                    appendLine()
                    appendLine("--- bootloader reboots (newest first) ---")
                    info.bootResetHeader?.let { appendLine(it) }
                    info.bootResets.forEach { appendLine(it.line) }
                }
                appendLine()
                appendLine("--- kernel at the end of the previous boot (filtered last_kmsg) ---")
                if (info.kmsg.isEmpty()) {
                    appendLine("(none: no last_kmsg, or no GPU, watchdog or panic lines)")
                } else {
                    info.kmsg.forEach { appendLine(it) }
                }
            }
            sameBoot?.let {
                appendLine()
                appendLine("--- GPU and app (same boot) ---")
                appendLine(it.trim())
            }
            appendLine()
            appendLine("--- Auto-Sweep log up to the interruption (last ${partialLog.size} lines) ---")
            if (partialLog.isEmpty()) appendLine("(empty)") else partialLog.forEach { appendLine(it) }
        }
        return Interruption(
            rebooted = outcome == Outcome.REBOOT,
            summary = summary,
            reason = reason,
            capNote = capNote,
            report = SupportLog.sanitize(text.trimEnd()),
            atMs = writtenMs.takeIf { it > 0 },
            summaryUi = summaryUiOf(crumb, outcome, userRequested),
            reasonUi = verdict?.let(::reasonLineUi),
            capNoteUi = verdict?.let { capNoteUi(crumb, it) }
        )
    }

    /** Same-boot diagnostics: te_gguard triggers, GPU dmesg lines, and app process death/crash logs. */
    fun sameBootText(fired: String?, raw: String): String {
        val s = sections(raw)
        fun block(title: String, body: String?) = buildString {
            appendLine("$title:")
            val lines = body.orEmpty().lines().filter { it.isNotBlank() }
            if (lines.isEmpty()) appendLine("  (none)") else lines.forEach { appendLine("  $it") }
        }
        return buildString {
            appendLine("te_gguard triggers: ${fired?.takeIf { it.isNotBlank() } ?: "-"}")
            append(block("GPU dmesg", s["dmesg"]))
            append(block("process death (events)", s["events"]))
            append(block("app crash (logcat)", s["crash"]))
        }.trimEnd()
    }

    // --- Scripts (root, read-only) ---

    /**
     * Collects last-reboot info in one su call: reset reason (reset_reason, extra, pwrsrc), Android
     * boot reason & timestamped history, bootloader reset table (header + 8 rows, omitting version
     * and I2C columns), and filtered last_kmsg lines for GPU/watchdog/panic. Also used by SupportLog.
     *
     * last_kmsg holds the previous boot tail (~2 MB) followed by the first seconds of the current boot.
     * awk splits where kernel timestamps reset to zero and keeps the prior segment; a trailing segment
     * under 30 s is the current boot and is skipped. Using awk takes ~0.5 s vs ~4 s for toybox grep -i.
     */
    fun rebootInfoScript(): String = """
        (
        p=/proc
        for n in reset_reason reset_rwc store_lastkmsg pwrsrc extra; do
          echo "@@§n"
          [ -r §p/§n ] && head -c 2000 §p/§n 2>/dev/null | tr -d '\000'
          echo
        done
        echo "@@props"
        for k in sys.boot.reason ro.boot.bootreason sys.boot.reason.last; do echo "§k=§(getprop §k)"; done
        echo "@@history"
        getprop persist.sys.boot.reason.history 2>/dev/null | head -n 12
        echo "@@auto_comment"
        [ -r §p/auto_comment ] && head -c 1500 §p/auto_comment 2>/dev/null | tr -d '\000'
        echo
        echo "@@boot_reset"
        [ -r §p/boot_reset ] && awk -F' / ' '
          /^\[ *IDX\]/ { h = 1; for (i = 1; i <= NF; i++) if (§i ~ /VERSION|QB_ID|I2C/) s[i] = 1 }
          h { o = ""; for (i = 1; i <= NF; i++) if (!(i in s)) o = o (o == "" ? "" : " / ") §i; gsub(/  +/, " ", o); print substr(o, 1, 220); if (++n > 8) exit }
        ' §p/boot_reset 2>/dev/null
        echo "@@last_kmsg"
        [ -r §p/last_kmsg ] && tr -d '\000' < §p/last_kmsg 2>/dev/null | awk \
          -v k='sgpu|amdgpu|gpu reset|gpu_recover|ib test|ifpo|gpupwrack|gpu_ready|rlc|safe_?mode|hw defect|te_gguard|te_curve|watchdog|wdt|panic|oops|unable to handle|itmon|serror|kernel bug|call trace|hardlockup|timeout' \
          -v x='audit|avc:|serial|cmdline|command line|androidboot' '
          BEGIN { seg = 0; n = 0; seen = 0 }
          { l = tolower(§0) }
          /^\[([0-9]+:)? *[0-9]+\.[0-9]+\]/ { t = §0; sub(/^\[([0-9]+:)? */, "", t); sub(/\].*/, "", t); ts = t + 0; if (ts < prev - 1) { seg++; n = 0 } prev = ts; hi[seg] = ts; seen = 1 }
          l ~ k && l !~ x { line[seg, n % 60] = substr(§0, 1, 240); cnt[seg] = ++n }
          END { s = seg; if (seen && hi[s] < 30) s--; if (s < 0) exit; c = cnt[s]; for (i = (c > 60) ? c - 60 : 0; i < c; i++) print line[s, i % 60] }
        '
        echo "@@end"
        )
    """.trimIndent().replace('§', '$')

    /** Same-boot diagnostics script: GPU dmesg, events process-death log, and app crash logcat. */
    fun sameBootScript(pkg: String): String = """
        (
        echo "@@dmesg"
        dmesg 2>/dev/null | grep -i -E 'sgpu|amdgpu|te_gguard|te_curve|ifpo|gpu reset|ib test|hw defect' | grep -v -i -E 'audit|avc:' | tail -n 40 | cut -c1-240
        echo "@@events"
        logcat -b events -d 2>/dev/null | grep -E 'am_(kill|proc_died|anr|crash|wtf).*$pkg' | tail -n 10 | cut -c1-240
        echo "@@crash"
        logcat -b crash -d 2>/dev/null | grep -A 25 'Process: $pkg' | tail -n 60 | cut -c1-240
        echo "@@end"
        )
    """.trimIndent()
}
