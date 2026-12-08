package com.exyvolt.app.core

import android.content.Context

/**
 * Shared fuel-gauge probing, battery discharge gating, and sampler script setup used by both
 * [PowerCalibrationEngine] and [SiliconDnaEngine].
 */
internal object FuelGaugeProbe {
    data class Info(val path: String, val fgResistor: Int?)

    fun loadSamplerScript(context: Context, fgPath: String?, tempPath: String?): String =
        context.assets.open("scripts/dna_sample.sh").bufferedReader().use { it.readText() }
            .replace("@FG@", fgPath.orEmpty())
            .replace("@BAT@", HardwareSpec.BAT_DIR)
            .replace("@GPUFREQ@", "${HardwareSpec.GPU_DEVFREQ_DIR}/cur_freq")
            .replace("@TEMP@", tempPath.orEmpty())

    /** Fuel gauge with readable QH:QL counter (MAX77775 etc.) and device tree fg_resistor. */
    suspend fun probe(shell: RootShell): Info? {
        val out = shell.exec(
            """
            for f in /sys/class/power_supply/*/fg_data; do
              [ -r "${'$'}f" ] && grep -qi '^0x4d:' "${'$'}f" && { echo "FG=${'$'}f"; break; }
            done
            for p in /sys/firmware/devicetree/base/*/*fuelgauge*/fuelgauge,fg_resistor /sys/firmware/devicetree/base/*fuelgauge*/fuelgauge,fg_resistor; do
              [ -f "${'$'}p" ] && { echo "R=$(od -An -tu1 "${'$'}p")"; break; }
            done
            """.trimIndent()
        ).stdout
        val path = out.lineSequence().firstOrNull { it.startsWith("FG=") }?.removePrefix("FG=")?.trim() ?: return null
        val bytes = out.lineSequence().firstOrNull { it.startsWith("R=") }?.removePrefix("R=")
            ?.trim()?.split(Regex("\\s+"))?.mapNotNull { it.toIntOrNull() }.orEmpty()
        // Device tree u32 property: 4 big-endian bytes.
        val resistor = if (bytes.size == 4) bytes.fold(0) { acc, b -> (acc shl 8) or b }.takeIf { it in 1..50 } else null
        return Info(path, resistor)
    }

    /**
     * While charging, battery current does not measure device draw: returns a user-facing reason
     * or null when cleanly discharging on battery.
     */
    suspend fun batteryProblem(shell: RootShell, featureLabel: String): String? {
        val out = shell.exec(
            "echo \"ST=\$(cat ${HardwareSpec.BAT_DIR}/status 2>/dev/null)\"; " +
                "for s in ac usb wireless pogo; do echo \"ON=\$(cat /sys/class/power_supply/${'$'}s/online 2>/dev/null)\"; done"
        ).stdout
        return parseBatteryProblem(out, featureLabel)
    }

    /** Localized variant of [batteryProblem] returning a [CoreText] reason or null when discharging cleanly. */
    suspend fun batteryProblemUi(shell: RootShell, forDna: Boolean): CoreText? {
        val out = shell.exec(
            "echo \"ST=\$(cat ${HardwareSpec.BAT_DIR}/status 2>/dev/null)\"; " +
                "for s in ac usb wireless pogo; do echo \"ON=\$(cat /sys/class/power_supply/${'$'}s/online 2>/dev/null)\"; done"
        ).stdout
        return parseBatteryProblemUi(out, forDna)
    }

    /** Pure parser for [batteryProblem] tagged shell output (avoids positional shift if status is empty). */
    fun parseBatteryProblem(raw: String, featureLabel: String): String? {
        val (status, plugged) = parseStatusAndPlugged(raw)
        return when {
            plugged || status.equals("Charging", true) || status.equals("Full", true) ->
                "Desconecte o carregador: $featureLabel mede o consumo pela bateria."
            !status.equals("Discharging", true) && status.isNotEmpty() ->
                "A bateria não está descarregando ($status). Desconecte o carregador e desligue a Pausa de carga."
            else -> null
        }
    }

    /** Pure parser returning a localizable [CoreText] battery-gating reason, or null when discharging cleanly. */
    fun parseBatteryProblemUi(raw: String, forDna: Boolean): CoreText? {
        val (status, plugged) = parseStatusAndPlugged(raw)
        return when {
            plugged || status.equals("Charging", true) || status.equals("Full", true) ->
                CoreText.Res(if (forDna) CoreTextKey.FG_UNPLUG_CHARGER_DNA else CoreTextKey.FG_UNPLUG_CHARGER_CAL)
            !status.equals("Discharging", true) && status.isNotEmpty() ->
                CoreText.Res(CoreTextKey.FG_NOT_DISCHARGING, status)
            else -> null
        }
    }

    private fun parseStatusAndPlugged(raw: String): Pair<String, Boolean> {
        var status = ""
        var plugged = false
        raw.lineSequence().forEach { ln ->
            val t = ln.trim()
            when {
                t.startsWith("ST=") -> status = t.removePrefix("ST=").trim()
                t.startsWith("ON=") -> if (t.removePrefix("ON=").trim() == "1") plugged = true
            }
        }
        return status to plugged
    }
}
