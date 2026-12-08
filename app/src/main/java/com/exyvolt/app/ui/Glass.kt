package com.exyvolt.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.ui.theme.ExyPalette
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlin.math.abs
import kotlin.math.roundToInt

/** Shared card title style used across the app (subtle, sans-serif, tracked). */
internal val CardTitleStyle = TextStyle(fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)

/**
 * Frosted glass modifier: diagonal translucent fill (brighter top-left), diffuse upper glare,
 * thin specular sheen below the top edge, and gradient rim border.
 *
 * [highlighted] tints the glass with [tint]; [fill] and [rim] override fill/border for custom surfaces.
 */
internal fun Modifier.glass(
    pal: ExyPalette,
    cornerRadius: Dp,
    highlighted: Boolean = false,
    tint: Color = pal.accent,
    fill: List<Color>? = null,
    rim: Brush? = null
): Modifier {
    val shape = RoundedCornerShape(cornerRadius)
    val fillColors = fill ?: if (highlighted) listOf(pal.glassActiveTop, pal.glassActiveBottom) else listOf(pal.glassTop, pal.glassBottom)
    val rimBrush = rim ?: Brush.linearGradient(
        if (highlighted) listOf(pal.rimActive, pal.rimBright, pal.rimSoft) else listOf(pal.rimBright, pal.rimSoft, pal.rimSoft)
    )
    return this
        .clip(shape)
        .background(Brush.linearGradient(fillColors))
        .drawBehind {
            val w = size.width
            val h = size.height
            if (w <= 0f || h <= 0f) return@drawBehind
            drawRect(Brush.verticalGradient(listOf(pal.glassGlare, Color.Transparent), endY = h * 0.5f), size = Size(w, h * 0.5f))
            // Radius must always be > 0: Android's RadialGradient throws on radius 0.
            if (highlighted) {
                val c = Offset(w * 0.12f, 0f)
                val r = w * 0.75f
                drawCircle(Brush.radialGradient(listOf(tint.copy(alpha = 0.20f), Color.Transparent), center = c, radius = r), radius = r, center = c)
            }
            val inset = minOf(cornerRadius.toPx(), w / 4f)
            val y = 1.5.dp.toPx()
            drawLine(
                brush = Brush.horizontalGradient(listOf(Color.Transparent, pal.glassSheen, Color.Transparent), startX = inset, endX = w - inset),
                start = Offset(inset, y),
                end = Offset(w - inset, y),
                strokeWidth = 1.dp.toPx(),
                cap = StrokeCap.Round
            )
        }
        .border(1.dp, rimBrush, shape)
}

private const val THUMB_NONE = 0
private const val THUMB_LO = 1
private const val THUMB_HI = 2

/** Overlapping thumbs: initial drag direction decides which thumb moves. */
private const val THUMB_EITHER = 3

private val SLIDER_INSET = 14.dp

/** Fractional index of [khz] in ascending table [freqs] (live clock may sit between steps). */
private fun fractionalIndex(freqs: List<Int>, khz: Int): Float {
    if (khz <= freqs.first()) return 0f
    if (khz >= freqs.last()) return freqs.lastIndex.toFloat()
    val j = freqs.indexOfLast { it <= khz }
    return j + (khz - freqs[j]).toFloat() / (freqs[j + 1] - freqs[j])
}

/**
 * Clock range slider (min..max) over ascending table [freqsKhz]. Dragging previews values live and
 * commits once on release; tapping the track moves the nearest thumb. The bright dot shows the live clock.
 *
 * Returning false from [onCommit] snaps thumbs back to the committed range.
 */
@Composable
internal fun ClockRangeSlider(
    freqsKhz: List<Int>,
    minKhz: Int,
    maxKhz: Int,
    curKhz: Int,
    enabled: Boolean,
    onCommit: (minKhz: Int, maxKhz: Int) -> Boolean
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val last = freqsKhz.lastIndex
    // Kernel rounding: min snaps to first table clock >= value, max to last table clock <= value.
    val committedLo = freqsKhz.indexOfFirst { it >= minKhz }.let { if (it < 0) last else it }
    val committedHi = freqsKhz.indexOfLast { it <= maxKhz }.let { if (it < 0) 0 else it }.coerceAtLeast(committedLo)

    var lo by remember { mutableIntStateOf(committedLo) }
    var hi by remember { mutableIntStateOf(committedHi) }
    var active by remember { mutableIntStateOf(THUMB_NONE) }
    // When not dragging, track the committed kernel bounds.
    LaunchedEffect(committedLo, committedHi, last) {
        if (active == THUMB_NONE) {
            lo = committedLo
            hi = committedHi
        }
    }
    val committed by rememberUpdatedState(committedLo to committedHi)
    val freqs by rememberUpdatedState(freqsKhz)
    val commit by rememberUpdatedState(onCommit)

    fun finish() {
        active = THUMB_NONE
        val (cLo, cHi) = committed
        val n = freqs.lastIndex
        val l = lo.coerceIn(0, n)
        val h = hi.coerceIn(l, n)
        if ((l != cLo || h != cHi) && !commit(freqs[l], freqs[h])) {
            lo = cLo
            hi = cHi
        }
    }

    // Before LaunchedEffect runs, a shorter newly switched table may briefly meet old indices.
    val loI = lo.coerceIn(0, last)
    val hiI = hi.coerceIn(loI, last)

    val rangeDesc = stringResource(R.string.slider_cd_range, freqsKhz[loI] / 1000, freqsKhz[hiI] / 1000)
    Column(modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.4f)) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            RangeValue(stringResource(R.string.slider_min), freqsKhz[loI], highlighted = active == THUMB_LO, alignEnd = false)
            RangeValue(stringResource(R.string.slider_max), freqsKhz[hiI], highlighted = active == THUMB_HI, alignEnd = true)
        }
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(44.dp)
                .semantics { contentDescription = rangeDesc }
                .pointerInput(enabled, last) {
                    if (!enabled || last < 1) return@pointerInput
                    val inset = SLIDER_INSET.toPx()
                    detectTapGestures { pos ->
                        val i = (((pos.x - inset) / (size.width - 2 * inset)).coerceIn(0f, 1f) * last).roundToInt()
                        when {
                            i < lo -> lo = i
                            i > hi -> hi = i
                            i - lo <= hi - i -> lo = i
                            else -> hi = i
                        }
                        view.hapticTick()
                        finish()
                    }
                }
                .pointerInput(enabled, last) {
                    if (!enabled || last < 1) return@pointerInput
                    val inset = SLIDER_INSET.toPx()
                    fun span() = size.width - 2 * inset
                    fun idxAt(x: Float) = (((x - inset) / span()).coerceIn(0f, 1f) * last).roundToInt()
                    fun xOf(i: Int) = inset + span() * i / last
                    detectHorizontalDragGestures(
                        onDragStart = { pos ->
                            active = when {
                                lo == hi -> THUMB_EITHER
                                abs(pos.x - xOf(lo)) <= abs(pos.x - xOf(hi)) -> THUMB_LO
                                else -> THUMB_HI
                            }
                        },
                        onDragEnd = { finish() },
                        onDragCancel = {
                            // Drag cancelled by system: snap back without writing to hardware.
                            active = THUMB_NONE
                            lo = committed.first
                            hi = committed.second
                        },
                        onHorizontalDrag = { change, dx ->
                            change.consume()
                            if (active == THUMB_EITHER) active = if (dx >= 0f) THUMB_HI else THUMB_LO
                            val i = idxAt(change.position.x)
                            if (active == THUMB_LO) {
                                val n = i.coerceAtMost(hi)
                                if (n != lo) {
                                    lo = n
                                    view.hapticTick()
                                }
                            } else {
                                val n = i.coerceAtLeast(lo)
                                if (n != hi) {
                                    hi = n
                                    view.hapticTick()
                                }
                            }
                        }
                    )
                }
        ) {
            if (last < 1 || size.width <= 0f) return@Canvas
            val inset = SLIDER_INSET.toPx()
            val span = size.width - 2 * inset
            val cy = size.height / 2f
            val trackH = 6.dp.toPx()
            fun xOf(i: Int) = inset + span * i / last
            val xLo = xOf(loI)
            val xHi = xOf(hiI)

            // Frosted track.
            drawRoundRect(
                color = pal.track,
                topLeft = Offset(inset - trackH / 2, cy - trackH / 2),
                size = Size(span + trackH, trackH),
                cornerRadius = CornerRadius(trackH / 2)
            )
            // Selected range: diffuse glow underneath with gradient stroke on top.
            val glowH = trackH * 3.2f
            val activeBrush = if (xHi - xLo >= 1f) {
                Brush.horizontalGradient(listOf(pal.accent, pal.accent2), startX = xLo, endX = xHi)
            } else {
                SolidColor(pal.accent2)
            }
            drawRoundRect(
                brush = activeBrush,
                alpha = 0.28f,
                topLeft = Offset(xLo - trackH, cy - glowH / 2),
                size = Size(xHi - xLo + 2 * trackH, glowH),
                cornerRadius = CornerRadius(glowH / 2)
            )
            drawRoundRect(
                brush = activeBrush,
                topLeft = Offset(xLo - trackH / 2, cy - trackH / 2),
                size = Size(xHi - xLo + trackH, trackH),
                cornerRadius = CornerRadius(trackH / 2)
            )
            // Tick dot per table frequency (omitted if too dense).
            if (last <= 40) {
                val r = 1.3.dp.toPx()
                for (i in 0..last) {
                    drawCircle(
                        color = if (i in loI..hiI) Color.White.copy(alpha = 0.6f) else pal.inkDim.copy(alpha = 0.7f),
                        radius = r,
                        center = Offset(xOf(i), cy)
                    )
                }
            }
            // Live clock indicator.
            if (curKhz > 0) {
                val xc = inset + span * fractionalIndex(freqsKhz, curKhz) / last
                drawCircle(pal.inkPrimary.copy(alpha = 0.22f), radius = 6.dp.toPx(), center = Offset(xc, cy))
                drawCircle(Color.White, radius = 2.6.dp.toPx(), center = Offset(xc, cy))
            }
            // Glass thumbs.
            fun thumb(x: Float, isActive: Boolean) {
                val r = (if (isActive) 12.5f else 11f).dp.toPx()
                val c = Offset(x, cy)
                if (isActive) drawCircle(pal.accent2.copy(alpha = 0.16f), radius = r * 1.9f, center = c)
                drawCircle(Color.Black.copy(alpha = 0.30f), radius = r + 1.dp.toPx(), center = c + Offset(0f, 1.5.dp.toPx()))
                drawCircle(
                    brush = Brush.verticalGradient(listOf(Color(0xFFF4FAFF), Color(0xFFB4E0FF)), startY = cy - r, endY = cy + r),
                    radius = r,
                    center = c
                )
                drawCircle(Color.White.copy(alpha = 0.9f), radius = r, center = c, style = Stroke(1.dp.toPx()))
                drawCircle(pal.accent, radius = r * 0.32f, center = c)
            }
            thumb(xLo, active == THUMB_LO)
            thumb(xHi, active == THUMB_HI || active == THUMB_EITHER)
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("${freqsKhz.first() / 1000}", fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = pal.inkDim)
            Text("${freqsKhz.last() / 1000} MHz", fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = pal.inkDim)
        }
    }
}

@Composable
private fun RangeValue(label: String, khz: Int, highlighted: Boolean, alignEnd: Boolean) {
    val pal = LocalExyPalette.current
    Column(horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start) {
        Text(label, fontSize = 11.sp, color = pal.inkMuted)
        Text(
            "${khz / 1000} MHz",
            fontFamily = FontFamily.Monospace,
            fontWeight = FontWeight.Bold,
            fontSize = 15.sp,
            color = if (highlighted) pal.accent2 else pal.inkPrimary
        )
    }
}
