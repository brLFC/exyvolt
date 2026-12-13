package com.exyvolt.app.core

/**
 * Telemetry tick scripts using shell builtins only. Each `$(cat file)` spawns a process (~14 ms on
 * device) whereas `read` takes ~0.04 ms; reading ~70 files with subshells cost nearly 1 s of CPU
 * every 2.5 s.
 */
internal object TickScripts {
    /** Section delimiters for [tick]. */
    const val SEC_CLOCKS = "@@EXV_CLK@@"
    const val SEC_BATTERY = "@@EXV_BAT@@"

    /**
     * `rd file [default]` puts line 1 into v (missing file -> default or "-");
     * `rl file` joins all lines separated by spaces (empty if missing).
     */
    val READ_FNS = """
        rd() { v=§{2--}; read -r v 2>/dev/null < "§1"; }
        rl() { v=; while read -r l || [ -n "§l" ]; do v="§v§l "; done 2>/dev/null < "§1"; }
    """.trimIndent().replace('§', '$')

    /**
     * Thermal cooling device states for CPU and GPU (`COOL_<type>=<cur_state>`): values > 0 indicate
     * thermal throttling is currently capping that domain.
     */
    val COOLING = """
        for c in /sys/class/thermal/cooling_device*; do
          rd §c/type ''; t=§v; rd §c/cur_state 0
          case §t in thermal-cpufreq-*|thermal-gpufreq-*) echo "COOL_§t=§v";; esac
        done
    """.trimIndent().replace('§', '$')

    /** Telemetry (plus power counters when [withPower]): KEY=value lines. */
    fun telemetry(p: ChipProfile, withPower: Boolean, fgPath: String? = null): String =
        READ_FNS + "\n" + telemetryBody(p, withPower, fgPath)

    /** Clocks and governors for the System tab. */
    fun clockDomains(p: ChipProfile): String = READ_FNS + "\n" + clockBody(p)

    /**
     * Battery sysfs attributes and CISD history (Diagnostics > Energy); BAT_OK when directory exists.
     * When [withSlow] is false, skips [BatteryMath.SLOW_KEYS] and the two 4 KB CISD JSON dumps
     * (which only change across hours/charge cycles) so 1.0 s fast ticks spawn zero external processes.
     */
    fun battery(withSlow: Boolean = true): String {
        val b = HardwareSpec.BAT_DIR
        val keys = if (withSlow) BatteryMath.SYSFS_KEYS else BatteryMath.SYSFS_KEYS - BatteryMath.SLOW_KEYS
        val cisd = if (!withSlow) "" else """
            echo "---CISD---"; head -c 4096 $b/cisd_data_json 2>/dev/null; echo
            echo "---CISDD---"; head -c 4096 $b/cisd_data_d_json 2>/dev/null; echo
        """.trimIndent() + "\n"
        return ("""
            [ -d $b ] && echo BAT_OK
            for k in ${keys.joinToString(" ")}; do v=; read -r v 2>/dev/null < $b/§k; echo "§k=§v"; done
        """.trimIndent() + "\n" + cisd).trimEnd('\n').replace('§', '$')
    }

    /** Full tick in one root call: telemetry plus optional clocks and battery sections. */
    fun tick(
        p: ChipProfile,
        withPower: Boolean,
        withClocks: Boolean,
        withBattery: Boolean,
        batterySlow: Boolean = true,
        fgPath: String? = null
    ): String = buildString {
        append(READ_FNS).append('\n').append(telemetryBody(p, withPower, fgPath))
        if (withClocks) append("\necho $SEC_CLOCKS\n").append(clockBody(p))
        if (withBattery) append("\necho $SEC_BATTERY\n").append(battery(batterySlow))
        append("\ntrue")
    }

    /** Telemetry slice of [tick] output up to the first section delimiter. */
    fun head(out: String): String = out.substring(0, nextMark(out, 0))

    /** Section [mark] from [tick] output (up to the next delimiter), or null if absent. */
    fun section(out: String, mark: String): String? {
        val at = out.indexOf(mark)
        if (at < 0) return null
        val start = at + mark.length
        return out.substring(start, nextMark(out, start))
    }

    private fun nextMark(out: String, from: Int): Int =
        listOf(SEC_CLOCKS, SEC_BATTERY).map { out.indexOf(it, from) }.filter { it >= 0 }.minOrNull() ?: out.length

    /** Sample the CPU parameters of this chip only. Unknown is distinct from stock. */
    internal fun cpuCurveStatus(p: ChipProfile): String = """
            if [ -d /sys/module/te_curve ]; then
              uv=0
              for k in ${p.clusters.joinToString(" ") { it.key }}; do
                f=/sys/module/te_curve/parameters/§k
                if [ ! -r "§f" ]; then uv=?; continue; fi
                rd "§f" ''
                case "§v" in *-*) uv=1; break ;; esac
              done
              echo "CURVE_CPU=§uv"
            fi
    """.trimIndent().replace('§', '$')

    private fun telemetryBody(p: ChipProfile, withPower: Boolean, fgPath: String? = null): String {
        val df = p.gpuDevfreqDir
        val dsu = HardwareSpec.DSU_DIR
        val tz = HardwareSpec.THERMAL_DIR
        val bat = HardwareSpec.BAT_DIR
        // USER_ID is an mksh builtin (Android's /system/bin/sh); id -u only runs under other shells.
        val body = """
            u=§USER_ID; [ -n "§u" ] || u=§(id -u 2>/dev/null || echo -1); echo "UID=§u"
            m=; for d in /sys/module/te_*; do [ -d "§d" ] && m="§m§{d##*/} "; done; echo "MODS=§m"
            rd /sys/module/te_curve/parameters/g3d ''; echo "CURVE_G3D=§v"
            ${cpuCurveStatus(p).replace("\n", "\n            ")}
            ${SiopSync.markerProbe.replace("\n", "\n            ")}
            echo "SIOP=§marker"
            rd $df/cur_freq; echo "GPU_CUR=§v"
            rd /sys/kernel/gpu/gpu_clock; echo "GPU_SYSFS=§v"
            rd $df/min_freq; echo "GPU_MIN=§v"
            rd $df/max_freq; echo "GPU_MAX=§v"
            rd /sys/module/te_gguard/parameters/status ''; echo "GGUARD_ST=§v"
            for p in ${p.policies.joinToString(" ")}; do
              d=/sys/devices/system/cpu/cpufreq/§p
              rd §d/scaling_cur_freq; a=§v; rd §d/scaling_min_freq; b=§v; rd §d/scaling_max_freq; c=§v
              rd §d/cpuinfo_min_freq; e=§v; rd §d/cpuinfo_max_freq; f=§v; rd §d/scaling_governor; g=§v
              echo "CPU_§p=§a|§b|§c|§e|§f|§g"
            done
            rl $dsu/scaling_cur_freq; echo "DSU_CUR=§{v:--}"
            rd $dsu/scaling_min_freq; echo "DSU_MIN=§v"
            rd $dsu/scaling_max_freq; echo "DSU_MAX=§v"
            M=; for d in /sys/class/devfreq/17000010* /sys/class/devfreq/*devfreq_mif; do [ -d "§d" ] && M=§d && break; done
            rd §M/cur_freq; echo "MIF_CUR=§v"
            rd §M/min_freq; echo "MIF_MIN=§v"
            rd §M/max_freq; echo "MIF_MAX=§v"
            for i in 0 1 2 3 4 5 6 7 8 9 10 11; do
              rd $tz/thermal_zone§i/type ''; t=§v; rd $tz/thermal_zone§i/temp ''
              [ -n "§t" ] && [ -n "§v" ] && echo "TZ_§t=§v"
            done
            rd $bat/capacity; echo "BAT_CAP=§v"
            rd $bat/status; echo "BAT_ST=§v"
            rd $bat/current_now 0; echo "BAT_CUR=§v"
            rd $bat/voltage_now 0; echo "BAT_VOL=§v"
            rd $bat/batt_slate_mode 0; echo "BAT_SLATE=§v"
        """.trimIndent().replace('§', '$')
        return if (withPower) body + "\n" + p.powerCountersScript(fgPath = fgPath) else body
    }

    private fun clockBody(p: ChipProfile): String {
        val df = p.gpuDevfreqDir
        return """
            rl $df/cur_freq; echo "G_CUR=§v"
            rl $df/min_freq; echo "G_MIN=§v"
            rl $df/max_freq; echo "G_MAX=§v"
            rl $df/governor; echo "G_GOV=§v"
            rl $df/available_governors; echo "G_GOVS=§v"
            rl $df/available_frequencies; [ -n "§v" ] || rl /sys/kernel/gpu/gpu_freq_table; echo "G_FREQS=§v"
            for p in ${p.policies.joinToString(" ")}; do
              d=/sys/devices/system/cpu/cpufreq/§p
              rl §d/scaling_cur_freq; echo "C_§{p}_CUR=§v"
              rl §d/scaling_min_freq; echo "C_§{p}_MIN=§v"
              rl §d/scaling_max_freq; echo "C_§{p}_MAX=§v"
              rl §d/cpuinfo_min_freq; echo "C_§{p}_HMIN=§v"
              rl §d/cpuinfo_max_freq; echo "C_§{p}_HMAX=§v"
              rl §d/scaling_governor; echo "C_§{p}_GOV=§v"
              rl §d/scaling_available_governors; echo "C_§{p}_GOVS=§v"
              rl §d/scaling_available_frequencies; echo "C_§{p}_FREQS=§v"
            done
        """.trimIndent().replace('§', '$') + "\n" + COOLING
    }
}
