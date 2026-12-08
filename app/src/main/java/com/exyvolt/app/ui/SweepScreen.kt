package com.exyvolt.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.core.AutoSweepEngine
import com.exyvolt.app.core.AutoSweepProgress
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.FvPoint
import com.exyvolt.app.core.HardwareSpec
import com.exyvolt.app.core.SweepCrash
import com.exyvolt.app.ui.theme.LocalExyPalette
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Sweep tab: measure the curve (Auto-Sweep + Silicon DNA) or tune it point by point (Advanced). */
@Composable
internal fun InstrumentSweep(state: KernelUiState, vm: KernelViewModel) {
    Column(modifier = Modifier.fillMaxSize()) {
        FrostedSegmentedRow(
            items = SweepSubTab.entries.map { it.label },
            selectedIndex = state.sweepSubTab.ordinal,
            onSelect = { vm.selectSweepSubTab(SweepSubTab.entries[it]) }
        )
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.weight(1f)) {
            AnimatedContent(
                targetState = state.sweepSubTab,
                transitionSpec = {
                    fadeIn(tween(100, easing = FastOutSlowInEasing)) togetherWith
                        fadeOut(tween(70, easing = FastOutSlowInEasing))
                },
                label = "sweepSubAnim"
            ) { sub ->
                when (sub) {
                    SweepSubTab.AUTO -> AutoSweepFrostedPane(state.sweep, state.canMutateHardware, state.sweepInterruption, state.sweepCaps, vm) {
                        SiliconDnaCard(
                            dna = state.dna,
                            hw = state.canMutateHardware,
                            usable = curveUsable(state),
                            charging = state.telemetry?.batteryStatus?.trim() in setOf("Charging", "Full"),
                            railsAvailable = state.railsAvailable,
                            busy = state.busy,
                            vm = vm
                        )
                    }
                    SweepSubTab.ADVANCED -> AdvancedVoltagePane(
                        manualDomain = state.manualDomain,
                        fvmapPoints = state.fvmapPoints,
                        manualDeltas = state.manualDeltas,
                        fvmapStatus = state.fvmapStatus,
                        busy = state.busy,
                        hw = state.canMutateHardware,
                        vm = vm
                    )
                }
            }
        }
    }
}

/**
 * Auto-Sweep and, at the bottom of the scroll view, [dnaCard] (Silicon DNA). Receives only the fields it
 * uses so it does not recompose on every telemetry tick. [interruption] is the report from the last
 * unfinished Sweep; [caps] are per-clock step caps (kHz -> step) left behind by reboots.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutoSweepFrostedPane(
    sw: AutoSweepProgress,
    hw: Boolean,
    interruption: SweepCrash.Interruption?,
    caps: Map<Int, Int>,
    vm: KernelViewModel,
    dnaCard: @Composable () -> Unit
) {
    val pal = LocalExyPalette.current
    val ctx = LocalContext.current
    val profile = ChipProfiles.current
    val sweepOnChip = profile.autoSweep
    var includeValidation by remember { mutableStateOf(true) }
    var showInfo by remember { mutableStateOf(false) }
    var showLogModal by remember { mutableStateOf(false) }
    val logText = sw.fullAnalysisLog.ifBlank { sw.logLines.joinToString("\n") }
    val copyLog: () -> Unit = {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ExyVolt Auto-Sweep", logText))
    }

    // Scrollable: with results and log output, content exceeds screen height.
    Column(
        modifier = Modifier
            .fillMaxSize()
            .dryIceFadeEdges()
            .verticalScroll(rememberScrollState())
            .padding(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        interruption?.let { intr ->
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("AUTO-SWEEP INTERROMPIDO", style = CardTitleStyle, color = pal.warn)
                    intr.atMs?.let { ms ->
                        val stamp = remember(ms) { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(ms)) }
                        Text(stamp, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(intr.summary, fontSize = 12.sp, color = pal.inkPrimary)
                intr.reason?.let { Text("Motivo: $it", fontSize = 11.5.sp, color = pal.inkMuted) }
                intr.capNote?.let { Text(it, fontSize = 11.5.sp, color = pal.inkMuted) }
                Text("O relatório completo também vai no log de suporte.", fontSize = 10.5.sp, color = pal.inkDim)
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    GlassMiniButton("Copiar relatório", pal.accent2) {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("ExyVolt Auto-Sweep interrompido", intr.report))
                    }
                    GlassMiniButton("Dispensar", pal.inkMuted, onClick = vm::dismissSweepInterruption)
                }
            }
        }

        FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = sw.running) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("AUTO-SWEEP", style = CardTitleStyle, color = pal.accent2)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            InfoBubbleSection(
                tag = "MOTOR GLES 3.1",
                explanation = if (profile.autoSweepPointwise) {
                    "Desce 6,25 mV por vez em cada ponto da GPU até o limiar do CLDVFS (ou o primeiro erro) e confere cada ponto com uma carga 3D. "
                } else {
                    "Desce 6,25 mV por vez em cada clock da GPU até a vazão cair ou surgir o primeiro erro, guarda 2 passos de margem e confere cada clock com uma carga 3D. "
                } +
                    "O que for reprovado volta à fábrica. Leva alguns minutos: não use o aparelho durante o teste.",
                expanded = showInfo,
                onClose = { showInfo = false }
            )
            if (!sweepOnChip) {
                Spacer(Modifier.height(4.dp))
                Text(AutoSweepEngine.unavailableReason(profile), fontSize = 11.5.sp, color = pal.warn)
            }
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeValidation, enabled = !sw.running, onCheckedChange = { includeValidation = it })
                Text("Validação 3D completa (Fase 2)", fontSize = 12.sp, color = pal.inkPrimary)
            }
            if (caps.isNotEmpty() && !sw.running) {
                // A reboot mid-step caps that clock at the previous step on subsequent Sweeps.
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "Limites de reinício: " + caps.toSortedMap().entries.joinToString(" · ") { (khz, cap) ->
                            if (cap <= 0) "${khz / 1000} MHz na fábrica" else "${khz / 1000} MHz até -$cap"
                        },
                        fontSize = 11.sp,
                        color = pal.warn,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    GlassMiniButton("Esquecer", pal.inkMuted, onClick = vm::forgetSweepCaps)
                }
            }
            if (sw.running || sw.progressFraction > 0f) {
                Text(
                    listOf(sw.phase, sw.currentPointLabel).filter { it.isNotBlank() }.joinToString(" · "),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = pal.accent2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                PixelProgressBar(progress = sw.progressFraction, color = pal.accent)
            }
            Spacer(Modifier.height(8.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                if (!sw.running) {
                    GlassMiniButton("Iniciar", pal.accent2, enabled = hw && sweepOnChip) { vm.startAutoSweep(includeValidation) }
                } else {
                    GlassMiniButton("Parar", pal.danger, onClick = vm::stopAutoSweep)
                }
                if (!sw.running && sw.recommendedCurvaText != null) {
                    GlassMiniButton("Aplicar UV", pal.accent, enabled = hw, onClick = vm::saveSweepCurveAndApply)
                }
                if (sw.logLines.isNotEmpty()) {
                    GlassMiniButton("Copiar log", pal.inkPrimary, onClick = copyLog)
                    GlassMiniButton("Ver log", pal.inkMuted) { showLogModal = true }
                }
            }
        }

        if (sw.results.isNotEmpty()) {
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("RESULTADO · ${sw.results.size} CLOCKS", style = CardTitleStyle, color = pal.inkMuted)
                    Text("mV (passos)", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                }
                Spacer(Modifier.height(6.dp))
                sw.results.chunked(2).forEach { rowItems ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        rowItems.forEach { r ->
                            val failed = r.status.startsWith("falhou")
                            Row(
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(pal.track).padding(horizontal = 8.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${r.mhz}", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 11.sp, color = pal.inkPrimary)
                                Text(
                                    "${"%.1f".format(r.bestSafeMv)} (${r.dropSteps})",
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.5.sp,
                                    color = when {
                                        failed -> pal.warn
                                        r.validatedRender -> pal.accent2
                                        else -> pal.accent
                                    }
                                )
                            }
                        }
                        if (rowItems.size == 1) Spacer(Modifier.weight(1f))
                    }
                }
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    LegendDot("validado 3D", pal.accent2)
                    LegendDot("só Fase 1", pal.accent)
                    if (sw.results.any { it.status.startsWith("falhou") }) LegendDot("voltou à fábrica", pal.warn)
                }
            }
        } else {
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Text(
                    "Iniciar mede os clocks da GPU; no fim, \"Aplicar UV\" testa a curva por 15 s e só salva se você confirmar.",
                    fontSize = 12.sp,
                    color = pal.inkMuted
                )
            }
        }

        // After measuring the curve: how much power it actually saves via the battery coulomb counter.
        dnaCard()
    }

    DryIceMorphOverlay(
        visible = showLogModal,
        title = "LOG DE ANÁLISE",
        subtitle = "Auto-Sweep CLDVFS + 3D",
        onDismiss = { showLogModal = false },
        actions = {
            GlassMiniButton("Copiar log", pal.accent2) {
                copyLog()
                showLogModal = false
            }
        }
    ) {
        Column(modifier = Modifier.height(340.dp).verticalScroll(rememberScrollState())) {
            Text(
                text = logText,
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                lineHeight = 13.5.sp,
                color = pal.inkPrimary
            )
        }
    }
}

/** Point-by-point fvmap tuning. Receives only the fields it uses so it does not recompose on every telemetry tick. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AdvancedVoltagePane(
    manualDomain: String,
    fvmapPoints: List<FvPoint>,
    manualDeltas: Map<String, List<Int>>,
    fvmapStatus: String,
    busy: Boolean,
    hw: Boolean,
    vm: KernelViewModel
) {
    val pal = LocalExyPalette.current
    val domains = remember { listOf("G3D" to "GPU") + ChipProfiles.current.clusters.map { it.domainName to it.shortLabel } }
    val dom = manualDomain
    val isCpu = dom != "G3D"
    var unlockCpuCap by remember { mutableStateOf(false) }
    var showAdvInfo by remember { mutableStateOf(false) }
    val maxDropCap = when {
        !isCpu -> HardwareSpec.MAX_GPU_DROP_STEPS
        unlockCpuCap -> HardwareSpec.CPU_UV_UNLOCKED_CAP
        else -> HardwareSpec.CPU_UV_HARD_CAP
    }

    val pts = fvmapPoints.filter { it.domain == dom }.sortedBy { it.index }
    val deltas = manualDeltas[dom] ?: pts.map { it.deltaSteps }
    val modifiedCount = deltas.count { it < 0 }
    // Draft != live kernel state (in any domain) means there are unapplied changes.
    val pendingDomains = remember(fvmapPoints, manualDeltas) {
        fvmapPoints.groupBy { it.domain }.filter { (d, list) ->
            val live = list.sortedBy { it.index }.map { it.deltaSteps }
            (manualDeltas[d] ?: live) != live
        }.keys
    }
    val anyNegative = manualDeltas.values.any { list -> list.any { it < 0 } }

    LazyColumn(
        modifier = Modifier.fillMaxSize().dryIceFadeEdges(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            FrostedSegmentedRow(
                items = domains.map { it.second },
                selectedIndex = domains.indexOfFirst { it.first == dom }.coerceAtLeast(0),
                onSelect = { vm.selectManualDomain(domains[it].first) }
            )
        }
        item {
            FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = modifiedCount > 0) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "MANUAL · $dom ($modifiedCount/${pts.size})",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            letterSpacing = 1.2.sp,
                            color = if (isCpu) pal.warn else pal.accent2
                        )
                        InfoChip(expanded = showAdvInfo, warning = isCpu) { showAdvInfo = !showAdvInfo }
                    }
                    GlassMiniButton("Ler fvmap", pal.inkPrimary, enabled = hw) { vm.loadFvmap() }
                }
                if (fvmapStatus.isNotBlank()) {
                    Text("fvmap: ${fvmapStatus}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (pendingDomains.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(modifier = Modifier.size(6.dp).background(pal.warn))
                        Text(
                            if (anyNegative) "Pendente em ${pendingDomains.joinToString(", ")}: toque em Aplicar (15s)"
                            else "Rascunho zerado em ${pendingDomains.joinToString(", ")}: toque em Fábrica",
                            fontSize = 11.5.sp,
                            color = pal.warn
                        )
                    }
                }
                InfoBubbleSection(
                    tag = if (isCpu) "CUIDADO CPU" else "FVMAP GPU",
                    explanation = if (isCpu) {
                        "Ajuste direto na fvmap da CPU (6,25 mV/passo). Travado em -${HardwareSpec.CPU_UV_HARD_CAP} passos por segurança; nunca reaplicado no boot."
                    } else {
                        "Ajuste ponto a ponto na fvmap da GPU (6,25 mV/passo, piso 450 mV). Arma te_gguard automaticamente ao aplicar. " +
                            "\"Salvar curva.txt\" torna o ajuste a sua curva de undervolt (Painel e boot)."
                    },
                    expanded = showAdvInfo,
                    onClose = { showAdvInfo = false }
                )
                if (isCpu) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = unlockCpuCap, onCheckedChange = { unlockCpuCap = it })
                        Text(
                            "Liberar CPU até -${HardwareSpec.CPU_UV_UNLOCKED_CAP} passos (-${"%.1f".format(HardwareSpec.CPU_UV_UNLOCKED_CAP * HardwareSpec.STEP_UV / 1000.0)} mV)",
                            fontSize = 11.5.sp,
                            color = pal.warn
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassMiniButton("-1 todos", pal.accent, enabled = pts.isNotEmpty()) { vm.shiftManualDomainAll(dom, -1, maxDropCap) }
                    GlassMiniButton("+1 todos", pal.inkPrimary, enabled = pts.isNotEmpty()) { vm.shiftManualDomainAll(dom, +1, maxDropCap) }
                    GlassMiniButton("Zerar $dom", pal.inkMuted, enabled = pts.isNotEmpty()) { vm.resetManualDomain(dom) }
                }
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    GlassMiniButton("Aplicar (15s)", pal.accent2, enabled = hw && anyNegative, onClick = vm::applyManualCurves)
                    if (!isCpu) {
                        GlassMiniButton("Salvar curva.txt", pal.accent, enabled = hw && pts.size == HardwareSpec.GPU_LEVELS, onClick = vm::saveManualG3dToCurvaTxt)
                    }
                    GlassMiniButton("Fábrica", pal.danger, enabled = hw, onClick = vm::revertManualAll)
                }
            }
        }
        if (pts.isEmpty()) {
            item {
                FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (busy) "Lendo a fvmap..." else "fvmap não carregada",
                            fontSize = 12.sp,
                            color = pal.inkMuted,
                            modifier = Modifier.weight(1f)
                        )
                        GlassMiniButton("Ler ao vivo", pal.accent, enabled = hw) { vm.loadFvmap() }
                    }
                }
            }
        } else {
            items(pts) { p ->
                val d = deltas.getOrElse(p.index) { 0 }
                val liveD = p.deltaSteps
                val targetUv = (p.origUv + d * HardwareSpec.STEP_UV).coerceAtLeast(HardwareSpec.FLOOR_UV)
                val floorDrop = ((p.origUv - HardwareSpec.FLOOR_UV) / HardwareSpec.STEP_UV).coerceAtLeast(0)
                val effMaxDrop = minOf(maxDropCap, floorDrop, HardwareSpec.MAX_GPU_DROP_STEPS)
                FrostedSurface(modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp, highlighted = d < 0) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${p.rateKhz / 1000} MHz", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = pal.inkPrimary)
                            Text(
                                if (d == 0) "${"%.2f".format(p.origUv / 1000.0)} mV"
                                else "${"%.2f".format(p.origUv / 1000.0)} → ${"%.2f".format(targetUv / 1000.0)} mV ($d)" +
                                    if (d != liveD) " · kernel $liveD" else "",
                                fontFamily = FontFamily.Monospace,
                                fontSize = 10.5.sp,
                                color = when {
                                    d != liveD -> pal.warn
                                    d < 0 -> pal.accent2
                                    else -> pal.inkMuted
                                }
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            StepButton("−", pal.accent, enabled = d > -effMaxDrop) { vm.adjustManualPoint(dom, p.index, -1, maxDropCap) }
                            StepButton("+", pal.inkPrimary, enabled = d < 0) { vm.adjustManualPoint(dom, p.index, +1, maxDropCap) }
                        }
                    }
                }
            }
        }
    }
}
