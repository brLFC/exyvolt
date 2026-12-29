package com.exyvolt.app.ui

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.exyvolt.app.BuildConfig
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.ClockRequests
import com.exyvolt.app.core.CoreText
import com.exyvolt.app.core.CoreTextKey
import com.exyvolt.app.core.CurvaOrigin
import com.exyvolt.app.core.CurvaSource
import com.exyvolt.app.core.DnaMath
import com.exyvolt.app.core.KmiMath
import com.exyvolt.app.core.LocalizedThrowable
import com.exyvolt.app.core.NO_ROOT_STATUS
import com.exyvolt.app.core.SiliconDnaEngine
import com.exyvolt.app.core.SiliconDnaReport
import com.exyvolt.app.core.SiliconMath
import com.exyvolt.app.core.SiliconReport
import com.exyvolt.app.core.StockSource

/** Localized UI helpers mapping pure-Kotlin core enums and domain keys to Android string resources. */

@StringRes
internal fun CurvaOrigin.labelRes(): Int = when (this) {
    CurvaOrigin.AUTO_SWEEP -> R.string.origin_auto_sweep
    CurvaOrigin.MANUAL -> R.string.origin_manual
    CurvaOrigin.LEGACY -> R.string.origin_legacy
    CurvaOrigin.CUSTOM -> R.string.origin_custom
    CurvaOrigin.MISSING -> R.string.origin_missing
}

@Composable
internal fun CurvaOrigin.uiLabel(): String = stringResource(labelRes())

@Composable
internal fun CurvaSource.uiLabel(): String = origin.uiLabel()

@StringRes
internal fun StockSource.labelRes(): Int = when (this) {
    StockSource.FVMAP -> R.string.stock_fvmap
    StockSource.CORRECTED -> R.string.stock_corrected
    StockSource.SNAPSHOT -> R.string.stock_snapshot
    StockSource.BOOT -> R.string.stock_boot
    StockSource.FUSES -> R.string.stock_fuses
    StockSource.UNVERIFIED -> R.string.stock_unverified
}

@Composable
internal fun StockSource.uiLabel(): String = stringResource(labelRes())

@Composable
internal fun DnaMath.Source.uiLabel(): String = stringResource(
    when (this) {
        DnaMath.Source.COULOMB -> R.string.dna_src_coulomb
        DnaMath.Source.SAMPLED -> R.string.dna_src_sampled
    }
)

@Composable
internal fun dnaHeadlineUi(r: SiliconDnaReport): String = when (r.verdict) {
    DnaMath.Verdict.INCONCLUSIVE -> stringResource(R.string.dna_headline_inconclusive)
    DnaMath.Verdict.UNSTABLE -> stringResource(R.string.dna_headline_unstable)
    else -> "${"%+.0f".format(-r.savingMw)} ± ${"%.0f".format(r.savingCiMw)} mW"
}

@Composable
internal fun DnaMath.Verdict.uiText(): String = stringResource(
    when (this) {
        DnaMath.Verdict.SAVES -> R.string.dna_verdict_saves
        DnaMath.Verdict.NO_DIFFERENCE -> R.string.dna_verdict_no_diff
        DnaMath.Verdict.COSTS_MORE -> R.string.dna_verdict_costs_more
        DnaMath.Verdict.INCONCLUSIVE -> R.string.dna_verdict_inconclusive
        DnaMath.Verdict.UNSTABLE -> R.string.dna_verdict_unstable
    }
)

@Composable
internal fun KmiMath.CrcSource.uiLabel(): String = stringResource(
    when (this) {
        KmiMath.CrcSource.DEVICE -> R.string.crc_src_device
        KmiMath.CrcSource.KMI_FROZEN -> R.string.crc_src_kmi_frozen
        KmiMath.CrcSource.KERNEL_CHECKED -> R.string.crc_src_kernel_checked
        KmiMath.CrcSource.NO_CRC -> R.string.crc_src_no_crc
        KmiMath.CrcSource.NOT_EXPORTED -> R.string.crc_src_not_exported
    }
)

@Composable
internal fun ClockRequests.CapSource.uiLabel(): String = stringResource(
    when (this) {
        ClockRequests.CapSource.THERMAL -> R.string.cap_src_thermal
        ClockRequests.CapSource.SYSTEM -> R.string.cap_src_system
    }
)

@Composable
internal fun batteryStatusUi(raw: String?): String = when (raw?.trim()) {
    null, "", "-" -> "-"
    "Charging" -> stringResource(R.string.bat_status_charging)
    "Discharging" -> stringResource(R.string.bat_status_discharging)
    "Full" -> stringResource(R.string.bat_status_full)
    "Not charging" -> stringResource(R.string.bat_status_not_charging)
    "Unknown" -> stringResource(R.string.bat_status_unknown)
    NO_ROOT_STATUS -> stringResource(R.string.no_root_plain)
    else -> raw.trim()
}

@Composable
internal fun batteryHealthUi(raw: String?): String = when (raw?.trim()) {
    null, "" -> "-"
    "Good" -> stringResource(R.string.bat_health_good)
    "Overheat" -> stringResource(R.string.bat_health_overheat)
    "Cold" -> stringResource(R.string.bat_health_cold)
    "Over voltage" -> stringResource(R.string.bat_health_over_voltage)
    "Dead" -> stringResource(R.string.bat_health_dead)
    "Unspecified failure" -> stringResource(R.string.bat_health_failure)
    else -> raw.trim().lowercase()
}

@Composable
internal fun thermalZoneUi(zone: String): String =
    ChipProfiles.current.clusters.firstOrNull { it.thermalZone == zone }?.shortLabel ?: when (zone) {
        "G3D" -> "GPU"
        "battery" -> stringResource(R.string.tz_battery)
        "ac" -> stringResource(R.string.tz_charger)
        else -> zone
    }

@StringRes
internal fun siliconDomainLabelRes(key: String, soc: String = ChipProfiles.current.soc): Int? = when (key) {
    "DSU" -> R.string.dom_dsu
    "MIF" -> R.string.dom_mif
    "INT" -> R.string.dom_int
    "CPUCL3" -> R.string.dom_prime_cl3
    "CPUCL2" -> if (soc == "s5e9965") R.string.dom_mid_high_cl2 else R.string.dom_prime_cl2
    "CPUCL1H" -> R.string.dom_mid_high_cl1h
    "CPUCL1L" -> R.string.dom_mid_low_cl1l
    "CPUCL1" -> when (soc) {
        "s5e9965" -> R.string.dom_mid_low_cl1
        "s5e8845" -> R.string.dom_big_cl1
        else -> R.string.dom_mid_cl1
    }
    "CPUCL0" -> R.string.dom_little_cl0
    else -> null
}

/** Localized label for a Silicon report domain (falls back to the core label for unknown domains). */
@Composable
internal fun siliconDomainUi(key: String, fallback: String): String =
    siliconDomainLabelRes(key)?.let { stringResource(it) } ?: fallback

/** Localizes cluster tier names embedded in a clock-domain header label. */
@Composable
internal fun clockDomainLabelUi(label: String): String = label
    .replace("Mid Low", stringResource(R.string.cluster_mid_low))
    .replace("Mid High", stringResource(R.string.cluster_mid_high))

@StringRes
internal fun siliconOtherGroupLabelRes(label: String): Int? = when (label) {
    "Video" -> R.string.silicon_other_video
    "Audio/VPS" -> R.string.silicon_other_audio_vps
    "Audio" -> R.string.silicon_other_audio
    "Camera" -> R.string.silicon_other_camera
    "Display" -> R.string.silicon_other_display
    else -> null
}

/** Localizes peripheral block names emitted by `SiliconMath.otherGroups`. */
@Composable
internal fun siliconOtherGroupUi(label: String): String =
    siliconOtherGroupLabelRes(label)?.let { stringResource(it) } ?: label

/** Builds localized labels for the exported Silicon DNA PNG card using the active app locale. */
internal fun Context.buildDnaCardLabels(report: SiliconDnaReport): SiliconDnaEngine.CardLabels {
    val headline = when (report.verdict) {
        DnaMath.Verdict.INCONCLUSIVE -> getString(R.string.dna_headline_inconclusive)
        DnaMath.Verdict.UNSTABLE -> getString(R.string.dna_headline_unstable)
        else -> "${"%+.0f".format(-report.savingMw)} ± ${"%.0f".format(report.savingCiMw)} mW"
    }
    val verdict = getString(
        when (report.verdict) {
            DnaMath.Verdict.SAVES -> R.string.dna_verdict_saves
            DnaMath.Verdict.NO_DIFFERENCE -> R.string.dna_verdict_no_diff
            DnaMath.Verdict.COSTS_MORE -> R.string.dna_verdict_costs_more
            DnaMath.Verdict.INCONCLUSIVE -> R.string.dna_verdict_inconclusive
            DnaMath.Verdict.UNSTABLE -> R.string.dna_verdict_unstable
        }
    )
    val srcLabel = getString(
        when (report.source) {
            DnaMath.Source.COULOMB -> R.string.dna_src_coulomb
            DnaMath.Source.SAMPLED -> R.string.dna_src_sampled
        }
    )
    return SiliconDnaEngine.CardLabels(
        headline = headline,
        verdict = verdict,
        chipLine = getString(R.string.dna_card_chip_line, ChipProfiles.current.name, ChipProfiles.current.gpuName, report.lockMhz),
        labelVoltage = getString(R.string.dna_card_lbl_voltage),
        labelDraw = getString(R.string.dna_card_lbl_draw),
        labelMjFrame = getString(R.string.dna_card_lbl_mj_frame),
        labelTemp = getString(R.string.dna_card_lbl_temp),
        labelMethod = getString(R.string.dna_card_lbl_method),
        methodValue = getString(R.string.dna_card_method_val, report.blocksUsed, report.blocksTotal, srcLabel),
        footerLeft = "ExyVolt v${BuildConfig.VERSION_NAME}"
    )
}

/** Builds a localized [SiliconQualityCardSpec] for rendering the Silicon Quality PNG card. */
internal fun Context.buildSiliconQualityCardSpec(rep: SiliconReport): SiliconQualityCardSpec {
    val soc = rep.socId ?: ChipProfiles.current.soc
    val chipLine = listOfNotNull(rep.socName, rep.socId, rep.evt).joinToString(" · ").ifBlank { ChipProfiles.current.name }
    val metaLine = listOfNotNull(
        rep.asvTableVersion?.let { "ASV v$it" },
        rep.lotId?.let { getString(R.string.silicon_lot, it) },
        rep.referenceTable
    ).joinToString(" · ")

    val overallMv = rep.overallMarginMv
    val overallPct = rep.overallMarginPct
    val heroValue = when {
        overallMv != null -> marginMvText(overallMv)
        rep.asvTableVersion != null -> "ASV v${rep.asvTableVersion}"
        else -> rep.socName ?: "Exynos"
    }
    val heroSubtitle = if (overallMv != null && overallPct != null) {
        getString(R.string.silicon_card_png_overall, overallPct, rep.measuredDomains.size)
    } else {
        getString(R.string.silicon_card_png_no_margin)
    }

    val rows = rep.domains.map { d ->
        val domLabel = siliconDomainLabelRes(d.key, soc)?.let { getString(it) } ?: d.label
        val mv = d.meanMarginMv
        val pct = d.meanMarginPct
        val source = d.source?.takeIf { it != StockSource.FVMAP }
        val sub = when {
            pct == null -> getString(if (d.anchors.isEmpty()) R.string.silicon_no_ect_ref else R.string.silicon_volt_unexposed)
            source != null -> "${"%.1f".format(pct)}% · ${getString(source.labelRes())}"
            else -> getString(R.string.silicon_anchors_count, pct, d.measured.size)
        }
        SiliconDomainCardRow(
            label = domLabel,
            group = d.group,
            marginText = mv?.let { marginMvText(it) } ?: "—",
            negativeMargin = mv != null && mv < 0.0,
            subText = sub
        )
    }

    val uvNotice = rep.uvChecks.takeIf { it.isNotEmpty() }?.let {
        getString(R.string.silicon_uv_detected, SiliconMath.shortDomains(it.map { c -> c.domain }))
    }
    val otherGroupsLine = rep.otherGroups.takeIf { it.isNotEmpty() }?.let { list ->
        val joined = list.joinToString(" · ") { (k, g) ->
            val name = siliconOtherGroupLabelRes(k)?.let { getString(it) } ?: k
            "$name G$g"
        }
        getString(R.string.silicon_other_groups, joined)
    }
    val footerRight = listOfNotNull(
        rep.referenceTable?.let { "ECT $it" },
        rep.asbVersion?.let { "ASB v$it" }
    ).joinToString(" · ")

    return SiliconQualityCardSpec(
        headerTitle = getString(R.string.silicon_card_png_header),
        chipLine = chipLine,
        metaLine = metaLine,
        heroValue = heroValue,
        heroSubtitle = heroSubtitle,
        groupCount = rep.groupCount ?: 12,
        domains = rows,
        uvNotice = uvNotice,
        otherGroupsLine = otherGroupsLine,
        footerLeft = "ExyVolt v${BuildConfig.VERSION_NAME}",
        footerRight = footerRight
    )
}

/** Exhaustive compile-checked mapping from pure-Kotlin [CoreTextKey] to Android string resources. */
@StringRes
internal fun CoreTextKey.stringRes(): Int = when (this) {
    CoreTextKey.REPO_LEGACY_NONE -> R.string.core_repo_legacy_none
    CoreTextKey.REPO_LEGACY_UNLOAD_FAIL -> R.string.core_repo_legacy_unload_fail
    CoreTextKey.REPO_LEGACY_UNLOADED -> R.string.core_repo_legacy_unloaded
    CoreTextKey.REPO_CURVA_SAVED -> R.string.core_repo_curva_saved
    CoreTextKey.REPO_CURVA_SAVE_FAILED -> R.string.core_repo_curva_save_failed
    CoreTextKey.REPO_CURVA_DELETED -> R.string.core_repo_curva_deleted
    CoreTextKey.REPO_CURVA_DELETE_FAILED -> R.string.core_repo_curva_delete_failed
    CoreTextKey.REPO_CURVA_MISSING -> R.string.core_repo_curva_missing
    CoreTextKey.REPO_CURVA_LEGACY -> R.string.core_repo_curva_legacy
    CoreTextKey.REPO_CURVA_NOT_FROM_SWEEP -> R.string.core_repo_curva_not_from_sweep
    CoreTextKey.REPO_CURVA_FINGERPRINT_MISMATCH -> R.string.core_repo_curva_fingerprint_mismatch
    CoreTextKey.REPO_CPU_CURVE_PROTECTED -> R.string.core_repo_cpu_curve_protected
    CoreTextKey.PROFILE_TABLE_INVALID -> R.string.core_profile_table_invalid
    CoreTextKey.PROFILE_UNLOCK -> R.string.core_profile_unlock
    CoreTextKey.PROFILE_RESTORE -> R.string.core_profile_restore
    CoreTextKey.PROFILE_WATCHDOG -> R.string.core_profile_watchdog
    CoreTextKey.REPO_CURVA_TABLE_UNREADABLE -> R.string.core_repo_curva_table_unreadable
    CoreTextKey.REPO_CURVA_APPLIED_GUARD -> R.string.core_repo_curva_applied_guard
    CoreTextKey.REPO_CURVA_INSMOD_GUARD_UNLOADED -> R.string.core_repo_curva_insmod_guard_unloaded
    CoreTextKey.REPO_CURVA_INVALID_PARAM -> R.string.core_repo_curva_invalid_param
    CoreTextKey.REPO_CURVA_SWITCH_FAILED_UV -> R.string.core_repo_curva_switch_failed_uv
    CoreTextKey.REPO_CURVA_SWITCH_FAILED_STOCK -> R.string.core_repo_curva_switch_failed_stock
    CoreTextKey.REPO_GPU_LOCK_FAILED -> R.string.core_repo_gpu_lock_failed
    CoreTextKey.REPO_GPU_RESTORED_STOCK -> R.string.core_repo_gpu_restored_stock
    CoreTextKey.REPO_GPU_GOV_SET -> R.string.core_repo_gpu_gov_set
    CoreTextKey.REPO_GPU_GOV_SET_FAILED -> R.string.core_repo_gpu_gov_set_failed
    CoreTextKey.REPO_GPU_SUBGOV_SET_FAILED -> R.string.core_repo_gpu_subgov_set_failed
    CoreTextKey.REPO_GPU_SUBGOV_NEED_SGPU -> R.string.core_repo_gpu_subgov_need_sgpu
    CoreTextKey.REPO_GPU_SUBGOV_UNCHANGED -> R.string.core_repo_gpu_subgov_unchanged
    CoreTextKey.REPO_CPU_GOV_SET -> R.string.core_repo_cpu_gov_set
    CoreTextKey.REPO_CPU_GOV_SET_FAILED -> R.string.core_repo_cpu_gov_set_failed
    CoreTextKey.REPO_FREQ_MIN_GT_MAX -> R.string.core_repo_freq_min_gt_max
    CoreTextKey.REPO_CPU_FREQ_SET -> R.string.core_repo_cpu_freq_set
    CoreTextKey.REPO_CPU_FREQ_SET_FAILED -> R.string.core_repo_cpu_freq_set_failed
    CoreTextKey.REPO_GPU_FREQ_RELEASED -> R.string.core_repo_gpu_freq_released
    CoreTextKey.REPO_GPU_FREQ_SET -> R.string.core_repo_gpu_freq_set
    CoreTextKey.REPO_GPU_FREQ_SET_FAILED -> R.string.core_repo_gpu_freq_set_failed
    CoreTextKey.REPO_MANUAL_STEPS_OUT_OF_RANGE -> R.string.core_repo_manual_steps_out_of_range
    CoreTextKey.REPO_MANUAL_NONE_CHANGED -> R.string.core_repo_manual_none_changed
    CoreTextKey.REPO_MANUAL_APPLIED -> R.string.core_repo_manual_applied
    CoreTextKey.REPO_MANUAL_REVERTED -> R.string.core_repo_manual_reverted
    CoreTextKey.REPO_SLATE_SET_FAILED -> R.string.core_repo_slate_set_failed
    CoreTextKey.REPO_SLATE_ON -> R.string.core_repo_slate_on
    CoreTextKey.REPO_SLATE_OFF -> R.string.core_repo_slate_off
    CoreTextKey.REPO_SIOP_FAILED -> R.string.core_repo_siop_failed
    CoreTextKey.SIOP_UNVERIFIED -> R.string.core_siop_unverified
    CoreTextKey.REPO_SHELL_NO_REPLY -> R.string.core_repo_shell_no_reply
    CoreTextKey.REPO_BATTERY_UNREADABLE -> R.string.core_repo_battery_unreadable
    CoreTextKey.REPO_BATTERY_MISSING_DIR -> R.string.core_repo_battery_missing_dir
    CoreTextKey.REPO_KSU_COPY_FAILED -> R.string.core_repo_ksu_copy_failed
    CoreTextKey.REPO_KSU_WRITE_FAILED -> R.string.core_repo_ksu_write_failed
    CoreTextKey.REPO_KSU_INSTALLED -> R.string.core_repo_ksu_installed
    CoreTextKey.REPO_KSU_FAILS_RESET_FAILED -> R.string.core_repo_ksu_fails_reset_failed
    CoreTextKey.REPO_KSU_FAILS_RESET -> R.string.core_repo_ksu_fails_reset
    CoreTextKey.REPO_SILICON_NOTE_ASV_UNAVAILABLE -> R.string.core_repo_silicon_note_asv_unavailable
    CoreTextKey.REPO_SILICON_NOTE_DECODE_PENDING -> R.string.core_repo_silicon_note_decode_pending
    CoreTextKey.REPO_SILICON_NOTE_ECT_UNAVAILABLE -> R.string.core_repo_silicon_note_ect_unavailable
    CoreTextKey.REPO_SILICON_NOTE_FVMAP_UNAVAILABLE -> R.string.core_repo_silicon_note_fvmap_unavailable
    CoreTextKey.REPO_ECT_DEBUGFS_FAILED -> R.string.core_repo_ect_debugfs_failed
    CoreTextKey.REPO_ECT_TABLES_MISSING -> R.string.core_repo_ect_tables_missing

    CoreTextKey.SIOP_OFF_SDHMS_STOPPED -> R.string.core_siop_off_sdhms_stopped
    CoreTextKey.SIOP_ON_SDHMS_STOPPED -> R.string.core_siop_on_sdhms_stopped
    CoreTextKey.SIOP_OFF_SDHMS_TIMEOUT -> R.string.core_siop_off_sdhms_timeout
    CoreTextKey.SIOP_ON_SDHMS_TIMEOUT -> R.string.core_siop_on_sdhms_timeout
    CoreTextKey.SIOP_OFF_IMMEDIATE -> R.string.core_siop_off_immediate
    CoreTextKey.SIOP_CHARGE_STILL_LIMITED -> R.string.core_siop_charge_still_limited
    CoreTextKey.SIOP_SDHMS_RESTARTED_ON -> R.string.core_siop_sdhms_restarted_on
    CoreTextKey.SIOP_ON_IMMEDIATE -> R.string.core_siop_on_immediate

    CoreTextKey.SHELL_POLICY_READ_BLOCKED -> R.string.core_shell_policy_read_blocked
    CoreTextKey.SHELL_POLICY_WRITE_BLOCKED -> R.string.core_shell_policy_write_blocked
    CoreTextKey.SHELL_POLICY_ALLOWLIST_BLOCKED -> R.string.core_shell_policy_allowlist_blocked
    CoreTextKey.SHELL_SU_NOT_FOUND -> R.string.core_shell_su_not_found
    CoreTextKey.SHELL_TIMEOUT -> R.string.core_shell_timeout
    CoreTextKey.SHELL_SESSION_CLOSED -> R.string.core_shell_session_closed

    CoreTextKey.FVMAP_LINE_FORMAT -> R.string.core_fvmap_line_format
    CoreTextKey.FVMAP_LINE_BAD_INDEX -> R.string.core_fvmap_line_bad_index
    CoreTextKey.FVMAP_LINE_BAD_CLOCK -> R.string.core_fvmap_line_bad_clock
    CoreTextKey.FVMAP_LINE_BAD_VOLT -> R.string.core_fvmap_line_bad_volt
    CoreTextKey.FVMAP_LINE_INDEX_RANGE -> R.string.core_fvmap_line_index_range
    CoreTextKey.FVMAP_LINE_NOT_STEP -> R.string.core_fvmap_line_not_step
    CoreTextKey.FVMAP_LINE_BELOW_FLOOR -> R.string.core_fvmap_line_below_floor
    CoreTextKey.FVMAP_COUNT_MISMATCH -> R.string.core_fvmap_count_mismatch
    CoreTextKey.FVMAP_MISSING_INDEX -> R.string.core_fvmap_missing_index
    CoreTextKey.SWEEP_PLAN_UNEXPECTED_TABLE -> R.string.core_sweep_plan_unexpected_table
    CoreTextKey.SWEEP_PLAN_MISSING_CLOCKS -> R.string.core_sweep_plan_missing_clocks
    CoreTextKey.SWEEP_PLAN_NON_DRIVER_CLOCK -> R.string.core_sweep_plan_non_driver_clock

    CoreTextKey.FG_UNPLUG_CHARGER_DNA -> R.string.core_fg_unplug_charger_dna
    CoreTextKey.FG_UNPLUG_CHARGER_CAL -> R.string.core_fg_unplug_charger_cal
    CoreTextKey.FG_NOT_DISCHARGING -> R.string.core_fg_not_discharging

    CoreTextKey.SWEEP_READY -> R.string.core_sweep_ready
    CoreTextKey.SWEEP_DONE -> R.string.core_sweep_done
    CoreTextKey.SWEEP_UNAVAILABLE_CHIP -> R.string.core_sweep_unavailable_chip
    CoreTextKey.SWEEP_PHASE_PREPARING -> R.string.core_sweep_phase_preparing
    CoreTextKey.SWEEP_DETAIL_PREPARING -> R.string.core_sweep_detail_preparing
    CoreTextKey.SWEEP_ERR_GUARD_ARM -> R.string.core_sweep_err_guard_arm
    CoreTextKey.SWEEP_PHASE_1 -> R.string.core_sweep_phase_1
    CoreTextKey.SWEEP_DETAIL_P1_STEP -> R.string.core_sweep_detail_p1_step
    CoreTextKey.SWEEP_DETAIL_P1_RECOVER -> R.string.core_sweep_detail_p1_recover
    CoreTextKey.SWEEP_DETAIL_P1_GUARD -> R.string.core_sweep_detail_p1_guard
    CoreTextKey.SWEEP_DETAIL_COOLDOWN -> R.string.core_sweep_detail_cooldown
    CoreTextKey.SWEEP_PHASE_2 -> R.string.core_sweep_phase_2
    CoreTextKey.SWEEP_DETAIL_P2_GOLDEN -> R.string.core_sweep_detail_p2_golden
    CoreTextKey.SWEEP_DETAIL_P2_STEP -> R.string.core_sweep_detail_p2_step
    CoreTextKey.SWEEP_DETAIL_P2_GUARD -> R.string.core_sweep_detail_p2_guard
    CoreTextKey.SWEEP_DETAIL_CURVE_READY -> R.string.core_sweep_detail_curve_ready

    CoreTextKey.CRASH_AT_UNKNOWN -> R.string.core_crash_at_unknown
    CoreTextKey.CRASH_AT_P2_LOAD -> R.string.core_crash_at_p2_load
    CoreTextKey.CRASH_AT_P2_DROP -> R.string.core_crash_at_p2_drop
    CoreTextKey.CRASH_AT_P2_STOCK -> R.string.core_crash_at_p2_stock
    CoreTextKey.CRASH_AT_P1_STOCK -> R.string.core_crash_at_p1_stock
    CoreTextKey.CRASH_AT_P1_SETTLE -> R.string.core_crash_at_p1_settle
    CoreTextKey.CRASH_AT_P1_STEP -> R.string.core_crash_at_p1_step
    CoreTextKey.CRASH_SUM_APP_DIED -> R.string.core_crash_sum_app_died
    CoreTextKey.CRASH_SUM_USER_REBOOT -> R.string.core_crash_sum_user_reboot
    CoreTextKey.CRASH_SUM_REBOOTED -> R.string.core_crash_sum_rebooted
    CoreTextKey.CRASH_CAP_USER -> R.string.core_crash_cap_user
    CoreTextKey.CRASH_CAP_UNREADABLE -> R.string.core_crash_cap_unreadable
    CoreTextKey.CRASH_CAP_SAVED -> R.string.core_crash_cap_saved
    CoreTextKey.CRASH_CAP_P2_LOAD -> R.string.core_crash_cap_p2_load
    CoreTextKey.CRASH_CAP_STOCK -> R.string.core_crash_cap_stock
    CoreTextKey.CRASH_RESET_DPON -> R.string.core_crash_reset_dpon
    CoreTextKey.CRASH_RESET_RPON -> R.string.core_crash_reset_rpon
    CoreTextKey.CRASH_RESET_KPON -> R.string.core_crash_reset_kpon
    CoreTextKey.CRASH_RESET_WPON -> R.string.core_crash_reset_wpon
    CoreTextKey.CRASH_RESET_NPON -> R.string.core_crash_reset_npon
    CoreTextKey.CRASH_RESET_MPON -> R.string.core_crash_reset_mpon
    CoreTextKey.CRASH_RESET_TPON -> R.string.core_crash_reset_tpon
    CoreTextKey.CRASH_RESET_SPON -> R.string.core_crash_reset_spon
    CoreTextKey.CRASH_RESET_CODE_DESC -> R.string.core_crash_reset_code_desc
    CoreTextKey.CRASH_GPU_SIGNALS -> R.string.core_crash_gpu_signals

    CoreTextKey.DNA_PHASE_CHECKING -> R.string.core_dna_phase_checking
    CoreTextKey.DNA_PHASE_PREPARING -> R.string.core_dna_phase_preparing
    CoreTextKey.DNA_PHASE_BASELINE -> R.string.core_dna_phase_baseline
    CoreTextKey.DNA_PHASE_WARMUP -> R.string.core_dna_phase_warmup
    CoreTextKey.DNA_PHASE_PMIC -> R.string.core_dna_phase_pmic
    CoreTextKey.DNA_PHASE_BLOCK_UV -> R.string.core_dna_phase_block_uv
    CoreTextKey.DNA_PHASE_BLOCK_STOCK -> R.string.core_dna_phase_block_stock
    CoreTextKey.DNA_PHASE_COOLING -> R.string.core_dna_phase_cooling
    CoreTextKey.DNA_PHASE_COOLING_CLOCK -> R.string.core_dna_phase_cooling_clock
    CoreTextKey.DNA_PHASE_DONE -> R.string.core_dna_phase_done
    CoreTextKey.DNA_ERR_NO_DROP -> R.string.core_dna_err_no_drop
    CoreTextKey.DNA_ERR_CLOCK_UNAVAILABLE -> R.string.core_dna_err_clock_unavailable
    CoreTextKey.DNA_ERR_NO_NEIGHBOR -> R.string.core_dna_err_no_neighbor
    CoreTextKey.DNA_ERR_3D_STOPPED -> R.string.core_dna_err_3d_stopped
    CoreTextKey.DNA_ERR_RESTORE -> R.string.core_dna_err_restore
    CoreTextKey.DNA_STOP_PAUSE -> R.string.core_dna_stop_pause
    CoreTextKey.DNA_STOP_HOT -> R.string.core_dna_stop_hot
    CoreTextKey.DNA_ERR_3D_START_REASON -> R.string.core_dna_err_3d_start_reason
    CoreTextKey.DNA_ERR_3D_START -> R.string.core_dna_err_3d_start
    CoreTextKey.DNA_ERR_BAT_READ -> R.string.core_dna_err_bat_read
    CoreTextKey.DNA_ERR_EXPORT_PNG -> R.string.core_dna_err_export_png

    CoreTextKey.CAL_PHASE_CHECKING -> R.string.core_cal_phase_checking
    CoreTextKey.CAL_PHASE_BLOCK_LOAD -> R.string.core_cal_phase_block_load
    CoreTextKey.CAL_PHASE_BLOCK_IDLE -> R.string.core_cal_phase_block_idle
    CoreTextKey.CAL_PHASE_COMPUTING -> R.string.core_cal_phase_computing
    CoreTextKey.CAL_PHASE_DONE -> R.string.core_cal_phase_done
    CoreTextKey.CAL_ERR_NO_COEFFS -> R.string.core_cal_err_no_coeffs
    CoreTextKey.CAL_ERR_NO_CLUSTERS -> R.string.core_cal_err_no_clusters
    CoreTextKey.CAL_ERR_COULOMB_SCALE -> R.string.core_cal_err_coulomb_scale
    CoreTextKey.CAL_ERR_FIT_FAILED -> R.string.core_cal_err_fit_failed
    CoreTextKey.CAL_ERR_CLUSTER_LIMITS -> R.string.core_cal_err_cluster_limits
    CoreTextKey.CAL_ERR_CLUSTER_LOCK -> R.string.core_cal_err_cluster_lock
    CoreTextKey.CAL_ERR_RESTORE -> R.string.core_cal_err_restore

    CoreTextKey.KMI_SUMMARY_UNSUPPORTED -> R.string.core_kmi_summary_unsupported
    CoreTextKey.KMI_SUMMARY_READY -> R.string.core_kmi_summary_ready
    CoreTextKey.KMI_SUMMARY_CRCS_DEVICE -> R.string.core_kmi_summary_crcs_device
    CoreTextKey.KMI_SUMMARY_CRCS_GKI -> R.string.core_kmi_summary_crcs_gki
    CoreTextKey.KMI_SUMMARY_CRCS_INSMOD -> R.string.core_kmi_summary_crcs_insmod
    CoreTextKey.KMI_SUMMARY_CRCS_NO_CRC -> R.string.core_kmi_summary_crcs_no_crc
    CoreTextKey.KMI_SUMMARY_CRCS_MISSING -> R.string.core_kmi_summary_crcs_missing
    CoreTextKey.KMI_SET_NO_MODULES -> R.string.core_kmi_set_no_modules
    CoreTextKey.KMI_SET_CHIP_UNSUPPORTED -> R.string.core_kmi_set_chip_unsupported
    CoreTextKey.KMI_SET_KERNEL_UNREADABLE -> R.string.core_kmi_set_kernel_unreadable
    CoreTextKey.KMI_SET_KMI_MISMATCH -> R.string.core_kmi_set_kmi_mismatch
    CoreTextKey.KMI_SET_NOT_CHOSEN -> R.string.core_kmi_set_not_chosen
    CoreTextKey.KMI_ABI_VERMAGIC_UNREADABLE -> R.string.core_kmi_abi_vermagic_unreadable
    CoreTextKey.KMI_ABI_BASE_MISMATCH -> R.string.core_kmi_abi_base_mismatch
    CoreTextKey.KMI_ABI_BRANCH_MISMATCH -> R.string.core_kmi_abi_branch_mismatch
    CoreTextKey.KMI_ABI_GEN_MISMATCH -> R.string.core_kmi_abi_gen_mismatch
    CoreTextKey.KMI_ABI_PAGESIZE_MISMATCH -> R.string.core_kmi_abi_pagesize_mismatch
    CoreTextKey.KMI_ABI_FLAGS_MISMATCH -> R.string.core_kmi_abi_flags_mismatch
    CoreTextKey.KMI_ABI_STRUCT_SIZE -> R.string.core_kmi_abi_struct_size
    CoreTextKey.KMI_ABI_KERNEL_MISSING_SYMS -> R.string.core_kmi_abi_kernel_missing_syms
    CoreTextKey.KMI_ABI_VERMAGIC_MISSING -> R.string.core_kmi_abi_vermagic_missing
    CoreTextKey.KMI_ABI_VERMAGIC_TOO_LONG -> R.string.core_kmi_abi_vermagic_too_long
    CoreTextKey.KMI_ERR_NO_MODULES_DEVICE -> R.string.core_kmi_err_no_modules_device
    CoreTextKey.KMI_ERR_MISSING_BUNDLE_KO -> R.string.core_kmi_err_missing_bundle_ko
    CoreTextKey.KMI_ERR_TRUNCATED_KO -> R.string.core_kmi_err_truncated_ko
    CoreTextKey.KMI_ERR_INVALID_ELF -> R.string.core_kmi_err_invalid_elf
    CoreTextKey.KMI_ERR_NOT_ELF64_LE -> R.string.core_kmi_err_not_elf64_le
    CoreTextKey.KMI_ERR_BAD_SECTIONS -> R.string.core_kmi_err_bad_sections
    CoreTextKey.KMI_ERR_BAD_SHSTRTAB -> R.string.core_kmi_err_bad_shstrtab
    CoreTextKey.KMI_ERR_NO_MODINFO -> R.string.core_kmi_err_no_modinfo
    CoreTextKey.KMI_ERR_UNKNOWN -> R.string.core_kmi_err_unknown
    CoreTextKey.KMI_INSMOD_CRC -> R.string.core_kmi_insmod_crc
    CoreTextKey.KMI_INSMOD_UNKNOWN_SYM -> R.string.core_kmi_insmod_unknown_sym
    CoreTextKey.KMI_INSMOD_VERMAGIC -> R.string.core_kmi_insmod_vermagic
    CoreTextKey.KMI_INSMOD_EXISTS -> R.string.core_kmi_insmod_exists
    CoreTextKey.KMI_INSMOD_GENERIC -> R.string.core_kmi_insmod_generic
    CoreTextKey.MODTEST_IN_USE -> R.string.core_modtest_in_use
    CoreTextKey.MODTEST_CONFLICTING -> R.string.core_modtest_conflicting
    CoreTextKey.MODTEST_NO_ADAPTED_FILE -> R.string.core_modtest_no_adapted_file
    CoreTextKey.MODTEST_LOADED_UNLOADED -> R.string.core_modtest_loaded_unloaded
    CoreTextKey.MODOUT_CURVE_OK -> R.string.core_modout_curve_ok
    CoreTextKey.MODOUT_CURVE_ERR -> R.string.core_modout_curve_err
    CoreTextKey.MODOUT_ASV_GROUPS -> R.string.core_modout_asv_groups
    CoreTextKey.MODOUT_RAILS_READ -> R.string.core_modout_rails_read
}

/** Resolves a [CoreText] recursively in non-Composable contexts (ViewModel, notifications). */
internal fun Context.resolve(text: CoreText): String = when (text) {
    is CoreText.Raw -> text.text
    is CoreText.Res -> {
        val id = text.key.stringRes()
        if (text.args.isEmpty()) {
            getString(id)
        } else {
            val resolvedArgs = text.args.map { arg -> if (arg is CoreText) resolve(arg) else arg }.toTypedArray()
            getString(id, *resolvedArgs)
        }
    }
    is CoreText.Joined -> text.parts.joinToString(text.separator) { resolve(it) }
}

/** Resolves a [Throwable] to a localized UI message (preferring [LocalizedThrowable.uiText]). */
internal fun Context.resolveError(exc: Throwable, @StringRes fallbackRes: Int): String = when (exc) {
    is LocalizedThrowable -> resolve(exc.uiText)
    else -> exc.message?.takeIf { it.isNotBlank() } ?: getString(fallbackRes)
}

/** Resolves a [CoreText] inside Compose so locale changes trigger automatic recomposition. */
@Composable
internal fun CoreText.resolve(): String = when (this) {
    is CoreText.Raw -> text
    is CoreText.Res -> {
        val id = key.stringRes()
        if (args.isEmpty()) {
            stringResource(id)
        } else {
            val resolvedArgs = args.map { arg -> if (arg is CoreText) arg.resolve() else arg }.toTypedArray()
            stringResource(id, *resolvedArgs)
        }
    }
    is CoreText.Joined -> parts.map { it.resolve() }.joinToString(separator)
}
