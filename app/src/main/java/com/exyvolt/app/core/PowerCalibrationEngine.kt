package com.exyvolt.app.core

import android.content.Context
import androidx.compose.runtime.Immutable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

@Immutable
data class PowerCalState(
    val running: Boolean = false,
    val phase: String = "",
    val progress: Float = 0f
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

    private class Raw(val cond: Condition, val block: Int, val loaded: Boolean, val before: String, val samples: List<DnaMath.Sample>, val after: String)

    suspend fun run(kernel: String, onState: (PowerCalState) -> Unit): PowerCal = withContext(Dispatchers.IO) {
        fun progress(phase: String, p: Float) = onState(PowerCalState(running = true, phase = phase, progress = p.coerceIn(0f, 1f)))

        progress("Conferindo bateria...", 0.01f)
        batteryProblem()?.let { error(it) }
        val fg = probeFuelGauge() ?: error("O fuel gauge não expõe o contador de carga: a calibração precisa dele.")
        val coeffs = repo.readPowerCoeffs().ifEmpty { error("Coeficientes do modelo não encontrados no device tree.") }
        val boot = repo.readBootVoltTables()
        val sampler = loadSamplerScript(fg.path, repo.resolveG3dTempPath())
        val conditions = planConditions(coeffs.map { it.domain }.toSet() - "G3D")
        require(conditions.isNotEmpty()) { "Nenhum cluster com clock travável." }

        val raws = mutableListOf<Raw>()
        val order = DnaMath.abbaOrder(BLOCKS)
        val total = conditions.size * order.size
        val locked = mutableListOf<Limits>()
        var pids = emptyList<Int>()
        try {
            conditions.forEachIndexed { ci, cond ->
                val label = PowerMath.SHORT_LABELS[cond.domain] ?: cond.domain
                val limits = readLimits(cond)
                locked += limits
                persist(locked)
                try {
                    applyLock(cond, limits)
                    delay(800L)
                    order.forEachIndexed { i, loaded ->
                        val done = ci * order.size + i
                        progress("$label a ${cond.khz / 1000} MHz · bloco ${i / 4 + 1}/$BLOCKS · ${if (loaded) "carga" else "ocioso"}", 0.03f + 0.95f * done / total)
                        if (loaded) pids = startCpuLoad(cond.cpus)
                        try {
                            delay(SETTLE_MS)
                            raws += segment(sampler, cond, i / 4 + 1, loaded)
                        } finally {
                            withContext(NonCancellable) { stopCpuLoad(pids) }
                            pids = emptyList()
                        }
                        if (i % 4 == 3) batteryProblem()?.let { error(it) }
                    }
                } finally {
                    withContext(NonCancellable) { if (unlock(limits)) locked -= limits }
                    persist(locked)
                }
            }
        } finally {
            withContext(NonCancellable) {
                stopCpuLoad(pids)
                locked.toList().forEach { l -> if (runCatching { unlock(l) }.getOrDefault(false)) locked -= l }
                persist(locked)
            }
        }

        progress("Calculando...", 0.99f)
        val cal = compute(raws, coeffs, boot, fg.fgResistor, kernel)
        onState(PowerCalState(running = false, phase = "Concluída", progress = 1f))
        cal
    }

    private fun compute(
        raws: List<Raw>,
        coeffs: List<PowerCoeffs>,
        boot: Map<String, List<Pair<Int, Int>>>,
        fgResistor: Int?,
        kernel: String
    ): PowerCal {
        // Counter scale: pick the candidate matching driver current across the most segments.
        val lsb = raws.mapNotNull { r ->
            val rate = DnaMath.counterRatePerSecond(r.samples) ?: return@mapNotNull null
            val ref = DnaMath.meanDriverCurrentMa(r.samples) ?: return@mapNotNull null
            DnaMath.pickLsbMah(rate, ref, fgResistor)
        }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key
            ?: error("A escala do contador de carga não bateu com a corrente da bateria.")
        val conditions = raws.groupBy { it.cond }.map { (cond, rs) ->
            cond.domain to rs.mapNotNull { r ->
                val c0 = PowerMath.parseCounters(r.before) ?: return@mapNotNull null
                val c1 = PowerMath.parseCounters(r.after) ?: return@mapNotNull null
                val pb = PowerMath.breakdown(c0, c1, coeffs, boot, null) ?: return@mapNotNull null
                val bat = DnaMath.segmentPower(r.samples, lsb, null)?.takeIf { it.source == DnaMath.Source.COULOMB } ?: return@mapNotNull null
                CalSegment(r.block, r.loaded, bat.powerMw, pb.blocks.associate { it.domain to it.dynMw })
            }
        }
        val factors = PowerCalibration.solve(conditions)
        require(factors.isNotEmpty()) { "A medida não fechou (bateria instável ou o aparelho em uso). Tente de novo com o aparelho parado." }
        return PowerCal(factors.sortedBy { PowerMath.DISPLAY_ORDER.indexOf(it.domain) }, System.currentTimeMillis(), kernel)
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
            val khz = pick(p.drop(3).mapNotNull { it.toIntOrNull() }, CPU_TARGET_KHZ, max) ?: return@forEach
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
        require(v.size >= 4) { "Não consegui ler os limites de clock de ${c.domain}." }
        // Effective ceiling may be thermally capped; if the app has a saved request this boot, restore that.
        val req = repo.clockRequest(c.policy)
        val (min, max) = if (req != null) req.minKhz.coerceIn(v[2], v[3]) to req.maxKhz.coerceIn(v[2], v[3]) else v[0] to v[1]
        return Limits(d, min, max, v[2], v[3], minF, maxF, c.khz)
    }

    private suspend fun applyLock(c: Condition, l: Limits) {
        val r = shell.exec("echo ${l.hwMin} > ${l.minFile}; echo ${c.khz} > ${l.maxFile}; echo ${c.khz} > ${l.minFile}")
        require(r.isSuccess) { "Falha ao travar o clock de ${c.domain}: ${r.stderr}" }
    }

    // Pending locks: persisted before locking and cleared on unlock. If the app dies mid-run
    // (e.g. swiped from recents), the next launch restores bounds via [recoverInterrupted].
    private val pendingFile: File get() = File(context.filesDir, PENDING_FILE)

    private fun persist(locked: List<Limits>) {
        runCatching {
            if (locked.isEmpty()) {
                pendingFile.delete()
            } else {
                pendingFile.writeText(
                    locked.joinToString("\n") { l -> listOf(l.dir, l.minKhz, l.maxKhz, l.hwMin, l.hwMax, l.minFile, l.maxFile, l.lockKhz).joinToString("|") }
                )
            }
        }
    }

    /** Recovers saved clock bounds if a previous calibration was killed mid-run; returns true if any lock existed. */
    suspend fun recoverInterrupted(): Boolean = withContext(Dispatchers.IO) {
        val f = pendingFile
        if (!f.exists()) return@withContext false
        val pending = runCatching { f.readLines() }.getOrDefault(emptyList()).mapNotNull(::parseLimits)
        persist(pending.filterNot { unlock(it) })
        pending.isNotEmpty()
    }

    private fun parseLimits(line: String): Limits? {
        val p = line.trim().split('|')
        if (p.size != 8) return null
        val n = p.subList(1, 5).map { it.toIntOrNull() ?: return null }
        val lock = p[7].toIntOrNull() ?: return null
        // Allow only known clock-limit sysfs paths: the file is app-private, but drives root writes.
        val allowed = Regex("/sys/devices/system/cpu/cpufreq/policy\\d+/scaling_(min|max)_freq|" + Regex.escape(HardwareSpec.GPU_DEVFREQ_DIR) + "/(min|max)_freq")
        if (!allowed.matches(p[5]) || !allowed.matches(p[6])) return null
        return Limits(p[0], n[0], n[1], n[2], n[3], p[5], p[6], lock)
    }

    /**
     * Resets user bounds to hardware range; if the effective value then rises past the saved bound,
     * the old bound was a user limit and is written back. cpufreq writes only queue a kernel policy
     * update work item, so an immediate read often returns the stale locked value; wait for it to
     * leave lockKhz before comparing and double-check after 0.2 s.
     */
    private suspend fun unlock(l: Limits): Boolean {
        val gpu = l.dir == HardwareSpec.GPU_DEVFREQ_DIR
        // With a saved app request, restore it directly: thermal caps could hold effective below it
        // and the comparison below would otherwise leave the user limit at hwMax.
        val requested = repo.clockRequest(if (gpu) "G3D" else l.dir.substringAfterLast('/')) != null
        return shell.exec(
            """
            settle() { i=0; while [ ${'$'}i -lt 20 ]; do read -r v < ${'$'}1; [ "${'$'}v" != "${l.lockKhz}" ] && return 0; sleep 0.05; i=${'$'}((i + 1)); done; return 0; }
            echo ${if (gpu) 0 else l.hwMin} > ${l.minFile}
            echo ${l.hwMax} > ${l.maxFile}
            ${if (gpu) "echo ${l.hwMin} > ${l.minFile}" else ":"}
            ${if (requested) "echo ${l.maxKhz} > ${l.maxFile}; echo ${l.minKhz} > ${l.minFile}" else ":"}
            settle ${l.maxFile}; settle ${l.minFile}
            read -r v < ${l.maxFile}; [ "${'$'}v" -gt ${l.maxKhz} ] && echo ${l.maxKhz} > ${l.maxFile}
            read -r v < ${l.minFile}; [ "${'$'}v" -lt ${l.minKhz} ] && echo ${l.minKhz} > ${l.minFile}
            sleep 0.2
            read -r v < ${l.maxFile}; [ "${'$'}v" -gt ${l.maxKhz} ] && echo ${l.maxKhz} > ${l.maxFile}
            read -r v < ${l.minFile}; [ "${'$'}v" -lt ${l.minKhz} ] && echo ${l.minKhz} > ${l.minFile}
            true
            """.trimIndent()
        ).isSuccess
    }

    /** One shell loop per core pinned with taskset; each exits automatically after [LOAD_MAX_S]. */
    private suspend fun startCpuLoad(cpus: List<Int>): List<Int> {
        val loop = "e=\$((\${EPOCHREALTIME%.*} + $LOAD_MAX_S)); while [ \${EPOCHREALTIME%.*} -lt \$e ]; do :; done"
        val script = cpus.joinToString("\n") { c -> "taskset ${Integer.toHexString(1 shl c)} sh -c '$loop' > /dev/null 2>&1 & echo \$!" }
        return shell.exec(script).stdout.lines().mapNotNull { it.trim().toIntOrNull() }
    }

    private suspend fun stopCpuLoad(pids: List<Int>) {
        if (pids.isNotEmpty()) shell.exec("kill ${pids.joinToString(" ")} 2>/dev/null; true")
    }

    private suspend fun segment(sampler: String, cond: Condition, block: Int, loaded: Boolean): Raw {
        val res = shell.exec("$SNAP\necho =MEAS\n${sampler.replace("@DUR_US@", SEGMENT_US.toString())}\necho =END\n$SNAP")
        require(res.isSuccess) { "Falha na leitura da bateria: ${res.stderr}" }
        val out = res.stdout
        val samples = DnaMath.dropTornReads(DnaMath.parseSegment(out.substringAfter("=MEAS").substringBefore("=END")).samples)
        return Raw(cond, block, loaded, out.substringBefore("=MEAS"), samples, out.substringAfter("=END"))
    }

    private fun loadSamplerScript(fgPath: String, tempPath: String?): String {
        val raw = context.assets.open("scripts/dna_sample.sh").bufferedReader().use { it.readText() }
        return raw
            .replace("@FG@", fgPath)
            .replace("@BAT@", HardwareSpec.BAT_DIR)
            .replace("@GPUFREQ@", "${HardwareSpec.GPU_DEVFREQ_DIR}/cur_freq")
            .replace("@TEMP@", tempPath.orEmpty())
    }

    private data class FuelGauge(val path: String, val fgResistor: Int?)

    private suspend fun probeFuelGauge(): FuelGauge? {
        val out = shell.exec(
            """
            for f in /sys/class/power_supply/*/fg_data; do
              [ -r "${'$'}f" ] && grep -qi '^0x4d:' "${'$'}f" && { echo "FG=${'$'}f"; break; }
            done
            for p in /sys/firmware/devicetree/base/*/*fuelgauge*/fuelgauge,fg_resistor /sys/firmware/devicetree/base/*fuelgauge*/fuelgauge,fg_resistor; do
              [ -f "${'$'}p" ] && { echo "R=$(od -An -tu1 "${'$'}p")"; break; }
            done
            """.trimIndent()
        ).stdout
        val path = out.lineSequence().firstOrNull { it.startsWith("FG=") }?.removePrefix("FG=")?.trim() ?: return null
        val bytes = out.lineSequence().firstOrNull { it.startsWith("R=") }?.removePrefix("R=")
            ?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }.orEmpty()
        val resistor = if (bytes.size == 4) bytes.fold(0) { acc, b -> (acc shl 8) or b }.takeIf { it in 1..50 } else null
        return FuelGauge(path, resistor)
    }

    private suspend fun batteryProblem(): String? {
        val out = shell.exec(
            "cat ${HardwareSpec.BAT_DIR}/status 2>/dev/null; " +
                "for s in ac usb wireless pogo; do cat /sys/class/power_supply/${'$'}s/online 2>/dev/null; done"
        ).stdout.lines().map { it.trim() }.filter { it.isNotEmpty() }
        val status = out.firstOrNull().orEmpty()
        val plugged = out.drop(1).any { it == "1" }
        return when {
            plugged || status.equals("Charging", true) || status.equals("Full", true) ->
                "Desconecte o carregador: a calibração mede o consumo pela bateria."
            !status.equals("Discharging", true) && status.isNotEmpty() ->
                "A bateria não está descarregando ($status). Desconecte o carregador e desligue a Pausa de carga."
            else -> null
        }
    }

    private companion object {
        const val BLOCKS = 3
        const val SETTLE_MS = 1_500L
        const val SEGMENT_US = 5_000_000L
        const val LOAD_MAX_S = 12
        const val CPU_TARGET_KHZ = 1_824_000
        const val PENDING_FILE = "power_cal_lock.txt"

        /** Model counters and live clocks formatted for [PowerMath.parseCounters]. */
        val SNAP = ChipProfiles.current.powerCountersScript(withCur = true)
    }
}
