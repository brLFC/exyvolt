English | [Português (BR)](README.pt-BR.md)

# ExyVolt

Voltage, frequency, governor, and power/thermal manager for rooted Samsung Exynos devices, built with Kotlin and Jetpack Compose.

> [!NOTE]
> **Beta status (`0.0.8-beta`)**: ExyVolt directly interacts with Exynos DVFS voltage tables (`fvmap`), thermal policies, and kernel modules. Review [SECURITY.md](SECURITY.md) before applying any voltage or thermal changes.

## Supported Devices & SoCs

ExyVolt bundles GKI kernel modules scoped to specific Exynos SoCs and Android GKI KMI branches. Unsupported chips can still run read-only diagnostics and generate a redacted support log to aid porting.

| SoC | Codename | GKI KMI | GPU | Auto-Sweep | PMIC Rails (`te_rail`) | Silicon Quality |
| --- | --- | --- | --- | --- | --- | --- |
| **Exynos 2600** | `s5e9965` | `android16-6.12` (KMI 6, 4k) | Xclipse 960 | Pointwise CLDVFS + 3D | ESCA regulator table | Full ASV-G3 + fuse/OPP check |
| **Exynos 2400** | `s5e9945` | `android14-6.1` (KMI 11) | Xclipse 940 | Per-clock SegmentSweep + 3D | ACPM requested voltage + minlock | Full ASV + ECT `V*`/OPP check |
| **Exynos 1580** | `s5e8855` | `android15-6.6` (KMI 8, 4k) | Xclipse 540 | Per-clock SegmentSweep + 3D | ESCA regulator table | Full ASV (`+modify`) + ECT/OPP check |
| **Exynos 1480** | `s5e8845` | `android14-6.1` (KMI 11) | Xclipse 530 | Per-clock SegmentSweep + 3D | Requested voltage (`0x17E0`) + minlock | Full ASV (`+modify`) + ECT `V*`/OPP check |

## Features

- **Curves (GPU tests and manual adjustments)**:
  - Measures each GPU clock in 6.25 mV steps down to the CLDVFS throughput wall or first instability (`PointSweep` on Exynos 2600; interpolated `SegmentSweep` on Exynos 2400, 1580, and 1480), using a 100%-lane VALU/SFU/LDS compute kernel with per-sample 64-bit checksums, followed by full-framebuffer 3D render validation checked against a stock-voltage golden reference.
  - Multi-layer precision guards verify per-clock active residency (`gpu_clock_stats` / `time_in_state`), TMU cooling and SIOP caps, live `fvmap` SRAM integrity, `te_gguard` triggers, read-only `gpu_info` hardware fault counters, incremental `dmesg` `sgpu` faults, `GLES32.glGetGraphicsResetStatus()`, a dynamic per-chip GPU Vmin floor (`max(450 mV, bottomStockUv - 31.25 mV)`), and temporary userspace `/sys/kernel/gpu/gpu_max_clock` HyPer isolation (keeping kernel TMU, AFM, and PMIC `SMPL_WARN` fully active).
  - No hardcoded preset curves: every curve is measured on the target device and fingerprinted to its stock `fvmap` table.
  - `GuardTimeline` attributes delayed `sgpu` job-timeout hangs to the responsible step; `SweepCrash` detects reboots or process kills mid-sweep, collects reboot diagnostics (`reset_reason`, `boot_reset`, `last_kmsg`), and records per-clock caps for subsequent runs.
  - Every new curve requires **15-second confirmation**. On timeout the previous curve returns; if Android kills the app first, a separate root process returns CPU and GPU to stock voltage within 45 seconds. GPU curves also arm `te_gguard`, a kprobe guard that restores stock GPU voltages *before* `amdgpu_device_gpu_recover` executes.
  - **Quick Phase 2 Re-Validation (~60 s)**: Re-verify a saved `curva.txt` through the full `Heavy3dBench` + `SweepGuards` 3D pipeline (with automatic +5 recovery bumps) without repeating Phase 1.
  - **Profiles**. Profiles capture active voltage points for each CPU cluster and the GPU, known clock requests, supported CPU governors, the `sgpu` sub-governor and SIOP state per SoC. Confirm both curves within 15 seconds to apply the other settings. Legacy profiles preserve live CPU voltages. Save again to include them. Import, export and `curva.txt` remain GPU-only.
  - Optional KernelSU / Magisk boot module with **10-minute stability check** (if the phone restarts within 10 minutes of applying the curve, the next boots skip it until you reset the counter; Android still starts normally, and manual CPU UV is never applied at boot).
- **Silicon DNA & Multi-Clock Efficiency Map**:
  - Measures real-world power savings of the Sweep-measured curve at any user-selected undervolted GPU clock (including interpolated clocks on Exynos 2400/1580, or automatic proportional safe-band pick) using a tier-scaled pure-rasterization Deferred PBR + soft shadows + dynamic clustered lights + compute + bloom workload (`1152p`/24 lights on Xclipse 960/940 tuned to 3DMark Wild Life Extreme's ~12–13 W envelope; `1080p`/20 lights on Xclipse 540/530), 8 A-B-B-A interleaved blocks with transition-edge coulomb integration, symmetric external-burst rejection, per-segment CPU load tracking, between-block thermal recovery (including an 88 °C software thermal guard), paired Stock-vs-UV GPU die temperature, a 95% Student-t confidence interval, and shareable `.png` card + per-block `.txt` log.
  - **Efficiency Map**: Automatically measures up to 3 well-spaced clocks in **High → Mid → Low** order (testing the peak clock first while cold, with adaptive ≤52 °C cooldowns between clocks, 4 A-B-B-A blocks each) and shares a 1080×1350 bar-chart PNG card + combined `.txt` log.
  - Uses the MAX77775 fuel-gauge 32-bit coulomb counter (`QH:QL` registers) when available, falling back to sampled driver current (`s2mf301`), and shares localized 1080×1350 PNG summary cards directly via Android's Sharesheet.
- **Monitor (Power and Chip)**:
  - Real-time (~1 s) per-block power estimates aligned to hardware-integrated battery energy (MAX77775 `QH:QL` coulomb counter on Exynos 2600/2400, trapezoidal window ADC on Exynos 1580/1480), scale-invariant continuous conservation-of-energy MAP attribution (`SocAttribution`) with live backlight-compensated session baseline, IFPO-compensated GPU utilization on Exynos 2400/1480, PMIC-efficiency-adjusted rail current, optional mixed-ARM64 CPU cluster calibration, and **live 60-second Power & Thermal Sparklines** with CSV export. The GPU estimate weights each frequency and squared voltage pair by its active duration. Individual blocks are modeled, with no direct per-block power measurement.
  - Live PMIC voltage rail inspection (`te_rail`) showing active voltage, bounds, cold compensation, and cross-domain minlocks.
  - Detailed battery telemetry and Samsung CISD lifetime health history.
  - **SIOP and charging**. The switch reads the Samsung service configuration. ExyVolt verifies the service directory and checks the saved setting after SDHMS restarts. An unreadable setting appears as unavailable. Battery Bypass (Slate Mode) has a separate switch.
  - Read-only **Silicon Quality** (`te_asv`): kernel ASV groups, OTP fuse decoding across Exynos 2600 (`asv_s5e9965`), Exynos 2400 (`asv_s5e9945`), Exynos 1580 (`asv_s5e8855`), and Exynos 1480 (`asv_s5e8845`), cross-checks against ECT (`G3_ASVG`, `V*`, `M*`) and boot OPP tables, and one-tap PNG summary card sharing.
- **Clocks and governors**:
  - Per-domain CPU and GPU min/max clock range sliders with per-boot user request persistence (`ClockRequests`) and thermal/system ceiling attribution.
  - CPU governor selector and `sgpu` sub-governor control (`conservative`, `interactive`, `profiler`, `static`), keeping the GPU safely inside `sgpu_governor` (generic devfreq governors trigger kernel panics on Samsung `sgpu`).
- **Auto-Adapt & Support Log**:
  - Automatically patches bundled `.ko` files inside app storage (ELF64 `vermagic` and KMI symbol CRCs harvested from device vendor/system modules) and verifies load/unload with the running kernel before unlocking hardware controls.
  - Shares sanitized `.txt` logs directly via Android's Sharesheet across Support Log, Auto-Sweep, Interrupted Sweep reports, and Boot logs.
- **Customizable Bilingual Dashboard**:
  - Edit Home to arrange the dashboard. Profiles shows the current CPU and GPU voltage modes and lets you apply saved settings from the list. Factory resets CPU and GPU voltages and clock limits together. The GPU switch on Home leaves CPU voltages alone. Use Curves for Auto-Sweep and manual tuning, Monitor for power and chip data, and Clocks to set limits and governors. The information buttons explain each section. Light and dark themes also apply to PNG reports. Available in English and Brazilian Portuguese.

## Kernel Modules & Source Transparency

ExyVolt loads four small GPL-2.0 kernel modules (`te_asv`, `te_curve`, `te_gguard`, `te_rail`) tailored to each chip family:

- **Exynos 2600 (`s5e9965`, `android16-6.12`)**, **Exynos 2400 (`s5e9945`, `android14-6.1`)**, **Exynos 1580 (`s5e8855`, `android15-6.6`)**, and **Exynos 1480 (`s5e8845`, `android14-6.1`)**: Full GPL-2.0 C sources live in [`kmod/s5e9965/`](kmod/s5e9965/), [`kmod/s5e9945/`](kmod/s5e9945/), [`kmod/s5e8855/`](kmod/s5e8855/), and [`kmod/s5e8845/`](kmod/s5e8845/), along with the out-of-tree build recipe ([`kmod/build.sh`](kmod/build.sh)) and KMI symbol extractor ([`kmod/kmi_symvers.sh`](kmod/kmi_symvers.sh)).
- **Upcoming SoCs (`s5e9955` Exynos 2500 / `s5e9925` Exynos 2200)**: Safely recognized in read-only mode to guide one-tap Support Log exports without loading foreign kernel modules (see [`docs/porting-exynos.md`](docs/porting-exynos.md)).

## Requirements

- Rooted Samsung Exynos device (KernelSU / KernelSU Next, Magisk, or APatch)
- Android 14+ (API 34+)
- Matching Exynos SoC and Android GKI KMI branch for hardware controls (read-only diagnostics work on any rooted device)

## Building from Source

These steps are for an x86-64 computer running Linux or Windows.

### Prerequisites

- [JDK 17](https://adoptium.net/temurin/releases/?version=17)
- Android SDK, from [Android Studio](https://developer.android.com/studio) or the command-line tools, with `platforms;android-35` and `build-tools;34.0.0`
- [Gradle](https://gradle.org/install/) 9.9 or newer on your `PATH` (CI uses 9.9.3; the repository has no wrapper)
- Git

If you use the command-line tools, install the SDK packages and accept the licenses:

```bash
sdkmanager "platforms;android-35" "build-tools;34.0.0"
sdkmanager --licenses
```

### Linux

Adjust the two paths to your installation:

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-amd64
export ANDROID_HOME="$HOME/Android/Sdk"

git clone https://github.com/brLFC/exyvolt.git
cd exyvolt
gradle :app:assembleRelease :app:testReleaseUnitTest
```

### Windows (PowerShell)

Adjust the two paths to your installation:

```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-17"
$env:ANDROID_HOME = "$env:LOCALAPPDATA\Android\Sdk"

git clone https://github.com/brLFC/exyvolt.git
cd exyvolt
gradle :app:assembleRelease
```

Some unit tests run Unix shell scripts. To run `:app:testReleaseUnitTest` on Windows, use WSL and follow the Linux steps.

### Installing Your Build

The APK is written to `app/build/outputs/apk/release/app-release.apk`. With USB debugging enabled:

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```

Android does not install your build over an official APK, because the signing keys differ. Uninstall the official one first, which erases the app's curves and settings.

### Release Signing

To sign release builds with a dedicated keystore, create a gitignored `keystore.properties` file in the repository root:

```properties
storeFile=/path/to/exyvolt-release.jks
storePassword=...
keyAlias=exyvolt
keyPassword=...
```

On Windows, write the path with forward slashes (`C:/keys/exyvolt-release.jks`). When `keystore.properties` is absent, Gradle falls back to the debug signing configuration for local development.

### Pre-Release Checks & R8 Retrace

Run the repository hygiene check on Linux or WSL (add `--with-tests` to include unit tests):

```bash
scripts/check.sh --with-tests
```

Release builds shrink code via R8 without obfuscation (`-dontobfuscate`). To map bytecode line numbers from a release stack trace back to Kotlin source lines using the matching `mapping.txt`:

```bash
J=$(find ~/.gradle/caches/modules-2 -name 'builder-8.7.3.jar' | head -1)
"$JAVA_HOME/bin/java" -cp "$J" com.android.tools.r8.retrace.Retrace \
  app/build/outputs/mapping/release/mapping.txt stacktrace.txt
```

To build on the phone itself with Termux (ARM64), see [AGENTS.md](AGENTS.md#3-build-test--local-release-commands).

## Documentation

- [Architecture Overview](docs/architecture.md)
- [Porting ExyVolt to New Exynos SoCs](docs/porting-exynos.md)
- [Security & Hardware Safety Model](SECURITY.md)
- [Changelog](CHANGELOG.md)
- [Developer & Agent Guidelines](AGENTS.md)

## License

- The ExyVolt Android application is licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).
- The Linux kernel module sources under [`kmod/`](kmod/) are licensed under **GPL-2.0** (`SPDX-License-Identifier: GPL-2.0`).
