package com.exyvolt.app.core

import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Silicon DNA math, independent of Android and root (covered by JVM unit tests).
 *
 * Per-segment power comes from the fuel gauge coulomb counter (QH:QL), which integrates battery
 * current in hardware: this is the most accurate measurement available since the Exynos 2600 PMICs
 * (S2SE911/S2SE912) lack per-rail power meters. Because the counter measures the whole device,
 * curve savings are extracted from paired differences between Stock (A) and UV (B) segments ordered
 * as A-B-B-A, canceling linear thermal and battery drift.
 */
object DnaMath {

    /** Single sampler reading. Timestamp in us since segment start. */
    data class Sample(
        val tUs: Long,
        /** QH:QL as an unsigned 32-bit integer (0..2^32-1); null if the fuel gauge does not expose it. */
        val counter: Long?,
        /** Cell voltage (uV) from register 0x09. */
        val vcellUv: Int?,
        /** Raw driver current_now (uA, or mA depending on driver: see [BatteryMath.currentMa]; negative = discharging). */
        val currentRaw: Int?,
        /** GPU clock at sample time (kHz). */
        val gpuKhz: Int?,
        /** Driver battery voltage_now (uV) sampled when fuel gauge VCELL (0x09) is absent. */
        val vbatUv: Int? = null
    )

    /** Output of one sampler segment: start/end temperatures, samples, and optional CPU load % (`CB`/`CE`). */
    data class SegmentRaw(
        val tempStartMilliC: Int?,
        val tempEndMilliC: Int?,
        val samples: List<Sample>,
        /** Aggregate SoC CPU active percentage (0..100%) across the segment from `/proc/stat`, or null. */
        val cpuActivePct: Double? = null
    )

    /** MAX77775 VCELL: 78.125 uV per LSB. */
    const val VCELL_LSB_UV = 78.125

    /** Parsed MAX77775 fuel-gauge snapshot (`0x09` VCELL + `0x4d`/`0x4e` 32-bit `QH:QL`). */
    data class FgReading(val counter: Long?, val vcellUv: Int?)

    /** Parses `0x09:0x.... 0x4d:0x.... 0x4e:0x....` tokens shared by Silicon DNA and live Power Blocks. */
    fun parseFgTokens(tokens: Iterable<String>): FgReading {
        var qh: Int? = null
        var ql: Int? = null
        var vcell: Int? = null
        for (tok in tokens) {
            val sep = tok.indexOf(':')
            if (sep <= 0) continue
            val key = tok.substring(0, sep).lowercase()
            val value = tok.substring(sep + 1)
            when (key) {
                "0x09" -> vcell = hex16(value)?.let { (it * VCELL_LSB_UV).toInt() }
                "0x4d" -> qh = hex16(value)
                "0x4e" -> ql = hex16(value)
            }
        }
        val counter = if (qh != null && ql != null) (qh.toLong() shl 16) or ql.toLong() else null
        return FgReading(counter, vcell)
    }

    fun parseSegment(output: String): SegmentRaw {
        var tStart: Int? = null
        var tEnd: Int? = null
        var cpuStart: Pair<Long, Long>? = null
        var cpuEnd: Pair<Long, Long>? = null
        val samples = mutableListOf<Sample>()
        output.lineSequence().forEach { raw ->
            val parts = raw.trim().split(Regex("\\s+"))
            when (parts.firstOrNull()) {
                "B" -> tStart = parts.getOrNull(1)?.toIntOrNull()
                "E" -> tEnd = parts.getOrNull(1)?.toIntOrNull()
                "CB" -> cpuStart = parseCpuAggLine(parts)
                "CE" -> cpuEnd = parseCpuAggLine(parts)
                "S" -> parseSampleTokens(parts)?.let { samples += it }
            }
        }
        val cpuPct = if (cpuStart != null && cpuEnd != null) {
            val (b0, tot0) = cpuStart!!
            val (b1, tot1) = cpuEnd!!
            val dt = tot1 - tot0
            if (dt > 0L && b1 >= b0) ((b1 - b0) * 100.0 / dt).coerceIn(0.0, 100.0) else null
        } else null
        return SegmentRaw(tStart, tEnd, samples, cpuPct)
    }

    /** Parses `CB cpu u n s i io irq sirq steal ...` -> `(busy, total)`. */
    private fun parseCpuAggLine(parts: List<String>): Pair<Long, Long>? {
        val startIdx = if (parts.getOrNull(1)?.startsWith("cpu") == true) 2 else 1
        if (parts.size < startIdx + 7) return null
        val v = parts.drop(startIdx).map { it.toLongOrNull() ?: 0L }
        val busy = v[0] + v[1] + v[2] + v.getOrElse(5) { 0L } + v.getOrElse(6) { 0L } + v.getOrElse(7) { 0L }
        val idle = v[3] + v[4]
        return busy to (busy + idle)
    }

    private fun parseSampleTokens(parts: List<String>): Sample? {
        val t0 = parts.getOrNull(1)?.toLongOrNull() ?: return null
        val t1 = parts.getOrNull(2)?.toLongOrNull() ?: return null
        val tokens = parts.drop(3)
        val fg = parseFgTokens(tokens)
        var vbat: Int? = null
        var cur: Int? = null
        var gpu: Int? = null
        for (tok in tokens) {
            val sep = tok.indexOf(':')
            if (sep <= 0) continue
            val key = tok.substring(0, sep).lowercase()
            val value = tok.substring(sep + 1)
            when (key) {
                "c" -> cur = value.toIntOrNull()
                "v" -> vbat = value.toIntOrNull()?.takeIf { it > 1_000_000 }
                "f" -> gpu = value.toIntOrNull()
            }
        }
        // Register is sampled mid-read of fg_data; midpoint is the best timestamp estimate.
        return Sample((t0 + t1) / 2, fg.counter, fg.vcellUv, cur, gpu, vbat)
    }

    private fun hex16(s: String): Int? =
        s.removePrefix("0x").removePrefix("0X").toIntOrNull(16)?.takeIf { it in 0..0xFFFF }

    /** Signed difference between two 32-bit counter values, handling wrap-around. */
    fun counterDelta(from: Long, to: Long): Long {
        var d = (to - from) and 0xFFFF_FFFFL
        if (d >= 0x8000_0000L) d -= 0x1_0000_0000L
        return d
    }

    /**
     * QH and QL are read in two separate I2C transactions. If the counter updates between them and QL
     * wraps around, the combined reading jumps by +/-65536 counts. Adjacent samples (~70 ms apart) move
     * by at most a few thousand counts, so jumps of this size are always torn reads.
     */
    fun dropTornReads(samples: List<Sample>): List<Sample> {
        val withCounter = samples.filter { it.counter != null }
        if (withCounter.size < 3) return withCounter
        val keep = mutableListOf<Sample>()
        for (i in withCounter.indices) {
            val c = withCounter[i].counter!!
            val prev = withCounter.getOrNull(i - 1)?.counter
            val next = withCounter.getOrNull(i + 1)?.counter
            val badPrev = prev != null && abs(counterDelta(prev, c)) > TORN_THRESHOLD
            val badNext = next != null && abs(counterDelta(c, next)) > TORN_THRESHOLD
            // Isolated spike (differs from both neighbors) or endpoint differing from its sole neighbor.
            val torn = (badPrev && badNext) || (prev == null && badNext) || (next == null && badPrev)
            if (!torn) keep += withCounter[i]
        }
        return keep
    }

    private const val TORN_THRESHOLD = 30_000L

    /** Ordinary least-squares slope (y units per second), with t in us. */
    fun slopePerSecond(tUs: List<Long>, y: List<Double>): Double? {
        val n = tUs.size
        if (n < 3 || y.size != n) return null
        val t = tUs.map { it / 1_000_000.0 }
        val tm = t.average()
        val ym = y.average()
        var sxy = 0.0
        var sxx = 0.0
        for (i in 0 until n) {
            sxy += (t[i] - tm) * (y[i] - ym)
            sxx += (t[i] - tm) * (t[i] - tm)
        }
        return if (sxx > 0.0) sxy / sxx else null
    }

    /**
     * Extracts hardware transition edges from the fuel-gauge staircase (`clean[i].counter !=
     * clean[i-1].counter`), pairing each new cumulative count with the midpoint timestamp between
     * the last read of the previous step and the first read of the new step.
     *
     * Eliminates the ±1.5–3% plateau-phase slope bias caused by regressing over repeated stale
     * reads between MAX77775's 351.56 ms hardware integration ticks.
     */
    fun counterTransitions(samples: List<Sample>): List<Pair<Long, Long>> {
        val clean = dropTornReads(samples)
        if (clean.size < 2) return emptyList()
        val c0 = clean.first().counter!!
        val edges = ArrayList<Pair<Long, Long>>(clean.size / 3 + 2)
        for (i in 1 until clean.size) {
            val prev = clean[i - 1]
            val cur = clean[i]
            if (cur.counter != prev.counter) {
                val tEdge = (prev.tUs + cur.tUs) / 2L
                edges += tEdge to counterDelta(c0, cur.counter!!)
            }
        }
        return edges
    }

    /** Raw counter discharge rate (counts/s, positive while discharging since the counter counts down). */
    fun counterRatePerSecond(samples: List<Sample>): Double? {
        val clean = dropTornReads(samples)
        if (clean.size < MIN_COUNTER_SAMPLES) return null
        val edges = counterTransitions(clean)
        if (edges.size >= MIN_COUNTER_EDGES) {
            return slopePerSecond(edges.map { it.first }, edges.map { it.second.toDouble() })?.let { -it }
        }
        val c0 = clean.first().counter!!
        val y = clean.map { counterDelta(c0, it.counter!!).toDouble() }
        return slopePerSecond(clean.map { it.tUs }, y)?.let { -it }
    }

    /** Minimum samples required for linear regression (~1.5 s of data). */
    const val MIN_COUNTER_SAMPLES = 20

    /** Minimum hardware counter updates required to use phase-free transition-edge regression. */
    const val MIN_COUNTER_EDGES = 5

    enum class Source(val label: String) {
        COULOMB("contador de carga do fuel gauge"),
        SAMPLED("corrente amostrada do driver")
    }

    data class SegmentPower(val currentMa: Double, val voltageV: Double, val powerMw: Double, val source: Source)

    /** Mean segment voltage (V) from fuel gauge VCELL or per-sample voltage_now; null if absent. */
    fun meanVcellV(samples: List<Sample>): Double? =
        samples.mapNotNull { it.vcellUv ?: it.vbatUv }.takeIf { it.isNotEmpty() }?.average()?.div(1_000_000.0)

    /**
     * Mean driver current (mA, positive while discharging). Any single sample exceeding
     * [BatteryMath.UA_PROOF] in magnitude proves the series is in uA even on an mA driver.
     */
    fun meanDriverCurrentMa(samples: List<Sample>, rawInMa: Boolean = ChipProfiles.current.batteryCurrentMa): Double? {
        val raw = samples.mapNotNull { it.currentRaw }.takeIf { it.isNotEmpty() } ?: return null
        val inMa = rawInMa && raw.all { abs(it.toLong()) < BatteryMath.UA_PROOF }
        val mean = raw.average()
        return -(if (inMa) mean else mean / 1000.0)
    }

    /**
     * Mean segment power. Uses the coulomb counter when [lsbMah] is known; falls back to mean driver
     * current if unavailable or if too few counter samples exist.
     */
    fun segmentPower(
        samples: List<Sample>,
        lsbMah: Double?,
        fallbackVoltageV: Double?,
        rawInMa: Boolean = ChipProfiles.current.batteryCurrentMa
    ): SegmentPower? {
        val v = meanVcellV(samples) ?: fallbackVoltageV ?: return null
        if (lsbMah != null) {
            counterRatePerSecond(samples)?.let { rate ->
                val ma = rate * lsbMah * 3600.0
                return SegmentPower(ma, v, ma * v, Source.COULOMB)
            }
        }
        val raw = samples.mapNotNull { it.currentRaw }.takeIf { it.isNotEmpty() } ?: return null
        val inMa = rawInMa && raw.all { abs(it.toLong()) < BatteryMath.UA_PROOF }
        // Pair each current reading with its concurrent battery voltage when available so load-induced
        // voltage sag is captured accurately on fuel gauges without a hardware coulomb counter.
        val paired = samples.mapNotNull { s ->
            val c = s.currentRaw ?: return@mapNotNull null
            val vUv = s.vcellUv ?: s.vbatUv ?: return@mapNotNull null
            val iMa = -(if (inMa) c.toDouble() else c / 1000.0)
            iMa to (vUv / 1_000_000.0)
        }
        if (paired.size == raw.size) {
            val meanP = paired.map { (iMa, vV) -> iMa * vV }.average()
            val meanV = paired.map { it.second }.average()
            return SegmentPower(if (meanV > 0.0) meanP / meanV else 0.0, meanV, meanP, Source.SAMPLED)
        }
        val ma = -(if (inMa) raw.average() else raw.average() / 1000.0)
        return SegmentPower(ma, v, ma * v, Source.SAMPLED)
    }

    /**
     * Counter scale: the MAX77775 driver uses 0.5 mAh * multiplier * fg_resistor per QH count, and
     * QH:QL provides 65536x finer resolution. Multiplier (1 or 2) depends on PMIC revision and is not
     * exposed; fg_resistor comes from device tree. Picks the candidate matching driver current over
     * the same window (allows +/-30% since driver current is noisy).
     */
    fun pickLsbMah(rawRatePerSecond: Double, refCurrentMa: Double, fgResistor: Int?): Double? {
        if (rawRatePerSecond <= 0.0 || refCurrentMa <= 20.0) return null
        val implied = refCurrentMa / (rawRatePerSecond * 3600.0)
        val resistors = fgResistor?.let { listOf(it) } ?: listOf(1, 2, 5, 10)
        val candidates = resistors.flatMap { r -> listOf(1, 2).map { m -> 0.5 * m * r / 65536.0 } }
        val best = candidates.minByOrNull { abs(ln(it / implied)) } ?: return null
        return best.takeIf { abs(ln(it / implied)) <= ln(1.3) }
    }

    // --- Statistics ---

    data class Stats(val n: Int, val mean: Double, val sd: Double, val ci95: Double) {
        val low: Double get() = mean - ci95
        val high: Double get() = mean + ci95
    }

    private val T95 = doubleArrayOf(
        12.706, 4.303, 3.182, 2.776, 2.571, 2.447, 2.365, 2.306, 2.262, 2.228,
        2.201, 2.179, 2.160, 2.145, 2.131, 2.120, 2.110, 2.101, 2.093, 2.086,
        2.080, 2.074, 2.069, 2.064, 2.060, 2.056, 2.052, 2.048, 2.045, 2.042
    )

    /** Two-tailed Student's t critical value for 95% confidence. */
    fun tCritical95(df: Int): Double = when {
        df < 1 -> Double.NaN
        df <= T95.size -> T95[df - 1]
        else -> 1.96
    }

    fun stats(values: List<Double>): Stats {
        val n = values.size
        if (n == 0) return Stats(0, Double.NaN, Double.NaN, Double.NaN)
        val mean = values.average()
        if (n == 1) return Stats(1, mean, Double.NaN, Double.NaN)
        val sd = sqrt(values.sumOf { (it - mean) * (it - mean) } / (n - 1))
        return Stats(n, mean, sd, tCritical95(n - 1) * sd / sqrt(n.toDouble()))
    }

    /** Segment order: A-B-B-A blocks (false = Stock, true = UV). */
    fun abbaOrder(blocks: Int): List<Boolean> = List(blocks) { listOf(false, true, true, false) }.flatten()

    /** Saving for one A-B-B-A block (mW; positive = curve uses less power). Cancels linear drift. */
    fun blockSaving(a1: Double, b1: Double, b2: Double, a2: Double): Double = (a1 + a2) / 2.0 - (b1 + b2) / 2.0

    /**
     * Paired GPU die temperature delta for one A-B-B-A block (°C; negative = UV ran cooler than
     * stock). Symmetric A-B-B-A cancels linear chassis warming across the block.
     */
    fun blockTempDelta(a1: Double, b1: Double, b2: Double, a2: Double): Double = (b1 + b2) / 2.0 - (a1 + a2) / 2.0

    /**
     * Symmetric intra-block background-burst check: returns `true` if either identically-configured
     * pair (`|a1 - a2|` or `|b1 - b2|`) diverges by more than [maxAsymmetryPct] of the block mean.
     *
     * Completely neutral between Stock (A) and UV (B): rejects transient multi-watt Android/modem
     * background spikes (such as a +3 W startup burst hitting a single segment) without biasing the
     * Stock-vs-UV comparison.
     */
    fun isBurstContaminated(
        a1: Double,
        b1: Double,
        b2: Double,
        a2: Double,
        maxAsymmetryPct: Double = MAX_PAIR_ASYMMETRY_PCT
    ): Boolean {
        val mean = (a1 + b1 + b2 + a2) / 4.0
        if (!mean.isFinite() || mean <= 0.0) return true
        return abs(a1 - a2) / mean > maxAsymmetryPct || abs(b1 - b2) / mean > maxAsymmetryPct
    }

    /** Max allowed relative spread between identical halves (`A1 vs A2` or `B1 vs B2`) of an A-B-B-A block. */
    const val MAX_PAIR_ASYMMETRY_PCT = 0.15

    enum class Verdict { SAVES, NO_DIFFERENCE, COSTS_MORE, INCONCLUSIVE, UNSTABLE }

    /** Minimum valid blocks needed to reach a verdict. */
    const val MIN_BLOCKS = 3

    fun verdict(s: Stats, uvRenderErrors: Long): Verdict = when {
        uvRenderErrors > 0 -> Verdict.UNSTABLE
        s.n < MIN_BLOCKS || s.ci95.isNaN() -> Verdict.INCONCLUSIVE
        s.low > 0.0 -> Verdict.SAVES
        s.high < 0.0 -> Verdict.COSTS_MORE
        else -> Verdict.NO_DIFFERENCE
    }

    /** Proportional safe clock band for automatic Silicon DNA selection (works across 980..1300 MHz SoCs). */
    const val LOCK_MIN_FRAC = 0.45
    const val LOCK_MAX_FRAC = 0.82

    /** Legacy absolute bounds kept for reference and unit tests (corresponds to Exynos 2600's 980 MHz range). */
    const val LOCK_MIN_KHZ = 400_000
    const val LOCK_MAX_KHZ = 800_000

    /** Upper safe clock (kHz) above which sustained heavy 3D is likely to trigger SIOP/TMU throttling. */
    fun safeMaxKhz(maxKhz: Int): Int = (maxKhz * LOCK_MAX_FRAC).toInt()

    /** True when [khz] sits above the sustained-load safe band for a GPU topping out at [maxKhz]. */
    fun isHighClock(khz: Int, maxKhz: Int): Boolean = maxKhz > 0 && khz > safeMaxKhz(maxKhz)

    /** One GPU clock lowered by the saved curve and eligible for Silicon DNA testing. */
    data class ClockOption(
        /** Matching index in `g3d` fvmap when exact, or `-1` when interpolated between neighboring fvmap points (e.g. E2400). */
        val index: Int,
        val khz: Int,
        val origUv: Int,
        val uvUv: Int,
        val dropSteps: Int,
        val recommended: Boolean = false
    ) {
        val mhz: Int get() = khz / 1000
        val dropMv: Double get() = (origUv - uvUv) / 1000.0
    }

    /**
     * All GPU driver clocks lowered by the curve (`uvUv < origUv`, interpolated via [PowerMath.interpCeil]
     * exactly like the kernel driver so Exynos 2400 / 1580 intermediate clocks are included cleanly),
     * sorted from highest to lowest clock, marking the recommended safe-band peak-gain clock.
     */
    fun clockOptions(g3d: List<FvPoint>, steps: List<Int>, availableKhz: Set<Int>): List<ClockOption> {
        if (g3d.isEmpty() || steps.size != g3d.size) return emptyList()
        val origPairs = g3d.map { it.rateKhz to it.origUv }
        val uvPairs = g3d.indices.map { i ->
            val p = g3d[i]
            val target = (p.origUv + steps[i] * HardwareSpec.STEP_UV).coerceAtLeast(HardwareSpec.FLOOR_UV)
            p.rateKhz to target
        }
        val exactIdxByKhz = g3d.indices.associateBy { g3d[it].rateKhz }
        val driverClocks = if (availableKhz.isNotEmpty()) {
            availableKhz.sortedDescending()
        } else {
            g3d.map { it.rateKhz }.distinct().sortedDescending()
        }
        val rawOpts = driverClocks.mapNotNull { khz ->
            val origUv = PowerMath.interpCeil(origPairs, khz) ?: return@mapNotNull null
            val uvUv = PowerMath.interpCeil(uvPairs, khz) ?: return@mapNotNull null
            if (uvUv >= origUv) return@mapNotNull null
            val exactIdx = exactIdxByKhz[khz] ?: -1
            val dropSteps = if (exactIdx >= 0) {
                steps[exactIdx]
            } else {
                -((origUv - uvUv) / HardwareSpec.STEP_UV).coerceAtLeast(1)
            }
            ClockOption(
                index = exactIdx,
                khz = khz,
                origUv = origUv,
                uvUv = uvUv,
                dropSteps = dropSteps
            )
        }
        if (rawOpts.isEmpty()) return emptyList()

        val maxKhz = maxOf(
            g3d.maxOf { it.rateKhz },
            availableKhz.maxOrNull() ?: 0
        )
        val minBand = (maxKhz * LOCK_MIN_FRAC).toInt()
        val maxBand = safeMaxKhz(maxKhz)
        fun gain(o: ClockOption): Double {
            val orig = o.origUv / 1e6
            val target = o.uvUv / 1e6
            return o.khz * (orig * orig - target * target)
        }
        val preferred = rawOpts.filter { it.khz in minBand..maxBand && it.khz < maxKhz }
        val bestKhz = (preferred.ifEmpty { rawOpts }).maxByOrNull(::gain)?.khz
        return rawOpts.map { it.copy(recommended = it.khz == bestKhz) }
    }

    /**
     * Test lock level index in [g3d] when an exact fvmap level qualifies (legacy index-based API).
     * Prefer [resolveLockTarget] so interpolated driver clocks (Exynos 2400 / 1580) are supported.
     */
    fun chooseLockLevel(g3d: List<FvPoint>, steps: List<Int>, availableKhz: Set<Int>): Int? {
        val opts = clockOptions(g3d, steps, availableKhz)
        val rec = opts.firstOrNull { it.recommended } ?: return null
        if (rec.index >= 0) return rec.index
        return opts.firstOrNull { it.index >= 0 }?.index
    }

    /** Builds selectable DNA clock options from cached stock G3D + `curva.txt` for the UI picker. */
    fun clockOptionsFromCurve(
        factoryG3d: List<FvPoint>,
        curva: List<CurvaPoint>,
        availableKhz: Set<Int>
    ): List<ClockOption> {
        if (factoryG3d.isEmpty() || curva.isEmpty()) return emptyList()
        val g3d = factoryG3d.sortedBy { it.index }
        val byIdx = curva.associateBy { it.index }
        val steps = g3d.map { p ->
            val target = byIdx[p.index]?.targetUv ?: p.origUv
            if (target >= p.origUv) 0
            else {
                val floorMax = ((p.origUv - HardwareSpec.FLOOR_UV) / HardwareSpec.STEP_UV).coerceAtLeast(0)
                val drop = ((p.origUv - target) / HardwareSpec.STEP_UV).coerceIn(0, minOf(HardwareSpec.MAX_GPU_DROP_STEPS, floorMax))
                -drop
            }
        }
        return clockOptions(g3d, steps, availableKhz)
    }

    /**
     * Resolves the target [ClockOption] for [requestedKhz] (`null` = automatic recommended clock),
     * supporting both exact fvmap clocks (E2600/E1480) and interpolated driver clocks (E2400/E1580).
     */
    fun resolveLockTarget(
        g3d: List<FvPoint>,
        steps: List<Int>,
        availableKhz: Set<Int>,
        requestedKhz: Int?
    ): ClockOption? {
        val opts = clockOptions(g3d, steps, availableKhz)
        if (opts.isEmpty()) return null
        return if (requestedKhz == null) {
            opts.firstOrNull { it.recommended } ?: opts.first()
        } else {
            opts.firstOrNull { it.khz == requestedKhz }
        }
    }

    /**
     * Resolves the lock index in [g3d] for [requestedKhz] (`null` = automatic [chooseLockLevel]).
     * Returns `null` if the requested clock is not lowered by the curve or not exposed by the driver.
     */
    fun resolveLockLevel(
        g3d: List<FvPoint>,
        steps: List<Int>,
        availableKhz: Set<Int>,
        requestedKhz: Int?
    ): Int? {
        val target = resolveLockTarget(g3d, steps, availableKhz, requestedKhz) ?: return null
        return target.index.takeIf { it >= 0 }
    }

    /** Neighboring level used to force a voltage transition (new voltage only applies on DVFS change). */
    fun neighborKhz(lockKhz: Int, availableKhz: List<Int>): Int? {
        val sorted = availableKhz.distinct().sorted()
        val i = sorted.indexOf(lockKhz)
        if (i < 0) return null
        return sorted.getOrNull(i - 1) ?: sorted.getOrNull(i + 1)
    }

    /**
     * Selects up to 3 representative lowered GPU clocks (High / Mid / Low) for Silicon DNA's
     * multi-clock Efficiency Map, sorted descending (`High -> Mid -> Low`) so the hottest top
     * clock runs first while the chassis is cold, followed by adaptive cooldowns into mid and low.
     */
    fun pickEfficiencyMapClocks(options: List<ClockOption>): List<ClockOption> {
        if (options.size <= 3) return options.sortedByDescending { it.khz }
        val desc = options.sortedByDescending { it.khz }
        val maxKhz = desc.first().khz
        val high = desc.first()
        val mid = desc.firstOrNull { it.recommended && it.khz != high.khz }
            ?: desc[desc.size / 2]
        val lowFloor = (maxKhz * 0.35).toInt()
        val lowCandidates = desc.filter { it.khz < mid.khz }
        val low = lowCandidates.lastOrNull { it.khz >= lowFloor }
            ?: lowCandidates.lastOrNull()
            ?: desc.last()
        return listOf(high, mid, low).distinctBy { it.khz }.sortedByDescending { it.khz }
    }
}
