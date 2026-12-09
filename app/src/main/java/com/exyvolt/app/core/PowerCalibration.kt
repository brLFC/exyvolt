package com.exyvolt.app.core

import androidx.compose.runtime.Immutable
import kotlin.math.sqrt

/**
 * Power model calibration against the battery coulomb counter.
 *
 * The Exynos Profiler model sums a dynamic term (coef * F * V^2) and a static leakage term
 * (coef * ASV-group ratio * V^2 * T^2/70^2). Measured on S947B against the fuel gauge coulomb
 * counter with each block locked at two clocks across A-B-B-A load blocks:
 *  - kernel static leakage is far above reality: a two-term fit yields a leakage factor compatible
 *    with zero across all blocks (GPU 0.04 +/- 0.23; Prime 0.09 +/- 0.31). Kernel units are meant
 *    for relative clock comparison, not absolute mW;
 *  - dynamic power alone, scaled by one factor per block, reproduces battery delta at both clocks
 *    within measurement noise (GPU -2.5% and +0.2%; Prime -4.6% and +1.3%).
 * The app therefore never adds kernel static leakage (even uncalibrated, it exceeded 10 W on Prime
 * alone), and calibration measures one dynamic scaling factor per CPU block. Each factor includes
 * regulator losses, cache, and bus power that scale with the workload: total battery cost of the block.
 */
@Immutable
data class CalSegment(
    val block: Int,
    val loaded: Boolean,
    /** Battery power during the segment (mW, coulomb counter). */
    val batteryMw: Double,
    /** Raw uncalibrated dynamic model power per domain over the same window (model mW). */
    val dynMw: Map<String, Double>
)

@Immutable
data class CalFactor(
    val domain: String,
    /** Dynamic model scaling factor. */
    val factor: Double,
    /** 95% confidence interval half-width (NaN with a single block). */
    val ci95: Double,
    val blocks: Int,
    /** Per-block means: battery rise and predicted block dynamic rise. */
    val deltaBatteryMw: Double,
    val deltaModelMw: Double
)

@Immutable
data class PowerCal(
    val factors: List<CalFactor>,
    val stampMs: Long,
    val kernel: String,
    val source: DnaMath.Source = DnaMath.Source.COULOMB
) {
    val map: Map<String, Double> get() = factors.associate { it.domain to it.factor }
}

object PowerCalibration {
    /** Below this threshold the load barely registers in the model and the factor becomes noise. */
    const val MIN_DELTA_MODEL_MW = 25.0
    const val MIN_BLOCKS = 3

    /**
     * Values outside this range indicate measurement interference (charger, background load) rather
     * than calibration. Measured factors fell within 0.37..1.45; above 2.5 the kernel dynamic model
     * would be off by more than 2.5x.
     */
    const val FACTOR_MIN = 0.1
    const val FACTOR_MAX = 2.5

    /**
     * Factor for [domain] when only it is loaded. Per A-B-B-A block:
     * k = (delta battery - sum(delta other domains * their factor)) / delta target domain.
     * Other domains use [known] (1.0 if not yet calibrated) because launching the load also wakes
     * helper cores (sampler, shell), which should not be charged to the tested block.
     */
    fun factor(domain: String, segments: List<CalSegment>, known: Map<String, Double> = emptyMap()): CalFactor? {
        val perBlock = blockDeltas(domain, segments, known)
        if (perBlock.size < MIN_BLOCKS) return null
        val st = DnaMath.stats(perBlock.map { it.factor })
        return CalFactor(domain, st.mean, st.ci95, st.n, perBlock.map { it.deltaBatteryMw }.average(), perBlock.map { it.deltaModelMw }.average())
    }

    @Immutable
    data class BlockDelta(val block: Int, val factor: Double, val deltaBatteryMw: Double, val deltaModelMw: Double)

    /** Per A-B-B-A block factor (spread across blocks gauges measurement reliability). */
    fun blockDeltas(domain: String, segments: List<CalSegment>, known: Map<String, Double> = emptyMap()): List<BlockDelta> =
        segments.groupBy { it.block }.toSortedMap().mapNotNull { (block, seg) ->
            val a = seg.filter { !it.loaded }
            val b = seg.filter { it.loaded }
            if (a.isEmpty() || b.isEmpty()) return@mapNotNull null
            // Symmetric intra-block burst guard: drop blocks hit by an external multi-watt spike.
            if (a.size == 2 && b.size == 2 &&
                DnaMath.isBurstContaminated(a[0].batteryMw, b[0].batteryMw, b[1].batteryMw, a[1].batteryMw, maxAsymmetryPct = 0.20)
            ) {
                return@mapNotNull null
            }
            fun delta(f: (CalSegment) -> Double) = b.map(f).average() - a.map(f).average()
            val dTarget = delta { it.dynMw[domain] ?: 0.0 }
            if (dTarget < MIN_DELTA_MODEL_MW) return@mapNotNull null
            val dBattery = delta { it.batteryMw }
            val others = seg.flatMap { it.dynMw.keys }.toSet() - domain
            val dOthers = others.sumOf { o -> delta { it.dynMw[o] ?: 0.0 } * (known[o] ?: 1.0) }
            BlockDelta(block, (dBattery - dOthers) / dTarget, dBattery, dTarget)
        }

    /**
     * Solves factors for all domains from measured conditions (loaded domain -> segments).
     * Each domain subtracts others using already-solved factors; three iterations suffice since
     * cross-terms are small. Only plausible factors are kept.
     */
    fun solve(conditions: List<Pair<String, List<CalSegment>>>): List<CalFactor> {
        var known = emptyMap<String, Double>()
        var result = emptyList<CalFactor>()
        repeat(3) {
            result = conditions.mapNotNull { (dom, segs) -> factor(dom, segs, known - dom) }
                .groupBy { it.domain }.mapNotNull { (_, l) -> combine(l) }
                .filter(::plausible)
            known = result.associate { it.domain to it.factor }
        }
        return result
    }

    /** Combines multiple measurements of the same block (different clocks) via inverse-variance weighting. */
    fun combine(parts: List<CalFactor>): CalFactor? {
        val ok = parts.filter { it.factor.isFinite() }
        if (ok.isEmpty()) return null
        if (ok.size == 1) return ok.first()
        val inv = ok.map { f -> f.ci95.takeIf { it.isFinite() && it > 0.0 }?.let { 1.0 / (it * it) } }
        val weighted = inv.all { it != null }
        val w = if (weighted) inv.map { it!! } else ok.map { 1.0 }
        val sw = w.sum()
        return CalFactor(
            domain = ok.first().domain,
            factor = ok.indices.sumOf { ok[it].factor * w[it] } / sw,
            ci95 = if (weighted) 1.0 / sqrt(sw) else Double.NaN,
            blocks = ok.sumOf { it.blocks },
            deltaBatteryMw = ok.map { it.deltaBatteryMw }.average(),
            deltaModelMw = ok.map { it.deltaModelMw }.average()
        )
    }

    /**
     * Within range and distinguishable from zero: a 95% CI wider than the factor itself is noise
     * (background activity on little cores), so the block falls back to the kernel estimate.
     */
    fun plausible(f: CalFactor): Boolean = f.factor in FACTOR_MIN..FACTOR_MAX && !(f.ci95 > f.factor)

    /** Applies calibration factors so each calibrated block reflects its battery cost. */
    fun apply(pb: PowerBreakdown, factors: Map<String, Double>): PowerBreakdown {
        if (factors.isEmpty()) return pb
        return pb.copy(
            blocks = pb.blocks.map { b -> factors[b.domain]?.let { b.calibrated(it) } ?: b },
            calibrated = pb.blocks.map { it.domain }.filter { it in factors }.toSet()
        )
    }

    fun encode(cal: PowerCal): String = "1|${cal.stampMs}|${cal.kernel}|" + cal.factors.joinToString(";") { f ->
        listOf(f.domain, f.factor, f.ci95, f.blocks, f.deltaBatteryMw, f.deltaModelMw).joinToString(",")
    } + "|${cal.source.name}"

    /**
     * Saved calibrations from earlier builds may contain a G3D factor measured with a light 3D scene
     * (0.2-0.4x); it is dropped here because GPU load is now reconciled against the battery via
     * [SocAttribution], while CPU cluster factors remain valid.
     */
    fun decode(text: String?): PowerCal? {
        val p = text?.split('|') ?: return null
        if ((p.size != 4 && p.size != 5) || p[0] != "1") return null
        val stamp = p[1].toLongOrNull() ?: return null
        val source = p.getOrNull(4)?.let { name -> DnaMath.Source.entries.firstOrNull { it.name == name } }
            ?: DnaMath.Source.COULOMB
        val factors = p[3].split(';').mapNotNull { item ->
            val v = item.split(',')
            if (v.size != 6 || v[0] == "G3D") return@mapNotNull null
            val k = v[1].toDoubleOrNull() ?: return@mapNotNull null
            CalFactor(v[0], k, v[2].toDoubleOrNull() ?: Double.NaN, v[3].toIntOrNull() ?: 0,
                v[4].toDoubleOrNull() ?: Double.NaN, v[5].toDoubleOrNull() ?: Double.NaN).takeIf(::plausible)
        }
        return if (factors.isEmpty()) null else PowerCal(factors, stamp, p[2], source)
    }
}
