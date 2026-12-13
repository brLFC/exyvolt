# ExyVolt Architecture

ExyVolt is structured into three layers: pure-Kotlin domain logic (`app/src/main/java/com/exyvolt/app/core/`), a Jetpack Compose UI (`app/src/main/java/com/exyvolt/app/ui/`), and chip-specific Linux kernel modules (`kmod/` and `app/src/main/assets/modules/`).

## 1. Core Layer (`com.exyvolt.app.core`)

### Hardware Abstraction & Policy
- **`ChipProfile.kt` / `HardwareSpec.kt`**: Centralizes per-SoC topology (`EXYNOS_2600`, `EXYNOS_2400`, `EXYNOS_1580`): GPU devfreq path, OPP debugfs directory, CPU clusters (`policy*`, core masks, thermal zones, `fvmap` offsets), `te_curve` parameter names, current units (`mA` vs `uA`), and sweep mode.
- **`RootShell.kt` / `ProbePolicy`**: Manages a persistent single-process `su` session (`RootSession`) with sentinel framing and subshell isolation per command. Every shell command and write path is checked against `ProbePolicy` before execution.
- **`TickScripts.kt`**: Generates shell-builtin-only polling scripts (zero external forks per tick except `id -u` fallback and CISD `head`) so live telemetry has minimal CPU/power overhead.

### Kernel Module Adaptation (`ModuleEngine.kt`, `KmiMath.kt`, `ModuleOutput.kt`)
Samsung Exynos kernels enforce strict `vermagic` and `CONFIG_MODVERSIONS` symbol CRC matching:
1. Each bundled directory under `app/src/main/assets/modules/<kmi>/` carries a `set.prop` declaring `kmi=`, `socs=`, `modules=`, and optional `stage=validacao`.
2. `ModuleEngine` parses each `.ko` as an ELF64 relocatable object (`parseElfModule`), extracting `.modinfo` (`vermagic`), `.gnu.linkonce.this_module` (`struct module` size), `__versions` (versioned CRCs), and `.symtab` (`allImports`, including unversioned vendor boot symbols).
3. On-device, Auto-Adapt scans `/vendor_dlkm` and `/system_dlkm` modules to verify `struct module` size agreement, harvest live CRCs, and cross-check unversioned symbols against `/proc/kallsyms`.
4. Patched `.ko` copies are written strictly inside private app storage, then verified via a read-only load/unload cycle (`testModulesInKernel`) before the app unlocks hardware controls.

### Voltage Tuning & GPU Auto-Sweep
- **`FvmapMath.kt`**: Parses `te_curve` table output, computes 6.25 mV step vectors, caps drops at `-20` steps (`-125 mV`) with a `450 mV` floor, and fingerprints each curve to the device's stock G3D `fvmap` table.
- **`SweepPlan.kt` & `AutoSweepEngine.kt`**:
  - **`PointSweep` (Exynos 2600)**: Tests each GPU `fvmap` point directly using CLDVFS throughput walls (at >= 509 MHz) or error thresholds + 2-step margin, then runs GLES 3.1 compute/render Phase 2 validation (`GpuBenchEngine.kt`).
  - **`SegmentSweep` (Exynos 2400 & 1580)**: Where driver clocks sit between `fvmap` anchors, drops the defining anchor pair together so interpolated voltage falls by exactly one 6.25 mV step per iteration, then solves a monotonic final table honoring every clock's tightest passing limit.
- **`GuardTimeline.kt`**: Tracks when each undervolt step was live against `te_gguard`'s firing counter so delayed `sgpu` job-timeout hangs (2.5–5 s) blame the right step rather than the subsequent clock's baseline.
- **`SweepCrash.kt`**: Persists a pre-step breadcrumb (`phase`, clock, step, voltage, hashed `boot_id`, pid, timestamps) before each test. On restart, distinguishes same-boot process kills from kernel/watchdog reboots, gathers read-only reboot diagnostics (`/proc/reset_reason`, `persist.sys.boot.reason.history`, `/proc/boot_reset`, `/proc/last_kmsg`), and records per-clock caps (`crash_caps.txt`) so subsequent sweeps stop one step above the rebooting point.

### Power Modeling, Calibration & Silicon DNA
- **`PowerModel.kt`**: Implements the Exynos Profiler dynamic power cost (`coeff * f * V^2` scaled to mW) from `/proc/stat`, `cpufreq/stats/time_in_state`, and GPU clock stats, using boot OPP voltages (or live `te_curve` voltages when active). Uncalibrated kernel leakage terms are intentionally excluded.
- **`PowerCalibration.kt` / `PowerCalibrationEngine.kt`**: Measures each CPU cluster against the battery using interleaved A-B-B-A blocks (canceling thermal and voltage drift) and solves per-cluster dynamic scale factors with 95% confidence intervals. Uses the MAX77775 coulomb counter when exposed, falling back seamlessly to concurrent live ADC `current_now` + `voltage_now` sampling on fuel gauges without `fg_data` (such as Exynos 1580 `s2mf301`).
- **`SocAttribution.kt`**: Because GPU power per active millisecond varies up to ~18x depending on shader vs. compute workload, active GPU and heavy CPU loads are reconciled directly against discharging battery power minus a learned idle baseline (`power_base_mw`), splitting simultaneous CPU+GPU gaps by relative uncertainty.
- **`DnaMath.kt` / `SiliconDnaEngine.kt`**: Measures real-world power savings of the user's GPU undervolt curve across 6 A-B-B-A blocks with Student-t 95% confidence intervals, integrating MAX77775 `QH:QL` coulomb counter readings via `assets/scripts/dna_sample.sh` (with driver current fallback).

### Silicon Quality, Clocks & Thermal Control
- **`SiliconMath.kt`**: Parses `te_asv` outputs, decodes per-SoC `struct asv_tbl_info` fuse words (`EXYNOS_2600`, `EXYNOS_2400`, `EXYNOS_1580`) and ECT reference tables (`G3_ASVG_<v>`, `V<domain>`, and `M<domain>`), and cross-checks live `fvmap` against immutable debugfs boot OPP tables (`FvTrust.CLEAN / SHIFTED / ALTERED / UNVERIFIED`) so pre-existing boot UV never masquerades as stock silicon margin.
- **`RailParser.kt`**: Parses both ESCA regulator table dumps (Exynos 2600, 1580) and ACPM `acpm_idle_data` voltage requests (Exynos 2400).
- **`ClockRequests.kt`**: Tracks per-boot requested CPU/GPU min/max bounds (`clock_requests.txt`) and attributes kernel-imposed caps to thermal cooling devices (`thermal-cpufreq-*`, `thermal-gpufreq-0`) or system/QoS boosts.
- **`SiopSync.kt`** reads the owner-user SDHMS marker through the system mount at `/proc/1/root/data/data/com.sec.android.sdhms/ssrm.disable`. An app-scoped root shell can inherit a private `/data/data` mount, including through the `/data/user/0` alias. Never create the package directory. Before writing, compare it with the directory seen by the running SDHMS process. Verify the marker, service restart and final readback. The switch reflects the saved configuration. A marker newer than the service start time is pending.

## 2. Kernel Modules (`kmod/`)

Four GPL-2.0 out-of-tree modules interface with Exynos ACPM/ESCA SRAM and `sgpu`:
- **`te_asv`**: Read-only ASV group (`cal_asv_get_grp`) and secure SMC fuse reader.
- **`te_curve`**: Validates `fvmap` headers, bounds, frequencies, and stock voltages before applying negative 6.25 mV offsets; restores untouched written entries on unload.
- **`te_gguard`**: Registers a kprobe on `amdgpu_device_gpu_recover` to restore stock G3D `fvmap` values and bounce the firmware clock (`cal_dfs_set_rate`) prior to driver recovery.
- **`te_rail`**: Read-only PMIC voltage rail inspector (ESCA regulator SRAM on 2600/1580; ACPM `acpm_idle_data` on 2400), reading byte-by-byte to avoid unaligned device-memory faults.

## 3. UI Layer (`com.exyvolt.app.ui`)

- Single-Activity Jetpack Compose app (`MainActivity.kt`) backed by `KernelViewModel.kt` exposing an `@Immutable` `KernelUiState` `StateFlow`.
- All hardware-mutating operations run under `hwMutex` with clear visual feedback (`ActivityBar`, `SuccessToast`, 15-second confirmation overlay).
- Four top-level tabs in `FloatingGlassDock`:
  1. **Dashboard** (`DashboardScreen.kt`, `CurveCards.kt`, `DashLayout.kt`) — reorderable cards and interactive 8-bit GPU curve oscilloscope.
  2. **Sweep** (`SweepScreen.kt`, `SiliconCards.kt`) — Auto-Sweep, Silicon DNA, and manual point-by-point `fvmap` editor.
  3. **X-Ray** (`DiagnosticsScreen.kt`, `PowerBlocksCard.kt`, `SiliconCards.kt`) — per-block power, calibration, SIOP, battery bypass, PMIC rails, battery CISD details, and Silicon Quality.
  4. **System** (`SystemScreen.kt`) — CPU/GPU clock range sliders, CPU governors, and `sgpu` sub-governors.
- Settings drawer (`SettingsScreen.kt`) and gated onboarding (`WelcomeScreen.kt`) manage Auto-Adapt, kernel verification, KernelSU boot module installation, and sanitized support log export.
