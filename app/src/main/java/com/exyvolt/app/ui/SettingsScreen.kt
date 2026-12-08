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
import androidx.compose.foundation.layout.size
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.BuildConfig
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
    SpecRow("Kernel", report.kmi?.label ?: report.kernelRelease)
    SpecRow("Chip", ExynosChips.label(report.soc))
    val reason = report.unsupportedReason
    if (reason != null) {
        Spacer(Modifier.height(4.dp))
        Text(reason.replaceFirstChar { it.uppercase() } + ".", fontSize = 11.5.sp, lineHeight = 16.sp, color = pal.warn)
        return
    }
    report.moduleSet?.let { set ->
        SpecRow("Conjunto", set.kmi?.let { "${it.branch} · KMI ${it.generation ?: "?"}" } ?: set.dir)
    }
    report.abi?.let { abi ->
        SpecRow("Módulos oficiais", if (abi.officialScanned == 0) "nenhum lido" else "${abi.officialScanned} lidos de ${abi.officialTotal}")
        abi.referenceThisModuleSize?.let { size ->
            SpecRow("struct module", "0x${size.toString(16)} · ${abi.referenceAgreeing}/${abi.officialScanned} iguais")
        }
        if (abi.exports == null) SpecRow("kallsyms", "ilegível")
    }
    val total = report.symbols.size
    if (total > 0) {
        SpecRow("CRCs do aparelho", "${report.count(KmiMath.CrcSource.DEVICE)} de ${report.symbols.count { it.versioned }}")
        report.count(KmiMath.CrcSource.KMI_FROZEN).takeIf { it > 0 }?.let { SpecRow("Do GKI (KMI congelada)", "$it") }
        report.count(KmiMath.CrcSource.KERNEL_CHECKED).takeIf { it > 0 }?.let { SpecRow("Conferidos no insmod", "$it") }
        report.count(KmiMath.CrcSource.NO_CRC).takeIf { it > 0 }?.let { SpecRow("Sem CRC (só precisam existir)", "$it") }
        report.count(KmiMath.CrcSource.NOT_EXPORTED).takeIf { it > 0 }?.let { SpecRow("Ausentes no kernel", "$it") }
    }
    Spacer(Modifier.height(6.dp))
    report.modules.forEach { m ->
        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(m.name, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = pal.inkPrimary)
            Text(
                if (m.ready) "pronto · ${m.deviceCrcs}/${m.symbols} CRCs do aparelho" else "recusado",
                fontFamily = FontFamily.Monospace,
                fontSize = 11.sp,
                color = if (m.ready) pal.accent2 else pal.warn
            )
        }
        m.problems.forEach { p -> Text("• $p", fontSize = 11.sp, lineHeight = 15.sp, color = pal.warn) }
    }
    if (total > 0) {
        Spacer(Modifier.height(2.dp))
        ExpandToggleRow("Símbolos importados ($total)", showSymbols) { showSymbols = !showSymbols }
        if (showSymbols) {
            KmiMath.CrcSource.entries.forEach { src ->
                val group = report.symbols.filter { it.source == src }
                if (group.isEmpty()) return@forEach
                Text(
                    src.label.uppercase(),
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
        Text("TESTE NO KERNEL", style = CardTitleStyle, color = pal.inkMuted)
        Spacer(Modifier.height(2.dp))
        results.forEach { r ->
            val rejected = r.status == KernelRepository.KernelModuleTest.Status.REJECTED
            val (mark, col) = when (r.status) {
                KernelRepository.KernelModuleTest.Status.ACCEPTED, KernelRepository.KernelModuleTest.Status.IN_USE -> "✓" to pal.accent2
                KernelRepository.KernelModuleTest.Status.REJECTED -> "✗" to pal.danger
                KernelRepository.KernelModuleTest.Status.SKIPPED -> "–" to pal.inkMuted
            }
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("$mark ${r.module}", fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = col)
                if (!rejected) Text(r.detail, fontSize = 11.sp, color = pal.inkMuted)
            }
            if (rejected) Text(r.detail, fontSize = 11.sp, lineHeight = 15.sp, color = pal.danger)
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
            title = { Text("Apagar a curva?", fontWeight = FontWeight.SemiBold, color = pal.inkPrimary) },
            text = {
                Text(
                    "A curva atual (${state.curvaSource?.label ?: "desconhecida"}) será apagada e o undervolt só volta depois de um novo Sweep. " +
                        "Uma cópia fica em curva.txt.bak.",
                    fontSize = 13.sp,
                    color = pal.inkMuted
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDeleteCurva = false; vm.deleteCurva() }) {
                    Text("APAGAR", color = pal.danger, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteCurva = false }) { Text("CANCELAR", color = pal.inkMuted) }
            }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().dryIceFadeEdges(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        item {
            FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = true) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("AUTO-ADAPT NATIVO · ${state.adaptedCount}/${state.totalModules}", style = CardTitleStyle, color = pal.accent2)
                    InfoChip(expanded = showAdaptInfo) { showAdaptInfo = !showAdaptInfo }
                }
                InfoBubbleSection(
                    tag = "KMI + CRCs DO APARELHO",
                    explanation = "Os módulos vêm compilados para uma KMI e testados num chip. O Auto-Adapt confere chip e KMI, troca vermagic " +
                        "e CRCs pelos dos módulos oficiais do aparelho e confirma no kallsyms cada símbolo. Depois de uma OTA, rode de novo. " +
                        "\"Testar no kernel\" carrega e descarrega cada módulo para o próprio kernel confirmar.",
                    expanded = showAdaptInfo,
                    onClose = { showAdaptInfo = false }
                )
                val report = state.adaptReport
                Spacer(Modifier.height(4.dp))
                // One-line summary; detailed report starts collapsed.
                Text(
                    listOfNotNull(
                        state.adaptSummary ?: report?.summary(),
                        state.kernelTest?.let { if (state.modulesVerified) "kernel: aceitos" else "kernel: não aceitos" }
                    ).joinToString(" · ").ifEmpty { "Toque em Adaptar para ver o relatório deste kernel." },
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = if (state.kernelTest != null && !state.modulesVerified) pal.warn else pal.inkMuted
                )
                if (report != null) {
                    var showReport by rememberSaveable { mutableStateOf(false) }
                    ExpandToggleRow("Relatório completo", showReport) { showReport = !showReport }
                    AnimatedVisibility(visible = showReport) {
                        Column { AdaptReportBody(report, state.kernelTest) }
                    }
                }
                Spacer(Modifier.height(8.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassMiniButton("Adaptar", pal.accent2, enabled = hw, onClick = vm::adaptAllModules)
                    GlassMiniButton(
                        "Testar no kernel",
                        pal.accent,
                        enabled = hw && state.adaptedCount >= state.totalModules,
                        onClick = vm::testModulesInKernel
                    )
                    GlassMiniButton("Log de suporte", pal.inkPrimary, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
                    GlassMiniButton("Boas-vindas", pal.inkMuted, onClick = vm::reopenOnboarding)
                }
            }
        }
        item {
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("KERNELSU NEXT · BOOT", style = CardTitleStyle, color = pal.accent2)
                    InfoChip(expanded = showKsuInfo) { showKsuInfo = !showKsuInfo }
                }
                InfoBubbleSection(
                    tag = "PERSISTÊNCIA NO BOOT",
                    explanation = "Instala /data/adb/modules/${HardwareSpec.KSU_MOD_ID} aplicando a curva medida pelo Sweep + te_gguard no boot, com guarda anti-bootloop: " +
                        "se o aparelho reiniciar nos primeiros 10 minutos, o boot seguinte não aplica a curva.",
                    expanded = showKsuInfo,
                    onClose = { showKsuInfo = false }
                )
                Spacer(Modifier.height(6.dp))
                val (statusText, statusOk) = when {
                    ksu == null -> (if (state.rootGranted) "Verificando..." else "Sem acesso root") to false
                    !ksu.installed -> "Não instalado" to false
                    !ksu.enabled -> "Instalado · desativado no gerenciador" to false
                    ksu.bootBlocked -> "Bloqueado pelo anti-bootloop" to false
                    ksu.stabilizing -> "Ativo · aguardando 10 min de estabilidade" to true
                    else -> "Ativo" to true
                }
                Text(
                    text = statusText,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    color = if (statusOk) pal.accent2 else pal.warn
                )
                // Actionable notices for the boot module.
                val notices = buildList {
                    if (ksu?.installed == true) {
                        if (ksu.legacyCurve) add("O boot aplica a curva de testes de versões antigas, medida em outro aparelho. Rode o Sweep e atualize o módulo, ou remova-o no gerenciador root.")
                        if (!ksu.kernelMatches) add("O kernel mudou desde a instalação: reinstale para readaptar os módulos do boot.")
                        if (!ksu.curvaInSync) add("A curva do boot é diferente da curva salva: reinstale para o boot usar a atual.")
                        if (ksu.bootBlocked) add("Um boot anterior não ficou 10 min estável. Confira o log e toque em Zerar falhas para liberar.")
                    }
                    if (!curveUsable(state)) {
                        add("O módulo de boot só leva uma curva medida neste aparelho: rode o Sweep antes de instalar.")
                    }
                }
                notices.forEach { msg ->
                    Spacer(Modifier.height(4.dp))
                    Text("• $msg", fontSize = 11.5.sp, lineHeight = 16.sp, color = pal.warn)
                }
                ksu?.moduleKernel?.takeIf { ksu.installed }?.let { k ->
                    Spacer(Modifier.height(4.dp))
                    Text("kernel do módulo: $k", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim, maxLines = 2)
                }
                Spacer(Modifier.height(10.dp))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    GlassMiniButton(
                        if (ksu?.installed == true) "Atualizar módulo" else "Instalar módulo",
                        pal.accent,
                        enabled = hw && curveUsable(state),
                        onClick = vm::installKsuModule
                    )
                    if (ksu?.installed == true && ksu.bootBlocked) {
                        GlassMiniButton("Zerar falhas", pal.inkPrimary, enabled = hw, onClick = vm::resetKsuFailures)
                    }
                }
            }
        }
        item {
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Text("CURVA.TXT", style = CardTitleStyle, color = pal.accent2)
                Spacer(Modifier.height(6.dp))
                SpecRow("Origem", state.curvaSource?.label ?: "-")
                Spacer(Modifier.height(6.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text("Apagar a curva medida", fontSize = 13.sp, color = pal.inkPrimary, modifier = Modifier.weight(1f))
                    GlassMiniButton("Apagar", pal.danger, enabled = hw && state.curvaSource?.origin != CurvaOrigin.MISSING) { confirmDeleteCurva = true }
                }
            }
        }
        val ksuLog = ksu?.logTail?.takeIf { it.isNotBlank() }
        if (ksuLog != null) {
            item {
                FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                    Text("APLICACAO.LOG (BOOT)", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
                    Spacer(Modifier.height(4.dp))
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
