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
    const val SIOP_DISABLE_FILE = "/data/user/0/com.sec.android.sdhms/ssrm.disable"

    val GPU_DEVFREQ_DIR: String get() = ChipProfiles.current.gpuDevfreqDir
    const val DSU_DIR = "/sys/devices/platform/exynos-dsufreq/dsufreq"
    const val BAT_DIR = "/sys/class/power_supply/battery"
    const val THERMAL_DIR = "/sys/class/thermal"

    /** GPU thermal zone `type` value (zone index is resolved at runtime). */
    const val G3D_THERMAL_TYPE = "G3D"

    const val STEP_UV = 6250
    const val FLOOR_UV = 450000
    const val MAX_GPU_DROP_STEPS = 20
    /** Default manual CPU undervolt limit (6.25 mV steps). */
    const val CPU_UV_HARD_CAP = 3
    /** Extended limit when the "Unlock CPU" toggle is enabled. */
    const val CPU_UV_UNLOCKED_CAP = 10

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
