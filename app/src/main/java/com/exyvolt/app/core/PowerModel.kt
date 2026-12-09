package com.exyvolt.app.core

import androidx.compose.runtime.Immutable
import kotlin.math.ceil

/**
 * Dynamic power coefficient for one domain in Samsung's Exynos Profiler model
 * (device tree nodes exynos-cpu-profiler/domain@N and exynos-gpu-profiler).
 */
@Immutable
data class PowerCoeffs(
    /** ACPM/ESCA domain: a cluster from the chip profile (CPUCL0, CPUCL1L...) or G3D. */
    val domain: String,
    val dynCoeff: Long,
    /** Domain CPU cores (sibling-cpus); empty for GPU. */
    val cpus: List<Int>
)

/** Cumulative counters from one telemetry sample (power comes from the delta between two samples). */
@Immutable
data class PowerCounters(
    val wallUs: Long,
    /** cpu -> (busy jiffies, total jiffies) from /proc/stat. */
    val cpuJiffies: Map<Int, Pair<Long, Long>>,
    /** Domain -> (kHz -> time_in_state duration in 10 ms units). */
    val policyTime: Map<String, Map<Int, Long>>,
    /** kHz -> GPU active us at that clock: gpu_clock_stats (powered on only) or sgpu time_in_state (includes IFPO). */
    val gpuTimeUs: Map<Int, Long>,
    /** Current clock (kHz) per domain, used when the interval had no recorded activity. */
    val curKhz: Map<String, Int>,
    /** te_curve table (cur column = live voltage); null when te_curve is unloaded. */
    val curve: List<FvPoint>?,
    /**
     * Instantaneous active GPU utilization (0..100%) excluding IFPO, sampled only on chips using
     * [GpuTimeSource.DEVFREQ_TIME_IN_STATE] (Exynos 2400 / 1480). Null on chips with `gpu_clock_stats`.
     */
    val gpuBusyPct: Int? = null
)

@Immutable
data class BlockPower(
    val domain: String,
    val label: String,
    val mhz: Int,
    val mv: Double,
    /** Active fraction over the interval (0..1): CPU = core average; GPU = powered-on fraction. */
    val active: Double,
    /** Kernel dynamic model (coef * F * V^2 over active time), in kernel units. */
    val dynMw: Double,
    /** Dynamic factor calibrated against battery; null = uncalibrated kernel estimate. */
    val dynFactor: Double? = null,
    /** Battery-reconciled power instead of model (CPU or GPU under load, see SocAttribution); null = model. */
    val measuredMw: Double? = null
) {
    /**
     * Battery-reconciled power when present; otherwise dynamic power times the calibration factor.
     * Kernel static leakage is excluded: measured against the battery it is compatible with zero
     * (see PowerCalibration), whereas in kernel units it reaches several watts per block.
     */
    val totalMw: Double get() = measuredMw ?: (dynMw * (dynFactor ?: 1.0))

    fun calibrated(k: Double): BlockPower = copy(dynFactor = k)

    /** Estimated rail current: mW / mV = A. */
    val currentA: Double get() = if (mv > 0.0) totalMw / mv else 0.0
}

@Immutable
data class PowerBreakdown(
    val blocks: List<BlockPower>,
    /** Battery discharge power (mW); null while charging or unavailable. */
    val batteryMw: Double?,
    val intervalMs: Long,
    /** Whether any block used a voltage modified by te_curve (UV active). */
    val fromCurve: Boolean,
    /** Domains with a dynamic factor calibrated against the battery on this device. */
    val calibrated: Set<String> = emptySet(),
    /** Idle base power used for battery reconciliation (SoC nearly idle); null = pure model. */
    val baseMw: Double? = null,
    /** Shared CPU model scale factor for this reconciled reading; null = CPU on model. */
    val cpuScale: Double? = null
) {
    val socMw: Double get() = blocks.sumOf { it.totalMw }

    /** Battery power beyond CPU and GPU (display, modem, memory...). */
    val restMw: Double? get() = batteryMw?.let { (it - socMw).coerceAtLeast(0.0) }

    /** CPU + GPU exceeds total battery power: model overpredicted this reading. */
    val overBattery: Boolean get() = batteryMw?.let { socMw > it } == true

    /** Whether GPU power in this reading was reconciled against the battery. */
    val gpuMeasured: Boolean get() = blocks.any { it.domain == "G3D" && it.measuredMw != null }

    /** Whether CPU or GPU in this reading was reconciled against the battery (rest shows base). */
    val batteryMatched: Boolean get() = baseMw != null
}

/**
 * Port of the dynamic part of Samsung's Exynos Profiler power model (drivers/soc/samsung/exynos/profiler):
 * coef * F * V^2 (CFVV pwr_cost) over active time, using the kernel's exact bit shifts. Static
 * leakage (coef * ASV-group ratio * V^2 * T^2/70^2) is omitted because it is near zero against the
 * battery (see PowerCalibration). Uncalibrated output is in kernel units (good for comparing clocks);
 * real battery cost comes from per-block calibration factors.
 */
object PowerMath {
    val SHORT_LABELS: Map<String, String> get() = ChipProfiles.current.shortLabels

    /** Display order: highest-power blocks first. */
    val DISPLAY_ORDER: List<String> get() = ChipProfiles.current.displayOrder

    /** CFVV pwr_cost(): V in uV >> 10, F in kHz >> 10, matching kernel bit shifts. */
    fun dynCostMw(c: PowerCoeffs, khz: Int, uv: Int): Long {
        val v = (uv shr 10).toLong()
        return (((c.dynCoeff * v * v) shr 20) * (khz shr 10)) shr 10
    }

    /**
     * Voltage at [khz] matching the driver's boot OPP rule from fvmap: linear interpolation between
     * neighboring levels, rounded up to the PMIC step. Clamped to endpoints outside the table range.
     */
    fun interpCeil(points: List<Pair<Int, Int>>, khz: Int, step: Int = HardwareSpec.STEP_UV): Int? {
        if (points.isEmpty()) return null
        val sorted = points.sortedBy { it.first }
        sorted.firstOrNull { it.first == khz }?.let { return it.second }
        if (khz <= sorted.first().first) return sorted.first().second
        if (khz >= sorted.last().first) return sorted.last().second
        val hi = sorted.indexOfFirst { it.first > khz }
        val (f0, v0) = sorted[hi - 1]
        val (f1, v1) = sorted[hi]
        val v = v0 + (v1 - v0).toDouble() * (khz - f0) / (f1 - f0)
        return (ceil(v / step - 1e-9) * step).toInt()
    }

    /** Active voltage: te_curve cur column when loaded, otherwise boot OPP table. */
    fun voltageUv(domain: String, khz: Int, boot: Map<String, List<Pair<Int, Int>>>, curve: List<FvPoint>?): Int? {
        val cur = curve?.filter { it.domain == domain }?.map { it.rateKhz to it.curUv }
        if (!cur.isNullOrEmpty()) return interpCeil(cur, khz)
        return boot[domain]?.let { interpCeil(it, khz) }
    }

    private class Weighted(val dyn: Double, val khz: Double, val uv: Double)

    /** Frequency-weighted average cost; skips clocks with unknown voltage and renormalizes. */
    private fun weightedCosts(
        c: PowerCoeffs,
        weights: Map<Int, Double>,
        boot: Map<String, List<Pair<Int, Int>>>,
        curve: List<FvPoint>?
    ): Weighted? {
        var dyn = 0.0
        var khz = 0.0
        var uv = 0.0
        var used = 0.0
        weights.forEach { (f, w) ->
            val v = voltageUv(c.domain, f, boot, curve) ?: return@forEach
            dyn += w * dynCostMw(c, f, v)
            khz += w * f
            uv += w * v
            used += w
        }
        if (used <= 0.0) return null
        return Weighted(dyn / used, khz / used, uv / used)
    }

    private fun deltaWeights(prev: Map<Int, Long>?, cur: Map<Int, Long>?): Map<Int, Long> {
        if (prev == null || cur == null) return emptyMap()
        return cur.mapNotNull { (f, t) ->
            val d = t - (prev[f] ?: return@mapNotNull null)
            if (d > 0) f to d else null
        }.toMap()
    }

    private fun cpuBlock(c: PowerCoeffs, prev: PowerCounters, cur: PowerCounters, boot: Map<String, List<Pair<Int, Int>>>): BlockPower? {
        if (c.cpus.isEmpty()) return null
        val d = deltaWeights(prev.policyTime[c.domain], cur.policyTime[c.domain])
        val total = d.values.sum()
        val weights = if (total > 0) {
            d.mapValues { it.value.toDouble() / total }
        } else {
            val now = cur.curKhz[c.domain]?.takeIf { it > 0 } ?: return null
            mapOf(now to 1.0)
        }
        val costs = weightedCosts(c, weights, boot, cur.curve) ?: return null

        var activeSum = 0.0
        for (cpu in c.cpus) {
            val (b1, t1) = cur.cpuJiffies[cpu] ?: continue
            val (b0, t0) = prev.cpuJiffies[cpu] ?: continue
            activeSum += if (t1 > t0) ((b1 - b0).toDouble() / (t1 - t0)).coerceIn(0.0, 1.0) else 0.0
        }
        return BlockPower(
            domain = c.domain,
            label = SHORT_LABELS[c.domain] ?: c.domain,
            mhz = (costs.khz / 1000).toInt(),
            mv = costs.uv / 1000.0,
            active = activeSum / c.cpus.size,
            dynMw = activeSum * costs.dyn
        )
    }

    private fun gpuBlock(c: PowerCoeffs, prev: PowerCounters, cur: PowerCounters, dtUs: Long, boot: Map<String, List<Pair<Int, Int>>>): BlockPower? {
        val d = deltaWeights(prev.gpuTimeUs, cur.gpuTimeUs)
        val on = d.values.sum().toDouble()
        val residency = (on / dtUs).coerceIn(0.0, 1.0)
        // On chips without gpu_clock_stats (Exynos 2400 / 1480), devfreq time_in_state counts IFPO idle
        // time as active at the current clock; scale residency by active GPU utilization (0..100%).
        // When suspended (residency == 0), active remains 0 even if the last utilization reading is stale.
        val util = cur.gpuBusyPct?.let { curPct ->
            val prevPct = prev.gpuBusyPct ?: curPct
            ((prevPct.coerceIn(0, 100) + curPct.coerceIn(0, 100)) / 200.0)
        }
        val active = if (util != null) (residency * util).coerceIn(0.0, 1.0) else residency
        val weights = if (on > 0) {
            d.mapValues { it.value / on }
        } else {
            val now = cur.curKhz[c.domain]?.takeIf { it > 0 } ?: return null
            mapOf(now to 1.0)
        }
        val costs = weightedCosts(c, weights, boot, cur.curve) ?: return null
        return BlockPower(
            domain = c.domain,
            label = SHORT_LABELS[c.domain] ?: c.domain,
            mhz = (costs.khz / 1000).toInt(),
            mv = costs.uv / 1000.0,
            active = active,
            dynMw = active * costs.dyn
        )
    }

    /** Per-block power between two samples; [boot] maps each domain to its boot OPP table. */
    fun breakdown(
        prev: PowerCounters,
        cur: PowerCounters,
        coeffs: List<PowerCoeffs>,
        boot: Map<String, List<Pair<Int, Int>>>,
        batteryMw: Double?
    ): PowerBreakdown? {
        val dtUs = cur.wallUs - prev.wallUs
        if (dtUs < 200_000L || dtUs > 60_000_000L) return null
        val blocks = coeffs.mapNotNull { c ->
            if (c.domain == "G3D") gpuBlock(c, prev, cur, dtUs, boot) else cpuBlock(c, prev, cur, boot)
        }.sortedBy { DISPLAY_ORDER.indexOf(it.domain).let { i -> if (i < 0) 99 else i } }
        if (blocks.isEmpty()) return null
        return PowerBreakdown(
            blocks = blocks,
            batteryMw = batteryMw,
            intervalMs = dtUs / 1000L,
            fromCurve = cur.curve?.any { it.curUv != it.origUv } == true
        )
    }

    // --- Raw parsing (telemetry script format) ---

    /** "PS cpuN user nice system idle iowait irq softirq steal ..." -> (busy, total). */
    fun parseProcStat(lines: List<String>): Map<Int, Pair<Long, Long>> = lines.mapNotNull { ln ->
        val p = ln.trim().split(Regex("\\s+"))
        if (p.size < 9 || !p[1].startsWith("cpu")) return@mapNotNull null
        val cpu = p[1].removePrefix("cpu").toIntOrNull() ?: return@mapNotNull null
        val v = p.drop(2).map { it.toLongOrNull() ?: 0L }
        val busy = v[0] + v[1] + v[2] + v.getOrElse(5) { 0 } + v.getOrElse(6) { 0 } + v.getOrElse(7) { 0 }
        val idle = v[3] + v[4]
        cpu to (busy to busy + idle)
    }.toMap()

    /** Device tree coefficients: "D <node> <prop> <hex|text>" lines. */
    fun parseCoeffs(raw: String, clusters: List<CpuClusterSpec>): List<PowerCoeffs> {
        val props = mutableMapOf<String, MutableMap<String, String>>()
        raw.lineSequence().forEach { ln ->
            val p = ln.trim().split(Regex("\\s+"), limit = 4)
            if (p.size == 4 && p[0] == "D") props.getOrPut(p[1]) { mutableMapOf() }[p[2]] = p[3].trim()
        }
        fun hex(node: String, key: String): Long? = props[node]?.get(key)?.takeIf { it.matches(Regex("[0-9a-fA-F]{8}")) }?.toLong(16)
        val out = mutableListOf<PowerCoeffs>()
        clusters.forEachIndexed { i, spec ->
            val node = "cpu$i"
            val dyn = hex(node, "power-coefficient") ?: return@forEachIndexed
            val cpus = parseCpuList(props[node]?.get("sibling-cpus")) ?: parseCpuList(spec.cpus).orEmpty()
            out += PowerCoeffs(spec.domainName, dyn, cpus)
        }
        hex("gpu", "power-coefficient")?.let { out += PowerCoeffs("G3D", it, emptyList()) }
        return out
    }

    /** mksh "$EPOCHREALTIME" ("1796569455.509260") in us; null if unreadable. */
    fun epochToUs(text: String): Long? {
        val parts = text.trim().split('.')
        val sec = parts.getOrNull(0)?.toLongOrNull() ?: return null
        val frac = parts.getOrNull(1)?.filter { it.isDigit() }?.padEnd(6, '0')?.take(6)?.toLongOrNull() ?: 0L
        return sec * 1_000_000L + frac
    }

    /**
     * Parses telemetry/calibration counter lines: WALL=, PS, TS, GS (or GM), TC, and optional
     * "CF <policy> <kHz>" / "GF <kHz>" live clocks. [curKhz] supplies fallback current clocks.
     */
    fun parseCounters(raw: String, curKhz: Map<String, Int> = emptyMap()): PowerCounters? {
        val policyDomain = HardwareSpec.CPU_CLUSTERS.associate { it.policy to it.domainName }
        var wall: Long? = null
        val ps = mutableListOf<String>()
        val tis = mutableMapOf<String, MutableMap<Int, Long>>()
        val gpu = mutableMapOf<Int, Long>()
        var gpuBusyPct: Int? = null
        val cur = curKhz.toMutableMap()
        val curve = StringBuilder()
        raw.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.startsWith("WALL=")) {
                wall = epochToUs(t.removePrefix("WALL="))
                return@forEach
            }
            val p = t.split(Regex("\\s+"))
            when (p.firstOrNull()) {
                "PS" -> ps += t
                "TS" -> if (p.size >= 4) {
                    val dom = policyDomain[p[1]]
                    val khz = p[2].toIntOrNull()
                    val time = p[3].toLongOrNull()
                    if (dom != null && khz != null && time != null) tis.getOrPut(dom) { mutableMapOf() }[khz] = time
                }
                "GS" -> if (p.size >= 3) {
                    val khz = p[1].toIntOrNull()
                    val us = p[2].toLongOrNull()
                    if (khz != null && us != null) gpu[khz] = us
                }
                // sgpu time_in_state (Exynos 2400 / 1480): ms spent at clock.
                "GM" -> if (p.size >= 3) {
                    val khz = p[1].toIntOrNull()
                    val ms = p[2].toLongOrNull()
                    if (khz != null && ms != null) gpu[khz] = ms * 1000L
                }
                // Active GPU utilization % excluding IFPO (Exynos 2400 / 1480 gpu_busy / current_utilization).
                "GU" -> p.getOrNull(1)?.toIntOrNull()?.takeIf { it in 0..100 }?.let { gpuBusyPct = it }
                "CF" -> if (p.size >= 3) {
                    val dom = policyDomain[p[1]]
                    val khz = p[2].toIntOrNull()
                    if (dom != null && khz != null) cur[dom] = khz
                }
                "GF" -> p.getOrNull(1)?.toIntOrNull()?.let { cur["G3D"] = it }
                "TC" -> curve.appendLine(t.removePrefix("TC").trim())
            }
        }
        val w = wall ?: return null
        val curvePts = curve.takeIf { it.isNotEmpty() }?.let { FvmapMath.parseTeCurveTable(it.toString()).points }?.takeIf { it.isNotEmpty() }
        return PowerCounters(w, parseProcStat(ps), tis, gpu, cur, curvePts, gpuBusyPct)
    }

    /** "0-2", "0 1 2", or "9" -> [0, 1, 2]. */
    fun parseCpuList(text: String?): List<Int>? {
        val t = text?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val out = mutableListOf<Int>()
        t.split(Regex("[,\\s]+")).filter { it.isNotEmpty() }.forEach { part ->
            val range = part.split("-")
            if (range.size > 2) return null
            val a = range[0].toIntOrNull() ?: return null
            val b = if (range.size == 2) range[1].toIntOrNull() ?: return null else a
            if (a < 0 || b < a || b - a > 64) return null
            out += (a..b)
        }
        return out.distinct().takeIf { it.isNotEmpty() }
    }
}
