package com.exyvolt.app.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Pure-Kotlin filename sanitizers and naming conventions for exported/shared `.txt` logs and `.png`
 * summary cards. Kept free of Android dependencies so filenames stay deterministic and unit-tested.
 */
object ShareFileNames {
    private val UNSAFE_CHARS = Regex("[^A-Za-z0-9._-]+")
    private val NON_ALNUM = Regex("[^a-z0-9]+")

    /** Formats a compact local timestamp safe for filenames (`yyyyMMdd-HHmm`). */
    fun timestamp(now: Date = Date()): String =
        SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(now)

    /** Normalizes a SoC identifier (e.g. `s5e9965`) into a lowercase filename token. */
    fun socToken(soc: String?): String =
        soc?.lowercase(Locale.US)?.replace(NON_ALNUM, "")?.takeIf { it.isNotEmpty() } ?: "exynos"

    /**
     * Strips directory separators and unsafe characters from [raw] and guarantees the lowercase
     * extension [ext] (e.g. `"txt"` or `"png"`).
     */
    fun sanitize(raw: String, ext: String, fallbackBase: String = "exyvolt"): String {
        val cleanExt = ext.trim().trimStart('.').lowercase(Locale.US).ifEmpty { "txt" }
        val baseOnly = raw.substringAfterLast('/').substringAfterLast('\\').trim()
        val replaced = baseOnly.replace(UNSAFE_CHARS, "-").trim('.', '-', '_')
        val stripped = if (replaced.lowercase(Locale.US).endsWith(".$cleanExt")) {
            replaced.dropLast(cleanExt.length + 1).trim('.', '-', '_')
        } else {
            replaced
        }
        val finalBase = stripped.ifEmpty { fallbackBase }.take(96)
        return "$finalBase.$cleanExt"
    }

    /** Standard `.txt` filename for app logs (`exyvolt-<kind>-<soc>-<yyyyMMdd-HHmm>.txt`). */
    fun logFileName(kind: String, soc: String?, stamp: String = timestamp()): String {
        val k = kind.lowercase(Locale.US).replace(UNSAFE_CHARS, "-").trim('-').ifEmpty { "log" }
        return sanitize("exyvolt-$k-${socToken(soc)}-$stamp", "txt", fallbackBase = "exyvolt-log")
    }

    /** Support log filename matching `/sdcard/Download/ExyVolt/support-<soc>-<yyyyMMdd-HHmm>.txt`. */
    fun supportLogFileName(soc: String?, stamp: String = timestamp()): String =
        sanitize("support-${socToken(soc)}-$stamp", "txt", fallbackBase = "support")

    /** Standard `.png` filename for shareable cards (`ExyVolt_<kind>_<soc>_<yyyyMMdd-HHmm>.png`). */
    fun pngFileName(kind: String, soc: String?, stamp: String = timestamp()): String {
        val k = kind.replace(UNSAFE_CHARS, "_").trim('_').ifEmpty { "Card" }
        return sanitize("ExyVolt_${k}_${socToken(soc)}_$stamp", "png", fallbackBase = "ExyVolt_Card")
    }

    /** Standard `.csv` filename for recorded telemetry sessions (`exyvolt-<kind>-<soc>-<yyyyMMdd-HHmm>.csv`). */
    fun csvFileName(kind: String, soc: String?, stamp: String = timestamp()): String {
        val k = kind.lowercase(Locale.US).replace(UNSAFE_CHARS, "-").trim('-').ifEmpty { "session" }
        return sanitize("exyvolt-$k-${socToken(soc)}-$stamp", "csv", fallbackBase = "exyvolt-session")
    }

    /** Standard `.txt` filename for exported GPU voltage curves (`exyvolt-curva-<soc>-<yyyyMMdd-HHmm>.txt`). */
    fun curveFileName(soc: String?, stamp: String = timestamp()): String =
        sanitize("exyvolt-curve-${socToken(soc)}-$stamp", "txt", fallbackBase = "exyvolt-curve")
}
