package com.exyvolt.app.core

import android.content.Context
import android.os.SystemClock
import android.system.Os
import androidx.compose.runtime.Immutable
import com.exyvolt.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import kotlin.coroutines.coroutineContext

@Immutable
data class SweepPointResult(
    val mhz: Int,
    val bestSafeMv: Double,
    val dropSteps: Int,
    val validatedRender: Boolean,
    val status: String,
    val failedRender: Boolean = false
)

@Immutable
data class AutoSweepProgress(
    val running: Boolean = false,
    val phase: String = "Pronto",
    val currentPointLabel: String = "",
    val progressFraction: Float = 0f,
    val results: List<SweepPointResult> = emptyList(),
    val logLines: List<String> = emptyList(),
    val fullAnalysisLog: String = "",
    val recommendedCurvaText: String? = null,
    val phaseUi: CoreText = CoreText.Res(CoreTextKey.SWEEP_READY),
    val currentPointLabelUi: CoreText = CoreText.EMPTY
)

/**
 * Auto-Sweep engine with a persistent single-threaded EGL context, automatic noisy-sample retry
 * (spread > 2.5%), cur_freq/thermal checks, and a full copyable analysis log.
 */
class AutoSweepEngine(
    private val context: Context,
    private val repo: KernelRepository,
    private val moduleEngine: ModuleEngine,
    private val bench: GpuBenchEngine = GpuBenchEngine(),
    private val shell: RootShell = RootShell(timeoutSeconds = 60L)
) {
    private val stateDir = File(context.filesDir, "sweep").apply { mkdirs() }
    /** Breadcrumb of the step under test ([SweepCrash.Breadcrumb]): survives on disk if Sweep crashes. */
    private val pendingFile = File(stateDir, "pending_sweep.txt")
    /** Line-by-line log of the active Sweep; tail up to interruption goes into the crash report. */
    private val logFile = File(stateDir, "sweep_log.txt")
    /** Report for the last interrupted Sweep until dismissed by the user. */
    private val reportFile = File(stateDir, "interrupted_report.txt")
    /** Per-clock step caps recorded from prior reboots ([SweepCrash.CrashCaps]). */
    private val capsFile = File(stateDir, "crash_caps.txt")
    private val bootHash: String? by lazy { SweepCrash.readBootHash() }

    companion object {
        /** Message for a chip whose profile does not yet support Auto-Sweep (manual tuning still works). */
        fun unavailableReason(profile: ChipProfile): String =
            "O Auto-Sweep ainda não foi adaptado ao ${profile.name}. Use o ajuste manual no Avançado."

        /** Max +1-step retries per clock in Phase 2 before reverting it to stock. */
        const val MAX_VALIDATION_BUMPS = 3

        const val GGUARD_FIRED = "/sys/module/te_gguard/parameters/fired"
    }

    private suspend fun readGpuCurKhz(): Int =
        shell.readFile("${HardwareSpec.GPU_DEVFREQ_DIR}/cur_freq")?.toIntOrNull() ?: 0

    /** G3D thermal sensor resolved by zone type (not hardcoded index). */
    private suspend fun readGpuTempC(): Double = repo.readG3dTempC() ?: 0.0

    private suspend fun readGuardFired(fallback: Int = 0): Int =
        shell.readFile(GGUARD_FIRED)?.toIntOrNull() ?: fallback

    /**
     * Persists current Sweep position and calls `sync` so the breadcrumb and partial log survive a
     * sudden GPU hang/reboot triggered by `sgpu`.
     */
    private suspend fun writeBreadcrumb(b: SweepCrash.Breadcrumb) {
        val crumb = b.copy(
            bootHash = bootHash,
            pid = android.os.Process.myPid(),
            uptimeMs = SystemClock.elapsedRealtime(),
            wallMs = System.currentTimeMillis()
        )
        runCatching { pendingFile.writeText(crumb.encode()) }
        shell.exec("sync")
    }

    private fun loadCapsFile(): SweepCrash.CrashCaps =
        runCatching { SweepCrash.CrashCaps.parse(capsFile.readText()) }.getOrDefault(SweepCrash.CrashCaps())

    /** Per-clock reboot caps: kHz -> Phase 1 max step. */
    suspend fun loadCaps(): Map<Int, Int> = withContext(Dispatchers.IO) { loadCapsFile().caps }

    suspend fun forgetCaps() {
        withContext(Dispatchers.IO) { capsFile.delete() }
    }

    /** Last interrupted Sweep report, if not yet dismissed. */
    suspend fun loadInterruption(): SweepCrash.Interruption? = withContext(Dispatchers.IO) {
        runCatching { SweepCrash.Interruption.decode(reportFile.readText()) }.getOrNull()
    }

    suspend fun dismissInterruption() {
        withContext(Dispatchers.IO) { reportFile.delete() }
    }

    /**
     * Recovers an unfinished Sweep breadcrumb. On a new boot, collects reset reason and previous
     * kernel log and records a per-clock cap; on the same boot (app killed), restores GPU to stock.
     * Persists the report and removes the breadcrumb; returns null when nothing needs recovery.
     * Must only be called while Sweep is idle (on app launch and at Sweep start).
     */
    suspend fun recoverInterrupted(): SweepCrash.Interruption? = withContext(Dispatchers.IO) {
        if (!pendingFile.exists()) return@withContext null
        val crumb = SweepCrash.Breadcrumb.parse(runCatching { pendingFile.readText() }.getOrDefault(""))
        val writtenMs = crumb?.wallMs ?: pendingFile.lastModified()
        val outcome = SweepCrash.classify(
            crumb, writtenMs, bootHash, android.os.Process.myPid(), SystemClock.elapsedRealtime(), System.currentTimeMillis()
        )
        if (outcome == SweepCrash.Outcome.OWN) {
            // Leftover from a Sweep in this process that already stopped: nothing happened to the device.
            pendingFile.delete()
            return@withContext null
        }
        val partial = runCatching { logFile.readLines() }.getOrDefault(emptyList()).filter { it.isNotBlank() }.takeLast(40)
        val report = if (outcome == SweepCrash.Outcome.REBOOT) {
            val info = SweepCrash.RebootInfo.parse(shell.exec(SweepCrash.rebootInfoScript()).stdout)
            val verdict = SweepCrash.judge(crumb, info, writtenMs)
            val cap = verdict.cap
            if (crumb != null && cap != null) {
                runCatching { capsFile.writeText(loadCapsFile().with(crumb.khz, cap, crumb.fingerprint).encode()) }
            }
            SweepCrash.buildReport(crumb, outcome, writtenMs, verdict, info, null, partial, BuildConfig.VERSION_NAME)
        } else {
            // App died with test UV active and GPU clock locked: restore stock immediately.
            val df = HardwareSpec.GPU_DEVFREQ_DIR
            val fired = shell.exec(
                "( f=\$(cat $GGUARD_FIRED 2>/dev/null); " +
                    "lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null; " +
                    "echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                    "lsmod | grep -q '^te_gguard ' && rmmod te_gguard 2>/dev/null; " +
                    "echo \"\${f:--}\" )"
            ).stdout.trim()
            runCatching { repo.disableGpuMods() }
            val same = SweepCrash.sameBootText(fired, shell.exec(SweepCrash.sameBootScript(context.packageName)).stdout)
            SweepCrash.buildReport(crumb, outcome, writtenMs, null, null, same, partial, BuildConfig.VERSION_NAME)
        }
        runCatching { reportFile.writeText(report.encode()) }
        pendingFile.delete()
        report
    }

    /** Locks GPU at [khz], stepping through [altKhz] first to force DVFS voltage reprogramming. */
    private suspend fun lockGpuFreq(khz: Int, altKhz: Int) {
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        shell.exec(
            "echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                "echo $altKhz > $df/max_freq; echo $altKhz > $df/min_freq; sleep 0.30; " +
                "echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                "echo $khz > $df/max_freq; echo $khz > $df/min_freq; sleep 0.30"
        )
    }

    suspend fun runFullAutoSweep(
        runValidation: Boolean = true,
        onProgress: (AutoSweepProgress) -> Unit
    ): AutoSweepProgress = withContext(Dispatchers.IO) {
        val allLogs = mutableListOf<String>()
        val results = mutableListOf<SweepPointResult>()

        // Recover any prior unfinished Sweep (report + cap) before starting a fresh run.
        val prior = runSuspendCatching { recoverInterrupted() }.getOrNull()
        runCatching { logFile.writeText("") }

        fun log(msg: String) {
            allLogs += msg
            // Append line by line so each breadcrumb sync flushes the log up to that point.
            runCatching { logFile.appendText(msg + "\n") }
        }

        fun emit(
            phase: String,
            label: String,
            frac: Float,
            phaseUi: CoreText = CoreText.Raw(phase),
            labelUi: CoreText = CoreText.Raw(label),
            recTxt: String? = null,
            running: Boolean = true
        ) {
            onProgress(
                AutoSweepProgress(
                    running = running,
                    phase = phase,
                    currentPointLabel = label,
                    progressFraction = frac.coerceIn(0f, 1f),
                    results = results.toList(),
                    logLines = allLogs.takeLast(80),
                    fullAnalysisLog = allLogs.joinToString("\n"),
                    recommendedCurvaText = recTxt,
                    phaseUi = phaseUi,
                    currentPointLabelUi = labelUi
                )
            )
        }

        fun mv(uv: Int) = "%.2f".format(uv / 1000.0)

        val uname = runCatching { Os.uname().release }.getOrNull() ?: "unknown"
        val siopKv = SiopSync.kv(shell.exec(SiopSync.syncScript()).stdout)
        val siopOff = siopKv["SIOP_FILE"] == "1"
        val siopPending = SiopSync.pending(siopKv)
        log("=== ExyVolt Auto-Sweep Log v${BuildConfig.VERSION_NAME} ===")
        log("kernel=$uname siop=${if (!siopOff) "ON" else if (siopPending) "OFF-PENDING" else "OFF"} g3d_init=${"%.1f".format(readGpuTempC())}C")
        prior?.let { log("WARN Auto-Sweep anterior interrompido: ${it.summary}") }
        if (!siopOff) {
            log("WARN SIOP ligado — desligue o switch SIOP no Painel para evitar teto termico!")
        } else if (siopPending) {
            log("WARN SIOP desligado depois que o SDHMS abriu: ele segue limitando ate reiniciar (Aplicar agora no Raio-X)")
        }

        val profile = ChipProfiles.current
        coreRequire(
            profile.autoSweep,
            uiText = { CoreText.Res(CoreTextKey.SWEEP_UNAVAILABLE_CHIP, profile.name) },
            debugMessage = { unavailableReason(profile) }
        )
        emit(
            "Preparando GPU",
            "Lendo fvmap e armando te_gguard...",
            0.03f,
            phaseUi = CoreText.Res(CoreTextKey.SWEEP_PHASE_PREPARING),
            labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_PREPARING)
        )
        repo.disableGpuMods()
        val live = repo.readLiveFvmap()
        val g3d = live.points.filter { it.domain == "G3D" }.sortedBy { it.index }
        val available = shell.exec("cat ${HardwareSpec.GPU_DEVFREQ_DIR}/available_frequencies 2>/dev/null").stdout
            .split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.filter { it > 0 }
        val plan = SweepPlan.forChip(profile, g3d, available)
        // Per-clock caps from prior reboots, bound to the stock fvmap; discard if stock changed.
        val fp = FvmapMath.fvmapFingerprint(g3d)
        val crashCaps = loadCapsFile().forTable(fp) ?: SweepCrash.CrashCaps(fp).also {
            runCatching { capsFile.delete() }
            log("limites de reinício apagados: a tabela de fábrica da GPU mudou")
        }
        if (crashCaps.caps.isNotEmpty()) {
            log("limites de reinício: " + crashCaps.caps.toSortedMap().entries.joinToString(" ") { "${it.key / 1000}MHz<=-${it.value}" })
        }
        log(
            "plano: ${profile.name}, ${plan.targets.size} clocks, " +
                if (plan is SweepPlan.PointSweep) "um ponto da fvmap por clock" else "clocks entre dois pontos medidos com os dois pontos juntos"
        )
        if (plan is SweepPlan.SegmentSweep) {
            // Driver clocks outside the fvmap range (102, 252, and 356 MHz on 1580): no points to lower.
            val outside = profile.gpuFreqsKhz.filter { k -> plan.targets.none { it.khz == k } }.sorted()
            if (outside.isNotEmpty()) log("fora da tabela, sem teste: ${outside.joinToString(" ") { "${it / 1000}" }} MHz")
        }

        val guardKo = moduleEngine.resolveReadyModule("te_gguard")
        val curveKo = moduleEngine.resolveReadyModule("te_curve")

        /** Approved steps per tested clock (kHz -> steps below stock, margin already deducted). */
        val limits = mutableMapOf<Int, Int>()
        /** Measured targets in result order. */
        val measured = mutableListOf<SweepTarget>()
        var targetsUv = plan.solve(limits)

        // Created here so an earlier failure cannot leak the EGL thread/context.
        val glExecutor = Executors.newSingleThreadExecutor()
        val glDispatcher = glExecutor.asCoroutineDispatcher()
        val runner = bench.PersistentComputeRunner(groups = 1024)

        try {
            val rGuard = shell.exec("insmod ${RootShell.shellQuote(guardKo)}")
            coreRequire(
                rGuard.isSuccess,
                uiText = { CoreText.Res(CoreTextKey.SWEEP_ERR_GUARD_ARM, rGuard.stderrText) },
                debugMessage = { "Falha ao armar te_gguard: ${rGuard.stderr}" }
            )

            // Open one persistent EGL context for all of Phase 1.
            withContext(glDispatcher) { runner.open() }

            /** Last observed te_gguard trigger count and timestamp so inter-step triggers are never missed. */
            var guardSeen = readGuardFired()
            var guardSeenNs = System.nanoTime()
            val timeline = GuardTimeline()

            /**
             * Polls te_gguard. Returns null if not triggered since last read; otherwise the shallowest
             * active step in the lookback window (see [GuardTimeline]), or 0 if only stock was active.
             */
            suspend fun pollGuard(): Int? {
                val g = readGuardFired(fallback = guardSeen)
                val now = System.nanoTime()
                val culprit = if (g > guardSeen) timeline.culprit(guardSeenNs, now) ?: 0 else null
                if (g > guardSeen) guardSeen = g
                guardSeenNs = now
                return culprit
            }

            /** Waits through sgpu's job timeout so delayed hangs from the previous step surface here. */
            suspend fun settleGuard(): Int? {
                val end = System.nanoTime() + GuardTimeline.SETTLE_MS * 1_000_000L
                while (System.nanoTime() < end && coroutineContext.isActive) {
                    delay(250L)
                    pollGuard()?.let { return it }
                }
                return null
            }

            suspend fun restoreStock() {
                shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
                timeline.restored(System.nanoTime())
            }

            for ((pos, target) in plan.targets.withIndex()) {
                if (!coroutineContext.isActive) break
                val khz = target.khz
                val mhz = target.mhz
                val hasLoop = target.ratioCheck
                val altKhz = target.altKhz
                val pointsTag = target.points.joinToString("+")
                val frac = 0.05f + (pos.toFloat() / plan.targets.size) * 0.60f

                var baselineRate: Double? = null
                var calibratedIters = 0
                var stockGolden: Long? = null
                var lastGoodStep = 0
                // A prior reboot happened at this clock: stop one step above the crashing step.
                val crashCap = crashCaps.capFor(khz, mhz)?.takeIf { it < target.maxSteps }
                val maxSt = crashCap ?: target.maxSteps
                var stopReason = when (crashCap) {
                    null -> "limite -${target.maxSteps}"
                    0 -> "limite de reinício (fábrica)"
                    else -> "limite de reinício (-$crashCap)"
                }
                if (crashCap != null) log("[${mhz}MHz] limite de reinício: para no -$crashCap")
                // GPU reset (te_gguard trigger) or GL error can invalidate the persistent EGL context;
                // recreate it so subsequent clocks do not fail at baseline.
                var needsGlReset = false
                var baselineRetried = false
                var deepestApplied = 0
                timeline.clear()

                /**
                 * Guard fired blaming [culprit] (0 or outside 1..[upTo] blames [upTo]): that step and
                 * all deeper ones fail.
                 */
                fun guardFail(culprit: Int, upTo: Int, late: Boolean) {
                    val c = if (culprit in 1..upTo) culprit else upTo
                    lastGoodStep = minOf(lastGoodStep, c - 1)
                    stopReason = (if (late) "guarda atrasada" else "guarda") + if (late || c < upTo) " (travou no -$c)" else ""
                    needsGlReset = true
                }

                var st = 0
                while (st <= maxSt) {
                    if (!coroutineContext.isActive) break
                    val testUv = target.stockUv - st * HardwareSpec.STEP_UV
                    emit(
                        "Fase 1 · Varredura",
                        "$mhz MHz @ ${mv(testUv)} mV (-$st)",
                        frac,
                        phaseUi = CoreText.Res(CoreTextKey.SWEEP_PHASE_1),
                        labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_P1_STEP, mhz, mv(testUv), st)
                    )

                    // Allow 120 ms for Compose RenderThread to finish the progress bar frame.
                    delay(120L)

                    // Trigger between the previous step and this one: hang came from an already-measured step.
                    val gap = pollGuard()
                    if (gap != null && st > 0) {
                        guardFail(gap, st - 1, late = true)
                        log("[${mhz}MHz] FAIL $stopReason, entre um passo e outro")
                        break
                    }

                    writeBreadcrumb(
                        SweepCrash.Breadcrumb(
                            phase = 1, khz = khz, mhz = mhz, points = pointsTag, step = st, margin = target.margin, uv = testUv,
                            stage = if (st == 0) SweepCrash.STAGE_BASELINE else SweepCrash.STAGE_MEASURE, fingerprint = fp
                        )
                    )

                    restoreStock()
                    if (st > 0) {
                        val vec = plan.testVector(target, st)
                        val ins = shell.exec("insmod ${RootShell.shellQuote(curveKo)} g3d=${FvmapMath.formatStepsParam(vec)}")
                        if (!ins.isSuccess) {
                            stopReason = "erro insmod"
                            break
                        }
                        timeline.applied(st, System.nanoTime())
                        deepestApplied = st
                    }

                    lockGpuFreq(khz, altKhz)

                    var res = withContext(glDispatcher) {
                        runner.measure(samples = 5, fixedIters = calibratedIters, expectedGolden = stockGolden)
                    }
                    // If spread across the 5 samples exceeded 2.5% (OS preemption), retry once.
                    if (res.ok && res.spreadPct > 2.5) {
                        val retry = withContext(glDispatcher) {
                            runner.measure(samples = 5, fixedIters = if (calibratedIters > 0) calibratedIters else res.calibratedIters, expectedGolden = stockGolden ?: res.goldenHash)
                        }
                        if (!retry.ok || retry.spreadPct < res.spreadPct) res = retry
                    }

                    val curAfter = readGpuCurKhz()
                    val tempC = readGpuTempC()
                    val fire = pollGuard()

                    if (st == 0) {
                        if (!res.ok || fire != null) {
                            val why = res.error ?: if (fire != null) "guarda" else "div=${res.divergences}"
                            if (!baselineRetried) {
                                // At stock there is no step to blame: likely recovery residue from a prior test.
                                // Wait for the GPU to settle, recreate the EGL context, and retry baseline once.
                                baselineRetried = true
                                log("[$mhz st=0] baseline falhou ($why): recria o contexto EGL e repete")
                                emit(
                                    "Fase 1 · Varredura",
                                    "$mhz MHz · esperando a GPU se recuperar",
                                    frac,
                                    phaseUi = CoreText.Res(CoreTextKey.SWEEP_PHASE_1),
                                    labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_P1_RECOVER, mhz)
                                )
                                settleGuard()
                                withContext(glDispatcher) {
                                    runner.close()
                                    runner.open()
                                }
                                pollGuard()
                                continue
                            }
                            stopReason = "falha baseline ($why)"
                            needsGlReset = fire != null || res.error != null
                            log("[$mhz st=0] FAIL $stopReason")
                            break
                        }
                        calibratedIters = res.calibratedIters
                        stockGolden = res.goldenHash
                        val res2 = withContext(glDispatcher) {
                            runner.measure(samples = 5, fixedIters = calibratedIters, expectedGolden = stockGolden)
                        }
                        val bestMinMs = minOf(res.minBatchMs, if (res2.ok) res2.minBatchMs else res.minBatchMs)
                        baselineRate = 1000.0 / bestMinMs.coerceAtLeast(0.01)
                        lastGoodStep = 0
                        log("[${mhz}MHz st=0 ${mv(testUv)}mV pts=$pointsTag] BASE min=${"%.2f".format(bestMinMs)}ms med=${"%.2f".format(res.medianBatchMs)}ms spr=${"%.1f".format(res.spreadPct)}% disp=$calibratedIters cur=$curAfter T=${"%.1f".format(tempC)}C")
                        st++
                        continue
                    }

                    if (fire != null) {
                        guardFail(fire, st, late = false)
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] FAIL $stopReason cur=$curAfter T=${"%.1f".format(tempC)}C")
                        break
                    }

                    if (curAfter > 0 && curAfter < khz) {
                        stopReason = "teto SO/SIOP (${curAfter / 1000}MHz)"
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] STOP $stopReason T=${"%.1f".format(tempC)}C")
                        break
                    }

                    // If st=-1 runs faster than baseline (e.g. noisy st=0), update baseline rate.
                    if (st == 1 && baselineRate != null && res.ok && res.ratePerSec > baselineRate) {
                        baselineRate = res.ratePerSec
                    }
                    var ratioPct = if (baselineRate != null && baselineRate > 0.0) {
                        (res.ratePerSec / baselineRate) * 100.0
                    } else 100.0

                    if (!res.ok) {
                        stopReason = res.error ?: "div=${res.divergences}"
                        needsGlReset = res.error != null
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] FAIL $stopReason cur=$curAfter T=${"%.1f".format(tempC)}C")
                        break
                    }

                    log(
                        "[${mhz}MHz st=-$st ${mv(testUv)}mV] " +
                            "min=${"%.2f".format(res.minBatchMs)}ms med=${"%.2f".format(res.medianBatchMs)}ms " +
                            "spr=${"%.1f".format(res.spreadPct)}% ratio=${"%.2f".format(ratioPct)}% " +
                            "cur=$curAfter T=${"%.1f".format(tempC)}C div=${res.divergences}"
                    )

                    if (hasLoop && ratioPct < 98.0) {
                        val confirm = withContext(glDispatcher) {
                            runner.measure(samples = 5, fixedIters = calibratedIters, expectedGolden = stockGolden)
                        }
                        val curAfter2 = readGpuCurKhz()
                        val fire2 = pollGuard()
                        if (fire2 != null) {
                            guardFail(fire2, st, late = false)
                            log("  -> CONFIRM FAIL $stopReason")
                            break
                        }
                        if (!confirm.ok) {
                            stopReason = confirm.error ?: "div=${confirm.divergences}"
                            needsGlReset = confirm.error != null
                            log("  -> CONFIRM FAIL $stopReason")
                            break
                        }
                        if (curAfter2 > 0 && curAfter2 < khz) {
                            stopReason = "teto SO/SIOP (${curAfter2 / 1000}MHz)"
                            log("  -> CONFIRM STOP $stopReason")
                            break
                        }
                        val ratio2 = if (baselineRate != null && baselineRate > 0.0) (confirm.ratePerSec / baselineRate) * 100.0 else 100.0
                        log("  -> CONFIRM min=${"%.2f".format(confirm.minBatchMs)}ms spr=${"%.1f".format(confirm.spreadPct)}% ratio2=${"%.2f".format(ratio2)}%")
                        ratioPct = maxOf(ratioPct, ratio2)
                        if (ratioPct < 98.0) {
                            stopReason = "CLDVFS (${"%.1f".format(ratioPct)}%)"
                            break
                        }
                    }

                    lastGoodStep = st
                    st++
                }

                // Restore stock and wait through sgpu's job timeout so delayed hangs from final steps
                // surface here instead of poisoning the next clock's baseline.
                restoreStock()
                if (deepestApplied > 0 && coroutineContext.isActive) {
                    writeBreadcrumb(
                        SweepCrash.Breadcrumb(
                            phase = 1, khz = khz, mhz = mhz, points = pointsTag, step = deepestApplied, margin = target.margin,
                            uv = target.stockUv - deepestApplied * HardwareSpec.STEP_UV, stage = SweepCrash.STAGE_SETTLE, fingerprint = fp
                        )
                    )
                    emit(
                        "Fase 1 · Varredura",
                        "$mhz MHz · conferindo a guarda",
                        frac,
                        phaseUi = CoreText.Res(CoreTextKey.SWEEP_PHASE_1),
                        labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_P1_GUARD, mhz)
                    )
                    settleGuard()?.let { c ->
                        guardFail(c, deepestApplied, late = true)
                        log("  -> $stopReason: este passo e os mais fundos reprovam")
                    }
                }

                val safeDrop = (lastGoodStep - target.margin).coerceAtLeast(0)
                val safeUv = target.stockUv - safeDrop * HardwareSpec.STEP_UV
                limits[khz] = safeDrop
                measured += target

                results += SweepPointResult(
                    mhz = mhz,
                    bestSafeMv = safeUv / 1000.0,
                    dropSteps = -safeDrop,
                    validatedRender = false,
                    status = "ok (-$safeDrop · $stopReason)"
                )
                log("=> RESULT ${mhz}MHz: ${mv(target.stockUv)} -> ${mv(safeUv)}mV (-$safeDrop) [$stopReason]")

                if (needsGlReset && coroutineContext.isActive) {
                    log("  -> recriando contexto EGL (reset da GPU / erro GL)")
                    delay(600L)
                    withContext(glDispatcher) {
                        runner.close()
                        runner.open()
                    }
                    pollGuard()
                }
            }

            withContext(glDispatcher) { runner.close() }
            targetsUv = plan.solve(limits)
            if (plan is SweepPlan.SegmentSweep) {
                log("curva pelos clocks medidos: " + targetsUv.withIndex().joinToString(" ") { (i, uv) -> "$i:${mv(uv)}" })
            }

            // === PHASE 2: FULL 3D VALIDATION ===
            if (runValidation && coroutineContext.isActive && results.isNotEmpty()) {
                /**
                 * (Re)loads te_curve with the current full curve. Also required after every failure:
                 * when te_gguard triggers it restores STOCK fvmap, so without reloading, subsequent
                 * clocks would be validated at stock voltage instead of UV.
                 */
                suspend fun loadFullCurve(): Boolean {
                    shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
                    return shell.exec("insmod ${RootShell.shellQuote(curveKo)} g3d=${FvmapMath.formatStepsParam(plan.steps(targetsUv))}").isSuccess
                }

                writeBreadcrumb(SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = 0, stage = SweepCrash.STAGE_LOAD, fingerprint = fp))
                if (loadFullCurve()) {
                    timeline.clear()
                    log("--- Fase 2: Validacao 3D (60k tri + mipmap + blend + checksum) ---")
                    val updated = results.toMutableList()
                    for ((pos, item) in updated.withIndex()) {
                        if (!coroutineContext.isActive) break
                        val target = measured[pos]
                        val khz = target.khz
                        val altKhz = target.validationAltKhz
                        val frac = 0.67f + (pos.toFloat() / updated.size) * 0.31f

                        var bumps = 0
                        var validated = false
                        var frames = 0
                        var lastError = ""
                        while (coroutineContext.isActive) {
                            val curUv = plan.voltageAt(target, targetsUv)
                            val suffix = if (bumps > 0) " (+$bumps)" else ""
                            emit(
                                "Fase 2 · Validação 3D",
                                "${item.mhz} MHz @ ${mv(curUv)} mV$suffix",
                                frac,
                                phaseUi = CoreText.Res(CoreTextKey.SWEEP_PHASE_2),
                                labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_P2_STEP, item.mhz, mv(curUv), suffix)
                            )

                            writeBreadcrumb(
                                SweepCrash.Breadcrumb(
                                    phase = 2, khz = khz, mhz = item.mhz, points = target.points.joinToString("+"),
                                    drop = plan.appliedDrop(target, targetsUv), margin = target.margin, uv = curUv,
                                    stage = SweepCrash.STAGE_VALIDATE, fingerprint = fp
                                )
                            )
                            lockGpuFreq(khz, altKhz)
                            // Previous clock already settled past job timeout, so any trigger here is unrelated.
                            if (pollGuard() != null) log("  -> guarda disparou antes de ${item.mhz}MHz (fora da janela de qualquer clock)")
                            val r3d = bench.runRender3dBench(durationMs = 4500L)
                            var fired = pollGuard() != null
                            if (r3d.ok && !fired) {
                                // Keep curve active through sgpu's job timeout so late hangs blame this clock.
                                emit(
                                    "Fase 2 · Validação 3D",
                                    "${item.mhz} MHz @ ${mv(curUv)} mV$suffix · conferindo a guarda",
                                    frac,
                                    phaseUi = CoreText.Res(CoreTextKey.SWEEP_PHASE_2),
                                    labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_P2_GUARD, item.mhz, mv(curUv), suffix)
                                )
                                fired = settleGuard() != null
                            }

                            if (r3d.ok && !fired) {
                                validated = true
                                frames = r3d.frames
                                log("[3D ${item.mhz}MHz ${mv(curUv)}mV] OK frames=${r3d.frames} div=0 g=+0")
                                break
                            }
                            lastError = if (fired) "guarda" else r3d.error ?: "div=${r3d.divergences}"
                            log("[3D ${item.mhz}MHz ${mv(curUv)}mV] FAIL $lastError")

                            // Back off by 1 step on this clock's deepest point so the solved curve changes.
                            val applied = plan.appliedDrop(target, targetsUv)
                            if (applied <= 0 || bumps >= MAX_VALIDATION_BUMPS) break
                            limits[khz] = minOf(limits[khz] ?: 0, applied - 1)
                            targetsUv = plan.solve(limits)
                            bumps++
                            log("  -> +1 passo (${mv(plan.voltageAt(target, targetsUv))}mV) e revalida")
                            if (fired) delay(600L)
                            writeBreadcrumb(SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = item.mhz, stage = SweepCrash.STAGE_LOAD, fingerprint = fp))
                            if (!loadFullCurve()) {
                                lastError = "erro insmod ao recarregar a curva"
                                break
                            }
                        }

                        if (!validated && coroutineContext.isActive) {
                            // Failed even after retries: revert this clock's points to stock (safe).
                            limits[khz] = 0
                            targetsUv = plan.solve(limits)
                            writeBreadcrumb(SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = item.mhz, stage = SweepCrash.STAGE_LOAD, fingerprint = fp))
                            loadFullCurve()
                            log("  -> ${item.mhz}MHz sem validação: mantido em fábrica (${mv(target.stockUv)}mV)")
                        }

                        val finalUv = plan.voltageAt(target, targetsUv)
                        updated[pos] = item.copy(
                            bestSafeMv = finalUv / 1000.0,
                            dropSteps = -((target.stockUv - finalUv) / HardwareSpec.STEP_UV),
                            validatedRender = validated,
                            status = when {
                                validated && bumps == 0 -> "validado 3D (${frames}q, 0 erros)"
                                validated -> "validado 3D após +$bumps passo(s)"
                                else -> "falhou 3D ($lastError) -> fábrica"
                            },
                            failedRender = !validated
                        )
                    }
                    // Backing off one clock may raise shared fvmap points used by others: refresh final voltages.
                    results.clear()
                    results.addAll(updated.mapIndexed { i, r ->
                        val finalUv = plan.voltageAt(measured[i], targetsUv)
                        r.copy(bestSafeMv = finalUv / 1000.0, dropSteps = -((measured[i].stockUv - finalUv) / HardwareSpec.STEP_UV))
                    })
                } else {
                    log("WARN Fase 2 pulada: falha no insmod da curva completa")
                }
            }

            // If cancelled between suspension points, never deliver a partial curve as completed.
            coroutineContext.ensureActive()

            val curvaText = plan.curvaText(BuildConfig.VERSION_NAME, targetsUv)

            pendingFile.delete()
            val done = AutoSweepProgress(
                running = false,
                phase = "Concluído",
                currentPointLabel = "Curva validada pronta",
                progressFraction = 1f,
                results = results.toList(),
                logLines = allLogs.takeLast(80),
                fullAnalysisLog = allLogs.joinToString("\n"),
                recommendedCurvaText = curvaText,
                phaseUi = CoreText.Res(CoreTextKey.SWEEP_DONE),
                currentPointLabelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_CURVE_READY)
            )
            onProgress(done)
            return@withContext done
        } finally {
            // NonCancellable: on Stop or app close, suspending cleanup calls would otherwise throw
            // CancellationException and leave experimental UV loaded with GPU devfreq locked.
            withContext(NonCancellable) {
                pendingFile.delete()
                runCatching { withContext(glDispatcher) { runner.close() } }
                glDispatcher.close()
                glExecutor.shutdownNow()
                val df = HardwareSpec.GPU_DEVFREQ_DIR
                shell.exec("echo 0 > $df/min_freq; echo 0 > $df/max_freq")
                shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
                shell.exec("lsmod | grep -q '^te_gguard ' && rmmod te_gguard 2>/dev/null || true")
                // Restore user-requested GPU clock bounds after releasing devfreq.
                runCatching { repo.restoreGpuClockRequest() }
            }
        }
    }
}
