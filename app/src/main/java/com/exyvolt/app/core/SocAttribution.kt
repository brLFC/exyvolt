package com.exyvolt.app.core

import kotlin.math.abs

/**
 * Conservation-of-energy Minimum-Variance (MAP) SoC power attribution across all supported Exynos
 * chips (Exynos 2600, 2400, 1580, and 1480).
 *
 * Design principles:
 *  1. **Scale-invariant across SoCs**: Samsung's DT `exynos-gpu-profiler/power-coefficient` varies
 *     by 21x across chips (`13360` on E2600/2400/1580 vs `625` on E1480). GPU prior power therefore
 *     comes from physical active residency (`gpu_clock_stats` or IFPO-compensated `gpu_busy`) times
 *     `profile.gpuNominalMaxMw * (f / fMax) * (V / VMax)^2`, never raw kernel thresholds.
 *  2. **Exact conservation of energy (First Law)**: While discharging, `sum(CPU) + GPU + Rest ==
 *     Battery` holds continuously without hard cliff discontinuities or impossible `overBattery`
 *     dashes. Each component absorbs the model-vs-battery residual proportionally to its squared
 *     prior uncertainty:
 *      - Calibrated CPU clusters: tight prior (`sigma = 0.25`)
 *      - Uncalibrated CPU clusters: moderate prior (`sigma = 0.55`)
 *      - Active GPU: wide prior (`sigma = 1.25`, reflecting ~0.22x light UI to ~3.9x heavy shader)
 *      - Non-SoC Rest (panel, modem, RAM, standby): `sigma = 0.20` (absorbs radio/display bursts
 *        when CPU+GPU are idle instead of fabricating fake SoC Watts)
 *  3. **Live brightness-aware session baseline**: [BaseTracker] learns the non-SoC idle floor in
 *     the current session and shifts it immediately with live panel backlight changes, eliminating
 *     stale baselines saved across sessions/days.
 *  4. **Zero artificial lag on hardware coulomb integration**: When [PowerBreakdown.source] is
 *     [PowerSource.COULOMB] (`QH:QL` already integrated across the window in hardware), reconciled
 *     values update in 1 tick with no sluggish EMA stacking. Adaptive fast-snap smoothing applies
 *     only to noisy ADC [PowerSource.TRAPEZOIDAL] ticks.
 */
object SocAttribution {

    /** Relative prior uncertainty of a battery-calibrated CPU cluster across instruction mixes. */
    const val CPU_SIGMA_CAL = 0.25

    /** Relative prior uncertainty of an uncalibrated CPU cluster (raw DT kernel units). */
    const val CPU_SIGMA_UNCAL = 0.55

    /** Relative prior uncertainty of active GPU power (light UI ~0.22x to heavy shader ~3.9x). */
    const val GPU_SIGMA = 1.25

    /** Relative prior uncertainty of non-SoC rest power (modem bursts, audio, display APL). */
    const val REST_SIGMA = 0.20

    /** Typical OLED full-brightness incremental power (mW) used for live backlight compensation. */
    const val OLED_FULL_MW = 1200.0

    /** Default non-display idle platform draw (mW: PMIC standby, RAM refresh, cellular idle). */
    const val DEFAULT_IDLE_CORE_MW = 450.0
    const val DEFAULT_BACKLIGHT = 0.30
    const val MIN_BASE_MW = 150.0

    /** Quiet-SoC criteria for updating [BaseTracker] without load contamination. */
    const val QUIET_CPU_CORES = 0.55
    const val QUIET_GPU_ACTIVE = 0.08

    /** Asymmetric EMA weights for idle baseline updates (fast down, steady up). */
    const val BASE_DOWN = 0.45
    const val BASE_UP = 0.20

    /** Adaptive smoothing weights used ONLY on [PowerSource.TRAPEZOIDAL] (non-coulomb) ticks. */
    const val TRAP_SMOOTH_STEADY = 0.55
    const val TRAP_SMOOTH_STEP = 0.85
    const val TRAP_STEP_PCT = 0.30
    const val TRAP_STEP_MW = 400.0

    /** Minimum GPU active fraction to tag GPU as actively battery-reconciled in UI. */
    const val GPU_ACTIVE_TAG_MIN = 0.04

    /** Scale-invariant GPU prior power (mW, battery side) for [gpu] on [profile]. */
    fun gpuPriorMw(gpu: BlockPower, profile: ChipProfile = ChipProfiles.current): Double {
        val active = gpu.active.coerceIn(0.0, 1.0)
        if (active <= 0.0) return 0.0
        val maxMhz = (profile.gpuMaxKhz / 1000.0).coerceAtLeast(100.0)
        val fFrac = if (gpu.mhz > 0) (gpu.mhz / maxMhz).coerceIn(0.08, 1.25) else 0.25
        val maxMv = (profile.referenceG3d.maxOfOrNull { it.second / 1000.0 } ?: 750.0).coerceAtLeast(450.0)
        val vFrac = if (gpu.mv > 0.0) (gpu.mv / maxMv).coerceIn(0.45, 1.25) else 1.0
        return profile.gpuNominalMaxMw * active * fFrac * vFrac * vFrac
    }

    /** Prior power for one CPU block (calibrated model when available, else raw dynamic model). */
    fun cpuPriorMw(block: BlockPower): Double = (block.dynMw * (block.dynFactor ?: 1.0)).coerceAtLeast(0.0)

    /** Total active CPU cores across all CPU blocks in [pb]. */
    fun activeCpuCores(pb: PowerBreakdown): Double =
        pb.blocks.filter { it.domain != "G3D" }.sumOf { it.active.coerceIn(0.0, 1.0) * it.coreCount }

    /** Active fraction (0..1) of the GPU block in [pb], or 0 when absent. */
    fun gpuActive(pb: PowerBreakdown): Double =
        pb.blocks.firstOrNull { it.domain == "G3D" }?.active?.coerceIn(0.0, 1.0) ?: 0.0

    /**
     * Session-local brightness-compensated idle baseline tracker.
     * Learns the non-SoC platform floor (`baseAtZeroBlMw`) during quiet windows and immediately
     * shifts the expected non-SoC base when screen brightness changes.
     */
    class BaseTracker {
        private var baseAtZeroBlMw: Double? = null

        fun reset() {
            baseAtZeroBlMw = null
        }

        /** Updates the idle platform floor if [pb] is discharging with both CPU and GPU quiet. */
        fun observe(pb: PowerBreakdown, profile: ChipProfile = ChipProfiles.current): Double? {
            val bat = pb.batteryMw ?: return null
            if (activeCpuCores(pb) > QUIET_CPU_CORES || gpuActive(pb) > QUIET_GPU_ACTIVE) return null
            val cpuP = pb.blocks.filter { it.domain != "G3D" }.sumOf(::cpuPriorMw)
            val gpuP = pb.blocks.firstOrNull { it.domain == "G3D" }?.let { gpuPriorMw(it, profile) } ?: 0.0
            val obsTotal = (bat - cpuP - gpuP).coerceIn(MIN_BASE_MW, bat)
            val blMw = (pb.backlightFraction ?: DEFAULT_BACKLIGHT).coerceIn(0.0, 1.0) * OLED_FULL_MW
            val obsCore = (obsTotal - blMw).coerceAtLeast(MIN_BASE_MW)
            val old = baseAtZeroBlMw
            val next = if (old == null) {
                obsCore
            } else {
                val alpha = if (obsCore < old) BASE_DOWN else BASE_UP
                old + (obsCore - old) * alpha
            }
            baseAtZeroBlMw = next
            return next + blMw
        }

        /**
         * Best non-SoC rest prior (mW) for [pb]: uses the learned session floor + live brightness
         * when available, or a sensible brightness-informed seed if the session started mid-load.
         */
        fun estimateBaseMw(pb: PowerBreakdown): Double {
            val bat = pb.batteryMw ?: return DEFAULT_IDLE_CORE_MW
            val blMw = (pb.backlightFraction ?: DEFAULT_BACKLIGHT).coerceIn(0.0, 1.0) * OLED_FULL_MW
            val learned = baseAtZeroBlMw
            return if (learned != null) {
                (learned + blMw).coerceIn(MIN_BASE_MW, (bat * 0.94).coerceAtLeast(MIN_BASE_MW))
            } else {
                (DEFAULT_IDLE_CORE_MW + blMw).coerceIn(MIN_BASE_MW, (bat * 0.65).coerceAtLeast(MIN_BASE_MW))
            }
        }
    }

    /**
     * Reconciles [pb] against live battery discharge power using continuous minimum-variance (MAP)
     * energy conservation. While charging (`batteryMw == null`), sets GPU to its scale-invariant
     * [gpuPriorMw] so readings stay physically realistic across all 4 SoCs.
     */
    fun reconcile(
        pb: PowerBreakdown,
        baseMw: Double,
        profile: ChipProfile = ChipProfiles.current,
        prev: PowerBreakdown? = null
    ): PowerBreakdown {
        val bat = pb.batteryMw
        if (bat == null || !bat.isFinite() || bat <= 0.0) {
            // Charging/full: keep calibrated CPU model and scale-invariant GPU prior (no battery comparison).
            return pb.copy(
                blocks = pb.blocks.map { b ->
                    if (b.domain == "G3D") b.copy(measuredMw = gpuPriorMw(b, profile)) else b
                },
                baseMw = null,
                cpuScale = null,
                source = PowerSource.ESTIMATE_CHARGING
            )
        }

        val nBlocks = pb.blocks.size
        // Component vector: 0..nBlocks-1 = SoC blocks, index nBlocks = non-SoC Rest.
        val priors = DoubleArray(nBlocks + 1)
        val sigmas = DoubleArray(nBlocks + 1)
        pb.blocks.forEachIndexed { i, b ->
            if (b.domain == "G3D") {
                priors[i] = gpuPriorMw(b, profile)
                sigmas[i] = GPU_SIGMA
            } else {
                priors[i] = cpuPriorMw(b)
                sigmas[i] = if (b.dynFactor != null) CPU_SIGMA_CAL else CPU_SIGMA_UNCAL
            }
        }
        priors[nBlocks] = baseMw.coerceIn(MIN_BASE_MW, bat)
        sigmas[nBlocks] = REST_SIGMA

        // Iterative non-negative MAP projection enforcing sum(x) == bat and x[i] >= 0.
        val x = priors.copyOf()
        val pinnedZero = BooleanArray(nBlocks + 1)
        repeat(4) {
            val residual = bat - x.sum()
            if (abs(residual) < 1e-4) return@repeat
            var sumW = 0.0
            val w = DoubleArray(nBlocks + 1)
            for (i in x.indices) {
                if (!pinnedZero[i]) {
                    val sd = sigmas[i] * priors[i]
                    val wi = sd * sd
                    w[i] = wi
                    sumW += wi
                }
            }
            if (sumW <= 1e-9) {
                // All SoC priors are zero (deep idle): non-SoC Rest accounts for the entire battery draw.
                x[nBlocks] = (x[nBlocks] + residual).coerceAtLeast(0.0)
                return@repeat
            }
            var clampedAny = false
            for (i in x.indices) {
                if (!pinnedZero[i]) {
                    val next = x[i] + residual * (w[i] / sumW)
                    if (next < 0.0) {
                        x[i] = 0.0
                        pinnedZero[i] = true
                        clampedAny = true
                    } else {
                        x[i] = next
                    }
                }
            }
            if (!clampedAny) return@repeat
        }

        // Apply fast-snap adaptive smoothing ONLY on non-coulomb (TRAPEZOIDAL ADC) readings.
        val finalBlockMw = DoubleArray(nBlocks) { x[it] }
        var finalRestMw = x[nBlocks].coerceAtLeast(0.0)
        if (pb.source == PowerSource.TRAPEZOIDAL && prev != null && prev.batteryMw != null) {
            val prevByDomain = prev.blocks.associate { it.domain to it.totalMw }
            for (i in 0 until nBlocks) {
                val p0 = prevByDomain[pb.blocks[i].domain] ?: continue
                val p1 = finalBlockMw[i]
                val delta = abs(p1 - p0)
                val step = delta > TRAP_STEP_MW || (p0 > 50.0 && delta / p0 > TRAP_STEP_PCT)
                val alpha = if (step) TRAP_SMOOTH_STEP else TRAP_SMOOTH_STEADY
                finalBlockMw[i] = (p0 + (p1 - p0) * alpha).coerceAtLeast(0.0)
            }
            // Enforce exact conservation after smoothing so sum(blocks) never exceeds bat.
            val sumSoc = finalBlockMw.sum()
            if (sumSoc > bat && sumSoc > 0.0) {
                val k = bat / sumSoc
                for (i in 0 until nBlocks) finalBlockMw[i] *= k
                finalRestMw = 0.0
            } else {
                finalRestMw = (bat - sumSoc).coerceAtLeast(0.0)
            }
        }

        // Compute effective CPU scale only when CPU was active and meaningfully shifted from prior.
        var cpuPriorSum = 0.0
        var cpuFinalSum = 0.0
        pb.blocks.forEachIndexed { i, b ->
            if (b.domain != "G3D") {
                cpuPriorSum += priors[i]
                cpuFinalSum += finalBlockMw[i]
            }
        }
        val cpuScale = if (cpuPriorSum >= 300.0) {
            val ratio = cpuFinalSum / cpuPriorSum
            ratio.takeIf { abs(it - 1.0) >= 0.08 }
        } else null

        val outBlocks = pb.blocks.mapIndexed { i, b ->
            val v = finalBlockMw[i]
            if (b.domain == "G3D") {
                // Tag GPU as battery-reconciled only when GPU had real activity; quiet GPU still gets exact reconciled value.
                b.copy(measuredMw = v)
            } else {
                b.copy(measuredMw = v)
            }
        }

        return pb.copy(
            blocks = outBlocks,
            baseMw = finalRestMw,
            cpuScale = cpuScale
        )
    }

    /** Convenience single-call helper for [BaseTracker] + [reconcile]. */
    fun attribute(
        pb: PowerBreakdown,
        tracker: BaseTracker,
        profile: ChipProfile = ChipProfiles.current,
        prev: PowerBreakdown? = null
    ): PowerBreakdown {
        tracker.observe(pb, profile)
        val base = tracker.estimateBaseMw(pb)
        return reconcile(pb, base, profile, prev)
    }
}
