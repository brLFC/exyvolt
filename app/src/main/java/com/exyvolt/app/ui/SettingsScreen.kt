package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.BuildConfig
import com.exyvolt.app.R
import com.exyvolt.app.core.AdaptReport
import com.exyvolt.app.core.CurvaOrigin
import com.exyvolt.app.core.ExynosChips
import com.exyvolt.app.core.HardwareSpec
import com.exyvolt.app.core.KernelRepository
import com.exyvolt.app.core.KmiMath
import com.exyvolt.app.ui.theme.LocalExyPalette

/** Auto-Adapt report body: kernel, chip, module set, reference ABI, per-symbol CRC origins, and load tests. */
@Composable
internal fun AdaptReportBody(report: AdaptReport, kernelTest: List<KernelRepository.KernelModuleTest>?) {
    val pal = LocalExyPalette.current
    var showSymbols by rememberSaveable { mutableStateOf(false) }
    SpecRow(stringResource(R.string.adapt_spec_kernel), report.kmi?.label ?: report.kernelRelease)
    SpecRow(stringResource(R.string.adapt_spec_chip), ExynosChips.label(report.soc))
    val reason = report.unsupportedReasonUi?.resolve()
    if (reason != null) {
        Spacer(Modifier.height(4.dp))
        Text(reason.replaceFirstChar { it.uppercase() } + ".", fontSize = 11.5.sp, lineHeight = 16.sp, color = pal.warn)
        return
    }
    report.moduleSet?.let { set ->
        SpecRow(stringResource(R.string.adapt_spec_bundle), set.kmi?.let { "${it.branch} · KMI ${it.generation ?: "?"}" } ?: set.dir)
    }
    report.abi?.let { abi ->
        SpecRow(
            stringResource(R.string.adapt_spec_official),
            if (abi.officialScanned == 0) stringResource(R.string.adapt_official_none)
            else stringResource(R.string.adapt_official_count, abi.officialScanned, abi.officialTotal)
        )
        abi.referenceThisModuleSize?.let { size ->
            SpecRow("struct module", stringResource(R.string.adapt_struct_module_val, size.toString(16), abi.referenceAgreeing, abi.officialScanned))
        }
        if (abi.exports == null) SpecRow("kallsyms", stringResource(R.string.adapt_kallsyms_unreadable))
    }
    val total = report.symbols.size
    if (total > 0) {
        SpecRow(
            stringResource(R.string.adapt_spec_device_crcs),
            stringResource(R.string.adapt_of_count, report.count(KmiMath.CrcSource.DEVICE), report.symbols.count { it.versioned })
        )
        report.count(KmiMath.CrcSource.KMI_FROZEN).takeIf { it > 0 }?.let { SpecRow(stringResource(R.string.adapt_spec_gki), "$it") }
        report.count(KmiMath.CrcSource.KERNEL_CHECKED).takeIf { it > 0 }?.let { SpecRow(stringResource(R.string.adapt_spec_insmod), "$it") }
        report.count(KmiMath.CrcSource.NO_CRC).takeIf { it > 0 }?.let { SpecRow(stringResource(R.string.adapt_spec_no_crc), "$it") }
        report.count(KmiMath.CrcSource.NOT_EXPORTED).takeIf { it > 0 }?.let { SpecRow(stringResource(R.string.adapt_spec_missing), "$it") }
    }
    Spacer(Modifier.height(6.dp))
    report.modules.forEach { m ->
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(m.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = pal.inkPrimary)
            Text(
                if (m.ready) stringResource(R.string.adapt_mod_ready, m.deviceCrcs, m.symbols) else stringResource(R.string.adapt_mod_rejected),
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = if (m.ready) pal.accent2 else pal.warn
            )
        }
        m.problemTexts.forEach { p -> Text("• ${p.resolve()}", fontSize = 11.sp, lineHeight = 15.sp, color = pal.warn) }
    }
    if (total > 0) {
        Spacer(Modifier.height(2.dp))
        ExpandToggleRow(stringResource(R.string.adapt_expand_symbols, total), showSymbols) { showSymbols = !showSymbols }
        if (showSymbols) {
            KmiMath.CrcSource.entries.forEach { src ->
                val group = report.symbols.filter { it.source == src }
                if (group.isEmpty()) return@forEach
                Text(
                    src.uiLabel().uppercase(),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    letterSpacing = 0.8.sp,
                    color = pal.inkMuted,
                    modifier = Modifier.padding(top = 6.dp, bottom = 2.dp)
                )
                Text(
                    group.joinToString("  ") { s -> s.exporter?.takeIf { it.isNotEmpty() }?.let { "${s.name} [$it]" } ?: s.name },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    lineHeight = 14.sp,
                    color = if (src == KmiMath.CrcSource.NOT_EXPORTED) pal.warn else pal.inkPrimary
                )
            }
        }
    }
    kernelTest?.let { results ->
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.adapt_kernel_test_title), style = CardTitleStyle, color = pal.inkMuted)
        Spacer(Modifier.height(2.dp))
        results.forEach { r ->
            val rejected = r.status == KernelRepository.KernelModuleTest.Status.REJECTED
            val (mark, col) = when (r.status) {
                KernelRepository.KernelModuleTest.Status.ACCEPTED, KernelRepository.KernelModuleTest.Status.IN_USE -> "✓" to pal.accent2
                KernelRepository.KernelModuleTest.Status.REJECTED -> "✗" to pal.danger
                KernelRepository.KernelModuleTest.Status.SKIPPED -> "–" to pal.inkMuted
            }
            val detailText = r.detailUi.resolve()
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("$mark ${r.module}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = col)
                if (!rejected) Text(detailText, fontSize = 11.sp, color = pal.inkMuted)
            }
            if (rejected) Text(detailText, fontSize = 11.sp, lineHeight = 15.sp, color = pal.danger)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SettingsOverlayScreen(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val ksu = state.ksuStatus
    val hw = state.canMutateHardware
    var showAdaptInfo by remember { mutableStateOf(false) }
    var showKsuInfo by remember { mutableStateOf(false) }
    var confirmDeleteCurva by remember { mutableStateOf(false) }

    if (confirmDeleteCurva) {
        AlertDialog(
            containerColor = pal.surfaceCore,
            onDismissRequest = { confirmDeleteCurva = false },
            title = { Text(stringResource(R.string.settings_delete_title), fontWeight = FontWeight.SemiBold, color = pal.inkPrimary) },
            text = {
                Text(
                    stringResource(R.string.settings_delete_body, state.curvaSource?.uiLabel() ?: stringResource(R.string.settings_unknown)),
                    fontSize = 13.sp,
                    color = pal.inkMuted
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDeleteCurva = false; vm.deleteCurva() }) {
                    Text(stringResource(R.string.action_delete_upper), color = pal.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteCurva = false }) { Text(stringResource(R.string.action_cancel), color = pal.inkMuted) }
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            Panel(Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.appearance_label), style = CardTitleStyle, color = pal.inkPrimary)
                Spacer(Modifier.height(10.dp))
                SegmentSelector(
                    listOf(stringResource(R.string.appearance_system), stringResource(R.string.appearance_light),
                        stringResource(R.string.appearance_dark)), state.appearance.ordinal
                ) { vm.selectAppearance(com.exyvolt.app.core.Appearance.entries[it]) }
            }
        }
        item {
            Panel(modifier = Modifier.fillMaxWidth(), highlighted = true) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings_adapt_title, state.adaptedCount, state.totalModules), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent2)
                    InfoChip(expanded = showAdaptInfo) { showAdaptInfo = !showAdaptInfo }
                }
                InfoBubbleSection(
                    tag = stringResource(R.string.settings_adapt_info_tag),
                    explanation = stringResource(R.string.settings_adapt_info_body),
                    expanded = showAdaptInfo,
                    onClose = { showAdaptInfo = false }
                )
                val report = state.adaptReport
                Spacer(Modifier.height(4.dp))
                // One-line summary; detailed report starts collapsed.
                Text(
                    listOfNotNull(
                        report?.summaryUi()?.resolve() ?: state.adaptSummary,
                        state.kernelTest?.let {
                            stringResource(if (state.modulesVerified) R.string.settings_kernel_accepted else R.string.settings_kernel_not_accepted)
                        }
                    ).joinToString(" · ").ifEmpty { stringResource(R.string.settings_adapt_empty) },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = if (state.kernelTest != null && !state.modulesVerified) pal.warn else pal.inkMuted
                )
                if (report != null) {
                    var showReport by rememberSaveable { mutableStateOf(false) }
                    ExpandToggleRow(stringResource(R.string.settings_expand_report), showReport) { showReport = !showReport }
                    AnimatedVisibility(visible = showReport) {
                        Column { AdaptReportBody(report, state.kernelTest) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PanelButton(stringResource(R.string.settings_btn_adapt), pal.accent2, enabled = hw, onClick = vm::adaptAllModules)
                    PanelButton(
                        stringResource(R.string.settings_btn_test_kernel),
                        pal.accent,
                        enabled = hw && state.adaptedCount >= state.totalModules,
                        onClick = vm::testModulesInKernel
                    )
                    PanelButton(stringResource(R.string.dash_shortcut_support_log), pal.inkPrimary, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
                    PanelButton(stringResource(R.string.settings_btn_welcome), pal.inkMuted, onClick = vm::reopenOnboarding)
                }
            }
        }
        item {
            Panel(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings_ksu_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent2)
                    InfoChip(expanded = showKsuInfo) { showKsuInfo = !showKsuInfo }
                }
                InfoBubbleSection(
                    tag = stringResource(R.string.settings_ksu_info_tag),
                    explanation = stringResource(R.string.settings_ksu_info_body, HardwareSpec.KSU_MOD_ID),
                    expanded = showKsuInfo,
                    onClose = { showKsuInfo = false }
                )
                Spacer(Modifier.height(6.dp))
                val (statusRes, statusOk) = when {
                    ksu == null -> (if (state.rootGranted) R.string.settings_ksu_checking else R.string.no_root_plain) to false
                    !ksu.installed -> R.string.settings_ksu_not_installed to false
                    !ksu.enabled -> R.string.settings_ksu_disabled to false
                    ksu.bootBlocked -> R.string.settings_ksu_blocked to false
                    ksu.stabilizing -> R.string.settings_ksu_stabilizing to true
                    else -> R.string.settings_ksu_active to true
                }
                Text(
                    text = stringResource(statusRes),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = if (statusOk) pal.accent2 else pal.warn
                )
                // Actionable notices for the boot module.
                val notices = mutableListOf<String>()
                if (ksu?.installed == true) {
                    if (ksu.legacyCurve) notices += stringResource(R.string.settings_ksu_notice_legacy)
                    if (!ksu.kernelMatches) notices += stringResource(R.string.settings_ksu_notice_kernel)
                    if (!ksu.curvaInSync) notices += stringResource(R.string.settings_ksu_notice_sync)
                    if (ksu.bootBlocked) notices += stringResource(R.string.settings_ksu_notice_blocked)
                }
                if (!curveUsable(state)) {
                    notices += stringResource(R.string.settings_ksu_notice_need_sweep)
                }
                notices.forEach { msg ->
                    Spacer(Modifier.height(4.dp))
                    Text("• $msg", fontSize = 11.5.sp, lineHeight = 16.sp, color = pal.warn)
                }
                ksu?.moduleKernel?.takeIf { ksu.installed }?.let { k ->
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.settings_ksu_mod_kernel, k), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim, maxLines = 2)
                }
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    PanelButton(
                        stringResource(if (ksu?.installed == true) R.string.settings_ksu_btn_update else R.string.settings_ksu_btn_install),
                        pal.accent,
                        enabled = hw && curveUsable(state),
                        onClick = vm::installKsuModule
                    )
                    if (ksu?.installed == true && ksu.bootBlocked) {
                        PanelButton(stringResource(R.string.settings_ksu_btn_reset_fail), pal.inkPrimary, enabled = hw, onClick = vm::resetKsuFailures)
                    }
                }
            }
        }
        item {
            Panel(modifier = Modifier.fillMaxWidth()) {
                Text("CURVA.TXT", style = CardTitleStyle, color = pal.accent2)
                Spacer(Modifier.height(6.dp))
                SpecRow(stringResource(R.string.settings_curva_origin), state.curvaSource?.uiLabel() ?: "-")
                Spacer(Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.settings_curva_delete_label), fontSize = 13.sp, color = pal.inkPrimary, modifier = Modifier.weight(1f))
                    PanelButton(
                        stringResource(R.string.action_delete),
                        pal.danger,
                        enabled = hw && state.curvaSource != null && state.curvaSource.origin != CurvaOrigin.MISSING
                    ) { confirmDeleteCurva = true }
                }
            }
        }
        val ksuLog = ksu?.logTail?.takeIf { it.isNotBlank() }
        if (ksuLog != null) {
            item {
                val bootSubject = stringResource(R.string.boot_log_share_subject)
                val shareChooser = stringResource(R.string.share_log_chooser)
                Panel(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.settings_boot_log_title), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
                        PanelButton(stringResource(R.string.action_share_log), pal.accent2) {
                            vm.shareTextLog(
                                kind = "boot",
                                content = ksuLog,
                                subject = bootSubject,
                                chooserTitle = shareChooser
                            )
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(ksuLog, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkPrimary)
                }
            }
        }
        item {
            Text(
                "ExyVolt v${BuildConfig.VERSION_NAME} · ${state.currentKernel}",
                fontFamily = FontFamily.Monospace,
                fontSize = 10.sp,
                color = pal.inkDim,
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
            )
        }
    }
}
