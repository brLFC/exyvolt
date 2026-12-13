package com.exyvolt.app.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Checkbox
import com.exyvolt.app.core.HardwareSpec
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.TuningProfile
import com.exyvolt.app.ui.theme.LocalExyPalette

/** Keep profile actions separate from GPU-only file operations. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ProfilesScreen(state: KernelUiState, vm: KernelViewModel) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
        .padding(top = 6.dp, bottom = 18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        TuningProfilesCard(state, vm)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TuningProfilesCard(state: KernelUiState, vm: KernelViewModel) {
    val profiles = state.tuningProfiles
    val hw = state.canMutateHardware
    val hasSavedCurve = curveUsable(state)
    val telemetry = state.telemetry?.takeIf { it.rootAvailable }
    var showInfo by remember { mutableStateOf(false) }
    val pal = LocalExyPalette.current
    val ctx = LocalContext.current
    val view = LocalView.current
    var selected by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<TuningProfile?>(null) }
    var resetting by remember { mutableStateOf(false) }
    var showSaveDialog by remember { mutableStateOf(false) }
    var draftName by remember { mutableStateOf("") }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) vm.importCurve(uri)
    }

    Panel(modifier = Modifier.fillMaxWidth()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(stringResource(R.string.profiles_card_title), modifier = Modifier.weight(1f),
                style = CardTitleStyle, color = pal.accent2)
            InfoChip(showInfo) { showInfo = !showInfo }
        }
        InfoBubbleSection(stringResource(R.string.profiles_info_tag), stringResource(R.string.profiles_card_sub),
            showInfo) { showInfo = false }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            CurveIndicator("CPU", telemetry?.cpuCurveActive, Modifier.weight(1f))
            CurveIndicator("GPU", telemetry?.gpuCurveActive, Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            PanelButton(
                stringResource(R.string.profiles_btn_save),
                pal.accent2,
                enabled = hw
            ) {
                draftName = ""
                showSaveDialog = true
            }
            PanelButton(
                stringResource(R.string.profiles_btn_stock),
                pal.warn,
                enabled = hw
            ) {
                resetting = true
            }
        }

    }

    Panel(Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.profiles_saved_title, profiles.size), style = CardTitleStyle, color = pal.inkPrimary)
        Spacer(Modifier.height(10.dp))
        if (profiles.isEmpty()) {
            Text(stringResource(R.string.profiles_empty), fontSize = 14.sp, color = pal.inkMuted)
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                profiles.forEach { p ->
                    Column(
                        Modifier.fillMaxWidth().background(pal.bgMid).border(1.dp, pal.rimSoft)
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        val needsUnlock = remember(p) {
                            p.cpuCurve.orEmpty().any { it.deltaSteps < -HardwareSpec.CPU_UV_HARD_CAP }
                        }
                        val cpuLabel = when {
                            p.cpuCurve == null -> R.string.profiles_keep_cpu
                            p.cpuCurve.any { it.deltaSteps < 0 } -> R.string.profiles_cpu_uv
                            else -> R.string.profiles_cpu_stock
                        }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Column(Modifier.weight(1f)) {
                                ExpandToggleRow(p.name, selected == p.id) {
                                    selected = if (selected == p.id) null else p.id
                                }
                                Text(stringResource(cpuLabel) + "  /  " +
                                    stringResource(if (p.hasCurve) R.string.profiles_tag_uv else R.string.profiles_tag_stock),
                                    fontSize = 12.sp, color = pal.inkMuted)
                            }
                            if (!needsUnlock) {
                                PanelButton(stringResource(R.string.action_apply), pal.accent, enabled = hw) {
                                    view.hapticConfirm()
                                    vm.applyTuningProfile(p, false)
                                }
                            } else if (selected != p.id) {
                                PanelButton(stringResource(R.string.profiles_review), pal.warn, enabled = hw) {
                                    selected = p.id
                                }
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(visible = selected == p.id) {
                            Column(verticalArrangement = Arrangement.spacedBy(7.dp)) {
                                var unlockCpu by remember(p.id) { mutableStateOf(false) }
                                val gpu = buildList {
                                    if (p.gpuMinKhz != null && p.gpuMaxKhz != null)
                                        add("${p.gpuMinKhz / 1000}–${p.gpuMaxKhz / 1000} MHz")
                                    p.gpuSubGov?.let { add(it) }
                                    p.siopDisabled?.let { add(if (it) "SIOP −" else "SIOP +") }
                                }
                                if (gpu.isNotEmpty()) Text(gpu.joinToString(" · "), fontSize = 13.sp, color = pal.inkMuted)
                                if (p.cpuCurve == null) {
                                    Text(stringResource(R.string.profiles_cpu_legacy), fontSize = 13.sp, color = pal.warn)
                                }
                                val groups = remember(p) { p.cpuCurve?.groupBy { it.domain }.orEmpty() }
                                com.exyvolt.app.core.ChipProfiles.current.clusters.forEach { cluster ->
                                    val rows = groups[cluster.domainName]
                                    val range = p.cpuBounds[cluster.policy]
                                    val governor = p.cpuGovernors[cluster.policy]
                                    if (rows != null || range != null || governor != null) {
                                        val info = buildList {
                                            add(if (rows == null) cluster.domainName else stringResource(
                                                R.string.profiles_cpu_row, cluster.domainName,
                                                rows.count { it.deltaSteps < 0 }, rows.size
                                            ))
                                            range?.let { add("${it.first / 1000}–${it.second / 1000} MHz") }
                                            governor?.let { add(it) }
                                        }
                                        Text(info.joinToString(" · "), fontFamily = FontFamily.Monospace,
                                            fontSize = 12.sp, color = pal.inkMuted)
                                    }
                                }
                                if (needsUnlock) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = unlockCpu, onCheckedChange = { unlockCpu = it })
                                        Text(stringResource(R.string.profiles_cpu_warning), fontSize = 13.sp, color = pal.warn)
                                    }
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (needsUnlock) PanelButton(stringResource(R.string.action_apply), pal.accent, enabled = hw && unlockCpu) {
                                        view.hapticConfirm()
                                        vm.applyTuningProfile(p, unlockCpu)
                                    }
                                    PanelButton(stringResource(R.string.action_delete), pal.inkMuted, enabled = hw) {
                                        deleting = p
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    Panel(modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.profile_gpu_files), style = CardTitleStyle, color = pal.accent2)
        Spacer(Modifier.height(10.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (hasSavedCurve) {
                PanelButton(
                    stringResource(R.string.profiles_btn_export_curve),
                    pal.accent,
                    onClick = vm::exportSavedCurve
                )
            }
            PanelButton(
                stringResource(R.string.profiles_btn_import_curve),
                pal.inkPrimary,
                enabled = hw
            ) {
                runCatching { importLauncher.launch(arrayOf("text/plain", "text/*", "*/*")) }
                    .onFailure { vm.showError(ctx.getString(R.string.profiles_err_import_open)) }
            }
        }
    }

    val target = deleting
    if (target != null || resetting) {
        fun dismiss() {
            deleting = null
            resetting = false
        }
        AlertDialog(
            containerColor = pal.surfaceCore,
            onDismissRequest = { dismiss() },
            title = { Text(if (target != null) stringResource(R.string.profiles_delete_question, target.name)
                else stringResource(R.string.profiles_reset_question), color = pal.inkPrimary) },
            text = { Text(stringResource(if (target != null) R.string.profiles_delete_note else R.string.profiles_reset_note),
                color = pal.inkMuted) },
            confirmButton = {
                TextButton(enabled = hw, onClick = {
                    dismiss()
                    if (target != null) vm.deleteTuningProfile(target.id) else vm.applyStockProfile()
                }) {
                    Text(stringResource(if (target != null) R.string.action_delete else R.string.profiles_btn_stock), color = pal.danger)
                }
            },
            dismissButton = {
                TextButton(onClick = { dismiss() }) { Text(stringResource(R.string.action_cancel), color = pal.inkPrimary) }
            }
        )
    }

    if (showSaveDialog) {
        val replaces = profiles.any { it.name.equals(draftName.trim(), ignoreCase = true) }
        AlertDialog(
            containerColor = pal.surfaceCore,
            onDismissRequest = { showSaveDialog = false },
            title = { Text(stringResource(R.string.profiles_save_dialog_title), color = pal.inkPrimary, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.profiles_save_dialog_body), fontSize = 12.sp, color = pal.inkMuted)
                    OutlinedTextField(
                        value = draftName,
                        onValueChange = { if (it.length <= 36) draftName = it },
                        singleLine = true,
                        placeholder = { Text(stringResource(R.string.profiles_save_placeholder), fontSize = 12.sp) }
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draftName.trim().isNotEmpty(),
                    onClick = {
                        val clean = draftName.trim()
                        showSaveDialog = false
                        vm.saveCurrentTuningProfile(clean)
                    }
                ) {
                    Text(stringResource(if (replaces) R.string.profiles_replace else R.string.action_save), color = pal.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) {
                    Text(stringResource(R.string.action_cancel), color = pal.inkMuted)
                }
            }
        )
    }
}

@Composable
private fun CurveIndicator(label: String, active: Boolean?, modifier: Modifier) {
    val pal = LocalExyPalette.current
    val color = if (active == true) pal.accent2 else pal.inkPrimary
    Column(modifier.background(pal.bgMid).padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(6.dp).background(if (active == true) pal.signal else pal.inkDim))
            Text(label, style = CardTitleStyle, color = pal.inkMuted)
        }
        Text(when (active) {
            true -> stringResource(R.string.profiles_uv_active)
            false -> stringResource(R.string.profiles_factory_voltage)
            null -> "—"
        }, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = color)
    }
}
