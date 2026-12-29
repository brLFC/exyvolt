# Security & Hardware Safety Policy

ExyVolt requires root privileges and interacts with low-level Exynos kernel subsystems. Because an unsafe write or sysfs read on Samsung Exynos kernels can cause immediate instability or kernel panics, ExyVolt enforces multiple defensive layers in both Kotlin and kernel space.

## Hardware & Root Safety Controls

### 1. Command & Path Policy (`ProbePolicy`)
Every root command and file write routed through `RootShell` passes through `ProbePolicy`:
- **Read blocklist**: Commands referencing known kernel-crashing or unstable debug nodes are hard-rejected before execution:
  - `/sys/kernel/debug/exynos-power-rail/power-rail-dbg`
  - `/sys/kernel/thermal_status`
  - `/sys/kernel/gpu/time_in_state_json`
  - `/sys/kernel/margin/margin`
  - `/proc/reset_summary` (also excluded from reboot/support collectors)
- **Write allowlist**: Root file writes are strictly restricted to:
  - The app's own private files directory (resolved at startup)
  - The ExyVolt KernelSU module directory (`/data/adb/modules/exyvolt_gpu/`)
  - Chip-scoped GPU devfreq, CPU `cpufreq` policy, battery `batt_slate_mode`, and `/data/data/com.sec.android.sdhms/ssrm.disable` nodes
- **Serialization**: Hardware-mutating operations (`insmod`/`rmmod`, sysfs writes, debugfs mounts) are serialized via a single `hwMutex` so concurrent routines never race.

### 2. Voltage & Kernel Module Safeguards
- **Mandatory 15-second confirmation**: Applying any GPU or manual CPU voltage curve starts a 15-second countdown. If it is not confirmed, ExyVolt restores the curves that were active before the change, which are not necessarily stock.
- **Expiry outside the app (`TrialWatchdog`)**: before a trial is applied, a detached root process starts a 45-second countdown. If the app is killed or frozen and never confirms or reverts, that process unloads `te_curve` and returns CPU and GPU to stock voltage. If it cannot be confirmed running, the trial is not applied. It does not cover Auto-Sweep or Silicon DNA, which rely on `te_gguard`, a foreground service and `SweepCrash`.
- **GPU Recovery Guard (`te_gguard`)**: Armed before any GPU undervolt is applied. Hooks `amdgpu_device_gpu_recover` via a kprobe to restore stock `fvmap` values and force a firmware clock bounce *before* the `sgpu` recovery routine runs.
- **Strict `fvmap` validation (`te_curve`)**: Before writing a single byte to ACPM/ESCA SRAM, `te_curve` validates domain headers, bounds inside the 8 KB `fvmap` window, exact expected frequency tables, and sane stock voltage ranges (300 mV–1.3 V). Writes are hard-capped at `-20` steps (`-125 mV`), floored at `450 mV`, and never accept positive voltage offsets. Unloading restores every modified entry that has not been altered externally.
- **Manual CPU undervolt limits**: Capped by default at `-3` steps (`-18.75 mV`, unlockable up to `-10` steps / `-62.5 mV` manually) and **never** written into the boot module.
- **10-minute stability check**: If the phone restarts within 10 minutes of the optional KernelSU/Magisk module applying the curve, later boots skip the curve until the counter is reset from Settings. Android itself always starts. Module updates are staged and leave the counter raised while files are swapped.
- **SoC & GKI KMI gating**: Module bundles are only activated when both the SoC model (`ro.soc.model`) and GKI KMI (kernel version, Android branch, KMI generation, page size) match the bundle manifest (`set.prop`) and pass a live read-only load/unload test.
- **`sgpu_governor` protection**: Generic Linux devfreq governors (`userspace`, `performance`, etc.) clear `sgpu` `governor_data` and trigger NULL-pointer kernel panics when `mediacodec` or Samsung's AI driver writes `gpu_mm_min_clock`. ExyVolt only exposes `sgpu` sub-governors and offers a one-tap restore to `sgpu_governor`.

## Privacy & Support Log Sanitization

Support logs and interrupted-sweep reports are processed through `SupportLog.sanitize()` before display or export:
- **Never collected**: `/proc/cmdline`, chip `unique_id`, raw `boot_id` (only a truncated 12-hex SHA-256 hash is used internally for same-boot comparison and stripped from reports), or `/proc/reset_summary`.
- **Redacted patterns**: Device serial numbers (`ro.serialno`, `ro.boot.serialno`, etc.), 15-digit IMEIs, MAC addresses, and any residual `unique_id` values.

## Reporting a Vulnerability or Hardware Safety Bug

If you discover a security issue, unsafe sysfs node, kernel crash vector, or privacy leak:
1. Do not publish an exploit or unredacted device identifiers publicly.
2. Open a private security advisory or report directly to the repository maintainer with:
   - ExyVolt version (`versionName` / `versionCode`)
   - Device model, SoC, and `uname -r`
   - Minimal reproduction steps and sanitized logs (never include unredacted `serialno`, IMEI, or `unique_id`)
