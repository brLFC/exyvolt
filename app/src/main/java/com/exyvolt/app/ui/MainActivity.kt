package com.exyvolt.app.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.exyvolt.app.R
import com.exyvolt.app.ui.theme.ExyVoltTheme
import com.exyvolt.app.ui.theme.LocalExyPalette

class MainActivity : ComponentActivity() {
    private val vm: KernelViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val state by vm.ui.collectAsStateWithLifecycle()
            val finish = state.appearance.finish(androidx.compose.foundation.isSystemInDarkTheme())
            DisposableEffect(finish) {
                val light = finish == com.exyvolt.app.core.InstrumentFinish.LIGHT
                val bars = androidx.core.view.WindowCompat.getInsetsController(window, window.decorView)
                bars.isAppearanceLightStatusBars = light
                bars.isAppearanceLightNavigationBars = light
                window.isNavigationBarContrastEnforced = false
                onDispose { }
            }
            ExyVoltTheme(finish) {
                ExyVoltApp(state = state, vm = vm)
            }
        }
    }

    // Telemetry (one pooled root call every 2.5 s) runs only while the app is visible.
    override fun onStart() {
        super.onStart()
        vm.onUiStarted()
    }

    override fun onStop() {
        vm.onUiStopped()
        super.onStop()
    }
}

@Composable
fun ExyVoltApp(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val ctx = LocalContext.current

    LaunchedEffect(vm, ctx) {
        vm.shareEvents.collect { payload ->
            if (!ShareFiles.launchShareSheet(ctx, payload)) {
                vm.reportShareFailure()
            }
        }
    }

    // Back button: closes Settings, returns to Dashboard from other tabs, or exits on Dashboard.
    BackHandler(enabled = !state.showOnboarding && (state.showSettings || state.tab != MainTab.DASHBOARD)) {
        if (state.showSettings) vm.closeSettings() else vm.selectTab(MainTab.DASHBOARD)
    }
    // Welcome reopened from Settings: Back returns to the main app.
    BackHandler(enabled = state.showOnboarding && state.onboardingFromSettings) {
        vm.completeOnboarding()
    }
    // While editing Dashboard layout, Back exits edit mode.
    BackHandler(enabled = !state.showOnboarding && !state.showSettings && state.tab == MainTab.DASHBOARD && state.dashEditing) {
        vm.toggleDashEdit()
    }

    // Auto-Sweep, Silicon DNA, Efficiency Map, calibration, and 15s confirmation must keep the display awake.
    val keepAwake = state.sweep.running || state.dna.running || state.effMap.running || state.powerCalState.running || state.pendingConfirm != null
    val hostView = LocalView.current
    DisposableEffect(keepAwake) {
        hostView.keepScreenOn = keepAwake
        onDispose { hostView.keepScreenOn = false }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(pal.bgMid)
    ) {
        if (state.showOnboarding) {
            WelcomeOnboardingScreen(state = state, vm = vm)
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .statusBarsPadding()
                    .navigationBarsPadding()
                    .padding(horizontal = 12.dp)
            ) {
                Spacer(Modifier.height(10.dp))
                val onDashboard = !state.showSettings && state.tab == MainTab.DASHBOARD
                InstrumentHeader(
                    title = when {
                        state.showSettings -> stringResource(R.string.header_settings)
                        onDashboard -> "EXYVOLT"
                        else -> stringResource(state.tab.labelRes)
                    },
                    showStage = onDashboard,
                    inSettings = state.showSettings,
                    onToggleSettings = vm::toggleSettings,
                    editing = if (onDashboard) state.dashEditing else null,
                    onToggleEdit = vm::toggleDashEdit
                )
                Spacer(Modifier.height(6.dp))

                if (!state.showSettings) {
                    InstrumentTabs(state.tab, vm::selectTab, when {
                        state.sweep.running || state.dna.running || state.effMap.running -> MainTab.SWEEP
                        state.powerCalState.running -> MainTab.DIAGNOSTICS
                        else -> null
                    })
                } else RegistrationScale()

                // Fixed height slot so the activity bar never shifts layout between operations.
                Box(modifier = Modifier.fillMaxWidth().height(3.dp)) {
                    if (state.busy) ActivityBar(color = pal.accent)
                }
                Spacer(Modifier.height(5.dp))

                if (state.rootChecked && !state.rootGranted) {
                    NoRootBanner(busy = state.busy, onRetry = vm::requestRootFromWelcome)
                    Spacer(Modifier.height(6.dp))
                }

                // Errors stay visible until dismissed; successes auto-dismiss after a short delay.
                state.error?.let {
                    StatusNotice(it, pal.danger, vm::clearError)
                    Spacer(Modifier.height(6.dp))
                }

                Box(modifier = Modifier.weight(1f)) {
                    val screens = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                    AnimatedContent(
                        targetState = state.tab.takeUnless { state.showSettings },
                        transitionSpec = {
                            fadeIn(tween(145, delayMillis = 40, easing = FastOutSlowInEasing)) togetherWith
                                fadeOut(tween(90))
                        },
                        label = "mainTabAnim"
                    ) { tab ->
                        screens.SaveableStateProvider(tab?.name ?: "settings") {
                            when (tab) {
                                null -> SettingsOverlayScreen(state, vm)
                                MainTab.DASHBOARD -> InstrumentDashboard(state, vm)
                                MainTab.PROFILES -> ProfilesScreen(state, vm)
                                MainTab.SWEEP -> InstrumentSweep(state, vm)
                                MainTab.DIAGNOSTICS -> InstrumentDiagnostics(state, vm)
                                MainTab.SYSTEM -> GovernorClockManagerPane(state, vm)
                            }
                        }
                    }
                    SuccessToast(
                        message = state.message,
                        onDismiss = vm::clearMessage,
                        modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp)
                    )
                }


            }
        }
    }

    state.pendingConfirm?.let { pending ->
        AlertDialog(
            containerColor = pal.surfaceCore,
            onDismissRequest = {},
            title = { Text(pending.title, fontWeight = FontWeight.SemiBold, color = pal.inkPrimary) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(pending.detail, fontSize = 15.sp, lineHeight = 21.sp, color = pal.inkMuted)
                    PixelProgressBar(progress = pending.secondsLeft / 15f, color = pal.warn)
                    Text(
                        text = stringResource(R.string.confirm_auto_revert, pending.secondsLeft),
                        color = pal.warn,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = vm::acceptPendingConfirm) {
                    Text(stringResource(R.string.confirm_keep), color = pal.accent, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = vm::revertPendingNow) {
                    Text(stringResource(R.string.confirm_revert), color = pal.danger)
                }
            }
        )
    }

    state.supportLog?.let { SupportLogDialog(it, vm::shareSupportLog, vm::dismissSupportLog) }
}
