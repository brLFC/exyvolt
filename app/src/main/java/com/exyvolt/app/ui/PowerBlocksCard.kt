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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.material3.Text
import com.exyvolt.app.core.BlockPower
import com.exyvolt.app.core.DnaMath
import com.exyvolt.app.core.PowerBreakdown
import com.exyvolt.app.core.PowerMath
import com.exyvolt.app.ui.theme.LocalExyPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun watts(mw: Double): String = "%.2f".format(mw / 1000.0)

/** Placeholder message while waiting for root and two consecutive telemetry ticks. */
private fun powerWaitText(state: KernelUiState): String = when {
    !state.rootGranted -> "Sem acesso root."
    else -> "Medindo: o modelo precisa de duas leituras seguidas…"
}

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
private fun BlockRow(b: BlockPower, socMw: Double) {
    val pal = LocalExyPalette.current
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            // Reconciled GPU is tagged inline; reconciled CPU appears in the footer note (shared scale across clusters).
            Text(if (b.domain == "G3D" && b.measuredMw != null) "${b.label} · bateria" else b.label, modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 11.5.sp, color = pal.inkPrimary)
            PowerCell(if (b.mhz > 0) "${b.mhz}" else "—", 46.dp, pal.inkMuted)
            PowerCell("%.0f".format(b.mv), 46.dp, pal.inkMuted)
            PowerCell(watts(b.totalMw), 54.dp, pal.inkPrimary, bold = true)
            PowerCell("%.2f".format(b.currentA), 50.dp, pal.accent2)
        }
        Spacer(Modifier.height(3.dp))
        PixelProgressBar(
            progress = if (socMw > 0.0) (b.totalMw / socMw).toFloat().coerceIn(0.02f, 1f) else 0.02f,
            color = if (b.domain == "G3D") pal.accent2 else pal.accent,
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
    val pb: PowerBreakdown? = state.powerBreakdown
    val cal = state.powerCal
    val calRun = state.powerCalState
    val charging = state.telemetry?.batteryStatus?.trim() in setOf("Charging", "Full")
    var showInfo by remember { mutableStateOf(false) }
    FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = calRun.running) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("POTÊNCIA POR BLOCO", style = CardTitleStyle, color = pal.accent2)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            pb?.let { Text("${watts(it.socMw)} W", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = pal.inkPrimary) }
        }
        InfoBubbleSection(
            tag = "MODELO DO KERNEL · BATERIA",
            explanation = "CPU: o modelo que o kernel da Samsung usa para escolher clocks, coeficiente × clock × tensão² no " +
                "tempo ocupado. O kernel também soma uma fuga, mas medida na bateria ela fica perto de zero e sai da conta. " +
                "Calibrar trava cada cluster num clock e alterna ocioso e carga, medindo no contador de carga da bateria: depois, " +
                "W é o custo do cluster na bateria. Mas o fator vale para a carga da calibração: conta vetorial em todos os " +
                "núcleos, com o chip quente, custa mais por ciclo. GPU: no mesmo clock e ligada o mesmo tempo, ela gastou de 1 W " +
                "(cena 3D simples) a 18 W (shader pesado), então nenhum fator serve. Por isso, em carga, CPU + GPU fecha com a " +
                "bateria menos a base: a GPU ocupada fica com o que sobra da CPU, e a CPU em carga com a GPU quase parada ganha " +
                "um fator sobre o modelo (CPU × n). A base é o aparelho com o SoC quase parado (tela, modem, memória), aprendida " +
                "com o app aberto; mudar o brilho em carga desloca a medida. Leve ou carregando, fica a estimativa. A corrente " +
                "é W ÷ tensão do bloco.",
            expanded = showInfo,
            onClose = { showInfo = false }
        )
        Spacer(Modifier.height(6.dp))
        if (pb == null) {
            Text(powerWaitText(state), fontSize = 11.5.sp, color = pal.inkDim)
        } else {
            Row(modifier = Modifier.fillMaxWidth()) {
                Text("bloco", modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, color = pal.inkDim)
                PowerCell("MHz", 46.dp, pal.inkDim)
                PowerCell("mV", 46.dp, pal.inkDim)
                PowerCell("W", 54.dp, pal.inkDim)
                PowerCell("A", 50.dp, pal.inkDim)
            }
            pb.blocks.forEach { BlockRow(it, pb.socMw) }
            Spacer(Modifier.height(6.dp))
            SpecRow("CPU + GPU", "${watts(pb.socMw)} W")
            val battery = pb.batteryMw
            val rest = pb.restMw
            if (battery != null && rest != null) {
                // When model exceeds battery draw, remainder would be negative: show a dash instead of 0.00.
                val restLabel = if (pb.batteryMatched) "Bateria · base do aparelho" else "Bateria · resto do aparelho"
                SpecRow(restLabel, "${watts(battery)} · ${if (pb.overBattery) "—" else watts(rest)} W")
            } else {
                SpecRow("Bateria", "carregando: sem comparação")
            }
            val notes = listOfNotNull(
                "tensão do te_curve (UV ativo)".takeIf { pb.fromCurve },
                pb.cpuScale?.let { "CPU × ${"%.2f".format(it)} pela bateria" },
                "GPU = bateria − base − CPU".takeIf { pb.gpuMeasured },
                when {
                    !pb.overBattery -> null
                    pb.calibrated.isEmpty() -> "CPU + GPU acima da bateria: sem calibrar, o modelo passa do real"
                    else -> "CPU + GPU acima da bateria nesta leitura"
                }
            )
            if (notes.isNotEmpty()) {
                Text(notes.joinToString(" · "), fontSize = 10.5.sp, color = pal.inkMuted)
            }
        }

        // Battery power calibration controls.
        Spacer(Modifier.height(8.dp))
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(modifier = Modifier.weight(1f)) {
                Text(if (cal != null) "CPU calibrada pela bateria" else "CPU sem calibração", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, color = pal.inkPrimary)
                Text(
                    when {
                        calRun.running -> "aparelho parado, tela ligada"
                        cal != null -> SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(cal.stampMs)) +
                            if (cal.source == DnaMath.Source.SAMPLED) " · corrente" else ""
                        charging -> "desconecte o carregador para calibrar"
                        else -> "estimativa do kernel · calibrar leva ~6 min"
                    },
                    fontSize = 10.5.sp,
                    color = if (charging && !calRun.running && cal == null) pal.warn else pal.inkMuted
                )
            }
            if (calRun.running) {
                GlassMiniButton("Parar", pal.danger, onClick = vm::stopPowerCalibration)
            } else {
                if (cal != null) GlassMiniButton("Apagar", pal.inkMuted, enabled = state.canMutateHardware, onClick = vm::clearPowerCalibration)
                GlassMiniButton(if (cal == null) "Calibrar" else "Refazer", pal.accent2, enabled = state.canMutateHardware && !charging) {
                    view.hapticConfirm()
                    vm.startPowerCalibration()
                }
            }
        }
        if (calRun.running) {
            Spacer(Modifier.height(6.dp))
            Text(calRun.phase, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.accent2)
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
internal fun PowerBlocksMiniCard(state: KernelUiState, modifier: Modifier, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    val pb = state.powerBreakdown
    FrostedSurface(modifier = modifier, cornerRadius = 18.dp, onClick = onClick) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("POTÊNCIA POR BLOCO", style = CardTitleStyle, color = pal.accent)
            Text(pb?.let { "${watts(it.socMw)} W" } ?: "—", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = pal.inkPrimary)
        }
        Spacer(Modifier.height(6.dp))
        if (pb == null) {
            Text(powerWaitText(state), fontSize = 11.sp, color = pal.inkDim)
            return@FrostedSurface
        }
        pb.blocks.forEach { b ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(b.label, modifier = Modifier.width(44.dp), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.inkMuted)
                PixelProgressBar(
                    progress = if (pb.socMw > 0.0) (b.totalMw / pb.socMw).toFloat().coerceIn(0.02f, 1f) else 0.02f,
                    color = if (b.domain == "G3D") pal.accent2 else pal.accent,
                    modifier = Modifier.weight(1f).height(4.dp)
                )
                PowerCell("${watts(b.totalMw)} W", 64.dp, pal.inkPrimary)
            }
        }
        pb.restMw?.let { rest ->
            Spacer(Modifier.height(2.dp))
            val tail = when {
                pb.overBattery -> "modelo acima"
                pb.gpuMeasured && pb.cpuScale != null -> "CPU e GPU medidas · base ${watts(rest)} W"
                pb.gpuMeasured -> "GPU medida · base ${watts(rest)} W"
                pb.cpuScale != null -> "CPU medida · base ${watts(rest)} W"
                else -> "resto ${watts(rest)} W"
            }
            Text("bateria ${watts(pb.batteryMw ?: 0.0)} W · $tail", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
        }
    }
}
