package com.exyvolt.app.core

/**
 * Read-only support log for Exynos chips and kernels not yet supported (or that rejected modules).
 *
 * Collects everything needed to port kernel modules: SoC, firmware, KMI and kernel vermagic, stock
 * modules, exported symbols required by ExyVolt modules (and their exporters), kprobe targets, DVFS
 * topology (cpufreq, devfreq, GPU, per-cluster boot OPP, device tree DVFS IDs), power-model
 * coefficients, and last reboot details; appends kernel config (ABI options) and full ECT dump.
 *
 * Excludes personal/device identifiers (serial number, IMEI, accounts, MAC, chip unique_id), and
 * [sanitize] redacts anything that may still appear in dmesg lines.
 */
object SupportLog {

    private val PROPS = listOf(
        "ro.product.manufacturer", "ro.product.model", "ro.product.device", "ro.product.board",
        "ro.soc.manufacturer", "ro.soc.model", "ro.hardware", "ro.board.platform",
        "ro.build.version.release", "ro.build.version.sdk", "ro.build.version.security_patch",
        "ro.build.display.id", "ro.build.PDA", "ro.bootloader", "ro.product.first_api_level",
        "ro.vendor.build.version.release"
    )

    /** Functions hooked by modules via kprobe (te_gguard on GPU recovery). */
    val KPROBE_TARGETS = listOf("amdgpu_device_gpu_recover")

    /** Export prefixes useful for porting modules (DVFS firmware, CAL, ECT, GPU). */
    private const val FIRMWARE_EXPORTS =
        "^(get_fvmap|get_esca|esca|acpm|cal_|fvmap|ect_|exynos_pm_qos|exynos_cpufreq|exynos_devfreq|sgpu|gpu_dvfs|pmucal|cmucal|dbg_snapshot_get)"

    /** Read-only collection script (single su call). [needed] = symbols imported by ExyVolt modules. */
    fun collectScript(needed: Collection<String>): String {
        val alts = needed.filter { it.matches(Regex("[A-Za-z0-9_]+")) }.sorted().joinToString("|").ifEmpty { "no_symbol" }
        val head = """
            sec() { echo; echo "## §1"; }
            sec "PROPERTIES"
            for p in ${PROPS.joinToString(" ")}; do v=§(getprop §p); [ -n "§v" ] && echo "§p=§v"; done
            for f in product_id evt_ver; do [ -r /sys/devices/system/chip-id/§f ] && echo "chip_§f=§(cat /sys/devices/system/chip-id/§f 2>/dev/null)"; done
            [ -r /sys/devices/soc0/soc_id ] && echo "soc0_id=§(cat /sys/devices/soc0/soc_id 2>/dev/null)"
            sec "KERNEL"
            uname -a
            cat /proc/version
            echo "pagesize=§(getconf PAGESIZE 2>/dev/null)"
            if [ -r /proc/config.gz ]; then
              echo "abi_config: §(zcat /proc/config.gz 2>/dev/null | grep -E '^CONFIG_(MODVERSIONS|KPROBES|CFI_CLANG|SHADOW_CALL_STACK|LTO_CLANG|KASAN|ARM64_(4|16|64)K_PAGES)=' | tr '\n' ' ')"
            fi
            sec "ROOT"
            for c in "su -v" "su -V" "ksud -V" "magisk -v" "apd -V"; do o=§(§c 2>/dev/null | head -n 1); [ -n "§o" ] && echo "§c: §o"; done
            sec "STOCK MODULES"
            for d in /vendor_dlkm/lib/modules /vendor/lib/modules /system_dlkm/lib/modules /odm/lib/modules; do
              [ -d §d ] && echo "§d: §(ls §d 2>/dev/null | grep -c '\.ko§') .ko"
            done
            f=§(ls /vendor_dlkm/lib/modules/*.ko /vendor/lib/modules/*.ko 2>/dev/null | head -n 1)
            [ -n "§f" ] && echo "vermagic (§{f##*/}): §(modinfo -F vermagic §f 2>/dev/null || strings §f | grep -m1 '^vermagic=')"
            ls /vendor_dlkm/lib/modules /vendor/lib/modules 2>/dev/null | grep -iE 'esca|acpm|cal|cmu|dvfs|asv|ect|gpu|sgpu|mali|profiler|thermal|pmic|s2[a-z]|max77|cpufreq|devfreq' | sort -u | head -n 120 | tr '\n' ' '; echo
            sec "LOADED MODULES"
            cut -d' ' -f1,2 /proc/modules | head -n 400 | tr '\n' ';'; echo
            sec "EXYVOLT MODULE SYMBOLS"
            awk '§3 ~ /^__ksymtab_/ { n = substr(§3, 11); o = (§4 == "") ? "vmlinux" : §4; gsub(/[][]/, "", o); print "K", n, o }' /proc/kallsyms 2>/dev/null | grep -E "^K ($alts) "
            # Functions intercepted via kprobe: not exported, only need to exist with the same name.
            for s in ${KPROBE_TARGETS.joinToString(" ")}; do echo "P §s §(awk -v s=§s '§3 == s { o = (§4 == "") ? "vmlinux" : §4; gsub(/[][]/, "", o); print o; exit }' /proc/kallsyms 2>/dev/null)"; done
            sec "FIRMWARE EXPORTS"
            awk '§3 ~ /^__ksymtab_/ { n = substr(§3, 11); o = (§4 == "") ? "vmlinux" : §4; print n, o }' /proc/kallsyms 2>/dev/null | grep -iE '$FIRMWARE_EXPORTS' | head -n 300
            sec "CPUFREQ"
            echo "cores (CPU part): §(grep 'CPU part' /proc/cpuinfo 2>/dev/null | awk '{print §NF}' | tr '\n' ' ')"
            for p in /sys/devices/system/cpu/cpufreq/policy*; do
              echo "§{p##*/}: cpus=§(cat §p/related_cpus 2>/dev/null) min=§(cat §p/cpuinfo_min_freq 2>/dev/null) max=§(cat §p/cpuinfo_max_freq 2>/dev/null) gov=§(cat §p/scaling_governor 2>/dev/null) drv=§(cat §p/scaling_driver 2>/dev/null)"
              echo "  freqs: §(cat §p/scaling_available_frequencies 2>/dev/null)"
            done
            sec "DEVFREQ"
            for d in /sys/class/devfreq/*; do echo "§{d##*/}: gov=§(cat §d/governor 2>/dev/null) freqs=§(cat §d/available_frequencies 2>/dev/null | cut -c1-240)"; done
            if [ -d ${HardwareSpec.DSU_DIR} ]; then
              echo "dsufreq: min=§(cat ${HardwareSpec.DSU_DIR}/scaling_min_freq 2>/dev/null) max=§(cat ${HardwareSpec.DSU_DIR}/scaling_max_freq 2>/dev/null)"
            fi
            sec "GPU"
            ls /sys/kernel/gpu 2>/dev/null | tr '\n' ' '; echo
            for f in gpu_model gpu_freq_table gpu_governor gpu_busy; do [ -r /sys/kernel/gpu/§f ] && echo "§f: §(head -c 300 /sys/kernel/gpu/§f | tr '\n' ' ')"; done
            # Powered-on time per clock: GPU input to the power model (sample first lines to confirm unit).
            if [ -r /sys/kernel/gpu/gpu_clock_stats ]; then
              echo "gpu_clock_stats: §(grep -c . /sys/kernel/gpu/gpu_clock_stats) lines"
              head -n 5 /sys/kernel/gpu/gpu_clock_stats 2>/dev/null | sed 's/^/  /'
            fi
            for d in /sys/class/devfreq/*sgpu* /sys/class/devfreq/*mali*; do
              [ -d "§d" ] || continue
              echo "devfreq_gpu: §{d##*/} gov=§(cat §d/governor 2>/dev/null) avail=§(cat §d/available_governors 2>/dev/null)"
              if [ -d "§d/interface" ]; then
                echo "  interface: §(ls §d/interface 2>/dev/null | tr '\n' ' ')"
                for f in governor available_governors current_utilization; do
                  [ -r "§d/interface/§f" ] && echo "  interface/§f: §(cat §d/interface/§f 2>/dev/null | tr '\n' ' ')"
                done
                if [ -r "§d/interface/time_in_state" ]; then
                  echo "sgpu time_in_state: §(grep -c '^ *[0-9]' "§d/interface/time_in_state") clocks"
                  head -n 5 "§d/interface/time_in_state" 2>/dev/null | sed 's/^/  /'
                fi
                if [ -r "§d/interface/dvfs_table" ]; then
                  echo "  dvfs_table (sample):"
                  head -n 6 "§d/interface/dvfs_table" 2>/dev/null | sed 's/^/    /'
                fi
              fi
            done
            sec "THERMAL"
            for z in /sys/class/thermal/thermal_zone*; do t=§(cat §z/type 2>/dev/null) && echo "§{z##*/}=§t §(cat §z/policy 2>/dev/null)"; done | head -n 80
            for c in /sys/class/thermal/cooling_device*; do t=§(cat §c/type 2>/dev/null) && echo "§{c##*/}=§t max=§(cat §c/max_state 2>/dev/null)"; done | head -n 40
            echo "sdhms_pid: §(pidof com.sec.android.sdhms 2>/dev/null | wc -w) · ssrm_disable: §([ -e ${HardwareSpec.SIOP_DISABLE_FILE} ] && echo yes || echo no)"
            sec "POWER"
            ls /sys/class/power_supply 2>/dev/null | tr '\n' ' '; echo
            echo "battery_probe: status=§(cat ${HardwareSpec.BAT_DIR}/status 2>/dev/null) current_now=§(cat ${HardwareSpec.BAT_DIR}/current_now 2>/dev/null) voltage_now=§(cat ${HardwareSpec.BAT_DIR}/voltage_now 2>/dev/null) slate=§([ -e ${HardwareSpec.BAT_DIR}/batt_slate_mode ] && echo yes || echo no)"
            for d in /sys/class/backlight/*; do [ -d "§d" ] && echo "backlight (§{d##*/}): cur=§(cat §d/brightness 2>/dev/null) max=§(cat §d/max_brightness 2>/dev/null)"; done
            # Fuel gauge coulomb counter (Silicon DNA & calibration): yes/no only, no raw readings.
            for f in /sys/class/power_supply/*/fg_data; do [ -r "§f" ] && echo "fg_data (§{f#/sys/class/power_supply/}): coulomb counter §(grep -qi '^0x4d:' "§f" && echo yes || echo no)"; done
            for d in /sys/class/power_supply/*fuelgauge*; do [ -d "§d" ] && echo "fg_nodes (§{d##*/}): §(ls §d 2>/dev/null | tr '\n' ' ')"; done
            for p in /sys/firmware/devicetree/base/*/*fuelgauge*/fuelgauge,fg_resistor /sys/firmware/devicetree/base/*fuelgauge*/fuelgauge,fg_resistor; do
              [ -f "§p" ] && { echo "fg_resistor: §(od -An -tu1 "§p" | tr -s ' ')"; break; }
            done
            for d in /sys/bus/iio/devices/*; do [ -r §d/name ] && echo "§{d##*/}: §(cat §d/name)"; done | head -n 60
            echo "regulators: §(ls /sys/class/regulator 2>/dev/null | wc -l)"
            cat /sys/class/regulator/*/name 2>/dev/null | sort -u | head -n 120 | tr '\n' ' '; echo
            sec "DEVICE TREE (PROFILER AND DVFS IDS)"
            B=/sys/firmware/devicetree/base
            for n in §(ls -d §B/exynos-*-profiler §B/exynos-cpu-profiler/domain@* 2>/dev/null); do
              out=""
              for p in cal-id power-coefficient static-power-coefficient; do [ -r §n/§p ] && out="§out §p=0x§(xxd -p §n/§p)"; done
              for p in tz-name sibling-cpus; do [ -r §n/§p ] && out="§out §p=§(tr -d '\000' < §n/§p)"; done
              echo "§{n#§B/}:§out"
            done
            # PMIC rail & firmware SRAM table offsets (needed to write te_rail.c for new SoCs).
            find §B -maxdepth 4 \( -name power-rail-offset -o -name regulator-offset -o -name secure-acpm-size \) 2>/dev/null | sort | while read -r f; do
              echo "rail_dt §{f#§B/}=0x§(xxd -p §f | tr -d '\n')"
            done | head -n 40
            find §B -maxdepth 4 \( -name power-rail-names -o -name dvfs-domain-names \) 2>/dev/null | sort | while read -r f; do
              echo "rail_names §{f#§B/}=§(tr '\000' ' ' < §f | cut -c1-400)"
            done | head -n 20
            # DVFS ID per domain (0x0B04 + index): matches fvmap index and cal_asv_get_grp/cal_dfs_*.
            find §B -maxdepth 4 \( -name cal-id -o -name cal_id -o -name dfs_id -o -name g3d_cmu_cal_id \) 2>/dev/null | grep -v profiler | sort | while read -r f; do
              echo "id §{f#§B/}=0x§(xxd -p §f | tr -d '\n')"
            done | head -n 150
            sec "DEBUGFS"
            D=/sys/kernel/debug; M=0
            [ -d §D/opp ] || { mount -t debugfs debugfs §D 2>/dev/null && M=1; }
            if [ -d §D/opp ]; then
              for d in §(ls §D/opp); do echo "opp §d: §(ls -d §D/opp/§d/opp:* 2>/dev/null | wc -l) levels"; done
              # First CPU of each policy on this device (0/3/6/9 on 2600; 0/4/7/9 on 2400; 0/4/7 on 1580).
              heads=§(for p in /sys/devices/system/cpu/cpufreq/policy*; do c=§(cut -d' ' -f1 §p/related_cpus 2>/dev/null); [ -n "§c" ] && echo "cpu§c"; done)
              for d in §heads §(cd §D/opp && ls -d *sgpu* *dsufreq* *devfreq_mif *devfreq_int 2>/dev/null); do
                for o in §D/opp/§d/opp:*; do [ -e "§o" ] && echo "O §d §{o##*opp:} §(cat §o/supply-0/u_volt_target 2>/dev/null)"; done
              done
              if [ -r §D/ect/all_dump ]; then
                echo "ect: §(grep -c 'TABLE NAME' §D/ect/all_dump) tables"
                grep '\[DOMAIN NAME\]' §D/ect/all_dump | awk '{print §NF}' | sort -u | tr '\n' ' '; echo
                echo "tables: §(grep '\[TABLE NAME\]' §D/ect/all_dump | awk '{print §NF}' | sort -u | tr '\n' ' ')"
                echo "(the full ECT is in the attachment at the end)"
              else
                echo "ect: not found"
              fi
              ls §D | grep -iE 'esca|acpm|fvmap|dvfs|asv|cal' | tr '\n' ' '; echo
            else
              echo "debugfs unavailable"
            fi
            sec "DMESG (MODULES AND FIRMWARE)"
            # Module load refusals always mention the module name. Avoid "ect_" (matches direct_, select_, object_r)
            # and strip audit lines which may contain app names and user paths.
            dmesg 2>/dev/null | grep -iE 'te_(curve|gguard|rail|asv)|esca|acpm|fvmap|\[ect|exynos.ect|asv' | grep -viE 'audit:|avc:|escape|command line|cmdline|serial' | tail -n 80
        """.trimIndent()
        val tail = """
            sec "ATTACHMENT · KERNEL CONFIG (enabled options)"
            # Needed to build modules matching the running kernel ABI (struct module, kprobe, CFI, SCS, KASAN).
            if [ -r /proc/config.gz ]; then zcat /proc/config.gz 2>/dev/null | grep '^CONFIG_' | head -n 6000; else echo "no /proc/config.gz"; fi
            sec "ATTACHMENT · FULL ECT"
            # Firmware table (DVFS, per-ASV-group voltages, parameters): identical across devices on the
            # same bootloader, with no per-chip ID. Gives fvmap levels per domain and Silicon reference data.
            if [ -r §D/ect/all_dump ]; then head -n 20000 §D/ect/all_dump; else echo "ect: not found"; fi
            [ §M = 1 ] && umount §D 2>/dev/null
            true
        """.trimIndent()
        // Last reboot info (reason, boot history, bootloader table, tail of last_kmsg) runs in a subshell
        // so it does not clobber the debugfs D/M variables used by the ECT attachment.
        return (head + "\nsec \"LAST REBOOT\"\n" + SweepCrash.rebootInfoScript() + "\n" + tail).replace('§', '$')
    }

    /** App header and status section (Auto-Adapt and kernel load test) prepended to device collection. */
    fun appSection(
        versionName: String,
        versionCode: Int,
        stamp: String,
        soc: String?,
        kernel: String,
        report: AdaptReport?,
        tests: List<KernelRepository.KernelModuleTest>?,
        adaptedModules: Int = 0,
        totalModules: Int = 0
    ): String = buildString {
        appendLine("# ExyVolt · support log")
        appendLine("app: $versionName ($versionCode) · generated $stamp")
        appendLine("Collects what is needed to support this device: chip, kernel, stock modules, symbols used by")
        appendLine("the ExyVolt modules, what they read during the test and the DVFS layout, with the kernel config")
        appendLine("and firmware ECT attached. Does not include the serial number, IMEI, accounts, MAC addresses")
        appendLine("or the chip unique_id.")
        appendLine()
        appendLine("## APP RESULT")
        appendLine("chip: ${ExynosChips.label(soc)}")
        appendLine("kernel: ${KmiMath.parse(kernel)?.label ?: kernel}")
        if (report == null) {
            // Modules adapted on an earlier launch are reused, so there is no report to print.
            appendLine(
                "Auto-Adapt: not run this session" +
                    if (totalModules > 0) " ($adaptedModules/$totalModules modules already adapted)" else ""
            )
        } else {
            report.unsupportedReason?.let { appendLine("unsupported: $it") }
            report.moduleSet?.let {
                appendLine(
                    "module set: ${it.dir} (chips ${it.socs.joinToString(", ")}) · ${it.modules.joinToString(" ")}" +
                        if (it.validationOnly) " · in validation (read-only)" else ""
                )
            }
            appendLine("Auto-Adapt: ${report.summary()}")
            if (report.crcCompared > 0) {
                appendLine(
                    "Build × device CRCs: ${report.crcCompared - report.crcMismatches.size} equal, " +
                        "${report.crcMismatches.size} different" +
                        report.crcMismatches.takeIf { it.isNotEmpty() }?.joinToString(", ", prefix = " (", postfix = ")").orEmpty()
                )
            }
            report.abi?.let { abi ->
                appendLine("reference: vermagic '${abi.referenceVermagic ?: "?"}' · struct module ${abi.referenceThisModuleSize?.let { "0x" + it.toString(16) } ?: "?"} (${abi.referenceAgreeing}/${abi.officialScanned})")
            }
            report.modules.forEach { m ->
                appendLine("  ${m.name}: ${if (m.ready) "ready (${m.deviceCrcs}/${m.symbols} device CRCs)" else "refused"}${m.problems.joinToString("") { " · $it" }}")
            }
            KmiMath.CrcSource.entries.forEach { src ->
                val group = report.symbols.filter { it.source == src }
                if (group.isNotEmpty()) appendLine("  ${src.label}: ${group.joinToString(" ") { s -> s.exporter?.takeIf { it.isNotEmpty() }?.let { "${s.name}[$it]" } ?: s.name }}")
            }
        }
        if (tests != null) {
            appendLine("kernel test:")
            tests.forEach { t ->
                appendLine("  ${t.status.name.lowercase()} ${t.module}: ${t.detail}${t.summary?.let { " · $it" }.orEmpty()}")
                t.params.forEach { (name, value) ->
                    appendLine("    [$name]")
                    value.lineSequence().forEach { appendLine("    $it") }
                }
                if (t.kmsg.isNotEmpty()) {
                    appendLine("    [kernel log]")
                    t.kmsg.forEach { appendLine("    $it") }
                }
            }
        }
    }

    private const val SYMBOLS_TITLE = "## EXYVOLT MODULE SYMBOLS"

    /**
     * Replaces "K <symbol> <owner>" lines with a pass/fail list of expected symbols, and "P <fn> [owner]"
     * with kprobe targets. Only parses inside the symbols section so attachments (config, ECT) stay intact.
     */
    fun assemble(appSection: String, deviceRaw: String, needed: Collection<String>): String {
        val found = linkedMapOf<String, String>()
        val probes = linkedMapOf<String, String?>()
        val body = StringBuilder()
        var symbolsPlaced = false
        var inSymbols = false
        deviceRaw.lineSequence().forEach { ln ->
            val t = ln.trim()
            if (t.startsWith("## ")) inSymbols = t == SYMBOLS_TITLE
            val p = t.split(Regex("\\s+"))
            if (inSymbols && p.size >= 2 && p[0] == "K") {
                found[p[1]] = p.getOrElse(2) { "vmlinux" }
                return@forEach
            }
            if (inSymbols && p.size >= 2 && p[0] == "P") {
                probes[p[1]] = p.getOrNull(2)
                return@forEach
            }
            body.appendLine(ln)
            if (!symbolsPlaced && t == SYMBOLS_TITLE) {
                body.append("\u0000SYMBOLS\u0000\n")
                symbolsPlaced = true
            }
        }
        val symbols = needed.sorted().map { s ->
            found[s]?.let { "✓ $s [$it]" } ?: "✗ $s (not exported)"
        }.ifEmpty { listOf("(no expected symbols: the modules were not read)") }
        val targets = probes.map { (s, owner) ->
            if (owner != null) "✓ $s [$owner] · kprobe target" else "✗ $s (kprobe target: missing from this kernel)"
        }
        val list = (symbols + targets).joinToString("\n")
        val readiness = portingReadiness(deviceRaw, found, probes)
        val mid = if (readiness.isNotEmpty()) "\n$readiness\n\n" else "\n"
        return sanitize(appSection + mid + body.toString().replace("\u0000SYMBOLS\u0000", list))
    }

    /**
     * Compact porting-readiness digest generated from collected device sections so maintainers can
     * diagnose a brand-new Exynos SoC or GKI kernel in seconds without grepping the full annex.
     */
    fun portingReadiness(
        deviceRaw: String,
        foundSymbols: Map<String, String>,
        probeTargets: Map<String, String?>
    ): String {
        val lines = deviceRaw.lines()
        val hasDeviceSections = lines.any { it.trim() in setOf("## GPU", "## POWER", "## DEBUGFS", "## DEVICE TREE (PROFILER AND DVFS IDS)") }
        if (!hasDeviceSections) return ""

        val socModel = lines.firstOrNull { it.startsWith("ro.soc.model=") }?.substringAfter('=')?.trim()
        val profile = ChipProfiles.forSoc(socModel)
        val hasFvmap = "get_fvmap_base" in foundSymbols
        val hasCal = "cal_dfs_set_rate" in foundSymbols && "cal_asv_get_grp" in foundSymbols
        val hasEscaDump = "get_esca_dump_addr" in foundSymbols
        val escaDesc = when {
            hasEscaDump -> "yes"
            foundSymbols["get_fvmap_base"] == "exynos_acpm" -> "no (ACPM)"
            else -> "no"
        }
        val kprobeOk = probeTargets["amdgpu_device_gpu_recover"] != null
        val hasClockStats = lines.any { it.startsWith("gpu_clock_stats:") }
        val hasTis = lines.any { it.startsWith("sgpu time_in_state:") }
        val hasGpuUtil = lines.any { it.startsWith("gpu_busy:") || it.trim().startsWith("interface/current_utilization:") }
        val hasCoulomb = lines.any { it.startsWith("fg_data (") && it.contains("coulomb counter yes") }
        val curRaw = lines.firstOrNull { it.startsWith("battery_probe:") }
            ?.let { Regex("""current_now=(-?\d+)""").find(it)?.groupValues?.get(1)?.toLongOrNull() }
        val curUnit = curRaw?.let { if (kotlin.math.abs(it) >= BatteryMath.UA_PROOF) "uA" else "mA (or idle)" }
        val hasProfilerDt = lines.any { it.contains("power-coefficient=") }
        val hasRailDt = lines.any { it.startsWith("rail_dt ") }
        val hasOpp = lines.any { it.startsWith("O ") }
        val hasEct = lines.any { it.startsWith("ect:") && !it.contains("not found") }

        return buildString {
            appendLine("## PORTING SUMMARY")
            appendLine("app profile: ${profile?.label ?: "new chip (${ExynosChips.label(socModel)})"}")
            appendLine(
                "module core: fvmap=${yn(hasFvmap)} · cal=${yn(hasCal)} · esca_dump=$escaDesc · kprobe_gpu=${yn(kprobeOk)}"
            )
            val gpuTimeDesc = when {
                hasClockStats -> "gpu_clock_stats (no IFPO)"
                hasTis && hasGpuUtil -> "sgpu time_in_state + gpu_busy/utilization"
                hasTis -> "sgpu time_in_state (no utilization signal)"
                else -> "not detected"
            }
            appendLine("gpu power: $gpuTimeDesc")
            val fgDesc = if (hasCoulomb) "coulomb counter (fg_data)" else "driver current (no fg_data)"
            appendLine("battery/power: $fgDesc${curUnit?.let { " · current_now unit ≈ $it" }.orEmpty()} · profiler DT=${yn(hasProfilerDt)}")
            appendLine("references: debugfs opp=${yn(hasOpp)} · ect=${yn(hasEct)} · DT rail offsets=${yn(hasRailDt)}")
        }.trimEnd()
    }

    private fun yn(v: Boolean): String = if (v) "yes" else "no"

    private val REDACTIONS = listOf(
        Regex("(?i)\\b(androidboot\\.[a-z_.]*serial[a-z_]*|serial(no|_number)?|imei\\d?|meid|unique_id|uniqueid)\\s*[=:]\\s*\\S+") to "$1=<removed>",
        Regex("\\b([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}\\b") to "<mac>",
        Regex("\\b\\d{15,17}\\b") to "<number>"
    )

    /** Safety net: strips serial numbers, IMEI, MAC addresses, and unique IDs from any line. */
    fun sanitize(text: String): String = REDACTIONS.fold(text) { acc, (re, rep) -> re.replace(acc, rep) }
}
