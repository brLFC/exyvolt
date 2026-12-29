package com.exyvolt.app.core

import androidx.compose.runtime.Immutable

/**
 * Pure-Kotlin localizable message descriptor emitted by `core/` engines, repositories, and
 * validators. The `ui/` layer resolves every [CoreText] through Android string resources so
 * `core/` stays free of Android `Context` dependencies while 100% of user-facing messages
 * follow the selected app language.
 */
@Immutable
sealed interface CoreText {
    /** Passthrough for neutral technical strings or raw external command output. */
    @Immutable
    data class Raw(val text: String) : CoreText

    /** String-resource-backed message identified by [key] plus positional [args] (which may include nested [CoreText]). */
    @Immutable
    data class Res(val key: CoreTextKey, val args: List<Any> = emptyList()) : CoreText {
        constructor(key: CoreTextKey, vararg args: Any) : this(key, args.toList())
    }

    /** Concatenates multiple localizable fragments with [separator]. */
    @Immutable
    data class Joined(val parts: List<CoreText>, val separator: String = " ") : CoreText

    companion object {
        val EMPTY: CoreText = Raw("")

        /** Compact single-line lossless encoding for persistence (e.g. SweepCrash interruption card). */
        fun encode(t: CoreText): String = when (t) {
            is Raw -> "R:" + esc(t.text)
            is Res -> buildString {
                append("K:").append(t.key.name)
                t.args.forEach { a ->
                    append('|')
                    when (a) {
                        is CoreText -> append("T:").append(esc(encode(a)))
                        is Int -> append("I:").append(a)
                        is Long -> append("L:").append(a)
                        is Double -> append("D:").append(a)
                        else -> append("S:").append(esc(a.toString()))
                    }
                }
            }
            is Joined -> buildString {
                append("J:").append(esc(t.separator))
                t.parts.forEach { p -> append('|').append(esc(encode(p))) }
            }
        }

        fun decode(raw: String): CoreText? {
            if (raw.length < 2 || raw[1] != ':') return null
            return when (raw[0]) {
                'R' -> Raw(unesc(raw.substring(2)))
                'K' -> {
                    val parts = raw.substring(2).split('|')
                    val key = runCatching { CoreTextKey.valueOf(parts[0]) }.getOrNull() ?: return null
                    val args = parts.drop(1).map { tok ->
                        if (tok.length < 2 || tok[1] != ':') return null
                        val body = tok.substring(2)
                        when (tok[0]) {
                            'T' -> decode(unesc(body)) ?: return null
                            'I' -> body.toIntOrNull() ?: return null
                            'L' -> body.toLongOrNull() ?: return null
                            'D' -> body.toDoubleOrNull() ?: return null
                            'S' -> unesc(body)
                            else -> return null
                        }
                    }
                    Res(key, args)
                }
                'J' -> {
                    val parts = raw.substring(2).split('|')
                    val sep = unesc(parts[0])
                    val items = parts.drop(1).map { decode(unesc(it)) ?: return null }
                    Joined(items, sep)
                }
                else -> null
            }
        }

        private fun esc(s: String): String = buildString(s.length) {
            for (c in s) {
                when (c) {
                    '\\' -> append("\\\\")
                    '|' -> append("\\p")
                    '\n' -> append("\\n")
                    '\r' -> append("\\r")
                    else -> append(c)
                }
            }
        }

        private fun unesc(s: String): String = buildString(s.length) {
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    when (s[i + 1]) {
                        '\\' -> append('\\')
                        'p' -> append('|')
                        'n' -> append('\n')
                        'r' -> append('\r')
                        else -> append(s[i + 1])
                    }
                    i += 2
                } else {
                    append(c)
                    i++
                }
            }
        }
    }
}

/** Common interface for core exceptions carrying a localizable [uiText] alongside their invariant [Throwable.message]. */
interface LocalizedThrowable {
    val uiText: CoreText
}

/** `IllegalStateException` carrying a localizable [uiText] (drop-in replacement for `error(...)`). */
class CoreIllegalStateException(
    override val uiText: CoreText,
    debugMessage: String,
    cause: Throwable? = null
) : IllegalStateException(debugMessage, cause), LocalizedThrowable

/** `IllegalArgumentException` carrying a localizable [uiText] (drop-in replacement for `require(...)`). */
class CoreIllegalArgumentException(
    override val uiText: CoreText,
    debugMessage: String,
    cause: Throwable? = null
) : IllegalArgumentException(debugMessage, cause), LocalizedThrowable

internal fun coreError(uiText: CoreText, debugMessage: String, cause: Throwable? = null): Nothing =
    throw CoreIllegalStateException(uiText, debugMessage, cause)

internal fun coreError(key: CoreTextKey, debugMessage: String, vararg args: Any): Nothing =
    throw CoreIllegalStateException(CoreText.Res(key, args.toList()), debugMessage)

internal inline fun coreRequire(
    condition: Boolean,
    uiText: () -> CoreText,
    debugMessage: () -> String
) {
    if (!condition) throw CoreIllegalArgumentException(uiText(), debugMessage())
}

internal inline fun <T : Any> coreRequireNotNull(
    value: T?,
    uiText: () -> CoreText,
    debugMessage: () -> String
): T = value ?: throw CoreIllegalArgumentException(uiText(), debugMessage())

/** Extracts localized [CoreText] from any [Throwable], falling back to its raw message or [fallback]. */
fun Throwable.toCoreText(fallback: CoreText): CoreText = when (this) {
    is LocalizedThrowable -> uiText
    else -> message?.takeIf { it.isNotBlank() }?.let { CoreText.Raw(it) } ?: fallback
}

/** Canonical message keys mapped exhaustively in `ui/UiStrings.kt` to Android `R.string.core_*` resources. */
enum class CoreTextKey {
    // KernelRepository / Curve / Clocks / Battery / Slate / KSU / Silicon notes
    REPO_LEGACY_NONE,
    REPO_LEGACY_UNLOAD_FAIL,
    REPO_LEGACY_UNLOADED,
    REPO_CURVA_SAVED,
    REPO_CURVA_SAVE_FAILED,
    REPO_CURVA_DELETED,
    REPO_CURVA_DELETE_FAILED,
    REPO_CURVA_MISSING,
    REPO_CURVA_LEGACY,
    REPO_CURVA_NOT_FROM_SWEEP,
    REPO_CURVA_FINGERPRINT_MISMATCH,
    REPO_CPU_CURVE_PROTECTED,
    PROFILE_TABLE_INVALID,
    PROFILE_UNLOCK,
    PROFILE_RESTORE,
    PROFILE_WATCHDOG,
    REPO_CURVA_TABLE_UNREADABLE,
    REPO_CURVA_APPLIED_GUARD,
    REPO_CURVA_INSMOD_GUARD_UNLOADED,
    REPO_CURVA_INVALID_PARAM,
    REPO_CURVA_SWITCH_FAILED_UV,
    REPO_CURVA_SWITCH_FAILED_STOCK,
    REPO_GPU_LOCK_FAILED,
    REPO_GPU_RESTORED_STOCK,
    REPO_GPU_GOV_SET,
    REPO_GPU_GOV_SET_FAILED,
    REPO_GPU_SUBGOV_SET_FAILED,
    REPO_GPU_SUBGOV_NEED_SGPU,
    REPO_GPU_SUBGOV_UNCHANGED,
    REPO_CPU_GOV_SET,
    REPO_CPU_GOV_SET_FAILED,
    REPO_FREQ_MIN_GT_MAX,
    REPO_CPU_FREQ_SET,
    REPO_CPU_FREQ_SET_FAILED,
    REPO_GPU_FREQ_RELEASED,
    REPO_GPU_FREQ_SET,
    REPO_GPU_FREQ_SET_FAILED,
    REPO_MANUAL_STEPS_OUT_OF_RANGE,
    REPO_MANUAL_NONE_CHANGED,
    REPO_MANUAL_APPLIED,
    REPO_MANUAL_REVERTED,
    REPO_SLATE_SET_FAILED,
    REPO_SLATE_ON,
    REPO_SLATE_OFF,
    REPO_SIOP_FAILED,
    SIOP_UNVERIFIED,
    REPO_SHELL_NO_REPLY,
    REPO_BATTERY_UNREADABLE,
    REPO_BATTERY_MISSING_DIR,
    REPO_KSU_COPY_FAILED,
    REPO_KSU_WRITE_FAILED,
    REPO_KSU_INSTALLED,
    REPO_KSU_FAILS_RESET_FAILED,
    REPO_KSU_FAILS_RESET,
    REPO_SILICON_NOTE_ASV_UNAVAILABLE,
    REPO_SILICON_NOTE_DECODE_PENDING,
    REPO_SILICON_NOTE_ECT_UNAVAILABLE,
    REPO_SILICON_NOTE_FVMAP_UNAVAILABLE,
    REPO_ECT_DEBUGFS_FAILED,
    REPO_ECT_TABLES_MISSING,

    // SiopSync
    SIOP_OFF_SDHMS_STOPPED,
    SIOP_ON_SDHMS_STOPPED,
    SIOP_OFF_SDHMS_TIMEOUT,
    SIOP_ON_SDHMS_TIMEOUT,
    SIOP_OFF_IMMEDIATE,
    SIOP_CHARGE_STILL_LIMITED,
    SIOP_SDHMS_RESTARTED_ON,
    SIOP_ON_IMMEDIATE,

    // RootShell / ProbePolicy
    SHELL_POLICY_READ_BLOCKED,
    SHELL_POLICY_WRITE_BLOCKED,
    SHELL_POLICY_ALLOWLIST_BLOCKED,
    SHELL_SU_NOT_FOUND,
    SHELL_TIMEOUT,
    SHELL_SESSION_CLOSED,

    // FvmapMath & SweepPlan
    FVMAP_LINE_FORMAT,
    FVMAP_LINE_BAD_INDEX,
    FVMAP_LINE_BAD_CLOCK,
    FVMAP_LINE_BAD_VOLT,
    FVMAP_LINE_INDEX_RANGE,
    FVMAP_LINE_NOT_STEP,
    FVMAP_LINE_BELOW_FLOOR,
    FVMAP_COUNT_MISMATCH,
    FVMAP_MISSING_INDEX,
    SWEEP_PLAN_UNEXPECTED_TABLE,
    SWEEP_PLAN_MISSING_CLOCKS,
    SWEEP_PLAN_NON_DRIVER_CLOCK,

    // FuelGaugeProbe
    FG_UNPLUG_CHARGER_DNA,
    FG_UNPLUG_CHARGER_CAL,
    FG_NOT_DISCHARGING,

    // AutoSweepEngine
    SWEEP_READY,
    SWEEP_DONE,
    SWEEP_UNAVAILABLE_CHIP,
    SWEEP_PHASE_PREPARING,
    SWEEP_DETAIL_PREPARING,
    SWEEP_ERR_GUARD_ARM,
    SWEEP_PHASE_1,
    SWEEP_DETAIL_P1_STEP,
    SWEEP_DETAIL_P1_RECOVER,
    SWEEP_DETAIL_P1_GUARD,
    SWEEP_DETAIL_COOLDOWN,
    SWEEP_PHASE_2,
    SWEEP_DETAIL_P2_GOLDEN,
    SWEEP_DETAIL_P2_STEP,
    SWEEP_DETAIL_P2_GUARD,
    SWEEP_DETAIL_CURVE_READY,

    // SweepCrash (post-reboot interruption card)
    CRASH_AT_UNKNOWN,
    CRASH_AT_P2_LOAD,
    CRASH_AT_P2_DROP,
    CRASH_AT_P2_STOCK,
    CRASH_AT_P1_STOCK,
    CRASH_AT_P1_SETTLE,
    CRASH_AT_P1_STEP,
    CRASH_SUM_APP_DIED,
    CRASH_SUM_USER_REBOOT,
    CRASH_SUM_REBOOTED,
    CRASH_CAP_USER,
    CRASH_CAP_UNREADABLE,
    CRASH_CAP_SAVED,
    CRASH_CAP_P2_LOAD,
    CRASH_CAP_STOCK,
    CRASH_RESET_DPON,
    CRASH_RESET_RPON,
    CRASH_RESET_KPON,
    CRASH_RESET_WPON,
    CRASH_RESET_NPON,
    CRASH_RESET_MPON,
    CRASH_RESET_TPON,
    CRASH_RESET_SPON,
    CRASH_RESET_CODE_DESC,
    CRASH_GPU_SIGNALS,

    // SiliconDnaEngine
    DNA_PHASE_CHECKING,
    DNA_PHASE_PREPARING,
    DNA_PHASE_BASELINE,
    DNA_PHASE_WARMUP,
    DNA_PHASE_PMIC,
    DNA_PHASE_BLOCK_UV,
    DNA_PHASE_BLOCK_STOCK,
    DNA_PHASE_COOLING,
    DNA_PHASE_COOLING_CLOCK,
    DNA_PHASE_DONE,
    DNA_ERR_NO_DROP,
    DNA_ERR_CLOCK_UNAVAILABLE,
    DNA_ERR_NO_NEIGHBOR,
    DNA_ERR_3D_STOPPED,
    DNA_ERR_RESTORE,
    DNA_STOP_PAUSE,
    DNA_STOP_HOT,
    DNA_ERR_3D_START_REASON,
    DNA_ERR_3D_START,
    DNA_ERR_BAT_READ,
    DNA_ERR_EXPORT_PNG,

    // PowerCalibrationEngine
    CAL_PHASE_CHECKING,
    CAL_PHASE_BLOCK_LOAD,
    CAL_PHASE_BLOCK_IDLE,
    CAL_PHASE_COMPUTING,
    CAL_PHASE_DONE,
    CAL_ERR_NO_COEFFS,
    CAL_ERR_NO_CLUSTERS,
    CAL_ERR_COULOMB_SCALE,
    CAL_ERR_FIT_FAILED,
    CAL_ERR_CLUSTER_LIMITS,
    CAL_ERR_CLUSTER_LOCK,
    CAL_ERR_RESTORE,

    // ModuleEngine, KmiMath, ModuleOutput, KernelModuleTest
    KMI_SUMMARY_UNSUPPORTED,
    KMI_SUMMARY_READY,
    KMI_SUMMARY_CRCS_DEVICE,
    KMI_SUMMARY_CRCS_GKI,
    KMI_SUMMARY_CRCS_INSMOD,
    KMI_SUMMARY_CRCS_NO_CRC,
    KMI_SUMMARY_CRCS_MISSING,
    KMI_SET_NO_MODULES,
    KMI_SET_CHIP_UNSUPPORTED,
    KMI_SET_KERNEL_UNREADABLE,
    KMI_SET_KMI_MISMATCH,
    KMI_SET_NOT_CHOSEN,
    KMI_ABI_VERMAGIC_UNREADABLE,
    KMI_ABI_BASE_MISMATCH,
    KMI_ABI_BRANCH_MISMATCH,
    KMI_ABI_GEN_MISMATCH,
    KMI_ABI_PAGESIZE_MISMATCH,
    KMI_ABI_FLAGS_MISMATCH,
    KMI_ABI_STRUCT_SIZE,
    KMI_ABI_KERNEL_MISSING_SYMS,
    KMI_ABI_VERMAGIC_MISSING,
    KMI_ABI_VERMAGIC_TOO_LONG,
    KMI_ERR_NO_MODULES_DEVICE,
    KMI_ERR_MISSING_BUNDLE_KO,
    KMI_ERR_TRUNCATED_KO,
    KMI_ERR_INVALID_ELF,
    KMI_ERR_NOT_ELF64_LE,
    KMI_ERR_BAD_SECTIONS,
    KMI_ERR_BAD_SHSTRTAB,
    KMI_ERR_NO_MODINFO,
    KMI_ERR_UNKNOWN,
    KMI_INSMOD_CRC,
    KMI_INSMOD_UNKNOWN_SYM,
    KMI_INSMOD_VERMAGIC,
    KMI_INSMOD_EXISTS,
    KMI_INSMOD_GENERIC,
    MODTEST_IN_USE,
    MODTEST_CONFLICTING,
    MODTEST_NO_ADAPTED_FILE,
    MODTEST_LOADED_UNLOADED,
    MODOUT_CURVE_OK,
    MODOUT_CURVE_ERR,
    MODOUT_ASV_GROUPS,
    MODOUT_RAILS_READ
}
