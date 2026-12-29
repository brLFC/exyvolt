package com.exyvolt.app.core

/**
 * Root-side expiry for an unconfirmed voltage curve.
 *
 * The 15-second dialog lives in the app process: if Android kills or freezes it, nothing would undo
 * the trial. Before a trial curve is applied, a detached root process starts counting. Unless the
 * app disarms it (curve kept or rolled back), it unloads te_curve and leaves stock voltages.
 *
 * State is one file named after the trial token. Disarming removes it and expiring renames it, so
 * exactly one side wins and an older watchdog can never act on a newer trial.
 */
object TrialWatchdog {
    /** Covers applying the curve, the 15 s dialog and a slow confirmation. */
    const val SECONDS = 45

    private val TOKEN_RE = Regex("^[0-9a-z]{1,32}$")

    /** Arms [token] and prints ARMED once the detached process is confirmed running. */
    fun armScript(
        file: String,
        token: String,
        restore: String,
        seconds: Int = SECONDS,
        uptime: String = "/proc/uptime",
        cgroup: String = "/sys/fs/cgroup/cgroup.procs"
    ): String {
        require(TOKEN_RE.matches(token)) { "Invalid trial token" }
        val own = RootShell.shellQuote("$file.$token")
        val fired = RootShell.shellQuote("$file.fired")
        // Uptime includes suspend, unlike sleep. The root cgroup keeps the process out of the app's kill group.
        val watch = """
            { echo §§ > $cgroup; } 2>/dev/null
            read -r u _ < $uptime || exit 1
            end=§((§{u%%.*} + $seconds))
            echo running > $own
            while [ -e $own ]; do
              read -r u _ < $uptime
              if [ "§{u%%.*}" -ge "§end" ]; then
                mv $own $fired 2>/dev/null || exit 0
                $restore
                exit 0
              fi
              sleep 1
            done
        """.trimIndent().replace('§', '$')
        return """
            (
              rm -f ${RootShell.shellQuote(file)}.*
              echo armed > $own || exit 1
              setsid sh -c ${RootShell.shellQuote(watch)} </dev/null >/dev/null 2>&1 &
              i=0
              while [ §i -lt 20 ]; do
                s=; read -r s 2>/dev/null < $own
                [ "§s" = running ] && { echo ARMED; exit 0; }
                sleep 0.1; i=§((i+1))
              done
              rm -f $own; exit 1
            )
        """.trimIndent().replace('§', '$')
    }

    /** Prints DISARMED only if the trial had not expired yet. */
    fun disarmScript(file: String, token: String): String {
        require(TOKEN_RE.matches(token)) { "Invalid trial token" }
        return "rm ${RootShell.shellQuote("$file.$token")} 2>/dev/null && echo DISARMED"
    }

    /**
     * Stock voltages for GPU and CPU: unload te_curve, move every domain so the regulators follow, and
     * only then unload the guard. [cpuMaxKhz] holds the user max to put back per cpufreq policy.
     */
    fun restoreStockScript(gpuDir: String, gpuMinKhz: Int, gpuRequest: String, cpuMaxKhz: Map<String, Int>): String =
        buildString {
            appendLine("n=0; while [ -d /sys/module/te_curve ] && [ \$n -lt 20 ]; do rmmod te_curve 2>/dev/null || sleep 0.2; n=\$((n+1)); done")
            appendLine("[ -d /sys/module/te_curve ] && exit 1")
            appendLine("echo 0 > $gpuDir/min_freq; echo 0 > $gpuDir/max_freq; echo $gpuMinKhz > $gpuDir/max_freq; echo $gpuMinKhz > $gpuDir/min_freq")
            appendLine("sleep 1; echo 0 > $gpuDir/min_freq; echo 0 > $gpuDir/max_freq")
            if (gpuRequest.isNotEmpty()) appendLine(gpuRequest)
            cpuMaxKhz.forEach { (policy, max) ->
                val p = "/sys/devices/system/cpu/cpufreq/$policy"
                appendLine("read -r m < $p/cpuinfo_min_freq && { echo \$m > $p/scaling_max_freq; sleep 0.1; echo $max > $p/scaling_max_freq; }")
            }
            append("[ -d /sys/module/te_gguard ] && rmmod te_gguard")
        }
}
