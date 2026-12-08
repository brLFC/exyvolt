package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BatteryMathTest {

    private val kv = mapOf(
        "capacity" to "59",
        "status" to "Discharging",
        "health" to "Good",
        "technology" to "Li-ion",
        "charge_counter" to "2836350",
        "charge_full_design" to "4900000",
        "fg_fullcapnom" to "4730",
        "fg_asoc" to "99",
        "battery_cycle" to "144",
        "voltage_now" to "3941000",
        "voltage_avg" to "3937000",
        "batt_vfocv" to "3964",
        "current_now" to "-779687",
        "current_avg" to "-682031",
        "temp" to "305",
        "chg_temp" to "340",
        "usb_temp" to "309",
        "charging_type" to "NONE",
        "fg_full_voltage" to "4450 4380"
    )

    private val cisd = """"RESET_ALG":"0","FULL_CNT":"58","CAP_MAX":"15000","VALERT_CNT":"4","BATT_CYCLE":"144",""" +
        """"WIRE_CNT":"1238","WIRELESS_CNT":"0","HIGH_SWELLING_CNT":"674","BATT_THM_MAX":"568","BATT_THM_MIN":"132",""" +
        """"CHG_BATT_THM_MAX":"507","UNSAFETY_VOLT":"5","UNSAFETY_TEMP":"24","ASOC":"99","CAP_NOM":"4730""""
    private val daily = """"FULL_CNT_D":"2","BATT_THM_MAX_D":"440","WIRE_CNT_D":"4""""

    @Test
    fun currentFollowsTheDriverUnit() {
        // S24+ (android14-6.1 sec_battery): current_now in mA.
        val s24 = BatteryMath.parse(kv + mapOf("current_now" to "-780", "current_avg" to "-682"), null, null, currentInMa = true)
        assertEquals(-780, s24.currentNowMa)
        assertEquals(-682, s24.currentAvgMa)
        assertEquals(-3.07, s24.powerNowW!!, 0.01)
        // A value above 20 A "in mA" can only be uA, even under an mA profile.
        assertEquals(-779.687, BatteryMath.currentMa(-779_687, rawInMa = true), 1e-9)
        assertEquals(-779.687, BatteryMath.currentMa(-779_687, rawInMa = false), 1e-9)
        assertEquals(-780.0, BatteryMath.currentMa(-780, rawInMa = true), 1e-9)
        assertEquals(-0.78, BatteryMath.currentMa(-780, rawInMa = false), 1e-9)
    }

    @Test
    fun dnaPowerUsesTheDriverUnit() {
        fun sample(c: Int) = DnaMath.Sample(tUs = 0, counter = null, vcellUv = 3_900_000, currentRaw = c, gpuKhz = 1095000)
        // In S24+ Auto-Sweep logs, reading mA as uA made Silicon DNA report 0.00 W.
        val ma = List(10) { sample(-750) }
        assertEquals(750.0, DnaMath.meanDriverCurrentMa(ma, rawInMa = true)!!, 1e-9)
        assertEquals(2925.0, DnaMath.segmentPower(ma, null, null, rawInMa = true)!!.powerMw, 1e-6)
        assertEquals(0.75, DnaMath.meanDriverCurrentMa(ma, rawInMa = false)!!, 1e-9)
        // A single uA reading in the middle proves the whole segment is in uA.
        val ua = listOf(sample(-12_000), sample(-750_000), sample(-748_000))
        assertEquals(503.333, DnaMath.meanDriverCurrentMa(ua, rawInMa = true)!!, 1e-3)
    }

    @Test
    fun parsesLiveValuesWithUnits() {
        val b = BatteryMath.parse(kv, cisd, daily)
        assertEquals(59, b.levelPct)
        assertEquals(2836, b.remainingMah)
        assertEquals(4900, b.designMah)
        assertEquals(4730, b.learnedFullMah)
        assertEquals(96.53, b.capacityPct!!, 0.01)
        assertEquals(99, b.asocPct)
        assertEquals(144, b.cycles)
        assertEquals(3941, b.voltageNowMv)
        assertEquals(3964, b.ocvMv)
        assertEquals(-779, b.currentNowMa)
        assertEquals(30.5, b.tempC!!, 1e-9)
        assertEquals(34.0, b.chargerTempC!!, 1e-9)
        assertEquals(4450, b.fullVoltageMv)
        // Discharging: negative power, V * I.
        assertEquals(-3.070, b.powerNowW!!, 0.001)
    }

    @Test
    fun parsesCisdHistory() {
        val h = BatteryMath.parse(kv, cisd, daily).history!!
        assertEquals(58, h.fullCharges)
        assertEquals(1238, h.wiredConnections)
        assertEquals(0, h.wirelessConnections)
        assertEquals(56.8, h.tempMaxC!!, 1e-9)
        assertEquals(13.2, h.tempMinC!!, 1e-9)
        assertEquals(50.7, h.chargingTempMaxC!!, 1e-9)
        assertEquals(674, h.heatLimited)
        assertEquals(24, h.overheatStops)
        assertEquals(5, h.inputVoltageFaults)
        assertEquals(4, h.lowVoltageAlerts)
        assertEquals(2, h.todayFullCharges)
        assertEquals(44.0, h.todayTempMaxC!!, 1e-9)
    }

    @Test
    fun missingAttributesBecomeNull() {
        val b = BatteryMath.parse(mapOf("capacity" to "80", "fg_asoc" to "0", "temp" to ""), null, null)
        assertEquals(80, b.levelPct)
        assertNull(b.asocPct)
        assertNull(b.tempC)
        assertNull(b.powerNowW)
        assertNull(b.history)
    }

    @Test
    fun fastReadKeepsTheSlowValues() {
        val full = BatteryMath.parse(kv, cisd, daily)
        // Fast tick skips slow attributes (e.g. fg_asoc): value comes from the previous full read.
        val fast = BatteryMath.parse(kv - BatteryMath.SLOW_KEYS + ("capacity" to "79"), cisd, daily)
        assertNull(fast.asocPct)
        val merged = BatteryMath.keepSlow(fast, full)
        assertEquals(99, merged.asocPct)
        assertEquals(79, merged.levelPct)
        assertEquals(fast.copy(asocPct = 99), merged)
        assertNull(BatteryMath.keepSlow(fast, null).asocPct)
        // Fresh read that already has asocPct must not be overwritten when prev is null.
        assertEquals(99, BatteryMath.keepSlow(full, null).asocPct)
        // Daily-only CISD data still builds a history object.
        val dailyOnly = BatteryMath.parse(kv, null, daily)
        assertEquals(2, dailyOnly.history?.todayFullCharges)
        // Every slow attribute must be included in the full read list.
        assertEquals(BatteryMath.SLOW_KEYS, BatteryMath.SLOW_KEYS.filter { it in BatteryMath.SYSFS_KEYS }.toSet())
    }

    @Test
    fun fuelGaugeProbeParsesTaggedBatteryProblemSafely() {
        // Missing/empty battery/status must not swallow ac/online=1 into status.
        val pluggedMissingStatus = "ST=\nON=1\nON=0\nON=0\nON=0\n"
        assertTrue(FuelGaugeProbe.parseBatteryProblem(pluggedMissingStatus, "o teste")!!.contains("Desconecte"))
        val cleanDischarge = "ST=Discharging\nON=0\nON=0\nON=0\nON=0\n"
        assertNull(FuelGaugeProbe.parseBatteryProblem(cleanDischarge, "o teste"))
        val paused = "ST=Not charging\nON=0\nON=0\nON=0\nON=0\n"
        assertTrue(FuelGaugeProbe.parseBatteryProblem(paused, "o teste")!!.contains("Not charging"))
    }
}
