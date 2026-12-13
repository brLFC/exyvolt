package com.exyvolt.app.core

import android.content.Context
import android.os.SystemClock
import android.system.Os
import androidx.compose.runtime.Immutable
import com.exyvolt.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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
 * GPU Auto-Sweep engine with:
 * - persistent single-threaded robust EGL context + 100%-lane VALU/SFU/LDS compute checksums;
 * - stock-referenced full-framebuffer 3D render validation in Phase 2;
 * - pre/post clock-residency, TMU cooling, and SIOP verification (`SweepGuards`);
 * - multi-layer GPU fault detection (`te_gguard` + read-only `gpu_info` + incremental `dmesg` +
 *   `GLES32.glGetGraphicsResetStatus()`) and live `fvmap` SRAM verification;
 * - forced DVFS clock bounce on stock restore before settle windows and module unload.
 */
class AutoSweepEngine(
    private val context: Context,
    private val repo: KernelRepository,
    private val moduleEngine: ModuleEngine,
    private val bench: GpuBenchEngine = GpuBenchEngine(),
    private val heavyBench: Heavy3dBench = Heavy3dBench(),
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
        const val MAX_VALIDATION_BUMPS = 5

        /** Max bounded thermal cooldown waits per clock before stopping on persistent thermal cap. */
        const val MAX_COOLDOWNS_PER_CLOCK = 2

        /** Max duration of a single thermal cooldown wait (ms) when `thermal-gpufreq-0 > 0`. */
        const val MAX_COOLDOWN_MS = 20_000L

        const val GGUARD_FIRED = "/sys/module/te_gguard/parameters/fired"
        private const val CURVE_TABLE = "/sys/module/te_curve/parameters/table"
    }

    /** G3D thermal sensor resolved by zone type (not hardcoded index). */
    private suspend fun readGpuTempC(): Double = repo.readG3dTempC() ?: 0.0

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
            // App died with test UV active and GPU clock locked: restore stock, bounce clock, then disarm guard.
            repo.ensureGpuOnlyCurve()
            val df = HardwareSpec.GPU_DEVFREQ_DIR
            val minKhz = ChipProfiles.current.gpuMinKhz
            val fired = shell.exec(
                "( f=\$(cat $GGUARD_FIRED 2>/dev/null); " +
                    "lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null; " +
                    "echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                    "echo $minKhz > $df/max_freq; echo $minKhz > $df/min_freq; sleep 0.25; " +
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

    private data class FaultHit(val culprit: Int, val delta: SweepGuards.FaultDelta)

    /** Narrow time window captured by the concurrent 250 ms `te_gguard/fired` watcher during compute. */
    private data class GuardWatchWindow(val lastCleanNs: Long, val firstFiredNs: Long?)

    private fun mv(uv: Int) = "%.2f".format(uv / 1000.0)
    private fun fmtPct(p: Double?) = p?.let { "${"%.1f".format(it)}%" } ?: "-"
    private fun fmtTemp(t: Double?) = t?.let { "${"%.1f".format(it)}C" } ?: "${"%.1f".format(0.0)}C"

    private suspend fun runPhase2Validation(
        profile: ChipProfile,
        plan: SweepPlan,
        curveKo: String,
        fp: String?,
        phase2Only: Boolean,
        glDispatcher: kotlinx.coroutines.CoroutineDispatcher,
        heavyRunner: Heavy3dBench.PersistentHeavy3dRunner,
        results: MutableList<SweepPointResult>,
        measured: List<SweepTarget>,
        limits: MutableMap<Int, Int>,
        effectiveMargins: Map<Int, Int>,
        initialTargetsUv: List<Int>,
        log: (String) -> Unit,
        emit: (String, String, Float, CoreText, CoreText) -> Unit,
        readClockSnap: suspend () -> SweepGuards.ClockSnapshot,
        pollFaults: suspend (GuardWatchWindow?) -> FaultHit?,
        measureWatched: suspend (() -> GpuBenchResult) -> Pair<GpuBenchResult, GuardWatchWindow>,
        settleFaults: suspend () -> FaultHit?,
        restoreStock: suspend (Int?) -> Unit,
        verifyLiveFvmap: suspend (Map<Int, Int>) -> String?,
        waitForThermalHeadroom: suspend (Int, Int, String, CoreText, Float) -> SweepGuards.ClockSnapshot,
        clearTimeline: () -> Unit
    ): List<Int> {
        var targetsUv = initialTargetsUv
        val p2Base = if (phase2Only) 0.08f else 0.67f
        val p2Span = if (phase2Only) 0.90f else 0.31f
        // Capture stock-voltage golden reference BEFORE loading te_curve so frame-0
        // UV artifacts and dropped draws are detected immediately on every Phase 2 clock.
        restoreStock(profile.gpuMinKhz)
        emit(
            "Fase 2 · Validação 3D",
            "Capturando referência 3D de fábrica...",
            if (phase2Only) 0.06f else 0.66f,
            CoreText.Res(CoreTextKey.SWEEP_PHASE_2),
            CoreText.Res(CoreTextKey.SWEEP_DETAIL_P2_GOLDEN)
        )
        withContext(glDispatcher) { heavyRunner.open() }
        val goldenCapture = withContext(glDispatcher) { heavyRunner.captureGolden() }
        val cfg3d = heavyBench.config
        val stock3dGolden = if (goldenCapture.ok && goldenCapture.goldenHash != null) {
            log("[3D GOLDEN ${cfg3d.label}] hash=0x${goldenCapture.goldenHash.toULong().toString(16)} frames=${goldenCapture.frames} (fábrica)")
            goldenCapture.goldenHash
        } else {
            log("WARN [3D GOLDEN ${cfg3d.label}] captura em fábrica falhou (${goldenCapture.error ?: "div=${goldenCapture.divergences}"}); usando autoverificação por clock")
            null
        }

        /**
         * (Re)loads `te_curve` with the current full curve and verifies live `fvmap` SRAM.
         * Required after every guard trigger because `te_gguard` restores STOCK `fvmap`.
         */
        suspend fun loadFullCurve(): Boolean {
            shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
            val r = shell.exec("insmod ${RootShell.shellQuote(curveKo)} g3d=${FvmapMath.formatStepsParam(plan.steps(targetsUv))}")
            if (!r.isSuccess) return false
            val expectedAll = targetsUv.indices.associateWith { targetsUv[it] }
            val fvErr = verifyLiveFvmap(expectedAll)
            if (fvErr != null) {
                log("WARN loadFullCurve: $fvErr")
                return false
            }
            return true
        }

        writeBreadcrumb(SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = 0, stage = SweepCrash.STAGE_LOAD, fingerprint = fp))
        if (loadFullCurve()) {
            clearTimeline()
            log("--- Fase 2: Validacao 3D pesada (${cfg3d.label} Deferred PBR + ${cfg3d.lightCount} luzes + PCF 5x5 + Bloom + 100% hash vs fabrica + clock) ---")
            val updated = results.toMutableList()
            for ((pos, item) in updated.withIndex()) {
                if (!coroutineContext.isActive) break
                val target = measured[pos]
                val khz = target.khz
                val altKhz = target.validationAltKhz
                val frac = p2Base + (pos.toFloat() / updated.size) * p2Span

                var bumps = 0
                var cooldownsUsed = 0
                var validated = false
                var frames = 0
                var lastError = ""
                while (coroutineContext.isActive) {
                    val curUv = plan.voltageAt(target, targetsUv)
                    val expectedClockUv = target.points.associateWith { targetsUv[it] }
                    val suffix = if (bumps > 0) " (+$bumps)" else ""
                    emit(
                        "Fase 2 · Validação 3D",
                        "${item.mhz} MHz @ ${mv(curUv)} mV$suffix",
                        frac,
                        CoreText.Res(CoreTextKey.SWEEP_PHASE_2),
                        CoreText.Res(CoreTextKey.SWEEP_DETAIL_P2_STEP, item.mhz, mv(curUv), suffix)
                    )

                    // Poll BEFORE locking khz: if an unrelated fault fired while idle and
                    // te_gguard restored stock fvmap, immediately reload te_curve before testing!
                    val preHit = pollFaults(null)
                    if (preHit != null) {
                        log("  -> falha antes de ${item.mhz}MHz (${preHit.delta.summary()})")
                        if (preHit.delta.fvmapRestoredByGuard || verifyLiveFvmap(expectedClockUv) != null) {
                            log("  -> recarregando curva UV antes de testar ${item.mhz}MHz")
                            if (!loadFullCurve()) {
                                lastError = "erro insmod ao recarregar a curva"
                                break
                            }
                        }
                    }

                    val preClk = readClockSnap()
                    if (preClk.isThermallyThrottled() && preClk.isMaxCapped(khz) && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                        cooldownsUsed++
                        waitForThermalHeadroom(khz, item.mhz, "Fase 2 · Validação 3D", CoreText.Res(CoreTextKey.SWEEP_PHASE_2), frac)
                    }

                    writeBreadcrumb(
                        SweepCrash.Breadcrumb(
                            phase = 2, khz = khz, mhz = item.mhz, points = target.points.joinToString("+"),
                            drop = plan.appliedDrop(target, targetsUv), margin = effectiveMargins[khz] ?: target.margin, uv = curUv,
                            stage = SweepCrash.STAGE_VALIDATE, fingerprint = fp
                        )
                    )
                    lockGpuFreq(khz, altKhz)

                    // Any fault during lockGpuFreq (entering UV at khz) belongs to THIS clock!
                    val lockHit = pollFaults(null)
                    val lockFvErr = if (lockHit == null) verifyLiveFvmap(expectedClockUv) else null
                    var r3d: GpuBenchResult? = null
                    var clkVerdict: SweepGuards.ClockVerdict? = null
                    var runHit: FaultHit? = lockHit
                    var runFvErr: String? = lockFvErr
                    var tempEndC: Double? = null

                    if (runHit == null && runFvErr == null) {
                        val clkBefore = readClockSnap()
                        val stillActive = AtomicBoolean(true)
                        val (benchRes, watch3d) = try {
                            measureWatched {
                                heavyRunner.measure(
                                    durationMs = 4500L,
                                    expectedGolden = stock3dGolden,
                                    isActive = { stillActive.get() }
                                )
                            }
                        } finally {
                            stillActive.set(false)
                        }
                        val clkAfter = readClockSnap()
                        tempEndC = clkAfter.tempC
                        r3d = benchRes
                        clkVerdict = SweepGuards.evaluateClockWindow(khz, clkBefore, clkAfter)
                        runHit = pollFaults(watch3d)
                        if (runHit == null) runFvErr = verifyLiveFvmap(expectedClockUv)
                    }

                    // Clock throttled without a GPU fault/render error: cool down on TMU cap and retry,
                    // or reject validation (never approve a clock validated at a lower frequency!).
                    if (runHit == null && runFvErr == null && r3d?.ok == true && clkVerdict != null && !clkVerdict.held) {
                        if (clkVerdict.status == SweepGuards.ClockStatus.THERMAL_CAP && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                            cooldownsUsed++
                            log("[3D ${item.mhz}MHz ${mv(curUv)}mV] ${clkVerdict.reasonTag()}: esfriando e repetindo")
                            waitForThermalHeadroom(khz, item.mhz, "Fase 2 · Validação 3D", CoreText.Res(CoreTextKey.SWEEP_PHASE_2), frac)
                            continue
                        }
                        lastError = clkVerdict.reasonTag()
                        log("[3D ${item.mhz}MHz ${mv(curUv)}mV] FAIL $lastError T=${fmtTemp(tempEndC)}")
                        // Clock cap is external (SIOP/TMU/QoS), not fixed by raising UV steps.
                        break
                    }

                    if (runHit == null && runFvErr == null && r3d?.ok == true) {
                        // Keep curve active through sgpu's job timeout so late hangs blame this clock.
                        emit(
                            "Fase 2 · Validação 3D",
                            "${item.mhz} MHz @ ${mv(curUv)} mV$suffix · conferindo a guarda",
                            frac,
                            CoreText.Res(CoreTextKey.SWEEP_PHASE_2),
                            CoreText.Res(CoreTextKey.SWEEP_DETAIL_P2_GUARD, item.mhz, mv(curUv), suffix)
                        )
                        runHit = settleFaults()
                        if (runHit == null) runFvErr = verifyLiveFvmap(expectedClockUv)
                    }

                    if (runHit == null && runFvErr == null && r3d?.ok == true) {
                        validated = true
                        frames = r3d.frames
                        log(
                            "[3D ${item.mhz}MHz ${mv(curUv)}mV] OK frames=${r3d.frames} (${"%.1f".format(r3d.ratePerSec)}fps) div=0 " +
                                "res=${fmtPct(clkVerdict?.targetResidencyPct)} T=${fmtTemp(tempEndC)} g=+0"
                        )
                        break
                    }

                    lastError = when {
                        runHit != null -> runHit.delta.summary().ifBlank { "guarda" }
                        runFvErr != null -> runFvErr
                        r3d != null -> r3d.error ?: "div=${r3d.divergences}"
                        else -> "erro desconhecido"
                    }
                    log("[3D ${item.mhz}MHz ${mv(curUv)}mV] FAIL $lastError")

                    // Recreate the persistent heavy 3D EGL context after a GPU reset or GL error.
                    if (runHit != null || r3d?.error != null) {
                        delay(600L)
                        withContext(glDispatcher) {
                            heavyRunner.close()
                            heavyRunner.open()
                        }
                        pollFaults(null)
                    }

                    // Back off by 1 step on this clock's deepest point so the solved curve changes.
                    val applied = plan.appliedDrop(target, targetsUv)
                    if (applied <= 0 || bumps >= MAX_VALIDATION_BUMPS) break
                    limits[khz] = minOf(limits[khz] ?: 0, applied - 1)
                    targetsUv = plan.solve(limits)
                    bumps++
                    log("  -> +1 passo (${mv(plan.voltageAt(target, targetsUv))}mV) e revalida")
                    writeBreadcrumb(SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = item.mhz, stage = SweepCrash.STAGE_LOAD, fingerprint = fp))
                    if (!loadFullCurve()) {
                        lastError = "erro insmod ao recarregar a curva"
                        break
                    }
                }

                if (!validated && coroutineContext.isActive) {
                    // Failed even after retries (or could not hold target clock): revert to stock (safe).
                    limits[khz] = 0
                    targetsUv = plan.solve(limits)
                    writeBreadcrumb(SweepCrash.Breadcrumb(phase = 2, khz = 0, mhz = item.mhz, stage = SweepCrash.STAGE_LOAD, fingerprint = fp))
                    loadFullCurve()
                    log("  -> ${item.mhz}MHz sem validação ($lastError): mantido em fábrica (${mv(target.stockUv)}mV)")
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
        return targetsUv
    }

    suspend fun runFullAutoSweep(
        runValidation: Boolean = true,
        phase2Only: Boolean = false,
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

        val uname = runCatching { Os.uname().release }.getOrNull() ?: "unknown"
        val siopKv = SiopSync.kv(shell.exec(SiopSync.syncScript()).stdout)
        val siopOff = SiopSync.disabled(siopKv["SIOP_FILE"])
        val siopPending = SiopSync.pending(siopKv)
        log("=== ExyVolt Auto-Sweep Log v${BuildConfig.VERSION_NAME} ===")
        log("kernel=$uname siop=${when { siopOff == null -> "UNKNOWN"; !siopOff -> "ON"; siopPending -> "OFF-PENDING"; else -> "OFF" }} g3d_init=${"%.1f".format(readGpuTempC())}C")
        prior?.let { log("WARN Auto-Sweep anterior interrompido: ${it.summary}") }
        if (siopOff == false) {
            log("WARN SIOP ligado — podem ocorrer limites térmicos de frequência.")
        } else if (siopPending) {
            log("WARN SIOP pendente — SDHMS ainda não recarregou a configuração.")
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
        val savedCurveForReval = if (phase2Only) repo.loadUsableCurve() else null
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
            "plano: ${profile.name}, ${plan.targets.size} clocks, piso_gpu=${mv(plan.gpuFloorUv)}mV, " +
                if (plan is SweepPlan.PointSweep) "um ponto da fvmap por clock" else "clocks entre dois pontos medidos com os dois pontos juntos"
        )
        if (plan is SweepPlan.SegmentSweep) {
            // Driver clocks outside the fvmap range (102, 252, and 356 MHz on 1580): no points to lower.
            val outside = profile.gpuFreqsKhz.filter { k -> plan.targets.none { it.khz == k } }.sorted()
            if (outside.isNotEmpty()) log("fora da tabela, sem teste: ${outside.joinToString(" ") { "${it / 1000}" }} MHz")
        }

        val guardKo = moduleEngine.resolveReadyModule("te_gguard")
        val curveKo = moduleEngine.resolveReadyModule("te_curve")
        val g3dTempPath = repo.resolveG3dTempPath()
        val clockScript = SweepGuards.clockSnapshotScript(profile, g3dTempPath)
        val faultScript = SweepGuards.faultSnapshotScript()

        /** Approved steps per tested clock (kHz -> steps below stock, margin already deducted). */
        val limits = mutableMapOf<Int, Int>()
        /** Effective Phase 1 margin used per clock (kept for accurate Phase 2 crash-cap breadcrumbs). */
        val effectiveMargins = mutableMapOf<Int, Int>()
        /** Measured targets in result order. */
        val measured = mutableListOf<SweepTarget>()
        var targetsUv = plan.solve(limits)

        // Created here so an earlier failure cannot leak the EGL thread/context.
        val glExecutor = Executors.newSingleThreadExecutor()
        val glDispatcher = glExecutor.asCoroutineDispatcher()
        val runner = bench.PersistentComputeRunner(groups = 1024)
        val heavyRunner = heavyBench.PersistentHeavy3dRunner()

        try {
            val rGuard = shell.exec("insmod ${RootShell.shellQuote(guardKo)}")
            coreRequire(
                rGuard.isSuccess,
                uiText = { CoreText.Res(CoreTextKey.SWEEP_ERR_GUARD_ARM, rGuard.stderrText) },
                debugMessage = { "Falha ao armar te_gguard: ${rGuard.stderr}" }
            )
            // Block userspace HyPer/SDHMS gpu_max_clock caps during the sweep while keeping
            // kernel TMU, AFM, and SMPL_WARN hardware protections fully active.
            if (runSuspendCatching { repo.isolateGpuMaxClockForTest(profile.gpuMaxKhz) }.getOrDefault(false)) {
                log("clock_lock: isolated /sys/kernel/gpu/gpu_max_clock (0444 @ ${profile.gpuMaxKhz / 1000} MHz)")
            }

            // Open persistent robust EGL context for Phase 1 only when running full sweep.
            if (!phase2Only) withContext(glDispatcher) { runner.open() }

            // Seed multi-layer fault baseline (te_gguard + gpu_info + pre-existing dmesg faults).
            var faultSnap = SweepGuards.parseFaultSnapshot(shell.exec(faultScript).stdout)
            val seenDmesg = LinkedHashSet(faultSnap.dmesgFaults)
            var guardSeenNs = System.nanoTime()
            val timeline = GuardTimeline()
            val hasGpuInfo = faultSnap.gpuInfo.isNotEmpty()
            log("guards: te_gguard + dmesg + GLES32_reset" + if (hasGpuInfo) " + gpu_info(${faultSnap.gpuInfo.keys.joinToString(",")})" else "")

            suspend fun readClockSnap(): SweepGuards.ClockSnapshot =
                SweepGuards.parseClockSnapshot(shell.exec(clockScript).stdout)

            /**
             * Polls all kernel GPU fault layers (`te_gguard`, `gpu_info`, incremental `dmesg`).
             * Returns null if clean; otherwise blames the shallowest active step in [GuardTimeline].
             * When [watch] narrowed the `te_gguard/fired` transition during a long `glFinish()`
             * block, uses that exact ~250 ms window for `te_gguard` triggers instead of reaching
             * an extra 5+ seconds back into already-completed steps.
             */
            suspend fun pollFaults(watch: GuardWatchWindow? = null): FaultHit? {
                val cur = SweepGuards.parseFaultSnapshot(
                    shell.exec(faultScript).stdout,
                    fallbackGuardFired = faultSnap.guardFired
                )
                val delta = SweepGuards.diffFaults(faultSnap.copy(dmesgFaults = seenDmesg), cur)
                if (cur.dmesgFaults.isNotEmpty()) {
                    seenDmesg.addAll(cur.dmesgFaults)
                    while (seenDmesg.size > 400) {
                        val it = seenDmesg.iterator()
                        if (it.hasNext()) {
                            it.next()
                            it.remove()
                        } else break
                    }
                }
                faultSnap = cur
                val now = System.nanoTime()
                val hit = if (delta.anyFault) {
                    val fromNs = if (delta.guardFiredDelta > 0 && watch != null) {
                        maxOf(guardSeenNs, watch.lastCleanNs)
                    } else {
                        guardSeenNs
                    }
                    val toNs = if (delta.guardFiredDelta > 0 && watch?.firstFiredNs != null) {
                        watch.firstFiredNs
                    } else {
                        now
                    }
                    FaultHit(timeline.culprit(fromNs, toNs) ?: 0, delta)
                } else {
                    null
                }
                guardSeenNs = now
                return hit
            }

            /**
             * Runs [block] on [glDispatcher] while a lightweight 250 ms watcher polls only
             * `te_gguard/parameters/fired` so a 5-second GPU timeout pinpoints `t_fire` within
             * ±0.25 s instead of inflating the [GuardTimeline] lookback window by the hang duration.
             */
            suspend fun measureWatched(block: () -> GpuBenchResult): Pair<GpuBenchResult, GuardWatchWindow> = coroutineScope {
                val baseFired = faultSnap.guardFired
                val lastClean = java.util.concurrent.atomic.AtomicLong(guardSeenNs)
                val firstFired = java.util.concurrent.atomic.AtomicLong(-1L)
                val watcher = launch(Dispatchers.IO) {
                    delay(250L)
                    while (isActive) {
                        val f = shell.readFile(GGUARD_FIRED)?.trim()?.toIntOrNull()
                        val t = System.nanoTime()
                        if (f != null) {
                            if (f > baseFired) {
                                firstFired.compareAndSet(-1L, t)
                                break
                            }
                            lastClean.set(t)
                        }
                        delay(250L)
                    }
                }
                val res = try {
                    withContext(glDispatcher) { block() }
                } finally {
                    watcher.cancel()
                }
                val firedAt = firstFired.get().takeIf { it >= 0L }
                res to GuardWatchWindow(lastClean.get(), firedAt)
            }

            /** Waits through sgpu's job timeout so delayed hangs/faults surface here. */
            suspend fun settleFaults(): FaultHit? {
                val end = System.nanoTime() + GuardTimeline.SETTLE_MS * 1_000_000L
                while (System.nanoTime() < end && coroutineContext.isActive) {
                    delay(250L)
                    pollFaults()?.let { return it }
                }
                return null
            }

            /**
             * Unloads `te_curve` (restoring stock fvmap RAM). When [bounceKhz] is provided, forces
             * an immediate DVFS transition through [bounceKhz] and releases devfreq so the hardware
             * PMIC rail physically returns to stock before settling or disarming `te_gguard`.
             */
            suspend fun restoreStock(bounceKhz: Int? = null) {
                val df = HardwareSpec.GPU_DEVFREQ_DIR
                val bounce = if (bounceKhz != null) {
                    "; echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                        "echo $bounceKhz > $df/max_freq; echo $bounceKhz > $df/min_freq; sleep 0.20; " +
                        "echo 0 > $df/min_freq; echo 0 > $df/max_freq"
                } else {
                    ""
                }
                shell.exec("( lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true )$bounce")
                timeline.restored(System.nanoTime())
            }

            /** Verifies live `fvmap` SRAM via `/sys/module/te_curve/parameters/table`. */
            suspend fun verifyLiveFvmap(expectedUvByIndex: Map<Int, Int>): String? {
                if (expectedUvByIndex.isEmpty()) return null
                val raw = shell.readFile(CURVE_TABLE)
                return SweepGuards.verifyCurveUv(raw, expectedUvByIndex)
            }

            /**
             * Releases GPU devfreq to idle and waits (bounded by [MAX_COOLDOWN_MS]) for kernel TMU
             * cooling (`thermal-gpufreq-0`) to release [targetKhz]. Does not wait on SDHMS SIOP caps.
             */
            suspend fun waitForThermalHeadroom(
                targetKhz: Int,
                mhz: Int,
                phase: String,
                phaseUi: CoreText,
                frac: Float
            ): SweepGuards.ClockSnapshot {
                var snap = readClockSnap()
                if (!snap.isThermallyThrottled() && !snap.isMaxCapped(targetKhz)) return snap
                if (snap.isSiopCapped(targetKhz) && !snap.isThermallyThrottled()) return snap
                val df = HardwareSpec.GPU_DEVFREQ_DIR
                shell.exec("echo 0 > $df/min_freq; echo 0 > $df/max_freq")
                val startT = snap.tempC
                val t0 = SystemClock.elapsedRealtime()
                val deadline = t0 + MAX_COOLDOWN_MS
                while (SystemClock.elapsedRealtime() < deadline && coroutineContext.isActive) {
                    val tc = snap.tempC ?: readGpuTempC()
                    emit(
                        phase,
                        "$mhz MHz · esfriando GPU (${"%.1f".format(tc)}°C)",
                        frac,
                        phaseUi = phaseUi,
                        labelUi = CoreText.Res(CoreTextKey.SWEEP_DETAIL_COOLDOWN, mhz, tc)
                    )
                    delay(1000L)
                    snap = readClockSnap()
                    if (!snap.isThermallyThrottled() && !snap.isMaxCapped(targetKhz)) break
                }
                val waitedS = (SystemClock.elapsedRealtime() - t0) / 1000.0
                log("  -> cooldown ${mhz}MHz: ${"%.1f".format(waitedS)}s T=${fmtTemp(startT)}->${fmtTemp(snap.tempC)} cool=${snap.thermalCoolingState} max=${snap.maxKhz}")
                return snap
            }

            if (phase2Only && savedCurveForReval != null) {
                targetsUv = g3d.indices.map { i ->
                    (g3d[i].origUv + savedCurveForReval.steps[i] * HardwareSpec.STEP_UV).coerceAtLeast(plan.gpuFloorUv)
                }
                log("=== Modo Revalidação Rápida (Fase 2 apenas sobre curva salva) ===")
                for (target in plan.targets) {
                    val curUv = plan.voltageAt(target, targetsUv)
                    val drop = -((target.stockUv - curUv) / HardwareSpec.STEP_UV)
                    if (drop < 0) {
                        measured += target
                        results += SweepPointResult(
                            mhz = target.mhz,
                            bestSafeMv = curUv / 1000.0,
                            dropSteps = drop,
                            validatedRender = false,
                            status = "curva salva ($drop)"
                        )
                    }
                }
                log("clocks reduzidos para revalidar: ${results.size}/${plan.targets.size}")
            } else {
            for ((pos, target) in plan.targets.withIndex()) {
                if (!coroutineContext.isActive) break
                val khz = target.khz
                val mhz = target.mhz
                val hasLoop = target.ratioCheck
                val altKhz = target.altKhz
                val pointsTag = target.points.joinToString("+")
                val frac = 0.05f + (pos.toFloat() / plan.targets.size) * 0.60f

                var baselineMinMs: Double? = null
                var baselineMedMs: Double? = null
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
                // GPU reset/fault or GL error can invalidate the persistent EGL context;
                // recreate it so subsequent clocks do not fail at baseline.
                var needsGlReset = false
                var baselineRetried = false
                var cooldownsUsed = 0
                var deepestApplied = 0
                var stoppedByCldvfs = false
                timeline.clear()

                /**
                 * Fault detected blaming [culprit] (0 or outside 1..[upTo] blames [upTo]): that step and
                 * all deeper ones fail.
                 */
                fun guardFail(culprit: Int, upTo: Int, late: Boolean, detail: String = "") {
                    val c = if (culprit in 1..upTo) culprit else upTo
                    lastGoodStep = minOf(lastGoodStep, c - 1)
                    val tag = if (detail.isNotBlank()) detail else if (late) "guarda atrasada" else "guarda"
                    stopReason = (if (late && !tag.contains("atrasada")) "falha atrasada ($tag)" else tag) +
                        if (late || c < upTo) " (travou no -$c)" else ""
                    needsGlReset = true
                }

                /** Expected live uV per fvmap point when testing [step] on [target]. */
                fun expectedStepUv(step: Int): Map<Int, Int> =
                    target.points.associateWith { idx ->
                        (g3d[idx].origUv - step * HardwareSpec.STEP_UV).coerceAtLeast(plan.gpuFloorUv)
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

                    // Fault between the previous step and this one: hang came from an already-measured step.
                    val gap = pollFaults()
                    if (gap != null) {
                        if (st > 0) {
                            guardFail(gap.culprit, st - 1, late = true, detail = gap.delta.summary())
                            log("[${mhz}MHz] FAIL $stopReason, entre um passo e outro")
                            break
                        } else {
                            log("[${mhz}MHz st=0] WARN falha antes do baseline (${gap.delta.summary()}): recriando EGL")
                            withContext(glDispatcher) {
                                runner.close()
                                runner.open()
                            }
                        }
                    }

                    writeBreadcrumb(
                        SweepCrash.Breadcrumb(
                            phase = 1, khz = khz, mhz = mhz, points = pointsTag, step = st, margin = target.margin, uv = testUv,
                            stage = if (st == 0) SweepCrash.STAGE_BASELINE else SweepCrash.STAGE_MEASURE, fingerprint = fp
                        )
                    )

                    restoreStock()
                    if (st == 0) {
                        val preSnap = readClockSnap()
                        if (preSnap.isThermallyThrottled() && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                            cooldownsUsed++
                            waitForThermalHeadroom(khz, mhz, "Fase 1 · Varredura", CoreText.Res(CoreTextKey.SWEEP_PHASE_1), frac)
                        }
                    }

                    val stepExpected = if (st > 0) expectedStepUv(st) else emptyMap()
                    if (st > 0) {
                        val vec = plan.testVector(target, st)
                        val ins = shell.exec("insmod ${RootShell.shellQuote(curveKo)} g3d=${FvmapMath.formatStepsParam(vec)}")
                        if (!ins.isSuccess) {
                            stopReason = "erro insmod"
                            break
                        }
                        val loadVerify = verifyLiveFvmap(stepExpected)
                        if (loadVerify != null) {
                            stopReason = loadVerify
                            log("[${mhz}MHz st=-$st] FAIL $loadVerify após insmod")
                            break
                        }
                        timeline.applied(st, System.nanoTime())
                        deepestApplied = st
                    }

                    lockGpuFreq(khz, altKhz)
                    var clkBefore = readClockSnap()

                    // Pre-check: if TMU is already capping target before benchmark even starts, cool down first.
                    if (clkBefore.isThermallyThrottled() && clkBefore.isMaxCapped(khz) && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                        if (st > 0) restoreStock(bounceKhz = altKhz)
                        val preCoolHit = pollFaults()
                        if (preCoolHit != null && st > 0) {
                            guardFail(preCoolHit.culprit, st, late = false, detail = preCoolHit.delta.summary())
                            log("[${mhz}MHz st=-$st] FAIL $stopReason antes do cooldown")
                            break
                        }
                        cooldownsUsed++
                        waitForThermalHeadroom(khz, mhz, "Fase 1 · Varredura", CoreText.Res(CoreTextKey.SWEEP_PHASE_1), frac)
                        continue
                    }

                    var (res, watchWin) = measureWatched {
                        runner.measure(samples = 5, fixedIters = calibratedIters, expectedGolden = stockGolden)
                    }
                    var clkAfter = readClockSnap()
                    var clkVerdict = SweepGuards.evaluateClockWindow(khz, clkBefore, clkAfter)

                    // If clock held cleanly but spread across 5 samples exceeded 2.5% (OS preemption), retry once.
                    if (res.ok && clkVerdict.held && res.spreadPct > 2.5) {
                        val b2 = readClockSnap()
                        val (retry, watchWin2) = measureWatched {
                            runner.measure(
                                samples = 5,
                                fixedIters = if (calibratedIters > 0) calibratedIters else res.calibratedIters,
                                expectedGolden = stockGolden ?: res.goldenHash
                            )
                        }
                        val a2 = readClockSnap()
                        val v2 = SweepGuards.evaluateClockWindow(khz, b2, a2)
                        if (watchWin.firstFiredNs == null) watchWin = watchWin2
                        if (!retry.ok || !v2.held || retry.spreadPct < res.spreadPct) {
                            res = retry
                            clkBefore = b2
                            clkAfter = a2
                            clkVerdict = v2
                        }
                    }

                    val tempC = clkAfter.tempC ?: readGpuTempC()
                    val hit = pollFaults(watchWin)
                    val fvErr = if (st > 0 && hit == null) verifyLiveFvmap(stepExpected) else null

                    if (st == 0) {
                        if (!res.ok || hit != null) {
                            val why = hit?.delta?.summary()?.ifBlank { null } ?: res.error ?: "div=${res.divergences}"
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
                                settleFaults()
                                withContext(glDispatcher) {
                                    runner.close()
                                    runner.open()
                                }
                                pollFaults()
                                continue
                            }
                            stopReason = "falha baseline ($why)"
                            needsGlReset = hit != null || res.error != null
                            log("[$mhz st=0] FAIL $stopReason")
                            break
                        }
                        if (!clkVerdict.held) {
                            if (clkVerdict.status == SweepGuards.ClockStatus.THERMAL_CAP && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                                cooldownsUsed++
                                log("[${mhz}MHz st=0] baseline ${clkVerdict.reasonTag()}: esfriando e repetindo")
                                waitForThermalHeadroom(khz, mhz, "Fase 1 · Varredura", CoreText.Res(CoreTextKey.SWEEP_PHASE_1), frac)
                                continue
                            }
                            stopReason = "baseline ${clkVerdict.reasonTag()}"
                            log("[${mhz}MHz st=0] STOP $stopReason T=${"%.1f".format(tempC)}C")
                            break
                        }

                        calibratedIters = res.calibratedIters
                        stockGolden = res.goldenHash

                        // Second baseline pass: verifies determinism, clock residency, and clean fault state.
                        val b2 = readClockSnap()
                        val res2 = withContext(glDispatcher) {
                            runner.measure(samples = 5, fixedIters = calibratedIters, expectedGolden = stockGolden)
                        }
                        val a2 = readClockSnap()
                        val v2 = SweepGuards.evaluateClockWindow(khz, b2, a2)
                        val hit2 = pollFaults()
                        if (!res2.ok || hit2 != null) {
                            val why = hit2?.delta?.summary()?.ifBlank { null } ?: res2.error ?: "div=${res2.divergences}"
                            if (!baselineRetried) {
                                baselineRetried = true
                                calibratedIters = 0
                                stockGolden = null
                                log("[$mhz st=0] baseline2 falhou ($why): recria o contexto EGL e repete")
                                settleFaults()
                                withContext(glDispatcher) {
                                    runner.close()
                                    runner.open()
                                }
                                pollFaults()
                                continue
                            }
                            stopReason = "falha baseline2 ($why)"
                            needsGlReset = hit2 != null || res2.error != null
                            log("[$mhz st=0] FAIL $stopReason")
                            break
                        }
                        if (!v2.held) {
                            if (v2.status == SweepGuards.ClockStatus.THERMAL_CAP && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                                cooldownsUsed++
                                calibratedIters = 0
                                stockGolden = null
                                log("[${mhz}MHz st=0] baseline2 ${v2.reasonTag()}: esfriando e repetindo")
                                waitForThermalHeadroom(khz, mhz, "Fase 1 · Varredura", CoreText.Res(CoreTextKey.SWEEP_PHASE_1), frac)
                                continue
                            }
                            stopReason = "baseline2 ${v2.reasonTag()}"
                            log("[${mhz}MHz st=0] STOP $stopReason T=${fmtTemp(a2.tempC)}")
                            break
                        }

                        baselineMinMs = minOf(res.minBatchMs, res2.minBatchMs).coerceAtLeast(0.01)
                        baselineMedMs = minOf(res.medianBatchMs, res2.medianBatchMs).coerceAtLeast(0.01)
                        lastGoodStep = 0
                        log(
                            "[${mhz}MHz st=0 ${mv(testUv)}mV pts=$pointsTag] BASE " +
                                "min=${"%.2f".format(baselineMinMs)}ms med=${"%.2f".format(baselineMedMs)}ms " +
                                "spr=${"%.1f".format(res.spreadPct)}% disp=$calibratedIters " +
                                "res=${fmtPct(v2.targetResidencyPct)} cur=${a2.curKhz} T=${fmtTemp(a2.tempC)}"
                        )
                        st++
                        continue
                    }

                    if (hit != null) {
                        guardFail(hit.culprit, st, late = false, detail = hit.delta.summary())
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] FAIL $stopReason cur=${clkAfter.curKhz} T=${"%.1f".format(tempC)}C")
                        break
                    }

                    if (fvErr != null) {
                        stopReason = fvErr
                        needsGlReset = true
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] FAIL $fvErr")
                        break
                    }

                    if (!res.ok) {
                        stopReason = res.error ?: "div=${res.divergences}"
                        needsGlReset = res.error != null
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] FAIL $stopReason cur=${clkAfter.curKhz} T=${"%.1f".format(tempC)}C")
                        break
                    }

                    if (!clkVerdict.held) {
                        if (clkVerdict.status == SweepGuards.ClockStatus.THERMAL_CAP && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                            restoreStock(bounceKhz = altKhz)
                            val coolHit = pollFaults()
                            if (coolHit != null) {
                                guardFail(coolHit.culprit, st, late = false, detail = coolHit.delta.summary())
                                log("[${mhz}MHz st=-$st] FAIL $stopReason durante cooldown")
                                break
                            }
                            cooldownsUsed++
                            log("[${mhz}MHz st=-$st] ${clkVerdict.reasonTag()}: esfriando e repetindo passo")
                            waitForThermalHeadroom(khz, mhz, "Fase 1 · Varredura", CoreText.Res(CoreTextKey.SWEEP_PHASE_1), frac)
                            continue
                        }
                        stopReason = clkVerdict.reasonTag()
                        log("[${mhz}MHz st=-$st ${mv(testUv)}mV] STOP $stopReason T=${"%.1f".format(tempC)}C")
                        break
                    }

                    // If st=-1 runs slightly faster than baseline (e.g. cold/warm settling at st=0), tighten baseline.
                    if (st == 1 && baselineMinMs != null && baselineMedMs != null) {
                        if (res.minBatchMs > 0.0 && res.minBatchMs < baselineMinMs) baselineMinMs = res.minBatchMs
                        if (res.medianBatchMs > 0.0 && res.medianBatchMs < baselineMedMs) baselineMedMs = res.medianBatchMs
                    }

                    val perf = SweepGuards.evaluateStepPerf(baselineMinMs ?: 0.0, baselineMedMs ?: 0.0, res)
                    log(
                        "[${mhz}MHz st=-$st ${mv(testUv)}mV] " +
                            "min=${"%.2f".format(res.minBatchMs)}ms med=${"%.2f".format(res.medianBatchMs)}ms " +
                            "spr=${"%.1f".format(res.spreadPct)}% ratio=${"%.2f".format(perf.minRatioPct)}% " +
                            "mratio=${"%.2f".format(perf.medRatioPct)}% res=${fmtPct(clkVerdict.targetResidencyPct)} " +
                            "cur=${clkAfter.curKhz} T=${"%.1f".format(tempC)}C div=${res.divergences}"
                    )

                    if (hasLoop && perf.suspectCldvfs) {
                        val cb = readClockSnap()
                        val (confirm, watchConfirm) = measureWatched {
                            runner.measure(samples = 5, fixedIters = calibratedIters, expectedGolden = stockGolden)
                        }
                        val ca = readClockSnap()
                        val cv = SweepGuards.evaluateClockWindow(khz, cb, ca)
                        val hit2 = pollFaults(watchConfirm)
                        val fvErr2 = if (hit2 == null) verifyLiveFvmap(stepExpected) else null
                        if (hit2 != null) {
                            guardFail(hit2.culprit, st, late = false, detail = hit2.delta.summary())
                            log("  -> CONFIRM FAIL $stopReason")
                            break
                        }
                        if (fvErr2 != null) {
                            stopReason = fvErr2
                            needsGlReset = true
                            log("  -> CONFIRM FAIL $fvErr2")
                            break
                        }
                        if (!confirm.ok) {
                            stopReason = confirm.error ?: "div=${confirm.divergences}"
                            needsGlReset = confirm.error != null
                            log("  -> CONFIRM FAIL $stopReason")
                            break
                        }
                        if (!cv.held) {
                            if (cv.status == SweepGuards.ClockStatus.THERMAL_CAP && cooldownsUsed < MAX_COOLDOWNS_PER_CLOCK) {
                                restoreStock(bounceKhz = altKhz)
                                cooldownsUsed++
                                log("  -> CONFIRM ${cv.reasonTag()}: esfriando e repetindo passo")
                                waitForThermalHeadroom(khz, mhz, "Fase 1 · Varredura", CoreText.Res(CoreTextKey.SWEEP_PHASE_1), frac)
                                continue
                            }
                            stopReason = cv.reasonTag()
                            log("  -> CONFIRM STOP $stopReason")
                            break
                        }
                        val perf2 = SweepGuards.evaluateStepPerf(baselineMinMs ?: 0.0, baselineMedMs ?: 0.0, confirm)
                        log(
                            "  -> CONFIRM min=${"%.2f".format(confirm.minBatchMs)}ms med=${"%.2f".format(confirm.medianBatchMs)}ms " +
                                "spr=${"%.1f".format(confirm.spreadPct)}% ratio2=${"%.2f".format(perf2.minRatioPct)}% " +
                                "mratio2=${"%.2f".format(perf2.medRatioPct)}% res=${fmtPct(cv.targetResidencyPct)}"
                        )
                        if (SweepGuards.isConfirmedCldvfs(perf, perf2)) {
                            stoppedByCldvfs = true
                            stopReason = perf.cldvfsReason(perf2)
                            break
                        }
                    }

                    lastGoodStep = st
                    st++
                }

                // Restore stock AND force a DVFS bounce BEFORE waiting through sgpu's job timeout so
                // the PMIC physically returns to stock and UI frames never run on the last UV step.
                restoreStock(bounceKhz = altKhz)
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
                    settleFaults()?.let { lateHit ->
                        guardFail(lateHit.culprit, deepestApplied, late = true, detail = lateHit.delta.summary())
                        log("  -> $stopReason: este passo e os mais fundos reprovam")
                    }
                }

                val effMargin = SweepPlan.effectiveMargin(target, stoppedByCldvfs)
                val safeDrop = (lastGoodStep - effMargin).coerceAtLeast(0)
                val safeUv = target.stockUv - safeDrop * HardwareSpec.STEP_UV
                limits[khz] = safeDrop
                effectiveMargins[khz] = effMargin
                measured += target
                if (effMargin > target.margin && lastGoodStep > 0) {
                    log("  -> sem CLDVFS em ${mhz}MHz ($stopReason): aplicada margem de -$effMargin passos")
                }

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
                    pollFaults()
                }
            }

            withContext(glDispatcher) { runner.close() }
            targetsUv = plan.solve(limits)
            // Reflect solved curve (including monotonicity clamping) even if Phase 2 is skipped.
            for (i in results.indices) {
                val finalUv = plan.voltageAt(measured[i], targetsUv)
                val finalDrop = -((measured[i].stockUv - finalUv) / HardwareSpec.STEP_UV)
                if (finalDrop != results[i].dropSteps) {
                    log("  -> monotonicidade ${measured[i].mhz}MHz: ${"%.2f".format(results[i].bestSafeMv)} -> ${mv(finalUv)}mV ($finalDrop)")
                    results[i] = results[i].copy(bestSafeMv = finalUv / 1000.0, dropSteps = finalDrop)
                }
            }
            if (plan is SweepPlan.SegmentSweep) {
                log("curva pelos clocks medidos: " + targetsUv.withIndex().joinToString(" ") { (i, uv) -> "$i:${mv(uv)}" })
            }
            }

            // === PHASE 2: HEAVY 3D VALIDATION (SHARED WITH SILICON DNA) ===
            if ((runValidation || phase2Only) && coroutineContext.isActive && results.isNotEmpty()) {
                targetsUv = runPhase2Validation(
                    profile = profile,
                    plan = plan,
                    curveKo = curveKo,
                    fp = fp,
                    phase2Only = phase2Only,
                    glDispatcher = glDispatcher,
                    heavyRunner = heavyRunner,
                    results = results,
                    measured = measured,
                    limits = limits,
                    effectiveMargins = effectiveMargins,
                    initialTargetsUv = targetsUv,
                    log = ::log,
                    emit = { phase, label, frac, phaseUi, labelUi -> emit(phase, label, frac, phaseUi, labelUi) },
                    readClockSnap = ::readClockSnap,
                    pollFaults = ::pollFaults,
                    measureWatched = ::measureWatched,
                    settleFaults = ::settleFaults,
                    restoreStock = ::restoreStock,
                    verifyLiveFvmap = ::verifyLiveFvmap,
                    waitForThermalHeadroom = ::waitForThermalHeadroom,
                    clearTimeline = { timeline.clear() }
                )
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
                runCatching { withContext(glDispatcher) { heavyRunner.close() } }
                glDispatcher.close()
                glExecutor.shutdownNow()
                val df = HardwareSpec.GPU_DEVFREQ_DIR
                val minKhz = profile.gpuMinKhz
                // Unload te_curve and force a DVFS clock bounce BEFORE unloading te_gguard so the
                // hardware PMIC rail is guaranteed back at stock while the recovery guard is still armed.
                shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
                shell.exec(
                    "echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                        "echo $minKhz > $df/max_freq; echo $minKhz > $df/min_freq; sleep 0.25; " +
                        "echo 0 > $df/min_freq; echo 0 > $df/max_freq"
                )
                shell.exec("lsmod | grep -q '^te_gguard ' && rmmod te_gguard 2>/dev/null || true")
                // Release userspace gpu_max_clock isolation and restore user-requested GPU clock bounds.
                runCatching { repo.releaseGpuMaxClockIsolation() }
                runCatching { repo.restoreGpuClockRequest() }
            }
        }
    }
}
