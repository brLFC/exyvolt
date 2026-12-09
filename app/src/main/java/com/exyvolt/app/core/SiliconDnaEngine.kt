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
    val gpuTempStartC: Double?,
    val gpuTempEndC: Double?,
    val source: DnaMath.Source,
    val exportedPath: String? = null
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
    private val bench = GpuBenchEngine()

    private class Segment(
        val uv: Boolean,
        val powerMw: Double?,
        val fps: Double,
        val clockOk: Boolean,
        val source: DnaMath.Source?,
        val tempStartC: Double?,
        val tempEndC: Double?
    ) {
        var fpsOk = true
        val valid: Boolean get() = powerMw != null && clockOk && fpsOk && fps > 0.0
    }

    suspend fun run(onState: (SiliconDnaState) -> Unit): SiliconDnaReport = withContext(Dispatchers.IO) {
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
        val lockIdx = DnaMath.chooseLockLevel(curve.g3d, curve.steps, snap.availableKhz.toSet())
            ?: coreError(CoreTextKey.DNA_ERR_NO_DROP, "A curva não rebaixa nenhum nível de clock da GPU: não há o que medir.")
        val lockPoint = curve.g3d[lockIdx]
        val lockKhz = lockPoint.rateKhz
        val viaKhz = DnaMath.neighborKhz(lockKhz, levels)
            ?: coreError(CoreTextKey.DNA_ERR_NO_NEIGHBOR, "Sem nível vizinho para trocar a tensão da GPU.")
        val factoryMv = lockPoint.origUv / 1000.0
        val uvMv = (lockPoint.origUv + curve.steps[lockIdx] * HardwareSpec.STEP_UV) / 1000.0

        val fg = FuelGaugeProbe.probe(shell)
        val tempPath = repo.resolveG3dTempPath()
        val script = FuelGaugeProbe.loadSamplerScript(context, fg?.path, tempPath)
        val counters = GpuBenchEngine.RenderLoadCounters().apply { paused = true }

        try {
            coroutineScope {
                val render = launch(Dispatchers.Default) { bench.runRender3dLoad(counters) }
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

                    // Verify on the PMIC that GPU rail voltage actually changes between modes.
                    progress("Conferindo a tensão no PMIC...", 0.15f, CoreText.Res(CoreTextKey.DNA_PHASE_PMIC))
                    val railFactory = repo.readGpuRailMv()
                    repo.setTestCurve(uv = true, spec = curve.spec, lockKhz = lockKhz, viaKhz = viaKhz)
                    delay(300L)
                    val railUv = repo.readGpuRailMv()

                    // A-B-B-A blocks.
                    val order = DnaMath.abbaOrder(BLOCKS)
                    val segments = mutableListOf<Segment>()
                    var uvChecked = 0L
                    var uvErrors = 0L
                    order.forEachIndexed { i, uv ->
                        val block = i / 4 + 1
                        val p = 0.18f + 0.80f * i / order.size
                        val partial = partialStats(segments)
                        progress(
                            "Bloco $block/$BLOCKS · ${if (uv) "curva UV" else "fábrica"}",
                            p,
                            CoreText.Res(if (uv) CoreTextKey.DNA_PHASE_BLOCK_UV else CoreTextKey.DNA_PHASE_BLOCK_STOCK, block, BLOCKS),
                            partial
                        )
                        repo.setTestCurve(uv = uv, spec = curve.spec, lockKhz = lockKhz, viaKhz = viaKhz)
                        delay(SETTLE_MS)
                        val f0 = counters.frames.get()
                        val c0 = counters.checkedFrames.get()
                        val d0 = counters.divergences.get()
                        val w0 = System.nanoTime()
                        val raw = sample(script, SEGMENT_US)
                        val wallS = (System.nanoTime() - w0) / 1e9
                        val frames = counters.frames.get() - f0
                        counters.error?.let { coreError(CoreTextKey.DNA_ERR_3D_STOPPED, "A carga 3D parou: $it", it) }
                        if (uv) {
                            uvChecked += counters.checkedFrames.get() - c0
                            uvErrors += counters.divergences.get() - d0
                            val curFault = SweepGuards.parseFaultSnapshot(
                                shell.exec(faultScript).stdout,
                                fallbackGuardFired = faultSnap.guardFired
                            )
                            val delta = SweepGuards.diffFaults(faultSnap.copy(dmesgFaults = seenDmesg), curFault)
                            seenDmesg.addAll(curFault.dmesgFaults)
                            faultSnap = curFault
                            if (delta.anyFault) {
                                uvErrors++
                                // If te_gguard restored stock fvmap in RAM, unload te_curve so the next UV
                                // segment reloads fresh UV instead of measuring stock as UV.
                                if (delta.fvmapRestoredByGuard) {
                                    shell.exec("lsmod | grep -q '^te_curve ' && rmmod te_curve 2>/dev/null || true")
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
                        segments += buildSegment(uv, raw, frames, wallS, lockKhz, lsbMah, voltageFallback)
                        if (i % 4 == 3) {
                            FuelGaugeProbe.batteryProblemUi(shell, forDna = true)?.let { ui ->
                                coreError(ui, "Battery check failed during Silicon DNA.")
                            }
                        }
                    }

                    markFpsOutliers(segments)
                    val savings = blockSavings(segments)
                    val stats = DnaMath.stats(savings)
                    val valid = segments.filter { it.valid }
                    val factorySegs = valid.filter { !it.uv }
                    val uvSegs = valid.filter { it.uv }
                    val report = SiliconDnaReport(
                        verdict = DnaMath.verdict(stats, uvErrors),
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
                        gpuTempStartC = segments.firstOrNull()?.tempStartC,
                        gpuTempEndC = segments.lastOrNull()?.tempEndC,
                        source = valid.firstNotNullOfOrNull { it.source } ?: DnaMath.Source.SAMPLED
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
        voltageFallback: Double?
    ): Segment {
        val clocks = raw.samples.mapNotNull { it.gpuKhz }
        val power = DnaMath.segmentPower(raw.samples, lsbMah, voltageFallback)
        return Segment(
            uv = uv,
            powerMw = power?.powerMw,
            fps = if (wallS > 0.5) frames / wallS else 0.0,
            clockOk = clocks.isNotEmpty() && clocks.all { it == lockKhz },
            source = power?.source,
            tempStartC = raw.tempStartMilliC?.let { it / 1000.0 },
            tempEndC = raw.tempEndMilliC?.let { it / 1000.0 }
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

    /** Power saving of each complete valid A-B-B-A block (mW). */
    private fun blockSavings(segments: List<Segment>): List<Double> =
        segments.chunked(4).filter { b -> b.size == 4 && b.all { it.valid } }.map { b ->
            DnaMath.blockSaving(b[0].powerMw!!, b[1].powerMw!!, b[2].powerMw!!, b[3].powerMw!!)
        }

    private fun partialStats(segments: List<Segment>): DnaMath.Stats? =
        blockSavings(segments).takeIf { it.isNotEmpty() }?.let { DnaMath.stats(it) }

    private suspend fun waitRenderStarted(counters: GpuBenchEngine.RenderLoadCounters) {
        repeat(50) {
            if (counters.started && counters.frames.get() > 0) return
            counters.error?.let { coreError(CoreTextKey.DNA_ERR_3D_START_REASON, "A carga 3D não iniciou: $it", it) }
            delay(100L)
        }
        coreError(CoreTextKey.DNA_ERR_3D_START, "A carga 3D não iniciou.")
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
        val methodValue: String
    )

    /** Exports the Silicon DNA card as a 1080x1350 PNG to /sdcard/Download/ExyVolt_SiliconDNA.png. */
    suspend fun exportCardPng(report: SiliconDnaReport, labels: CardLabels? = null): String = withContext(Dispatchers.IO) {
        val w = 1080
        val h = 1350
        val tmp = File(context.cacheDir, "ExyVolt_SiliconDNA.png")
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

            val lbl = labels ?: CardLabels(
                headline = dnaHeadline(report),
                verdict = dnaVerdictText(report.verdict),
                chipLine = "${ChipProfiles.current.name} · ${ChipProfiles.current.gpuName} · GPU locked at ${report.lockMhz} MHz",
                labelVoltage = "GPU VOLTAGE (STOCK → CURVE)",
                labelDraw = "DEVICE DRAW (STOCK → CURVE)",
                labelMjFrame = "ENERGY PER FRAME",
                labelTemp = "GPU TEMPERATURE (START → END)",
                labelMethod = "METHOD",
                methodValue = "${report.blocksUsed}/${report.blocksTotal} A-B-B-A blocks · ${report.source.label}"
            )
            c.drawText("EXYVOLT · SILICON DNA", 120f, 165f, titleP)
            c.drawText(lbl.headline, 120f, 290f, bigP)
            c.drawText(lbl.verdict, 120f, 350f, labelP)
            c.drawText(lbl.chipLine, 120f, 398f, labelP)

            var y = 500f
            fun drawMetric(textLabel: String, v: String) {
                c.drawText(textLabel, 120f, y, labelP)
                c.drawText(v, 120f, y + 50f, valP)
                y += 124f
            }

            drawMetric(lbl.labelVoltage, "${fmt1(report.factoryMv)} → ${fmt1(report.uvMv)} mV")
            drawMetric(lbl.labelDraw, "${fmtW(report.factoryPowerMw)} → ${fmtW(report.uvPowerMw)} W")
            drawMetric(lbl.labelMjFrame, "${fmt2(report.factoryMjPerFrame)} → ${fmt2(report.uvMjPerFrame)} mJ")
            drawMetric(lbl.labelTemp, "${report.gpuTempStartC?.let { fmt1(it) } ?: "—"} → ${report.gpuTempEndC?.let { fmt1(it) } ?: "—"} °C")
            drawMetric(lbl.labelMethod, lbl.methodValue)

            FileOutputStream(tmp).use { out -> bmp.compress(Bitmap.CompressFormat.PNG, 100, out) }
        } finally {
            bmp.recycle()
        }

        val dst = "/sdcard/Download/ExyVolt_SiliconDNA.png"
        val res = shell.exec("cp ${RootShell.shellQuote(tmp.absolutePath)} ${RootShell.shellQuote(dst)} && chmod 644 ${RootShell.shellQuote(dst)}")
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.DNA_ERR_EXPORT_PNG, res.stderrText) },
            debugMessage = { "Falha ao exportar PNG: ${res.stderr}" }
        )
        dst
    }

    companion object {
        const val BLOCKS = 6
        const val SETTLE_MS = 1_200L
        const val SEGMENT_US = 4_500_000L
        const val IDLE_US = 5_000_000L
        const val WARMUP_US = 8_000_000L

        private fun fmt1(v: Double) = if (v.isFinite()) "%.1f".format(v) else "—"
        private fun fmt2(v: Double) = if (v.isFinite()) "%.2f".format(v) else "—"
        private fun fmtW(mw: Double) = if (mw.isFinite()) "%.2f".format(mw / 1000.0) else "—"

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
