package com.exyvolt.app.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfile
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.CurvaOrigin
import com.exyvolt.app.core.CurvaPoint
import com.exyvolt.app.core.CurvaSource
import com.exyvolt.app.core.FvPoint
import com.exyvolt.app.core.FvmapMath
import com.exyvolt.app.core.HardwareSpec
import com.exyvolt.app.core.KsuModuleStatus
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/** One oscilloscope point: clock, stock voltage, and UV curve voltage (mV). */
internal data class OscPoint(val mhz: Int, val stockMv: Double, val uvMv: Double)

/**
 * Chart points. Stock = live fvmap or cached copy from the last read; UV = what the Sweep-measured curve
 * applies on this chip (same rule as te_curve: up to 20 steps). Also returns whether the data came from
 * the chip (true) or the reference table (false).
 */
internal fun buildOscPoints(
    liveG3d: List<FvPoint>,
    factoryG3d: List<FvPoint>,
    curva: List<CurvaPoint>,
    profile: ChipProfile = ChipProfiles.current
): Pair<List<OscPoint>, Boolean> {
    // Without a Sweep-measured curve, the UV line coincides with stock (the app ships no preset curve).
    val factory = liveG3d.takeIf { it.size >= profile.gpuLevels } ?: factoryG3d.takeIf { it.size >= profile.gpuLevels }
    if (factory != null) {
        val targetByIdx = curva.associateBy { it.index }
        val pts = factory.filter { it.rateKhz >= profile.gpuMinKhz }.sortedBy { it.rateKhz }.map { p ->
            val target = targetByIdx[p.index]?.targetUv ?: p.origUv
            val uv = if (target < p.origUv) {
                val drop = ((p.origUv - target) / HardwareSpec.STEP_UV).coerceAtMost(HardwareSpec.MAX_GPU_DROP_STEPS)
                (p.origUv - drop * HardwareSpec.STEP_UV).coerceAtLeast(HardwareSpec.FLOOR_UV)
            } else {
                p.origUv
            }
            OscPoint(p.rateKhz / 1000, p.origUv / 1000.0, uv / 1000.0)
        }
        if (pts.size >= 2) return pts to true
    }
    val targetByMhz = curva.associateBy { it.mhz }
    val pts = profile.referenceG3d.map { (mhz, stockUv) ->
        val target = targetByMhz[mhz]?.targetUv ?: stockUv
        OscPoint(mhz, stockUv / 1000.0, minOf(target, stockUv) / 1000.0)
    }
    return pts to false
}

/**
 * Silicon oscilloscope (live MHz vs. mV): dashed stock line vs. red UV curve + saved
 * envelope + cursor at the live clock. Tap or drag to inspect a point; returns to live tracking after 5 s.
 */
@Composable
internal fun SiliconOscilloscope(
    clockLabel: String,
    liveKhz: Int,
    modeLabel: String,
    isUvActive: Boolean,
    tempC: Double?,
    liveG3d: List<FvPoint>,
    factoryG3d: List<FvPoint>,
    curva: List<CurvaPoint>
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current

    val (curveData, realData) = remember(liveG3d, factoryG3d, curva) { buildOscPoints(liveG3d, factoryG3d, curva) }
    val n = curveData.size.coerceAtLeast(2)

    var selectedIdx by remember { mutableIntStateOf(-1) }
    var touchTick by remember { mutableIntStateOf(0) }
    LaunchedEffect(selectedIdx, touchTick) {
        if (selectedIdx >= 0) {
            delay(5000)
            selectedIdx = -1
        }
    }

    val liveMhz = liveKhz / 1000
    val livePos = remember(liveMhz, curveData) {
        if (liveMhz <= 0) 0f else {
            val idx = curveData.indexOfLast { it.mhz <= liveMhz }.coerceIn(0, curveData.lastIndex)
            idx.toFloat() / curveData.lastIndex.coerceAtLeast(1)
        }
    }
    val inspected = curveData.getOrNull(selectedIdx)
    val animCursor by animateFloatAsState(
        targetValue = if (inspected != null) selectedIdx.toFloat() / curveData.lastIndex.coerceAtLeast(1) else livePos,
        animationSpec = ExpressiveSpring,
        label = "oscCursor"
    )
    val avgSaveMv = remember(curveData) { curveData.map { (it.stockMv - it.uvMv).coerceAtLeast(0.0) }.average() }
    val minMv = remember(curveData) { (curveData.minOfOrNull { it.uvMv } ?: 450.0) - 15.0 }
    val maxMv = remember(curveData) { (curveData.maxOfOrNull { it.stockMv } ?: 760.0) + 15.0 }

    fun idxAt(x: Float, widthPx: Int, padPx: Float): Int {
        val inner = (widthPx - 2f * padPx).coerceAtLeast(1f)
        val frac = ((x - padPx) / inner).coerceIn(0f, 1f)
        return (frac * (n - 1)).roundToInt()
    }

    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Bottom
        ) {
            Column(Modifier.weight(1f)) {
                Text(modeLabel.uppercase(), style = CardTitleStyle, color = pal.inkMuted)
                Text(clockLabel, fontFamily = FontFamily.SansSerif, fontWeight = FontWeight.Bold,
                    fontSize = 30.sp, letterSpacing = (-1).sp, color = pal.inkPrimary)
            }
            Column(horizontalAlignment = Alignment.End) {
                Text("GPU", style = CardTitleStyle, color = pal.inkMuted)
                Text(tempC?.let { "%.1f °C".format(it) } ?: "— °C",
                    fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium,
                    fontSize = 18.sp, color = if ((tempC ?: 0.0) >= 65.0) pal.warn else pal.inkPrimary)
            }
        }
        Spacer(Modifier.height(8.dp))
        RegistrationScale()
        Spacer(Modifier.height(4.dp))
        Text(
            if (inspected != null) {
                "${inspected.mhz} MHz   ${"%.1f".format(inspected.stockMv)} → ${"%.1f".format(inspected.uvMv)} mV"
            } else {
                stringResource(R.string.osc_avg_uv, avgSaveMv, if (realData) "" else stringResource(R.string.osc_ref_suffix))
            },
            fontFamily = FontFamily.Monospace, fontSize = 11.sp,
            color = if (inspected != null) pal.accent else pal.inkMuted
        )
        Spacer(Modifier.height(8.dp))

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(126.dp)
                .clip(androidx.compose.ui.graphics.RectangleShape)
                .background(pal.bgMid)
                .border(1.dp, pal.rimSoft, androidx.compose.ui.graphics.RectangleShape)
                .pointerInput(n) {
                    val pad = 10.dp.toPx()
                    detectTapGestures { pos ->
                        val i = idxAt(pos.x, size.width, pad)
                        selectedIdx = if (i == selectedIdx) -1 else i
                        touchTick++
                        view.hapticTick()
                    }
                }
                .pointerInput(n) {
                    val pad = 10.dp.toPx()
                    detectHorizontalDragGestures(
                        onDragStart = { pos ->
                            selectedIdx = idxAt(pos.x, size.width, pad)
                            touchTick++
                        }
                    ) { change, _ ->
                        change.consume()
                        val i = idxAt(change.position.x, size.width, pad)
                        if (i != selectedIdx) {
                            selectedIdx = i
                            view.hapticTick()
                        }
                        touchTick++
                    }
                }
                .padding(horizontal = 10.dp, vertical = 10.dp)
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height

                fun xFor(i: Int): Float = (i.toFloat() / (n - 1)) * w
                fun yFor(mv: Double): Float = h - (((mv - minMv) / (maxMv - minMv)).toFloat().coerceIn(0f, 1f) * h)

                for (i in 0 until n) {
                    val x = xFor(i)
                    drawLine(pal.rimSoft, Offset(x, 0f), Offset(x, h), strokeWidth = 1f)
                    drawLine(pal.inkMuted, Offset(x, h - 4.dp.toPx()), Offset(x, h), strokeWidth = 1.dp.toPx())
                }
                for (g in 0..3) {
                    val gy = h * g / 3f
                    drawLine(pal.track, Offset(0f, gy), Offset(w, gy), strokeWidth = 1f)
                }

                // Shaded area between stock and UV curve (saved voltage envelope)
                val areaPath = Path().apply {
                    curveData.forEachIndexed { i, p ->
                        val x = xFor(i); val y = yFor(p.stockMv)
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                    for (i in curveData.lastIndex downTo 0) {
                        lineTo(xFor(i), yFor(curveData[i].uvMv))
                    }
                    close()
                }
                drawPath(
                    areaPath,
                    color = pal.accent.copy(alpha = if (isUvActive) .22f else .10f)
                )

                // Dashed stock curve line
                val stockPath = Path().apply {
                    curveData.forEachIndexed { i, p ->
                        val x = xFor(i); val y = yFor(p.stockMv)
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
                drawPath(
                    stockPath,
                    color = pal.inkMuted.copy(alpha = 0.55f),
                    style = Stroke(width = 1.6.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(8f, 6f)))
                )

                // Solid UV curve line
                val uvPath = Path().apply {
                    curveData.forEachIndexed { i, p ->
                        val x = xFor(i); val y = yFor(p.uvMv)
                        if (i == 0) moveTo(x, y) else lineTo(x, y)
                    }
                }
                drawPath(
                    uvPath,
                    color = pal.accent,
                    style = Stroke(width = 2.4.dp.toPx(), cap = StrokeCap.Round)
                )

                // Inspected point: marks stock and UV on the same vertical line
                inspected?.let { p ->
                    val ix = xFor(selectedIdx)
                    val mk = 5.dp.toPx()
                    drawRect(pal.inkMuted, topLeft = Offset(ix - mk / 2f, yFor(p.stockMv) - mk / 2f), size = Size(mk, mk))
                }

                // Tracking cursor at live clock (or inspected point), interpolated between points
                val pos = animCursor * (n - 1)
                val i0 = pos.toInt().coerceIn(0, n - 1)
                val i1 = (i0 + 1).coerceAtMost(n - 1)
                val f = (pos - i0).toDouble()
                fun mvAt(i: Int) = if (isUvActive || inspected != null) curveData[i].uvMv else curveData[i].stockMv
                val cx = animCursor * w
                val cy = yFor(mvAt(i0) + (mvAt(i1) - mvAt(i0)) * f)
                drawLine(pal.accent2.copy(alpha = 0.30f), Offset(cx, 0f), Offset(cx, h), strokeWidth = 1.dp.toPx())
                val sq = 7.dp.toPx()
                drawRect(pal.accent2, topLeft = Offset(cx - sq / 2f, cy - sq / 2f), size = Size(sq, sq))
                drawRect(pal.surfaceCore, topLeft = Offset(cx - 2.dp.toPx(), cy - 2.dp.toPx()), size = Size(4.dp.toPx(), 4.dp.toPx()))
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("${curveData.firstOrNull()?.mhz ?: 0} MHz", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
            Text(stringResource(R.string.osc_touch_hint), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
            Text("${curveData.lastOrNull()?.mhz ?: 0} MHz", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
        }
    }
}

/**
 * Dashboard toggle between stock voltage and the Sweep-measured undervolt curve.
 * Without a measured curve, the right side prompts the user and tapping switches to the Sweep tab.
 */
@Composable
internal fun SlidingModeToggle(
    isUv: Boolean,
    enabled: Boolean = true,
    uvReady: Boolean,
    uvSubtitle: String,
    onSelectStk: () -> Unit,
    onSelectUv: () -> Unit
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .alpha(if (enabled) 1f else 0.45f)
            .clip(androidx.compose.ui.graphics.RectangleShape)
            .background(pal.track)
            .border(1.dp, pal.rimSoft, androidx.compose.ui.graphics.RectangleShape)
            .padding(3.dp)
    ) {
        val half = maxWidth / 2
        val halfPx = with(density) { half.toPx() }
        val slidePx by animateFloatAsState(if (isUv) halfPx else 0f, ExpressiveSpring, label = "modePx")
        SelectionPlate(
            modifier = Modifier
                .graphicsLayer { translationX = slidePx }
                .width(half)
                .height(with(density) { 54.sp.toDp().coerceAtLeast(52.dp) }),
        )
        Row(modifier = Modifier.fillMaxWidth().height(with(density) { 54.sp.toDp().coerceAtLeast(52.dp) }), verticalAlignment = Alignment.CenterVertically) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(androidx.compose.ui.graphics.RectangleShape)
                    .clickable(enabled = enabled && isUv) { view.hapticTick(); onSelectStk() }
            ) {
                Text(stringResource(R.string.mode_stock), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.sp, letterSpacing = 0.8.sp, color = if (!isUv) pal.inkPrimary else pal.inkMuted)
                Text(stringResource(R.string.mode_stock_sub), fontSize = 12.sp, color = if (!isUv) pal.accent2 else pal.inkDim, maxLines = 1)
            }
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(androidx.compose.ui.graphics.RectangleShape)
                    .clickable(enabled = enabled && !isUv) { view.hapticTick(); onSelectUv() }
            ) {
                Text(
                    stringResource(R.string.mode_undervolt),
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 12.sp,
                    letterSpacing = 0.8.sp,
                    color = when {
                        isUv -> pal.inkPrimary
                        uvReady -> pal.inkMuted
                        else -> pal.inkDim
                    }
                )
                Text(
                    uvSubtitle,
                    fontSize = 12.sp,
                    color = when {
                        isUv -> pal.accent2
                        uvReady -> pal.inkDim
                        else -> pal.warn
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** Is the saved curve usable? Must be Sweep-measured and, if fingerprinted, match this stock table. */
internal fun curveUsable(state: KernelUiState): Boolean {
    val src = state.curvaSource ?: return false
    if (!src.calibrated || state.curvaPoints.isEmpty()) return false
    return src.matches(FvmapMath.fvmapFingerprint(state.factoryG3d)) != false
}

/** Subtitle on the UV side of the toggle: max drop of the curve, or what is missing to get one. */
@Composable
internal fun uvToggleSubtitle(state: KernelUiState): String {
    val src = state.curvaSource
    return when {
        src == null || src.origin == CurvaOrigin.MISSING -> stringResource(R.string.uv_sub_measure)
        !src.calibrated -> stringResource(R.string.uv_sub_remeasure)
        src.matches(FvmapMath.fvmapFingerprint(state.factoryG3d)) == false -> stringResource(R.string.uv_sub_other_chip)
        else -> {
            val drop = buildOscPoints(state.fvmapPoints.filter { it.domain == "G3D" }, state.factoryG3d, state.curvaPoints)
                .first.maxOfOrNull { it.stockMv - it.uvMv }
            if (drop != null && drop >= 1.0) stringResource(R.string.uv_sub_your_curve_drop, drop) else stringResource(R.string.uv_sub_your_curve)
        }
    }
}

/**
 * Dashboard CURVE card: curve origin, te_gguard status, and boot module state. [usable] = [curveUsable].
 * Receives only the fields it uses so it does not recompose on every telemetry tick.
 */
@Composable
internal fun CurvaStatusCard(
    src: CurvaSource?,
    ksu: KsuModuleStatus?,
    rootGranted: Boolean,
    guardOn: Boolean,
    usable: Boolean,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val pal = LocalExyPalette.current
    val (bootRes, bootOk) = when {
        ksu == null -> (if (rootGranted) R.string.curve_boot_checking else R.string.curve_boot_unknown) to true
        !ksu.installed -> R.string.curve_boot_not_installed to true
        !ksu.enabled -> R.string.curve_boot_disabled to false
        !ksu.kernelMatches -> R.string.curve_boot_kernel_changed to false
        ksu.bootBlocked -> R.string.curve_boot_blocked to false
        ksu.legacyCurve -> R.string.curve_boot_legacy to false
        !ksu.curvaInSync -> R.string.curve_boot_outdated to false
        ksu.stabilizing -> R.string.curve_boot_stabilizing to true
        else -> R.string.curve_boot_active to true
    }
    val detailRes = when {
        src == null -> null
        src.origin == CurvaOrigin.MISSING -> R.string.curve_detail_missing
        src.origin == CurvaOrigin.LEGACY -> R.string.curve_detail_legacy
        !src.calibrated -> R.string.curve_detail_unknown
        !usable -> R.string.curve_detail_other_stock
        else -> R.string.curve_detail_measured
    }
    Panel(modifier = modifier, onClick = onClick) {
        Text(stringResource(R.string.curve_card_title), style = CardTitleStyle, color = pal.accent)
        Spacer(Modifier.height(4.dp))
        Text(
            src?.uiLabel() ?: "-",
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 16.sp,
            color = pal.inkPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(2.dp))
        if (detailRes != null) {
            Text(
                stringResource(detailRes),
                fontSize = 11.sp,
                color = if (usable) pal.inkMuted else pal.warn,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            stringResource(if (guardOn) R.string.curve_guard_armed else R.string.curve_guard_off),
            fontSize = 11.sp,
            color = if (guardOn) pal.accent2 else pal.inkMuted,
            maxLines = 1
        )
        Text(stringResource(bootRes), fontSize = 11.sp, color = if (bootOk) pal.inkMuted else pal.warn, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
