package com.exyvolt.app.core

import androidx.compose.runtime.Immutable
import java.util.Locale

/** Single 1.0 s power & thermal telemetry point for live sparklines and HUD CSV session recording. */
@Immutable
data class PowerHistoryPoint(
    val timestampMs: Long,
    val batteryW: Double?,
    val gpuW: Double,
    val cpuW: Double,
    val restW: Double?,
    val gpuTempC: Double?,
    val gpuMhz: Int,
    val gpuMv: Double,
    val gpuActivePct: Int,
    val source: PowerSource
)

/** Summary statistics across a rolling sparkline window or recorded session. */
@Immutable
data class PowerHistorySummary(
    val count: Int,
    val avgBatW: Double?,
    val peakBatW: Double?,
    val avgGpuW: Double,
    val peakGpuW: Double,
    val avgCpuW: Double,
    val peakCpuW: Double,
    val avgTempC: Double?,
    val peakTempC: Double?
)

/**
 * Immutable rolling history, summary statistics, and CSV serializer for live 1.0 s Per-Block
 * Power history and Floating HUD session recordings.
 */
object PowerHistory {
    /** Default live sparkline window (60 samples at ~1.0 s cadence = 1 minute). */
    const val SPARKLINE_CAPACITY = 60

    /** Maximum points kept in a single recorded HUD CSV session (~30 min at 1 Hz). */
    const val RECORDING_MAX_POINTS = 1800

    fun fromBreakdown(
        pb: PowerBreakdown,
        gpuTempC: Double?,
        timestampMs: Long = System.currentTimeMillis()
    ): PowerHistoryPoint {
        val gpu = pb.blocks.firstOrNull { it.domain == "G3D" }
        val gpuW = (gpu?.totalMw ?: 0.0) / 1000.0
        val cpuW = pb.blocks.sumOf { if (it.domain == "G3D") 0.0 else it.totalMw } / 1000.0
        return PowerHistoryPoint(
            timestampMs = timestampMs,
            batteryW = pb.batteryMw?.div(1000.0),
            gpuW = gpuW,
            cpuW = cpuW,
            restW = pb.restMw?.div(1000.0),
            gpuTempC = gpuTempC,
            gpuMhz = gpu?.mhz ?: 0,
            gpuMv = gpu?.mv ?: 0.0,
            gpuActivePct = gpu?.activePct ?: 0,
            source = pb.source
        )
    }

    /** Maximum gap between consecutive live samples before resetting the rolling 60 s chart window. */
    const val LIVE_GAP_RESET_MS = 30_000L

    /** Appends [point] to [existing] while keeping at most [maxSize] newest entries. Resets on >30 s pause. */
    fun append(
        existing: List<PowerHistoryPoint>,
        point: PowerHistoryPoint,
        maxSize: Int = SPARKLINE_CAPACITY
    ): List<PowerHistoryPoint> {
        if (maxSize <= 0) return emptyList()
        val prevTs = existing.lastOrNull()?.timestampMs
        if (prevTs != null && (point.timestampMs - prevTs) !in 0L..LIVE_GAP_RESET_MS) {
            return listOf(point)
        }
        var start = (existing.size + 1 - maxSize).coerceAtLeast(0)
        while (start < existing.size && point.timestampMs - existing[start].timestampMs >= 60_000L) start++
        return ArrayList<PowerHistoryPoint>((existing.size - start + 1).coerceAtMost(maxSize)).apply {
            for (i in start until existing.size) add(existing[i])
            add(point)
        }
    }

    private class Stats {
        private var sum = 0.0
        private var count = 0
        var peak = Double.NEGATIVE_INFINITY
            private set
        val average get() = sum / count
        fun add(value: Double) {
            sum += value
            count++
            peak = maxOf(peak, value)
        }
        fun averageOrNull() = if (count == 0) null else average
        fun peakOrNull() = if (count == 0) null else peak
    }

    fun summarize(points: List<PowerHistoryPoint>): PowerHistorySummary? {
        if (points.isEmpty()) return null
        val battery = Stats()
        val gpu = Stats()
        val cpu = Stats()
        val temp = Stats()
        for (point in points) {
            point.batteryW?.let { battery.add(it) }
            gpu.add(point.gpuW)
            cpu.add(point.cpuW)
            point.gpuTempC?.let { temp.add(it) }
        }
        return PowerHistorySummary(
            points.size, battery.averageOrNull(), battery.peakOrNull(),
            gpu.average, gpu.peak, cpu.average, cpu.peak,
            temp.averageOrNull(), temp.peakOrNull()
        )
    }

    /** Serializes recorded HUD points to a CSV file with a session metadata line (US decimal dots for spreadsheets). */
    fun toCsv(points: List<PowerHistoryPoint>, chipLabel: String = ChipProfiles.current.label): String = buildString {
        appendLine("# ExyVolt Telemetry Session ($chipLabel)")
        appendLine("elapsed_s,battery_w,gpu_w,cpu_w,other_w,gpu_temp_c,gpu_mhz,gpu_mv,gpu_load_pct,source")
        if (points.isEmpty()) return@buildString
        val t0 = points.first().timestampMs
        fun f(v: Double?, fmt: String = "%.3f"): String =
            if (v != null && v.isFinite()) String.format(Locale.US, fmt, v) else ""
        for (p in points) {
            val dt = (p.timestampMs - t0) / 1000.0
            append(String.format(Locale.US, "%.2f", dt)).append(',')
            append(f(p.batteryW)).append(',')
            append(f(p.gpuW)).append(',')
            append(f(p.cpuW)).append(',')
            append(f(p.restW)).append(',')
            append(f(p.gpuTempC, "%.1f")).append(',')
            append(p.gpuMhz).append(',')
            append(String.format(Locale.US, "%.1f", p.gpuMv)).append(',')
            append(p.gpuActivePct).append(',')
            appendLine(p.source.name)
        }
    }
}
