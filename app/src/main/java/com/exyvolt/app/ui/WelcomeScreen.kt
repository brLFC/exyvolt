package com.exyvolt.app.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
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
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.core.ExynosChips
import com.exyvolt.app.core.KernelRepository.KernelModuleTest
import com.exyvolt.app.core.ModuleOutput
import com.exyvolt.app.ui.theme.LocalExyPalette

/**
 * Onboarding gate: three checks (root, adapted modules, kernel load test). Entry unlocks only when
 * all three succeed; blocked devices can generate a support log directly here. For module sets in
 * validation stage, tests are read-only and stop at the summary and support log export.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun WelcomeOnboardingScreen(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val ctx = LocalContext.current
    // Installed root manager (requires manifest <queries> visibility on Android 11+).
    val manager = remember { ROOT_MANAGERS.firstOrNull { ctx.packageManager.getLaunchIntentForPackage(it.pkg) != null } }
    val report = state.adaptReport
    val unsupported = report?.unsupportedReason
    val modsOk = state.adaptedCount >= state.totalModules
    val tests = state.kernelTest
    val rejected = tests.orEmpty().filter { it.status == KernelModuleTest.Status.REJECTED }
    val skipped = tests.orEmpty().filter { it.status == KernelModuleTest.Status.SKIPPED }
    val step = state.welcomeStep
    val adaptFailed = state.rootGranted && step == null && report != null && unsupported == null && !modsOk
    val blocked = unsupported != null || rejected.isNotEmpty() || skipped.isNotEmpty() || state.testInterrupted || adaptFailed
    val validation = state.validationOnly && unsupported == null
    val chip = ExynosChips.label(report?.soc)

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 18.dp)
            .dryIceFadeEdges(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 28.dp, bottom = 28.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                PixelGlacierGlyph(modifier = Modifier.size(32.dp), tint = pal.accent, centerTint = pal.accent2)
                Column {
                    Text("EXYVOLT", fontFamily = FontFamily.Monospace, fontSize = 11.sp, letterSpacing = 2.4.sp, color = pal.accent2)
                    Text("Olá! Vamos começar", fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = pal.inkPrimary)
                }
            }
        }
        item {
            Box(modifier = Modifier.fillMaxWidth().height(3.dp)) {
                if (state.busy || state.supportLogBusy) ActivityBar(color = pal.accent)
            }
        }
        state.error?.let { err -> item { FrostedToast(err, pal.danger, vm::clearError) } }

        item {
            FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = state.canEnterApp) {
                // 1 · Root
                CheckLine(
                    n = 1,
                    title = "Acesso root",
                    status = when {
                        state.rootGranted -> "ok"
                        state.rootWatching -> "aguardando"
                        else -> "pendente"
                    },
                    ok = state.rootGranted
                )
                if (!state.rootGranted) {
                    Text(
                        when {
                            manager != null && !manager.grantsInManager -> "Toque em Conceder e aceite o pedido do ${manager.name}."
                            manager != null -> "Libere o ExyVolt em ${manager.name} › Superusuário e volte: o app detecta sozinho."
                            else -> "Libere o ExyVolt no seu gerenciador root e volte: o app detecta sozinho."
                        },
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        color = pal.inkMuted
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassMiniButton(
                            if (manager != null && !manager.grantsInManager) "Conceder" else "Verificar agora",
                            pal.accent,
                            enabled = !state.busy,
                            onClick = vm::requestRootFromWelcome
                        )
                        if (manager != null) {
                            GlassMiniButton("Abrir ${manager.name}", pal.warn) {
                                val intent = ctx.packageManager.getLaunchIntentForPackage(manager.pkg)
                                val opened = intent != null && runCatching { ctx.startActivity(intent) }.isSuccess
                                if (!opened) vm.showError("Não consegui abrir o ${manager.name}. Abra-o e libere o ExyVolt em Superusuário.")
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                // 2 · Modules adapted for the running kernel
                CheckLine(
                    n = 2,
                    title = "Módulos",
                    status = when {
                        unsupported != null -> "sem suporte"
                        step == "Adaptando módulos" -> "adaptando"
                        else -> "${state.adaptedCount}/${state.totalModules}"
                    },
                    ok = modsOk && unsupported == null
                )
                Spacer(Modifier.height(8.dp))

                // 3 · Kernel loads and unloads each module (read-only)
                CheckLine(
                    n = 3,
                    title = "Teste no kernel",
                    status = when {
                        step != null && step != "Adaptando módulos" -> step.lowercase()
                        state.modulesVerified -> "aceito"
                        rejected.isNotEmpty() -> "recusado"
                        skipped.isNotEmpty() -> "incompleto"
                        state.testInterrupted -> "interrompido"
                        else -> "pendente"
                    },
                    ok = state.modulesVerified
                )
                if (tests != null) {
                    Text(
                        tests.joinToString("  ") { r ->
                            val mark = when (r.status) {
                                KernelModuleTest.Status.ACCEPTED, KernelModuleTest.Status.IN_USE -> "✓"
                                KernelModuleTest.Status.REJECTED -> "✗"
                                KernelModuleTest.Status.SKIPPED -> "–"
                            }
                            "$mark ${r.module.removePrefix("te_")}"
                        },
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = if (state.modulesVerified) pal.accent2 else pal.inkMuted,
                        modifier = Modifier.padding(start = 22.dp)
                    )
                }
            }
        }

        if (blocked) {
            item {
                FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                    Text("APARELHO AINDA NÃO LIBERADO", style = CardTitleStyle, color = pal.warn)
                    Spacer(Modifier.height(4.dp))
                    val why = when {
                        unsupported != null -> "Sem conjunto de módulos para este chip ou kernel: $unsupported."
                        rejected.isNotEmpty() -> "O kernel recusou ${rejected.joinToString(", ") { it.module }}: ${rejected.first().detail}"
                        skipped.isNotEmpty() && state.legacyGpuModules.isNotEmpty() ->
                            "${state.legacyGpuModules.joinToString(", ")} (outra ferramenta) está carregado e impede o teste do te_curve e do te_gguard."
                        skipped.isNotEmpty() -> skipped.joinToString(" ") { "${it.module}: ${it.detail}." }
                        state.testInterrupted ->
                            "O último teste não terminou${state.testInterruptedModule?.let { " (na carga do $it)" }.orEmpty()}: " +
                                "o aparelho reiniciou ou o app fechou no meio. Gere o log antes de testar de novo."
                        else -> "O Auto-Adapt não preparou todos os módulos${report?.let { ": " + it.summary() } ?: "."}"
                    }
                    Text(why, fontSize = 12.sp, lineHeight = 16.sp, color = pal.inkPrimary)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "O log de suporte junta chip, kernel e o que os módulos precisam, sem dados pessoais. Envie para o desenvolvedor.",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = pal.inkMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassMiniButton("Gerar log de suporte", pal.accent2, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
                        if (skipped.isNotEmpty() && state.legacyGpuModules.isNotEmpty()) {
                            GlassMiniButton("Descarregar e testar", pal.warn, enabled = !state.busy && state.rootGranted, onClick = vm::unloadLegacyAndRetest)
                        }
                        if (unsupported == null) {
                            GlassMiniButton(
                                if (state.testInterrupted) "Testar de novo" else "Tentar de novo",
                                pal.accent,
                                enabled = !state.busy && state.rootGranted,
                                onClick = vm::runWelcomeAutoAdapt
                            )
                        }
                    }
                }
            }
        }

        if (validation && tests != null && !blocked) {
            item {
                FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = true) {
                    Text("VALIDAÇÃO DO ${chip.uppercase()}", style = CardTitleStyle, color = pal.accent2)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Os módulos deste chip são novos. Nesta versão eles só leem: a tabela de tensões, os grupos ASV " +
                            "e a guarda da GPU, sem gravar nada. O resto do app abre depois que o desenvolvedor conferir o log.",
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = pal.inkPrimary
                    )
                    Spacer(Modifier.height(6.dp))
                    tests.forEach { t ->
                        // Loaded and read (checkmark); te_curve table validation may still flag (!).
                        val mark = if (t.module == "te_curve" && t.params.isNotEmpty() && !ModuleOutput.curveValidated(t.params)) "!" else "✓"
                        Text(
                            "$mark ${t.module.removePrefix("te_")}: ${t.summary ?: t.detail}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = pal.inkMuted
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "Gere o log de suporte e envie para o desenvolvedor: ele já leva o que os módulos leram, sem dados pessoais.",
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = pal.inkMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassMiniButton("Gerar log de suporte", pal.accent2, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
                        GlassMiniButton("Testar de novo", pal.accent, enabled = !state.busy && state.rootGranted, onClick = vm::runWelcomeAutoAdapt)
                    }
                }
            }
        }

        item {
            val enabled = state.canEnterApp || state.onboardingFromSettings
            FrostedSurface(
                modifier = Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.5f),
                highlighted = state.canEnterApp,
                onClick = if (enabled) vm::completeOnboarding else null
            ) {
                Text(
                    text = when {
                        state.canEnterApp -> "ENTRAR"
                        state.onboardingFromSettings -> "VOLTAR"
                        blocked -> "ENTRADA BLOQUEADA"
                        validation -> "SÓ VALIDAÇÃO NESTE CHIP"
                        else -> "AGUARDANDO AS CHECAGENS"
                    },
                    modifier = Modifier.fillMaxWidth(),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.4.sp,
                    color = if (state.canEnterApp) pal.accent2 else pal.inkMuted
                )
            }
        }
    }
}

@Composable
private fun CheckLine(n: Int, title: String, status: String, ok: Boolean) {
    val pal = LocalExyPalette.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(if (ok) "✓" else "$n", modifier = Modifier.width(22.dp), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = if (ok) pal.accent2 else pal.inkMuted)
        Text(title, modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold, fontSize = 14.sp, color = pal.inkPrimary)
        Text(status.uppercase(), fontFamily = FontFamily.Monospace, fontSize = 10.sp, fontWeight = FontWeight.Bold, color = if (ok) pal.accent2 else pal.warn)
    }
}

/** Generated support log dialog: shows output path plus share and copy actions. */
@Composable
internal fun SupportLogDialog(result: SupportLogResult, onDismiss: () -> Unit) {
    val pal = LocalExyPalette.current
    val ctx = LocalContext.current
    AlertDialog(
        containerColor = pal.surfaceCore,
        onDismissRequest = onDismiss,
        title = { Text("Log de suporte", fontWeight = FontWeight.SemiBold, color = pal.inkPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    result.path?.let { "Salvo em $it" } ?: "Não foi salvo em Download (${result.saveError ?: "erro"}). Compartilhe ou copie o texto.",
                    fontSize = 12.5.sp,
                    color = if (result.path != null) pal.accent2 else pal.warn
                )
                Text(
                    "${result.text.lines().size} linhas · sem número de série, IMEI, contas ou id único do chip.",
                    fontSize = 11.5.sp,
                    color = pal.inkMuted
                )
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "ExyVolt · log de suporte")
                        putExtra(Intent.EXTRA_TEXT, result.text.take(400_000))
                    }
                    runCatching { ctx.startActivity(Intent.createChooser(send, "Enviar log de suporte")) }
                }) { Text("COMPARTILHAR", color = pal.accent2, fontWeight = FontWeight.Bold) }
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("ExyVolt · log de suporte", result.text))
                }) { Text("COPIAR", color = pal.accent) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("FECHAR", color = pal.inkMuted) }
        }
    )
}

/** Known root manager app. [grantsInManager] = user grants access inside the manager UI (no su pop-up). */
internal data class RootManagerApp(val pkg: String, val name: String, val grantsInManager: Boolean)

internal val ROOT_MANAGERS = listOf(
    RootManagerApp("com.rifsxd.ksunext", "KernelSU Next", true),
    RootManagerApp("me.weishu.kernelsu", "KernelSU", true),
    RootManagerApp("com.sukisu.ultra", "SukiSU Ultra", true),
    RootManagerApp("me.bmax.apatch", "APatch", true),
    RootManagerApp("com.topjohnwu.magisk", "Magisk", false),
    RootManagerApp("io.github.huskydg.magisk", "Kitsune Mask", false),
    RootManagerApp("io.github.vvb2060.magisk", "Magisk Alpha", false)
)
