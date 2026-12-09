package com.exyvolt.app.core

import androidx.compose.runtime.Immutable
import kotlin.math.abs

/**
 * Lifetime battery history maintained by the Samsung battery driver (CISD, from `cisd_data_json`).
 * Field names match where the driver increments each counter.
 */
@Immutable
data class BatteryHistory(
    /** FULL_CNT: number of times the battery reached 100%. */
    val fullCharges: Int?,
    /** WIRE_CNT: wired charger connections. */
    val wiredConnections: Int?,
    /** WIRELESS_CNT: wireless charger connections. */
    val wirelessConnections: Int?,
    /** BATT_THM_MAX / BATT_THM_MIN: battery temperature extremes. */
    val tempMaxC: Double?,
    val tempMinC: Double?,
    /** CHG_BATT_THM_MAX: highest battery temperature recorded while charging. */
    val chargingTempMaxC: Double?,
    /** HIGH_SWELLING_CNT: times charging was throttled or paused due to heat. */
    val heatLimited: Int?,
    /** UNSAFETY_TEMP: times charging was cut off due to overheating. */
    val overheatStops: Int?,
    /** UNSAFETY_VOLT: charger voltage out of range (charging stopped). */
    val inputVoltageFaults: Int?,
    /** VALERT_CNT: fuel gauge low-voltage alerts. */
    val lowVoltageAlerts: Int?,
    /** FULL_CNT_D / BATT_THM_MAX_D: same counters for today only. */
    val todayFullCharges: Int?,
    val todayTempMaxC: Double?
)

@Immutable
data class BatteryDetails(
    val levelPct: Int?,
    /** Kernel string: Charging, Discharging, Full, Not charging. */
    val status: String?,
    /** Kernel string: Good, Overheat, Cold, Over voltage... */
    val health: String?,
    val technology: String?,
    /** charge_counter: estimated remaining charge. */
    val remainingMah: Int?,
    /** charge_full_design: nominal design capacity. */
    val designMah: Int?,
    /** fg_fullcapnom: full capacity learned by the fuel gauge over time. */
    val learnedFullMah: Int?,
    /** fg_asoc: aging state-of-charge reported by Samsung. */
    val asocPct: Int?,
    /** battery_cycle: each 100% cumulative charge counts as one cycle. */
    val cycles: Int?,
    val voltageNowMv: Int?,
    val voltageAvgMv: Int?,
    /** batt_vfocv: open-circuit voltage estimated by the fuel gauge. */
    val ocvMv: Int?,
    /** Negative = discharging. */
    val currentNowMa: Int?,
    val currentAvgMa: Int?,
    val tempC: Double?,
    val chargerTempC: Double?,
    val usbTempC: Double?,
    /** charging_type: NONE when unplugged. */
    val chargingType: String?,
    /** fg_full_voltage (1st value): charge termination voltage. */
    val fullVoltageMv: Int?,
    val history: BatteryHistory?
) {
    /** Battery power (W); negative = discharging. */
    val powerNowW: Double?
        get() = if (voltageNowMv != null && currentNowMa != null) voltageNowMv * currentNowMa / 1_000_000.0 else null
    val powerAvgW: Double?
        get() {
            val v = voltageAvgMv ?: voltageNowMv ?: return null
            val i = currentAvgMa ?: return null
            return v * i / 1_000_000.0
        }

    /** Learned capacity as a percentage of design capacity. */
    val capacityPct: Double?
        get() = if (learnedFullMah != null && designMah != null && designMah > 0) learnedFullMah * 100.0 / designMah else null
}

object BatteryMath {
    /** Attributes read from /sys/class/power_supply/battery in a single su call. */
    val SYSFS_KEYS = listOf(
        "capacity", "status", "health", "technology", "charge_counter", "charge_full_design",
        "fg_fullcapnom", "fg_asoc", "battery_cycle", "voltage_now", "voltage_avg", "batt_vfocv",
        "current_now", "current_avg", "temp", "chg_temp", "usb_temp", "charging_type", "fg_full_voltage"
    )

    /**
     * Expensive attributes: fg_asoc costs ~115 ms in the fuel gauge driver (vs <1 ms for the others)
     * and only changes over weeks. Telemetry reads it periodically and preserves the last value
     * between reads via [keepSlow].
     */
    val SLOW_KEYS = setOf("fg_asoc")

    /** [fresh] read without [SLOW_KEYS] / CISD, carrying over their previous values from [prev]. */
    fun keepSlow(fresh: BatteryDetails, prev: BatteryDetails?): BatteryDetails =
        fresh.copy(
            asocPct = fresh.asocPct ?: prev?.asocPct,
            history = fresh.history ?: prev?.history
        )

    private val CISD_RE = Regex(""""([A-Z0-9_]+)"\s*:\s*"(-?\d+)"""")

    /** `cisd_data_json` is not a full JSON object: just comma-separated "KEY":"number" pairs. */
    fun parseCisd(raw: String?): Map<String, Int> =
        if (raw.isNullOrBlank()) emptyMap()
        else CISD_RE.findAll(raw).mapNotNull { m -> m.groupValues[2].toIntOrNull()?.let { m.groupValues[1] to it } }.toMap()

    /** Tenths of a degree Celsius; 0 (missing sensor) becomes null. */
    private fun deci(v: Int?): Double? = v?.takeIf { it != 0 }?.let { it / 10.0 }

    private fun micro(v: String?): Int? = v?.trim()?.toLongOrNull()?.let { (it / 1000).toInt() }

    /** Above this magnitude the reading must be in uA: a phone battery cannot pass 20 A. */
    const val UA_PROOF = 20_000L

    /**
     * Battery current_now/current_avg in mA (Samsung sign convention: negative = discharging).
     * Units depend on the driver ([ChipProfile.batteryCurrentMa]); magnitudes above [UA_PROOF] are always uA.
     */
    fun currentMa(raw: Long, rawInMa: Boolean = ChipProfiles.current.batteryCurrentMa): Double =
        if (rawInMa && abs(raw) < UA_PROOF) raw.toDouble() else raw / 1000.0

    private fun milliAmps(v: String?, rawInMa: Boolean): Int? =
        v?.trim()?.toLongOrNull()?.let { currentMa(it, rawInMa).toInt() }

    fun parse(
        kv: Map<String, String>,
        cisdRaw: String?,
        cisdDailyRaw: String?,
        currentInMa: Boolean = ChipProfiles.current.batteryCurrentMa
    ): BatteryDetails {
        fun s(k: String) = kv[k]?.trim()?.takeIf { it.isNotEmpty() }
        fun i(k: String) = s(k)?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()
        val cisd = parseCisd(cisdRaw)
        val daily = parseCisd(cisdDailyRaw)
        val history = if (cisd.isEmpty() && daily.isEmpty()) null else BatteryHistory(
            fullCharges = cisd["FULL_CNT"],
            wiredConnections = cisd["WIRE_CNT"],
            wirelessConnections = cisd["WIRELESS_CNT"],
            tempMaxC = deci(cisd["BATT_THM_MAX"]),
            tempMinC = deci(cisd["BATT_THM_MIN"]),
            chargingTempMaxC = deci(cisd["CHG_BATT_THM_MAX"]),
            heatLimited = cisd["HIGH_SWELLING_CNT"],
            overheatStops = cisd["UNSAFETY_TEMP"],
            inputVoltageFaults = cisd["UNSAFETY_VOLT"],
            lowVoltageAlerts = cisd["VALERT_CNT"],
            todayFullCharges = daily["FULL_CNT_D"],
            todayTempMaxC = deci(daily["BATT_THM_MAX_D"])
        )
        return BatteryDetails(
            levelPct = i("capacity"),
            status = s("status"),
            health = s("health"),
            technology = s("technology"),
            remainingMah = micro(s("charge_counter")),
            designMah = micro(s("charge_full_design")),
            learnedFullMah = i("fg_fullcapnom")?.takeIf { it > 0 },
            asocPct = i("fg_asoc")?.takeIf { it in 1..100 },
            cycles = i("battery_cycle")?.takeIf { it >= 0 },
            voltageNowMv = micro(s("voltage_now")),
            voltageAvgMv = micro(s("voltage_avg")),
            ocvMv = i("batt_vfocv")?.takeIf { it > 0 },
            currentNowMa = milliAmps(s("current_now"), currentInMa),
            currentAvgMa = milliAmps(s("current_avg"), currentInMa),
            tempC = deci(i("temp")),
            chargerTempC = deci(i("chg_temp")),
            usbTempC = deci(i("usb_temp")),
            chargingType = s("charging_type"),
            fullVoltageMv = i("fg_full_voltage")?.takeIf { it > 0 },
            history = history
        )
    }
}
