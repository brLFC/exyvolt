# Changelog

All notable changes to ExyVolt are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and this project adheres to Semantic Versioning with pre-release tags (`0.0.1-beta`, etc.).

## [Unreleased]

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
