English | [Português (BR)](README.pt-BR.md)

# ExyVolt

Voltage, frequency, governor, and power/thermal manager for rooted Samsung Exynos devices, built with Kotlin and Jetpack Compose.

> [!NOTE]
> **Beta status (`0.0.5-beta`)**: ExyVolt directly interacts with Exynos DVFS voltage tables (`fvmap`), thermal policies, and kernel modules. Review [SECURITY.md](SECURITY.md) before applying any voltage or thermal changes.

## Supported Devices & SoCs

ExyVolt bundles GKI kernel modules scoped to specific Exynos SoCs and Android GKI KMI branches. Unsupported chips can still run read-only diagnostics and generate a redacted support log to aid porting.

| SoC | Codename | GKI KMI | GPU | Auto-Sweep | PMIC Rails (`te_rail`) | Silicon Quality |
| --- | --- | --- | --- | --- | --- | --- |
| **Exynos 2600** | `s5e9965` | `android16-6.12` (KMI 6, 4k) | Xclipse 960 | Pointwise CLDVFS + 3D | ESCA regulator table | Full ASV-G3 + fuse/OPP check |
| **Exynos 2400** | `s5e9945` | `android14-6.1` (KMI 11) | Xclipse 940 | Per-clock SegmentSweep + 3D | ACPM requested voltage + minlock | Full ASV + ECT `V*`/OPP check |
| **Exynos 1580** | `s5e8855` | `android15-6.6` (KMI 8, 4k) | Xclipse 540 | Per-clock SegmentSweep + 3D | ESCA regulator table | Full ASV (`+modify`) + ECT/OPP check |
| **Exynos 1480** | `s5e8845` | `android14-6.1` (KMI 11) | Xclipse 530 | Per-clock SegmentSweep + 3D | Requested voltage (`0x17E0`) + minlock | Full ASV (`+modify`) + ECT `V*`/OPP check |

## Features

- **GPU Auto-Sweep & Undervolting**:
  - Measures each GPU clock in 6.25 mV steps down to the CLDVFS throughput wall or first instability (`PointSweep` on Exynos 2600; interpolated `SegmentSweep` on Exynos 2400, 1580, and 1480), using a 100%-lane VALU/SFU/LDS compute kernel with per-sample 64-bit checksums, followed by full-framebuffer 3D render validation checked against a stock-voltage golden reference.
  - Multi-layer precision guards verify per-clock active residency (`gpu_clock_stats` / `time_in_state`), TMU cooling and SIOP caps, live `fvmap` SRAM integrity, `te_gguard` triggers, read-only `gpu_info` hardware fault counters, incremental `dmesg` `sgpu` faults, and `GLES32.glGetGraphicsResetStatus()`.
  - No hardcoded preset curves: every curve is measured on the target device and fingerprinted to its stock `fvmap` table.
  - `GuardTimeline` attributes delayed `sgpu` job-timeout hangs to the responsible step; `SweepCrash` detects reboots or process kills mid-sweep, collects reboot diagnostics (`reset_reason`, `boot_reset`, `last_kmsg`), and records per-clock caps for subsequent runs.
  - Every live voltage change requires **15-second confirmation** (auto-reverts on timeout) and automatically arms `te_gguard`, a kprobe guard that restores stock GPU voltages *before* `amdgpu_device_gpu_recover` executes.
  - Optional KernelSU / Magisk boot module with **10-minute anti-bootloop protection** (a failed boot within the stabilization window blocks future boots until reset; manual CPU UV is never applied at boot).
- **Silicon DNA**:
  - Measures real-world power savings of the Sweep-measured curve using 6 A-B-B-A interleaved blocks and a 95% Student-t confidence interval.
  - Uses the MAX77775 fuel-gauge 32-bit coulomb counter (`QH:QL` registers) when available, falling back to sampled driver current.
- **X-Ray (Power & Silicon Diagnostics)**:
  - Per-block dynamic power breakdown using Exynos Profiler coefficients, optional CPU cluster calibration against the battery (hardware coulomb counter on MAX77775 or live ADC current + voltage fallback on `s2mf301`), IFPO-compensated GPU utilization on Exynos 2400 and 1480, and battery-reconciled SoC attribution (`SocAttribution`) under heavy CPU/GPU load.
  - Live PMIC voltage rail inspection (`te_rail`) showing active voltage, bounds, cold compensation, and cross-domain minlocks.
  - Detailed battery telemetry and Samsung CISD lifetime health history.
  - Instant **SIOP** toggle (`ssrm.disable`) with automatic SDHMS restart and pending-state verification (`SiopSync`), plus **Battery Bypass** (Slate Mode).
  - Read-only **Silicon Quality** (`te_asv`): kernel ASV groups, OTP fuse decoding across Exynos 2600 (`asv_s5e9965`), Exynos 2400 (`asv_s5e9945`), Exynos 1580 (`asv_s5e8855`), and Exynos 1480 (`asv_s5e8845`), and cross-checks against ECT (`G3_ASVG`, `V*`, `M*`) and boot OPP tables.
- **System (Clocks & Governors)**:
  - Per-domain CPU and GPU min/max clock range sliders with per-boot user request persistence (`ClockRequests`) and thermal/system ceiling attribution.
  - CPU governor selector and `sgpu` sub-governor control (`conservative`, `interactive`, `profiler`, `static`), keeping the GPU safely inside `sgpu_governor` (generic devfreq governors trigger kernel panics on Samsung `sgpu`).
- **Auto-Adapt & Support Log**:
  - Automatically patches bundled `.ko` files inside app storage (ELF64 `vermagic` and KMI symbol CRCs harvested from device vendor/system modules) and verifies load/unload with the running kernel before unlocking hardware controls.
  - Exports a sanitized, read-only support log for troubleshooting and porting new Exynos SoCs.
- **Customizable Bilingual Dashboard**:
  - Frosted-glass UI with reorderable cards, a live 8-bit MHz-vs-mV GPU voltage oscilloscope, and full **English** (default fallback) and **Brazilian Portuguese** UI localization following the Android system language.

## Kernel Modules & Source Transparency

ExyVolt loads four small GPL-2.0 kernel modules (`te_asv`, `te_curve`, `te_gguard`, `te_rail`) tailored to each chip family:

- **Exynos 2400 (`s5e9945`, `android14-6.1`)**, **Exynos 1580 (`s5e8855`, `android15-6.6`)**, and **Exynos 1480 (`s5e8845`, `android14-6.1`)**: Full C sources live in [`kmod/s5e9945/`](kmod/s5e9945/), [`kmod/s5e8855/`](kmod/s5e8855/), and [`kmod/s5e8845/`](kmod/s5e8845/), along with the out-of-tree build recipe ([`kmod/build.sh`](kmod/build.sh)) and KMI symbol extractor ([`kmod/kmi_symvers.sh`](kmod/kmi_symvers.sh)).
- **Exynos 2600 (`s5e9965`, `android16-6.12`)**: Currently ships prebuilt `.ko` binaries in [`app/src/main/assets/modules/android16-6.12/`](app/src/main/assets/modules/android16-6.12/) only; source parity for `s5e9965` is tracked as future work.

## Requirements

- Rooted Samsung Exynos device (KernelSU / KernelSU Next, Magisk, or APatch)
- Android 14+ (API 34+)
- Matching Exynos SoC and Android GKI KMI branch for hardware controls (read-only diagnostics work on any rooted device)

## Building from Source

### Prerequisites

- JDK 17 (`JAVA_HOME`)
- Android SDK (`ANDROID_HOME`, `compileSdk 35`)
- Gradle 8.x

### Release Build & Unit Tests

```bash
gradle :app:assembleRelease :app:testReleaseUnitTest
```

On Termux (ARM64 on-device builds), pass Termux's native `aapt2`:

```bash
export JAVA_HOME="$PREFIX/lib/jvm/java-17-openjdk"
export ANDROID_HOME="$HOME/android-sdk"
gradle :app:assembleRelease :app:testReleaseUnitTest \
  -Pandroid.aapt2FromMavenOverride="$PREFIX/bin/aapt2"
```

### Release Signing

To sign release builds with a dedicated keystore, create a gitignored `keystore.properties` file in the repository root:

```properties
storeFile=/path/to/exyvolt-release.jks
storePassword=...
keyAlias=exyvolt
keyPassword=...
```

When `keystore.properties` is absent, Gradle falls back to the debug signing configuration for local development.

### Pre-Release Checks & R8 Retrace

Run the repository hygiene check (add `--with-tests` to include unit tests):

```bash
scripts/check.sh --with-tests
```

Release builds shrink code via R8 without obfuscation (`-dontobfuscate`). To map bytecode line numbers from a release stack trace back to Kotlin source lines using the matching `mapping.txt`:

```bash
J=$(find ~/.gradle/caches/modules-2 -name 'builder-8.7.3.jar' | head -1)
"$JAVA_HOME/bin/java" -cp "$J" com.android.tools.r8.retrace.Retrace \
  app/build/outputs/mapping/release/mapping.txt stacktrace.txt
```

## Documentation

- [Architecture Overview](docs/architecture.md)
- [Porting ExyVolt to New Exynos SoCs](docs/porting-exynos.md)
- [Security & Hardware Safety Model](SECURITY.md)
- [Changelog](CHANGELOG.md)
- [Developer & Agent Guidelines](AGENTS.md)

## License

- The ExyVolt Android application is licensed under the **GNU General Public License v3.0** — see [LICENSE](LICENSE).
- The Linux kernel module sources under [`kmod/`](kmod/) are licensed under **GPL-2.0** (`SPDX-License-Identifier: GPL-2.0`).
