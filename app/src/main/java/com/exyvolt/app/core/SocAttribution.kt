package com.exyvolt.app.core

import kotlin.math.pow

/**
 * CPU and GPU power reconciliation against battery draw under load.
 *
 * GPU: measured on S947B locked at 874 MHz with 92-95% active residency, battery delta above idle
 * ranged from 0.22x (pixel-bound 3D scene, ~1 W) to 3.9x (ALU-saturated fragment shader, ~18 W) of
 * the kernel dynamic model. Active residency alone does not reflect execution intensity, so no fixed
 * factor works.
 *
 * CPU: calibration factors fit the workload used during calibration (shell loop, cool chip). Under
 * sustained vector stress with all cores hot, calibrated CPU lagged battery draw by ~6 W because
 * energy per cycle varies by instruction mix and leakage rises with temperature.
 *
 * When either CPU or GPU is loaded, CPU + GPU is reconciled to battery minus base (the device with
 * the SoC nearly idle: display, modem, idle memory). The residual against the model is split by each
 * side's uncertainty: a busy GPU (up to 18x spread) absorbs most of it, while a busy CPU takes all of
 * it when the GPU is nearly idle. An unloaded side stays on the model. Like calibration factors,
 * reconciled power includes memory, DSU, and conversion losses that scale with load.
 */
object SocAttribution {
    /** Raw GPU dynamic model (mW, unscaled) ceiling usable for sampling the idle base. */
    const val IDLE_MAX_MW = 400.0

    /** GPU enters battery reconciliation above this; once active, stays until dropping below [IDLE_MAX_MW]. */
    const val MEASURE_MIN_MW = 800.0

    /** Calibrated CPU model ceiling usable for sampling the idle base and hysteresis exit threshold. */
    const val CPU_IDLE_MAX_MW = 1500.0

    /** CPU enters battery reconciliation above this threshold. */
    const val CPU_MEASURE_MIN_MW = 2500.0

    /** Light GPU workload cost (UI, simple 3D scene) per mW of model: 0.22-0.29 measured. */
    const val LIGHT_FACTOR = 0.25

    /** Busy GPU prior cost per mW of model (log-midpoint of 0.22..3.9) and its relative uncertainty. */
    const val GPU_PRIOR = 1.0
    const val GPU_SPREAD = 1.0

    /** Relative uncertainty of calibrated CPU power across instruction mixes and temperature. */
    const val CPU_SPREAD = 0.3

    /** Clamp bounds on CPU model scale to guard against skewed readings (brightness change, modem burst). */
    const val CPU_SCALE_MIN = 0.5
    const val CPU_SCALE_MAX = 3.0

    /** EMA weights for base updates: falls fast, rises slowly so background spikes do not inflate base. */
    const val BASE_DOWN = 0.5
    const val BASE_UP = 0.1

    /** EMA weight for reconciled GPU power and CPU scale (battery current is instantaneous). */
    const val SMOOTH = 0.5

    private fun gpu(pb: PowerBreakdown): BlockPower? = pb.blocks.firstOrNull { it.domain == "G3D" }

    private fun cpuMw(pb: PowerBreakdown): Double = pb.blocks.filter { it.domain != "G3D" }.sumOf { it.totalMw }

    /** Base sample from this reading: battery minus CPU and light GPU; null if no battery or SoC busy. */
    fun baseSample(pb: PowerBreakdown): Double? {
        val bat = pb.batteryMw ?: return null
        val g = gpu(pb) ?: return null
        val cpu = cpuMw(pb)
        if (g.dynMw > IDLE_MAX_MW || cpu > CPU_IDLE_MAX_MW) return null
        return (bat - cpu - g.dynMw * LIGHT_FACTOR).coerceAtLeast(0.0)
    }

    fun nextBase(old: Double?, sample: Double): Double =
        if (old == null) sample else old + (sample - old) * (if (sample < old) BASE_DOWN else BASE_UP)

    /**
     * When battery and base are available and CPU or GPU is loaded, reconciles CPU + GPU to
     * battery - base. [prev] is the prior displayed breakdown: a side already reconciled stays
     * reconciled until dropping below its idle threshold, and new readings are EMA-smoothed against
     * it. CPU receives a single shared scale factor across clusters (clamped to [CPU_SCALE_MIN]..
     * [CPU_SCALE_MAX]); a busy GPU receives battery - base - CPU (never negative).
     */
    fun measure(pb: PowerBreakdown, baseMw: Double?, prev: PowerBreakdown?): PowerBreakdown {
        val bat = pb.batteryMw ?: return pb
        val base = baseMw ?: return pb
        val g = gpu(pb)
        val prevGpu = prev?.let { gpu(it)?.measuredMw }
        val prevScale = prev?.cpuScale
        val cpu = cpuMw(pb)
        val gpuBusy = g != null && g.dynMw >= (if (prevGpu != null) IDLE_MAX_MW else MEASURE_MIN_MW)
        val cpuBusy = cpu >= (if (prevScale != null) CPU_IDLE_MAX_MW else CPU_MEASURE_MIN_MW)
        if (!gpuBusy && !cpuBusy) return pb

        // Nearly idle GPU enters as displayed; busy GPU uses its prior expected cost.
        val gpuPrior = when {
            g == null -> 0.0
            gpuBusy -> g.dynMw * GPU_PRIOR
            else -> g.totalMw
        }
        val excess = bat - base - cpu - gpuPrior
        val scale = if (cpuBusy) {
            val wc = (CPU_SPREAD * cpu).pow(2)
            val wg = if (gpuBusy) (GPU_SPREAD * gpuPrior).pow(2) else 0.0
            val raw = ((cpu + excess * wc / (wc + wg)) / cpu).coerceIn(CPU_SCALE_MIN, CPU_SCALE_MAX)
            prevScale?.let { it + (raw - it) * SMOOTH } ?: raw
        } else {
            null
        }
        val cpuShown = cpu * (scale ?: 1.0)
        val gpuMw = if (gpuBusy) {
            val raw = (bat - base - cpuShown).coerceAtLeast(0.0)
            prevGpu?.let { it + (raw - it) * SMOOTH } ?: raw
        } else {
            null
        }
        return pb.copy(
            blocks = pb.blocks.map { b ->
                when {
                    b.domain == "G3D" -> if (gpuMw != null) b.copy(measuredMw = gpuMw) else b
                    scale != null -> b.copy(measuredMw = b.totalMw * scale)
                    else -> b
                }
            },
            baseMw = base,
            cpuScale = scale
        )
    }
}
