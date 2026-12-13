package com.exyvolt.app.core

data class CpuClusterSpec(
    /** te_curve module parameter (cl0..cl3). */
    val key: String,
    /** ACPM/ESCA domain name as printed by te_curve ("CPUCL1L"). */
    val domainName: String,
    val label: String,
    val policy: String,
    val cpus: String,
    val numLevels: Int,
    val fvmapOffset: Int,
    val domainId: Int,
    /** Thermal zone type for this cluster ("BIG", "CPUCL3"...). */
    val thermalZone: String,
    /** Short UI label (CL0, CL1, CL2, Prime). */
    val shortLabel: String,
    /** Label used on the Silicon screen. */
    val siliconLabel: String
)

data class CurvaPoint(
    val index: Int,
    val mhz: Int,
    val targetUv: Int
)

/**
 * App constants. Chip-specific values come from [ChipProfiles.current]; the properties below that
 * depend on the SoC simply delegate to the active profile.
 */
object HardwareSpec {
    const val KSU_MOD_ID = "exyvolt_gpu"
    const val KSU_MOD_DIR = "/data/adb/modules/$KSU_MOD_ID"
    // Android may give even a root child of ExyVolt an isolated /data/data mount.
    // Use the system view of the existing owner-user SDHMS directory for this single marker.
    const val SIOP_DISABLE_FILE = "/proc/1/root/data/data/com.sec.android.sdhms/ssrm.disable"

    val GPU_DEVFREQ_DIR: String get() = ChipProfiles.current.gpuDevfreqDir
    const val DSU_DIR = "/sys/devices/platform/exynos-dsufreq/dsufreq"
    const val BAT_DIR = "/sys/class/power_supply/battery"
    const val THERMAL_DIR = "/sys/class/thermal"

    /** GPU thermal zone `type` value (zone index is resolved at runtime). */
    const val G3D_THERMAL_TYPE = "G3D"

    const val STEP_UV = 6250
    const val FLOOR_UV = 450000
    const val MAX_GPU_DROP_STEPS = 20
    /** Max safe steps below a chip's lowest stock G3D voltage (factory Vmin) to avoid SRAM/APM brownout. */
    const val GPU_VMIN_BELOW_STOCK_STEPS = 5
    /** Default manual CPU undervolt limit (6.25 mV steps). */
    const val CPU_UV_HARD_CAP = 3
    /** Extended limit when the "Unlock CPU" toggle is enabled. */
    const val CPU_UV_UNLOCKED_CAP = 10

    /**
     * Dynamic per-chip GPU voltage floor (uV) derived from the stock G3D fvmap table.
     *
     * Exynos SoCs have distinct silicon Vmin ceilings (e.g., 462.5 mV on Exynos 2600 vs. 531.25 mV
     * flat floor on Exynos 1480). Clamping to `max(FLOOR_UV, bottomStockUv - 5 * STEP_UV)` keeps
     * 450.0 mV on Exynos 2600 while preventing higher-Vmin SoCs from dipping into SRAM/APM retention
     * cliffs (`APM_CPU1_WDTRESET`) before `te_gguard` can recover.
     */
    fun gpuFloorUv(g3d: List<FvPoint>): Int {
        val bottomStock = g3d.minOfOrNull { it.origUv } ?: return FLOOR_UV
        return maxOf(FLOOR_UV, bottomStock - GPU_VMIN_BELOW_STOCK_STEPS * STEP_UV)
    }

    val CONFLICTING_GPU_MODULES = listOf(
        "te_gocl",
        "te_gocl4",
        "te_g3dov",
        "te_cloff",
        "te_shift",
        "te_curve",
        "te_gguard"
    )

    val CPU_CLUSTERS: List<CpuClusterSpec> get() = ChipProfiles.current.clusters

    /** G3D levels in fvmap on this chip. */
    val GPU_LEVELS: Int get() = ChipProfiles.current.gpuLevels
}
