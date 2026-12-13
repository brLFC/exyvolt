package com.exyvolt.app.core

import android.os.Build

/** Where the app reads GPU time spent at each clock (power model and calibration). */
enum class GpuTimeSource {
    /** /sys/kernel/gpu/gpu_clock_stats: us with the GPU powered on per clock (excludes IFPO). */
    CLOCK_STATS,

    /**
     * sgpu <devfreq>/interface/time_in_state: ms per clock. Stops counting only when the driver
     * suspends; IFPO (GPU powered off between frames) is counted as time at that clock, so GPU power
     * reads high. Battery reconciliation absorbs part of this in the block factor.
     */
    DEVFREQ_TIME_IN_STATE
}

/**
 * Per-SoC `struct asv_tbl_info` bitfield layout in `cal-if/<soc>/asv_<soc>.h`.
 * [NONE] keeps Silicon Quality read-only using `cal_asv_get_grp()` and boot OPP verification.
 */
enum class AsvLayout {
    EXYNOS_2600,
    EXYNOS_2400,
    EXYNOS_1580,
    EXYNOS_1480,
    NONE
}

/**
 * Offscreen 3D workload tier for [Heavy3dBench] (shared by Auto-Sweep Phase 2 and Silicon DNA).
 * Keeps flagship and mid-range Xclipse GPUs saturated (~98% GPU-bound) while keeping frame times
 * safely below sgpu IB/IFPO watchdog thresholds on 2–4 WGP chips (Exynos 1480 / 1580).
 */
enum class Heavy3dTier {
    /** 2560x1440 (1440p) + 48 dynamic clustered lights (Xclipse 960 / 940). */
    FLAGSHIP,

    /** 1920x1080 (1080p) + 32 dynamic clustered lights (Xclipse 540 / 530). */
    MIDRANGE
}

/**
 * Per-Exynos differences: sysfs paths, clusters, fvmap levels, and supported features.
 * Domain indices, levels, and offsets are verified by te_curve on each device; clocks and policies
 * come from each chip's support log.
 */
data class ChipProfile(
    /** ro.soc.model, lowercase. */
    val soc: String,
    val name: String,
    val gpuName: String,
    val gpuDevfreqDir: String,
    /** G3D levels in fvmap: te_curve's g3d parameter and curva.txt take one entry per level. */
    val gpuLevels: Int,
    /** GPU driver clocks (kHz, ascending): fallback when the device does not expose the list. */
    val gpuFreqsKhz: List<Int>,
    /** Clusters from smallest to largest; key matches te_curve parameter (cl0..cl3). */
    val clusters: List<CpuClusterSpec>,
    val gpuTime: GpuTimeSource,
    /** Whether GPU Auto-Sweep is enabled on this chip. */
    val autoSweep: Boolean,
    /**
     * How Auto-Sweep measures (see SweepPlan): true = each fvmap point at its own clock where points
     * match driver clocks (2600); false = each driver clock, lowering both neighboring points together
     * when a clock sits between them (2400/1580).
     */
    val autoSweepPointwise: Boolean,
    /**
     * Bitfield layout for decoding `te_asv` OTP words (`struct asv_tbl_info`) and ECT reference
     * tables (`G3_ASVG_<v>` on 2600, `V<domain>` + `M<domain>` on 2400/1580).
     */
    val asvLayout: AsvLayout,
    /** Reference G3D table (MHz -> uV), used for the chart only before the first fvmap read. */
    val referenceG3d: List<Pair<Int, Int>>,
    /**
     * Battery current_now/current_avg reported in mA instead of uA. Depends on Samsung's sec_battery:
     * android14-6.1 (2400) requests SEC_BATTERY_CURRENT_MA from the fuel gauge; 2600 and android15-6.6
     * (1580) report uA. See [BatteryMath.currentMa].
     */
    val batteryCurrentMa: Boolean = false,
    /** Pure-raster 3D benchmark tier matching this chip's WGP count and memory bandwidth. */
    val heavy3dTier: Heavy3dTier = Heavy3dTier.FLAGSHIP,
    /**
     * Scale-invariant typical peak GPU power prior (mW, battery side at max clock, 100% active)
     * used by [SocAttribution] instead of Samsung's chip-inconsistent DT `power-coefficient`
     * (which is 21x smaller on Exynos 1480 than on Exynos 2600/2400/1580).
     */
    val gpuNominalMaxMw: Double = 6000.0
) {
    val label: String get() = "$name ($soc)"
    val siliconDecode: Boolean get() = asvLayout != AsvLayout.NONE
    val gpuMinKhz: Int get() = gpuFreqsKhz.first()
    val gpuMaxKhz: Int get() = gpuFreqsKhz.last()

    /** GPU directory under debugfs/opp ("platform-22200000.sgpu"). */
    val gpuOppDir: String get() = "platform-" + gpuDevfreqDir.substringAfterLast('/')

    val prime: CpuClusterSpec get() = clusters.last()
    val policies: List<String> get() = clusters.map { it.policy }

    /** te_curve domain -> module parameter ("CPUCL1L" -> "cl1"). */
    val curveParams: Map<String, String> get() = mapOf("G3D" to "g3d") + clusters.associate { it.domainName to it.key }

    /** Short label per ACPM/ESCA domain ("G3D" -> "GPU", largest cluster -> "Prime"). */
    val shortLabels: Map<String, String> get() = mapOf("G3D" to "GPU") + clusters.associate { it.domainName to it.shortLabel }

    /** Block display order: highest-power blocks first. */
    val displayOrder: List<String> get() = listOf("G3D") + clusters.reversed().map { it.domainName }

    /**
     * Shell snippet printing GPU time per clock: "GS <kHz> <us>" (gpu_clock_stats) or
     * "GM <kHz> <ms>" (sgpu time_in_state, skipping the "FREQ TIME(ms)" header) plus "GU <pct>"
     * active GPU utilization (excluding IFPO) from `/sys/kernel/gpu/gpu_busy` with fallback to
     * `<devfreq>/interface/current_utilization`. Uses shell builtins only.
     */
    fun gpuTimeScript(): String = when (gpuTime) {
        GpuTimeSource.CLOCK_STATS ->
            "while read -r f t x; do case \$f in ''|*[!0-9]*) ;; *) [ -n \"\$t\" ] && [ -z \"\$x\" ] && echo \"GS \$f \$t\";; esac; done 2>/dev/null < /sys/kernel/gpu/gpu_clock_stats"
        GpuTimeSource.DEVFREQ_TIME_IN_STATE ->
            "while read -r f t x; do case \$f in ''|*[!0-9]*) ;; *) [ -n \"\$t\" ] && [ -z \"\$x\" ] && echo \"GM \$f \$t\";; esac; done 2>/dev/null < $gpuDevfreqDir/interface/time_in_state\n" +
                "u=; read -r u 2>/dev/null < /sys/kernel/gpu/gpu_busy; [ -z \"\$u\" ] && read -r u 2>/dev/null < $gpuDevfreqDir/interface/current_utilization; case \$u in ''|*[!0-9]*) ;; *) echo \"GU \$u\";; esac"
    }

    /**
     * Power model counters formatted for [PowerMath.parseCounters]: wall clock, /proc/stat, per-cluster
     * time_in_state, GPU time per clock, panel backlight (`BL`), battery average current (`BA`),
     * optional hardware fuel-gauge coulomb registers (`FG`, when [fgPath] is supplied), and `te_curve`
     * table; with [withCur], also current clocks (`CF` and `GF`). Uses shell builtins only (no per-file
     * fork) so everything is sampled tightly around `WALL` and window intervals stay exact.
     */
    fun powerCountersScript(withCur: Boolean = false, fgPath: String? = null): String {
        val ps = policies.joinToString(" ")
        val cur = if (!withCur) "" else """
            for p in $ps; do f=; read -r f < /sys/devices/system/cpu/cpufreq/§p/scaling_cur_freq; echo "CF §p §f"; done 2>/dev/null
            g=; read -r g 2>/dev/null < $gpuDevfreqDir/cur_freq; echo "GF §g"
        """.trimIndent() + "\n"
        val fgSnippet = if (fgPath.isNullOrBlank()) "" else """
            fgv=; while IFS= read -r l; do case §l in 0x09:*|0x4d:*|0x4e:*|0x4D:*|0x4E:*) set -- §l; fgv="§fgv §1§2";; esac; done 2>/dev/null < $fgPath; [ -n "§fgv" ] && echo "FG§fgv"
        """.trimIndent() + "\n"
        return ("""
            echo "WALL=§EPOCHREALTIME"
            while read -r l; do case §l in cpu[0-9]*) echo "PS §l";; cpu*) ;; *) break;; esac; done < /proc/stat
            for p in $ps; do while read -r f t x; do [ -n "§t" ] && [ -z "§x" ] && echo "TS §p §f §t"; done 2>/dev/null < /sys/devices/system/cpu/cpufreq/§p/stats/time_in_state; done
        """.trimIndent() + "\n" + gpuTimeScript() + "\n" + cur + fgSnippet + """
            ba=; read -r ba 2>/dev/null < ${HardwareSpec.BAT_DIR}/current_avg; [ -n "§ba" ] && echo "BA §ba"
            bl=; bm=; read -r bl 2>/dev/null < /sys/class/backlight/panel/brightness; read -r bm 2>/dev/null < /sys/class/backlight/panel/max_brightness; [ -n "§bl" ] && [ -n "§bm" ] && echo "BL §bl §bm"
            T=/sys/module/te_curve/parameters/table; [ -r §T ] && while read -r l || [ -n "§l" ]; do echo "TC §l"; done 2>/dev/null < §T
            true
        """.trimIndent()).replace('§', '$')
    }
}

object ChipProfiles {

    val EXYNOS_2600 = ChipProfile(
        soc = "s5e9965",
        name = "Exynos 2600",
        gpuName = "Xclipse 960",
        gpuDevfreqDir = "/sys/class/devfreq/23400000.sgpu",
        gpuLevels = 15,
        gpuFreqsKhz = listOf(
            226000, 262000, 298000, 356000, 408000, 461000, 509000, 557000, 605000, 629000,
            653000, 692000, 730000, 764000, 797000, 836000, 874000, 903000, 940000, 980000
        ),
        clusters = listOf(
            CpuClusterSpec("cl0", "CPUCL0", "Little (0-2)", "policy0", "0-2", 19, 0x1024, 2, "CPUCL0", "CL0", "Little · CL0"),
            CpuClusterSpec("cl1", "CPUCL1", "Mid Baixo (3-5)", "policy3", "3-5", 19, 0x1098, 3, "CPUCL1", "CL1", "Mid Baixo · CL1"),
            CpuClusterSpec("cl2", "CPUCL2", "Mid Alto (6-8)", "policy6", "6-8", 19, 0x110C, 4, "CPUCL2", "CL2", "Mid Alto · CL2"),
            CpuClusterSpec("cl3", "CPUCL3", "Prime (9)", "policy9", "9", 27, 0x1180, 5, "CPUCL3", "Prime", "Prime · CL3")
        ),
        gpuTime = GpuTimeSource.CLOCK_STATS,
        autoSweep = true,
        autoSweepPointwise = true,
        asvLayout = AsvLayout.EXYNOS_2600,
        referenceG3d = listOf(
            226 to 487_500, 298 to 518_750, 356 to 525_000, 408 to 531_250, 461 to 556_250,
            509 to 562_500, 557 to 581_250, 605 to 606_250, 653 to 612_500, 730 to 643_750,
            797 to 668_750, 874 to 706_250, 903 to 712_500, 980 to 743_750
        ),
        heavy3dTier = Heavy3dTier.FLAGSHIP,
        gpuNominalMaxMw = 6500.0
    )

    /**
     * Exynos 2400 (S24/S24+, GKI android14-6.1). From SM-S926B validation log:
     * fvmap G3D 13 (12 levels, ov 0x149c), CPUCL0 2 (15, 0x11a8), CPUCL1L 3 (16, 0x1204),
     * CPUCL1H 4 (19, 0x1264), CPUCL2 5 (22, 0x12d8); policies 0/4/7/9.
     */
    val EXYNOS_2400 = ChipProfile(
        soc = "s5e9945",
        name = "Exynos 2400",
        gpuName = "Xclipse 940",
        gpuDevfreqDir = "/sys/class/devfreq/22200000.sgpu",
        gpuLevels = 12,
        gpuFreqsKhz = listOf(
            252000, 315000, 350000, 400000, 450000, 500000, 545000, 600000, 650000, 700000,
            800000, 900000, 1000000, 1095000
        ),
        clusters = listOf(
            CpuClusterSpec("cl0", "CPUCL0", "Little (0-3)", "policy0", "0-3", 15, 0x11A8, 2, "LITTLE", "CL0", "Little · CPUCL0"),
            CpuClusterSpec("cl1", "CPUCL1L", "Mid Baixo (4-6)", "policy4", "4-6", 16, 0x1204, 3, "MIDL", "CL1", "Mid Baixo · CPUCL1L"),
            CpuClusterSpec("cl2", "CPUCL1H", "Mid Alto (7-8)", "policy7", "7-8", 19, 0x1264, 4, "MIDH", "CL2", "Mid Alto · CPUCL1H"),
            CpuClusterSpec("cl3", "CPUCL2", "Prime (9)", "policy9", "9", 22, 0x12D8, 5, "BIG", "Prime", "Prime · CPUCL2")
        ),
        gpuTime = GpuTimeSource.DEVFREQ_TIME_IN_STATE,
        autoSweep = true,
        autoSweepPointwise = false,
        asvLayout = AsvLayout.EXYNOS_2400,
        referenceG3d = listOf(
            252 to 493_750, 350 to 518_750, 456 to 537_500, 545 to 556_250, 648 to 581_250,
            710 to 593_750, 806 to 612_500, 883 to 631_250, 937 to 650_000, 1095 to 712_500
        ),
        batteryCurrentMa = true,
        heavy3dTier = Heavy3dTier.FLAGSHIP,
        gpuNominalMaxMw = 6500.0
    )

    /**
     * Exynos 1580 (A56, GKI android15-6.6). From SM-A566E support logs and SM-A566B kernel source:
     * fvmap in ESCA using the 2400 header layout, G3D 13 (10 levels, 1408 down to 450 MHz; 1408 is
     * above the driver range), CPUCL0 2 (15), CPUCL1 3 (19), CPUCL2 4 (17); policies 0/4/7. Headers,
     * offsets, and points read by te_curve in the A56 kernel test matched ECT and boot OPP (73/73).
     * Clocks 102, 252, and 356 MHz fall below the lowest table entry (450 MHz).
     */
    val EXYNOS_1580 = ChipProfile(
        soc = "s5e8855",
        name = "Exynos 1580",
        gpuName = "Xclipse 540",
        gpuDevfreqDir = "/sys/class/devfreq/10e00000.sgpu",
        gpuLevels = 10,
        gpuFreqsKhz = listOf(
            102000, 252000, 356000, 450000, 544000, 648000, 750000, 864000, 960000, 1025000,
            1100000, 1152000, 1200000, 1250000, 1300000
        ),
        clusters = listOf(
            CpuClusterSpec("cl0", "CPUCL0", "Little (0-3)", "policy0", "0-3", 15, 0xA34, 2, "LITTLE", "CL0", "Little · CPUCL0"),
            CpuClusterSpec("cl1", "CPUCL1", "Mid (4-6)", "policy4", "4-6", 19, 0xACC, 3, "MID", "CL1", "Mid · CPUCL1"),
            CpuClusterSpec("cl2", "CPUCL2", "Prime (7)", "policy7", "7", 17, 0xB40, 4, "BIG", "Prime", "Prime · CPUCL2")
        ),
        gpuTime = GpuTimeSource.CLOCK_STATS,
        // Per-clock Auto-Sweep, like Exynos 2400: 1100, 1200, and 1250 MHz fall between two fvmap levels.
        autoSweep = true,
        autoSweepPointwise = false,
        asvLayout = AsvLayout.EXYNOS_1580,
        // Boot OPP (debugfs) at clocks that also appear directly in fvmap.
        referenceG3d = listOf(
            450 to 525_000, 544 to 543_750, 648 to 562_500, 750 to 581_250, 864 to 618_750,
            960 to 650_000, 1025 to 668_750, 1152 to 725_000, 1300 to 781_250
        ),
        heavy3dTier = Heavy3dTier.MIDRANGE,
        gpuNominalMaxMw = 3500.0
    )

    /**
     * Exynos 1480 (A55, GKI android14-6.1 KMI 11). Validated on SM-A556E:
     * fvmap in ESCA using the 52-byte header layout, G3D 8 (13 levels, ov 0xbc4, 1408 down to
     * 102 MHz; all 9 driver clocks 450..1300 MHz match indices 1..9 1:1), CPUCL0 2 (15, ov 0xa04),
     * CPUCL1 3 (18, ov 0xa9c); policies 0/4; power-rail-offset 0x17E0 (7 rails, `acpm_idle_data`
     * layout); s2mf301 fuel gauge (no `fg_data`, mA `current_now`). All 46 fvmap points matched
     * ECT and boot OPP cleanly.
     */
    val EXYNOS_1480 = ChipProfile(
        soc = "s5e8845",
        name = "Exynos 1480",
        gpuName = "Xclipse 530",
        gpuDevfreqDir = "/sys/class/devfreq/10e00000.sgpu",
        gpuLevels = 13,
        gpuFreqsKhz = listOf(
            450000, 544000, 648000, 750000, 864000, 960000, 1025000, 1152000, 1300000
        ),
        clusters = listOf(
            CpuClusterSpec("cl0", "CPUCL0", "Little (0-3)", "policy0", "0-3", 15, 0xA04, 2, "LITTLE", "CL0", "Little · CPUCL0"),
            CpuClusterSpec("cl1", "CPUCL1", "Big (4-7)", "policy4", "4-7", 18, 0xA9C, 3, "BIG", "Big", "Big · CPUCL1")
        ),
        gpuTime = GpuTimeSource.DEVFREQ_TIME_IN_STATE,
        autoSweep = true,
        autoSweepPointwise = false,
        asvLayout = AsvLayout.EXYNOS_1480,
        // Boot OPP (debugfs) from SM-A556E support log; matches fvmap indices 1..9 1:1.
        referenceG3d = listOf(
            450 to 531_250, 544 to 550_000, 648 to 562_500, 750 to 581_250, 864 to 612_500,
            960 to 643_750, 1025 to 662_500, 1152 to 706_250, 1300 to 750_000
        ),
        batteryCurrentMa = true,
        heavy3dTier = Heavy3dTier.MIDRANGE,
        gpuNominalMaxMw = 2800.0
    )

    val ALL: List<ChipProfile> = listOf(EXYNOS_2600, EXYNOS_2400, EXYNOS_1580, EXYNOS_1480)

    /**
     * Recognized Exynos SoCs slated for porting whose kernel modules are not yet bundled.
     * Kept strictly read-only on Welcome (never loads foreign `.ko` binaries) while greeting the
     * user by exact SoC/GPU name and guiding one-tap sanitized Support Log capture.
     */
    data class UpcomingChip(
        val soc: String,
        val name: String,
        val gpuName: String,
        val expectedKmi: String
    ) {
        val label: String get() = "$name ($soc · $gpuName)"
    }

    val UPCOMING: List<UpcomingChip> = listOf(
        UpcomingChip("s5e9955", "Exynos 2500", "Xclipse 950", "android15-6.6"),
        UpcomingChip("s5e9925", "Exynos 2200", "Xclipse 920", "android12-5.10 / android14-6.1")
    )

    fun upcomingForSoc(soc: String?): UpcomingChip? {
        val s = soc?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return UPCOMING.firstOrNull { it.soc == s }
    }

    fun forSoc(soc: String?): ChipProfile? {
        val s = soc?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return ALL.firstOrNull { it.soc == s }
    }

    /** Raw lowercase SoC code from Android Build properties (even for unsupported/upcoming chips). */
    fun detectedSocModel(): String? = detectSoc()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }

    /**
     * Profile for this device via ro.soc.model. Unknown chips fall back to 2600; on unsupported chips
     * the app does not pass Welcome (no matching module set), so nothing in the profile reaches hardware.
     */
    val current: ChipProfile by lazy { forSoc(detectSoc()) ?: EXYNOS_2600 }

    private fun detectSoc(): String? = runCatching {
        listOf(Build.SOC_MODEL, Build.HARDWARE).firstOrNull { !it.isNullOrBlank() && it != Build.UNKNOWN }
    }.getOrNull()
}
