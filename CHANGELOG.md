# Changelog

All notable changes to ExyVolt are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to Semantic Versioning with pre-release tags (`0.0.1-beta`, etc.).

## [Unreleased]

## [0.0.8-beta] - 2026-12-29

Maintenance release: English logs and diagnostics (`versionCode = 10`).

### Changed
- **English logs and diagnostics**: the support log, Auto-Sweep log, interrupted-Sweep report, boot module log and internal error messages are now written in English. Lines printed by the bundled kernel modules themselves are unchanged.
- **Exported file names and headers**: support logs are saved as `support-<soc>-<date>.txt` and curves as `exyvolt-curve-<soc>-<date>.txt`, with English headers. Curves and interrupted-Sweep records saved by earlier versions are still recognized.

### Fixed
- The battery status without root and the support-log save error no longer appear in Portuguese when the app runs in English.
- The support log now says when Auto-Adapt reused modules adapted earlier, instead of only "not run".

## [0.0.7-beta] - 2026-12-29

Live 60 s Power & Thermal Sparklines, Named Tuning Profiles & Curve Sharing, Quick Phase 2 Re-Validation, Silicon DNA Efficiency Map with safe HyPer clock isolation, dynamic per-chip GPU Vmin floor, Foreground Service / WakeLock hardening, Compose state slicing, `kmod/s5e9965/` full source parity, combined CPU + GPU profiles, trial-voltage expiry outside the app process, and GitHub Actions CI (`versionCode = 8`).

### Safety
- **Trial voltages expire even if the app dies (`TrialWatchdog`)**: applying a curve now starts a detached root countdown (45 s) before any voltage changes. If Android kills or freezes the app during the 15-second confirmation, it unloads `te_curve` and leaves CPU and GPU at stock voltage. Without a confirmed countdown, no voltage is applied.
- **GPU curve only returns after a test with `te_gguard` loaded**: Silicon DNA and the Efficiency Map confirm the guard and read back the curve when restoring the previous state. If either check fails, the GPU stays at stock voltage and the app says so.
- **Confirmed render pause and cooldown in Silicon DNA**: the render thread acknowledges the pause before any voltage or clock change. If the pause or the thermal recovery (now up to 60 s) is not confirmed, the test stops and reports only the completed blocks.
- **Boot module updates are staged**: files are checked in a separate folder and only then moved in. A restart halfway through makes the next boot skip the curve instead of mixing versions.
- **Page size check**: the real kernel page size must match the module bundle. An unreadable size keeps the app in read-only diagnostics.

### Added
- **Combined CPU + GPU profiles (`ProfileSession`, `ProfileCurves`)**: profiles also store the voltage points of every CPU cluster and the CPU governors. GPU-only changes keep manual CPU voltages, and Factory resets both processors together.
- **Light, dark and system appearance**, also used in exported PNG reports.
- **Live 60-Second Power & Thermal Sparklines (`PowerSparklineCard`, `PowerHistory`)**:
  - Added a hardware-accelerated Compose `Canvas` rolling chart in **X-Ray › Energy** plotting Battery W, GPU W, CPU W, and GPU °C over the last 60 ticks (`1.0 s` cadence) with automatic gap resets across background pauses, avg/peak summaries, and one-tap CSV export.
- **Named Tuning Profiles & `.txt` Curve Export/Import (`TuningProfile`, `TuningProfileStore`, `TuningProfilesCard`)**:
  - Added SoC-scoped named tuning profiles in **Sweep › Advanced** capturing the saved GPU curve (`curva.txt`), live CPU/GPU clock caps, safe `sgpu` sub-governor, and SIOP state, with one-tap Factory Stock reset (without altering the user's SIOP toggle) and mandatory 15-second confirmation + `te_gguard` arming on every GPU voltage write.
  - Added `.txt` GPU curve sharing via Android Sharesheet and SAF (`OpenDocument`) `.txt` curve import strictly validated against the live stock `fvmap` table and dynamic GPU safety floor.
- **Quick Phase 2 Re-Validation (`AutoSweepEngine.runFullAutoSweep(phase2Only = true)`)**:
  - Added a **Re-validate (~60s)** action on **Sweep › Auto** that re-verifies an already saved `curva.txt` using the full `Heavy3dBench` + `SweepGuards` Phase 2 pipeline (up to +5 recovery bumps) without re-running the 5–10 minute Phase 1 sweep.
- **Silicon DNA Multi-Clock Efficiency Map (`SiliconDnaEngine.runEfficiencyMap`, `DnaMath.pickEfficiencyMapClocks`)**:
  - Added an **Efficiency Map** action in **Silicon DNA** that sweeps up to 3 well-spaced clocks in descending **High → Mid → Low** order (running the top clock first while cold, with adaptive ≤52 °C thermal cooldowns between clocks and an 88 °C between-block software thermal guard), displaying per-clock mW savings, voltage drops, wattage, and paired GPU ΔT, and sharing a 1080×1350 bar-chart PNG card + combined `.txt` log.
- **Safe Userspace GPU Clock Isolation (`KernelRepository.isolateGpuMaxClockForTest`)**:
  - Temporarily uncovers and write-locks `/sys/kernel/gpu/gpu_max_clock` (`0444`) during Auto-Sweep, Silicon DNA, and Efficiency Map runs to block userspace HyPer/SDHMS caps (`exynos_ski_gpu_max_qos`) while keeping 100% of kernel hardware protections active (`exynos_tmu_gpu_max_qos`, `exynos_afm_gpu_max_qos`, and `sec_pm_smpl_warn`), always restoring permissions in `finally` and on startup crash recovery.
- **Dynamic Per-Chip GPU Vmin Floor (`HardwareSpec.gpuFloorUv`)**:
  - Derives the GPU undervolt floor dynamically from each chip's stock `fvmap` (`max(450 mV, bottomStockUv - 31.25 mV)`), preserving 450 mV on low-Vmin Exynos 2600 chips while protecting higher-Vmin chips like Exynos 1480 (`500 mV` floor on `531.25 mV` stock Vmin) and Exynos 1580 (`493.75 mV`) against SRAM/APM brownout lockups (`APM_CPU1_WDTRESET`).
- **Background Execution Hardening (`ExyVoltTaskService`)**:
  - Added `FOREGROUND_SERVICE_TYPE_SPECIAL_USE` foreground task service with live progress notification, Stop action, and a bounded `PARTIAL_WAKE_LOCK` alongside `KEEP_SCREEN_ON` (extended to cover Efficiency Map and 15 s confirmation dialogs) to prevent One UI Freezer stalls during long sweeps, calibrations, or Silicon DNA runs.
- **Exynos 2500 (`s5e9955`) & Exynos 2200 (`s5e9925`) Safe Recognition & Porting Scaffolding**:
  - Added read-only `ChipProfiles.UPCOMING` detection welcoming Exynos 2500 (Xclipse 950) and Exynos 2200 (Xclipse 920) by exact name/KMI while keeping hardware writes locked, added `/sys/class/backlight/*` to `SupportLog`, and documented porting checklists in `docs/porting-exynos.md`.
- **Full `kmod/s5e9965/` Source Parity & GitHub Actions CI**:
  - Added GPL-2.0 kernel module sources for Exynos 2600 (`kmod/s5e9965/{Kbuild,te_asv.c,te_curve.c,te_gguard.c,te_rail.c}`) matching the bundled `android16-6.12` binaries.
  - Added `.github/workflows/ci.yml` running `:app:assembleRelease`, `:app:testReleaseUnitTest`, and `scripts/check.sh` on every push and pull request.

### Fixed
- A pending CPU clock change is no longer dropped when a GPU change follows it: the queue keeps the latest request per domain.
- If applying a profile fails, clock ranges with no known previous request return to the full hardware range, and they are now written last.
- Startup no longer changes `gpu_max_clock` permissions unless ExyVolt itself changed them in the same boot.
- The boot module card tells a curve still in its 10-minute window apart from one skipped after an earlier failed boot.
- Efficiency Map points with a single valid block show "Inconclusive" instead of `± 0 mW`.
- SIOP state is read from the SDHMS mount and checked again after the service restarts.

### Changed & Optimized
- **3DMark-Envelope `Heavy3dBench` Calibration**:
  - Tuned `Heavy3dTier.FLAGSHIP` to `2048×1152` + 24 dynamic lights (`1152p`, matching 3DMark Wild Life Extreme's ~12–13 W sustained power envelope on Xclipse 960/940 without FurMark-class brownout current spikes) and `Heavy3dTier.MIDRANGE` to `1920×1080` + 20 dynamic lights, preserving full 5-pass Deferred PBR + PCF5×5 + Compute + Bloom + 100%-pixel FNV-1a verification.
- **UI & SIOP Polish**:
  - Fixed bright inset surfaces in Sparklines, Efficiency Map, and Tuning Profiles, resolved text overlap in the Silicon DNA clock picker header, replaced `NaN`/`-0 ± 0 mW` placeholders on inconclusive Efficiency Map points with localized status tags, added SELinux `chcon` context normalization when writing `ssrm.disable`, and stopped Factory Stock reset from re-enabling SIOP behind the user's back.
- **Compose State Slicing & Repository Modularization**:
  - Isolated live 1.0 s power telemetry and rolling history into a dedicated `KernelViewModel.livePower: StateFlow<LivePowerState>` collected directly by `PowerBlocksCard` and `PowerSparklineCard`, eliminating unnecessary 1 Hz recompositions across unrelated tabs.
  - Extracted KernelSU boot module lifecycle management from `KernelRepository` into `KsuBootRepository`.
- **Shell Fork & `dmesg` Pipeline Elimination (`KernelRepository`)**:
  - Replaced remaining `$(cat ...)` subshell forks with pure shell `read -r` builtins and replaced full-buffer `dmesg | wc -l` + `sed` pipelines with bounded `dmesg | tail -n 320` + `/proc/modules` checks.

## [0.0.6-beta] - 2026-12-09

Unified native file sharing, Silicon DNA heavy 3D / clock-picker & multi-SoC parity, and rebuilt Per-Block Power release (`versionCode = 6`).

### Added
- **Rebuilt Per-Block Power (`PowerModel`, `SocAttribution`, `PowerCalibrationEngine`)**:
  - **Window-aligned hardware battery energy**: Live telemetry reads MAX77775 `QH:QL` + `VCELL` registers (`fg_data`) inside the same tick on Exynos 2600/2400 (silently auto-calibrating `lsbMah` against `current_avg` + `fg_resistor`) for exact hardware coulomb integration aligned with `/proc/stat` and `gpu_clock_stats`, falling back cleanly to trapezoidal endpoint ADC averaging on `s2mf301` chips (Exynos 1580/1480).
  - **Sub-second startup & 1.0 s real-time cadence**: Rewrote `readBootVoltTables()` to use shell builtins (~20 ms vs. ~1.4 s), added a 450 ms first-sample bootstrap beat, upgraded active Power views to a 1.0 s tick cadence, deferred 4 KB CISD JSON dumps to the 30 s slow-attribute cycle, and removed sluggish EMA stacking on hardware-integrated coulomb readings.
  - **Scale-invariant conservation-of-energy MAP solver**: Replaced hardcoded `400/800 mW` raw kernel thresholds (which failed to trigger on Exynos 1480 where DT `power-coefficient` is 21× smaller) with a scale-invariant GPU prior (`gpuNominalMaxMw × active × f/fMax × (V/VMax)²`), live panel backlight-compensated session baseline (`BaseTracker`, eliminating stale cross-session `power_base_mw`), continuous minimum-variance energy conservation (`CPU + GPU + rest == battery` with zero cliff jumps or negative remainders), PMIC buck-efficiency-adjusted rail current (`×0.85`), and inline per-block active load `%`.
  - **Mixed ARM64 CPU calibration**: Replaced trivial shell no-op loops in `PowerCalibrationEngine` with pinned per-core ARM64 FP64/ALU/cache worker threads (`taskset -p`), proportional per-cluster target clocks across all 4 SoCs, 4 A-B-B-A blocks, transition-edge coulomb regression, and symmetric intra-block burst filtering.
- **Silicon DNA Clock Picker, Multi-SoC Parity & 3DMark-Class Workload (`Heavy3dBench`)**:
  - Added an interactive clock selector (`Auto` + every lowered driver GPU clock, including interpolated `fvmap` clocks on Exynos 2400 and Exynos 1580, with proportional `45–82%` safe band and live mV drop preview) backed by `DnaMath.clockOptions` / `resolveLockTarget`.
  - Replaced both Auto-Sweep Phase 2 validation (`PersistentHeavy3dRunner`, up to +5 step retries with concurrent 250 ms guard watching) and Silicon DNA's render loop with the same full 5-pass GLES 3.1 pure-rasterization **Deferred PBR + Soft Shadows + Compute + Bloom** workload (`Heavy3dBench`, zero ray tracing or ray marching), tier-scaled by `ChipProfile.heavy3dTier` (`2560×1440` + 48 dynamic lights on Xclipse 960/940; `1920×1080` + 32 dynamic lights on Xclipse 540/530 to stay safely below `sgpu` IB/IFPO watchdog latency on 2–4 WGP chips) with 100%-pixel GPU compute FNV-1a verification against stock golden.
  - Upgraded Silicon DNA precision across all 4 SoCs: transition-edge coulomb regression (`DnaMath.counterTransitions`, eliminating MAX77775 plateau-phase slope bias), 8 A-B-B-A blocks (5 s coulomb / 6 s `s2mf301` sampled) with 12 s warmup and 1.8 s settle, symmetric intra-block external burst filtering (`DnaMath.isBurstContaminated`), per-segment `/proc/stat` CPU activity logging, clean in-flight frame pausing (`pauseRender`) across `te_curve` / DVFS stock↔UV transitions, bounded between-block thermal cooldown (`coolDownBetweenBlocks`), paired A-B-B-A GPU die temperature (`Stock → Curve` with drift-cancelled ΔT + separate test thermal range), explicit pixel-error vs. hardware-guard breakdown, and full per-block `.txt` analysis log sharing.
- **Native `.txt` Log Sharing via `FileProvider` & Android Sharesheet**:
  - Registered `androidx.core.content.FileProvider` (`res/xml/file_paths.xml`, `cacheDir/share/` with automatic stale-file pruning) and a unified `ShareFiles` helper attaching `Intent.EXTRA_STREAM` + `ClipData.newRawUri` + `FLAG_GRANT_READ_URI_PERMISSION` for rich Android 14+ Sharesheet previews.
  - Upgraded **Support Log**, **Auto-Sweep Log** (card and modal), **Interrupted Auto-Sweep Report**, and **Boot Module Log** (`aplicacao.log` in Settings) to share clean, timestamped `.txt` files directly via Android's Sharesheet (`Share log` / `Compartilhar log`).
- **Silicon Quality PNG Card & Direct PNG Sharing**:
  - Added `SiliconCardRenderer` to generate localized dry-ice frosted PNG summary cards (`1080×1350+`, auto-expanding for chips with many domains) for **Silicon Quality** (`EXYVOLT · SILICON QUALITY`) showing chip identity, overall reference margin, per-domain ASV group badges and segmented group bars, UV notices, and auxiliary fuse groups.
  - Upgraded both **Silicon DNA** and **Silicon Quality** (`Share PNG` / `Compartilhar PNG`) to render PNG cards into `FileProvider` storage, save a best-effort copy to `/sdcard/Download/ExyVolt/`, and immediately open Android's Sharesheet with live image thumbnail previews.

## [0.0.5-beta] - 2026-12-08

GPU Auto-Sweep guard precision hardening and codebase refinement release (`versionCode = 5`).

### Added
- **Multi-Layer GPU Auto-Sweep Precision Guards (`SweepGuards`)**:
  - **Clock Residency & Thermal/SIOP Verification**: Snapshots per-clock GPU active residency (`gpu_clock_stats` on Exynos 2600/1580, `interface/time_in_state` on Exynos 2400/1480), effective `max_freq`, `/sys/kernel/gpu/gpu_siop_max_clock`, and `thermal-gpufreq-0/cur_state` before and after every Phase 1 baseline/step and every Phase 2 3D validation window, distinguishing TMU thermal caps from SDHMS SIOP/QoS caps and performing bounded cooldown waits when hot top clocks throttle.
  - **Multi-Layer Kernel GPU Fault Detection**: Combines `te_gguard/parameters/fired`, pure read-only `/sys/kernel/gpu/gpu_info` hardware exception counters (`GHG_S`, `GPF_S`, `GTO_S`, `GRH_S`, `GRF_S` on Exynos 2600/2400, excluding benign `GCF_S`), incremental `dmesg` `sgpu` fault scanning (catching soft recoveries, skipped second timeouts, VM flush/KIQ errors, and page faults on all 4 SoCs), and `GLES32.glGetGraphicsResetStatus()` with `EGL_CONTEXT_OPENGL_ROBUST_ACCESS`.
  - **Live `fvmap` SRAM Verification**: Verifies `/sys/module/te_curve/parameters/table` (`readl` from live SRAM) after loading and after measurements so silent stock reverts by `te_gguard` can never pass undetected.
  - **100%-Coverage SDC Detection (`GpuBenchEngine`)**: Upgraded the Phase 1 compute kernel to stress VALU (FP32 FMA + INT32), SFU (`sqrt`), LDS shared SRAM (`shared` + `barrier()`), and global RMW accumulation across all chained dispatches (`uPass`), hashing 100% of all 65,536 lanes via 64-bit FNV-1a after every single sample and failing on null/uniform readbacks; Phase 2 now captures a stock-voltage 3D golden reference and validates 100% of framebuffer pixels against stock (catching frame-0 deterministic UV artifacts and dropped draws).
  - **Intermittent CLDVFS Knee Detection**: Evaluates both min-batch (< 98.0%) and confirmed median-batch (< 97.5%) throughput ratios without loosening safety margins.

### Fixed
- **Phase 2 Silent Stock Validation Fix**: Polls faults before locking each Phase 2 clock (reloading `te_curve` if an idle guard fired), attributes any fault during `lockGpuFreq` to the clock being entered, and verifies live `fvmap` SRAM before marking any clock validated.
- **Guaranteed PMIC Stock Bounce**: Forces a DVFS clock transition after `rmmod te_curve` before `settleFaults()` and before unloading `te_gguard` on sweep completion, cancellation, or crash recovery so the PMIC rail physically returns to stock before the guard is disarmed.
- **Baseline Integrity**: Validates `res2` return status, clock residency, and fault state on Phase 1 baseline, resetting `calibratedIters` and `stockGolden` cleanly on baseline retry.
- **Hardened `te_gguard` Kernel Modules (`s5e9945`, `s5e8855`, `s5e8845`)**: Replaced unsynchronized globals with lock-free 8-slot `passthru` tracking, atomic `fired` counter, serialized `te_act`/`status` updates, and a stock clock-bounce fallback when `cal_dfs_cached_get_rate()` returns `0`, with zero new kernel symbol imports.
- **Silicon DNA Guard Monitoring**: Polls `te_gguard`/`gpu_info`/`dmesg` faults across UV blocks so guard-triggered stock reverts immediately mark the curve `UNSTABLE` instead of measuring stock power as UV.
- **Localized Persistent-Shell Timeout**: Added `RootSessions.timeoutText()` to `RootSession.run()` timeout `ShellResult` so timeouts localize cleanly in English and Portuguese.
- **Concurrent Guard Watcher (`GuardTimeline` Precision)**: Polls `te_gguard/parameters/fired` every 250 ms alongside compute batches so a 5-second GPU hang pinpoints `t_fire` within ±0.25 s instead of inflating the lookback window across already-completed steps.
- **PointSweep Non-CLDVFS Safety & Monotonicity**: Applies the standard 2-step non-CLDVFS safety margin whenever a CLDVFS-eligible clock stops without hitting CLDVFS (e.g., `limite -12` or guard), and enforces bottom-up voltage monotonicity in `PointSweep.solve()` matching `SegmentSweep`.
- **Full-Window Auto-Sweep Log Modal**: Moved `DryIceMorphOverlay` into a dedicated edge-to-edge `Dialog` layer (preventing rectangular scrim clipping inside the tab pane and background bleed-through), with inset log framing and live auto-scroll during active sweeps.

## [0.0.4-beta] - 2026-12-08

Full Exynos 1480 (`s5e8845`, Galaxy A55) release (`versionCode = 4`), hardware-validated on `SM-A556E`.

### Added
- **Full Exynos 1480 (`s5e8845`, Galaxy A55 / `SM-A556E`, `android14-6.1` KMI 11) Support**:
  - Added out-of-tree GPL-2.0 kernel module sources in `kmod/s5e8845/` (`te_curve`, `te_gguard`, `te_rail`, `te_asv`) and bundled hardware-validated `.ko` binaries in `app/src/main/assets/modules/android14-6.1-s5e8845/` (`11/11` matching CRCs, `46/46` `fvmap` points clean against ECT and boot OPP, `6/6` ASV groups matching OTP, `7/7` PMIC rails at `0x17E0`, `te_gguard` kprobe armed).
  - Added `ChipProfiles.EXYNOS_1480` (Xclipse 530 `10e00000.sgpu`, 13 `fvmap` levels with 1:1 mapping for all 9 driver clocks 450–1300 MHz, `CPUCL0`/`CPUCL1` `policy0`/`policy4`, `acpm_idle_data` rails at `fvmap + 0x17E0`, IFPO-compensated GPU power, `s2mf301` sampled ADC fallback, mA current unit) and `AsvLayout.EXYNOS_1480` OTP decoding (`asv_s5e8845.h`).

### Fixed
- **Dashboard GPU UV Toggle Precision**: Split telemetry check (`CURVE_G3D` / `TelemetrySnapshot.gpuCurveActive`) so manual CPU-only curves applied in the Advanced tab never falsely report GPU undervolt as active on the Dashboard.

## [0.0.3-beta] - 2026-12-08

Full bilingual localization release (`versionCode = 3`), automatically following the Android system locale with English default fallback.

### Added
- **Bilingual UI & Core Localization (English default + Brazilian Portuguese)**:
  - Migrated all Android UI screens, components, navigation tabs, ViewModel messages, exported Silicon DNA PNG cards, and pure-Kotlin `core/` runtime status/progress/error messages (`CoreText`) to `res/values/strings.xml` (English default fallback) and `res/values-pt-rBR/strings.xml` (Brazilian Portuguese), backed by automated key and format-specifier parity checks (`StringsParityTest` and `CoreTextTest`).
  - Declared supported locales in `res/xml/locales_config.xml` so Android automatically matches the system language (falling back to English for unsupported locales) and exposes native Android 14+ per-app language selection in OS App Info.

## [0.0.2-beta] - 2026-12-08

Multi-SoC parity and porting-diagnostics release (`versionCode = 2`), hardware-validated on Exynos 2600 (SM-S947B), Exynos 2400 (SM-S926B), and Exynos 1580 (SM-A566E).

### Added
- **Exynos 2400 (`s5e9945`) & Exynos 1580 (`s5e8855`) Silicon Quality Parity**:
  - Full ASV OTP fuse decoding (`asv_s5e9945.h` 21-domain layout including `rawVer == 0 -> 3`; `asv_s5e8855.h` 12-domain `base + modify` nibble layout) and ECT `V*`/`M*` table parsing for voltage margins, max frequency caps, and OTP-vs-kernel cross-checks.
- **Exynos 1580 Power Calibration Parity & Loaded VBAT Sampling**:
  - Automatic fallback to concurrent driver ADC current + voltage sampling (`Source.SAMPLED`, 6 s segments) on devices without MAX77775 `fg_data` (e.g., `s2mf301`), using per-sample instantaneous `I_i * V_i` in both Silicon DNA and Power Calibration to eliminate load voltage-sag bias.
- **Porting-Grade Support Log (`SupportLog`)**:
  - Added read-only probes for `get_esca`, safe chip/SoC revisions, kernel ABI flags (`CONFIG_MODVERSIONS`, `CFI_CLANG`, `SHADOW_CALL_STACK`, `LTO_CLANG`, `KPROBES`, page size), `dsufreq`, full `sgpu`/`mali` `interface/*` and busy/utilization nodes, thermal cooling devices, SDHMS/SIOP state, battery/fuel-gauge nodes, and DT PMIC rail offsets/names.
  - Added automatic `## RESUMO DE PORTABILIDADE` readiness summary to support logs for single-capture onboarding of new SoCs and kernels.

### Fixed
- **Exynos 2400 GPU Power Attribution**: Compensated `devfreq/interface/time_in_state` IFPO residency inflation using `/sys/kernel/gpu/gpu_busy` (fallback `interface/current_utilization`), allowing `SocAttribution` to learn idle battery baseline cleanly on Exynos 2400.
- **Codebase Audit Hardening**:
  - Fixed cancellation propagation (`CancellationException`), GPU benchmark thread-safety and GL teardown, `FuelGaugeProbe` deduplication, `BatteryInfo` CISD parsing edge cases, `FvmapMath`/`CurveCards` domain handling, and `KernelViewModel` stale-state and lifecycle cleanup.
  - Removed dead code, unused imports, and stale documentation references.

## [0.0.1-beta] - 2026-12-07

First Beta release (`versionCode = 1`, signed with the dedicated ExyVolt release keystore).

### Added
- **Multi-SoC Exynos Architecture**:
  - Dedicated `ChipProfile` support for **Exynos 2600** (`s5e9965`, `android16-6.12`), **Exynos 2400** (`s5e9945`, `android14-6.1`), and **Exynos 1580** (`s5e8855`, `android15-6.6`).
  - Automatic ELF64 `.ko` patching (`Auto-Adapt`) for `vermagic` and KMI symbol CRCs inside private app storage, plus mandatory read-only kernel load/unload verification before unlocking hardware controls.
  - Sanitized support-log collector (`SupportLog`) covering device properties, exported symbols, kprobe targets, OPP tables, reboot diagnostics, and ECT/kernel config annexes.
- **GPU Auto-Sweep & Undervolting**:
  - Pointwise CLDVFS sweep (`PointSweep`) on Exynos 2600 and per-clock interpolated sweep (`SegmentSweep`) on Exynos 2400 and 1580, with GLES 3.1 compute/render Phase 2 validation.
  - `GuardTimeline` delayed-hang attribution and `SweepCrash` post-reboot crash reports with automatic per-clock reboot caps.
  - 15-second live confirmation dialog with automatic rollback and `te_gguard` kprobe recovery protection.
  - Manual point-by-point `fvmap` editor for GPU and CPU clusters (CPU capped and never auto-applied at boot).
  - Optional KernelSU / Magisk boot module with 10-minute anti-bootloop protection and per-chip boot script generation.
- **Silicon DNA**:
  - Real-world UV savings benchmark using 6 A-B-B-A blocks, 95% Student-t confidence interval, MAX77775 coulomb counter integration (`QH:QL`) with driver-current fallback, and shareable PNG report export.
- **Power, Thermal & Silicon Diagnostics (X-Ray)**:
  - Per-block dynamic power breakdown (Exynos Profiler coefficients, zero uncalibrated leakage distortion) with A-B-B-A CPU battery calibration and battery-reconciled SoC attribution (`SocAttribution`) under heavy CPU or GPU load.
  - Live PMIC voltage rail viewer (`te_rail`) for ESCA (Exynos 2600, 1580) and ACPM (Exynos 2400).
  - Battery telemetry and Samsung CISD health history.
  - Instant SIOP toggle (`ssrm.disable`) with automatic SDHMS restart and pending-state detection (`SiopSync`), plus Battery Bypass (Slate Mode).
  - Read-only Silicon Quality (`te_asv`): ASV groups, ASV-G3 fuse decoding (Exynos 2600), and cross-checks against ECT and boot OPP tables.
- **Clocks & Governors (System)**:
  - Per-domain CPU and GPU min/max sliders with per-boot user request persistence (`ClockRequests`) and thermal/system cap attribution (`thermal-cpufreq-*`, `thermal-gpufreq-0`).
  - CPU governor selector and `sgpu` sub-governor selector (`conservative`, `interactive`, `profiler`, `static`), protecting against generic GPU devfreq kernel panics.
- **UI & Build Infrastructure**:
  - Frosted-glass Jetpack Compose UI with customizable Dashboard cards, live 8-bit MHz-vs-mV oscilloscope, persistent single-session root shell (`RootSession`), and R8 release shrinking (`-dontobfuscate`).
- **Project Restructuring**:
  - Migrated to dedicated release signing (`keystore.properties`), reset `versionCode` to `1`, translated codebase comments and documentation to English with bilingual READMEs, and licensed under GPL-3.0 (app) / GPL-2.0 (`kmod/`).
