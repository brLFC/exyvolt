package com.exyvolt.app.core

import android.content.Context
import android.os.Process
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

@Immutable
data class PowerCalState(
    val running: Boolean = false,
    val phase: String = "",
    val progress: Float = 0f,
    val phaseUi: CoreText = CoreText.Raw(phase)
)

/**
 * Calibrates the CPU power model on-device (math lives in [PowerCalibration]).
 *
 * For each CPU cluster: locks frequency (min = max), alternates idle (A) and load (B) across A-B-B-A
 * blocks, and measures each segment via the fuel gauge coulomb counter. Model counters are read in
 * the same su call before and after the sampler so battery and model cover the exact same window.
 *  - CPU load: one shell loop per core pinned with taskset, self-terminating after [LOAD_MAX_S] so
 *    nothing lingers if the app is killed mid-run.
 *  - GPU is not calibrated: its cost per active time varies up to 18x by shader workload, so active
 *    GPU power is reconciled directly against battery draw (see [SocAttribution]). [unlock] still
 *    handles GPU paths to recover pending locks from interrupted runs.
 * Loads/unloads no kernel modules; only locks clocks and restores user bounds on completion or stop.
 */
class PowerCalibrationEngine(
    private val context: Context,
    private val repo: KernelRepository,
    private val shell: RootShell = RootShell(timeoutSeconds = 30L)
) {
    private data class Condition(val domain: String, val policy: String, val khz: Int, val cpus: List<Int>)

    /** Effective bounds recorded before locking so existing user limits can be restored. */
    private data class Limits(
        val dir: String, val minKhz: Int, val maxKhz: Int, val hwMin: Int, val hwMax: Int,
        val minFile: String, val maxFile: String, val lockKhz: Int
    )

    private class CpuLoadHandle(
        private val running: AtomicBoolean,
        private val threads: List<Thread>
    ) {
        fun stop() {
            running.set(false)
            threads.forEach { runCatching { it.join(400L) } }
        }
    }

    private class Raw(val cond: Condition, val block: Int, val loaded: Boolean, val before: String, val samples: List<DnaMath.Sample>, val after: String)

    suspend fun run(kernel: String, onState: (PowerCalState) -> Unit): PowerCal = withContext(Dispatchers.IO) {
        fun progress(phase: String, p: Float, phaseUi: CoreText = CoreText.Raw(phase)) =
            onState(PowerCalState(running = true, phase = phase, progress = p.coerceIn(0f, 1f), phaseUi = phaseUi))
        if (pendingFile.exists()) recoverInterrupted()

        progress("Conferindo bateria...", 0.01f, CoreText.Res(CoreTextKey.CAL_PHASE_CHECKING))
        FuelGaugeProbe.batteryProblemUi(shell, forDna = false)?.let { ui ->
            coreError(ui, "Battery check failed for power calibration.")
        }
        val fg = FuelGaugeProbe.probe(shell)
        val fallbackVoltageV = if (fg == null) {
            shell.readFile("${HardwareSpec.BAT_DIR}/voltage_now")?.trim()?.toLongOrNull()?.div(1_000_000.0)
        } else null
        val coeffs = repo.readPowerCoeffs().ifEmpty {
            coreError(CoreTextKey.CAL_ERR_NO_COEFFS, "Coeficientes do modelo não encontrados no device tree.")
        }
        val boot = repo.readBootVoltTables()
        val sampler = FuelGaugeProbe.loadSamplerScript(context, fg?.path, repo.resolveG3dTempPath())
        val segUs = if (fg != null) SEGMENT_US else SEGMENT_US_SAMPLED
        val conditions = planConditions(coeffs.map { it.domain }.toSet() - "G3D")
        coreRequire(conditions.isNotEmpty(), { CoreText.Res(CoreTextKey.CAL_ERR_NO_CLUSTERS) }) { "Nenhum cluster com clock travável." }

        val raws = mutableListOf<Raw>()
        val order = DnaMath.abbaOrder(BLOCKS)
        val total = conditions.size * order.size
        val locked = mutableListOf<Limits>()
        var loadHandle: CpuLoadHandle? = null
        try {
            conditions.forEachIndexed { ci, cond ->
                val label = PowerMath.SHORT_LABELS[cond.domain] ?: cond.domain
                val limits = readLimits(cond)
                persist(locked + limits)
                locked += limits
                try {
                    applyLock(cond, limits)
                    delay(800L)
                    order.forEachIndexed { i, loaded ->
                        val done = ci * order.size + i
                        val blockNum = i / 4 + 1
                        progress(
                            "$label a ${cond.khz / 1000} MHz · bloco $blockNum/$BLOCKS · ${if (loaded) "carga" else "ocioso"}",
                            0.03f + 0.95f * done / total,
                            CoreText.Res(
                                if (loaded) CoreTextKey.CAL_PHASE_BLOCK_LOAD else CoreTextKey.CAL_PHASE_BLOCK_IDLE,
                                label,
                                cond.khz / 1000,
                                blockNum,
                                BLOCKS
                            )
                        )
                        if (loaded) loadHandle = startCpuLoad(cond.cpus)
                        try {
                            delay(SETTLE_MS)
                            raws += segment(sampler, segUs, cond, blockNum, loaded)
                        } finally {
                            withContext(NonCancellable) {
                                loadHandle?.stop()
                                loadHandle = null
                            }
                        }
                        if (i % 4 == 3) {
                            FuelGaugeProbe.batteryProblemUi(shell, forDna = false)?.let { ui ->
                                coreError(ui, "Battery check failed during power calibration.")
                            }
                        }
                    }
                } finally {
                    withContext(NonCancellable) { if (unlock(limits)) locked -= limits }
                    persist(locked)
                    requireRestored(locked.isEmpty())
                }
            }
        } finally {
            withContext(NonCancellable) {
                loadHandle?.stop()
                loadHandle = null
                locked.toList().forEach { l -> if (runCatching { unlock(l) }.getOrDefault(false)) locked -= l }
                persist(locked)
            }
        }

        progress("Calculando...", 0.99f, CoreText.Res(CoreTextKey.CAL_PHASE_COMPUTING))
        val cal = compute(raws, coeffs, boot, fg, fallbackVoltageV, kernel)
        onState(PowerCalState(running = false, phase = "Concluída", progress = 1f, phaseUi = CoreText.Res(CoreTextKey.CAL_PHASE_DONE)))
        cal
    }

    private fun compute(
        raws: List<Raw>,
        coeffs: List<PowerCoeffs>,
        boot: Map<String, List<Pair<Int, Int>>>,
        fg: FuelGaugeProbe.Info?,
        fallbackVoltageV: Double?,
        kernel: String
    ): PowerCal {
        // Prefer hardware coulomb counter when present (2600/2400 MAX77775); fall back to sampled
        // live ADC current + voltage (1580 s2mf301) so every supported chip can calibrate.
        val lsb = if (fg != null) {
            raws.mapNotNull { r ->
                val rate = DnaMath.counterRatePerSecond(r.samples) ?: return@mapNotNull null
                val ref = DnaMath.meanDriverCurrentMa(r.samples) ?: return@mapNotNull null
                DnaMath.pickLsbMah(rate, ref, fg.fgResistor)
            }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
                ?: coreError(CoreTextKey.CAL_ERR_COULOMB_SCALE, "A escala do contador de carga não bateu com a corrente da bateria.")
        } else null
        val wantSource = if (lsb != null) DnaMath.Source.COULOMB else DnaMath.Source.SAMPLED
        val conditions = raws.groupBy { it.cond }.map { (cond, rs) ->
            cond.domain to rs.mapNotNull { r ->
                if (wantSource == DnaMath.Source.SAMPLED && r.samples.count { it.currentRaw != null } < MIN_SAMPLED_READINGS) {
                    return@mapNotNull null
                }
                val c0 = PowerMath.parseCounters(r.before) ?: return@mapNotNull null
                val c1 = PowerMath.parseCounters(r.after) ?: return@mapNotNull null
                val pb = PowerMath.breakdown(c0, c1, coeffs, boot, null) ?: return@mapNotNull null
                val bat = DnaMath.segmentPower(r.samples, lsb, fallbackVoltageV)?.takeIf { it.source == wantSource } ?: return@mapNotNull null
                CalSegment(r.block, r.loaded, bat.powerMw, pb.blocks.associate { it.domain to it.dynMw })
            }
        }
        val factors = PowerCalibration.solve(conditions)
        coreRequire(
            factors.isNotEmpty(),
            uiText = { CoreText.Res(CoreTextKey.CAL_ERR_FIT_FAILED) },
            debugMessage = { "A medida não fechou (bateria instável ou o aparelho em uso). Tente de novo com o aparelho parado." }
        )
        return PowerCal(
            factors.sortedBy { PowerMath.DISPLAY_ORDER.indexOf(it.domain).let { i -> if (i < 0) 99 else i } },
            System.currentTimeMillis(),
            kernel,
            wantSource
        )
    }

    /** One clock per cluster: closest to target without exceeding the current effective cap. */
    private suspend fun planConditions(domains: Set<String>): List<Condition> {
        val out = shell.exec(
            HardwareSpec.CPU_CLUSTERS.joinToString("\n") { c ->
                val d = "/sys/devices/system/cpu/cpufreq/${c.policy}"
                "echo \"F ${c.policy} \$(cat $d/scaling_max_freq) \$(cat $d/scaling_available_frequencies)\""
            }
        ).stdout
        val list = mutableListOf<Condition>()
        out.lineSequence().forEach { ln ->
            val p = ln.trim().split(Regex("\\s+"))
            if (p.firstOrNull() != "F") return@forEach
            val spec = HardwareSpec.CPU_CLUSTERS.firstOrNull { it.policy == p.getOrNull(1) } ?: return@forEach
            if (spec.domainName !in domains) return@forEach
            val max = p.getOrNull(2)?.toIntOrNull() ?: return@forEach
            val targetKhz = (max * 0.72).toInt().coerceIn(CPU_MIN_TARGET_KHZ, CPU_MAX_TARGET_KHZ)
            val khz = pick(p.drop(3).mapNotNull { it.toIntOrNull() }, targetKhz, max) ?: return@forEach
            val cpus = PowerMath.parseCpuList(spec.cpus) ?: return@forEach
            list += Condition(spec.domainName, spec.policy, khz, cpus)
        }
        return list.sortedBy { PowerMath.DISPLAY_ORDER.indexOf(it.domain).let { i -> if (i < 0) 99 else -i } }
    }

    private fun pick(available: List<Int>, target: Int, max: Int): Int? =
        available.filter { it <= max }.minByOrNull { kotlin.math.abs(it - target) }

    /** Effective and hardware bounds read before locking. */
    private suspend fun readLimits(c: Condition): Limits {
        val d = "/sys/devices/system/cpu/cpufreq/${c.policy}"
        val minF = "$d/scaling_min_freq"
        val maxF = "$d/scaling_max_freq"
        val v = shell.exec("cat $minF $maxF $d/cpuinfo_min_freq $d/cpuinfo_max_freq").stdout.lines().mapNotNull { it.trim().toIntOrNull() }
        coreRequire(
            v.size >= 4,
            uiText = { CoreText.Res(CoreTextKey.CAL_ERR_CLUSTER_LIMITS, c.domain) },
            debugMessage = { "Não consegui ler os limites de clock de ${c.domain}." }
        )
        // Effective ceiling may be thermally capped; if the app has a saved request this boot, restore that.
        val req = repo.clockRequest(c.policy)
        val (min, max) = if (req != null) req.minKhz.coerceIn(v[2], v[3]) to req.maxKhz.coerceIn(v[2], v[3]) else v[0] to v[1]
        return Limits(d, min, max, v[2], v[3], minF, maxF, c.khz)
    }

    private suspend fun applyLock(c: Condition, l: Limits) {
        ProbePolicy.assertWritablePath(l.minFile)
        ProbePolicy.assertWritablePath(l.maxFile)
        val r = shell.exec("echo ${l.hwMin} > ${l.minFile} && echo ${c.khz} > ${l.maxFile} && echo ${c.khz} > ${l.minFile}")
        coreRequire(
            r.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.CAL_ERR_CLUSTER_LOCK, c.domain, r.stderrText) },
            debugMessage = { "Falha ao travar o clock de ${c.domain}: ${r.stderr}" }
        )
    }

    // Pending locks: persisted before locking and cleared on unlock. If the app dies mid-run
    // (e.g. swiped from recents), the next launch restores bounds via [recoverInterrupted].
    private val pendingFile: File get() = File(context.filesDir, PENDING_FILE)
    private val bootHash by lazy { SweepCrash.readBootHash() }

    private fun requireRestored(ok: Boolean) {
        coreRequire(ok, { CoreText.Res(CoreTextKey.CAL_ERR_RESTORE) }) { "Clock recovery incomplete" }
    }

    private fun persist(locked: List<Limits>) {
        if (locked.isEmpty()) {
            requireRestored(!pendingFile.exists() || pendingFile.delete())
        } else {
            val header = bootHash?.let { "boot=$it\n" }.orEmpty()
            pendingFile.writeAtomicText(header + locked.joinToString("\n") { l ->
                listOf(l.dir, l.minKhz, l.maxKhz, l.hwMin, l.hwMax, l.minFile, l.maxFile, l.lockKhz).joinToString("|")
            })
        }
    }

    /** Keep unresolved entries for the next recovery attempt. */
    suspend fun recoverInterrupted(): Boolean = withContext(Dispatchers.IO) {
        if (!pendingFile.exists()) return@withContext false
        val lines = pendingFile.readLines()
        val header = lines.firstOrNull()?.takeIf { it.startsWith("boot=") }
        if (header != null) {
            requireRestored(bootHash != null)
            if (header != "boot=$bootHash") {
                // A reboot already cleared the lock. Never replay stale limits over a new boot.
                persist(emptyList())
                return@withContext false
            }
        }
        val rows = if (header == null) lines else lines.drop(1)
        val pending = rows.mapNotNull(::parseLimits)
        requireRestored(pending.isNotEmpty() && pending.size == rows.size)
        val remaining = pending.filterNot { unlock(it) }
        persist(remaining)
        requireRestored(remaining.isEmpty())
        true
    }

    private fun parseLimits(line: String): Limits? {
        val p = line.trim().split('|')
        if (p.size != 8) return null
        val n = p.subList(1, 5).map { it.toIntOrNull() ?: return null }
        val lock = p[7].toIntOrNull() ?: return null
        // Allow only known clock-limit sysfs paths: the file is app-private, but drives root writes.
        val dir = p[0]
        val gpu = dir == HardwareSpec.GPU_DEVFREQ_DIR
        if (!gpu && ChipProfiles.current.policies.none { dir == "/sys/devices/system/cpu/cpufreq/$it" }) return null
        val prefix = if (gpu) dir + "/" else dir + "/scaling_"
        if (p[5] != prefix + "min_freq" || p[6] != prefix + "max_freq") return null
        if (n[0] > n[1] || n[2] > n[3] || n.any { it < 0 } || lock <= 0) return null
        return Limits(p[0], n[0], n[1], n[2], n[3], p[5], p[6], lock)
    }

    /**
     * Resets user bounds to hardware range; if the effective value then rises past the saved bound,
     * the old bound was a user limit and is written back. cpufreq writes only queue a kernel policy
     * update work item, so an immediate read often returns the stale locked value; wait for it to
     * leave lockKhz before comparing and double-check after 0.2 s.
     */
    private suspend fun unlock(l: Limits): Boolean {
        ProbePolicy.assertWritablePath(l.minFile)
        ProbePolicy.assertWritablePath(l.maxFile)
        val gpu = l.dir == HardwareSpec.GPU_DEVFREQ_DIR
        // With a saved app request, restore it directly: thermal caps could hold effective below it
        // and the comparison below would otherwise leave the user limit at hwMax.
        val requested = repo.clockRequest(if (gpu) "G3D" else l.dir.substringAfterLast('/')) != null
        return shell.exec(
            """
            (
            failed=0
            settle() { i=0; while [ ${'$'}i -lt 20 ]; do read -r v < ${'$'}1; [ "${'$'}v" != "${l.lockKhz}" ] && return 0; sleep 0.05; i=${'$'}((i + 1)); done; return 0; }
            put() { echo "${'$'}1" > "${'$'}2" || failed=1; }
            restore_bounds() {
              if read -r v < ${l.maxFile} && [ -n "${'$'}v" ]; then
                [ "${'$'}v" -gt ${l.maxKhz} ] && put ${l.maxKhz} ${l.maxFile}
              else failed=1; fi
              if read -r v < ${l.minFile} && [ -n "${'$'}v" ]; then
                [ "${'$'}v" -lt ${l.minKhz} ] && put ${l.minKhz} ${l.minFile}
              else failed=1; fi
            }
            put ${if (gpu) 0 else l.hwMin} ${l.minFile}
            put ${l.hwMax} ${l.maxFile}
            ${if (gpu) "put ${l.hwMin} ${l.minFile}" else ":"}
            ${if (requested) "put ${l.maxKhz} ${l.maxFile}; put ${l.minKhz} ${l.minFile}" else ":"}
            settle ${l.maxFile}; settle ${l.minFile}
            restore_bounds
            sleep 0.2
            restore_bounds
            [ "${'$'}failed" = 0 ]
            )
            """.trimIndent()
        ).isSuccess
    }

    /**
     * Spawns one realistic mixed ARM64 worker thread (FP64 FMA + integer ALU + 128 KB L1/L2
     * working-set stride) per core in [cpus] and pins each thread directly via `taskset -p <mask> <tid>`.
     * Unlike a trivial empty shell loop, this matches real-world mixed application/benchmark IPC so
     * calibrated cluster factors stay faithful under actual device workloads.
     */
    private suspend fun startCpuLoad(cpus: List<Int>): CpuLoadHandle {
        val running = AtomicBoolean(true)
        val tids = IntArray(cpus.size)
        val ready = CountDownLatch(cpus.size)
        val deadlineNs = System.nanoTime() + LOAD_MAX_S * 1_000_000_000L
        val threads = cpus.mapIndexed { idx, cpu ->
            Thread({
                tids[idx] = Process.myTid()
                ready.countDown()
                val buf = DoubleArray(16_384) { i -> 1.0 + (i and 255) * 0.00390625 }
                var a = 1.1234567 + idx * 0.01
                var b = 0.8765432 - idx * 0.01
                var h = 0x9E3779B9.toInt() xor (cpu + 1)
                var pos = 0
                while (running.get() && System.nanoTime() < deadlineNs) {
                    var step = 0
                    while (step < 1024) {
                        val v0 = buf[pos]
                        val v1 = buf[(pos + 37) and 16_383]
                        a = a * 1.0000001192092896 + v0 * 0.25 - b * 0.125
                        b = b * 0.9999998807907104 + v1 * 0.25 + a * 0.0625
                        h = (h * 16777619) xor (pos * 2654435761L).toInt()
                        if (a > 1e6 || a < -1e6) a *= 1e-6
                        if (b > 1e6 || b < -1e6) b *= 1e-6
                        buf[pos] = (a - b) * 0.5 + (h and 255) * 0.001
                        pos = (pos + 17) and 16_383
                        step++
                    }
                }
                // Prevent dead-code elimination by reading final accumulator into a volatile sink.
                loadSink = a + b + h
            }, "exyvolt-cal-cpu$cpu").apply {
                isDaemon = true
                start()
            }
        }
        ready.await(1L, TimeUnit.SECONDS)
        val pinScript = cpus.indices.mapNotNull { i ->
            val tid = tids[i].takeIf { it > 0 } ?: return@mapNotNull null
            val mask = Integer.toHexString(1 shl cpus[i])
            "taskset -p $mask $tid >/dev/null 2>&1"
        }.joinToString("; ")
        if (pinScript.isNotEmpty()) shell.exec("$pinScript; true")
        return CpuLoadHandle(running, threads)
    }

    @Volatile
    private var loadSink: Double = 0.0

    private suspend fun segment(sampler: String, durationUs: Long, cond: Condition, block: Int, loaded: Boolean): Raw {
        val res = shell.exec("$SNAP\necho =MEAS\n${sampler.replace("@DUR_US@", durationUs.toString())}\necho =END\n$SNAP")
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.DNA_ERR_BAT_READ, res.stderrText) },
            debugMessage = { "Falha na leitura da bateria: ${res.stderr}" }
        )
        val out = res.stdout
        val samples = DnaMath.parseSegment(out.substringAfter("=MEAS").substringBefore("=END")).samples
        return Raw(cond, block, loaded, out.substringBefore("=MEAS"), samples, out.substringAfter("=END"))
    }

    private companion object {
        const val BLOCKS = 4
        const val SETTLE_MS = 1_500L
        const val SEGMENT_US = 5_000_000L
        const val SEGMENT_US_SAMPLED = 6_000_000L
        const val MIN_SAMPLED_READINGS = 10
        const val LOAD_MAX_S = 14
        const val CPU_MIN_TARGET_KHZ = 1_200_000
        const val CPU_MAX_TARGET_KHZ = 2_100_000
        const val PENDING_FILE = "power_cal_lock.txt"

        /** Model counters and live clocks formatted for [PowerMath.parseCounters]. */
        val SNAP = ChipProfiles.current.powerCountersScript(withCur = true)
    }
}
