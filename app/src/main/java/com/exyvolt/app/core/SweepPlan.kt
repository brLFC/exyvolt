package com.exyvolt.app.core

import kotlin.math.min

/** One GPU clock tested during Auto-Sweep Phase 1 and the fvmap points governing its voltage. */
data class SweepTarget(
    val khz: Int,
    /** Transition clock visited before testing in Phase 1 so the new voltage takes effect. */
    val altKhz: Int,
    /** Same transition clock for Phase 2 (full-curve 3D validation). */
    val validationAltKhz: Int,
    /** fvmap indices lowered together during test: single point (exact clock) or both neighbors (interpolated). */
    val points: List<Int>,
    /** Stock voltage at this clock (uV): exact point voltage or interpolated from neighbors. */
    val stockUv: Int,
    /** Safety steps backed off from the last passing step: 0 where CLDVFS drops throughput first, 2 elsewhere. */
    val margin: Int,
    /** Whether to compare throughput against stock baseline (CLDVFS detection). */
    val ratioCheck: Boolean,
    val maxSteps: Int
) {
    val mhz: Int get() = khz / 1000
}

/**
 * Auto-Sweep plan for a chip's stock G3D table: which clocks to test, which fvmap points to lower
 * per step, and how to turn per-clock passing steps into the final curve (uV per fvmap point).
 */
sealed class SweepPlan(
    /** Stock G3D table ordered by index (0 = highest clock). */
    val g3d: List<FvPoint>,
    val targets: List<SweepTarget>
) {
    val levels: Int get() = g3d.size
    /** Dynamic per-chip GPU voltage floor (uV) derived from [g3d] factory Vmin. */
    val gpuFloorUv: Int = HardwareSpec.gpuFloorUv(g3d)

    /** te_curve g3d= vector for testing [t] at [st] steps below stock. */
    fun testVector(t: SweepTarget, st: Int): List<Int> = List(levels) { if (it in t.points) -st else 0 }

    /** Computes final curve (uV per point) from per-clock passing steps (kHz -> steps below stock). */
    abstract fun solve(limits: Map<Int, Int>): List<Int>

    /** te_curve g3d= step vector for [targetsUv]. */
    fun steps(targetsUv: List<Int>): List<Int> = g3d.mapIndexed { i, p ->
        -((p.origUv - targetsUv[i]) / HardwareSpec.STEP_UV).coerceIn(0, HardwareSpec.MAX_GPU_DROP_STEPS)
    }

    /** Voltage at [t] under [targetsUv], using the driver's boot OPP interpolation rule. */
    fun voltageAt(t: SweepTarget, targetsUv: List<Int>): Int =
        PowerMath.interpCeil(g3d.mapIndexed { i, p -> p.rateKhz to targetsUv[i] }, t.khz) ?: t.stockUv

    /** Maximum step drop applied by [targetsUv] among the points defining [t]. */
    fun appliedDrop(t: SweepTarget, targetsUv: List<Int>): Int =
        t.points.maxOf { (g3d[it].origUv - targetsUv[it]) / HardwareSpec.STEP_UV }

    /** Serializes [targetsUv] to curva.txt: Auto-Sweep header, stock fingerprint, and one line per level. */
    fun curvaText(version: String, targetsUv: List<Int>): String = buildString {
        appendLine("# Curva gerada pelo Auto-Sweep ExyVolt v$version")
        // Bind the curve to this chip's stock fvmap so another device refuses it.
        FvmapMath.fingerprintHeader(g3d).takeIf { it.isNotEmpty() }?.let { appendLine(it) }
        g3d.forEachIndexed { i, p -> appendLine("$i ${p.rateKhz / 1000} ${targetsUv[i]}") }
    }

    /**
     * Exynos 2600: tested fvmap points match driver clocks. Each point is tested alone at its clock;
     * indices 10..12 inherit index 9 (461 MHz) and 14 inherits 13 (226 MHz), capped at stock.
     */
    class PointSweep(g3d: List<FvPoint>, targets: List<SweepTarget>, private val derived: Map<Int, Int>) : SweepPlan(g3d, targets) {
        override fun solve(limits: Map<Int, Int>): List<Int> {
            val out = g3d.map { it.origUv }.toMutableList()
            targets.forEach { t ->
                val idx = t.points.single()
                val floorSteps = ((g3d[idx].origUv - gpuFloorUv) / HardwareSpec.STEP_UV).coerceAtLeast(0)
                val drop = (limits[t.khz] ?: 0).coerceIn(0, minOf(HardwareSpec.MAX_GPU_DROP_STEPS, floorSteps))
                out[idx] = (g3d[idx].origUv - drop * HardwareSpec.STEP_UV).coerceAtLeast(gpuFloorUv)
            }
            derived.forEach { (i, from) -> out[i] = minOf(g3d[i].origUv, out[from]).coerceAtLeast(gpuFloorUv) }
            // Bottom-up pass: higher clocks never drop below lower clocks where stock was descending
            // (matches SegmentSweep and prevents V/F inversions across interpolated intermediate clocks).
            for (i in levels - 2 downTo 0) {
                if (g3d[i].origUv >= g3d[i + 1].origUv && out[i] < out[i + 1]) {
                    out[i] = out[i + 1]
                }
            }
            return out
        }
    }

    /**
     * Chips whose fvmap points do not all match driver clocks (Exynos 2400 / 1580): tests each driver
     * clock. When a clock falls between two points, both are lowered together so voltage drops exactly
     * one step per iteration whether firmware interpolates or picks the upper point. Each point's final
     * drop is the minimum passing drop across all clocks depending on it, keeping voltage monotonic
     * where stock was monotonic. Unused points stay at stock.
     */
    class SegmentSweep(g3d: List<FvPoint>, targets: List<SweepTarget>) : SweepPlan(g3d, targets) {
        override fun solve(limits: Map<Int, Int>): List<Int> {
            val drop = IntArray(levels)
            for (p in 0 until levels) {
                val users = targets.filter { p in it.points }
                if (users.isEmpty()) continue
                val floorSteps = ((g3d[p].origUv - gpuFloorUv) / HardwareSpec.STEP_UV).coerceAtLeast(0)
                drop[p] = users.minOf { limits[it.khz] ?: 0 }.coerceIn(0, min(HardwareSpec.MAX_GPU_DROP_STEPS, floorSteps))
            }
            // Bottom-up pass: higher clocks never drop below lower clocks where stock was descending.
            for (i in levels - 2 downTo 0) {
                val gapUv = g3d[i].origUv - g3d[i + 1].origUv
                if (gapUv < 0) continue
                drop[i] = min(drop[i], drop[i + 1] + gapUv / HardwareSpec.STEP_UV)
            }
            return List(levels) { g3d[it].origUv - drop[it] * HardwareSpec.STEP_UV }
        }
    }

    companion object {
        /** Max UV steps probed per clock in Phase 1. */
        const val MAX_SWEEP_STEPS = 12

        /** Safety steps backed off when CLDVFS did not stop a clock before the limit or fault cliff. */
        const val NON_CLDVFS_MARGIN = 2

        /** Effective Phase 1 margin: 0 only when CLDVFS actually engaged, otherwise at least [NON_CLDVFS_MARGIN]. */
        fun effectiveMargin(target: SweepTarget, stoppedByCldvfs: Boolean): Int =
            if (target.margin == 0 && !stoppedByCldvfs) NON_CLDVFS_MARGIN else target.margin

        /** G3D indices probed on 2600. Derived points: 10..12 from 461 MHz (9), 14 from 226 MHz (13). */
        val POINT_SWEEP_INDICES = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 13)
        private val POINT_SWEEP_DERIVED = mapOf(10 to 9, 11 to 9, 12 to 9, 14 to 13)

        private fun maxSteps(uvs: List<Int>, floorUv: Int): Int =
            uvs.minOf { (it - floorUv) / HardwareSpec.STEP_UV }.coerceIn(0, MAX_SWEEP_STEPS)

        /**
         * Builds the sweep plan for [stock] (stock G3D fvmap) on [profile]. Clocks come from the
         * profile; [available] are the clocks currently exposed by the driver (empty if unreadable)
         * and every planned clock must exist in it.
         */
        fun forChip(profile: ChipProfile, stock: List<FvPoint>, available: List<Int> = emptyList()): SweepPlan {
            val g3d = stock.sortedBy { it.index }
            coreRequire(
                g3d.size == profile.gpuLevels && g3d.map { it.index } == (0 until profile.gpuLevels).toList(),
                uiText = { CoreText.Res(CoreTextKey.SWEEP_PLAN_UNEXPECTED_TABLE, g3d.size, profile.name, profile.gpuLevels) },
                debugMessage = { "Tabela G3D inesperada (${g3d.size} pontos; o ${profile.name} tem ${profile.gpuLevels})." }
            )
            val clocks = profile.gpuFreqsKhz.sorted()
            val plan = if (profile.autoSweepPointwise) pointPlan(g3d, clocks) else segmentPlan(g3d, clocks)
            if (available.isNotEmpty()) {
                val missing = plan.targets.flatMap { listOf(it.khz, it.altKhz, it.validationAltKhz) }.distinct().filter { it !in available }
                val missingLabel = missing.sorted().joinToString { "${it / 1000} MHz" }
                coreRequire(
                    missing.isEmpty(),
                    uiText = { CoreText.Res(CoreTextKey.SWEEP_PLAN_MISSING_CLOCKS, missingLabel) },
                    debugMessage = { "O driver da GPU não oferece $missingLabel: o firmware mudou os clocks. Gere o log de suporte." }
                )
            }
            return plan
        }

        private fun pointPlan(g3d: List<FvPoint>, clocks: List<Int>): SweepPlan {
            val lowest = clocks.first()
            val highest = clocks.last()
            val floorUv = HardwareSpec.gpuFloorUv(g3d)
            val targets = POINT_SWEEP_INDICES.map { idx ->
                val pt = g3d[idx]
                val khz = pt.rateKhz
                coreRequire(
                    khz in clocks,
                    uiText = { CoreText.Res(CoreTextKey.SWEEP_PLAN_NON_DRIVER_CLOCK, idx, khz / 1000) },
                    debugMessage = { "Ponto G3D $idx (${khz / 1000} MHz) não é clock do driver." }
                )
                val loop = khz / 1000 >= 509
                SweepTarget(
                    khz = khz,
                    altKhz = when (khz) {
                        highest -> clocks[clocks.size - 3]
                        lowest -> clocks[2]
                        else -> lowest
                    },
                    validationAltKhz = if (khz == lowest) clocks[2] else lowest,
                    points = listOf(idx),
                    stockUv = pt.origUv,
                    margin = if (loop) 0 else 2,
                    ratioCheck = loop,
                    maxSteps = maxSteps(listOf(pt.origUv), floorUv)
                )
            }
            return PointSweep(g3d, targets, POINT_SWEEP_DERIVED)
        }

        /** fvmap indices defining voltage at [khz]: exact match or both neighbors; null if outside table. */
        internal fun definingPoints(g3d: List<FvPoint>, khz: Int): List<Int>? {
            g3d.firstOrNull { it.rateKhz == khz }?.let { return listOf(it.index) }
            val upper = g3d.lastOrNull { it.rateKhz > khz } ?: return null
            val lower = g3d.firstOrNull { it.rateKhz < khz && it.index > upper.index } ?: return null
            return listOf(upper.index, lower.index)
        }

        private fun segmentPlan(g3d: List<FvPoint>, clocks: List<Int>): SweepPlan {
            val defs = clocks.associateWith { definingPoints(g3d, it) }
            val floorUv = HardwareSpec.gpuFloorUv(g3d)
            val targets = clocks.filter { defs[it] != null }.sortedDescending().map { khz ->
                val pts = defs.getValue(khz)!!
                // Transition through the lowest clock whose voltage does not depend on the lowered points.
                val alt = clocks.firstOrNull { c -> c != khz && defs[c]?.none { it in pts } == true }
                    ?: error("Sem clock de troca para ${khz / 1000} MHz.")
                SweepTarget(
                    khz = khz,
                    altKhz = alt,
                    validationAltKhz = alt,
                    points = pts,
                    stockUv = PowerMath.interpCeil(g3d.map { it.rateKhz to it.origUv }, khz) ?: g3d[pts.first()].origUv,
                    // No known CLDVFS threshold on this chip: check throughput at every clock and keep 2 steps margin.
                    margin = 2,
                    ratioCheck = true,
                    maxSteps = maxSteps(pts.map { g3d[it].origUv }, floorUv)
                )
            }
            return SegmentSweep(g3d, targets)
        }
    }
}
