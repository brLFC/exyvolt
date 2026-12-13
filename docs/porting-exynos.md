# Porting ExyVolt to New Exynos SoCs

ExyVolt brings up new Exynos devices incrementally and safely through a read-only validation phase before enabling voltage writes or Auto-Sweep.

## Prerequisites

To port ExyVolt to a new Samsung Exynos SoC, you need:
1. A **sanitized ExyVolt Support Log** exported from the target rooted device (Welcome screen -> Support Log).
2. The matching **Samsung Open Source kernel tree** for that device/GKI branch (containing `drivers/soc/samsung/cal-if/`, `android/abi_gki_aarch64.stg`, and device-tree `.dtsi` files).

## Step 1: Analyze the Support Log

The support log starts with an automatic **`## RESUMO DE PORTABILIDADE`** digest and provides everything needed to verify feasibility before writing a line of kernel C:
- **Device & KMI**: `ro.soc.model`, `chip_product_id`/`evt_ver`, `uname -r`, kernel ABI flags (`CONFIG_MODVERSIONS`, `CONFIG_KPROBES`, `CONFIG_CFI_CLANG`, `CONFIG_SHADOW_CALL_STACK`, page size), vendor module `vermagic`, and `struct module` size.
- **Exported Symbols & kprobe Targets**: Confirms availability of `get_fvmap_base`, `cal_dfs_set_rate`, `cal_dfs_cached_get_rate`, `cal_asv_get_grp`, `register_kprobe`, `amdgpu_device_gpu_recover`, and (for ESCA chips) `get_esca_dump_addr`.
- **Topology & Sensors**: `cpufreq/policy*`, GPU devfreq path (`*.sgpu`), `<devfreq>/interface/*` governors/utilization/`dvfs_table`/`time_in_state`, `gpu_clock_stats` & `gpu_busy`, thermal zones & cooling devices, `dsufreq`, and battery `current_now` units (`mA` vs `uA`) plus fuel-gauge attributes.
- **Tables, DT Rail Offsets & Config**: Device-tree `power-rail-offset`/`regulator-offset`/`power-rail-names`, boot OPP tables (`debugfs/opp`), `/proc/config.gz`, and the full ECT dump (`ect/all_dump`).

## Step 2: Author the Kernel Modules (`kmod/<soc>/`)

Copy the closest existing chip directory (`kmod/s5e9945/` for ACPM or `kmod/s5e8855/` for ESCA) to `kmod/<soc>/` and verify every constant against the kernel source and ECT dump:
- **`te_curve.c`**:
  - `TE_HDR_SIZE` (`sizeof(struct fvmap_header)`), domain indices (`domain_id`), level counts, and exact frequency tables (`te_*_khz[]`, highest to lowest) from the firmware ECT.
  - Keep strict pre-write checks (header id, level count, window bounds, exact frequency order, 300 mV–1.3 V sanity range, 450 mV floor, `-20` step cap).
- **`te_gguard.c`**:
  - Match `G3D_CAL`, `G3D_IDX`, `HDR_AREA`, `g3d_khz[]`, and confirm `amdgpu_device_gpu_recover` argument count in the chip's `sgpu` driver.
- **`te_asv.c`**:
  - Match `cal_asv_get_grp` domain indices and `asv_tbl_info` SMC addresses from `asv_<soc>.h`. Never read unique chip IDs (`0x10000000..0x10000017`).
- **`te_rail.c`**:
  - Read-only byte-by-byte access using either ESCA regulator SRAM (`regulator-offset` + `SECURE_ACPM_SIZE` + `REQ_VOLT_SIZE`) or ACPM `acpm_idle_data` (`power-rail-offset`).

## Step 3: Build Out-of-Tree with KMI CRCs

Use `kmod/build.sh` and `kmod/kmi_symvers.sh` (detailed recipe at the top of [`kmod/build.sh`](../kmod/build.sh)):

```bash
# 1. Prepare kernel config matching the device's /proc/config.gz
kmod/build.sh <kernel-src> <out-dir> "<KERNELRELEASE>" gki_defconfig
# Merge device config, unset options absent on device, then olddefconfig

# 2. Prepare module headers
kmod/build.sh <kernel-src> <out-dir> "<KERNELRELEASE>" modules_prepare

# 3. Extract GKI KMI CRCs (keeping vendor boot symbols unversioned)
kmod/kmi_symvers.sh <kernel-src>/android/abi_gki_aarch64.stg > <out-dir>/kmi.symvers

# 4. Build the modules (add KBUILD_MODPOST_WARN=1 on 6.6+ kernels)
kmod/build.sh <kernel-src> <out-dir> "<KERNELRELEASE>" \
  M="$PWD/kmod/<soc>" KBUILD_EXTRA_SYMBOLS="<out-dir>/kmi.symvers" \
  KBUILD_MODPOST_WARN=1 modules
```

Copy the resulting `.ko` binaries into `app/src/main/assets/modules/<kmi>/` and create `set.prop`.

## Step 4: Ship in Read-Only Validation Mode First

Start with `stage=validacao` in `set.prop`:

```properties
kmi=android15-6.6
socs=s5eXXXX
modules=te_asv,te_curve,te_gguard,te_rail
stage=validacao
```

In validation mode, ExyVolt locks entry past the Welcome screen, runs Auto-Adapt + read-only kernel load/unload tests, and captures module outputs (`te_curve` headers/points, `te_asv` groups, `te_gguard` kprobe arming, `te_rail` lines, and CRC comparison) into the support log.

## Step 5: Add `ChipProfile` & Unit Tests

1. Add the new `ChipProfile` in [`app/src/main/java/com/exyvolt/app/core/ChipProfile.kt`](../app/src/main/java/com/exyvolt/app/core/ChipProfile.kt) and register it in `ChipProfiles.ALL`.
2. Add sanitized `te_curve_table.txt` and `boot_opp.txt` fixtures from the validation log under `app/src/test/resources/<chip>/`.
3. Add regression tests in:
   - `BundledModulesTest.kt` (verifies `.ko` ELF structure, `vermagic`, `struct module` size, KMI CRCs, and unversioned vendor imports)
   - `ChipProfileTest.kt` (verifies `fvmap` vs. boot OPP agreement, cluster layout, `ProbePolicy` write allowlist, and GPU clock scripts)
   - `SweepPlanTest.kt` (verifies `SegmentSweep` / `PointSweep` target mapping, non-overlapping switching clocks, and monotonic table solving)
4. Once the validation support log passes 100% (all modules accepted, 0 CRC mismatches, `fvmap` matches ECT and boot OPP), remove `stage=validacao` from `set.prop` and run `scripts/check.sh --with-tests`.

## Upcoming Target Checklist (Exynos 2500 & Exynos 2200)

ExyVolt already recognizes **`s5e9955` (Exynos 2500 · Xclipse 950)** and **`s5e9925` (Exynos 2200 · Xclipse 920)** on the Welcome screen (`ChipProfiles.UPCOMING`) and keeps them safely locked in read-only mode while guiding one-tap sanitized Support Log export. Once a device Support Log + Samsung Open Source kernel tree are available:

- **Exynos 2500 (`s5e9955`, Xclipse 950, expected `android15-6.6` ESCA)**:
  - Verify `get_fvmap_base`, `get_esca_dump_addr`, `get_esca_secure_size` (or fixed `SECURE_ACPM_SIZE`), `regulator-offset`, `struct regulator` size/request count, `sgpu` devfreq directory, `gpu_clock_stats` vs `time_in_state`, fuel gauge (`max77775` vs `s2mf301`), and `asv_s5e9955.h` OTP bitfields.
  - Author `kmod/s5e9955/` starting from `kmod/s5e8855/` or `kmod/s5e9965/` and assign `Heavy3dTier.FLAGSHIP`.
- **Exynos 2200 (`s5e9925`, Xclipse 920, ACPM)**:
  - Verify `get_fvmap_base` (`exynos_acpm`), `acpm_idle_data` `power-rail-offset`, `amdgpu_device_gpu_recover` argument signature (earlier `sgpu` builds may take 1 or 2 args), `gpu_clock_stats` vs `DEVFREQ_TIME_IN_STATE`, `current_now` units (`mA` vs `uA`), and `asv_s5e9925.h` OTP bitfields.
  - Author `kmod/s5e9925/` starting from `kmod/s5e9945/` and assign `Heavy3dTier.MIDRANGE` (4 WGP Xclipse 920).
