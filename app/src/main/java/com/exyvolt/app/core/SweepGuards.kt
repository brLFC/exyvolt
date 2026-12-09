package com.exyvolt.app.core

/**
 * Pure-Kotlin precision guards for GPU Auto-Sweep (and Silicon DNA):
 *
 * 1. **Clock residency & thermal/SIOP verification** ([ClockSnapshot], [evaluateClockWindow]):
 *    Snapshots GPU active residency per clock (`gpu_clock_stats` on Exynos 2600/1580, devfreq
 *    `interface/time_in_state` on Exynos 2400/1480) together with effective `max_freq`,
 *    `gpu_siop_max_clock`, and `thermal-gpufreq-0/cur_state` before and after every benchmark
 *    window so mid-batch throttling can never silently poison a baseline, fake CLDVFS, or let a
 *    throttled Phase 2 clock pass 3D validation.
 * 2. **Multi-layer kernel GPU fault detection** ([FaultSnapshot], [diffFaults]):
 *    Combines `te_gguard/parameters/fired`, read-only `/sys/kernel/gpu/gpu_info` HQM hardware
 *    exception counters (`GHG_S`, `GPF_S`, `GTO_S`, `GRH_S`, `GRF_S` on 2600/2400), and an
 *    incremental `dmesg` scanner for `sgpu` faults that may occur without invoking
 *    `amdgpu_device_gpu_recover` (e.g., soft recovery, skipped second timeout, VM flush/KIQ errors).
 * 3. **Live `fvmap` SRAM verification** ([verifyCurveUv]):
 *    Confirms via `/sys/module/te_curve/parameters/table` (which reads live `fvmap` SRAM) that
 *    target points still hold the expected UV voltage rather than having been silently restored to
 *    stock by `te_gguard` or firmware.
 * 4. **CLDVFS knee analysis** ([evaluateStepPerf]):
 *    Evaluates both min-batch and median-batch throughput ratios so intermittent CLDVFS droop
 *    across 3+ samples cannot hide behind a single lucky fast sample.
 */
object SweepGuards {

    /** Minimum fraction of active GPU residency required at the target frequency (%). */
    const val MIN_TARGET_RESIDENCY_PCT = 98.0

    /** Minimum throughput ratio (%) on min batch time before flagging CLDVFS. */
    const val CLDVFS_MIN_RATIO_PCT = 98.0

    /** Minimum throughput ratio (%) on median batch time before flagging intermittent CLDVFS. */
    const val CLDVFS_MED_RATIO_PCT = 97.5

    /** Values >= this in `gpu_siop_max_clock` represent PM_QOS_MAX_FREQUENCY_DEFAULT_VALUE (uncapped). */
    private const val SIOP_UNCAPPED_KHZ = 100_000_000

    /**
     * Hardware GPU exception keys in `/sys/kernel/gpu/gpu_info` (read-only HQM counters).
     * `GCF_S` (`num_vram_cpu_page_faults`) is intentionally excluded because normal CPU mmap faults
     * on TTM buffers increment it during healthy operation.
     */
    val GPU_INFO_FAULT_KEYS: Set<String> = linkedSetOf(
        "GHG_S", // GPU_HANG (gpu_reset_counter, including soft_recovery)
        "GPF_S", // GPU_PAGE_FAULT (VMC/GMC page fault)
        "GTO_S", // GPU_TIMEOUT (job timeout)
        "GRH_S", // GPU_RETRY_HANG_DETECT
        "GRF_S"  // GPU_RING_TEST_FAIL
    )

    // --- 1. Clock residency & cap verification ---

    enum class ClockStatus {
        /** Target clock held throughout the window (>= 98% residency and no cap below target). */
        HELD,
        /** Kernel thermal cooling (`thermal-gpufreq-0`) capped the GPU below target (cooldown may clear it). */
        THERMAL_CAP,
        /** Samsung SDHMS SIOP (`gpu_siop_max_clock`) capped the GPU below target. */
        SIOP_CAP,
        /** Effective `max_freq`, `cur_freq`, or residency dropped below target due to external QoS/AFM/OS. */
        EXTERNAL_CAP,
        /** Residency drifted off target (e.g., mixed or higher frequencies) without a lower cap. */
        CLOCK_DRIFT
    }

    data class ClockSnapshot(
        val curKhz: Int = 0,
        val minKhz: Int = 0,
        val maxKhz: Int = 0,
        val siopMaxKhz: Int = 0,
        val thermalCoolingState: Int = 0,
        val tempC: Double? = null,
        /** Cumulative active time (us) per clock kHz. */
        val residencyUs: Map<Int, Long> = emptyMap()
    ) {
        /** True when `gpu_siop_max_clock` is actively capping below [targetKhz]. */
        fun isSiopCapped(targetKhz: Int): Boolean = siopMaxKhz in 1 until minOf(targetKhz, SIOP_UNCAPPED_KHZ)

        /** True when `thermal-gpufreq-0` is actively throttling. */
        fun isThermallyThrottled(): Boolean = thermalCoolingState > 0

        /** True when devfreq effective `max_freq` is below [targetKhz]. */
        fun isMaxCapped(targetKhz: Int): Boolean = maxKhz in 1 until targetKhz
    }

    data class ClockVerdict(
        val status: ClockStatus,
        val targetKhz: Int,
        val targetResidencyPct: Double?,
        val belowResidencyPct: Double?,
        val dominantBelowKhz: Int?,
        val effectiveMaxKhz: Int,
        val curKhz: Int,
        val thermalState: Int,
        val siopMaxKhz: Int
    ) {
        val held: Boolean get() = status == ClockStatus.HELD

        /** Short diagnostic reason for analysis logs. */
        fun reasonTag(): String {
            val cappedMhz = when {
                dominantBelowKhz != null -> dominantBelowKhz / 1000
                effectiveMaxKhz in 1 until targetKhz -> effectiveMaxKhz / 1000
                curKhz in 1 until targetKhz -> curKhz / 1000
                else -> 0
            }
            val pctPart = targetResidencyPct?.let { " alvo=${"%.1f".format(it)}%" }.orEmpty()
            val mhzPart = if (cappedMhz > 0) " ${cappedMhz}MHz" else ""
            return when (status) {
                ClockStatus.HELD -> "ok"
                ClockStatus.THERMAL_CAP -> "teto térmico TMU(c=$thermalState$mhzPart$pctPart)"
                ClockStatus.SIOP_CAP -> "teto SIOP(${siopMaxKhz / 1000}MHz$pctPart)"
                ClockStatus.EXTERNAL_CAP -> "teto SO/QoS($mhzPart$pctPart)".replace("( ", "(")
                ClockStatus.CLOCK_DRIFT -> "desvio clock($pctPart)".replace("( ", "(")
            }
        }
    }

    /**
     * Builtin-only shell script capturing GPU devfreq bounds, SIOP cap, `thermal-gpufreq-0`,
     * optional G3D temperature, and per-clock residency counters in a single fast call.
     */
    fun clockSnapshotScript(profile: ChipProfile, g3dTempPath: String? = null): String {
        val df = profile.gpuDevfreqDir
        val tempRead = if (g3dTempPath.isNullOrBlank()) {
            ""
        } else {
            "rd ${RootShell.shellQuote(g3dTempPath)} ''; echo \"TEMP=§v\""
        }
        val resRead = when (profile.gpuTime) {
            GpuTimeSource.CLOCK_STATS ->
                "while read -r f t x; do case §f in ''|*[!0-9]*) ;; *) [ -n \"§t\" ] && [ -z \"§x\" ] && echo \"RS §f §t\";; esac; done 2>/dev/null < /sys/kernel/gpu/gpu_clock_stats"
            GpuTimeSource.DEVFREQ_TIME_IN_STATE ->
                "while read -r f t x; do case §f in ''|*[!0-9]*) ;; *) [ -n \"§t\" ] && [ -z \"§x\" ] && echo \"RM §f §t\";; esac; done 2>/dev/null < $df/interface/time_in_state"
        }
        return ("""
            rd() { v=§{2-0}; read -r v 2>/dev/null < "§1"; }
            rd $df/cur_freq 0; echo "CUR=§v"
            rd $df/min_freq 0; echo "MIN=§v"
            rd $df/max_freq 0; echo "MAX=§v"
            rd /sys/kernel/gpu/gpu_siop_max_clock 0; echo "SIOP=§v"
            C=0
            for c in /sys/class/thermal/cooling_device*; do
              rd §c/type ''; if [ "§v" = "thermal-gpufreq-0" ]; then rd §c/cur_state 0; C=§v; break; fi
            done
            echo "COOL=§C"
            $tempRead
            $resRead
            true
        """.trimIndent()).replace('§', '$')
    }

    fun parseClockSnapshot(raw: String): ClockSnapshot {
        var cur = 0
        var min = 0
        var max = 0
        var siop = 0
        var cool = 0
        var tempC: Double? = null
        val residency = LinkedHashMap<Int, Long>()
        raw.lineSequence().forEach { line ->
            val t = line.trim()
            if (t.isEmpty()) return@forEach
            when {
                t.startsWith("CUR=") -> cur = t.removePrefix("CUR=").trim().toIntOrNull() ?: 0
                t.startsWith("MIN=") -> min = t.removePrefix("MIN=").trim().toIntOrNull() ?: 0
                t.startsWith("MAX=") -> max = t.removePrefix("MAX=").trim().toIntOrNull() ?: 0
                t.startsWith("SIOP=") -> siop = t.removePrefix("SIOP=").trim().toIntOrNull() ?: 0
                t.startsWith("COOL=") -> cool = t.removePrefix("COOL=").trim().toIntOrNull() ?: 0
                t.startsWith("TEMP=") -> tempC = t.removePrefix("TEMP=").trim().toDoubleOrNull()?.div(1000.0)
                t.startsWith("RS ") -> {
                    val p = t.split(Regex("\\s+"))
                    val f = p.getOrNull(1)?.toIntOrNull()
                    val us = p.getOrNull(2)?.toLongOrNull()
                    if (f != null && f > 0 && us != null && us >= 0L) residency[f] = us
                }
                t.startsWith("RM ") -> {
                    val p = t.split(Regex("\\s+"))
                    val f = p.getOrNull(1)?.toIntOrNull()
                    val ms = p.getOrNull(2)?.toLongOrNull()
                    if (f != null && f > 0 && ms != null && ms >= 0L) residency[f] = ms * 1000L
                }
            }
        }
        return ClockSnapshot(
            curKhz = cur,
            minKhz = min,
            maxKhz = max,
            siopMaxKhz = siop,
            thermalCoolingState = cool,
            tempC = tempC,
            residencyUs = residency
        )
    }

    /**
     * Evaluates whether [targetKhz] held cleanly across the benchmark window `[before, after]`.
     * Flags thermal cooling (`thermal-gpufreq-0`), SIOP cap (`gpu_siop_max_clock`), effective
     * `max_freq`/`cur_freq` drop, or > (100 - [minTargetPct])% active residency off-target.
     */
    fun evaluateClockWindow(
        targetKhz: Int,
        before: ClockSnapshot,
        after: ClockSnapshot,
        minTargetPct: Double = MIN_TARGET_RESIDENCY_PCT
    ): ClockVerdict {
        val deltas = LinkedHashMap<Int, Long>()
        after.residencyUs.forEach { (khz, nowUs) ->
            val prevUs = before.residencyUs[khz] ?: return@forEach
            val d = nowUs - prevUs
            if (d > 0L) deltas[khz] = d
        }
        val totalUs = deltas.values.sum()
        val targetPct = if (totalUs > 0L) (deltas[targetKhz] ?: 0L) * 100.0 / totalUs else null
        val belowMap = deltas.filterKeys { it < targetKhz }
        val belowUs = belowMap.values.sum()
        val belowPct = if (totalUs > 0L) belowUs * 100.0 / totalUs else null
        val domBelow = belowMap.maxByOrNull { it.value }?.key

        val thermalCapped = before.isThermallyThrottled() || after.isThermallyThrottled()
        val siopCapped = before.isSiopCapped(targetKhz) || after.isSiopCapped(targetKhz)
        val maxCapped = before.isMaxCapped(targetKhz) || after.isMaxCapped(targetKhz)
        val curBelow = after.curKhz in 1 until targetKhz
        val residencyBelow = belowPct != null && belowPct > (100.0 - minTargetPct)
        val residencyOffTarget = targetPct != null && targetPct < minTargetPct

        val status = when {
            residencyBelow || maxCapped || curBelow -> when {
                thermalCapped -> ClockStatus.THERMAL_CAP
                siopCapped -> ClockStatus.SIOP_CAP
                else -> ClockStatus.EXTERNAL_CAP
            }
            residencyOffTarget -> ClockStatus.CLOCK_DRIFT
            else -> ClockStatus.HELD
        }
        val effMax = listOf(before.maxKhz, after.maxKhz).filter { it > 0 }.minOrNull() ?: 0
        val effSiop = listOf(before.siopMaxKhz, after.siopMaxKhz)
            .filter { it in 1 until SIOP_UNCAPPED_KHZ }
            .minOrNull() ?: 0
        return ClockVerdict(
            status = status,
            targetKhz = targetKhz,
            targetResidencyPct = targetPct,
            belowResidencyPct = belowPct,
            dominantBelowKhz = domBelow,
            effectiveMaxKhz = effMax,
            curKhz = after.curKhz,
            thermalState = maxOf(before.thermalCoolingState, after.thermalCoolingState),
            siopMaxKhz = effSiop
        )
    }

    // --- 2. Multi-layer kernel GPU fault detector ---

    data class FaultSnapshot(
        val guardFired: Int = 0,
        val guardStatus: String = "",
        /** Hardware fault counters from `/sys/kernel/gpu/gpu_info` (empty when node is absent). */
        val gpuInfo: Map<String, Int> = emptyMap(),
        /** Recent kernel GPU fault lines from `dmesg` (deduplicated by timestamped line). */
        val dmesgFaults: Set<String> = emptySet()
    )

    data class FaultDelta(
        val guardFiredDelta: Int,
        val guardStatus: String,
        val gpuInfoDeltas: Map<String, Int>,
        val newDmesgFaults: List<String>
    ) {
        val anyFault: Boolean
            get() = guardFiredDelta > 0 || gpuInfoDeltas.isNotEmpty() || newDmesgFaults.isNotEmpty()

        /** True when `te_gguard` triggered and restored stock `fvmap` entries in RAM. */
        val fvmapRestoredByGuard: Boolean get() = guardFiredDelta > 0

        fun summary(): String {
            if (!anyFault) return ""
            val parts = mutableListOf<String>()
            if (guardFiredDelta > 0) parts += "guarda(+$guardFiredDelta)"
            if (gpuInfoDeltas.isNotEmpty()) {
                parts += "gpu_info(" + gpuInfoDeltas.entries.joinToString(",") { "${it.key}+${it.value}" } + ")"
            }
            if (newDmesgFaults.isNotEmpty()) {
                // When te_gguard already reported guarda(+N), prefer the underlying sgpu fault line if present.
                val preferred = if (guardFiredDelta > 0) {
                    newDmesgFaults.firstOrNull { !it.contains("te_gguard:", ignoreCase = true) } ?: newDmesgFaults.first()
                } else {
                    newDmesgFaults.first()
                }
                val snippet = preferred.replace(Regex("^\\[[^]]*]\\s*"), "").take(110)
                parts += "dmesg($snippet)"
            }
            return parts.joinToString(" · ")
        }
    }

    /**
     * Single read-only root script polling `te_gguard` fired/status, `/sys/kernel/gpu/gpu_info`
     * (pure read-only HQM counters on 2600/2400), and recent `dmesg` GPU fault lines via `awk`.
     * Uses `awk` instead of toybox `grep -i -E` for speed and consistent regex support.
     */
    fun faultSnapshotScript(): String = """
        rd() { v=§{2-}; read -r v 2>/dev/null < "§1"; }
        rd /sys/module/te_gguard/parameters/fired 0; echo "GF=§v"
        rd /sys/module/te_gguard/parameters/status ''; echo "GS=§v"
        rd /sys/kernel/gpu/gpu_info ''; echo "GI=§v"
        echo "@@DMESG@@"
        dmesg 2>/dev/null | tail -n 140 | awk '
          { l = tolower(§0) }
          l ~ /audit|avc:|te_gguard: (armada|removida|manual)/ { next }
          (l ~ /ring .* timeout|second timeout|soft[_ ]recovery|gpu reset|ib (ring )?test failed|timeout waiting for vm flush|wait for kiq fence error|hw defect|safe_mode|te_gguard: recuperacao/) ||
          (l ~ /page fault/ && l ~ /gfxhub|mmhub|sgpu|amdgpu/) { print substr(§0, 1, 200) }
        '
        true
    """.trimIndent().replace('§', '$')

    private val GPU_INFO_ENTRY_RE = Regex(""""([A-Z0-9_]+)"\s*:\s*"(-?\d+)"""")

    /** Parses `/sys/kernel/gpu/gpu_info` JSON-fragment line into hardware fault counters only. */
    fun parseGpuInfo(raw: String): Map<String, Int> {
        if (raw.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, Int>()
        GPU_INFO_ENTRY_RE.findAll(raw).forEach { m ->
            val key = m.groupValues[1]
            val value = m.groupValues[2].toIntOrNull()
            if (key in GPU_INFO_FAULT_KEYS && value != null && value >= 0) {
                out[key] = value
            }
        }
        return out
    }

    fun parseFaultSnapshot(raw: String, fallbackGuardFired: Int = 0): FaultSnapshot {
        val head = raw.substringBefore("@@DMESG@@")
        val tail = raw.substringAfter("@@DMESG@@", "")
        var fired = fallbackGuardFired
        var status = ""
        var gpuInfo = emptyMap<String, Int>()
        head.lineSequence().forEach { line ->
            when {
                line.startsWith("GF=") -> fired = line.removePrefix("GF=").trim().toIntOrNull() ?: fallbackGuardFired
                line.startsWith("GS=") -> status = line.removePrefix("GS=").trim()
                line.startsWith("GI=") -> gpuInfo = parseGpuInfo(line.removePrefix("GI="))
            }
        }
        val dmesg = tail.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toCollection(LinkedHashSet())
        return FaultSnapshot(
            guardFired = fired,
            guardStatus = status,
            gpuInfo = gpuInfo,
            dmesgFaults = dmesg
        )
    }

    /**
     * Computes newly occurred GPU faults between [prev] and [cur].
     * Decreases in `gpu_info` (e.g., an external HQM clear) produce 0 delta rather than false faults.
     */
    fun diffFaults(prev: FaultSnapshot, cur: FaultSnapshot): FaultDelta {
        val gDelta = (cur.guardFired - prev.guardFired).coerceAtLeast(0)
        val infoDeltas = LinkedHashMap<String, Int>()
        cur.gpuInfo.forEach { (k, nowVal) ->
            val prevVal = prev.gpuInfo[k] ?: return@forEach
            val d = nowVal - prevVal
            if (d > 0) infoDeltas[k] = d
        }
        val newLines = cur.dmesgFaults.filter { it !in prev.dmesgFaults }
        return FaultDelta(
            guardFiredDelta = gDelta,
            guardStatus = cur.guardStatus,
            gpuInfoDeltas = infoDeltas,
            newDmesgFaults = newLines
        )
    }

    // --- 3. Live fvmap SRAM verification ---

    /**
     * Checks live `/sys/module/te_curve/parameters/table` output (which reads `fvmap` SRAM via
     * `readl`) to verify every G3D point in [expectedUvByIndex] still holds its exact expected uV.
     * Returns null on match, or a short mismatch description when `fvmap` diverged (e.g. restored
     * to stock by `te_gguard` or overwritten externally).
     */
    fun verifyCurveUv(tableRaw: String?, expectedUvByIndex: Map<Int, Int>): String? {
        if (expectedUvByIndex.isEmpty()) return null
        if (tableRaw.isNullOrBlank()) return "te_curve/table ilegível"
        val g3d = FvmapMath.parseTeCurveTable(tableRaw).points
            .filter { it.domain == "G3D" }
            .associateBy { it.index }
        if (g3d.isEmpty()) return "sem pontos G3D em te_curve/table"
        val mismatches = mutableListOf<String>()
        expectedUvByIndex.toSortedMap().forEach { (idx, expUv) ->
            val curUv = g3d[idx]?.curUv
            if (curUv == null) {
                mismatches += "p$idx=ausente"
            } else if (curUv != expUv) {
                mismatches += "p$idx=${curUv / 1000.0}mV!=${expUv / 1000.0}mV"
            }
        }
        return if (mismatches.isEmpty()) null else "fvmap divergiu (${mismatches.joinToString(",")})"
    }

    // --- 4. CLDVFS throughput knee analysis ---

    data class PerfEvaluation(
        val minRatioPct: Double,
        val medRatioPct: Double,
        /** True when either min-batch (< 98.0%) or median-batch (< 97.5%) signals CLDVFS droop. */
        val suspectCldvfs: Boolean
    ) {
        /** Reason tag when confirmed CLDVFS (highlights whether min or intermittent median tripped). */
        fun cldvfsReason(confirm: PerfEvaluation): String {
            val bestMin = maxOf(minRatioPct, confirm.minRatioPct)
            val bestMed = maxOf(medRatioPct, confirm.medRatioPct)
            return if (bestMin < CLDVFS_MIN_RATIO_PCT) {
                "CLDVFS (${"%.1f".format(bestMin)}%)"
            } else {
                "CLDVFS intermitente (med=${"%.1f".format(bestMed)}%)"
            }
        }
    }

    fun evaluateStepPerf(
        baselineMinMs: Double,
        baselineMedMs: Double,
        res: GpuBenchResult
    ): PerfEvaluation {
        val minRatio = if (baselineMinMs > 0.0 && res.minBatchMs > 0.0) {
            (baselineMinMs / res.minBatchMs) * 100.0
        } else {
            100.0
        }
        val medRatio = if (baselineMedMs > 0.0 && res.medianBatchMs > 0.0) {
            (baselineMedMs / res.medianBatchMs) * 100.0
        } else {
            minRatio
        }
        val suspect = minRatio < CLDVFS_MIN_RATIO_PCT || medRatio < CLDVFS_MED_RATIO_PCT
        return PerfEvaluation(minRatio, medRatio, suspect)
    }

    /**
     * Confirms CLDVFS across an initial measurement and a confirmation measurement:
     * fails only if BOTH passes remain below threshold on min (< 98.0%) OR BOTH passes remain
     * below threshold on median (< 97.5%), preventing single-pass OS jitter false positives while
     * catching sustained intermittent CLDVFS droop.
     */
    fun isConfirmedCldvfs(first: PerfEvaluation, confirm: PerfEvaluation): Boolean =
        maxOf(first.minRatioPct, confirm.minRatioPct) < CLDVFS_MIN_RATIO_PCT ||
            maxOf(first.medRatioPct, confirm.medRatioPct) < CLDVFS_MED_RATIO_PCT
}
