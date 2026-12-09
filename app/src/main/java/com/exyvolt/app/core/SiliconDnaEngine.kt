package com.exyvolt.app.core

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import androidx.compose.runtime.Immutable
import com.exyvolt.app.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs

@Immutable
data class SiliconDnaReport(
    val verdict: DnaMath.Verdict,
    /** GPU clock locked during the benchmark. */
    val lockMhz: Int,
    /** Stock and curve voltages at that level (fvmap). */
    val factoryMv: Double,
    val uvMv: Double,
    /** GPU rail voltage read from PMIC (te_rail) in each mode; null if unreadable. */
    val railFactoryMv: Double?,
    val railUvMv: Double?,
    /** Mean whole-device power saving (mW) and 95% confidence interval half-width. */
    val savingMw: Double,
    val savingCiMw: Double,
    val factoryPowerMw: Double,
    val uvPowerMw: Double,
    /** Power draw with GPU locked but 3D workload paused (idle baseline). */
    val idlePowerMw: Double?,
    val factoryFps: Double,
    val uvFps: Double,
    val blocksUsed: Int,
    val blocksTotal: Int,
    /** Frames verified under the UV curve and count of checksum mismatches (GPU compute error). */
    val uvCheckedFrames: Long,
    val uvRenderErrors: Long,
    /** Hardware guard / kernel GPU fault trips (te_gguard, gpu_info, dmesg) observed during UV segments. */
    val uvGuardFaults: Long = 0L,
    val gpuTempStartC: Double?,
    val gpuTempEndC: Double?,
    /** Paired mean GPU die temperatures across valid A-B-B-A blocks (Stock vs. UV) and drift-cancelled delta (UV - Stock). */
    val gpuTempFactoryC: Double? = null,
    val gpuTempUvC: Double? = null,
    val gpuTempDeltaC: Double? = null,
    val gpuTempMinC: Double? = null,
    val gpuTempPeakC: Double? = null,
    val source: DnaMath.Source,
    val exportedPath: String? = null,
    /** Full per-block A-B-B-A diagnostic log for `.txt` sharing and accuracy verification. */
    val analysisLog: String = ""
) {
    /** Saving as a percentage of total device power during the workload. */
    val savingPctDevice: Double get() = if (factoryPowerMw > 0) savingMw / factoryPowerMw * 100.0 else Double.NaN

    /** Saving as a percentage of added 3D workload power (loaded - idle baseline): approximates GPU share. */
    val savingPctLoad: Double?
        get() = idlePowerMw?.let { idle -> (factoryPowerMw - idle).takeIf { it > 50.0 }?.let { savingMw / it * 100.0 } }

    /** Energy per frame (mJ): mW divided by FPS. */
    val factoryMjPerFrame: Double get() = if (factoryFps > 0) factoryPowerMw / factoryFps else Double.NaN
    val uvMjPerFrame: Double get() = if (uvFps > 0) uvPowerMw / uvFps else Double.NaN
}

@Immutable
data class SiliconDnaState(
    val running: Boolean = false,
    val phase: String = "",
    val progress: Float = 0f,
    /** Running mean saving across completed blocks (mW) for live progress display. */
    val partialSavingMw: Double? = null,
    val partialCiMw: Double? = null,
    val partialBlocks: Int = 0,
    val report: SiliconDnaReport? = null,
    val phaseUi: CoreText = CoreText.Raw(phase)
)

/**
 * Silicon DNA: measures real battery power savings of the Sweep UV curve.
 *
 * Method:
 *  1. Lock GPU to a single frequency (min = max) where the curve yields the highest dynamic saving.
 *  2. Run a continuous deterministic 3D workload (checksummed: any mismatch marks the curve unstable).
 *  3. Alternate Stock (A) and UV (B) segments in A-B-B-A blocks so linear thermal and battery drift
 *     cancel within each block. Every transition runs the same sequence (te_curve swap + DVFS bounce
 *     through a neighboring clock) so A and B experience identical perturbation.
 *  4. Measure per-segment power via the fuel gauge coulomb counter (hardware integration, ~13 updates
 *     per segment, linear regression) and VCELL from the same dump.
 *  5. Saving = mean per-block delta with 95% CI (Student's t). Segments with clock drift or outlier
 *     FPS discard their enclosing block.
 *  6. Read GPU rail voltage from the PMIC (te_rail) in both modes to verify the voltage change.
 */
class SiliconDnaEngine(
    private val context: Context,
    private val repo: KernelRepository,
    private val shell: RootShell = RootShell(timeoutSeconds = 30L)
) {
    private val heavyBench = Heavy3dBench()

    private class Segment(
        val uv: Boolean,
        val powerMw: Double?,
        val currentMa: Double?,
        val voltageV: Double?,
        val edges: Int,
        val fps: Double,
        val clockOk: Boolean,
        val source: DnaMath.Source?,
        val tempStartC: Double?,
        val tempEndC: Double?,
        val cpuActivePct: Double? = null,
        val divDelta: Long = 0L,
        val faultSummary: String = ""
    ) {
        var fpsOk = true
        val valid: Boolean get() = powerMw != null && clockOk && fpsOk && fps > 0.0
        val tempMidC: Double?
            get() = when {
                tempStartC != null && tempEndC != null -> (tempStartC + tempEndC) / 2.0
                else -> tempEndC ?: tempStartC
            }
    }

    suspend fun run(
        requestedKhz: Int? = null,
        onState: (SiliconDnaState) -> Unit
    ): SiliconDnaReport = withContext(Dispatchers.IO) {
        fun progress(phase: String, p: Float, phaseUi: CoreText = CoreText.Raw(phase), partial: DnaMath.Stats? = null) = onState(
            SiliconDnaState(
                running = true,
                phase = phase,
                progress = p.coerceIn(0f, 1f),
                partialSavingMw = partial?.mean,
                partialCiMw = partial?.ci95?.takeIf { !it.isNaN() },
                partialBlocks = partial?.n ?: 0,
                phaseUi = phaseUi
            )
        )

        progress("Conferindo bateria e curva...", 0.01f, CoreText.Res(CoreTextKey.DNA_PHASE_CHECKING))
        FuelGaugeProbe.batteryProblemUi(shell, forDna = true)?.let { ui ->
            coreError(ui, "Battery check failed for Silicon DNA.")
        }
        val curve = repo.loadUsableCurve()
        val snap = repo.snapshotGpuForTest()
        val levels = snap.availableKhz.ifEmpty { curve.g3d.map { it.rateKhz }.sorted() }
        val lockOpt = DnaMath.resolveLockTarget(curve.g3d, curve.steps, snap.availableKhz.toSet(), requestedKhz)
            ?: if (requestedKhz != null) {
                coreError(
                    CoreTextKey.DNA_ERR_CLOCK_UNAVAILABLE,
                    "Clock selecionado (${requestedKhz / 1000} MHz) não tem redução na curva ou não está disponível.",
                    requestedKhz / 1000
                )
            } else {
                coreError(CoreTextKey.DNA_ERR_NO_DROP, "A curva não rebaixa nenhum nível de clock da GPU: não há o que medir.")
            }
        val lockKhz = lockOpt.khz
        val viaKhz = DnaMath.neighborKhz(lockKhz, levels)
            ?: coreError(CoreTextKey.DNA_ERR_NO_NEIGHBOR, "Sem nível vizinho para trocar a tensão da GPU.")
        val factoryMv = lockOpt.origUv / 1000.0
        val uvMv = lockOpt.uvUv / 1000.0

        val fg = FuelGaugeProbe.probe(shell)
        val segUs = if (fg != null) SEGMENT_US else SEGMENT_US_SAMPLED
        val tempPath = repo.resolveG3dTempPath()
        val script = FuelGaugeProbe.loadSamplerScript(context, fg?.path, tempPath)
        val clockSnapScript = SweepGuards.clockSnapshotScript(ChipProfiles.current, tempPath)
        val counters = GpuBenchEngine.RenderLoadCounters().apply { paused = true }
        val logLines = mutableListOf<String>()
        val profile = ChipProfiles.current
        logLines += "=== ExyVolt Silicon DNA Log v${BuildConfig.VERSION_NAME} ==="
        logLines += "chip=${profile.name} (${profile.soc}) gpu=${profile.gpuName}"
        logLines += "clock=${lockKhz / 1000}MHz via=${viaKhz / 1000}MHz mode=${if (requestedKhz == null) "auto" else "manual"}${if (lockOpt.index < 0) " (interpolated)" else ""}"
        logLines += "fvmap_mv=${fmt2(factoryMv)} -> ${fmt2(uvMv)} (delta=${fmt2(uvMv - factoryMv)}mV, steps=${lockOpt.dropSteps})"
        logLines += "workload=${heavyBench.config.workloadTag} (pure raster)"
        logLines += "protocol=${BLOCKS}x_ABBA warmup=${WARMUP_US / 1_000_000L}s settle=${SETTLE_MS}ms seg=${segUs / 1_000_000L}s burst_guard=${(DnaMath.MAX_PAIR_ASYMMETRY_PCT * 100).toInt()}%"
        logLines += "fg=${fg?.path ?: "none"} fg_resistor=${fg?.fgResistor ?: "?"}"

        try {
            coroutineScope {
                val render = launch(Dispatchers.Default) { heavyBench.runLoad(counters) }
                try {
                    progress(
                        "Preparando a GPU (${lockKhz / 1000} MHz travado)...",
                        0.03f,
                        CoreText.Res(CoreTextKey.DNA_PHASE_PREPARING, lockKhz / 1000)
                    )
                    repo.prepareGpuForTest()
                    repo.lockGpuForTest(lockKhz, viaKhz)

                    // Seed kernel GPU fault baseline (te_gguard + gpu_info + dmesg) so a guard trigger
                    // during any UV block marks the curve UNSTABLE instead of measuring stock voltage.
                    val faultScript = SweepGuards.faultSnapshotScript()
                    var faultSnap = SweepGuards.parseFaultSnapshot(shell.exec(faultScript).stdout)
                    val seenDmesg = LinkedHashSet(faultSnap.dmesgFaults)

                    // Idle baseline: GPU locked, 3D workload paused.
                    progress("Linha de base sem carga...", 0.05f, CoreText.Res(CoreTextKey.DNA_PHASE_BASELINE))
                    delay(1_000L)
                    val idleRaw = sample(script, IDLE_US)
                    val voltageFallback = readVoltageNowV()

                    // Warmup under load: stabilizes temperature and calibrates coulomb counter scale.
                    counters.paused = false
                    waitRenderStarted(counters)
                    progress("Aquecendo a GPU com a carga 3D...", 0.09f, CoreText.Res(CoreTextKey.DNA_PHASE_WARMUP))
                    val warmRaw = sample(script, WARMUP_US)
                    counters.error?.let { coreError(CoreTextKey.DNA_ERR_3D_STOPPED, "A carga 3D parou: $it", it) }
                    val lsbMah = fg?.let { calibrateScale(warmRaw.samples, it.fgResistor) }
                    val idlePower = DnaMath.segmentPower(idleRaw.samples, lsbMah, voltageFallback)?.powerMw
                    val warmPower = DnaMath.segmentPower(warmRaw.samples, lsbMah, voltageFallback)
                    logLines += "lsb_mah=${lsbMah?.let { "%.6e".format(it) } ?: "fallback_sampled"} idle_mw=${idlePower?.let { "%.1f".format(it) } ?: "?"} warm_mw=${warmPower?.powerMw?.let { "%.1f".format(it) } ?: "?"} warm_edges=${DnaMath.counterTransitions(warmRaw.samples).size}"

                    // Verify on the PMIC that GPU rail voltage actually changes between modes.
                    progress("Conferindo a tensão no PMIC...", 0.15f, CoreText.Res(CoreTextKey.DNA_PHASE_PMIC))
                    val railFactory = repo.readGpuRailMv()
                    pauseRender(counters)
                    repo.setTestCurve(uv = true, spec = curve.spec, lockKhz = lockKhz, viaKhz = viaKhz)
                    counters.paused = false
                    delay(350L)
                    val railUv = repo.readGpuRailMv()
                    logLines += "pmic_rail_mv=${railFactory?.let { fmt2(it) } ?: "?"} -> ${railUv?.let { fmt2(it) } ?: "?"}"
                    // Re-seed fault baseline right before A-B-B-A blocks begin.
                    faultSnap = SweepGuards.parseFaultSnapshot(shell.exec(faultScript).stdout, fallbackGuardFired = faultSnap.guardFired)
                    seenDmesg.addAll(faultSnap.dmesgFaults)

                    // A-B-B-A blocks.
                    val order = DnaMath.abbaOrder(BLOCKS)
                    val segments = mutableListOf<Segment>()
                    var uvChecked = 0L
                    var uvErrors = 0L
                    var uvGuardFaults = 0L
                    order.forEachIndexed { i, uv ->
                        val block = i / 4 + 1
                        val slot = when (i % 4) { 0 -> "A1"; 1 -> "B1"; 2 -> "B2"; else -> "A2" }
                        val p = 0.18f + 0.80f * i / order.size
                        val partial = partialStats(segments)
                        progress(
                            "Bloco $block/$BLOCKS · ${if (uv) "curva UV" else "fábrica"}",
                            p,
                            CoreText.Res(if (uv) CoreTextKey.DNA_PHASE_BLOCK_UV else CoreTextKey.DNA_PHASE_BLOCK_STOCK, block, BLOCKS),
                            partial
                        )
                        // Pause in-flight heavy 3D frames across the te_curve + DVFS transition so
                        // live fvmap writes and clock hops never hit an 8 W shader mid-frame.
                        pauseRender(counters)
                        repo.setTestCurve(uv = uv, spec = curve.spec, lockKhz = lockKhz, viaKhz = viaKhz)
                        counters.paused = false
                        delay(SETTLE_MS)
                        val f0 = counters.frames.get()
                        val c0 = counters.checkedFrames.get()
                        val d0 = counters.divergences.get()
                        val w0 = System.nanoTime()
                        val raw = sample(script, segUs)
                        val wallS = (System.nanoTime() - w0) / 1e9
                        val frames = counters.frames.get() - f0
                        counters.error?.let { coreError(CoreTextKey.DNA_ERR_3D_STOPPED, "A carga 3D parou: $it", it) }
                        val divDelta = counters.divergences.get() - d0
                        var faultTag = ""
                        if (uv) {
                            uvChecked += counters.checkedFrames.get() - c0
                            uvErrors += divDelta
                            val curFault = SweepGuards.parseFaultSnapshot(
                                shell.exec(faultScript).stdout,
                                fallbackGuardFired = faultSnap.guardFired
                            )
                            val delta = SweepGuards.diffFaults(faultSnap.copy(dmesgFaults = seenDmesg), curFault)
                            seenDmesg.addAll(curFault.dmesgFaults)
                            faultSnap = curFault
                            if (delta.anyFault) {
                                uvGuardFaults++
                                faultTag = delta.summary()
                                // If te_gguard restored stock fvmap in RAM, unload te_curve so the next UV
                                // segment reloads fresh UV instead of measuring stock as UV.
                                if (delta.fvmapRestoredByGuard) {
                                    pauseRender(counters)
                                    shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
                                    counters.paused = false
                                }
                            }
                        } else {
                            // Keep fault baseline synced across stock segments so stock events are not blamed on UV.
                            val curFault = SweepGuards.parseFaultSnapshot(
                                shell.exec(faultScript).stdout,
                                fallbackGuardFired = faultSnap.guardFired
                            )
                            seenDmesg.addAll(curFault.dmesgFaults)
                            faultSnap = curFault
                        }
                        val seg = buildSegment(uv, raw, frames, wallS, lockKhz, lsbMah, voltageFallback, divDelta, faultTag)
                        segments += seg
                        logLines += "[B$block $slot ${if (uv) "UV " else "STK"}] " +
                            "P=${seg.powerMw?.let { "%.1f".format(it) } ?: "?"}mW " +
                            "I=${seg.currentMa?.let { "%.0f".format(it) } ?: "?"}mA " +
                            "V=${seg.voltageV?.let { "%.3f".format(it) } ?: "?"}V " +
                            "edges=${seg.edges} fps=${"%.1f".format(seg.fps)} " +
                            "cpu=${seg.cpuActivePct?.let { fmt1(it) } ?: "?"}% " +
                            "clk=${if (seg.clockOk) "ok" else "DRIFT"} " +
                            "T=${seg.tempStartC?.let { fmt1(it) } ?: "?"}->${seg.tempEndC?.let { fmt1(it) } ?: "?"}C" +
                            (if (divDelta > 0) " div=$divDelta" else "") +
                            (if (faultTag.isNotBlank()) " fault=($faultTag)" else "")
                        if (i % 4 == 3) {
                            FuelGaugeProbe.batteryProblemUi(shell, forDna = true)?.let { ui ->
                                coreError(ui, "Battery check failed during Silicon DNA.")
                            }
                            // Strictly BETWEEN A-B-B-A blocks (never inside a block), check whether a
                            // heavy high-clock run brushed TMU/SIOP caps and pause to recover headroom.
                            if (block < BLOCKS) {
                                val blockHadDrift = segments.takeLast(4).any { !it.clockOk }
                                val clkSnap = SweepGuards.parseClockSnapshot(shell.exec(clockSnapScript).stdout)
                                if (blockHadDrift || clkSnap.isThermallyThrottled() || clkSnap.isMaxCapped(lockKhz)) {
                                    logLines += "  -> cooldown before B${block + 1} (drift=$blockHadDrift cool=${clkSnap.thermalCoolingState} max=${clkSnap.maxKhz})"
                                    coolDownBetweenBlocks(
                                        counters = counters,
                                        lockKhz = lockKhz,
                                        viaKhz = viaKhz,
                                        clockSnapScript = clockSnapScript,
                                        onCooling = {
                                            progress(
                                                "Resfriando GPU antes do bloco ${block + 1}/$BLOCKS...",
                                                0.18f + 0.80f * (i + 1) / order.size,
                                                CoreText.Res(CoreTextKey.DNA_PHASE_COOLING, block + 1, BLOCKS),
                                                partialStats(segments)
                                            )
                                        }
                                    )
                                }
                            }
                        }
                    }

                    markFpsOutliers(segments)
                    val savings = mutableListOf<Double>()
                    val tempDeltas = mutableListOf<Double>()
                    val keptBlocks = mutableListOf<List<Segment>>()
                    segments.chunked(4).forEachIndexed { idx, b ->
                        val ok = b.size == 4 && b.all { it.valid }
                        if (ok) {
                            val a1 = b[0].powerMw!!
                            val b1 = b[1].powerMw!!
                            val b2 = b[2].powerMw!!
                            val a2 = b[3].powerMw!!
                            if (DnaMath.isBurstContaminated(a1, b1, b2, a2)) {
                                logLines += "=> BLOCK ${idx + 1}: DROPPED (BURST |A1-A2|=${"%.0f".format(abs(a1 - a2))}mW |B1-B2|=${"%.0f".format(abs(b1 - b2))}mW)"
                            } else {
                                keptBlocks += b
                                val sv = DnaMath.blockSaving(a1, b1, b2, a2)
                                savings += sv
                                val t0 = b[0].tempMidC; val t1 = b[1].tempMidC; val t2 = b[2].tempMidC; val t3 = b[3].tempMidC
                                val dt = if (t0 != null && t1 != null && t2 != null && t3 != null) {
                                    DnaMath.blockTempDelta(t0, t1, t2, t3).also { tempDeltas += it }
                                } else null
                                logLines += "=> BLOCK ${idx + 1}: saving=${"%+.1f".format(sv)}mW" +
                                    (dt?.let { " dT=${"%+.2f".format(it)}C" }.orEmpty())
                            }
                        } else {
                            val why = b.mapIndexedNotNull { k, s ->
                                val tag = listOf("A1", "B1", "B2", "A2").getOrElse(k) { "$k" }
                                when {
                                    s.powerMw == null -> "$tag:no_power"
                                    !s.clockOk -> "$tag:clock_drift"
                                    !s.fpsOk -> "$tag:fps_outlier(${"%.1f".format(s.fps)})"
                                    else -> null
                                }
                            }.joinToString(",")
                            logLines += "=> BLOCK ${idx + 1}: DROPPED ($why)"
                        }
                    }

                    val stats = DnaMath.stats(savings)
                    val validSegs = keptBlocks.flatten()
                    val factorySegs = validSegs.filter { !it.uv }
                    val uvSegs = validSegs.filter { it.uv }
                    val allTemps = segments.flatMap { listOfNotNull(it.tempStartC, it.tempEndC) }
                    val tempFactoryAvg = factorySegs.mapNotNull { it.tempMidC }.takeIf { it.isNotEmpty() }?.average()
                    val tempUvAvg = uvSegs.mapNotNull { it.tempMidC }.takeIf { it.isNotEmpty() }?.average()
                    val tempDeltaMean = tempDeltas.takeIf { it.isNotEmpty() }?.average()
                    val verdict = DnaMath.verdict(stats, uvErrors + uvGuardFaults)

                    logLines += "--- SUMMARY ---"
                    logLines += "verdict=$verdict blocks=${stats.n}/$BLOCKS"
                    logLines += "saving=${if (stats.mean.isFinite()) "%+.1f".format(stats.mean) else "?"} +/- ${if (stats.ci95.isFinite()) "%.1f".format(stats.ci95) else "?"} mW (sd=${if (stats.sd.isFinite()) "%.1f".format(stats.sd) else "?"}mW)"
                    logLines += "device_w=${fmtW(factorySegs.mapNotNull { it.powerMw }.averageOrNaN())} -> ${fmtW(uvSegs.mapNotNull { it.powerMw }.averageOrNaN())} W"
                    logLines += "fps=${fmt1(factorySegs.map { it.fps }.averageOrNaN())} -> ${fmt1(uvSegs.map { it.fps }.averageOrNaN())}"
                    logLines += "temp_avg_stk_uv=${tempFactoryAvg?.let { fmt1(it) } ?: "?"} -> ${tempUvAvg?.let { fmt1(it) } ?: "?"} C (paired_dT=${tempDeltaMean?.let { "%+.2f".format(it) } ?: "?"}C, range=${allTemps.minOrNull()?.let { fmt1(it) } ?: "?"}..${allTemps.maxOrNull()?.let { fmt1(it) } ?: "?"}C)"
                    logLines += "uv_checked_frames=$uvChecked uv_pixel_errors=$uvErrors uv_guard_faults=$uvGuardFaults"

                    val report = SiliconDnaReport(
                        verdict = verdict,
                        lockMhz = lockKhz / 1000,
                        factoryMv = factoryMv,
                        uvMv = uvMv,
                        railFactoryMv = railFactory,
                        railUvMv = railUv,
                        savingMw = stats.mean.takeIf { !it.isNaN() } ?: 0.0,
                        savingCiMw = stats.ci95.takeIf { !it.isNaN() } ?: 0.0,
                        factoryPowerMw = factorySegs.mapNotNull { it.powerMw }.averageOrNaN(),
                        uvPowerMw = uvSegs.mapNotNull { it.powerMw }.averageOrNaN(),
                        idlePowerMw = idlePower,
                        factoryFps = factorySegs.map { it.fps }.averageOrNaN(),
                        uvFps = uvSegs.map { it.fps }.averageOrNaN(),
                        blocksUsed = stats.n,
                        blocksTotal = BLOCKS,
                        uvCheckedFrames = uvChecked,
                        uvRenderErrors = uvErrors,
                        uvGuardFaults = uvGuardFaults,
                        gpuTempStartC = segments.firstOrNull()?.tempStartC,
                        gpuTempEndC = segments.lastOrNull()?.tempEndC,
                        gpuTempFactoryC = tempFactoryAvg,
                        gpuTempUvC = tempUvAvg,
                        gpuTempDeltaC = tempDeltaMean,
                        gpuTempMinC = allTemps.minOrNull(),
                        gpuTempPeakC = allTemps.maxOrNull(),
                        source = validSegs.firstNotNullOfOrNull { it.source } ?: DnaMath.Source.SAMPLED,
                        analysisLog = logLines.joinToString("\n")
                    )
                    onState(
                        SiliconDnaState(
                            running = false,
                            phase = "Concluído",
                            progress = 1f,
                            report = report,
                            phaseUi = CoreText.Res(CoreTextKey.DNA_PHASE_DONE)
                        )
                    )
                    report
                } finally {
                    render.cancel()
                }
            }
        } finally {
            // Restore prior GPU state (curve, guard, clock bounds) even on cancellation.
            withContext(NonCancellable) { runCatching { repo.restoreGpuAfterTest(snap) } }
        }
    }

    private fun List<Double>.averageOrNaN(): Double = if (isEmpty()) Double.NaN else average()

    private fun buildSegment(
        uv: Boolean,
        raw: DnaMath.SegmentRaw,
        frames: Long,
        wallS: Double,
        lockKhz: Int,
        lsbMah: Double?,
        voltageFallback: Double?,
        divDelta: Long = 0L,
        faultSummary: String = ""
    ): Segment {
        val clocks = raw.samples.mapNotNull { it.gpuKhz }
        val power = DnaMath.segmentPower(raw.samples, lsbMah, voltageFallback)
        return Segment(
            uv = uv,
            powerMw = power?.powerMw,
            currentMa = power?.currentMa,
            voltageV = power?.voltageV,
            edges = DnaMath.counterTransitions(raw.samples).size,
            fps = if (wallS > 0.5) frames / wallS else 0.0,
            clockOk = clocks.isNotEmpty() && clocks.all { it == lockKhz },
            source = power?.source,
            tempStartC = raw.tempStartMilliC?.let { it / 1000.0 },
            tempEndC = raw.tempEndMilliC?.let { it / 1000.0 },
            cpuActivePct = raw.cpuActivePct,
            divDelta = divDelta,
            faultSummary = faultSummary
        )
    }

    /** Locked clock: FPS across segments should be uniform; deviations > +/-15% from median indicate interference. */
    private fun markFpsOutliers(segments: List<Segment>) {
        val fps = segments.filter { it.powerMw != null && it.clockOk && it.fps > 0 }.map { it.fps }.sorted()
        if (fps.isEmpty()) return
        val mid = fps.size / 2
        val median = if (fps.size % 2 == 1) fps[mid] else (fps[mid - 1] + fps[mid]) / 2.0
        segments.forEach { s -> if (abs(s.fps - median) > median * 0.15) s.fpsOk = false }
    }

    /** Power saving of each complete valid non-burst A-B-B-A block (mW). */
    private fun blockSavings(segments: List<Segment>): List<Double> =
        segments.chunked(4).filter { b ->
            b.size == 4 && b.all { it.valid } &&
                !DnaMath.isBurstContaminated(b[0].powerMw!!, b[1].powerMw!!, b[2].powerMw!!, b[3].powerMw!!)
        }.map { b ->
            DnaMath.blockSaving(b[0].powerMw!!, b[1].powerMw!!, b[2].powerMw!!, b[3].powerMw!!)
        }

    private fun partialStats(segments: List<Segment>): DnaMath.Stats? =
        blockSavings(segments).takeIf { it.isNotEmpty() }?.let { DnaMath.stats(it) }

    private suspend fun waitRenderStarted(counters: GpuBenchEngine.RenderLoadCounters) {
        repeat(100) {
            if (counters.started && counters.frames.get() > 0) return
            counters.error?.let { coreError(CoreTextKey.DNA_ERR_3D_START_REASON, "A carga 3D não iniciou: $it", it) }
            delay(100L)
        }
        coreError(CoreTextKey.DNA_ERR_3D_START, "A carga 3D não iniciou.")
    }

    /** Pauses the heavy 3D loop and waits for any in-flight GPU frame to finish cleanly. */
    private suspend fun pauseRender(counters: GpuBenchEngine.RenderLoadCounters) {
        counters.paused = true
        repeat(100) {
            if (!counters.inFrame) return
            delay(10L)
        }
    }

    /**
     * Bounded thermal recovery strictly between A-B-B-A blocks: pauses the heavy 3D workload and
     * releases `min_freq` so the GPU drops to idle and clears TMU throttling before the next block.
     */
    private suspend fun coolDownBetweenBlocks(
        counters: GpuBenchEngine.RenderLoadCounters,
        lockKhz: Int,
        viaKhz: Int,
        clockSnapScript: String,
        onCooling: () -> Unit
    ) {
        onCooling()
        pauseRender(counters)
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        try {
            shell.exec("echo 0 > $df/min_freq")
            val deadline = System.nanoTime() + MAX_COOLDOWN_MS * 1_000_000L
            var elapsedMs = 0L
            while (System.nanoTime() < deadline) {
                delay(1_000L)
                elapsedMs += 1_000L
                val snap = SweepGuards.parseClockSnapshot(shell.exec(clockSnapScript).stdout)
                if (elapsedMs >= MIN_COOLDOWN_MS && !snap.isThermallyThrottled() && !snap.isMaxCapped(lockKhz)) {
                    break
                }
            }
        } finally {
            repo.lockGpuForTest(lockKhz, viaKhz)
            counters.paused = false
        }
        // Let the heavy 3D pipeline settle back into steady-state load before sampling the next block.
        delay(1_500L)
    }

    /** Counter scale verified against driver current during warmup; null falls back to sampled current. */
    private fun calibrateScale(samples: List<DnaMath.Sample>, fgResistor: Int?): Double? {
        val rate = DnaMath.counterRatePerSecond(samples) ?: return null
        val ref = DnaMath.meanDriverCurrentMa(samples) ?: return null
        return DnaMath.pickLsbMah(rate, ref, fgResistor)
    }

    private suspend fun sample(script: String, durationUs: Long): DnaMath.SegmentRaw {
        val res = shell.exec(script.replace("@DUR_US@", durationUs.toString()))
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.DNA_ERR_BAT_READ, res.stderrText) },
            debugMessage = { "Falha na leitura da bateria: ${res.stderr}" }
        )
        return DnaMath.parseSegment(res.stdout)
    }

    private suspend fun readVoltageNowV(): Double? =
        shell.readFile("${HardwareSpec.BAT_DIR}/voltage_now")?.trim()?.toLongOrNull()?.div(1_000_000.0)

    /** Localized labels rendered onto the exported 1080x1350 Silicon DNA PNG card. */
    data class CardLabels(
        val headline: String,
        val verdict: String,
        val chipLine: String,
        val labelVoltage: String,
        val labelDraw: String,
        val labelMjFrame: String,
        val labelTemp: String,
        val labelMethod: String,
        val methodValue: String,
        val footerLeft: String = ""
    )

    /**
     * Renders the 1080x1350 Silicon DNA PNG card into [outFile] (ready for FileProvider sharing).
     * Text sizes shrink automatically if a localized line exceeds the card's inner width.
     */
    suspend fun renderCardPng(report: SiliconDnaReport, outFile: File, labels: CardLabels? = null): File = withContext(Dispatchers.IO) {
        val w = 1080
        val h = 1350
        outFile.parentFile?.mkdirs()
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        try {
            val c = Canvas(bmp)

            val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(0f, 0f, 0f, h.toFloat(), 0xFF101520.toInt(), 0xFF070A10.toInt(), Shader.TileMode.CLAMP)
            }
            c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bgPaint)

            val cardRect = RectF(64f, 64f, w - 64f, h - 64f)
            val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                shader = LinearGradient(64f, 64f, 64f, h - 64f, 0x262196F3, 0xCC0D1018.toInt(), Shader.TileMode.CLAMP)
            }
            c.drawRoundRect(cardRect, 48f, 48f, cardFill)
            val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeWidth = 3f
                color = 0xAA7DD3FC.toInt()
            }
            c.drawRoundRect(cardRect, 48f, 48f, rimPaint)

            val mono = Typeface.MONOSPACE
            val titleP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF7DD3FC.toInt()
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 32f
                letterSpacing = 0.18f
            }
            val bigP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFF5F9FF.toInt()
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 92f
            }
            val labelP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFF9AA8BC.toInt()
                typeface = mono
                textSize = 30f
            }
            val valP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = 0xFFF5F9FF.toInt()
                typeface = Typeface.create(mono, Typeface.BOLD)
                textSize = 40f
            }

            fun drawFitted(text: String, y: Float, base: Paint, minSize: Float = 18f) {
                val p = Paint(base)
                val maxW = 840f
                val m = p.measureText(text)
                if (m > maxW && m > 0f) p.textSize = (base.textSize * (maxW / m)).coerceAtLeast(minSize)
                c.drawText(text, 120f, y, p)
            }

            val lbl = labels ?: CardLabels(
                headline = dnaHeadline(report),
                verdict = dnaVerdictText(report.verdict),
                chipLine = "${ChipProfiles.current.name} · ${ChipProfiles.current.gpuName} · GPU locked at ${report.lockMhz} MHz",
                labelVoltage = "GPU VOLTAGE (STOCK → CURVE)",
                labelDraw = "DEVICE DRAW (STOCK → CURVE)",
                labelMjFrame = "ENERGY PER FRAME",
                labelTemp = "AVG GPU TEMPERATURE (STOCK → CURVE)",
                labelMethod = "METHOD",
                methodValue = "${report.blocksUsed}/${report.blocksTotal} A-B-B-A blocks · ${report.source.label}"
            )
            drawFitted("EXYVOLT · SILICON DNA", 165f, titleP, 22f)
            drawFitted(lbl.headline, 290f, bigP, 48f)
            drawFitted(lbl.verdict, 350f, labelP, 20f)
            drawFitted(lbl.chipLine, 398f, labelP, 18f)

            var y = 492f
            fun drawMetric(textLabel: String, v: String) {
                drawFitted(textLabel, y, labelP, 18f)
                drawFitted(v, y + 48f, valP, 24f)
                y += 120f
            }

            drawMetric(lbl.labelVoltage, "${fmt1(report.factoryMv)} → ${fmt1(report.uvMv)} mV")
            drawMetric(lbl.labelDraw, "${fmtW(report.factoryPowerMw)} → ${fmtW(report.uvPowerMw)} W")
            drawMetric(lbl.labelMjFrame, "${fmt2(report.factoryMjPerFrame)} → ${fmt2(report.uvMjPerFrame)} mJ")
            drawMetric(lbl.labelTemp, formatPairedTemp(report))
            drawMetric(lbl.labelMethod, lbl.methodValue)

            if (lbl.footerLeft.isNotBlank()) {
                val footerY = h - 64f - 44f
                val sepP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0x16FFFFFF
                    strokeWidth = 1.5f
                }
                c.drawLine(120f, footerY - 36f, 960f, footerY - 36f, sepP)
                val footerP = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF7E8FA6.toInt()
                    typeface = mono
                    textSize = 22f
                }
                drawFitted(lbl.footerLeft, footerY, footerP, 16f)
            }

            FileOutputStream(outFile).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
        } finally {
            bmp.recycle()
        }
        outFile
    }

    companion object {
        const val BLOCKS = 8
        const val SETTLE_MS = 1_800L
        const val SEGMENT_US = 5_000_000L
        const val SEGMENT_US_SAMPLED = 6_000_000L
        const val IDLE_US = 5_000_000L
        const val WARMUP_US = 12_000_000L
        const val MIN_COOLDOWN_MS = 3_000L
        const val MAX_COOLDOWN_MS = 25_000L

        private fun fmt1(v: Double) = if (v.isFinite()) "%.1f".format(v) else "—"
        private fun fmt2(v: Double) = if (v.isFinite()) "%.2f".format(v) else "—"
        private fun fmtW(mw: Double) = if (mw.isFinite()) "%.2f".format(mw / 1000.0) else "—"

        /**
         * Formats paired A-B-B-A GPU temperature (Stock → UV, with drift-cancelled ΔT when
         * available), falling back to a dash-separated range (`min – max °C`) so the `→` arrow
         * never visually implies UV heated the GPU.
         */
        fun formatPairedTemp(r: SiliconDnaReport): String {
            val f = r.gpuTempFactoryC
            val u = r.gpuTempUvC
            if (f != null && u != null && f.isFinite() && u.isFinite()) {
                val dt = r.gpuTempDeltaC ?: (u - f)
                val deltaStr = when {
                    abs(dt) < 0.05 -> " (=)"
                    dt < 0 -> " (−${"%.1f".format(-dt)} °C)"
                    else -> " (+${"%.1f".format(dt)} °C)"
                }
                return "${fmt1(f)} → ${fmt1(u)} °C$deltaStr"
            }
            val lo = r.gpuTempMinC ?: r.gpuTempStartC
            val hi = r.gpuTempPeakC ?: r.gpuTempEndC
            return if (lo != null && hi != null) "${fmt1(lo)} – ${fmt1(hi)} °C" else "—"
        }

        /** Headline: saving +/- CI (or why no figure is available). */
        fun dnaHeadline(r: SiliconDnaReport): String = when (r.verdict) {
            DnaMath.Verdict.INCONCLUSIVE -> "Inconclusivo"
            DnaMath.Verdict.UNSTABLE -> "Curva instável"
            else -> "${"%+.0f".format(-r.savingMw)} ± ${"%.0f".format(r.savingCiMw)} mW"
        }

        fun dnaVerdictText(v: DnaMath.Verdict): String = when (v) {
            DnaMath.Verdict.SAVES -> "A curva economiza energia (diferença acima do ruído)"
            DnaMath.Verdict.NO_DIFFERENCE -> "Diferença dentro do ruído da medição"
            DnaMath.Verdict.COSTS_MORE -> "A curva gastou mais que a fábrica"
            DnaMath.Verdict.INCONCLUSIVE -> "Poucos blocos válidos para concluir"
            DnaMath.Verdict.UNSTABLE -> "A GPU errou quadros com a curva: refaça o Sweep"
        }
    }
}
