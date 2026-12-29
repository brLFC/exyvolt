package com.exyvolt.app.core

import android.system.Os
import com.exyvolt.app.BuildConfig
import androidx.compose.runtime.Immutable
import java.io.File
import kotlin.math.abs

@Immutable
data class ClusterTelemetry(
    val spec: CpuClusterSpec,
    val curKhz: String,
    val minKhz: String,
    val maxKhz: String,
    val hwMinKhz: String,
    val hwMaxKhz: String,
    val governor: String
)

@Immutable
data class TelemetrySnapshot(
    val rootAvailable: Boolean,
    val kernelRelease: String,
    val activeModules: List<String>,
    /** Configured SDHMS marker, or null before a successful read. */
    val siopDisabled: Boolean?,
    val gpuCurKhz: String,
    val gpuSysfsMhz: String,
    val gpuMinKhz: String,
    val gpuMaxKhz: String,
    val teGguardStatus: String?,
    val clusters: List<ClusterTelemetry>,
    val dsuCur: String,
    val dsuMin: String,
    val dsuMax: String,
    val mifCur: String,
    val mifMin: String,
    val mifMax: String,
    val thermalsC: Map<String, Double>,
    val batteryPct: String,
    val batteryStatus: String,
    val batteryPowerW: Double?,
    val batterySlateMode: Boolean,
    /** Counters for per-block power modeling (null without root or if unavailable). */
    val power: PowerCounters? = null,
    /** True when live `te_curve` carries active GPU (`g3d=`) undervolt steps. */
    val gpuCurveActive: Boolean = false,
    val cpuCurveActive: Boolean? = null
) {
    /** Effective GPU clock (devfreq -> /sys/kernel/gpu/gpu_clock -> Idle). */
    val gpuEffectiveMhz: String
        get() {
            val devfreqKhz = gpuCurKhz.toIntOrNull()?.takeIf { it > 0 }
            if (devfreqKhz != null) return "${"%.1f".format(devfreqKhz / 1000.0)} MHz"

            val sysfsMhz = gpuSysfsMhz.toIntOrNull()?.takeIf { it > 0 }
            if (sysfsMhz != null) return "$sysfsMhz MHz"

            return if (gpuCurKhz == "0" || gpuSysfsMhz == "0") "Idle" else "-"
        }
}

/** One level from sgpu's dvfs_table: boot voltage and governor load thresholds. */
@Immutable
data class GpuDvfsLevel(
    val khz: Int,
    val uv: Int,
    /** Below this load (%) the governor steps down after downstay. */
    val downPct: Int,
    /** Above this load (%) the governor steps up. */
    val upPct: Int,
    val downstayMs: Int
)

/** GPU governor state: devfreq `sgpu_governor` and its active internal sub-governor. */
@Immutable
data class GpuGovernorInfo(
    val devfreqGovernor: String,
    val subGovernor: String?,
    val subAvailable: List<String>,
    val pollingMs: Int?,
    val utilizationSource: String?,
    val highspeedKhz: Int?,
    val highspeedLoad: Int?,
    val highspeedDelayMs: Int?,
    val levels: List<GpuDvfsLevel>
) {
    val sgpuActive: Boolean get() = devfreqGovernor == SGPU_DEVFREQ_GOVERNOR

    companion object {
        const val SGPU_DEVFREQ_GOVERNOR = "sgpu_governor"
    }
}

@Immutable
data class ClockDomainCaps(
    val key: String,
    val label: String,
    val curKhz: Int,
    val minKhz: Int,
    val maxKhz: Int,
    val hwMinKhz: Int,
    val hwMaxKhz: Int,
    val governor: String,
    val availableGovernors: List<String>,
    val availableFreqsKhz: List<Int>,
    /** User-requested max clock when the effective ceiling ([maxKhz]) is below it. */
    val requestedMaxKhz: Int? = null,
    /**
     * User-requested min clock when the effective floor ([minKhz]) is above it: the kernel reports
     * max(request, system boosts from touch/game/power HAL), which rises and falls with load.
     */
    val requestedMinKhz: Int? = null,
    /** Source holding the ceiling below [requestedMaxKhz]. */
    val capSource: ClockRequests.CapSource? = null
)

@Immutable
data class KsuModuleStatus(
    val installed: Boolean,
    val failures: Int,
    val logTail: String,
    /** Disabled by user in root manager (`disable` marker file). */
    val enabled: Boolean = true,
    /** Kernel release for which boot `.ko` binaries were adapted (null if unrecorded). */
    val moduleKernel: String? = null,
    /** false = kernel changed (OTA) since install, so boot `.ko` files will not load. */
    val kernelMatches: Boolean = true,
    /** Whether the boot module's curva.txt matches the app's copy (boot copy updates on reinstall). */
    val curvaInSync: Boolean = true,
    /** Curve applied this boot, waiting out the 10-minute stability window (failures == 1 expected). */
    val stabilizing: Boolean = false,
    /** Anti-bootloop tripped: next boot skips applying the curve until failure counter is reset. */
    val bootBlocked: Boolean = false,
    /** Boot module still carries a legacy bundled sample curve measured on another device. */
    val legacyCurve: Boolean = false
)

/** Shared message when no curve measured on this device exists. */
const val NO_CURVE_MESSAGE = "Nenhuma curva medida neste aparelho. Rode o Sweep para criar a sua."

class KernelRepository(
    private val moduleEngine: ModuleEngine,
    private val shell: RootShell = RootShell(),
    val dataDir: String,
    /** App-private directory (writable without root) for caches such as ECT extraction. */
    private val cacheDir: File = File(dataDir).parentFile ?: File(dataDir)
) {
    private companion object {
        /** Kernel load-test order: read-only modules first, te_gguard (kprobe) last. */
        val TEST_ORDER = listOf("te_rail", "te_asv", "te_curve", "te_gguard")
        const val GPU_MAX_CLOCK_PATH = "/sys/kernel/gpu/gpu_max_clock"
    }

    /** Marker persisted across process deaths so a crash during a test restores gpu_max_clock mode. */
    private val gpuMaxIsolationMarker: File get() = File(cacheDir, "gpu_max_isolated.txt")

    @Volatile
    private var g3dTempPath: String? = null

    suspend fun requestRootDirect(): Boolean = shell.requestRootDirect()

    /**
     * GPU thermal sensor path resolved by zone type (type == "G3D") rather than fixed index
     * (zone numbering can shift across builds). Resolved once and cached.
     */
    suspend fun resolveG3dTempPath(): String? {
        g3dTempPath?.let { return it }
        val dir = HardwareSpec.THERMAL_DIR
        val idx = shell.exec(
            "for i in 0 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do " +
                "t=; read -r t 2>/dev/null < $dir/thermal_zone${'$'}i/type; " +
                "[ \"${'$'}t\" = \"${HardwareSpec.G3D_THERMAL_TYPE}\" ] && echo ${'$'}i && break; done"
        ).stdout.trim().toIntOrNull() ?: return null
        return "$dir/thermal_zone$idx/temp".also { g3dTempPath = it }
    }

    suspend fun readG3dTempC(): Double? {
        val path = resolveG3dTempPath() ?: return null
        return shell.readFile(path)?.trim()?.toDoubleOrNull()?.div(1000.0)
    }

    suspend fun readTelemetry(withPower: Boolean = false, fgPath: String? = null): TelemetrySnapshot {
        val res = shell.exec(TickScripts.telemetry(ChipProfiles.current, withPower, fgPath))
        return parseTelemetry(res.isSuccess, res.stdout)
    }

    /** One telemetry tick result; clocks and battery are populated only when requested (with root). */
    data class Tick(
        val telemetry: TelemetrySnapshot,
        val clockDomains: List<ClockDomainCaps>?,
        val battery: BatteryDetails?
    )

    /**
     * Full telemetry tick in one root call: telemetry (plus power counters if [withPower]), System
     * tab clocks ([withClocks]), and Diagnostics > Energy battery details ([withBattery]; omits
     * [BatteryMath.SLOW_KEYS] and CISD JSON dumps when [batterySlow] is false).
     */
    suspend fun readTick(
        withPower: Boolean,
        withClocks: Boolean,
        withBattery: Boolean,
        batterySlow: Boolean = true,
        fgPath: String? = null
    ): Tick {
        val res = shell.exec(TickScripts.tick(ChipProfiles.current, withPower, withClocks, withBattery, batterySlow, fgPath))
        val out = res.stdout
        val telemetry = parseTelemetry(res.isSuccess, TickScripts.head(out))
        if (!telemetry.rootAvailable) return Tick(telemetry, null, null)
        return Tick(
            telemetry = telemetry,
            clockDomains = if (withClocks) TickScripts.section(out, TickScripts.SEC_CLOCKS)?.let(::parseClockDomains) else null,
            battery = if (withBattery) TickScripts.section(out, TickScripts.SEC_BATTERY)?.let(::parseBatteryDetails) else null
        )
    }

    private fun parseTelemetry(ok: Boolean, raw: String): TelemetrySnapshot {
        val kernel = runCatching { Os.uname().release }.getOrNull()?.ifBlank { null } ?: "desconhecido"
        if (!ok || !raw.contains("UID=0")) {
            return TelemetrySnapshot(
                rootAvailable = false,
                kernelRelease = kernel,
                activeModules = emptyList(),
                siopDisabled = null,
                gpuCurKhz = "-",
                gpuSysfsMhz = "-",
                gpuMinKhz = "-",
                gpuMaxKhz = "-",
                teGguardStatus = null,
                clusters = emptyList(),
                dsuCur = "-",
                dsuMin = "-",
                dsuMax = "-",
                mifCur = "-",
                mifMin = "-",
                mifMax = "-",
                thermalsC = emptyMap(),
                batteryPct = "-",
                batteryStatus = "Sem root",
                batteryPowerW = null,
                batterySlateMode = false
            )
        }
        val kv = mutableMapOf<String, String>()
        val thermals = linkedMapOf<String, Double>()
        raw.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq <= 0) return@forEach
            val k = line.substring(0, eq)
            val v = line.substring(eq + 1).trim()
            if (k.startsWith("TZ_")) {
                v.toIntOrNull()?.let { thermals[k.removePrefix("TZ_")] = it / 1000.0 }
            } else {
                kv[k] = v
            }
        }

        val clusters = HardwareSpec.CPU_CLUSTERS.map { spec ->
            val parts = (kv["CPU_${spec.policy}"] ?: "-|-|-|-|-|-").split("|")
            ClusterTelemetry(
                spec = spec,
                curKhz = parts.getOrElse(0) { "-" },
                minKhz = parts.getOrElse(1) { "-" },
                maxKhz = parts.getOrElse(2) { "-" },
                hwMinKhz = parts.getOrElse(3) { "-" },
                hwMaxKhz = parts.getOrElse(4) { "-" },
                governor = parts.getOrElse(5) { "-" }
            )
        }

        val curRaw = kv["BAT_CUR"]?.toLongOrNull()
        val volUv = kv["BAT_VOL"]?.toLongOrNull()
        val powerW = if (curRaw != null && volUv != null && volUv > 0L) {
            // mA * uV / 1e9 = W; current_now unit depends on driver (BatteryMath.currentMa).
            kotlin.math.round(abs(BatteryMath.currentMa(curRaw) * volUv.toDouble() / 1e9) * 100.0) / 100.0
        } else null

        val mods = (kv["MODS"] ?: "").split(Regex("\\s+")).filter { it.isNotBlank() }
        val batStatus = kv["BAT_ST"] ?: "-"
        val batDischargingMw = if (batStatus.equals("Discharging", ignoreCase = true) && curRaw != null && volUv != null && volUv > 0L) {
            abs(BatteryMath.currentMa(curRaw) * volUv.toDouble() / 1_000_000.0)
        } else null
        val power = parsePowerCounters(raw, kv, clusters, batDischargingMw)
        val gpuCurveActive = "te_curve" in mods && kv["CURVE_G3D"].orEmpty().contains('-')

        return TelemetrySnapshot(
            rootAvailable = true,
            kernelRelease = kernel,
            activeModules = mods,
            siopDisabled = SiopSync.disabled(kv["SIOP"]),
            gpuCurKhz = kv["GPU_CUR"] ?: "-",
            gpuSysfsMhz = kv["GPU_SYSFS"] ?: "-",
            gpuMinKhz = kv["GPU_MIN"] ?: "-",
            gpuMaxKhz = kv["GPU_MAX"] ?: "-",
            teGguardStatus = kv["GGUARD_ST"]?.ifBlank { null },
            clusters = clusters,
            dsuCur = kv["DSU_CUR"] ?: "-",
            dsuMin = kv["DSU_MIN"] ?: "-",
            dsuMax = kv["DSU_MAX"] ?: "-",
            mifCur = kv["MIF_CUR"] ?: "-",
            mifMin = kv["MIF_MIN"] ?: "-",
            mifMax = kv["MIF_MAX"] ?: "-",
            thermalsC = thermals,
            batteryPct = kv["BAT_CAP"] ?: "-",
            batteryStatus = kv["BAT_ST"] ?: "-",
            batteryPowerW = powerW,
            batterySlateMode = kv["BAT_SLATE"] == "1",
            power = power,
            gpuCurveActive = gpuCurveActive,
            cpuCurveActive = if ("te_curve" !in mods) false else when (kv["CURVE_CPU"]) {
                "1" -> true
                "0" -> false
                else -> null
            }
        )
    }

    /** Parses power model counters from PS/TS/GS/GM/FG/BA/BL/TC lines of the telemetry script. */
    private fun parsePowerCounters(
        raw: String,
        kv: Map<String, String>,
        clusters: List<ClusterTelemetry>,
        batPowerNowMw: Double? = null
    ): PowerCounters? {
        val curKhz = clusters.mapNotNull { c -> c.curKhz.toIntOrNull()?.let { c.spec.domainName to it } }.toMap() +
            listOfNotNull(kv["GPU_CUR"]?.toIntOrNull()?.let { "G3D" to it })
        return PowerMath.parseCounters(raw, curKhz, batPowerNowMw)
    }

    // --- Boot OPP reference, fuel gauge probe, and power model ---

    @Volatile
    private var bootVoltCache: Map<String, List<Pair<Int, Int>>>? = null

    @Volatile
    private var powerCoeffsCache: List<PowerCoeffs>? = null

    @Volatile
    private var fgProbeDone: Boolean = false

    @Volatile
    private var fgProbeCache: FuelGaugeProbe.Info? = null

    /** Cached one-shot MAX77775 fuel-gauge probe (path + DT fg_resistor); null on s2mf301 chips. */
    internal suspend fun probeFuelGauge(): FuelGaugeProbe.Info? {
        if (fgProbeDone) return fgProbeCache
        val info = runSuspendCatching { FuelGaugeProbe.probe(shell) }.getOrNull()
        fgProbeCache = info
        fgProbeDone = true
        return info
    }

    /** OPP directory of each cluster's first CPU -> ACPM/ESCA domain ("cpu0" -> "CPUCL0"). */
    private val oppCpuDirs: Map<String, String> = HardwareSpec.CPU_CLUSTERS.associate { spec ->
        "cpu${spec.cpus.substringBefore('-').trim()}" to spec.domainName
    }

    /**
     * Boot-registered OPP voltage tables (debugfs/opp) per domain: immutable stock reference that no
     * post-boot module can alter. Read once per session using shell builtins only (~20 ms vs ~1.4 s
     * with subshell forks). Mounts debugfs only when needed and unmounts only if mounted by this call.
     */
    suspend fun readBootVoltTables(): Map<String, List<Pair<Int, Int>>> {
        bootVoltCache?.let { return it }
        val dirs = oppCpuDirs.keys.joinToString(" ")
        val script = """
            D=/sys/kernel/debug; M=0
            [ -d §D/opp ] || { mount -t debugfs debugfs §D 2>/dev/null && M=1; }
            if [ -d §D/opp ]; then
              for d in $dirs; do
                for o in §D/opp/§d/opp:*; do
                  v=; [ -r "§o/supply-0/u_volt_target" ] && read -r v < "§o/supply-0/u_volt_target" 2>/dev/null
                  [ -n "§v" ] && echo "O §d §{o##*opp:} §v"
                done
              done
              for p in §D/opp/*sgpu* §D/opp/*dsufreq* §D/opp/*devfreq_mif §D/opp/*devfreq_int; do
                [ -d "§p" ] || continue
                d=§{p##*/}
                for o in "§p"/opp:*; do
                  v=; [ -r "§o/supply-0/u_volt_target" ] && read -r v < "§o/supply-0/u_volt_target" 2>/dev/null
                  [ -n "§v" ] && echo "O §d §{o##*opp:} §v"
                done
              done
            fi
            [ §M = 1 ] && umount §D 2>/dev/null
            true
        """.trimIndent().replace('§', '$')
        val parsed = SiliconMath.parseBootOpp(shell.exec(script).stdout, oppCpuDirs)
        if (parsed.isNotEmpty()) bootVoltCache = parsed
        return parsed
    }

    /** Dynamic power model coefficients from Samsung's device tree, read once and cached. */
    suspend fun readPowerCoeffs(): List<PowerCoeffs> {
        powerCoeffsCache?.let { return it }
        val idx = HardwareSpec.CPU_CLUSTERS.indices.joinToString(" ")
        val script = """
            B=/sys/firmware/devicetree/base
            for n in $idx; do
              d=§B/exynos-cpu-profiler/domain@§n
              [ -d §d ] || continue
              [ -r §d/power-coefficient ] && echo "D cpu§n power-coefficient §(xxd -p §d/power-coefficient)"
              [ -r §d/sibling-cpus ] && echo "D cpu§n sibling-cpus §(tr -d '\000' < §d/sibling-cpus)"
            done
            g=§B/exynos-gpu-profiler
            [ -r §g/power-coefficient ] && echo "D gpu power-coefficient §(xxd -p §g/power-coefficient)"
            true
        """.trimIndent().replace('§', '$')
        val parsed = PowerMath.parseCoeffs(shell.exec(script).stdout, HardwareSpec.CPU_CLUSTERS)
        if (parsed.isNotEmpty()) powerCoeffsCache = parsed
        return parsed
    }

    /**
     * Checks whether the read G3D table matches stock boot OPP (or dvfs_table); null if unverified.
     */
    suspend fun g3dMatchesBoot(points: List<FvPoint>): Boolean? {
        val g3d = points.filter { it.domain == "G3D" }
        if (g3d.isEmpty()) return null
        val ref = runSuspendCatching { readBootVoltTables() }.getOrDefault(emptyMap())["G3D"]
            ?: runSuspendCatching { readGpuDvfsTable() }.getOrDefault(emptyList()).map { it.khz to it.uv }.takeIf { it.isNotEmpty() }
            ?: return null
        return when (SiliconMath.checkAgainstBoot("G3D", g3d, ref).trust) {
            FvTrust.CLEAN -> true
            FvTrust.UNVERIFIED -> null
            else -> false
        }
    }

    private suspend fun resolveModulePath(modName: String): String =
        moduleEngine.resolveReadyModule(modName)

    suspend fun adaptAllModules(): AdaptReport = moduleEngine.adaptAllForCurrentKernel()

    /**
     * Wrapper around insmod that appends matching dmesg lines to stderr on rejection so
     * [insmodError] can explain CRC/symbol/vermagic failures clearly.
     */
    private suspend fun insmodDiagnosed(mod: String, ko: String, args: String = ""): ShellResult {
        val argPart = if (args.isBlank()) "" else " $args"
        return shell.exec(
            "insmod ${RootShell.shellQuote(ko)}$argPart || " +
                "{ rc=\$?; dmesg | tail -n 80 | grep -F '$mod: ' | tail -n 3 >&2; exit \$rc; }"
        )
    }

    private fun insmodError(mod: String, r: ShellResult): String = KmiMath.explainInsmodFailure(mod, r.stderr)

    private fun insmodErrorUi(mod: String, r: ShellResult): CoreText = KmiMath.explainInsmodFailureUi(mod, r.stderr)

    data class KernelModuleTest(
        val module: String,
        val status: Status,
        val detail: String,
        /** Module parameters read while loaded (te_curve "table", te_gguard "status"). */
        val params: Map<String, String> = emptyMap(),
        /** Kernel log lines emitted by the module during load (timestamps stripped). */
        val kmsg: List<String> = emptyList(),
        /** Localizable counterpart of [detail] for UI rendering. */
        val detailUi: CoreText = CoreText.Raw(detail)
    ) {
        enum class Status { ACCEPTED, IN_USE, REJECTED, SKIPPED }

        /** Single-line summary of what the module read; null if none. */
        val summary: String? get() = ModuleOutput.summary(module, params, kmsg)

        /** Localizable counterpart of [summary] for UI rendering. */
        val summaryUi: CoreText? get() = ModuleOutput.summaryUi(module, params, kmsg)
    }

    /**
     * Ask the kernel to validate each adapted module by loading it (no parameters, read-only),
     * capturing its sysfs parameters and dmesg output, and unloading it. Already-loaded modules are
     * already accepted. [onModule] fires before each load so an unexpected reboot identifies the module.
     */
    suspend fun testModulesInKernel(onModule: (String) -> Unit = {}): List<KernelModuleTest> {
        val loaded = shell.exec("lsmod | cut -d' ' -f1").stdout.lines().map { it.trim() }.toSet()
        // Only third-party GPU modules conflict; our own loaded te_curve is already accepted.
        val legacy = HardwareSpec.CONFLICTING_GPU_MODULES.filter { it !in ModuleEngine.ALL_MODULES && it in loaded }
        val active = moduleEngine.activeModules()
        return TEST_ORDER.filter { it in active }.map { mod ->
            when {
                mod in loaded ->
                    KernelModuleTest(
                        mod,
                        KernelModuleTest.Status.IN_USE,
                        "já carregado: aceito pelo kernel",
                        detailUi = CoreText.Res(CoreTextKey.MODTEST_IN_USE)
                    )
                legacy.isNotEmpty() && (mod == "te_curve" || mod == "te_gguard") -> {
                    val names = legacy.joinToString(", ")
                    KernelModuleTest(
                        mod,
                        KernelModuleTest.Status.SKIPPED,
                        "$names (outra ferramenta) está carregado",
                        detailUi = CoreText.Res(CoreTextKey.MODTEST_CONFLICTING, names)
                    )
                }
                else -> {
                    val ko = runSuspendCatching { resolveModulePath(mod) }.getOrElse { e ->
                        return@map KernelModuleTest(
                            mod,
                            KernelModuleTest.Status.REJECTED,
                            e.message ?: "sem arquivo adaptado",
                            detailUi = e.toCoreText(CoreText.Res(CoreTextKey.MODTEST_NO_ADAPTED_FILE))
                        )
                    }
                    onModule(mod)
                    val r = loadReadUnload(mod, ko)
                    if (r.isSuccess) {
                        val probe = ModuleOutput.parse(r.stdout)
                        KernelModuleTest(
                            mod,
                            KernelModuleTest.Status.ACCEPTED,
                            "carregado e descarregado",
                            probe.params,
                            probe.kmsg,
                            detailUi = CoreText.Res(CoreTextKey.MODTEST_LOADED_UNLOADED)
                        )
                    } else {
                        KernelModuleTest(
                            mod,
                            KernelModuleTest.Status.REJECTED,
                            insmodError(mod, r),
                            detailUi = insmodErrorUi(mod, r)
                        )
                    }
                }
            }
        }
    }

    /**
     * Loads a module with no parameters, reads [ModuleOutput.PARAMS] and up to 400 kernel log lines
     * (ESCA te_rail logs one line per rail plus per-domain requests, up to 17 x 21 on 1580), and
     * unloads it. Uses a unique /dev/kmsg marker to isolate lines from this load.
     */
    private suspend fun loadReadUnload(mod: String, ko: String): ShellResult {
        val marker = "exyvolt_test_mark_${System.nanoTime()}"
        val d = '$'
        return shell.exec(
            """
            echo '$marker' > /dev/kmsg 2>/dev/null
            N=$d(dmesg | wc -l)
            insmod ${RootShell.shellQuote(ko)} || { rc=$d?; dmesg | tail -n 80 | grep -F '$mod: ' | tail -n 3 >&2; exit ${d}rc; }
            for p in ${ModuleOutput.PARAMS.joinToString(" ")}; do
              f=/sys/module/$mod/parameters/${d}p
              [ -r "${d}f" ] && { echo "${ModuleOutput.PARAM_MARK}${d}p"; cat "${d}f"; }
            done
            OUT=$d(dmesg | sed -n '/$marker/,${d}p')
            [ -z "${d}OUT" ] && OUT=$d(dmesg | tail -n +$d((N + 1)))
            echo '${ModuleOutput.KMSG_MARK}'
            echo "${d}OUT" | grep -F '$mod' | sed 's/^\[[^]]*\] *//' | tail -n 400
            rmmod $mod 2>/dev/null || true
            true
            """.trimIndent()
        )
    }


    /** GPU-only operations must never unload a shared module carrying manual CPU settings. */
    suspend fun ensureGpuOnlyCurve() {
        val keys = ChipProfiles.current.clusters.joinToString(" ") { it.key }
        val check = shell.exec(
            """
            (
              if [ -d /sys/module/te_curve ]; then
                for key in $keys; do
                  value=$(cat /sys/module/te_curve/parameters/${'$'}key) || exit 1
                  case "${'$'}value" in *[!0,]*) exit 1 ;; esac
                done
              fi
              echo OK
            )
            """.trimIndent()
        )
        coreRequire(check.isSuccess && check.stdout.trim() == "OK",
            { CoreText.Res(CoreTextKey.REPO_CPU_CURVE_PROTECTED) }) { "Cannot exclude active CPU curve" }
    }

    private suspend fun unloadConflictingGpu(includeCpu: Boolean = false) {
        if (!includeCpu) ensureGpuOnlyCurve()
        val modules = HardwareSpec.CONFLICTING_GPU_MODULES.joinToString(" ")
        val result = shell.exec(
            "( for m in $modules; do if [ -d /sys/module/\$m ]; then rmmod \$m || exit 1; fi; done )"
        )
        coreRequire(result.isSuccess, { CoreText.Res(CoreTextKey.REPO_LEGACY_UNLOAD_FAIL, result.stderrText) }) {
            "Module unload failed: ${result.stderr}"
        }
    }

    /** Conflicting third-party GPU modules currently loaded (ExyVolt modules are excluded). */
    suspend fun loadedLegacyGpuModules(): List<String> {
        val loaded = shell.exec("cut -d' ' -f1 /proc/modules").stdout.lines().map { it.trim() }.toSet()
        return HardwareSpec.CONFLICTING_GPU_MODULES.filter { it !in ModuleEngine.ALL_MODULES && it in loaded }
    }

    /**
     * Unloads only third-party GPU modules (leaving user's te_curve/te_gguard alone) and cycles GPU
     * devfreq back to stock so the kernel load test can probe te_curve.
     */
    suspend fun unloadLegacyGpuModules(): CoreText {
        val legacy = loadedLegacyGpuModules()
        if (legacy.isEmpty()) return CoreText.Res(CoreTextKey.REPO_LEGACY_NONE)
        shell.exec(legacy.joinToString("; ") { "rmmod $it || true" })
        cycleGpuDevfreq()
        val left = loadedLegacyGpuModules()
        coreRequire(
            left.isEmpty(),
            uiText = { CoreText.Res(CoreTextKey.REPO_LEGACY_UNLOAD_FAIL, left.joinToString(", ")) },
            debugMessage = { "O kernel não descarregou ${left.joinToString(", ")}: reinicie sem o módulo da outra ferramenta." }
        )
        return CoreText.Res(CoreTextKey.REPO_LEGACY_UNLOADED, legacy.joinToString(", "))
    }

    /** Read-only device collection for SupportLog (one su call, up to 60 s; ~15 s on 2600). */
    suspend fun collectSupportData(needed: Collection<String>): String {
        val res = RootShell(timeoutSeconds = 60L).exec(SupportLog.collectScript(needed))
        return res.stdout.ifBlank { "(coleta sem saída: ${res.stderr.ifBlank { "root indisponível" }})" }
    }

    /** Exports the support log to /sdcard/Download/ExyVolt and returns its public path. */
    suspend fun exportSupportLog(text: String, fileName: String): String {
        val tmp = File(cacheDir, fileName)
        tmp.writeText(text)
        val dir = "/sdcard/Download/ExyVolt"
        val dst = "$dir/$fileName"
        val res = shell.exec("mkdir -p $dir && cp ${RootShell.shellQuote(tmp.absolutePath)} ${RootShell.shellQuote(dst)} && chmod 644 ${RootShell.shellQuote(dst)}")
        tmp.delete()
        require(res.isSuccess) { "Falha ao salvar o log: ${res.stderr.ifBlank { "sem root" }}" }
        return dst
    }

    /**
     * Best-effort copy of a staged file (e.g. `.png` card) to `/sdcard/Download/ExyVolt/<fileName>`.
     * Returns the public path on success, or `null` when root or shared storage is unavailable.
     */
    suspend fun copyFileToPublicDownloads(src: File, fileName: String = src.name): String? {
        val dir = "/sdcard/Download/ExyVolt"
        val dst = "$dir/$fileName"
        val res = shell.exec("mkdir -p $dir && cp ${RootShell.shellQuote(src.absolutePath)} ${RootShell.shellQuote(dst)} && chmod 644 ${RootShell.shellQuote(dst)}")
        return dst.takeIf { res.isSuccess }
    }

    /**
     * Steps GPU through [targetKhz] so new voltages take effect, releases devfreq, and restores any
     * user-requested GPU clock bounds for this boot.
     */
    private suspend fun cycleGpuDevfreq(targetKhz: Int = ChipProfiles.current.gpuMinKhz) {
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        shell.exec(
            "echo 0 > $df/min_freq; echo 0 > $df/max_freq; " +
                "echo $targetKhz > $df/max_freq; echo $targetKhz > $df/min_freq; " +
                "sleep 1; echo 0 > $df/min_freq; echo 0 > $df/max_freq" + gpuRequestScript().let { if (it.isEmpty()) "" else "; $it" }
        )
    }

    /** Restores user-requested GPU clock bounds for this boot after releasing devfreq. */
    suspend fun restoreGpuClockRequest() {
        val s = gpuRequestScript()
        if (s.isNotEmpty()) shell.exec(s)
    }

    /** Shell writes restoring the requested GPU range (max before min while unlocked); empty == stock. */
    private fun gpuRequestScript(): String {
        val p = ChipProfiles.current
        val keep = ClockRequests.gpuRangeToRestore(clockRequest("G3D"), p.gpuMinKhz, p.gpuMaxKhz) ?: return ""
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        return "echo ${keep.maxKhz} > $df/max_freq; echo ${keep.minKhz} > $df/min_freq"
    }

    private suspend fun cycleCpuCluster(cluster: CpuClusterSpec, cooling: Map<String, Int>) {
        val pol = "/sys/devices/system/cpu/cpufreq/${cluster.policy}"
        val curMax = shell.readFile("$pol/scaling_max_freq")?.trim()?.toIntOrNull() ?: return
        val hwMin = shell.readFile("$pol/cpuinfo_min_freq")?.trim()?.toIntOrNull() ?: return
        val hwMax = shell.readFile("$pol/cpuinfo_max_freq")?.trim()?.toIntOrNull() ?: return
        if (curMax == hwMin) return
        // scaling_max_freq reports the effective ceiling: under thermal throttling, writing it back
        // directly would pin the thermal cap as a user limit.
        val coolType = ClockRequests.coolingType(cluster.policy, HardwareSpec.CPU_CLUSTERS.map { it.policy })
        val cooled = (coolType?.let { cooling[it] } ?: 0) > 0
        val restore = ClockRequests.cpuMaxToRestore(clockRequest(cluster.policy), curMax, hwMax, cooled)
        shell.writeFile("$pol/scaling_max_freq", hwMin.toString())
        shell.exec("sleep 0.1")
        shell.writeFile("$pol/scaling_max_freq", restore.toString())
    }

    private suspend fun readCooling(): Map<String, Int> =
        parseCooling(shell.exec(TickScripts.READ_FNS + "\n" + TickScripts.COOLING).stdout.lineSequence())

    private fun parseCooling(lines: Sequence<String>): Map<String, Int> = lines.mapNotNull { line ->
        if (!line.startsWith("COOL_")) return@mapNotNull null
        val eq = line.indexOf('=')
        if (eq < 0) null else line.substring(5, eq) to (line.substring(eq + 1).trim().toIntOrNull() ?: 0)
    }.toMap()

    // User-requested clock bounds valid for the current boot (see ClockRequests).
    private val clockRequestsFile get() = File(cacheDir, "clock_requests.txt")
    private val bootHash: String? by lazy { SweepCrash.readBootHash() }
    private val clockRequestsLock = Any()

    private fun loadClockRequests(): Map<String, ClockRequests.Request> =
        ClockRequests.parse(runCatching { clockRequestsFile.readText() }.getOrNull(), bootHash)

    /** Saved user clock range for a domain ("G3D" or cpufreq policy) in this boot, if any. */
    fun clockRequest(key: String): ClockRequests.Request? = loadClockRequests()[key]

    fun profileClockRequests(domains: List<ClockDomainCaps>): Map<String, ClockRequests.Request> =
        ClockRequests.forProfile(domains, loadClockRequests())

    private fun updateClockRequests(change: (MutableMap<String, ClockRequests.Request>) -> Unit) {
        val hash = bootHash ?: return
        synchronized(clockRequestsLock) {
            val map = loadClockRequests().toMutableMap()
            val before = map.toMap()
            change(map)
            if (map != before) runCatching { clockRequestsFile.writeAtomicText(ClockRequests.encode(hash, map)) }
        }
    }


    private val curvaPath get() = "$dataDir/curva.txt"

    /** Saves the current curve to curva.txt.bak before overwriting to prevent accidental loss. */
    private suspend fun backupCurva() {
        val q = RootShell.shellQuote(curvaPath)
        shell.exec("[ -f $q ] && cp -f $q ${RootShell.shellQuote("$curvaPath.bak")} || true")
    }

    suspend fun saveCustomCurva(curvaText: String): CoreText {
        FvmapMath.parseCurvaText(curvaText)
        shell.exec("mkdir -p ${RootShell.shellQuote(dataDir)}")
        backupCurva()
        val temp = "$curvaPath.new"
        ProbePolicy.assertWritablePath(curvaPath)
        val write = shell.writeFile(temp, curvaText)
        val res = if (write.isSuccess) {
            shell.exec("mv -f ${RootShell.shellQuote(temp)} ${RootShell.shellQuote(curvaPath)}")
        } else write
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_CURVA_SAVE_FAILED, res.stderrText) },
            debugMessage = { "Falha ao gravar curva.txt: ${res.stderr}" }
        )
        return CoreText.Res(CoreTextKey.REPO_CURVA_SAVED)
    }

    /** Current curva.txt contents (null if absent). Pure read with no hardware side effects. */
    suspend fun readCurvaText(): String? = shell.readFile(curvaPath)

    /** Deletes curva.txt (backed up in curva.txt.bak). UV remains off until a new Sweep runs. */
    suspend fun deleteCurva(): CoreText {
        backupCurva()
        val res = shell.exec("rm -f ${RootShell.shellQuote(curvaPath)}")
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_CURVA_DELETE_FAILED, res.stderrText) },
            debugMessage = { "Falha ao apagar curva.txt: ${res.stderr}" }
        )
        return CoreText.Res(CoreTextKey.REPO_CURVA_DELETED)
    }

    /**
     * Initializes the data directory. ExyVolt ships no stock curve: curva.txt only exists after
     * Auto-Sweep or manual Advanced tuning. Any legacy sample curve is removed here.
     */
    suspend fun ensureDataDir(): String {
        shell.exec("mkdir -p ${RootShell.shellQuote(dataDir)}")
        val raw = shell.readFile(curvaPath) ?: return "Sem curva: rode o Sweep."
        if (FvmapMath.detectCurvaSource(raw).origin == CurvaOrigin.LEGACY) {
            shell.exec("rm -f ${RootShell.shellQuote(curvaPath)}")
            return "Curva de testes antiga removida: rode o Sweep."
        }
        return "curva.txt verificada em $dataDir"
    }

    /**
     * Verifies [raw] may be applied to this GPU: must originate from Sweep (Auto-Sweep or manual
     * Advanced) and, if fingerprinted, match the live stock fvmap.
     */
    fun requireUsableCurva(raw: String, liveG3d: List<FvPoint>): List<CurvaPoint> {
        val src = FvmapMath.detectCurvaSource(raw)
        coreRequire(
            src.calibrated,
            uiText = {
                CoreText.Res(
                    when (src.origin) {
                        CurvaOrigin.LEGACY -> CoreTextKey.REPO_CURVA_LEGACY
                        CurvaOrigin.MISSING -> CoreTextKey.REPO_CURVA_MISSING
                        else -> CoreTextKey.REPO_CURVA_NOT_FROM_SWEEP
                    }
                )
            },
            debugMessage = {
                when (src.origin) {
                    CurvaOrigin.LEGACY -> "A curva salva é a curva de testes de versões antigas, medida em outro aparelho. Rode o Sweep."
                    CurvaOrigin.MISSING -> NO_CURVE_MESSAGE
                    else -> "A curva salva não veio do Sweep deste aparelho. Rode o Sweep."
                }
            }
        )
        coreRequire(
            src.matches(FvmapMath.fvmapFingerprint(liveG3d)) != false,
            uiText = { CoreText.Res(CoreTextKey.REPO_CURVA_FINGERPRINT_MISMATCH) },
            debugMessage = { "Esta curva foi medida com outra tabela de fábrica (outro chip ou outro firmware). Rode o Sweep de novo." }
        )
        val curve = FvmapMath.parseCurvaText(raw)
        coreRequire(FvmapMath.matchesTable(liveG3d, curve),
            { CoreText.Res(CoreTextKey.REPO_CURVA_FINGERPRINT_MISMATCH) }) { "G3D table mismatch" }
        return curve
    }

    suspend fun readLiveFvmap(): ParsedFvTable {
        val loaded = shell.exec("lsmod | grep -q '^te_curve ' && echo 1 || echo 0").stdout == "1"
        if (!loaded) {
            val ko = resolveModulePath("te_curve")
            val ins = insmodDiagnosed("te_curve", ko)
            coreRequire(ins.isSuccess, { insmodErrorUi("te_curve", ins) }) { insmodError("te_curve", ins) }
        }
        return try {
            val raw = shell.readFile("/sys/module/te_curve/parameters/table")
                ?: coreError(CoreTextKey.REPO_CURVA_TABLE_UNREADABLE, "Não foi possível ler /sys/module/te_curve/parameters/table.")
            FvmapMath.parseTeCurveTable(raw)
        } finally {
            if (!loaded) shell.exec("rmmod te_curve 2>/dev/null || true")
        }
    }


    suspend fun liveCurves(): List<FvPoint> =
        ProfileCurves.capture(readLiveFvmap().points, ChipProfiles.current)

    fun planCurves(before: List<FvPoint>, cpu: List<FvPoint>?, raw: String?): List<FvPoint> {
        val gpu = before.filter { it.domain == "G3D" }
        val steps = if (raw == null) List(gpu.size) { 0 } else {
            val targets = requireUsableCurva(raw, gpu)
            val offsets = FvmapMath.computeCurveSteps(gpu, targets)
            coreRequire(gpu.indices.all { i ->
                gpu[i].origUv + offsets[i] * HardwareSpec.STEP_UV == targets[i].targetUv
            }, { CoreText.Res(CoreTextKey.PROFILE_TABLE_INVALID) }) { "GPU curve cannot be represented exactly" }
            offsets
        }
        return ProfileCurves.target(before, cpu, steps, ChipProfiles.current)
    }

    /** Replace the shared module once, carrying every active domain across GPU-only changes. */
    suspend fun replaceCurves(before: List<FvPoint>, next: List<FvPoint>) {
        if (before == next) return
        val changes = ProfileCurves.changedDomains(before, next)
        try {
            installAndCheck(next, changes)
        } catch (failure: Exception) {
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                installAndCheck(before, changes)
            }
            throw failure
        }
    }

    suspend fun restoreCurves(before: List<FvPoint>) {
        val current = liveCurves()
        if (current == before) return
        val restored = ProfileCurves.target(current, before.filter { it.domain != "G3D" },
            before.filter { it.domain == "G3D" }.map { it.deltaSteps }, ChipProfiles.current)
        coreRequire(restored == before, { CoreText.Res(CoreTextKey.PROFILE_TABLE_INVALID) }) { "Stock table changed" }
        installAndCheck(before, ProfileCurves.changedDomains(current, before))
    }

    private suspend fun installAndCheck(rows: List<FvPoint>, changes: Set<String>) {
        if (rows.any { it.deltaSteps < 0 }) {
            applyManualCurves(ProfileCurves.steps(rows), changes)
        } else {
            unloadConflictingGpu(includeCpu = true)
            cycleChangedDomains(changes)
        }
        coreRequire(liveCurves() == rows, { CoreText.Res(CoreTextKey.PROFILE_TABLE_INVALID) }) {
            "Voltage readback differs from requested profile"
        }
    }

    // --- Trial expiry outside the app process (see TrialWatchdog) ---

    private val trialFile get() = File(cacheDir, "uv_trial").absolutePath

    @Volatile private var trialToken: String? = null

    /**
     * Starts (or restarts) the root-side countdown that returns GPU and CPU to stock unless
     * [disarmTrial] runs first. Throws when the countdown cannot be confirmed running.
     */
    suspend fun armTrial(domains: Set<String>) {
        val p = ChipProfiles.current
        val cool = readCooling()
        val cpuMax = p.clusters.filter { it.domainName in domains }.mapNotNull { cl ->
            val pol = "/sys/devices/system/cpu/cpufreq/${cl.policy}"
            val curMax = shell.readFile("$pol/scaling_max_freq")?.trim()?.toIntOrNull() ?: return@mapNotNull null
            val hwMax = shell.readFile("$pol/cpuinfo_max_freq")?.trim()?.toIntOrNull() ?: return@mapNotNull null
            val coolType = ClockRequests.coolingType(cl.policy, p.policies)
            val cooled = (coolType?.let { cool[it] } ?: 0) > 0
            cl.policy to ClockRequests.cpuMaxToRestore(clockRequest(cl.policy), curMax, hwMax, cooled)
        }.toMap()
        val token = java.lang.Long.toString(System.nanoTime(), 36)
        val restore = TrialWatchdog.restoreStockScript(p.gpuDevfreqDir, p.gpuMinKhz, gpuRequestScript(), cpuMax)
        val res = shell.exec(TrialWatchdog.armScript(trialFile, token, restore))
        coreRequire(res.stdout.trim() == "ARMED", { CoreText.Res(CoreTextKey.PROFILE_WATCHDOG) }) {
            "Trial watchdog did not start: ${res.stderr}"
        }
        trialToken = token
    }

    /** true if no trial is pending or it was disarmed in time; false if it already returned to stock. */
    suspend fun disarmTrial(): Boolean {
        val token = trialToken ?: return true
        val ok = shell.exec(TrialWatchdog.disarmScript(trialFile, token)).stdout.trim() == "DISARMED"
        trialToken = null
        return ok
    }

    // --- Silicon DNA: fine-grained GPU control during Stock vs UV test ---

    /** Saved curve verified for this GPU (origin + fingerprint), converted into steps. */
    data class UsableCurve(val g3d: List<FvPoint>, val steps: List<Int>, val spec: String)

    suspend fun loadUsableCurve(): UsableCurve {
        val raw = shell.readFile(curvaPath) ?: coreError(CoreTextKey.REPO_CURVA_MISSING, NO_CURVE_MESSAGE)
        val g3d = readLiveFvmap().points.filter { it.domain == "G3D" }.sortedBy { it.index }
        val curva = requireUsableCurva(raw, g3d)
        val steps = FvmapMath.computeCurveSteps(g3d, curva)
        return UsableCurve(g3d, steps, FvmapMath.formatStepsParam(steps))
    }

    /** Pre-test GPU state snapshot so it can be restored accurately afterwards. */
    data class GpuTestSnapshot(
        /** Active te_curve parameters (g3d, cl0..cl3); null when unloaded. */
        val curveParams: Map<String, String>?,
        val guardLoaded: Boolean,
        val minKhz: Int?,
        val maxKhz: Int?,
        val availableKhz: List<Int>
    )

    private val stepsParamRe = Regex("^-?\\d+(,-?\\d+)*$")

    suspend fun snapshotGpuForTest(): GpuTestSnapshot {
        ensureGpuOnlyCurve()
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        val out = shell.exec(
            """
            if grep -q '^te_curve ' /proc/modules; then
              echo CURVE=1
              for p in g3d cl0 cl1 cl2 cl3; do v=; read -r v 2>/dev/null < /sys/module/te_curve/parameters/${'$'}p; echo "P_${'$'}p=${'$'}v"; done
            else
              echo CURVE=0
            fi
            grep -q '^te_gguard ' /proc/modules && echo GUARD=1 || echo GUARD=0
            v=; read -r v 2>/dev/null < $df/min_freq; echo "MIN=${'$'}v"
            v=; read -r v 2>/dev/null < $df/max_freq; echo "MAX=${'$'}v"
            a=; while read -r l || [ -n "${'$'}l" ]; do a="${'$'}a${'$'}l "; done 2>/dev/null < $df/available_frequencies; echo "AVAIL=${'$'}a"
            """.trimIndent()
        ).stdout
        val kv = out.lines().mapNotNull { ln ->
            val eq = ln.indexOf('=')
            if (eq > 0) ln.substring(0, eq) to ln.substring(eq + 1).trim() else null
        }.toMap()
        val params = if (kv["CURVE"] == "1") {
            kv.filterKeys { it.startsWith("P_") }
                .mapKeys { it.key.removePrefix("P_") }
                .filterValues { it.matches(stepsParamRe) }
        } else null
        return GpuTestSnapshot(
            curveParams = params,
            guardLoaded = kv["GUARD"] == "1",
            minKhz = kv["MIN"]?.toIntOrNull(),
            maxKhz = kv["MAX"]?.toIntOrNull(),
            availableKhz = kv["AVAIL"].orEmpty().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.sorted()
        )
    }

    /**
     * Temporarily uncovers and write-locks `/sys/kernel/gpu/gpu_max_clock` (`0444`) while an
     * active GPU benchmark or Auto-Sweep runs.
     *
     * This blocks userspace HyPer/SDHMS (`uid=1000`, which has no `CAP_DAC_OVERRIDE`) from
     * injecting thermal/scenario caps through `exynos_ski_gpu_max_qos`, while leaving every
     * kernel-internal hardware protection intact (`exynos_tmu_gpu_max_qos`, `exynos_afm_gpu_max_qos`,
     * and `sec_pm_smpl_warn` never touch sysfs). Always paired with [releaseGpuMaxClockIsolation].
     */
    suspend fun isolateGpuMaxClockForTest(maxKhz: Int): Boolean {
        if (maxKhz <= 0) return false
        ProbePolicy.assertWritablePath(GPU_MAX_CLOCK_PATH)
        val p = GPU_MAX_CLOCK_PATH
        // Record the original mode before touching the node; without a record, leave it alone.
        val marker = gpuMaxIsolationMarker
        val recorded = runCatching { marker.readText() }.getOrNull()?.let { GpuMaxIsolation.modeToRestore(it, bootHash) }
        if (recorded == null) {
            val mode = shell.exec("stat -c %a $p 2>/dev/null").stdout.trim()
            val record = GpuMaxIsolation.record(mode, bootHash) ?: return false
            if (runCatching { marker.writeAtomicText(record) }.isFailure) return false
        }
        val ok = shell.exec("chmod 0644 $p && echo $maxKhz > $p && chmod 0444 $p").isSuccess
        if (!ok) releaseGpuMaxClockIsolation()
        return ok
    }

    /**
     * Restores `/sys/kernel/gpu/gpu_max_clock` permissions after a test ends (or on app startup
     * following a crash during a test). Acts only on a change this app recorded in this boot, and
     * forgets it only once the restored mode reads back.
     */
    suspend fun releaseGpuMaxClockIsolation() {
        val marker = gpuMaxIsolationMarker
        val saved = runCatching { marker.readText().trim() }.getOrNull() ?: return
        val mode = GpuMaxIsolation.modeToRestore(saved, bootHash)
        if (mode == null) {
            // Another boot: the kernel recreated the node with its own permissions.
            marker.delete()
            return
        }
        val p = GPU_MAX_CLOCK_PATH
        val res = shell.exec("[ ! -e $p ] || { chmod $mode $p && [ \"\$(stat -c %a $p)\" = \"$mode\" ]; }")
        if (res.isSuccess) marker.delete()
    }

    /** Prepares test state: only te_gguard loaded (te_curve unloaded = stock voltage) and HyPer isolated. */
    suspend fun prepareGpuForTest(): Boolean {
        unloadConflictingGpu()
        val guardKo = resolveModulePath("te_gguard")
        val r = insmodDiagnosed("te_gguard", guardKo)
        coreRequire(r.isSuccess, { insmodErrorUi("te_gguard", r) }) { insmodError("te_gguard", r) }
        return runSuspendCatching { isolateGpuMaxClockForTest(ChipProfiles.current.gpuMaxKhz) }.getOrDefault(false)
    }

    /**
     * Toggles Stock (te_curve unloaded) <-> UV (te_curve with [spec]) and forces a DVFS transition
     * through [viaKhz] so the new voltage takes effect, ending locked at [lockKhz].
     */
    suspend fun setTestCurve(uv: Boolean, spec: String, lockKhz: Int, viaKhz: Int) {
        val toggle = if (uv) {
            coreRequire(spec.matches(stepsParamRe), { CoreText.Res(CoreTextKey.REPO_CURVA_INVALID_PARAM) }) { "Parâmetro de curva inválido." }
            "if ! grep -q '^te_curve ' /proc/modules; then insmod ${RootShell.shellQuote(resolveModulePath("te_curve"))} g3d=$spec || exit 3; fi"
        } else {
            "if grep -q '^te_curve ' /proc/modules; then rmmod te_curve || exit 3; fi"
        }
        val r = shell.exec("$toggle\n${relockScript(lockKhz, viaKhz)}")
        coreRequire(
            r.isSuccess,
            uiText = {
                CoreText.Res(
                    if (uv) CoreTextKey.REPO_CURVA_SWITCH_FAILED_UV else CoreTextKey.REPO_CURVA_SWITCH_FAILED_STOCK,
                    r.stderrText
                )
            },
            debugMessage = { "Falha ao trocar ${if (uv) "para a curva UV" else "para a fábrica"}: ${r.stderr}" }
        )
    }

    /** Locks GPU at [lockKhz] via [viaKhz] (min=max at both). */
    suspend fun lockGpuForTest(lockKhz: Int, viaKhz: Int) {
        val r = shell.exec(relockScript(lockKhz, viaKhz))
        coreRequire(
            r.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_GPU_LOCK_FAILED, r.stderrText) },
            debugMessage = { "Falha ao travar o clock da GPU: ${r.stderr}" }
        )
    }

    private fun relockScript(lockKhz: Int, viaKhz: Int): String {
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        // Reset min=0 before touching max so no write ever violates min <= max.
        return "echo 0 > $df/min_freq; echo $viaKhz > $df/max_freq; echo $viaKhz > $df/min_freq; sleep 0.15; " +
            "echo 0 > $df/min_freq; echo $lockKhz > $df/max_freq; echo $lockKhz > $df/min_freq"
    }

    /**
     * GPU PMIC rail voltage via te_rail (mV); null if te_rail is absent or another domain pins the
     * rail (see [RailParser.gpuRailMv]).
     */
    suspend fun readGpuRailMv(): Double? =
        runSuspendCatching { readRailsDiag() }.getOrNull()?.let(RailParser::gpuRailMv)

    /**
     * Restores GPU to [snap]: same curve (or stock), guard state, and clock bounds.
     *
     * A GPU curve only comes back with te_gguard confirmed loaded and the applied steps read back;
     * otherwise te_curve is unloaded, the GPU stays at stock voltage, and this throws after the clock
     * bounds are restored.
     */
    suspend fun restoreGpuAfterTest(snap: GpuTestSnapshot) {
        val failure = runSuspendCatching { restoreTestCurve(snap) }.exceptionOrNull()
        // Release userspace gpu_max_clock isolation before restoring clock bounds.
        runSuspendCatching { releaseGpuMaxClockIsolation() }
        // Trigger DVFS transition so restored voltage applies, then restore prior clock bounds.
        cycleGpuDevfreq()
        val avail = snap.availableKhz
        val min = snap.minKhz
        val max = snap.maxKhz
        val userLimits = avail.isNotEmpty() && min != null && max != null && min in avail && max in avail &&
            (min != avail.first() || max != avail.last()) && min <= max
        // If an app clock request exists this boot, cycleGpuDevfreq already restored it (snap may hold a thermal cap).
        if (userLimits && clockRequest("G3D") == null) setGpuFreq(min!!, max!!)
        if (failure != null) throw failure
    }

    private suspend fun unloadTestCurve() {
        val r = shell.exec("[ ! -d /sys/module/te_curve ] || rmmod te_curve")
        coreRequire(r.isSuccess, { CoreText.Res(CoreTextKey.REPO_LEGACY_UNLOAD_FAIL, "te_curve") }) {
            "te_curve did not unload: ${r.stderr}"
        }
    }

    private suspend fun restoreTestCurve(snap: GpuTestSnapshot) {
        unloadTestCurve()
        val params = snap.curveParams?.filterValues { it.isNotBlank() }
        val hasG3d = params?.containsKey("g3d") == true
        if (!hasG3d && !snap.guardLoaded) {
            shell.exec("[ ! -d /sys/module/te_gguard ] || rmmod te_gguard")
        }
        if (params == null) return
        val args = params.entries.joinToString(" ") { (k, v) -> "$k=$v" }
        val guard = RootShell.shellQuote(resolveModulePath("te_gguard"))
        val curve = RootShell.shellQuote(resolveModulePath("te_curve"))
        val loadGuard = if (hasG3d || snap.guardLoaded) {
            "[ -d /sys/module/te_gguard ] || insmod $guard || exit 1; [ -d /sys/module/te_gguard ] || exit 1; "
        } else ""
        val readBack = params.entries.joinToString("") { (k, v) ->
            "v=; read -r v 2>/dev/null < /sys/module/te_curve/parameters/$k; [ \"\$v\" = '$v' ] || exit 1; "
        }
        val r = shell.exec("( ${loadGuard}insmod $curve $args || exit 1; ${readBack}exit 0 )")
        if (!r.isSuccess) {
            unloadTestCurve()
            coreError(CoreTextKey.DNA_ERR_RESTORE, "Curve not restored after the test, GPU left at stock: ${r.stderr}")
        }
    }


    suspend fun disableGpuMods(): CoreText {
        unloadConflictingGpu()
        cycleGpuDevfreq()
        return CoreText.Res(CoreTextKey.REPO_GPU_RESTORED_STOCK)
    }


    suspend fun readClockDomains(): List<ClockDomainCaps> =
        parseClockDomains(shell.exec(TickScripts.clockDomains(ChipProfiles.current)).stdout)

    private fun parseClockDomains(raw: String): List<ClockDomainCaps> {
        val kv = mutableMapOf<String, String>()
        raw.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) kv[line.substring(0, eq)] = line.substring(eq + 1).trim()
        }

        fun parseInts(rawStr: String?): List<Int> =
            rawStr.orEmpty().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }.filter { it > 0 }.distinct().sorted()

        fun parseWords(rawStr: String?): List<String> =
            rawStr.orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }.distinct()

        val out = mutableListOf<ClockDomainCaps>()
        val rawGFreqs = parseInts(kv["G_FREQS"]).map { if (it < 10_000) it * 1000 else it }.distinct().sorted()
        val profile = ChipProfiles.current
        val gFreqs = rawGFreqs.ifEmpty { profile.gpuFreqsKhz }
        out += ClockDomainCaps(
            key = "G3D",
            label = "GPU · ${profile.gpuName}",
            curKhz = kv["G_CUR"]?.toIntOrNull() ?: 0,
            minKhz = kv["G_MIN"]?.toIntOrNull() ?: 0,
            maxKhz = kv["G_MAX"]?.toIntOrNull() ?: 0,
            hwMinKhz = gFreqs.firstOrNull() ?: profile.gpuMinKhz,
            hwMaxKhz = gFreqs.lastOrNull() ?: profile.gpuMaxKhz,
            governor = kv["G_GOV"]?.ifBlank { "-" } ?: "-",
            availableGovernors = parseWords(kv["G_GOVS"]),
            availableFreqsKhz = gFreqs
        )

        HardwareSpec.CPU_CLUSTERS.forEach { cl ->
            val p = cl.policy
            val freqs = parseInts(kv["C_${p}_FREQS"])
            val hwMin = kv["C_${p}_HMIN"]?.toIntOrNull() ?: freqs.firstOrNull() ?: 0
            val hwMax = kv["C_${p}_HMAX"]?.toIntOrNull() ?: freqs.lastOrNull() ?: 0
            out += ClockDomainCaps(
                key = p,
                label = "${cl.domainName} · ${cl.label}",
                curKhz = kv["C_${p}_CUR"]?.toIntOrNull() ?: 0,
                minKhz = kv["C_${p}_MIN"]?.toIntOrNull() ?: hwMin,
                maxKhz = kv["C_${p}_MAX"]?.toIntOrNull() ?: hwMax,
                hwMinKhz = hwMin,
                hwMaxKhz = hwMax,
                governor = kv["C_${p}_GOV"]?.ifBlank { "-" } ?: "-",
                availableGovernors = parseWords(kv["C_${p}_GOVS"]),
                availableFreqsKhz = freqs
            )
        }
        val loaded = loadClockRequests()
        // Bounds changed outside the app: discard stale request.
        val stale = ClockRequests.stale(out, loaded)
        // Untouched domain currently at full hardware range: record baseline user range.
        val baseline = ClockRequests.baseline(out, loaded - stale)
        if (stale.isNotEmpty() || baseline.isNotEmpty()) updateClockRequests { m ->
            // Only remove the judged entry and never overwrite a request saved mid-read.
            stale.forEach { k -> if (m[k] == loaded[k]) m.remove(k) }
            baseline.forEach { (k, r) -> m.putIfAbsent(k, r) }
        }
        val requests = loaded - stale + baseline
        if (requests.isEmpty()) return out
        val cooling = parseCooling(raw.lineSequence())
        return ClockRequests.annotate(out, requests, cooling, HardwareSpec.CPU_CLUSTERS.map { it.policy })
    }

    /**
     * GPU devfreq governor. Only used to return to `sgpu_governor`: switching to any generic
     * governor clears sgpu's internal `governor_data` pointer, causing a NULL-deref kernel panic
     * when multimedia/AI writes `/sys/kernel/gpu/gpu_mm_min_clock`.
     */
    suspend fun setGpuGovernor(governor: String): CoreText {
        require(governor == GpuGovernorInfo.SGPU_DEVFREQ_GOVERNOR)
        val res = shell.writeFile("${HardwareSpec.GPU_DEVFREQ_DIR}/governor", governor)
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_GPU_GOV_SET_FAILED, res.stderrText) },
            debugMessage = { "Falha ao definir governador GPU: ${res.stderr}" }
        )
        return CoreText.Res(CoreTextKey.REPO_GPU_GOV_SET, governor)
    }

    /** Reads sgpu governor info: devfreq governor, sub-governor, parameters, and dvfs_table. */
    suspend fun readGpuGovernorInfo(): GpuGovernorInfo {
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        val raw = shell.exec(
            """
            I=$df/interface
            echo "GOV=§(cat $df/governor 2>/dev/null)"
            echo "SUB=§(cat §I/governor 2>/dev/null)"
            echo "SUBS=§(cat §I/available_governors 2>/dev/null)"
            echo "POLL=§(cat §I/polling_ms 2>/dev/null)"
            echo "UTIL=§(cat §I/utilization_source 2>/dev/null)"
            echo "HS=§(tail -n 1 §I/highspeed 2>/dev/null)"
            echo "#TABLE"
            cat §I/dvfs_table 2>/dev/null
            """.trimIndent().replace('§', '$')
        ).stdout
        val head = raw.substringBefore("#TABLE")
        val kv = mutableMapOf<String, String>()
        head.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) kv[line.substring(0, eq)] = line.substring(eq + 1).trim()
        }
        val hs = kv["HS"].orEmpty().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
        return GpuGovernorInfo(
            devfreqGovernor = kv["GOV"].orEmpty().ifBlank { "-" },
            subGovernor = kv["SUB"]?.takeIf { it.isNotBlank() },
            subAvailable = kv["SUBS"].orEmpty().split(Regex("\\s+")).filter { it.isNotBlank() }.distinct(),
            pollingMs = kv["POLL"]?.toIntOrNull(),
            utilizationSource = kv["UTIL"]?.takeIf { it.isNotBlank() },
            highspeedKhz = hs.getOrNull(0),
            highspeedLoad = hs.getOrNull(1),
            highspeedDelayMs = hs.getOrNull(2),
            levels = parseDvfsTable(raw.substringAfter("#TABLE", ""))
        )
    }

    /** Switches sgpu sub-governor (volatile until reboot) and verifies the change took effect. */
    suspend fun setGpuSubGovernor(name: String): CoreText {
        val path = "${HardwareSpec.GPU_DEVFREQ_DIR}/interface/governor"
        val res = shell.writeFile(path, name)
        coreRequire(
            res.isSuccess,
            uiText = {
                val err = if (res.stderr.isBlank() && res.stderrUi == null) CoreText.Res(CoreTextKey.REPO_GPU_SUBGOV_NEED_SGPU) else res.stderrText
                CoreText.Res(CoreTextKey.REPO_GPU_SUBGOV_SET_FAILED, err)
            },
            debugMessage = { "Falha ao trocar o governador da GPU: ${res.stderr.ifBlank { "o sgpu_governor precisa estar ativo" }}" }
        )
        val now = shell.readFile(path)?.trim()
        coreRequire(
            now == name,
            uiText = { CoreText.Res(CoreTextKey.REPO_GPU_SUBGOV_UNCHANGED, now ?: "?", name) },
            debugMessage = { "A GPU continuou em '${now ?: "?"}' em vez de '$name'." }
        )
        return CoreText.Res(CoreTextKey.REPO_GPU_GOV_SET, name)
    }

    private suspend fun readGpuDvfsTable(): List<GpuDvfsLevel> =
        parseDvfsTable(shell.exec("cat ${HardwareSpec.GPU_DEVFREQ_DIR}/interface/dvfs_table 2>/dev/null").stdout)

    /** Parses "freq voltage min max down(ms)" lines from dvfs_table (skips header). */
    private fun parseDvfsTable(raw: String): List<GpuDvfsLevel> =
        raw.lineSequence().mapNotNull { line ->
            val n = line.trim().split(Regex("\\s+")).mapNotNull { it.toIntOrNull() }
            if (n.size >= 5 && n[0] > 0) GpuDvfsLevel(n[0], n[1], n[2], n[3], n[4]) else null
        }.toList()

    // --- Silicon quality ---

    private val ectCacheFile get() = File(cacheDir, "ect_silicon.txt")

    /**
     * Builds Silicon quality report strictly from on-chip data: chip-id, OTP ASV fuses (read-only
     * te_asv), ECT reference for the ASV version, and verified stock voltages (fvmap + boot OPP).
     */
    suspend fun readSiliconReport(): SiliconReport {
        val notes = mutableListOf<String>()
        val noteTexts = mutableListOf<CoreText>()
        val chipRaw = shell.exec(
            "for f in product_id evt_ver lot_id; do v=; read -r v 2>/dev/null < /sys/devices/system/chip-id/\$f; echo \"\$f=\$v\"; done; " +
                "v=; read -r v 2>/dev/null < /sys/devices/soc0/soc_id; echo \"soc_id=\$v\"; echo \"bl=\$(getprop ro.boot.bootloader)\""
        ).stdout
        val chip = mutableMapOf<String, String>()
        chipRaw.lineSequence().forEach { line ->
            val eq = line.indexOf('=')
            if (eq > 0) chip[line.substring(0, eq)] = line.substring(eq + 1).trim()
        }

        val asvLines = runSuspendCatching { runReadOnlyDiagModule("te_asv", "te_asv").map { it.substringAfter("te_asv").trim() } }
        asvLines.exceptionOrNull()?.let { exc ->
            notes += "Fusíveis ASV indisponíveis: ${exc.message}"
            noteTexts += CoreText.Res(CoreTextKey.REPO_SILICON_NOTE_ASV_UNAVAILABLE, exc.toCoreText(CoreText.Res(CoreTextKey.KMI_ERR_UNKNOWN)))
        }
        val rawAsv = asvLines.getOrNull().orEmpty().joinToString("\n")
        val te = SiliconMath.parseTeAsv(rawAsv)
        val profile = ChipProfiles.current
        if (!profile.siliconDecode) {
            notes += "${profile.name}: por enquanto o Silício usa os grupos ASV do kernel e confere a tabela com a OPP do boot. " +
                "A decodificação dos fusíveis e as tabelas de referência do ECT ainda não foram mapeadas neste chip."
            noteTexts += CoreText.Res(CoreTextKey.REPO_SILICON_NOTE_DECODE_PENDING, profile.name)
        }
        val version = if (profile.siliconDecode) {
            te.words[3]?.let { SiliconMath.decodeHeader(it, profile.asvLayout).tableVersion }
        } else null

        val ect = version?.let { v ->
            runSuspendCatching { readEctSilicon(v, chip["bl"].orEmpty(), profile) }
                .onFailure { exc ->
                    notes += "Referência do ECT indisponível: ${exc.message}"
                    noteTexts += CoreText.Res(CoreTextKey.REPO_SILICON_NOTE_ECT_UNAVAILABLE, exc.toCoreText(CoreText.Res(CoreTextKey.KMI_ERR_UNKNOWN)))
                }
                .getOrNull()
        }
        val fv = runSuspendCatching { readLiveFvmap().points }
            .onFailure { exc ->
                notes += "Tensão de fábrica (fvmap) indisponível: ${exc.message}"
                noteTexts += CoreText.Res(CoreTextKey.REPO_SILICON_NOTE_FVMAP_UNAVAILABLE, exc.toCoreText(CoreText.Res(CoreTextKey.KMI_ERR_UNKNOWN)))
            }
            .getOrDefault(emptyList())
        val gpuTable = runSuspendCatching { readGpuDvfsTable() }.getOrDefault(emptyList()).associate { it.khz to it.uv }
        val boot = runSuspendCatching { readBootVoltTables() }.getOrDefault(emptyMap())

        // Stock snapshot is bound to bootloader + SoC (ECT and fvmap can change across bootloaders).
        val stockKey = "${chip["bl"].orEmpty()}|${chip["soc_id"].orEmpty()}"
        val snapshot = loadStockSnapshot(stockKey)
        val report = SiliconMath.buildReport(chip, te, ect, fv, gpuTable, rawAsv, notes, boot, snapshot, profile, noteTexts)
        if (report.cleanStock.isNotEmpty()) saveStockSnapshot(stockKey, snapshot + report.cleanStock)
        return report
    }

    private val stockFile: File get() = File(cacheDir, "fvmap_stock.txt")

    /** Previously verified stock tables: domain -> (kHz -> uV). */
    private fun loadStockSnapshot(key: String): Map<String, Map<Int, Int>> = runCatching {
        val lines = stockFile.takeIf { it.isFile }?.readLines() ?: return emptyMap()
        if (lines.firstOrNull() != "#KEY $key") return emptyMap()
        val out = linkedMapOf<String, MutableMap<Int, Int>>()
        lines.drop(1).forEach { ln ->
            val p = ln.trim().split(" ")
            val khz = p.getOrNull(1)?.toIntOrNull()
            val uv = p.getOrNull(2)?.toIntOrNull()
            if (p.size == 3 && khz != null && uv != null) out.getOrPut(p[0]) { mutableMapOf() }[khz] = uv
        }
        out
    }.getOrDefault(emptyMap())

    private fun saveStockSnapshot(key: String, tables: Map<String, Map<Int, Int>>) {
        runCatching {
            stockFile.writeText(buildString {
                appendLine("#KEY $key")
                tables.forEach { (dom, m) -> m.toSortedMap().forEach { (khz, uv) -> appendLine("$dom $khz $uv") } }
            })
        }
    }

    /** ECT tables for the ASV version, cached per bootloader and SoC (ECT only changes with bootloader). */
    private suspend fun readEctSilicon(version: Int, bootloader: String, profile: ChipProfile = ChipProfiles.current): SiliconMath.EctSilicon {
        val key = "#KEY $bootloader|${profile.soc}|v$version"
        runCatching {
            val f = ectCacheFile
            if (f.isFile) {
                val txt = f.readText()
                if (txt.lineSequence().firstOrNull() == key) {
                    val cached = SiliconMath.parseEctExtract(txt, version, profile)
                    if (cached.hasAnyData) return cached
                }
            }
        }
        val res = shell.exec(ectExtractScript(version, profile))
        val parsed = SiliconMath.parseEctExtract(res.stdout, version, profile)
        coreRequire(
            parsed.hasAnyData,
            uiText = {
                if (res.stdout.contains("#ERR")) CoreText.Res(CoreTextKey.REPO_ECT_DEBUGFS_FAILED)
                else CoreText.Res(CoreTextKey.REPO_ECT_TABLES_MISSING, version)
            },
            debugMessage = {
                if (res.stdout.contains("#ERR")) "o debugfs não montou para ler o ECT" else "tabelas ASV v$version ausentes no ECT"
            }
        )
        runCatching { ectCacheFile.writeText(key + "\n" + res.stdout + "\n") }
        return parsed
    }

    /**
     * Mounts debugfs only if needed (and unmounts only if mounted here) to extract ASV group count,
     * G3_ASVG_<version> (2600), V<domain> voltage references (2400/1580), and M<domain> frequency ceilings.
     */
    private fun ectExtractScript(version: Int, profile: ChipProfile = ChipProfiles.current): String {
        val want = (listOf("G3_ASVG_$version") + SiliconMath.minMaxTables(profile) + SiliconMath.voltRefTables(profile))
            .distinct()
            .joinToString(" ", prefix = " ", postfix = " ")
        return """
            D=/sys/kernel/debug; F=§D/ect/all_dump; M=0
            if [ ! -r §F ]; then mount -t debugfs debugfs §D 2>/dev/null && M=1; fi
            if [ -r §F ]; then
              awk -v want='$want' '
                /\[NUM OF ASV GROUP\]/ { if (!g) { print "#GROUPS " §NF; g = 1 } }
                /^\[ECT\]/ { p = 0 }
                /\[TABLE NAME\]/ { p = (index(want, " " §NF " ") > 0); r = 0; if (p) print "#T " §NF; next }
                p && /\[NUM OF ROW\]/ { r = §NF + 0; next }
                p && r > 0 && /^[ \t]*[0-9]/ { §1 = §1; print; r-- }
              ' §F
            else
              echo '#ERR debugfs'
            fi
            [ §M = 1 ] && umount §D 2>/dev/null
            true
        """.trimIndent().replace('§', '$')
    }

    suspend fun setCpuGovernor(policy: String, governor: String): CoreText {
        val res = shell.writeFile("/sys/devices/system/cpu/cpufreq/$policy/scaling_governor", governor)
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_CPU_GOV_SET_FAILED, policy, res.stderrText) },
            debugMessage = { "Falha ao definir governador $policy: ${res.stderr}" }
        )
        return CoreText.Res(CoreTextKey.REPO_CPU_GOV_SET, policy, governor)
    }

    suspend fun setCpuFreq(policy: String, minKhz: Int, maxKhz: Int): CoreText {
        coreRequire(minKhz <= maxKhz, { CoreText.Res(CoreTextKey.REPO_FREQ_MIN_GT_MAX) }) { "min_freq não pode superar max_freq." }
        val base = "/sys/devices/system/cpu/cpufreq/$policy"
        // max -> min -> max works whether raising or lowering the range.
        shell.writeFile("$base/scaling_max_freq", maxKhz.toString())
        val rMin = shell.writeFile("$base/scaling_min_freq", minKhz.toString())
        val rMax = shell.writeFile("$base/scaling_max_freq", maxKhz.toString())
        coreRequire(
            rMin.isSuccess && rMax.isSuccess,
            uiText = {
                val err = listOfNotNull(
                    rMin.takeIf { !it.isSuccess }?.stderrText,
                    rMax.takeIf { !it.isSuccess }?.stderrText
                )
                CoreText.Res(CoreTextKey.REPO_CPU_FREQ_SET_FAILED, policy, CoreText.Joined(err))
            },
            debugMessage = { "Falha ao ajustar clock $policy: ${rMin.stderr} ${rMax.stderr}" }
        )
        updateClockRequests { it[policy] = ClockRequests.Request(minKhz, maxKhz) }
        return CoreText.Res(CoreTextKey.REPO_CPU_FREQ_SET, policy, minKhz / 1000, maxKhz / 1000)
    }

    suspend fun setGpuFreq(minKhz: Int, maxKhz: Int): CoreText {
        coreRequire(maxKhz == 0 || minKhz <= maxKhz, { CoreText.Res(CoreTextKey.REPO_FREQ_MIN_GT_MAX) }) { "min_freq não pode superar max_freq." }
        val df = HardwareSpec.GPU_DEVFREQ_DIR
        shell.writeFile("$df/min_freq", "0")
        val rMax = shell.writeFile("$df/max_freq", maxKhz.toString())
        val rMin = shell.writeFile("$df/min_freq", minKhz.toString())
        coreRequire(
            rMin.isSuccess && rMax.isSuccess,
            uiText = {
                val err = listOfNotNull(
                    rMin.takeIf { !it.isSuccess }?.stderrText,
                    rMax.takeIf { !it.isSuccess }?.stderrText
                )
                CoreText.Res(CoreTextKey.REPO_GPU_FREQ_SET_FAILED, CoreText.Joined(err))
            },
            debugMessage = { "Falha ao ajustar devfreq da GPU: ${rMin.stderr} ${rMax.stderr}" }
        )
        // 0/0 releases devfreq: store full hardware range so ceiling notices keep working.
        val p = ChipProfiles.current
        val req = if (maxKhz == 0) ClockRequests.Request(p.gpuMinKhz, p.gpuMaxKhz) else ClockRequests.Request(minKhz, maxKhz)
        updateClockRequests { it["G3D"] = req }
        return if (minKhz == 0 && maxKhz == 0) {
            CoreText.Res(CoreTextKey.REPO_GPU_FREQ_RELEASED)
        } else {
            CoreText.Res(CoreTextKey.REPO_GPU_FREQ_SET, minKhz / 1000, maxKhz / 1000)
        }
    }


    private suspend fun applyManualCurves(
        deltasByDomain: Map<String, List<Int>>,
        changed: Set<String>
    ): CoreText {
        // te_curve domain -> module parameter (e.g. CPUCL2 is cl3 on 2400, cl2 on 2600).
        val paramMap = ChipProfiles.current.curveParams
        val activeParams = mutableListOf<String>()
        val touchedDomains = mutableListOf<String>()

        for ((domain, steps) in deltasByDomain) {
            if (steps.any { it < 0 }) {
                val key = paramMap[domain] ?: continue
                // Defense in depth: UI already clamps, enforce cap here too.
                val cap = if (domain == "G3D") HardwareSpec.MAX_GPU_DROP_STEPS else HardwareSpec.CPU_UV_UNLOCKED_CAP
                coreRequire(
                    steps.all { it in -cap..0 },
                    uiText = { CoreText.Res(CoreTextKey.REPO_MANUAL_STEPS_OUT_OF_RANGE, domain, cap) },
                    debugMessage = { "$domain: passos fora de -$cap..0." }
                )
                activeParams += "$key=${FvmapMath.formatStepsParam(steps)}"
                touchedDomains += domain
            }
        }
        coreRequire(
            activeParams.isNotEmpty(),
            uiText = { CoreText.Res(CoreTextKey.REPO_MANUAL_NONE_CHANGED) },
            debugMessage = { "Nenhum ponto alterado (todos em 0 passos)." }
        )

        unloadConflictingGpu(includeCpu = true)
        val guardLoaded = if ("G3D" in touchedDomains) {
            val guardKo = resolveModulePath("te_gguard")
            val rg = insmodDiagnosed("te_gguard", guardKo)
            coreRequire(rg.isSuccess, { insmodErrorUi("te_gguard", rg) }) { insmodError("te_gguard", rg) }
            true
        } else false

        val curveKo = resolveModulePath("te_curve")
        val rc = insmodDiagnosed("te_curve", curveKo, activeParams.joinToString(" "))
        if (!rc.isSuccess) {
            if (guardLoaded) shell.exec("rmmod te_gguard 2>/dev/null || true")
            coreError(insmodErrorUi("te_curve", rc), insmodError("te_curve", rc))
        }

        cycleChangedDomains(changed)
        return CoreText.Res(CoreTextKey.REPO_MANUAL_APPLIED, touchedDomains.joinToString(", "))
    }

    private suspend fun cycleChangedDomains(changes: Set<String>) {
        if ("G3D" in changes) cycleGpuDevfreq()
        val cycled = HardwareSpec.CPU_CLUSTERS.filter { it.domainName in changes }
        if (cycled.isNotEmpty()) {
            val cool = readCooling()
            cycled.forEach { cycleCpuCluster(it, cool) }
        }
    }

    suspend fun revertManualCurves(): CoreText {
        unloadConflictingGpu(includeCpu = true)
        cycleGpuDevfreq()
        val cool = readCooling()
        HardwareSpec.CPU_CLUSTERS.forEach { cycleCpuCluster(it, cool) }
        return CoreText.Res(CoreTextKey.REPO_MANUAL_REVERTED)
    }

    suspend fun setBatterySlateMode(enabled: Boolean): CoreText {
        val value = if (enabled) "1" else "0"
        val res = shell.writeFile("${HardwareSpec.BAT_DIR}/batt_slate_mode", value)
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_SLATE_SET_FAILED, res.stderrText) },
            debugMessage = { "Falha ao ajustar batt_slate_mode: ${res.stderr}" }
        )
        return CoreText.Res(if (enabled) CoreTextKey.REPO_SLATE_ON else CoreTextKey.REPO_SLATE_OFF)
    }

    /**
     * Toggles SIOP and restarts SDHMS (which only reads ssrm.disable at startup) so changes apply
     * immediately (see [SiopSync]).
     */
    suspend fun setSiopEnabled(enabled: Boolean): CoreText = restartSdhms(disable = !enabled)

    /** Restart waits for SDHMS respawn (up to 8 s) and siop_level reset (up to 4 s): needs longer timeout. */
    private val siopShell = RootShell(timeoutSeconds = 30L)

    /** Restarts SDHMS to re-read ssrm.disable; [disable] == null restarts without modifying the file. */
    suspend fun restartSdhms(disable: Boolean? = null): CoreText {
        val res = siopShell.exec(SiopSync.restartScript(disable))
        val r = SiopSync.parseRestart(res.stdout)
        coreRequire(
            res.isSuccess && r.verified(disable),
            uiText = {
                val err = if (res.stderr.isBlank() && res.stderrUi == null) CoreText.Res(CoreTextKey.SIOP_UNVERIFIED) else res.stderrText
                CoreText.Res(CoreTextKey.REPO_SIOP_FAILED, err)
            },
            debugMessage = { "Falha ao alterar SIOP: ${res.stderr.ifBlank { "sem resposta do shell" }}" }
        )
        return SiopSync.uiMessage(disable, r)
    }

    /** True when ssrm.disable exists but the running SDHMS process started before it was created. */
    suspend fun readSiopPending(): Boolean {
        val res = shell.exec(SiopSync.syncScript())
        if (!res.isSuccess) return false
        return SiopSync.pending(SiopSync.kv(res.stdout))
    }

    private suspend fun runReadOnlyDiagModule(modName: String, tag: String): List<String> {
        val ko = resolveModulePath(modName)
        // Unique /dev/kmsg marker: once the ring buffer is full, line count stays constant so
        // `tail -n +N` would return empty/stale output. Line count remains as fallback.
        // Marker must not contain `tag`, otherwise grep would match the marker itself.
        val marker = "exyvolt_diag_mark_${System.nanoTime()}"
        val cmd = """
            if grep -q '^$modName ' /proc/modules; then rmmod $modName 2>/dev/null || true; fi
            echo '$marker' > /dev/kmsg 2>/dev/null || true
            insmod ${RootShell.shellQuote(ko)} || { rc=${'$'}?; dmesg | tail -n 80 | grep -F '$modName: ' | tail -n 3 >&2; exit ${'$'}rc; }
            TAIL=${'$'}(dmesg | tail -n 320)
            OUT=${'$'}(printf '%s\n' "${'$'}TAIL" | sed -n '/$marker/,${'$'}p')
            [ -z "${'$'}OUT" ] && OUT="${'$'}TAIL"
            printf '%s\n' "${'$'}OUT" | grep -F '$tag' || true
            rmmod $modName 2>/dev/null || true
        """.trimIndent()
        val res = shell.exec(cmd)
        coreRequire(res.isSuccess, { KmiMath.explainInsmodFailureUi(modName, res.stderr) }) { KmiMath.explainInsmodFailure(modName, res.stderr) }
        return res.stdout.lines().filter { it.isNotBlank() }
    }

    suspend fun readRailsDiag(): List<RailReading> =
        RailParser.parse(runReadOnlyDiagModule("te_rail", "te_rail"))

    /** Detailed battery info (Diagnostics > Energy): driver attributes + CISD history in one su call. */
    suspend fun readBatteryDetails(): BatteryDetails {
        val out = shell.exec(TickScripts.battery())
        coreRequire(
            out.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_BATTERY_UNREADABLE, out.stderrText) },
            debugMessage = { "Bateria ilegível: ${out.stderr}" }
        )
        return coreRequireNotNull(
            parseBatteryDetails(out.stdout),
            uiText = { CoreText.Res(CoreTextKey.REPO_BATTERY_MISSING_DIR, HardwareSpec.BAT_DIR) },
            debugMessage = { "Bateria ilegível: ${HardwareSpec.BAT_DIR} não encontrado." }
        )
    }

    /** Parses [TickScripts.battery] output; null if battery sysfs directory is absent. */
    private fun parseBatteryDetails(text: String): BatteryDetails? {
        if (text.lineSequence().none { it.trim() == "BAT_OK" }) return null
        val head = text.substringBefore("---CISD---")
        val cisd = text.substringAfter("---CISD---", "").substringBefore("---CISDD---")
        val daily = text.substringAfter("---CISDD---", "")
        val kv = head.lines().mapNotNull { ln ->
            val eq = ln.indexOf('=')
            if (eq > 0) ln.substring(0, eq).trim() to ln.substring(eq + 1) else null
        }.toMap()
        return BatteryMath.parse(kv, cisd, daily)
    }

    private val ksuBoot by lazy { KsuBootRepository(shell, moduleEngine, dataDir, curvaPath) }

    suspend fun getKsuStatus(): KsuModuleStatus = ksuBoot.getStatus()

    suspend fun installKsuModule(): CoreText {
        // Boot module only accepts a curve measured on this device (never a generic curve).
        val curvaRaw = shell.readFile(curvaPath) ?: coreError(CoreTextKey.REPO_CURVA_MISSING, NO_CURVE_MESSAGE)
        requireUsableCurva(curvaRaw, readLiveFvmap().points.filter { it.domain == "G3D" })
        return ksuBoot.install(resolveModulePath("te_curve"), resolveModulePath("te_gguard"))
    }

    suspend fun resetKsuFailures(): CoreText = ksuBoot.resetFailures()
}

/** Scripts for the KernelSU/Magisk boot module that applies the saved GPU curve at boot. */
object BootScript {
    /**
     * Generates `curva_ligar.sh`: reads the stock G3D table via te_curve, builds `g3d=` with one
     * step entry per fvmap level from curva.txt (up to 20 steps), and cycles GPU devfreq through the
     * highest driver clock so the new voltages take effect.
     */
    fun curvaLigar(mod: String, profile: ChipProfile): String = """
        #!/system/bin/sh
        D=§{D:-$mod}; DF=${profile.gpuDevfreqDir}
        for m in te_gocl te_gocl4 te_g3dov te_cloff te_shift te_curve te_gguard; do lsmod | grep -q "^§m " && rmmod §m; done
        insmod §D/te_curve.ko || exit 1
        T=§(grep 'P G3D' /sys/module/te_curve/parameters/table); rmmod te_curve
        SPEC=""; i=0
        while [ §i -le ${profile.gpuLevels - 1} ]; do
          ORIG=§(echo "§T" | awk -v i=§i '§3==i {print §5}'); ALVO=§(awk -v i=§i '!/^#/ && §1==i {print §3}' §D/curva.txt)
          ST=0; [ -n "§ORIG" ] && [ -n "§ALVO" ] && [ §ALVO -lt §ORIG ] && ST=§(( (ORIG - ALVO) / ${HardwareSpec.STEP_UV} ))
          [ §ST -gt ${HardwareSpec.MAX_GPU_DROP_STEPS} ] && ST=${HardwareSpec.MAX_GPU_DROP_STEPS}
          [ §ST -gt 0 ] && S="-§ST" || S=0
          SPEC="§SPEC§{SPEC:+,}§S"; i=§((i+1))
        done
        insmod §D/te_gguard.ko || exit 1
        insmod §D/te_curve.ko g3d=§SPEC || { rmmod te_gguard; exit 1; }
        echo 0 > §DF/min_freq; echo 0 > §DF/max_freq; echo ${profile.gpuMaxKhz} > §DF/max_freq; echo ${profile.gpuMaxKhz} > §DF/min_freq; sleep 1; echo 0 > §DF/min_freq; echo 0 > §DF/max_freq
    """.trimIndent().replace('§', '$')
}
