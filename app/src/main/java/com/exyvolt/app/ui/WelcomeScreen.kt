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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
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
    val unsupported = report?.unsupportedReasonUi?.resolve()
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
                    Text(stringResource(R.string.welcome_title), fontSize = 21.sp, fontWeight = FontWeight.SemiBold, color = pal.inkPrimary)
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
                    title = stringResource(R.string.welcome_check_root),
                    status = when {
                        state.rootGranted -> stringResource(R.string.welcome_status_ok)
                        state.rootWatching -> stringResource(R.string.welcome_status_waiting)
                        else -> stringResource(R.string.welcome_status_pending)
                    },
                    ok = state.rootGranted
                )
                if (!state.rootGranted) {
                    Text(
                        when {
                            manager != null && !manager.grantsInManager -> stringResource(R.string.welcome_root_hint_popup, manager.name)
                            manager != null -> stringResource(R.string.welcome_root_hint_manager, manager.name)
                            else -> stringResource(R.string.welcome_root_hint_generic)
                        },
                        fontSize = 11.5.sp,
                        lineHeight = 15.sp,
                        color = pal.inkMuted
                    )
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassMiniButton(
                            stringResource(if (manager != null && !manager.grantsInManager) R.string.action_grant else R.string.welcome_action_check_now),
                            pal.accent,
                            enabled = !state.busy,
                            onClick = vm::requestRootFromWelcome
                        )
                        if (manager != null) {
                            GlassMiniButton(stringResource(R.string.welcome_action_open_manager, manager.name), pal.warn) {
                                val intent = ctx.packageManager.getLaunchIntentForPackage(manager.pkg)
                                val opened = intent != null && runCatching { ctx.startActivity(intent) }.isSuccess
                                if (!opened) vm.showError(ctx.getString(R.string.welcome_err_open_manager, manager.name))
                            }
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))

                // 2 · Modules adapted for the running kernel
                CheckLine(
                    n = 2,
                    title = stringResource(R.string.welcome_check_modules),
                    status = when {
                        unsupported != null -> stringResource(R.string.welcome_status_unsupported)
                        step is WelcomeStep.Adapting -> stringResource(R.string.welcome_status_adapting)
                        else -> "${state.adaptedCount}/${state.totalModules}"
                    },
                    ok = modsOk && unsupported == null
                )
                Spacer(Modifier.height(8.dp))

                // 3 · Kernel loads and unloads each module (read-only)
                val stepStatus = when (step) {
                    null, is WelcomeStep.Adapting -> null
                    is WelcomeStep.Preparing -> stringResource(R.string.welcome_step_preparing).lowercase()
                    is WelcomeStep.Testing -> stringResource(R.string.welcome_step_testing).lowercase()
                    is WelcomeStep.Unloading -> stringResource(R.string.welcome_step_unloading, step.modules.joinToString(", ")).lowercase()
                }
                CheckLine(
                    n = 3,
                    title = stringResource(R.string.welcome_check_kernel_test),
                    status = when {
                        stepStatus != null -> stepStatus
                        state.modulesVerified -> stringResource(R.string.welcome_status_accepted)
                        rejected.isNotEmpty() -> stringResource(R.string.welcome_status_rejected)
                        skipped.isNotEmpty() -> stringResource(R.string.welcome_status_incomplete)
                        state.testInterrupted -> stringResource(R.string.welcome_status_interrupted)
                        else -> stringResource(R.string.welcome_status_pending)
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
                    Text(stringResource(R.string.welcome_blocked_title), style = CardTitleStyle, color = pal.warn)
                    Spacer(Modifier.height(4.dp))
                    val why = when {
                        unsupported != null -> stringResource(R.string.welcome_blocked_unsupported, unsupported)
                        rejected.isNotEmpty() -> stringResource(
                            R.string.welcome_blocked_rejected,
                            rejected.joinToString(", ") { it.module },
                            rejected.first().detailUi.resolve()
                        )
                        skipped.isNotEmpty() && state.legacyGpuModules.isNotEmpty() ->
                            stringResource(R.string.welcome_blocked_legacy, state.legacyGpuModules.joinToString(", "))
                        skipped.isNotEmpty() -> skipped.map { "${it.module}: ${it.detailUi.resolve()}." }.joinToString(" ")
                        state.testInterrupted -> {
                            val modSuffix = state.testInterruptedModule?.let { stringResource(R.string.welcome_blocked_interrupted_mod, it) }.orEmpty()
                            stringResource(R.string.welcome_blocked_interrupted, modSuffix)
                        }
                        else -> stringResource(R.string.welcome_blocked_adapt_failed, report?.let { ": " + it.summaryUi().resolve() } ?: ".")
                    }
                    Text(why, fontSize = 12.sp, lineHeight = 16.sp, color = pal.inkPrimary)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.welcome_support_hint),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = pal.inkMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassMiniButton(stringResource(R.string.welcome_btn_support_log), pal.accent2, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
                        if (skipped.isNotEmpty() && state.legacyGpuModules.isNotEmpty()) {
                            GlassMiniButton(stringResource(R.string.welcome_btn_unload_retest), pal.warn, enabled = !state.busy && state.rootGranted, onClick = vm::unloadLegacyAndRetest)
                        }
                        if (unsupported == null) {
                            GlassMiniButton(
                                stringResource(if (state.testInterrupted) R.string.welcome_btn_test_again else R.string.welcome_btn_try_again),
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
                    Text(stringResource(R.string.welcome_validation_title, chip.uppercase()), style = CardTitleStyle, color = pal.accent2)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        stringResource(R.string.welcome_validation_body),
                        fontSize = 12.sp,
                        lineHeight = 16.sp,
                        color = pal.inkPrimary
                    )
                    Spacer(Modifier.height(6.dp))
                    tests.forEach { t ->
                        // Loaded and read (checkmark); te_curve table validation may still flag (!).
                        val mark = if (t.module == "te_curve" && t.params.isNotEmpty() && !ModuleOutput.curveValidated(t.params)) "!" else "✓"
                        Text(
                            "$mark ${t.module.removePrefix("te_")}: ${(t.summaryUi ?: t.detailUi).resolve()}",
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.5.sp,
                            lineHeight = 14.sp,
                            color = pal.inkMuted
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(
                        stringResource(R.string.welcome_validation_hint),
                        fontSize = 11.sp,
                        lineHeight = 15.sp,
                        color = pal.inkMuted
                    )
                    Spacer(Modifier.height(8.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        GlassMiniButton(stringResource(R.string.welcome_btn_support_log), pal.accent2, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
                        GlassMiniButton(stringResource(R.string.welcome_btn_test_again), pal.accent, enabled = !state.busy && state.rootGranted, onClick = vm::runWelcomeAutoAdapt)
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
                    text = stringResource(
                        when {
                            state.canEnterApp -> R.string.welcome_cta_enter
                            state.onboardingFromSettings -> R.string.welcome_cta_back
                            blocked -> R.string.welcome_cta_blocked
                            validation -> R.string.welcome_cta_validation
                            else -> R.string.welcome_cta_waiting
                        }
                    ),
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
    val shareSubject = stringResource(R.string.support_share_subject)
    val shareChooser = stringResource(R.string.support_share_chooser)
    AlertDialog(
        containerColor = pal.surfaceCore,
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.support_dialog_title), fontWeight = FontWeight.SemiBold, color = pal.inkPrimary) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    result.path?.let { stringResource(R.string.support_dialog_saved, it) }
                        ?: stringResource(R.string.support_dialog_not_saved, result.saveError ?: stringResource(R.string.support_dialog_error_fallback)),
                    fontSize = 12.5.sp,
                    color = if (result.path != null) pal.accent2 else pal.warn
                )
                Text(
                    stringResource(R.string.support_dialog_meta, result.text.lines().size),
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
                        putExtra(Intent.EXTRA_SUBJECT, shareSubject)
                        putExtra(Intent.EXTRA_TEXT, result.text.take(400_000))
                    }
                    runCatching { ctx.startActivity(Intent.createChooser(send, shareChooser)) }
                }) { Text(stringResource(R.string.action_share), color = pal.accent2, fontWeight = FontWeight.Bold) }
                TextButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText(shareSubject, result.text))
                }) { Text(stringResource(R.string.action_copy), color = pal.accent) }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close), color = pal.inkMuted) }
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
