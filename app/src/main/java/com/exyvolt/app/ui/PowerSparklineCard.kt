package com.exyvolt.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exyvolt.app.R
import com.exyvolt.app.core.PowerHistory
import com.exyvolt.app.core.PowerHistoryPoint
import com.exyvolt.app.ui.theme.LocalExyPalette

/**
 * Diagnostics > Energy: live 60-second rolling sparkline card subscribing directly to [KernelViewModel.livePower]
 * so 1.0 s telemetry ticks only redraw this chart without recomposing unrelated UI screens.
 */
@Composable
internal fun PowerSparklineCard(vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val live by vm.livePower.collectAsStateWithLifecycle()
    val points = live.history
    val summary = remember(points) { PowerHistory.summarize(points) }

    Panel(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.spark_title), style = CardTitleStyle, color = pal.accent2)
                Text(
                    stringResource(R.string.spark_sub, points.size),
                    fontSize = 10.5.sp,
                    color = pal.inkMuted
                )
            }
            if (points.size >= 3) {
                PanelButton(
                    stringResource(R.string.spark_export_csv),
                    pal.accent,
                    onClick = vm::shareLivePowerCsv
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        if (points.size < 2) {
            Text(stringResource(R.string.spark_waiting), fontSize = 11.5.sp, color = pal.inkDim)
        } else {
            val batColor = pal.inkPrimary
            val gpuColor = pal.signal
            val cpuColor = pal.accent
            val tempColor = pal.warn

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                SparkLegendDot(stringResource(R.string.spark_legend_bat), batColor)
                SparkLegendDot("GPU W", gpuColor)
                SparkLegendDot("CPU W", cpuColor)
                SparkLegendDot("GPU °C", tempColor)
            }
            Spacer(Modifier.height(6.dp))
            SparklineCanvas(
                points = points,
                batColor = batColor,
                gpuColor = gpuColor,
                cpuColor = cpuColor,
                tempColor = tempColor,
                gridColor = pal.rimSoft
            )
            summary?.let { s ->
                Spacer(Modifier.height(6.dp))
                val batTxt = s.avgBatW?.let { "${"%.2f".format(it)} / ${"%.2f".format(s.peakBatW ?: it)} W" } ?: "—"
                val tempTxt = s.avgTempC?.let { "${"%.1f".format(it)} / ${"%.1f".format(s.peakTempC ?: it)} °C" } ?: "—"
                SpecRow(stringResource(R.string.spark_stat_bat), batTxt)
                SpecRow(stringResource(R.string.spark_stat_gpu), "${"%.2f".format(s.avgGpuW)} / ${"%.2f".format(s.peakGpuW)} W")
                SpecRow(stringResource(R.string.spark_stat_cpu), "${"%.2f".format(s.avgCpuW)} / ${"%.2f".format(s.peakCpuW)} W")
                SpecRow(stringResource(R.string.spark_stat_temp), tempTxt)
            }
        }
    }
}

@Composable
private fun SparkLegendDot(label: String, color: Color) {
    val pal = LocalExyPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Box(modifier = Modifier.size(6.dp).clip(CircleShape).background(color))
        Text(label, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = pal.inkMuted)
    }
}

@Composable
private fun SparklineCanvas(
    points: List<PowerHistoryPoint>,
    batColor: Color,
    gpuColor: Color,
    cpuColor: Color,
    tempColor: Color,
    gridColor: Color
) {
    val pal = LocalExyPalette.current
    val maxW = remember(points) {
        val peak = points.maxOf { maxOf(it.batteryW ?: 0.0, it.gpuW, it.cpuW) }
        maxOf(peak * 1.12, 2.0)
    }
    val tempBounds = remember(points) {
        val ts = points.mapNotNull { it.gpuTempC }
        val lo = (ts.minOrNull() ?: 25.0) - 3.0
        val hi = maxOf((ts.maxOrNull() ?: 60.0) + 3.0, lo + 12.0)
        lo to hi
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(108.dp)
            .clip(androidx.compose.ui.graphics.RectangleShape)
            .background(pal.bgMid)
            .border(1.dp, pal.rimSoft, androidx.compose.ui.graphics.RectangleShape)
            .padding(horizontal = 8.dp, vertical = 7.dp)
    ) {
        Canvas(modifier = Modifier.fillMaxWidth().height(94.dp)) {
            val w = size.width
            val h = size.height
            if (w <= 1f || h <= 1f || points.size < 2) return@Canvas
            // Subtle horizontal reference grid (25%, 50%, 75%)
            for (g in 1..3) {
                val y = h * g / 4f
                drawLine(gridColor.copy(alpha = 0.45f), Offset(0f, y), Offset(w, y), strokeWidth = 1f)
            }
            val n = points.size
            val firstMs = points.first().timestampMs
            val spanMs = (points.last().timestampMs - firstMs).coerceAtLeast(1L)

            fun drawSeries(color: Color, strokeWidth: Float, yOf: (PowerHistoryPoint) -> Float?) {
                val path = Path()
                var started = false
                for (i in 0 until n) {
                    val y = yOf(points[i])
                    if (y == null) {
                        started = false
                        continue
                    }
                    // Break stroke across long pauses (> 10 s) so backgrounded gaps never form fake cliffs.
                    if (started && i > 0 && (points[i].timestampMs - points[i - 1].timestampMs) > 10_000L) {
                        started = false
                    }
                    val x = w * (points[i].timestampMs - firstMs) / spanMs
                    if (!started) {
                        path.moveTo(x, y)
                        started = true
                    } else {
                        path.lineTo(x, y)
                    }
                }
                if (started) {
                    drawPath(
                        path = path,
                        color = color,
                        style = Stroke(width = strokeWidth, cap = StrokeCap.Round, join = StrokeJoin.Round)
                    )
                }
            }

            fun yW(watts: Double): Float = (h * (1.0 - (watts / maxW).coerceIn(0.0, 1.0))).toFloat()
            val (tLo, tHi) = tempBounds
            fun yT(temp: Double): Float = (h * (1.0 - ((temp - tLo) / (tHi - tLo)).coerceIn(0.0, 1.0))).toFloat()

            drawSeries(batColor.copy(alpha = 0.72f), 2.2f) { p -> p.batteryW?.let(::yW) }
            drawSeries(cpuColor, 2.4f) { p -> yW(p.cpuW) }
            drawSeries(gpuColor, 3.0f) { p -> yW(p.gpuW) }
            drawSeries(tempColor.copy(alpha = 0.85f), 2.0f) { p -> p.gpuTempC?.let(::yT) }
        }
        Text(
            text = "${"%.1f".format(maxW)} W",
            fontFamily = FontFamily.Monospace,
            fontSize = 9.sp,
            fontWeight = FontWeight.Medium,
            color = pal.inkDim,
            modifier = Modifier.align(Alignment.TopEnd)
        )
    }
}
