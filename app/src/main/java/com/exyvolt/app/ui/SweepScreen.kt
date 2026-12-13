package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.AutoSweepProgress
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.DnaMath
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
        SegmentSelector(
            items = SweepSubTab.entries.map { stringResource(it.labelRes) },
            selectedIndex = state.sweepSubTab.ordinal,
            onSelect = { vm.selectSweepSubTab(SweepSubTab.entries[it]) }
        )
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.weight(1f)) {
            val panes = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            AnimatedContent(
                targetState = state.sweepSubTab,
                transitionSpec = {
                    fadeIn(tween(100, easing = FastOutSlowInEasing)) togetherWith
                        fadeOut(tween(70, easing = FastOutSlowInEasing))
                },
                label = "sweepSubAnim"
            ) { sub ->
                panes.SaveableStateProvider(sub.name) {
                    val hasSavedCurve = curveUsable(state)
                    when (sub) {
                        SweepSubTab.AUTO -> AutoSweepPane(
                            sw = state.sweep,
                            hw = state.canMutateHardware,
                            hasSavedCurve = hasSavedCurve,
                            interruption = state.sweepInterruption,
                            caps = state.sweepCaps,
                            vm = vm
                        ) {
                            val g3dStock = remember(state.fvmapPoints, state.factoryG3d) {
                                state.fvmapPoints.filter { it.domain == "G3D" }.ifEmpty { state.factoryG3d }
                            }
                            val availGpuKhz = remember(state.clockDomains) {
                                state.clockDomains.firstOrNull { it.key == "G3D" }
                                    ?.availableFreqsKhz?.takeIf { it.isNotEmpty() }?.toSet()
                                    ?: ChipProfiles.current.gpuFreqsKhz.toSet()
                            }
                            val dnaClockOptions = remember(g3dStock, state.curvaPoints, availGpuKhz) {
                                DnaMath.clockOptionsFromCurve(g3dStock, state.curvaPoints, availGpuKhz)
                            }
                            SiliconDnaCard(
                                dna = state.dna,
                                effMap = state.effMap,
                                hw = state.canMutateHardware,
                                usable = hasSavedCurve,
                                charging = state.telemetry?.batteryStatus?.trim() in setOf("Charging", "Full"),
                                siopOn = state.telemetry?.siopDisabled != true,
                                railsAvailable = state.railsAvailable,
                                busy = state.busy,
                                clockOptions = dnaClockOptions,
                                selectedKhz = state.selectedDnaKhz,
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
}

/**
 * Auto-Sweep and, at the bottom of the scroll view, [dnaCard] (Silicon DNA). Receives only the fields it
 * uses so it does not recompose on every telemetry tick. [interruption] is the report from the last
 * unfinished Sweep; [caps] are per-clock step caps (kHz -> step) left behind by reboots.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AutoSweepPane(
    sw: AutoSweepProgress,
    hw: Boolean,
    hasSavedCurve: Boolean,
    interruption: SweepCrash.Interruption?,
    caps: Map<Int, Int>,
    vm: KernelViewModel,
    dnaCard: @Composable () -> Unit
) {
    val pal = LocalExyPalette.current
    val profile = ChipProfiles.current
    val sweepOnChip = profile.autoSweep
    var includeValidation by remember { mutableStateOf(true) }
    var showInfo by remember { mutableStateOf(false) }
    var showLogModal by remember { mutableStateOf(false) }
    val logText = sw.fullAnalysisLog.ifBlank { sw.logLines.joinToString("\n") }
    val sweepShareSubject = stringResource(R.string.sweep_share_subject)
    val shareLogChooser = stringResource(R.string.share_log_chooser)
    val shareLog: () -> Unit = {
        vm.shareTextLog(
            kind = "autosweep",
            content = logText,
            subject = sweepShareSubject,
            chooserTitle = shareLogChooser
        )
    }

    // Scrollable: with results and log output, content exceeds screen height.
    Column(
        modifier = Modifier
            .fillMaxSize()

            .verticalScroll(rememberScrollState())
            .padding(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        interruption?.let { intr ->
            val intrShareSubject = stringResource(R.string.sweep_interrupted_share_subject)
            Panel(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.sweep_interrupted_title), style = CardTitleStyle, color = pal.warn)
                    intr.atMs?.let { ms ->
                        val stamp = remember(ms) { SimpleDateFormat("dd/MM HH:mm", Locale.getDefault()).format(Date(ms)) }
                        Text(stamp, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                    }
                }
                Spacer(Modifier.height(6.dp))
                Text(intr.summaryUi.resolve(), fontSize = 12.sp, color = pal.inkPrimary)
                intr.reasonUi?.let { Text(stringResource(R.string.sweep_interrupted_reason, it.resolve()), fontSize = 11.5.sp, color = pal.inkMuted) }
                intr.capNoteUi?.let { Text(it.resolve(), fontSize = 11.5.sp, color = pal.inkMuted) }
                Text(stringResource(R.string.sweep_interrupted_log_hint), fontSize = 10.5.sp, color = pal.inkDim)
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    PanelButton(stringResource(R.string.action_share_log), pal.accent2) {
                        vm.shareTextLog(
                            kind = "sweep-interrupted",
                            content = intr.report,
                            subject = intrShareSubject,
                            chooserTitle = shareLogChooser
                        )
                    }
                    PanelButton(stringResource(R.string.sweep_btn_dismiss), pal.inkMuted, onClick = vm::dismissSweepInterruption)
                }
            }
        }

        Panel(modifier = Modifier.fillMaxWidth(), highlighted = sw.running) {
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.sweep_card_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent2)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            InfoBubbleSection(
                tag = stringResource(R.string.sweep_info_tag),
                explanation = stringResource(if (profile.autoSweepPointwise) R.string.sweep_info_pointwise else R.string.sweep_info_segment),
                expanded = showInfo,
                onClose = { showInfo = false }
            )
            if (sweepOnChip && !sw.running) {
                if (sw.results.isEmpty()) {
                    Text(stringResource(R.string.sweep_empty_hint), fontSize = 13.sp,
                        lineHeight = 18.sp, color = pal.inkMuted)
                    Spacer(Modifier.height(6.dp))
                }
                Text(stringResource(R.string.sweep_warning), fontSize = 13.sp, color = pal.warn)
            }
            if (!sweepOnChip) {
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.sweep_unavailable_chip, profile.name), fontSize = 11.5.sp, color = pal.warn)
            }
            Spacer(Modifier.height(4.dp))
            Row(Modifier.fillMaxWidth().toggleable(
                value = includeValidation, enabled = !sw.running, role = androidx.compose.ui.semantics.Role.Checkbox,
                onValueChange = { includeValidation = it }
            ).heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = includeValidation, enabled = !sw.running, onCheckedChange = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.sweep_checkbox_phase2), fontSize = 12.sp, color = pal.inkPrimary)
            }
            if (caps.isNotEmpty() && !sw.running) {
                // A reboot mid-step caps that clock at the previous step on subsequent Sweeps.
                val capParts = caps.toSortedMap().entries.map { (khz, cap) ->
                    if (cap <= 0) stringResource(R.string.sweep_cap_stock, khz / 1000)
                    else stringResource(R.string.sweep_cap_step, khz / 1000, cap)
                }.joinToString(" · ")
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.sweep_caps_prefix, capParts),
                        fontSize = 11.sp,
                        color = pal.warn,
                        modifier = Modifier.weight(1f).padding(end = 8.dp)
                    )
                    PanelButton(stringResource(R.string.sweep_btn_forget), pal.inkMuted, onClick = vm::forgetSweepCaps)
                }
            }
            if (sw.running || sw.progressFraction > 0f) {
                Text(
                    listOf(sw.phaseUi.resolve(), sw.currentPointLabelUi.resolve()).filter { it.isNotBlank() }.joinToString(" · "),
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
                    PanelButton(stringResource(R.string.action_start), pal.accent2, enabled = hw && sweepOnChip) { vm.startAutoSweep(includeValidation) }
                    if (hasSavedCurve && sweepOnChip) {
                        PanelButton(stringResource(R.string.sweep_btn_revalidate), pal.accent, enabled = hw) {
                            vm.startAutoSweep(runValidation = true, phase2Only = true)
                        }
                    }
                } else {
                    PanelButton(stringResource(R.string.action_stop), pal.danger, onClick = vm::stopAutoSweep)
                }
                if (!sw.running && sw.recommendedCurvaText != null) {
                    PanelButton(stringResource(R.string.sweep_btn_apply_uv), pal.accent, enabled = hw, onClick = vm::saveSweepCurveAndApply)
                }
                if (sw.logLines.isNotEmpty()) {
                    PanelButton(stringResource(R.string.action_share_log), pal.inkPrimary, onClick = shareLog)
                    PanelButton(stringResource(R.string.sweep_btn_view_log), pal.inkMuted) { showLogModal = true }
                }
            }
        }

        if (sw.results.isNotEmpty()) {
            Panel(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text(stringResource(R.string.sweep_result_title, sw.results.size), style = CardTitleStyle, color = pal.inkMuted)
                    Text(stringResource(R.string.sweep_result_unit), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                }
                Spacer(Modifier.height(6.dp))
                sw.results.chunked(2).forEach { rowItems ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.5.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        rowItems.forEach { r ->
                            val failed = r.failedRender
                            Row(
                                modifier = Modifier.weight(1f).clip(androidx.compose.ui.graphics.RectangleShape).background(pal.track).padding(horizontal = 8.dp, vertical = 5.dp),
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
                    LegendDot(stringResource(R.string.sweep_legend_3d), pal.accent2)
                    LegendDot(stringResource(R.string.sweep_legend_p1), pal.accent)
                    if (sw.results.any { it.failedRender }) LegendDot(stringResource(R.string.sweep_legend_reverted), pal.warn)
                }
            }
        }

        // After measuring the curve: how much power it actually saves via the battery coulomb counter.
        dnaCard()
    }

    val liveModalSub = if (sw.running) {
        sw.currentPointLabelUi.resolve().ifBlank { stringResource(R.string.sweep_log_modal_subtitle) }
    } else {
        stringResource(R.string.sweep_log_modal_subtitle)
    }
    InstrumentOverlay(
        visible = showLogModal,
        title = stringResource(R.string.sweep_log_modal_title),
        subtitle = liveModalSub,
        onDismiss = { showLogModal = false },
        actions = {
            PanelButton(stringResource(R.string.action_share_log), pal.accent2, onClick = shareLog)
        }
    ) {
        val logScroll = rememberScrollState()
        LaunchedEffect(showLogModal) {
            if (showLogModal && sw.running) {
                logScroll.scrollTo(logScroll.maxValue)
            }
        }
        LaunchedEffect(logText.length) {
            if (showLogModal && sw.running && logScroll.maxValue - logScroll.value < 180) {
                logScroll.scrollTo(logScroll.maxValue)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 240.dp, max = 460.dp)
                .clip(androidx.compose.ui.graphics.RectangleShape)
                .background(pal.bgMid)
                .border(1.dp, pal.rimSoft, androidx.compose.ui.graphics.RectangleShape)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()

                    .verticalScroll(logScroll)
                    .padding(horizontal = 10.dp, vertical = 10.dp)
            ) {
                Text(
                    text = logText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    lineHeight = 13.5.sp,
                    color = pal.inkPrimary
                )
            }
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
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            SegmentSelector(
                items = domains.map { it.second },
                selectedIndex = domains.indexOfFirst { it.first == dom }.coerceAtLeast(0),
                onSelect = { vm.selectManualDomain(domains[it].first) }
            )
        }
        item {
            Panel(modifier = Modifier.fillMaxWidth(), highlighted = modifiedCount > 0) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            stringResource(R.string.adv_header, dom, modifiedCount, pts.size),
                            modifier = Modifier.weight(1f),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                            letterSpacing = .3.sp,
                            color = if (isCpu) pal.warn else pal.accent2
                        )
                        InfoChip(expanded = showAdvInfo, warning = isCpu) { showAdvInfo = !showAdvInfo }
                    }
                    PanelButton(stringResource(R.string.adv_btn_read_fvmap), pal.inkPrimary, enabled = hw) { vm.loadFvmap() }
                }
                if (showAdvInfo && fvmapStatus.isNotBlank()) {
                    Text("fvmap: $fvmapStatus", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                if (pendingDomains.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                        Box(modifier = Modifier.size(6.dp).background(pal.warn))
                        Text(
                            stringResource(
                                if (anyNegative) R.string.adv_pending_apply else R.string.adv_pending_stock,
                                pendingDomains.joinToString(", ")
                            ),
                            fontSize = 11.5.sp,
                            color = pal.warn
                        )
                    }
                }
                InfoBubbleSection(
                    tag = stringResource(if (isCpu) R.string.adv_info_tag_cpu else R.string.adv_info_tag_gpu),
                    explanation = if (isCpu) {
                        stringResource(R.string.adv_info_cpu, HardwareSpec.CPU_UV_HARD_CAP)
                    } else {
                        stringResource(R.string.adv_info_gpu)
                    },
                    expanded = showAdvInfo,
                    onClose = { showAdvInfo = false }
                )
                if (isCpu) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = unlockCpuCap, onCheckedChange = { unlockCpuCap = it })
                        Text(
                            stringResource(
                                R.string.adv_unlock_cpu,
                                HardwareSpec.CPU_UV_UNLOCKED_CAP,
                                HardwareSpec.CPU_UV_UNLOCKED_CAP * HardwareSpec.STEP_UV / 1000.0
                            ),
                            fontSize = 11.5.sp,
                            color = pal.warn
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PanelButton(stringResource(R.string.adv_btn_minus_all), pal.accent, enabled = pts.isNotEmpty()) { vm.shiftManualDomainAll(dom, -1, maxDropCap) }
                    PanelButton(stringResource(R.string.adv_btn_plus_all), pal.inkPrimary, enabled = pts.isNotEmpty()) { vm.shiftManualDomainAll(dom, +1, maxDropCap) }
                    PanelButton(stringResource(R.string.adv_btn_zero_domain, dom), pal.inkMuted, enabled = pts.isNotEmpty()) { vm.resetManualDomain(dom) }
                }
                Spacer(Modifier.height(6.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    PanelButton(stringResource(R.string.adv_btn_apply_15s), pal.accent2, enabled = hw && anyNegative, onClick = vm::applyManualCurves)
                    if (!isCpu) {
                        PanelButton(stringResource(R.string.adv_btn_save_curva), pal.accent, enabled = hw && pts.size == HardwareSpec.GPU_LEVELS, onClick = vm::saveManualG3dToCurvaTxt)
                    }
                    PanelButton(stringResource(R.string.adv_btn_stock), pal.danger, enabled = hw, onClick = vm::revertManualAll)
                }
            }
        }
        if (pts.isEmpty()) {
            item {
                Panel(modifier = Modifier.fillMaxWidth()) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            stringResource(if (busy) R.string.adv_reading_fvmap else R.string.adv_fvmap_not_loaded),
                            fontSize = 12.sp,
                            color = pal.inkMuted,
                            modifier = Modifier.weight(1f)
                        )
                        PanelButton(stringResource(R.string.adv_btn_read_live), pal.accent, enabled = hw) { vm.loadFvmap() }
                    }
                }
            }
        } else {
            val domainFloorUv = if (dom == "G3D") HardwareSpec.gpuFloorUv(pts) else HardwareSpec.FLOOR_UV
            items(pts) { p ->
                val d = deltas.getOrElse(p.index) { 0 }
                val liveD = p.deltaSteps
                val targetUv = (p.origUv + d * HardwareSpec.STEP_UV).coerceAtLeast(domainFloorUv)
                val floorDrop = ((p.origUv - domainFloorUv) / HardwareSpec.STEP_UV).coerceAtLeast(0)
                val effMaxDrop = minOf(maxDropCap, floorDrop, HardwareSpec.MAX_GPU_DROP_STEPS)
                Panel(modifier = Modifier.fillMaxWidth(), highlighted = d < 0) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("${p.rateKhz / 1000} MHz", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 12.sp, color = pal.inkPrimary)
                            Text(
                                if (d == 0) "${"%.2f".format(p.origUv / 1000.0)} mV"
                                else "${"%.2f".format(p.origUv / 1000.0)} → ${"%.2f".format(targetUv / 1000.0)} mV ($d)" +
                                    if (d != liveD) stringResource(R.string.adv_kernel_delta, liveD) else "",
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
