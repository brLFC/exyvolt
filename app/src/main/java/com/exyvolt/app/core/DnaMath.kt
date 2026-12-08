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

    /** Output of one sampler segment: start/end temperatures and samples. */
    data class SegmentRaw(val tempStartMilliC: Int?, val tempEndMilliC: Int?, val samples: List<Sample>)

    /** MAX77775 VCELL: 78.125 uV per LSB. */
    const val VCELL_LSB_UV = 78.125

    fun parseSegment(output: String): SegmentRaw {
        var tStart: Int? = null
        var tEnd: Int? = null
        val samples = mutableListOf<Sample>()
        output.lineSequence().forEach { raw ->
            val parts = raw.trim().split(Regex("\\s+"))
            when (parts.firstOrNull()) {
                "B" -> tStart = parts.getOrNull(1)?.toIntOrNull()
                "E" -> tEnd = parts.getOrNull(1)?.toIntOrNull()
                "S" -> parseSampleTokens(parts)?.let { samples += it }
            }
        }
        return SegmentRaw(tStart, tEnd, samples)
    }

    private fun parseSampleTokens(parts: List<String>): Sample? {
        val t0 = parts.getOrNull(1)?.toLongOrNull() ?: return null
        val t1 = parts.getOrNull(2)?.toLongOrNull() ?: return null
        var qh: Int? = null
        var ql: Int? = null
        var vcell: Int? = null
        var vbat: Int? = null
        var cur: Int? = null
        var gpu: Int? = null
        for (tok in parts.drop(3)) {
            val sep = tok.indexOf(':')
            if (sep <= 0) continue
            val key = tok.substring(0, sep).lowercase()
            val value = tok.substring(sep + 1)
            when (key) {
                "0x09" -> vcell = hex16(value)?.let { (it * VCELL_LSB_UV).toInt() }
                "0x4d" -> qh = hex16(value)
                "0x4e" -> ql = hex16(value)
                "c" -> cur = value.toIntOrNull()
                "v" -> vbat = value.toIntOrNull()?.takeIf { it > 1_000_000 }
                "f" -> gpu = value.toIntOrNull()
            }
        }
        val counter = if (qh != null && ql != null) (qh.toLong() shl 16) or ql.toLong() else null
        // Register is sampled mid-read of fg_data; midpoint is the best timestamp estimate.
        return Sample((t0 + t1) / 2, counter, vcell, cur, gpu, vbat)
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

    /** Raw counter discharge rate (counts/s, positive while discharging since the counter counts down). */
    fun counterRatePerSecond(samples: List<Sample>): Double? {
        val clean = dropTornReads(samples)
        if (clean.size < MIN_COUNTER_SAMPLES) return null
        val c0 = clean.first().counter!!
        val y = clean.map { counterDelta(c0, it.counter!!).toDouble() }
        return slopePerSecond(clean.map { it.tUs }, y)?.let { -it }
    }

    /** Minimum samples required for linear regression (~1.5 s of data). */
    const val MIN_COUNTER_SAMPLES = 20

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

    /**
     * Test lock level: where the curve yields the largest dynamic power saving (~ f*V^2) among levels
     * actually lowered by the curve. Avoids top clocks that heat up and throttle mid-run, and very low
     * clocks where savings get buried in noise. Returns an index into [g3d] or null if none qualify.
     */
    fun chooseLockLevel(g3d: List<FvPoint>, steps: List<Int>, availableKhz: Set<Int>): Int? {
        if (g3d.isEmpty() || steps.size != g3d.size) return null
        val candidates = g3d.indices.filter { i ->
            steps[i] < 0 && (availableKhz.isEmpty() || g3d[i].rateKhz in availableKhz)
        }
        if (candidates.isEmpty()) return null
        fun gain(i: Int): Double {
            val p = g3d[i]
            val orig = p.origUv / 1e6
            val target = (p.origUv + steps[i] * HardwareSpec.STEP_UV) / 1e6
            return p.rateKhz * (orig * orig - target * target)
        }
        val maxKhz = g3d.maxOf { it.rateKhz }
        val preferred = candidates.filter { g3d[it].rateKhz in LOCK_MIN_KHZ..LOCK_MAX_KHZ && g3d[it].rateKhz < maxKhz }
        return (preferred.ifEmpty { candidates }).maxByOrNull { gain(it) }
    }

    const val LOCK_MIN_KHZ = 400_000
    const val LOCK_MAX_KHZ = 800_000

    /** Neighboring level used to force a voltage transition (new voltage only applies on DVFS change). */
    fun neighborKhz(lockKhz: Int, availableKhz: List<Int>): Int? {
        val sorted = availableKhz.distinct().sorted()
        val i = sorted.indexOf(lockKhz)
        if (i < 0) return null
        return sorted.getOrNull(i - 1) ?: sorted.getOrNull(i + 1)
    }
}
