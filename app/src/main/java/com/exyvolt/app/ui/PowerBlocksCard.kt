package com.exyvolt.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.material3.Text
import com.exyvolt.app.R
import com.exyvolt.app.core.BlockPower
import com.exyvolt.app.core.DnaMath
import com.exyvolt.app.core.PowerBreakdown
import com.exyvolt.app.core.PowerMath
import com.exyvolt.app.core.PowerSource
import com.exyvolt.app.ui.theme.LocalExyPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun watts(mw: Double): String = "%.2f".format(mw / 1000.0)

/** Placeholder message while waiting for root and two consecutive telemetry ticks. */
@Composable
private fun powerWaitText(state: KernelUiState): String = stringResource(
    if (!state.rootGranted) R.string.no_root_period else R.string.power_wait_measuring
)

@Composable
private fun PowerCell(text: String, width: Dp, color: Color, bold: Boolean = false) {
    Text(
        text,
        modifier = Modifier.width(width),
        textAlign = TextAlign.End,
        fontFamily = FontFamily.Monospace,
        fontSize = 11.sp,
        fontWeight = if (bold) FontWeight.Bold else FontWeight.Normal,
        color = color,
        maxLines = 1
    )
}

@Composable
private fun BlockRow(b: BlockPower, socMw: Double, detailed: Boolean) {
    val pal = LocalExyPalette.current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                Text(
                    b.label,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    color = pal.inkPrimary,
                    maxLines = 1
                )
                Text(
                    "${b.activePct}%",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = if (b.activePct >= 15) pal.accent2 else pal.inkDim,
                    maxLines = 1
                )
            }
            Text("≈ ${watts(b.totalMw)} W", fontSize = 14.sp, fontWeight = FontWeight.Bold,
                fontFamily = FontFamily.Monospace, color = pal.inkPrimary)
        }
        if (detailed) {
            val clock = if (b.mhz > 0) "${b.mhz} MHz" else "—"
            Text("%s · %.1f mV · ≈ %.2f A".format(clock, b.mv, b.currentA),
                fontSize = 12.sp, color = pal.inkMuted)
        }
        Spacer(Modifier.height(5.dp))
        PixelProgressBar(
            progress = if (socMw > 0.0) (b.totalMw / socMw).toFloat().coerceIn(0f, 1f) else 0f,
            color = if (b.domain == "G3D") pal.signal else pal.accent,
            modifier = Modifier.fillMaxWidth().height(3.dp)
        )
    }
}

/**
 * Diagnostics > Energy: per-block voltage, power, and current compared against battery draw.
 * CPU uses the dynamic part of Samsung's Exynos Profiler model (calibrated to battery cost per
 * cluster). Under load, CPU and GPU reconcile against battery minus base ([com.exyvolt.app.core.SocAttribution]).
 */
@Composable
internal fun PowerBlocksCard(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val livePower by vm.livePower.collectAsStateWithLifecycle()
    val pb: PowerBreakdown? = livePower.breakdown
    val cal = state.powerCal
    val calRun = state.powerCalState
    val charging = state.telemetry?.batteryStatus?.trim() in setOf("Charging", "Full")
    var detailed by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(true) }
    var showInfo by remember { mutableStateOf(false) }
    Panel(modifier = Modifier.fillMaxWidth(), highlighted = calRun.running) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.power_card_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent2)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            pb?.let { Text("≈ ${watts(it.socMw)} W", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = pal.inkPrimary) }
        }
        InfoBubbleSection(
            tag = stringResource(R.string.power_info_tag),
            explanation = stringResource(R.string.power_info_body),
            expanded = showInfo,
            onClose = { showInfo = false }
        )
        Spacer(Modifier.height(6.dp))
        if (pb == null) {
            Text(powerWaitText(state), fontSize = 11.5.sp, color = pal.inkDim)
        } else {
            Text(stringResource(R.string.power_col_block), fontSize = 12.sp, color = pal.inkMuted)
            pb.blocks.forEach { BlockRow(it, pb.socMw, detailed) }
            Spacer(Modifier.height(6.dp))
            SpecRow(stringResource(R.string.power_total_estimate), "${watts(pb.socMw)} W")
            val battery = pb.batteryMw
            val rest = pb.restMw
            if (battery != null && rest != null) {
                SpecRow(stringResource(R.string.power_spec_battery), "${watts(battery)} W")
                SpecRow(stringResource(R.string.power_rest_estimate), if (pb.overBattery) "—" else "${watts(rest)} W")
            } else {
                SpecRow(stringResource(R.string.power_spec_battery), stringResource(R.string.power_charging_no_cmp))
            }
            if (pb.overBattery) {
                Text(stringResource(if (pb.calibrated.isEmpty()) R.string.power_note_over_uncal else R.string.power_note_over),
                    fontSize = 13.sp, color = pal.warn)
            }
            ExpandToggleRow(stringResource(R.string.power_details), detailed) { detailed = !detailed }
            if (detailed) {
                val sourceNote = when (pb.source) {
                    PowerSource.COULOMB -> stringResource(R.string.power_source_coulomb, pb.intervalMs)
                    PowerSource.TRAPEZOIDAL -> stringResource(R.string.power_source_battery, pb.intervalMs)
                    PowerSource.ESTIMATE_CHARGING -> stringResource(R.string.power_source_charging_est)
                }
                val notes = listOfNotNull(
                    sourceNote,
                    stringResource(R.string.power_note_curve).takeIf { pb.fromCurve },
                    pb.cpuScale?.let { stringResource(R.string.power_note_cpu_scale, it) },
                    stringResource(R.string.power_note_gpu_meas).takeIf { pb.gpuMeasured }
                )
                Text(notes.joinToString(" · "), fontSize = 12.sp, color = pal.inkMuted)
            }
        }

        // Battery power calibration controls.
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    stringResource(if (cal != null) R.string.power_cal_done_title else R.string.power_cal_none_title),
                    fontSize = 11.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = pal.inkPrimary
                )
                Text(
                    when {
                        calRun.running -> stringResource(R.string.power_cal_running_sub)
                        cal != null -> SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(cal.stampMs)) +
                            if (cal.source == DnaMath.Source.SAMPLED) stringResource(R.string.power_cal_sampled_tag) else ""
                        charging -> stringResource(R.string.power_cal_unplug)
                        else -> stringResource(R.string.power_cal_idle_sub)
                    },
                    fontSize = 10.5.sp,
                    color = if (charging && !calRun.running && cal == null) pal.warn else pal.inkMuted
                )
            }
            if (calRun.running) {
                PanelButton(stringResource(R.string.action_stop), pal.danger, onClick = vm::stopPowerCalibration)
            } else {
                if (cal != null) PanelButton(stringResource(R.string.action_delete), pal.inkMuted, enabled = state.canMutateHardware, onClick = vm::clearPowerCalibration)
                PanelButton(
                    stringResource(if (cal == null) R.string.power_cal_btn_start else R.string.power_cal_btn_redo),
                    pal.accent2,
                    enabled = state.canMutateHardware && !charging
                ) {
                    view.hapticConfirm()
                    vm.startPowerCalibration()
                }
            }
        }
        if (calRun.running) {
            Spacer(Modifier.height(6.dp))
            Text(calRun.phaseUi.resolve(), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.accent2)
            Spacer(Modifier.height(4.dp))
            PixelProgressBar(progress = calRun.progress, color = pal.accent)
        } else if (cal != null) {
            Spacer(Modifier.height(4.dp))
            Text(
                cal.factors.joinToString("   ") { f -> "${PowerMath.SHORT_LABELS[f.domain] ?: f.domain} ×${"%.2f".format(f.factor)}" },
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = pal.inkMuted
            )
        }
    }
}

/** Compact Dashboard card: total SoC power and one bar per block. */
@Composable
internal fun PowerBlocksMiniCard(state: KernelUiState, vm: KernelViewModel, modifier: Modifier, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    val livePower by vm.livePower.collectAsStateWithLifecycle()
    val pb = livePower.breakdown
    Panel(modifier = modifier, onClick = onClick) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.power_card_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent)
            Text(pb?.let { "≈ ${watts(it.socMw)} W" } ?: "—", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = pal.inkPrimary)
        }
        Spacer(Modifier.height(6.dp))
        if (pb == null) {
            Text(powerWaitText(state), fontSize = 11.sp, color = pal.inkDim)
            return@Panel
        }
        pb.blocks.forEach { b ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(b.label, modifier = Modifier.width(44.dp), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.inkMuted)
                PixelProgressBar(
                    progress = if (pb.socMw > 0.0) (b.totalMw / pb.socMw).toFloat().coerceIn(0f, 1f) else 0f,
                    color = if (b.domain == "G3D") pal.signal else pal.accent,
                    modifier = Modifier.weight(1f).height(4.dp)
                )
                PowerCell("${watts(b.totalMw)} W", 64.dp, pal.inkPrimary)
            }
        }
        val rest = pb.restMw
        if (rest != null && pb.batteryMw != null) {
            Spacer(Modifier.height(2.dp))
            val tag = when (pb.source) {
                PowerSource.COULOMB -> stringResource(R.string.power_mini_coulomb, watts(rest))
                PowerSource.TRAPEZOIDAL -> stringResource(R.string.power_mini_rest, watts(rest))
                PowerSource.ESTIMATE_CHARGING -> stringResource(R.string.power_source_charging_est)
            }
            Text(stringResource(R.string.power_mini_footer, watts(pb.batteryMw), tag), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
        } else {
            Spacer(Modifier.height(2.dp))
            Text(stringResource(R.string.power_source_charging_est), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
        }
    }
}
