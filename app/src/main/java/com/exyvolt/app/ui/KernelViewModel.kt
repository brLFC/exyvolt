package com.exyvolt.app.ui

import com.exyvolt.app.core.ProfileSession
import com.exyvolt.app.core.Appearance
import android.content.res.Configuration
import android.app.Application
import android.content.Context
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.exyvolt.app.BuildConfig
import com.exyvolt.app.R
import com.exyvolt.app.core.AdaptReport
import com.exyvolt.app.core.AutoSweepEngine
import com.exyvolt.app.core.AutoSweepProgress
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.ClockDomainCaps
import com.exyvolt.app.core.BatteryDetails
import com.exyvolt.app.core.BatteryMath
import com.exyvolt.app.core.CoreText
import com.exyvolt.app.core.CurvaOrigin
import com.exyvolt.app.core.CurvaPoint
import com.exyvolt.app.core.CurvaSource
import com.exyvolt.app.core.EfficiencyMapState
import com.exyvolt.app.core.FuelGaugeProbe
import com.exyvolt.app.core.FvPoint
import com.exyvolt.app.core.FvmapMath
import com.exyvolt.app.core.SocAttribution
import com.exyvolt.app.core.GpuGovernorInfo
import com.exyvolt.app.core.HardwareSpec
import com.exyvolt.app.core.KernelRepository
import com.exyvolt.app.core.KsuModuleStatus
import com.exyvolt.app.core.LatestByKey
import com.exyvolt.app.core.ModuleEngine
import com.exyvolt.app.core.PowerBreakdown
import com.exyvolt.app.core.PowerCoeffs
import com.exyvolt.app.core.PowerCounters
import com.exyvolt.app.core.PowerHistory
import com.exyvolt.app.core.PowerHistoryPoint
import com.exyvolt.app.core.PowerCal
import com.exyvolt.app.core.PowerCalState
import com.exyvolt.app.core.PowerCalibration
import com.exyvolt.app.core.PowerCalibrationEngine
import com.exyvolt.app.core.PowerMath
import com.exyvolt.app.core.ProbePolicy
import com.exyvolt.app.core.RailReading
import com.exyvolt.app.core.ShareFileNames
import com.exyvolt.app.core.SiliconDnaEngine
import com.exyvolt.app.core.SiliconDnaState
import com.exyvolt.app.core.SiliconReport
import com.exyvolt.app.core.SupportLog
import com.exyvolt.app.core.SweepCrash
import com.exyvolt.app.core.TelemetrySnapshot
import com.exyvolt.app.core.TuningProfile
import com.exyvolt.app.core.TuningProfileStore
import com.exyvolt.app.core.runSuspendCatching
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Order here defines the top selector order. */
enum class MainTab(@StringRes val labelRes: Int) {
    DASHBOARD(R.string.tab_dashboard),
    PROFILES(R.string.subtab_profiles),
    SWEEP(R.string.tab_sweep),
    DIAGNOSTICS(R.string.tab_diagnostics),
    SYSTEM(R.string.tab_system)
}

/** GPU tests and point-by-point editing. */
enum class SweepSubTab(@StringRes val labelRes: Int) {
    AUTO(R.string.subtab_auto_sweep),
    ADVANCED(R.string.subtab_advanced)
}

enum class DiagSubTab(@StringRes val labelRes: Int) {
    POWER(R.string.subtab_power),
    SILICON(R.string.subtab_silicon)
}

/** Automatic check step currently running on the Welcome onboarding gate. */
@Immutable
sealed interface WelcomeStep {
    data object Preparing : WelcomeStep
    data object Adapting : WelcomeStep
    data object Testing : WelcomeStep
    data class Unloading(val modules: List<String>) : WelcomeStep
}

@Immutable
data class PendingVoltageConfirm(
    val title: String,
    val detail: String,
    val secondsLeft: Int
)

/** Generated support log: [path] = copy in /sdcard/Download/ExyVolt (null if not saved). */
@Immutable
data class SupportLogResult(
    val text: String,
    val path: String?,
    val saveError: String?,
    val fileName: String
)

/** High-frequency (~1.0 s) power & sparkline slice separated from [KernelUiState] to avoid full-tree recomposition. */
@Immutable
data class LivePowerState(
    val breakdown: PowerBreakdown? = null,
    val history: List<PowerHistoryPoint> = emptyList()
)

@Immutable
data class KernelUiState(
    val appearance: Appearance = Appearance.SYSTEM,
    val showOnboarding: Boolean = true,
    val showSettings: Boolean = false,
    /** Welcome screen reopened from Settings (Back returns to the app instead of exiting). */
    val onboardingFromSettings: Boolean = false,
    val currentKernel: String = "",
    val rootGranted: Boolean = false,
    val rootChecked: Boolean = false,
    /** Welcome screen waiting for root: polls automatically until granted. */
    val rootWatching: Boolean = false,
    val adaptedCount: Int = 0,
    val totalModules: Int = ModuleEngine.ALL_MODULES.size,
    val adaptSummary: String? = null,
    /** Report from the latest Auto-Adapt run (kernel, KMI, bundle, origin of each CRC, modules). */
    val adaptReport: AdaptReport? = null,
    /** Result of the latest "Test in kernel" run (load and unload of each module). */
    val kernelTest: List<KernelRepository.KernelModuleTest>? = null,
    val tab: MainTab = MainTab.DASHBOARD,
    val sweepSubTab: SweepSubTab = SweepSubTab.AUTO,
    val diagSubTab: DiagSubTab = DiagSubTab.POWER,
    val telemetry: TelemetrySnapshot? = null,
    val fvmapPoints: List<FvPoint> = emptyList(),
    val fvmapStatus: String = "",
    /** Cached stock G3D table from the last read (Dashboard draws it without touching the kernel). */
    val factoryG3d: List<FvPoint> = emptyList(),
    val curvaPoints: List<CurvaPoint> = emptyList(),
    val curvaSource: CurvaSource? = null,
    val manualDomain: String = "G3D",
    val manualDeltas: Map<String, List<Int>> = emptyMap(),
    val rails: List<RailReading> = emptyList(),
    /** Battery details (X-Ray › Power); null = not read yet. */
    val battery: BatteryDetails? = null,
    /** Silicon quality (X-Ray › Silicon); null = not read yet. */
    val silicon: SiliconReport? = null,
    val siliconError: String? = null,
    val ksuStatus: KsuModuleStatus? = null,
    val clockDomains: List<ClockDomainCaps> = emptyList(),
    /** sgpu governor state (System › GPU). */
    val gpuGov: GpuGovernorInfo? = null,
    val selectedClockDomain: String = "G3D",
    val sweep: AutoSweepProgress = AutoSweepProgress(),
    val dna: SiliconDnaState = SiliconDnaState(),
    /** Multi-clock Silicon DNA Efficiency Map (Low / Mid / High clocks). */
    val effMap: EfficiencyMapState = EfficiencyMapState(),
    /** Saved named tuning profiles scoped to this SoC. */
    val tuningProfiles: List<TuningProfile> = emptyList(),
    /** Selected GPU clock (kHz) for Silicon DNA; null = Auto (highest dynamic saving in safe band). */
    val selectedDnaKhz: Int? = null,
    /** Power model calibration state against the battery and its saved factors. */
    val powerCalState: PowerCalState = PowerCalState(),
    val powerCal: PowerCal? = null,
    val busy: Boolean = false,
    val message: String? = null,
    val error: String? = null,
    val pendingConfirm: PendingVoltageConfirm? = null,
    /** SIOP is disabled in the file, but the running SDHMS started before it (only takes effect after restart). */
    val siopPending: Boolean = false,
    /** Dashboard cards in user-selected order. */
    val dashCards: List<DashCard> = DashCard.DEFAULT,
    val dashEditing: Boolean = false,
    /** All modules passed the kernel load/unload test (for this kernel and app version). */
    val modulesVerified: Boolean = false,
    /** Welcome screen: automatic step currently running (Preparing, Adapting, Testing, Unloading). */
    val welcomeStep: WelcomeStep? = null,
    /** Third-party GPU modules currently loaded (prevent testing te_curve/te_gguard). */
    val legacyGpuModules: List<String> = emptyList(),
    val supportLog: SupportLogResult? = null,
    val supportLogBusy: Boolean = false,
    /** The previous kernel test did not finish (app died or device rebooted mid-test). */
    val testInterrupted: Boolean = false,
    /** Module being loaded when the interrupted test stopped (null = before the first load). */
    val testInterruptedModule: String? = null,
    /**
     * This chip's module bundle is still in validation: Welcome only tests the modules (read-only) and
     * builds the support log from their output; entry into the main app stays locked.
     */
    val validationOnly: Boolean = false,
    /** Whether this chip's bundle includes te_rail (PMIC voltage rails). */
    val railsAvailable: Boolean = true,
    /** Report from the last unfinished Auto-Sweep (reboot or app killed), until dismissed by the user. */
    val sweepInterruption: SweepCrash.Interruption? = null,
    /** Per-clock step caps (kHz -> step) recorded by reboots during Auto-Sweep. */
    val sweepCaps: Map<Int, Int> = emptyMap()
) {
    /** Can a hardware/kernel-mutating operation start right now? */
    val canMutateHardware: Boolean
        get() = rootGranted && !busy && !sweep.running && !dna.running && !effMap.running && !powerCalState.running && pendingConfirm == null

    /** Entry unlocked: root granted, modules adapted and accepted by the kernel, on a non-validation chip. */
    val canEnterApp: Boolean
        get() = rootGranted && adaptedCount >= totalModules && modulesVerified && !validationOnly
}

class KernelViewModel(application: Application) : AndroidViewModel(application) {
    init {
        // Allow root writes only inside this app's private directory (resolves /data/user/<id>/...).
        ProbePolicy.registerAppDir(application.filesDir.absolutePath)
    }

    private val moduleEngine = ModuleEngine(application.applicationContext)
    private val repo = KernelRepository(
        moduleEngine = moduleEngine,
        dataDir = File(application.filesDir, "exyvolt_data").absolutePath,
        cacheDir = application.filesDir
    )
    private val sweepEngine = AutoSweepEngine(application.applicationContext, repo, moduleEngine)
    private val dnaEngine = SiliconDnaEngine(application.applicationContext, repo)
    private val calEngine = PowerCalibrationEngine(application.applicationContext, repo)

    private val prefs = application.getSharedPreferences("exyvolt_prefs", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(KernelUiState(
        appearance = Appearance.entries.firstOrNull { it.name == prefs.getString("appearance", null) } ?: Appearance.SYSTEM
    ))

    fun selectAppearance(mode: Appearance) {
        prefs.edit().putString("appearance", mode.name).apply()
        _ui.update { it.copy(appearance = mode) }
    }

    private fun reportFinish() = _ui.value.appearance.finish(
        (getApplication<Application>().resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
    )
    val ui: StateFlow<KernelUiState> = _ui.asStateFlow()

    /** Isolated 1.0 s power breakdown + 60-sample sparkline ring buffer. */
    private val _livePower = MutableStateFlow(LivePowerState())
    val livePower: StateFlow<LivePowerState> = _livePower.asStateFlow()

    /** One-shot file sharing requests handled by the foreground Activity via Android's Sharesheet. */
    private val _shareEvents = Channel<SharePayload>(Channel.BUFFERED)
    internal val shareEvents = _shareEvents.receiveAsFlow()

    private fun str(@StringRes id: Int, vararg args: Any): String =
        if (args.isEmpty()) getApplication<Application>().getString(id)
        else getApplication<Application>().getString(id, *args)

    private fun resolve(text: CoreText): String = getApplication<Application>().resolve(text)

    private fun errMsg(exc: Throwable, @StringRes fallbackRes: Int): String =
        getApplication<Application>().resolveError(exc, fallbackRes)

    /** Serializes everything doing insmod/rmmod/sysfs writes: never two operations at the same time. */
    private val hwMutex = Mutex()

    /** Best-effort cleanup when ViewModel is cleared (viewModelScope is already cancelled by then). */
    private val cleanupScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var refreshJob: Job? = null
    private var confirmJob: Job? = null
    private var sweepJob: Job? = null
    private var dnaJob: Job? = null
    private var effMapJob: Job? = null
    private var calJob: Job? = null
    private var rootWatchJob: Job? = null
    private var uiVisible = false

    private var confirmDeadlineMs = 0L
    private var pendingRevert: (suspend () -> String)? = null
    private var pendingOnConfirm: (suspend () -> String?)? = null

    /** Last time battery was read with [BatteryMath.SLOW_KEYS] (elapsedRealtime). */
    private var batterySlowAt: Long? = null

    /** Last time pending SIOP state was checked (elapsedRealtime); null = check on next tick. */
    private var siopSyncAt: Long? = null

    // Per-block power model: coefficients, OPP tables, fuel-gauge probe, and live brightness-aware base.
    private var prevPower: PowerCounters? = null
    private var powerCoeffs: List<PowerCoeffs>? = null
    private var bootVolt: Map<String, List<Pair<Int, Int>>> = emptyMap()
    private var fgInfo: FuelGaugeProbe.Info? = null
    private val scaleTracker = PowerMath.ScaleTracker()
    private var powerSetupJob: Job? = null
    private val powerBaseTracker = SocAttribution.BaseTracker()

    /** Passing test is scoped to this kernel and app version (the .ko binaries ship in the APK). */
    private fun verifyKey(kernel: String = _ui.value.currentKernel) = "$kernel|${BuildConfig.VERSION_CODE}"

    init {
        val kernel = moduleEngine.currentKernelRelease()
        val (ready, total) = moduleEngine.adaptedCountForCurrentKernel()
        // On a chip in validation mode, the app never opens past Welcome even with a passing test.
        val validation = moduleEngine.validationOnly()
        val verified = !validation && prefs.getString(PREF_VERIFIED, null) == verifyKey(kernel) && ready >= total
        val interrupted = prefs.getString(PREF_TEST_RUNNING, null) != null
        _ui.update {
            it.copy(
                showOnboarding = !verified,
                currentKernel = kernel,
                adaptedCount = ready,
                totalModules = total,
                modulesVerified = verified,
                validationOnly = validation,
                railsAvailable = "te_rail" in moduleEngine.activeModules(),
                testInterrupted = interrupted,
                testInterruptedModule = if (interrupted) prefs.getString(PREF_TEST_MODULE, null) else null,
                factoryG3d = loadCachedFactoryG3d(),
                dashCards = DashLayout.decode(prefs.getString(DashLayout.PREF_KEY, null)),
                powerCal = PowerCalibration.decode(prefs.getString(PREF_POWER_CAL, null)),
                tuningProfiles = TuningProfileStore.loadForSoc(application.filesDir, ChipProfiles.current.soc)
            )
        }
        viewModelScope.launch {
            // Bundled .ko files changed (app update)? Old adapted copies were discarded.
            val modulesChanged = runSuspendCatching { moduleEngine.syncBundledModules() }.getOrDefault(false)
            val rootOk = runSuspendCatching { repo.requestRootDirect() }.getOrDefault(false)
            _ui.update { it.copy(rootGranted = rootOk, rootChecked = true) }
            if (rootOk) {
                // Crash recovery: ensure gpu_max_clock permissions are never left read-only after an abrupt kill.
                runSuspendCatching { repo.releaseGpuMaxClockIsolation() }
            }
            if (modulesChanged) {
                val report = if (rootOk) runSuspendCatching { moduleEngine.adaptAllForCurrentKernel() }.getOrNull() else null
                val (r, t) = moduleEngine.adaptedCountForCurrentKernel()
                _ui.update {
                    it.copy(
                        adaptedCount = r,
                        totalModules = t,
                        showOnboarding = it.showOnboarding || r < t,
                        modulesVerified = it.modulesVerified && r >= t,
                        adaptReport = report ?: it.adaptReport,
                        adaptSummary = report?.summaryUi()?.let(::resolve) ?: it.adaptSummary
                    )
                }
            }
            if (rootOk && !_ui.value.showOnboarding) loadStartupData()
            if (_ui.value.showOnboarding) {
                if (rootOk) continueWelcome() else startRootWatch()
            }
        }
    }

    // --- Screen lifecycle: telemetry only runs while the app is visible ---

    fun onUiStarted() {
        siopSyncAt = null
        uiVisible = true
        val s = _ui.value
        if (!s.showOnboarding) startAutoRefresh()
        // Returning from the root manager: check immediately without requiring another tap.
        if (s.showOnboarding && !s.rootGranted && s.rootChecked) startRootWatch()
    }

    fun onUiStopped() {
        uiVisible = false
        refreshJob?.cancel()
        refreshJob = null
        prevPower = null
        powerBaseTracker.reset()
        _livePower.update { it.copy(breakdown = null) }
        stopRootWatch()
    }

    private fun startAutoRefresh() {
        if (!uiVisible) return
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            while (isActive) {
                val s = _ui.value
                var nextDelayMs = IDLE_TICK_MS
                if (!s.showOnboarding && !s.busy && !s.sweep.running && !s.dna.running && !s.effMap.running && !s.powerCalState.running) {
                    val power = wantsPower(s)
                    if (power) ensurePowerModel()
                    val hadPrevPower = prevPower != null
                    // One root call per tick: clocks and detailed battery ride along when their screens are visible.
                    val battery = s.tab == MainTab.DIAGNOSTICS && s.diagSubTab == DiagSubTab.POWER && !s.showSettings
                    val now = SystemClock.elapsedRealtime()
                    val slow = battery && (s.battery == null || batterySlowAt.let { it == null || now - it >= BATTERY_SLOW_MS })
                    runSuspendCatching {
                        repo.readTick(
                            withPower = power,
                            withClocks = s.tab == MainTab.SYSTEM && !s.showSettings,
                            withBattery = battery,
                            batterySlow = slow,
                            fgPath = if (power) fgInfo?.path else null
                        )
                    }.onSuccess { t ->
                        if (slow && t.battery != null) batterySlowAt = now
                        publishTelemetry(t.telemetry, t.clockDomains, t.battery?.takeIf { slow }, t.battery?.takeUnless { slow })
                    }
                    if (siopVisible(s) && siopSyncAt.let { it == null || now - it >= SIOP_SYNC_MS }) syncSiopPending()
                    nextDelayMs = when {
                        // Fast bootstrap beat: first reading appears in <0.6 s instead of waiting 2.5–5 s.
                        power && (!hadPrevPower || powerCoeffs.isNullOrEmpty()) -> POWER_BOOTSTRAP_MS
                        power -> POWER_TICK_MS
                        else -> IDLE_TICK_MS
                    }
                    val elapsed = SystemClock.elapsedRealtime() - now
                    nextDelayMs = (nextDelayMs - elapsed).coerceAtLeast(100L)
                }
                delay(nextDelayMs)
            }
        }
    }

    fun refreshNow() {
        viewModelScope.launch {
            val power = wantsPower()
            runCatching { repo.readTelemetry(withPower = power, fgPath = if (power) fgInfo?.path else null) }
                .onSuccess(::publishTelemetry)
                .onFailure { exc -> if (exc !is CancellationException) _ui.update { it.copy(error = errMsg(exc, R.string.vm_err_telemetry)) } }
        }
    }

    // --- Per-block power ---

    /** The model only runs while a screen displaying it is open (counters add extra reads). */
    private fun wantsPower(s: KernelUiState = _ui.value): Boolean = s.rootGranted && !s.showSettings && !s.showOnboarding && (
        (s.tab == MainTab.DIAGNOSTICS && s.diagSubTab == DiagSubTab.POWER) ||
            (s.tab == MainTab.DASHBOARD && DashCard.POWER_BLOCKS in s.dashCards)
        )

    /** Reads device-tree power coefficients, fuel-gauge probe, and boot OPP voltage tables once. */
    private fun ensurePowerModel() {
        if (!powerCoeffs.isNullOrEmpty() || powerSetupJob?.isActive == true || !_ui.value.rootGranted) return
        powerSetupJob = viewModelScope.launch {
            fgInfo = runSuspendCatching { repo.probeFuelGauge() }.getOrNull()
            val coeffs = runSuspendCatching { repo.readPowerCoeffs() }.getOrDefault(emptyList())
            // debugfs is mounted and unmounted by the script: never run concurrently with another op.
            bootVolt = runSuspendCatching { hwMutex.withLock { repo.readBootVoltTables() } }.getOrDefault(emptyMap())
            powerCoeffs = coeffs
        }
    }

    /**
     * Publishes a telemetry sample and, once two consecutive samples exist, per-block power; [clocks] and
     * battery (when read in the same tick) are folded into the same state update: [battery] is full, while
     * [batteryFast] skips [BatteryMath.SLOW_KEYS] and CISD JSON dumps, preserving prior values.
     */
    private fun publishTelemetry(
        snap: TelemetrySnapshot,
        clocks: List<ClockDomainCaps>? = null,
        battery: BatteryDetails? = null,
        batteryFast: BatteryDetails? = null
    ) {
        val cur = snap.power
        val prev = prevPower
        prevPower = cur
        val coeffs = powerCoeffs
        val breakdown = if (cur != null && prev != null && !coeffs.isNullOrEmpty()) {
            val liveLsbMah = scaleTracker.observe(PowerMath.inferLiveLsbMah(prev, cur, fgInfo?.fgResistor))
            val (windowBatMw, powerSource) = PowerMath.windowBatteryPower(prev, cur, liveLsbMah)
            runCatching { PowerMath.breakdown(prev, cur, coeffs, bootVolt, windowBatMw, powerSource) }.getOrNull()
        } else {
            null
        }
        // Apply calibrated CPU factors, then run continuous conservation-of-energy MAP attribution.
        val calibrated = breakdown?.let { b -> _ui.value.powerCal?.let { PowerCalibration.apply(b, it.map) } ?: b }
        val shown = calibrated?.let { b ->
            SocAttribution.attribute(b, powerBaseTracker, ChipProfiles.current, _livePower.value.breakdown)
        }
        if (shown != null) {
            val pt = PowerHistory.fromBreakdown(shown, snap.thermalsC["G3D"], SystemClock.elapsedRealtime())
            _livePower.update { curLive ->
                curLive.copy(
                    breakdown = shown,
                    history = PowerHistory.append(curLive.history, pt)
                )
            }
        } else {
            _livePower.update { it.copy(breakdown = null) }
        }
        _ui.update {
            it.copy(
                telemetry = snap,
                clockDomains = clocks ?: it.clockDomains,
                battery = battery ?: batteryFast?.let { b -> BatteryMath.keepSlow(b, it.battery) } ?: it.battery
            )
        }
    }

    /** Lightweight Dashboard startup data: ensures curva.txt, loads the curve, and checks the boot module. */
    private fun loadStartupData() {
        viewModelScope.launch { recoverInterruptedCalibration() }
        viewModelScope.launch { recoverInterruptedSweep() }
        viewModelScope.launch {
            runSuspendCatching { repo.ensureDataDir() }
            reloadCurvaPreview()
            refreshKsuNow()
        }
    }

    /** App killed mid-power-calibration? Restore locked clocks to their prior state. */
    private suspend fun recoverInterruptedCalibration() {
        if (calJob?.isActive == true) return
        val recovered = runSuspendCatching { hwMutex.withLock { calEngine.recoverInterrupted() } }
            .onFailure { _ui.update { state -> state.copy(error = str(R.string.core_cal_err_restore)) } }
            .getOrDefault(false)
        if (recovered) _ui.update { it.copy(message = str(R.string.vm_msg_cal_recovered)) }
    }

    /**
     * Unfinished Auto-Sweep recovery: after a reboot, saves the report (reason, previous-boot kernel log)
     * and clock cap; in the same boot (app killed mid-run), restores the GPU to stock.
     */
    private suspend fun recoverInterruptedSweep() {
        if (sweepJob?.isActive == true) return
        val recovered = runCatching {
            hwMutex.withLock {
                if (sweepJob?.isActive == true) null
                else sweepEngine.recoverInterrupted()?.also { if (!it.rebooted) syncFvmapWithKernel() }
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
        refreshSweepCrashState()
        if (recovered != null) {
            _ui.update {
                it.copy(
                    message = str(if (recovered.rebooted) R.string.vm_msg_sweep_reboot else R.string.vm_msg_sweep_killed)
                )
            }
        }
    }

    /** Loads the last interrupted Sweep report and reboot caps from disk into UI state. */
    private suspend fun refreshSweepCrashState() {
        val report = runSuspendCatching { sweepEngine.loadInterruption() }.getOrNull()
        val caps = runSuspendCatching { sweepEngine.loadCaps() }.getOrDefault(emptyMap())
        _ui.update { it.copy(sweepInterruption = report, sweepCaps = caps) }
    }

    private suspend fun reloadCurvaPreview() {
        val text = runSuspendCatching { repo.readCurvaText() }.getOrNull()
        val points = text?.let { runCatching { FvmapMath.parseCurvaText(it) }.getOrNull() }.orEmpty()
        _ui.update { it.copy(curvaPoints = points, curvaSource = FvmapMath.detectCurvaSource(text)) }
    }

    private suspend fun refreshKsuNow() {
        runSuspendCatching { repo.getKsuStatus() }.onSuccess { st -> _ui.update { it.copy(ksuStatus = st) } }
    }

    // --- Welcome ---

    fun requestRootFromWelcome() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            val hadRoot = _ui.value.rootGranted
            _ui.update { it.copy(busy = true, error = null, message = null) }
            val ok = runSuspendCatching { repo.requestRootDirect() }.getOrDefault(false)
            _ui.update {
                it.copy(
                    busy = false,
                    rootGranted = ok,
                    rootChecked = true,
                    error = if (!ok) str(R.string.vm_err_root_denied) else null
                )
            }
            if (ok && !hadRoot) onRootBecameAvailable() else if (!ok) startRootWatch()
        }
    }

    /**
     * Welcome screen without root: polls every 3 s (for up to 3 min each time the screen resumes).
     * An app cannot grant itself root; KernelSU Next grants it in the manager with no popup.
     */
    private fun startRootWatch() {
        val s = _ui.value
        if (!uiVisible || !s.showOnboarding || s.rootGranted) return
        if (rootWatchJob?.isActive == true) return
        rootWatchJob = viewModelScope.launch {
            _ui.update { it.copy(rootWatching = true) }
            try {
                repeat(60) {
                    val st = _ui.value
                    if (!st.showOnboarding || st.rootGranted) {
                        return@launch
                    }
                    if (!st.busy) {
                        val ok = runSuspendCatching { repo.requestRootDirect() }.getOrDefault(false)
                        if (ok) {
                            _ui.update { it.copy(rootGranted = true, rootChecked = true, error = null) }
                            onRootBecameAvailable()
                            return@launch
                        }
                    }
                    delay(3000L)
                }
            } finally {
                _ui.update { it.copy(rootWatching = false) }
            }
        }
    }

    private fun stopRootWatch() {
        rootWatchJob?.cancel()
        rootWatchJob = null
    }

    /** Root was just granted: on Welcome proceed to modules; in-app load missing startup data. */
    private fun onRootBecameAvailable() {
        _ui.update { it.copy(message = str(R.string.vm_msg_root_granted)) }
        if (_ui.value.showOnboarding) {
            continueWelcome()
        } else {
            loadStartupData()
            refreshNow()
        }
    }

    /**
     * Welcome with root: adapts modules (copies inside app storage only) and asks the kernel to test them
     * (load and unload, no voltage changes). Entry unlocks only when every bundled module is accepted. If
     * the previous test did not finish (device rebooted mid-test), does not auto-retry: waits for the user
     * to tap "Test again". On a chip in validation mode, always re-adapts on open so the report (CRCs
     * checked against the device) is included in the support log.
     */
    private fun continueWelcome() {
        val s = _ui.value
        if (!s.showOnboarding || !s.rootGranted || s.busy || s.welcomeStep != null) return
        if (s.canEnterApp || s.testInterrupted || s.adaptReport?.unsupportedReason != null) return
        if (s.kernelTest != null) return // already tested on this open: result is already on screen
        _ui.update { it.copy(busy = true, welcomeStep = WelcomeStep.Preparing, error = null, message = null) }
        // In validation mode the Auto-Adapt report feeds the support log: adapt if none ran on this open.
        viewModelScope.launch { runWelcomeChecks(forceAdapt = s.validationOnly && s.adaptReport == null) }
    }

    /** Tap on "Try again" / "Test again": re-adapts and reruns the kernel test. */
    fun runWelcomeAutoAdapt() {
        val s = _ui.value
        if (s.busy || !s.rootGranted) return
        _ui.update {
            it.copy(busy = true, welcomeStep = WelcomeStep.Preparing, testInterrupted = false, testInterruptedModule = null, error = null, message = null)
        }
        viewModelScope.launch { runWelcomeChecks(forceAdapt = true) }
    }

    /** Unloads third-party GPU modules and reruns the kernel test. */
    fun unloadLegacyAndRetest() {
        val s = _ui.value
        if (s.busy || !s.rootGranted) return
        _ui.update { it.copy(busy = true, welcomeStep = WelcomeStep.Unloading(s.legacyGpuModules), error = null, message = null) }
        viewModelScope.launch {
            val res = runCatching { hwMutex.withLock { repo.unloadLegacyGpuModules() } }
            res.exceptionOrNull()?.let { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(busy = false, welcomeStep = null, error = errMsg(exc, R.string.vm_err_unload)) }
                return@launch
            }
            runWelcomeChecks(forceAdapt = false)
        }
    }

    /** Must be called with busy already set: the finally block clears it. */
    private suspend fun runWelcomeChecks(forceAdapt: Boolean) {
        try {
            if (forceAdapt || _ui.value.adaptedCount < _ui.value.totalModules) {
                _ui.update { it.copy(welcomeStep = WelcomeStep.Adapting) }
                val report = runCatching { hwMutex.withLock { repo.adaptAllModules() } }.getOrElse { exc ->
                    if (exc is CancellationException) throw exc
                    _ui.update { it.copy(error = errMsg(exc, R.string.vm_err_adapt)) }
                    return
                }
                val (ready, total) = moduleEngine.adaptedCountForCurrentKernel()
                _ui.update {
                    it.copy(adaptedCount = ready, totalModules = total, adaptSummary = resolve(report.summaryUi()), adaptReport = report, kernelTest = null, modulesVerified = false)
                }
                if (ready < total) {
                    prefs.edit().remove(PREF_VERIFIED).apply()
                    return
                }
            }
            _ui.update { it.copy(welcomeStep = WelcomeStep.Testing) }
            // Mark before loading: if the device reboots mid-test, the next launch knows (and which module).
            prefs.edit().putString(PREF_TEST_RUNNING, verifyKey()).remove(PREF_TEST_MODULE).commit()
            val tests = runCatching {
                hwMutex.withLock { repo.testModulesInKernel { mod -> prefs.edit().putString(PREF_TEST_MODULE, mod).commit() } }
            }.getOrElse { exc ->
                if (exc is CancellationException) throw exc
                prefs.edit().remove(PREF_TEST_RUNNING).remove(PREF_TEST_MODULE).apply()
                _ui.update { it.copy(error = errMsg(exc, R.string.vm_err_kernel_test)) }
                return
            }
            prefs.edit().remove(PREF_TEST_RUNNING).remove(PREF_TEST_MODULE).apply()
            val legacy = runSuspendCatching { repo.loadedLegacyGpuModules() }.getOrDefault(emptyList())
            applyTestResults(tests, legacy)
        } finally {
            _ui.update { it.copy(busy = false, welcomeStep = null) }
        }
    }

    private fun applyTestResults(tests: List<KernelRepository.KernelModuleTest>, legacy: List<String>) {
        val ok = tests.isNotEmpty() && tests.all {
            it.status == KernelRepository.KernelModuleTest.Status.ACCEPTED || it.status == KernelRepository.KernelModuleTest.Status.IN_USE
        }
        // In validation mode a passing test does not unlock entry: do not persist verification.
        val keep = ok && !_ui.value.validationOnly
        prefs.edit().apply { if (keep) putString(PREF_VERIFIED, verifyKey()) else remove(PREF_VERIFIED) }.apply()
        _ui.update {
            it.copy(kernelTest = tests, modulesVerified = ok, legacyGpuModules = legacy, testInterrupted = false, testInterruptedModule = null)
        }
    }

    /** Enter the app: only when modules are accepted (or returning to Settings where it was opened from). */
    fun completeOnboarding() {
        val s = _ui.value
        if (!s.canEnterApp && !s.onboardingFromSettings) return
        stopRootWatch()
        _ui.update { it.copy(showOnboarding = false, onboardingFromSettings = false, error = null, message = null) }
        if (s.rootGranted) loadStartupData()
        startAutoRefresh()
    }

    // --- Support log ---

    /**
     * Generates the read-only support log and saves a copy under /sdcard/Download/ExyVolt. The text
     * stays in UI state for sharing or copying.
     */
    fun generateSupportLog() {
        val s = _ui.value
        if (s.supportLogBusy) return
        _ui.update { it.copy(supportLogBusy = true, error = null) }
        viewModelScope.launch {
            try {
                val report = s.adaptReport
                // Every symbol imported by every bundle in the APK, with or without CRC: what another chip must export.
                val needed = (report?.symbols?.map { it.name }.orEmpty() +
                    runCatching { moduleEngine.bundledImportedSymbols() }.getOrDefault(emptySet())).toSortedSet()
                val soc = report?.soc ?: moduleEngine.currentSoc()
                val now = Date()
                val app = SupportLog.appSection(
                    BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE,
                    SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(now),
                    soc, s.currentKernel, report, s.kernelTest, s.adaptedCount, s.totalModules
                ) + (if (s.testInterrupted) {
                    "previous test: did not finish (the device rebooted or the app closed during the test" +
                        (s.testInterruptedModule?.let { ", while loading $it" } ?: "") + ")\n"
                } else "") + s.sweepInterruption?.let { "\n## AUTO-SWEEP INTERRUPTED\n${it.report.trimEnd()}\n" }.orEmpty()
                val device = if (s.rootGranted) {
                    runCatching { hwMutex.withLock { repo.collectSupportData(needed) } }.getOrElse { exc ->
                        if (exc is CancellationException) throw exc
                        "(collection failed: ${exc.message})"
                    }
                } else {
                    "(no root: app result only)"
                }
                val text = SupportLog.assemble(app, device, needed)
                val name = ShareFileNames.supportLogFileName(soc, ShareFileNames.timestamp(now))
                val saved = if (s.rootGranted) runCatching { repo.exportSupportLog(text, name) } else Result.failure(IllegalStateException(str(R.string.no_root_period)))
                saved.exceptionOrNull()?.let { if (it is CancellationException) throw it }
                _ui.update { it.copy(supportLog = SupportLogResult(text, saved.getOrNull(), saved.exceptionOrNull()?.message, name)) }
            } finally {
                _ui.update { it.copy(supportLogBusy = false) }
            }
        }
    }

    fun dismissSupportLog() {
        _ui.update { it.copy(supportLog = null) }
    }

    /** Current SoC identifier for filenames without blocking on shell I/O. */
    private fun currentSocForFile(): String =
        _ui.value.silicon?.socId ?: _ui.value.adaptReport?.soc ?: ChipProfiles.current.soc

    /** Stages a `.txt` log under `cacheDir/share/` and opens Android's Sharesheet. */
    fun shareTextLog(
        kind: String,
        content: String,
        subject: String,
        chooserTitle: String,
        explicitFileName: String? = null
    ) {
        if (content.isBlank()) return
        viewModelScope.launch {
            runCatching {
                val fileName = explicitFileName ?: ShareFileNames.logFileName(kind, currentSocForFile())
                withContext(Dispatchers.IO) { ShareFiles.stageTextFile(getApplication(), fileName, content) }
            }.onSuccess { staged ->
                _shareEvents.trySend(SharePayload(staged, ShareFiles.MIME_TEXT, chooserTitle, subject))
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(error = errMsg(exc, R.string.vm_share_err)) }
            }
        }
    }

    /** Shares the generated Support Log as a `.txt` file via Android's Sharesheet. */
    fun shareSupportLog(result: SupportLogResult, subject: String, chooserTitle: String) {
        shareTextLog(
            kind = "support",
            content = result.text,
            subject = subject,
            chooserTitle = chooserTitle,
            explicitFileName = result.fileName
        )
    }

    /** Reports a failure to launch Android's Sharesheet back to the UI banner. */
    fun reportShareFailure() {
        _ui.update { it.copy(error = str(R.string.vm_share_err)) }
    }

    // --- Customizable Dashboard ---

    fun toggleDashEdit() {
        _ui.update { it.copy(dashEditing = !it.dashEditing) }
    }

    fun addDashCard(card: DashCard) = updateDash { DashLayout.add(it, card) }

    fun removeDashCard(card: DashCard) = updateDash { DashLayout.remove(it, card) }

    fun moveDashCard(card: DashCard, delta: Int) = updateDash { DashLayout.move(it, card, delta) }

    fun resetDash() = updateDash { DashCard.DEFAULT }

    private fun updateDash(change: (List<DashCard>) -> List<DashCard>) {
        val next = change(_ui.value.dashCards)
        prefs.edit().putString(DashLayout.PREF_KEY, DashLayout.encode(next)).apply()
        _ui.update { it.copy(dashCards = next) }
        if (DashCard.POWER_BLOCKS in next) ensurePowerModel()
    }

    fun reopenOnboarding() {
        refreshJob?.cancel()
        val (ready, total) = moduleEngine.adaptedCountForCurrentKernel()
        _ui.update {
            it.copy(
                showOnboarding = true,
                onboardingFromSettings = true,
                showSettings = false,
                adaptedCount = ready,
                totalModules = total,
                error = null,
                message = null
            )
        }
    }

    // --- Navigation ---

    fun toggleSettings() {
        val next = !_ui.value.showSettings
        _ui.update { it.copy(showSettings = next) }
        if (next) viewModelScope.launch { refreshKsuNow(); reloadCurvaPreview() }
    }

    fun closeSettings() {
        _ui.update { it.copy(showSettings = false) }
    }

    fun selectTab(tab: MainTab) {
        _ui.update { it.copy(tab = tab, showSettings = false, dashEditing = it.dashEditing && tab == MainTab.DASHBOARD) }
        when (tab) {
            MainTab.PROFILES -> Unit
            MainTab.SYSTEM -> loadClockDomains()
            MainTab.DIAGNOSTICS -> onDiagSubTabShown(_ui.value.diagSubTab)
            MainTab.SWEEP -> onSweepSubTabShown(_ui.value.sweepSubTab)
            MainTab.DASHBOARD -> if (DashCard.POWER_BLOCKS in _ui.value.dashCards) {
                ensurePowerModel()
                if (uiVisible && !_ui.value.showOnboarding && prevPower == null) startAutoRefresh()
            }
        }
    }

    /** Opens the Sweep tab directly on the requested sub-tab (Dashboard shortcuts). */
    fun openSweep(sub: SweepSubTab) {
        _ui.update { it.copy(tab = MainTab.SWEEP, sweepSubTab = sub, showSettings = false) }
        onSweepSubTabShown(sub)
    }

    fun selectSweepSubTab(sub: SweepSubTab) {
        _ui.update { it.copy(sweepSubTab = sub) }
        onSweepSubTabShown(sub)
    }

    private fun onSweepSubTabShown(sub: SweepSubTab) {
        val s = _ui.value
        if (sub == SweepSubTab.ADVANCED && s.fvmapPoints.isEmpty() && s.canMutateHardware) loadFvmap()
    }

    /** Opens X-Ray directly on the requested sub-tab (Dashboard shortcuts). */
    fun openDiag(sub: DiagSubTab) {
        _ui.update { it.copy(tab = MainTab.DIAGNOSTICS, diagSubTab = sub, showSettings = false) }
        onDiagSubTabShown(sub)
    }

    fun openClockDomain(key: String) {
        _ui.update { it.copy(tab = MainTab.SYSTEM, selectedClockDomain = key, showSettings = false) }
        loadClockDomains()
    }

    fun selectDiagSubTab(sub: DiagSubTab) {
        _ui.update { it.copy(diagSubTab = sub) }
        onDiagSubTabShown(sub)
    }

    private fun onDiagSubTabShown(sub: DiagSubTab) {
        val s = _ui.value
        when (sub) {
            // Battery is sysfs read-only: safe to run even while a hardware op is active.
            DiagSubTab.POWER -> {
                loadBattery()
                ensurePowerModel()
                if (uiVisible && !s.showOnboarding) startAutoRefresh()
            }
            // Silicon loads a kernel module (te_asv): never compete with an active hardware op.
            DiagSubTab.SILICON -> if (s.silicon == null && s.canMutateHardware) loadSiliconHealth()
        }
    }

    // --- Banners ---

    fun clearError() {
        _ui.update { it.copy(error = null) }
    }

    fun clearMessage() {
        _ui.update { it.copy(message = null) }
    }

    fun showError(msg: String) {
        _ui.update { it.copy(error = msg) }
    }

    // --- Hardware operation infrastructure ---

    private fun blockReason(): String? {
        val s = _ui.value
        return when {
            s.sweep.running -> str(R.string.vm_block_sweep)
            s.dna.running -> str(R.string.vm_block_dna)
            s.effMap.running -> str(R.string.vm_block_effmap)
            s.powerCalState.running -> str(R.string.vm_block_cal)
            s.pendingConfirm != null -> str(R.string.vm_block_confirm)
            else -> null
        }
    }

    /** true if an operation can start now. Repeated taps while busy are silently ignored. */
    private fun tryBeginHardwareOp(): Boolean {
        blockReason()?.let { msg ->
            _ui.update { it.copy(error = msg) }
            return false
        }
        if (_ui.value.busy) return false
        // Mark busy immediately on tap (before suspending) so a second tap cannot slip past the guard.
        _ui.update { it.copy(busy = true, error = null, message = null) }
        return true
    }

    /**
     * Runs [block] serialized by [hwMutex], with activity bar and result banner.
     * [force] bypasses the busy check (used by auto-revert, which must never fail to start).
     */
    private fun runAction(silent: Boolean = false, force: Boolean = false, block: suspend () -> String) {
        if (force) {
            _ui.update { it.copy(busy = true) }
        } else if (!tryBeginHardwareOp()) {
            return
        }
        viewModelScope.launch {
            val result = runCatching { hwMutex.withLock { block() } }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            val snap = runCatching { repo.readTelemetry() }.getOrNull()
            _ui.update { st ->
                st.copy(
                    busy = false,
                    telemetry = snap ?: st.telemetry,
                    message = if (silent) st.message else result.getOrNull(),
                    error = result.exceptionOrNull()?.let { errMsg(it, R.string.vm_err_op_failed) }
                )
            }
        }
    }

    private fun applyWith15sGuard(
        title: String,
        detail: String,
        applyBlock: suspend () -> String,
        revertBlock: suspend () -> String,
        onConfirmed: (suspend () -> String?)? = null
    ) {
        if (!tryBeginHardwareOp()) return
        viewModelScope.launch {
            val owner = this
            val result = runCatching {
                hwMutex.withLock {
                    // A cancelled owner cannot present the dialog. Finish the mutation and undo it
                    // before releasing the hardware mutex, even if the ViewModel was cleared.
                    withContext(NonCancellable) {
                        applyBlock()
                        if (!owner.isActive) revertBlock()
                    }
                }
            }
            if (!isActive) return@launch
            result.exceptionOrNull()?.let { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(busy = false, error = errMsg(exc, R.string.vm_err_apply_failed)) }
                return@launch
            }
            confirmDeadlineMs = SystemClock.elapsedRealtime() + 15_000L
            pendingRevert = revertBlock
            pendingOnConfirm = onConfirmed
            _ui.update {
                it.copy(
                    busy = false,
                    message = null,
                    pendingConfirm = PendingVoltageConfirm(title, detail, secondsLeft = 15)
                )
            }
            confirmJob?.cancel()
            confirmJob = viewModelScope.launch {
                while (isActive) {
                    val remaining = confirmDeadlineMs - SystemClock.elapsedRealtime()
                    if (remaining <= 0) break
                    val sec = ((remaining + 999) / 1000).toInt()
                    _ui.update { st -> st.copy(pendingConfirm = st.pendingConfirm?.copy(secondsLeft = sec)) }
                    delay(minOf(remaining, 1000L))
                }
                revertPendingConfirm(auto = true)
            }
        }
    }

    fun acceptPendingConfirm() {
        if (_ui.value.pendingConfirm == null) return
        if (SystemClock.elapsedRealtime() >= confirmDeadlineMs) {
            revertPendingConfirm(auto = false)
            return
        }
        confirmJob?.cancel()
        val onConfirmed = pendingOnConfirm
        pendingRevert = null
        pendingOnConfirm = null
        _ui.update { it.copy(pendingConfirm = null) }
        if (onConfirmed != null) {
            runAction { onConfirmed() ?: str(R.string.vm_msg_confirmed) }
        } else {
            _ui.update { it.copy(message = str(R.string.vm_msg_confirmed)) }
        }
    }

    fun revertPendingNow() = revertPendingConfirm(auto = false)

    private fun revertPendingConfirm(auto: Boolean) {
        if (!auto) confirmJob?.cancel()
        confirmJob = null
        val revert = pendingRevert ?: return
        pendingRevert = null
        pendingOnConfirm = null
        _ui.update { it.copy(pendingConfirm = null) }
        val prefix = str(if (auto) R.string.vm_prefix_auto_reverted else R.string.vm_prefix_reverted)
        runAction(force = true) { "$prefix: ${revert()}" }
    }

    // --- UV curve (Dashboard) ---

    /**
     * Dashboard Stock/Undervolt toggle: no-op if already in the requested mode. The app ships no preset
     * curve: without a Sweep-measured curve for this device, redirects to the Sweep tab.
     */
    fun setUvMode(enabled: Boolean) {
        val active = _ui.value.telemetry?.gpuCurveActive == true
        if (enabled == active) return
        if (!enabled) {
            disableGpuMods()
            return
        }
        val src = _ui.value.curvaSource
        if (src?.calibrated != true) {
            _ui.update {
                it.copy(
                    tab = MainTab.SWEEP,
                    sweepSubTab = SweepSubTab.AUTO,
                    showSettings = false,
                    message = str(if (src?.origin == CurvaOrigin.LEGACY) R.string.vm_msg_legacy_curve else R.string.vm_msg_no_curve)
                )
            }
            return
        }
        applyGpuCurve()
    }

    fun applyGpuCurve() = trialGpuCurve(null)

    private fun trialGpuCurve(sweep: String?) {
        val session = ProfileSession(repo)
        applyWith15sGuard(
            title = str(if (sweep == null) R.string.vm_confirm_uv_title else R.string.vm_confirm_sweep_title),
            detail = str(if (sweep == null) R.string.vm_confirm_uv_detail else R.string.vm_confirm_sweep_detail),
            applyBlock = {
                val raw = sweep ?: repo.readCurvaText() ?: error(str(R.string.profiles_err_no_curve_export))
                session.stage(raw)
                syncFvmapWithKernel()
                str(R.string.vm_confirm_uv_title)
            },
            revertBlock = { rollbackProfile(session) },
            onConfirmed = {
                withContext(NonCancellable) {
                    try {
                        session.confirmCurves(sweep)?.let { resolve(it) + bootCurveHint() }
                    } finally {
                        syncFvmapWithKernel()
                        if (sweep != null) reloadCurvaPreview()
                    }
                }
            }
        )
    }

    private suspend fun rollbackProfile(session: ProfileSession): String = withContext(NonCancellable) {
        try {
            session.rollback()
            str(R.string.profiles_restored)
        } finally {
            syncFvmapWithKernel()
        }
    }

    fun disableGpuMods() = runAction {
        withContext(NonCancellable) { ProfileSession(repo).stage(null, trialRun = false) }
        syncFvmapWithKernel()
        str(R.string.core_repo_gpu_restored_stock)
    }

    fun setBatterySlateMode(enabled: Boolean) = runAction { resolve(repo.setBatterySlateMode(enabled)) }

    fun setSiopEnabled(enabled: Boolean) = runAction { resolve(repo.setSiopEnabled(enabled)).also { syncSiopPending() } }

    /** Restarts SDHMS so the file's SIOP setting takes effect (the toggle already restarts it; this clears pending state). */
    fun restartSdhms() = runAction { resolve(repo.restartSdhms()).also { syncSiopPending() } }

    /** Whether the SIOP card is visible on screen: X-Ray › Power or Dashboard when pinned. */
    private fun siopVisible(s: KernelUiState): Boolean = s.rootGranted && !s.showSettings && !s.showOnboarding && (
        (s.tab == MainTab.DIAGNOSTICS && s.diagSubTab == DiagSubTab.POWER) ||
            (s.tab == MainTab.DASHBOARD && DashCard.SIOP in s.dashCards)
        )

    private suspend fun syncSiopPending() {
        siopSyncAt = SystemClock.elapsedRealtime()
        val pending = try {
            repo.readSiopPending()
        } catch (exc: CancellationException) {
            throw exc
        } catch (exc: Exception) {
            false
        }
        if (pending != _ui.value.siopPending) _ui.update { it.copy(siopPending = pending) }
    }

    // --- Manual voltage control (Advanced tab) ---

    fun selectManualDomain(domain: String) {
        _ui.update { it.copy(manualDomain = domain) }
        if (_ui.value.fvmapPoints.isEmpty() && _ui.value.canMutateHardware) loadFvmap()
    }

    fun adjustManualPoint(domain: String, index: Int, deltaChange: Int, maxDropCap: Int) {
        val pts = _ui.value.fvmapPoints.filter { it.domain == domain }.sortedBy { it.index }
        if (pts.isEmpty() || index !in pts.indices) return
        val current = _ui.value.manualDeltas[domain]?.takeIf { it.size == pts.size }?.toMutableList()
            ?: pts.map { it.deltaSteps }.toMutableList()
        val floorUv = if (domain == "G3D") HardwareSpec.gpuFloorUv(pts) else HardwareSpec.FLOOR_UV
        val origUv = pts[index].origUv
        val floorDrop = ((origUv - floorUv) / HardwareSpec.STEP_UV).coerceAtLeast(0)
        val effectiveMaxDrop = minOf(maxDropCap, floorDrop, HardwareSpec.MAX_GPU_DROP_STEPS)
        val nextVal = (current[index] + deltaChange).coerceIn(-effectiveMaxDrop, 0)
        current[index] = nextVal
        _ui.update { it.copy(manualDeltas = it.manualDeltas + (domain to current)) }
    }

    fun shiftManualDomainAll(domain: String, deltaChange: Int, maxDropCap: Int) {
        val pts = _ui.value.fvmapPoints.filter { it.domain == domain }.sortedBy { it.index }
        if (pts.isEmpty()) return
        val current = _ui.value.manualDeltas[domain]?.takeIf { it.size == pts.size }?.toMutableList()
            ?: pts.map { it.deltaSteps }.toMutableList()
        val floorUv = if (domain == "G3D") HardwareSpec.gpuFloorUv(pts) else HardwareSpec.FLOOR_UV
        for (i in pts.indices) {
            val floorDrop = ((pts[i].origUv - floorUv) / HardwareSpec.STEP_UV).coerceAtLeast(0)
            val effectiveMaxDrop = minOf(maxDropCap, floorDrop, HardwareSpec.MAX_GPU_DROP_STEPS)
            current[i] = (current[i] + deltaChange).coerceIn(-effectiveMaxDrop, 0)
        }
        _ui.update { it.copy(manualDeltas = it.manualDeltas + (domain to current)) }
    }

    fun resetManualDomain(domain: String) {
        val pts = _ui.value.fvmapPoints.filter { it.domain == domain }.sortedBy { it.index }
        if (pts.isEmpty()) return
        _ui.update { it.copy(manualDeltas = it.manualDeltas + (domain to List(pts.size) { 0 })) }
    }

    fun applyManualCurves() {
        val state = _ui.value
        val session = ProfileSession(repo)
        val deltas = state.manualDeltas
        val activeDoms = deltas.filterValues { list -> list.any { it < 0 } }.keys
        if (activeDoms.isEmpty()) {
            _ui.update { it.copy(error = str(R.string.vm_err_manual_none)) }
            return
        }
        applyWith15sGuard(
            title = str(R.string.vm_confirm_manual_title),
            detail = str(R.string.vm_confirm_manual_detail, activeDoms.joinToString(", ")),
            applyBlock = {
                session.stageManual(state.fvmapPoints, deltas)
                syncFvmapWithKernel()
                str(R.string.vm_confirm_manual_title)
            },
            revertBlock = { rollbackProfile(session) },
            onConfirmed = {
                withContext(NonCancellable) {
                    try {
                        session.confirmCurves()
                        null
                    } finally {
                        syncFvmapWithKernel()
                    }
                }
            }
        )
    }

    fun saveManualG3dToCurvaTxt() {
        val pts = _ui.value.fvmapPoints.filter { it.domain == "G3D" }.sortedBy { it.index }
        if (pts.size != HardwareSpec.GPU_LEVELS) {
            _ui.update { it.copy(error = str(R.string.vm_err_read_gpu_fvmap)) }
            return
        }
        val deltas = _ui.value.manualDeltas["G3D"]?.takeIf { it.size == pts.size } ?: pts.map { it.deltaSteps }
        val gpuFloor = HardwareSpec.gpuFloorUv(pts)
        val text = buildString {
            appendLine("# G3D curve saved manually in the Advanced tab")
            FvmapMath.fingerprintHeader(pts).takeIf { it.isNotEmpty() }?.let { appendLine(it) }
            pts.forEachIndexed { i, p ->
                val targetUv = (p.origUv + deltas[i] * HardwareSpec.STEP_UV).coerceAtLeast(gpuFloor)
                appendLine("$i ${p.rateKhz / 1000} $targetUv")
            }
        }
        runAction { resolve(repo.saveCustomCurva(text)).also { reloadCurvaPreview() } + bootCurveHint() }
    }

    /** "Stock" action in Advanced: reverts in the kernel, rereads fvmap, and zeros drafts. */
    fun revertManualAll() = runAction {
        val msg = resolve(repo.revertManualCurves())
        val table = repo.readLiveFvmap()
        val zeros = table.points.groupBy { it.domain }.mapValues { (_, l) -> List(l.size) { 0 } }
        _ui.update { it.copy(fvmapPoints = table.points, fvmapStatus = table.status, manualDeltas = zeros) }
        cacheFactoryG3d(table.points)
        msg
    }

    /** Rereads fvmap (inside an already-serialized operation) without touching drafts. */
    private suspend fun refreshFvmapPoints() {
        runSuspendCatching { repo.readLiveFvmap() }.onSuccess { table ->
            _ui.update { it.copy(fvmapPoints = table.points, fvmapStatus = table.status) }
            cacheFactoryG3d(table.points)
        }
    }

    /**
     * After an action outside Advanced mutates the kernel (Dashboard UV, Sweep, Silicon DNA), rereads
     * fvmap and aligns drafts to the live state: "Apply" in Advanced reloads te_curve using only the
     * drafted domains, so stale drafts would disable a UV curve enabled from the Dashboard.
     * Call inside hwMutex. Only reads if Advanced was already used (fvmap loaded).
     */
    private suspend fun syncFvmapWithKernel() {
        if (_ui.value.fvmapPoints.isEmpty()) return
        runSuspendCatching { repo.readLiveFvmap() }.onSuccess { table ->
            val live = table.points.groupBy { it.domain }.mapValues { (_, l) -> l.sortedBy { it.index }.map { it.deltaSteps } }
            _ui.update { it.copy(fvmapPoints = table.points, fvmapStatus = table.status, manualDeltas = live) }
            cacheFactoryG3d(table.points)
        }
    }

    // --- GPU Auto-Sweep ---

    fun startAutoSweep(runValidation: Boolean, phase2Only: Boolean = false) {
        val profile = ChipProfiles.current
        if (!profile.autoSweep) {
            _ui.update { it.copy(error = str(R.string.sweep_unavailable_chip, profile.name)) }
            return
        }
        if (!tryBeginHardwareOp()) return
        sweepJob?.cancel()
        sweepJob = viewModelScope.launch {
            val ctx = getApplication<Application>()
            val prep = str(R.string.welcome_step_preparing)
            val svcTitle = str(if (phase2Only) R.string.notif_title_revalidate else R.string.notif_title_sweep)
            ExyVoltTaskService.start(ctx, svcTitle, prep, 0f, ::stopAutoSweep)
            _ui.update { it.copy(busy = false, sweep = AutoSweepProgress(running = true, phase = prep, phaseUi = CoreText.Raw(prep))) }
            val result = try {
                runCatching {
                    hwMutex.withLock {
                        sweepEngine.runFullAutoSweep(runValidation = runValidation, phase2Only = phase2Only) { progress ->
                            _ui.update { it.copy(sweep = progress) }
                            val detail = resolve(progress.currentPointLabelUi).ifBlank { resolve(progress.phaseUi) }
                            ExyVoltTaskService.update(ctx, svcTitle, detail, progress.progressFraction)
                        }
                    }
                }
            } finally {
                ExyVoltTaskService.stop(ctx)
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            hwMutex.withLock { syncFvmapWithKernel() } // engine restores GPU to stock on completion
            refreshSweepCrashState() // engine recovers any prior interrupted Sweep and may clear caps
            result.onSuccess { finalProg ->
                val ok = finalProg.results.isNotEmpty()
                _ui.update {
                    it.copy(
                        sweep = finalProg,
                        message = if (ok) str(R.string.vm_sweep_done, finalProg.results.size) else null,
                        error = if (!ok) str(R.string.vm_sweep_empty) else null
                    )
                }
                refreshNow()
            }.onFailure { exc ->
                val interrupted = str(R.string.vm_sweep_phase_interrupted)
                _ui.update {
                    it.copy(
                        sweep = it.sweep.copy(running = false, phase = interrupted, phaseUi = CoreText.Raw(interrupted)),
                        error = errMsg(exc, R.string.vm_sweep_err)
                    )
                }
            }
        }
    }

    fun stopAutoSweep() {
        val job = sweepJob ?: return
        sweepJob = null
        viewModelScope.launch {
            val stopping = str(R.string.vm_sweep_stopping)
            _ui.update { it.copy(sweep = it.sweep.copy(phase = stopping, phaseUi = CoreText.Raw(stopping))) }
            // Wait for engine cleanup (rmmod + devfreq) to finish before restoring stock so they never overlap.
            job.cancelAndJoin()
            // Do not offer "Apply UV" for an interrupted sweep (incomplete curve).
            val cancelled = str(R.string.vm_sweep_cancelled)
            _ui.update {
                it.copy(
                    sweep = it.sweep.copy(
                        running = false,
                        phase = cancelled,
                        phaseUi = CoreText.Raw(cancelled),
                        recommendedCurvaText = null
                    )
                )
            }
            runAction(force = true) { str(R.string.vm_sweep_stopped_msg, resolve(repo.disableGpuMods())).also { syncFvmapWithKernel() } }
            refreshSweepCrashState()
        }
    }

    fun dismissSweepInterruption() {
        viewModelScope.launch {
            runCatching { sweepEngine.dismissInterruption() }
            _ui.update { it.copy(sweepInterruption = null) }
        }
    }

    /** Clears caps recorded by reboots: the next Auto-Sweep descends all the way on every clock again. */
    fun forgetSweepCaps() {
        if (_ui.value.sweep.running) return
        viewModelScope.launch {
            runCatching { sweepEngine.forgetCaps() }
            _ui.update { it.copy(sweepCaps = emptyMap(), message = str(R.string.vm_sweep_caps_cleared)) }
        }
    }

    fun saveSweepCurveAndApply() {
        val txt = _ui.value.sweep.recommendedCurvaText ?: return
        trialGpuCurve(txt)
    }

    private suspend fun bootCurveHint(): String {
        refreshKsuNow()
        return if (_ui.value.ksuStatus?.installed == true) str(R.string.vm_boot_curve_hint) else ""
    }

    fun loadFvmap(resetDrafts: Boolean = false) = runAction(silent = true) {
        val table = repo.readLiveFvmap()
        val live = table.points.groupBy { it.domain }.mapValues { (_, list) ->
            list.sortedBy { it.index }.map { it.deltaSteps }
        }
        _ui.update {
            it.copy(
                fvmapPoints = table.points,
                fvmapStatus = table.status,
                manualDeltas = if (resetDrafts || it.manualDeltas.isEmpty()) live else it.manualDeltas
            )
        }
        cacheFactoryG3d(table.points)
        str(R.string.vm_fvmap_read, table.points.size)
    }

    // --- X-Ray ---

    fun loadRails() = runAction(silent = true) {
        val list = repo.readRailsDiag()
        _ui.update { it.copy(rails = list) }
        str(R.string.vm_rails_read, list.size)
    }

    /** Battery details: sysfs read-only, no hardware mutex or activity bar needed. */
    fun loadBattery() {
        viewModelScope.launch {
            val at = SystemClock.elapsedRealtime()
            runCatching { repo.readBatteryDetails() }
                .onSuccess { b ->
                    batterySlowAt = at
                    _ui.update { it.copy(battery = b) }
                }
                .onFailure { exc -> if (exc is CancellationException) throw exc }
        }
    }

    fun loadSiliconHealth() = runAction(silent = true) {
        val report = runCatching { repo.readSiliconReport() }
        report.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        _ui.update {
            it.copy(
                silicon = report.getOrNull() ?: it.silicon,
                siliconError = report.exceptionOrNull()?.let { e -> errMsg(e, R.string.vm_silicon_err) }
            )
        }
        str(R.string.vm_silicon_updated)
    }

    // --- Settings ---

    fun installKsuModule() = runAction {
        resolve(repo.installKsuModule()).also { refreshKsuNow() }
    }

    fun resetKsuFailures() = runAction {
        resolve(repo.resetKsuFailures()).also { refreshKsuNow() }
    }

    /** Deletes curva.txt (moves to curva.txt.bak). UV only returns after a new Sweep. */
    fun deleteCurva() = runAction {
        val msg = resolve(repo.deleteCurva())
        reloadCurvaPreview()
        refreshKsuNow()
        // The boot module copy does not update on its own: warn so an orphan curve is not left at boot.
        if (_ui.value.ksuStatus?.installed == true) str(R.string.vm_curva_deleted_boot_warn, msg) else msg
    }

    fun adaptAllModules() = runAction {
        val report = repo.adaptAllModules()
        val (ready, total) = moduleEngine.adaptedCountForCurrentKernel()
        val summary = resolve(report.summaryUi())
        _ui.update { it.copy(adaptedCount = ready, totalModules = total, adaptSummary = summary, adaptReport = report, kernelTest = null) }
        summary
    }

    /** Loads and unloads each adapted module so the kernel verifies CRCs, vermagic, and layout. */
    fun testModulesInKernel() = runAction {
        prefs.edit().putString(PREF_TEST_RUNNING, verifyKey()).remove(PREF_TEST_MODULE).commit()
        val results = try {
            repo.testModulesInKernel { mod -> prefs.edit().putString(PREF_TEST_MODULE, mod).commit() }
        } finally {
            prefs.edit().remove(PREF_TEST_RUNNING).remove(PREF_TEST_MODULE).apply()
        }
        applyTestResults(results, runSuspendCatching { repo.loadedLegacyGpuModules() }.getOrDefault(emptyList()))
        val rejected = results.filter { it.status == KernelRepository.KernelModuleTest.Status.REJECTED }
        val skipped = results.count { it.status == KernelRepository.KernelModuleTest.Status.SKIPPED }
        when {
            rejected.isNotEmpty() -> error(rejected.joinToString(" ") { resolve(it.detailUi) })
            skipped > 0 -> str(R.string.vm_kernel_test_partial, results.size - skipped, results.size, skipped)
            else -> str(R.string.vm_kernel_test_all, results.size)
        }
    }

    // --- Power model calibration against the battery (fuel-gauge coulomb counter) ---

    fun startPowerCalibration() {
        if (!tryBeginHardwareOp()) return
        calJob?.cancel()
        calJob = viewModelScope.launch {
            val ctx = getApplication<Application>()
            val prep = str(R.string.vm_phase_preparing)
            val svcTitle = str(R.string.notif_title_cal)
            ExyVoltTaskService.start(ctx, svcTitle, prep, 0f, ::stopPowerCalibration)
            _ui.update { it.copy(busy = false, powerCalState = PowerCalState(running = true, phase = prep, phaseUi = CoreText.Raw(prep))) }
            val result = try {
                runCatching {
                    hwMutex.withLock {
                        calEngine.run(_ui.value.currentKernel) { st ->
                            _ui.update { it.copy(powerCalState = st) }
                            ExyVoltTaskService.update(ctx, svcTitle, resolve(st.phaseUi), st.progress)
                        }
                    }
                }
            } finally {
                ExyVoltTaskService.stop(ctx)
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            result.onSuccess { cal ->
                prefs.edit().putString(PREF_POWER_CAL, PowerCalibration.encode(cal)).apply()
                _ui.update {
                    it.copy(
                        powerCal = cal,
                        powerCalState = PowerCalState(),
                        message = str(R.string.vm_cal_done, cal.factors.size)
                    )
                }
                refreshNow()
            }.onFailure { exc ->
                _ui.update { it.copy(powerCalState = PowerCalState(), error = errMsg(exc, R.string.vm_cal_err)) }
            }
        }
    }

    fun stopPowerCalibration() {
        val job = calJob ?: return
        calJob = null
        viewModelScope.launch {
            val stopping = str(R.string.vm_cal_stopping)
            _ui.update { it.copy(powerCalState = it.powerCalState.copy(phase = stopping, phaseUi = CoreText.Raw(stopping))) }
            job.cancelAndJoin() // engine restores clock limits in its finally block
            _ui.update { it.copy(powerCalState = PowerCalState(), message = str(R.string.vm_cal_stopped)) }
            refreshNow()
        }
    }

    fun clearPowerCalibration() {
        prefs.edit().remove(PREF_POWER_CAL).apply()
        _ui.update { it.copy(powerCal = null, message = str(R.string.vm_cal_cleared)) }
    }

    // --- Silicon DNA: real UV curve savings measured via the battery coulomb counter ---

    fun selectDnaClock(khz: Int?) {
        if (_ui.value.dna.running) return
        _ui.update { it.copy(selectedDnaKhz = khz) }
    }

    fun startSiliconDna(requestedKhz: Int? = _ui.value.selectedDnaKhz) {
        val src = _ui.value.curvaSource
        if (src?.calibrated != true) {
            _ui.update { it.copy(sweepSubTab = SweepSubTab.AUTO, message = str(R.string.vm_dna_need_sweep)) }
            return
        }
        if (!tryBeginHardwareOp()) return
        dnaJob?.cancel()
        dnaJob = viewModelScope.launch {
            var restoreError: Throwable? = null
            val onRestoreError = { e: Throwable ->
                // Also shown when the user stopped the test.
                restoreError = e
                _ui.update { it.copy(error = errMsg(e, R.string.vm_dna_err)) }
            }
            val ctx = getApplication<Application>()
            val prep = str(R.string.vm_phase_preparing)
            val svcTitle = str(R.string.notif_title_dna)
            ExyVoltTaskService.start(ctx, svcTitle, prep, 0f, ::stopSiliconDna)
            _ui.update { it.copy(busy = false, dna = SiliconDnaState(running = true, phase = prep, phaseUi = CoreText.Raw(prep))) }
            val result = try {
                runCatching {
                    hwMutex.withLock {
                        try {
                            dnaEngine.run(requestedKhz = requestedKhz, onRestoreError = onRestoreError) { st ->
                                _ui.update { it.copy(dna = st) }
                                ExyVoltTaskService.update(ctx, svcTitle, resolve(st.phaseUi), st.progress)
                            }
                        } finally {
                            // Engine restores the GPU to its prior state; align Advanced drafts with it.
                            withContext(NonCancellable) { syncFvmapWithKernel() }
                        }
                    }
                }
            } finally {
                ExyVoltTaskService.stop(ctx)
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            result.onSuccess { rep ->
                rep.stopNote?.let { note -> _ui.update { it.copy(message = resolve(note)) } }
                refreshNow()
            }.onFailure { exc ->
                val interrupted = str(R.string.vm_sweep_phase_interrupted)
                _ui.update {
                    it.copy(
                        dna = it.dna.copy(running = false, phase = interrupted, phaseUi = CoreText.Raw(interrupted)),
                        error = errMsg(restoreError ?: exc, R.string.vm_dna_err)
                    )
                }
            }
        }
    }

    fun stopSiliconDna() {
        val job = dnaJob ?: return
        dnaJob = null
        viewModelScope.launch {
            val stopping = str(R.string.vm_dna_stopping)
            _ui.update { it.copy(dna = it.dna.copy(phase = stopping, phaseUi = CoreText.Raw(stopping))) }
            job.cancelAndJoin() // engine restores the GPU to its pre-test state
            val cancelled = str(R.string.vm_dna_cancelled)
            _ui.update {
                it.copy(
                    dna = it.dna.copy(running = false, phase = cancelled, phaseUi = CoreText.Raw(cancelled)),
                    message = str(R.string.vm_dna_stopped)
                )
            }
            refreshNow()
        }
    }

    // --- Silicon DNA Multi-Clock Efficiency Map ---

    fun startEfficiencyMap() {
        val src = _ui.value.curvaSource
        if (src?.calibrated != true) {
            _ui.update { it.copy(sweepSubTab = SweepSubTab.AUTO, message = str(R.string.vm_dna_need_sweep)) }
            return
        }
        if (!tryBeginHardwareOp()) return
        effMapJob?.cancel()
        effMapJob = viewModelScope.launch {
            var restoreError: Throwable? = null
            val onRestoreError = { e: Throwable ->
                // Also shown when the user stopped the test.
                restoreError = e
                _ui.update { it.copy(error = errMsg(e, R.string.vm_dna_err)) }
            }
            val ctx = getApplication<Application>()
            val prep = str(R.string.vm_phase_preparing)
            val svcTitle = str(R.string.notif_title_effmap)
            ExyVoltTaskService.start(ctx, svcTitle, prep, 0f, ::stopEfficiencyMap)
            _ui.update { it.copy(busy = false, effMap = EfficiencyMapState(running = true, phase = prep, phaseUi = CoreText.Raw(prep))) }
            val result = try {
                runCatching {
                    hwMutex.withLock {
                        try {
                            dnaEngine.runEfficiencyMap(onRestoreError = onRestoreError) { st ->
                                _ui.update { it.copy(effMap = st) }
                                ExyVoltTaskService.update(ctx, svcTitle, resolve(st.phaseUi).ifBlank { st.phase }, st.progress)
                            }
                        } finally {
                            withContext(NonCancellable) { syncFvmapWithKernel() }
                        }
                    }
                }
            } finally {
                ExyVoltTaskService.stop(ctx)
            }
            result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
            result.onSuccess { rep ->
                rep.points.firstNotNullOfOrNull { it.stopNote }?.let { note -> _ui.update { it.copy(message = resolve(note)) } }
                refreshNow()
            }.onFailure { exc ->
                val interrupted = str(R.string.vm_sweep_phase_interrupted)
                _ui.update {
                    it.copy(
                        effMap = it.effMap.copy(running = false, phase = interrupted, phaseUi = CoreText.Raw(interrupted)),
                        error = errMsg(restoreError ?: exc, R.string.vm_dna_err)
                    )
                }
            }
        }
    }

    fun stopEfficiencyMap() {
        val job = effMapJob ?: return
        effMapJob = null
        viewModelScope.launch {
            val stopping = str(R.string.vm_dna_stopping)
            _ui.update { it.copy(effMap = it.effMap.copy(phase = stopping, phaseUi = CoreText.Raw(stopping))) }
            job.cancelAndJoin()
            val cancelled = str(R.string.vm_dna_cancelled)
            _ui.update {
                it.copy(
                    effMap = it.effMap.copy(running = false, phase = cancelled, phaseUi = CoreText.Raw(cancelled)),
                    message = str(R.string.vm_dna_stopped)
                )
            }
            refreshNow()
        }
    }

    fun shareEfficiencyMapCard() {
        val rep = _ui.value.effMap.report ?: return
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null) }
            val app = getApplication<Application>()
            val profile = ChipProfiles.current
            val fileName = ShareFileNames.pngFileName("EfficiencyMap", currentSocForFile())
            val title = str(R.string.effmap_png_title)
            val subtitle = "${profile.name} · ${profile.gpuName}"
            val footer = "ExyVolt v${BuildConfig.VERSION_NAME}"
            val inconclusiveText = str(R.string.effmap_png_inconclusive)
            val unstableText = str(R.string.effmap_point_unstable)
            runCatching {
                val staged = withContext(Dispatchers.IO) {
                    dnaEngine.renderEfficiencyMapPng(
                        report = rep,
                        outFile = ShareFiles.allocatePngFile(app, fileName),
                        titleText = title,
                        subtitleText = subtitle,
                        footerLeft = footer,
                        inconclusiveText = inconclusiveText,
                        unstableText = unstableText, finish = reportFinish()
                    )
                }
                if (_ui.value.rootGranted) {
                    runSuspendCatching { repo.copyFileToPublicDownloads(staged, fileName) }
                }
                staged
            }.onSuccess { staged ->
                _ui.update { it.copy(busy = false) }
                _shareEvents.trySend(
                    SharePayload(
                        file = staged,
                        mimeType = ShareFiles.MIME_PNG,
                        chooserTitle = str(R.string.share_png_chooser),
                        subject = str(R.string.effmap_share_png_subject)
                    )
                )
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(busy = false, error = errMsg(exc, R.string.vm_err_export_png)) }
            }
        }
    }

    fun shareEfficiencyMapLog() {
        val rep = _ui.value.effMap.report ?: return
        if (rep.analysisLog.isBlank()) return
        shareTextLog(
            kind = "efficiency-map",
            content = rep.analysisLog,
            subject = str(R.string.effmap_share_log_subject),
            chooserTitle = str(R.string.share_log_chooser)
        )
    }

    // --- Live Power CSV export ---

    fun shareLivePowerCsv() {
        val pts = _livePower.value.history
        if (pts.isEmpty()) return
        viewModelScope.launch {
            val app = getApplication<Application>()
            val fileName = ShareFileNames.csvFileName("power", currentSocForFile())
            runCatching {
                val csv = withContext(Dispatchers.Default) { PowerHistory.toCsv(pts, ChipProfiles.current.label) }
                withContext(Dispatchers.IO) { ShareFiles.stageCsvFile(app, fileName, csv) }
            }.onSuccess { staged ->
                _shareEvents.trySend(
                    SharePayload(
                        file = staged,
                        mimeType = ShareFiles.MIME_CSV,
                        chooserTitle = str(R.string.share_csv_chooser),
                        subject = str(R.string.share_csv_subject)
                    )
                )
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(error = errMsg(exc, R.string.vm_err_share)) }
            }
        }
    }

    // --- Named Tuning Profiles & Curve Export / Import ---

    fun saveCurrentTuningProfile(name: String) {
        val clean = TuningProfileStore.sanitizeName(name)
        if (clean.isEmpty()) return
        runAction {
            val profile = ChipProfiles.current
            val app = getApplication<Application>()
            val tel = repo.readTelemetry()
            val active = repo.liveCurves()
            val live = active.filter { it.domain == "G3D" }
            val curvaText = if (live.any { it.deltaSteps < 0 }) {
                FvmapMath.activeCurveText(live).also { repo.requireUsableCurva(it, live) }
            } else null
            val gov = repo.readGpuGovernorInfo().subGovernor
            val domains = repo.readClockDomains()
            val updated = withContext(Dispatchers.IO) {
                val requests = repo.profileClockRequests(domains)
                val gpu = requests["G3D"]
                val entry = TuningProfile(
                    id = "p_${System.currentTimeMillis()}",
                    name = clean,
                    soc = profile.soc,
                    curvaText = curvaText,
                    cpuCurve = active.filter { it.domain != "G3D" },
                    cpuGovernors = domains.filter { it.key in profile.policies && it.governor in it.availableGovernors }
                        .associate { it.key to it.governor },
                    gpuMinKhz = gpu?.minKhz,
                    gpuMaxKhz = gpu?.maxKhz,
                    gpuSubGov = gov?.ifBlank { null },
                    cpuBounds = profile.policies.mapNotNull { policy ->
                        requests[policy]?.let { policy to (it.minKhz to it.maxKhz) }
                    }.toMap(),
                    siopDisabled = tel.siopDisabled
                )
                TuningProfileStore.updateForSoc(app.filesDir, profile.soc) { entries ->
                    entries.filterNot { it.name.equals(clean, ignoreCase = true) } + entry
                }
            }
            _ui.update { it.copy(tuningProfiles = updated) }
            str(R.string.profiles_msg_saved, clean)
        }
    }

    fun deleteTuningProfile(id: String) = runAction {
        val app = getApplication<Application>()
        val updated = withContext(Dispatchers.IO) {
            TuningProfileStore.updateForSoc(app.filesDir, ChipProfiles.current.soc) { entries ->
                entries.filterNot { it.id == id }
            }
        }
        _ui.update { it.copy(tuningProfiles = updated) }
        str(R.string.profiles_msg_deleted)
    }

    fun applyStockProfile() = runAction {
        withContext(NonCancellable) {
            try {
                ProfileSession(repo).resetToFactory()
                str(R.string.profiles_msg_stock_applied)
            } finally {
                syncFvmapWithKernel()
            }
        }
    }

    fun applyTuningProfile(profile: TuningProfile, unlockCpu: Boolean) {
        val chip = ChipProfiles.current
        if (profile.soc != chip.soc || (profile.cpuBounds.keys + profile.cpuGovernors.keys).any { it !in chip.policies }) {
            _ui.update { it.copy(error = str(R.string.core_profile_table_invalid)) }
            return
        }
        val session = ProfileSession(repo)
        applyWith15sGuard(
            title = str(R.string.profiles_confirm_title, profile.name),
            detail = str(R.string.profiles_confirm_detail),
            applyBlock = {
                session.stage(profile.curvaText, profile.cpuCurve, unlockCpu)
                syncFvmapWithKernel()
                str(R.string.profiles_confirm_title, profile.name)
            },
            revertBlock = { rollbackProfile(session) },
            onConfirmed = {
                withContext(NonCancellable) {
                    try {
                        session.confirm(profile)
                        reloadCurvaPreview()
                        syncSiopPending()
                        str(R.string.profiles_msg_applied, profile.name)
                    } finally {
                        syncFvmapWithKernel()
                    }
                }
            }
        )
    }

    fun exportSavedCurve() {
        viewModelScope.launch {
            val raw = runSuspendCatching { repo.readCurvaText() }.getOrNull()
            if (raw.isNullOrBlank()) {
                _ui.update { it.copy(error = str(R.string.profiles_err_no_curve_export)) }
                return@launch
            }
            val app = getApplication<Application>()
            val fileName = ShareFileNames.curveFileName(currentSocForFile())
            runCatching {
                withContext(Dispatchers.IO) { ShareFiles.stageTextFile(app, fileName, raw) }
            }.onSuccess { staged ->
                _shareEvents.trySend(
                    SharePayload(
                        file = staged,
                        mimeType = ShareFiles.MIME_TEXT,
                        chooserTitle = str(R.string.profiles_share_curve_chooser),
                        subject = str(R.string.profiles_share_curve_subject)
                    )
                )
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(error = errMsg(exc, R.string.vm_err_share)) }
            }
        }
    }

    fun importCurve(uri: android.net.Uri) {
        runAction {
            val raw = withContext(Dispatchers.IO) {
                runSuspendCatching {
                    getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                        val limit = 64 * 1024
                        input.readNBytes(limit + 1).takeIf { it.size <= limit }?.toString(Charsets.UTF_8)
                    }
                }.getOrNull()
            }
            require(!raw.isNullOrBlank()) { str(R.string.profiles_err_import_read) }
            val liveG3d = repo.readLiveFvmap().points.filter { it.domain == "G3D" }
            val pts = repo.requireUsableCurva(raw, liveG3d)
            repo.saveCustomCurva(raw)
            reloadCurvaPreview()
            str(R.string.profiles_msg_imported, pts.size)
        }
    }

    /** Renders the Silicon DNA PNG card, saves a best-effort public copy, and opens Sharesheet. */
    fun shareSiliconDnaCard() {
        val rep = _ui.value.dna.report ?: return
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null) }
            val app = getApplication<Application>()
            val labels = app.buildDnaCardLabels(rep)
            val fileName = ShareFileNames.pngFileName("SiliconDNA", currentSocForFile())
            runCatching {
                val staged = withContext(Dispatchers.IO) {
                    dnaEngine.renderCardPng(rep, ShareFiles.allocatePngFile(app, fileName), labels, reportFinish())
                }
                val publicPath = if (_ui.value.rootGranted) {
                    runSuspendCatching { repo.copyFileToPublicDownloads(staged, fileName) }.getOrNull()
                } else null
                staged to publicPath
            }.onSuccess { (staged, publicPath) ->
                _ui.update {
                    it.copy(
                        busy = false,
                        dna = it.dna.copy(report = rep.copy(exportedPath = publicPath ?: rep.exportedPath))
                    )
                }
                _shareEvents.trySend(
                    SharePayload(
                        file = staged,
                        mimeType = ShareFiles.MIME_PNG,
                        chooserTitle = str(R.string.share_png_chooser),
                        subject = str(R.string.dna_share_subject)
                    )
                )
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(busy = false, error = errMsg(exc, R.string.vm_dna_export_err)) }
            }
        }
    }

    /** Renders the Silicon Quality PNG card, saves a best-effort public copy, and opens Sharesheet. */
    fun shareSiliconQualityCard() {
        val rep = _ui.value.silicon ?: return
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = true, error = null) }
            val app = getApplication<Application>()
            val spec = app.buildSiliconQualityCardSpec(rep)
            val fileName = ShareFileNames.pngFileName("SiliconQuality", rep.socId ?: currentSocForFile())
            runCatching {
                val staged = withContext(Dispatchers.IO) {
                    SiliconCardRenderer.renderPng(spec, ShareFiles.allocatePngFile(app, fileName), reportFinish())
                }
                if (_ui.value.rootGranted) {
                    runSuspendCatching { repo.copyFileToPublicDownloads(staged, fileName) }
                }
                staged
            }.onSuccess { staged ->
                _ui.update { it.copy(busy = false) }
                _shareEvents.trySend(
                    SharePayload(
                        file = staged,
                        mimeType = ShareFiles.MIME_PNG,
                        chooserTitle = str(R.string.share_png_chooser),
                        subject = str(R.string.silicon_share_subject)
                    )
                )
            }.onFailure { exc ->
                if (exc is CancellationException) throw exc
                _ui.update { it.copy(busy = false, error = errMsg(exc, R.string.vm_silicon_export_err)) }
            }
        }
    }

    // --- Governor & Clock manager (GPU / CPU) ---

    fun selectClockDomain(key: String) {
        _ui.update { it.copy(selectedClockDomain = key) }
        if (_ui.value.clockDomains.isEmpty()) loadClockDomains()
    }

    fun loadClockDomains() {
        viewModelScope.launch {
            runSuspendCatching { repo.readClockDomains() }
                .onSuccess { list -> _ui.update { it.copy(clockDomains = list) } }
                .onFailure { exc -> _ui.update { it.copy(error = errMsg(exc, R.string.vm_err_clocks)) } }
            runSuspendCatching { repo.readGpuGovernorInfo() }
                .onSuccess { gov -> _ui.update { it.copy(gpuGov = gov) } }
        }
    }

    /** CPU governors (GPU uses sgpu sub-governors via [setGpuSubGovernor]). */
    fun setDomainGovernor(key: String, governor: String) {
        if (key == "G3D") return
        runAction(silent = true) {
            val msg = resolve(repo.setCpuGovernor(key, governor))
            val list = repo.readClockDomains()
            _ui.update { it.copy(clockDomains = list) }
            msg
        }
    }

    /**
     * sgpu sub-governor. "static" is a test mode that sweeps every frequency regardless of load:
     * requires confirmation and automatically reverts after 15 s.
     */
    fun setGpuSubGovernor(name: String) {
        val info = _ui.value.gpuGov ?: return
        val previous = info.subGovernor ?: "conservative"
        if (name == previous) return
        if (name == "static") {
            applyWith15sGuard(
                title = str(R.string.vm_confirm_static_title),
                detail = str(R.string.vm_confirm_static_detail, previous),
                applyBlock = { resolve(repo.setGpuSubGovernor(name)).also { refreshGpuGovState() } },
                revertBlock = { resolve(repo.setGpuSubGovernor(previous)).also { refreshGpuGovState() } }
            )
        } else {
            runAction { resolve(repo.setGpuSubGovernor(name)).also { refreshGpuGovState() } }
        }
    }

    /** Restores GPU devfreq to sgpu_governor (an external tool may have switched it). */
    fun restoreSgpuGovernor() = runAction {
        resolve(repo.setGpuGovernor(GpuGovernorInfo.SGPU_DEVFREQ_GOVERNOR)).also { refreshGpuGovState() }
    }

    private suspend fun refreshGpuGovState() {
        val gov = runSuspendCatching { repo.readGpuGovernorInfo() }.getOrNull()
        val list = runSuspendCatching { repo.readClockDomains() }.getOrNull()
        _ui.update { it.copy(gpuGov = gov ?: it.gpuGov, clockDomains = list ?: it.clockDomains) }
    }

    /** Range requested by the System tab slider. */
    private data class ClockRangeRequest(val key: String, val minKhz: Int, val maxKhz: Int)

    /**
     * Slider requests, applied by a single consumer. Keeps the latest unstarted request of each domain:
     * a GPU change never replaces a pending CPU one, and no domain queues stale writes. Main thread only.
     */
    private val pendingClockRanges = LatestByKey<ClockRangeRequest>()
    private val clockRangeSignal = Channel<Unit>(Channel.CONFLATED)

    init {
        viewModelScope.launch {
            for (signal in clockRangeSignal) {
                while (true) applyClockRange(pendingClockRanges.next() ?: break)
            }
        }
    }

    /**
     * Min..max range chosen on the slider (on release); both values come from the domain's frequency table.
     * false = will not be applied (slider snaps back to the current range).
     */
    fun setDomainFreqRange(key: String, minKhz: Int, maxKhz: Int): Boolean {
        val dom = _ui.value.clockDomains.firstOrNull { it.key == key } ?: return false
        val freqs = dom.availableFreqsKhz
        if (minKhz > maxKhz || minKhz !in freqs || maxKhz !in freqs) return false
        blockReason()?.let { msg ->
            _ui.update { it.copy(error = msg) }
            return false
        }
        // Optimistically display the chosen range; the post-write readback corrects it if rejected by the kernel.
        _ui.update { st ->
            st.copy(clockDomains = st.clockDomains.map { if (it.key == key) it.copy(minKhz = minKhz, maxKhz = maxKhz, requestedMaxKhz = null, capSource = null, requestedMinKhz = null) else it })
        }
        pendingClockRanges.put(key, ClockRangeRequest(key, minKhz, maxKhz))
        clockRangeSignal.trySend(Unit)
        return true
    }

    private suspend fun applyClockRange(req: ClockRangeRequest) {
        val result = runCatching {
            hwMutex.withLock {
                if (req.key == "G3D") repo.setGpuFreq(req.minKhz, req.maxKhz) else repo.setCpuFreq(req.key, req.minKhz, req.maxKhz)
            }
        }
        result.exceptionOrNull()?.let { if (it is CancellationException) throw it }
        val list = runCatching { repo.readClockDomains() }.getOrNull()
        // A newer request is already queued: it will reread at the end, and this readback would snap back.
        val superseded = !pendingClockRanges.isEmpty()
        _ui.update { st ->
            st.copy(
                clockDomains = if (superseded) st.clockDomains else list ?: st.clockDomains,
                error = result.exceptionOrNull()?.let { e -> errMsg(e, R.string.vm_err_set_clock) } ?: st.error
            )
        }
    }

    fun resetDomainClocks(key: String) {
        val dom = _ui.value.clockDomains.firstOrNull { it.key == key } ?: return
        runAction {
            val msg = resolve(if (key == "G3D") repo.setGpuFreq(0, 0) else repo.setCpuFreq(key, dom.hwMinKhz, dom.hwMaxKhz))
            val list = repo.readClockDomains()
            _ui.update { it.copy(clockDomains = list) }
            msg
        }
    }

    // --- Stock G3D table cache (for the Dashboard oscilloscope) ---

    private suspend fun cacheFactoryG3d(points: List<FvPoint>) {
        val g3d = points.filter { it.domain == "G3D" }.sortedBy { it.index }
        if (g3d.size != HardwareSpec.GPU_LEVELS) return
        // A table that arrived already undervolted (boot module loaded before the app) must not become "stock".
        if (runSuspendCatching { repo.g3dMatchesBoot(g3d) }.getOrNull() == false) return
        prefs.edit().putString("g3d_factory", g3d.joinToString(";") { "${it.index}:${it.rateKhz}:${it.origUv}" }).apply()
        val factory = g3d.map { it.copy(curUv = it.origUv) }
        _ui.update { it.copy(factoryG3d = factory) }
    }

    private fun loadCachedFactoryG3d(): List<FvPoint> {
        val raw = prefs.getString("g3d_factory", null) ?: return emptyList()
        return raw.split(";").mapNotNull { e ->
            val p = e.split(":")
            val idx = p.getOrNull(0)?.toIntOrNull() ?: return@mapNotNull null
            val khz = p.getOrNull(1)?.toIntOrNull() ?: return@mapNotNull null
            val uv = p.getOrNull(2)?.toIntOrNull() ?: return@mapNotNull null
            FvPoint("G3D", idx, khz, uv, uv)
        }.takeIf { it.size == HardwareSpec.GPU_LEVELS }.orEmpty()
    }

    private companion object {
        const val PREF_VERIFIED = "verified_key"
        const val PREF_TEST_RUNNING = "kernel_test_running"
        const val PREF_TEST_MODULE = "kernel_test_module"
        const val PREF_POWER_CAL = "power_cal"
        const val SIOP_SYNC_MS = 30_000L

        /** Fast bootstrap delay on first power sample (<0.6 s to live numbers). */
        const val POWER_BOOTSTRAP_MS = 450L

        /** Real-time 1.0 s tick cadence while viewing Per-Block Power. */
        const val POWER_TICK_MS = 1_000L

        /** Lightweight background telemetry cadence on screens without Per-Block Power. */
        const val IDLE_TICK_MS = 2_500L

        /** Interval between full battery reads including slow attributes and CISD JSON dumps. */
        const val BATTERY_SLOW_MS = 30_000L
    }

    override fun onCleared() {
        // viewModelScope is already cancelled here. Sweep and Silicon DNA clean up themselves (NonCancellable);
        // we still need to revert any unconfirmed change and restore stock after a sweep.
        val revert = pendingRevert
        val sweepWasRunning = _ui.value.sweep.running
        if (revert != null || sweepWasRunning) {
            cleanupScope.launch {
                hwMutex.withLock {
                    runCatching { if (revert != null) revert() else repo.disableGpuMods() }
                }
            }
        }
        super.onCleared()
    }
}
