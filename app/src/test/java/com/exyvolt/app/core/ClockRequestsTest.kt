package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ClockRequestsTest {
    private val policies = listOf("policy0", "policy3", "policy6", "policy9")
    private val primeFreqs = listOf(768000, 1500000, 2400000, 3264000, 3801000)
    private val gpuFreqs = listOf(226000, 500000, 692000, 980000)

    private fun dom(key: String, min: Int, max: Int, freqs: List<Int>) = ClockDomainCaps(
        key = key, label = key, curKhz = 0, minKhz = min, maxKhz = max,
        hwMinKhz = freqs.first(), hwMaxKhz = freqs.last(), governor = "-",
        availableGovernors = emptyList(), availableFreqsKhz = freqs
    )

    @Test
    fun profilesPreserveRequestsDuringBoostAndCoolingAndSkipUnknownLimits() {
        val domains = listOf(dom("policy9", 1500000, 2400000, primeFreqs), dom("G3D", 500000, 692000, gpuFreqs))
        val requests = mapOf("policy9" to ClockRequests.Request(768000, 3801000))
        assertEquals(requests, ClockRequests.forProfile(domains, requests))
        assertTrue(ClockRequests.forProfile(domains, emptyMap()).isEmpty())
        assertTrue(ClockRequests.forProfile(domains, mapOf("G3D" to ClockRequests.Request(500000, 999999))).isEmpty())
    }

    @Test
    fun encodeAndParseRoundTrip() {
        val map = mapOf("G3D" to ClockRequests.Request(226000, 692000), "policy9" to ClockRequests.Request(768000, 3801000))
        assertEquals(map, ClockRequests.parse(ClockRequests.encode("abc123", map), "abc123"))
    }

    @Test
    fun parseDropsOtherBootAndBrokenLines() {
        val text = ClockRequests.encode("abc123", mapOf("policy0" to ClockRequests.Request(400000, 2764000)))
        assertTrue(ClockRequests.parse(text, "zzz999").isEmpty())
        assertTrue(ClockRequests.parse(text, null).isEmpty())
        assertTrue(ClockRequests.parse(null, "abc123").isEmpty())
        val broken = "boot=abc123\npolicy0 400000\npolicy3 9 1\npolicy6 x 2\npolicy9 768000 3801000\n"
        assertEquals(mapOf("policy9" to ClockRequests.Request(768000, 3801000)), ClockRequests.parse(broken, "abc123"))
    }

    @Test
    fun annotateMarksThermalCapOnPrime() {
        // Request at Prime max while hot: kernel reports 2400 MHz and thermal-cpufreq-3 is active.
        val out = ClockRequests.annotate(
            listOf(dom("policy9", 768000, 2400000, primeFreqs)),
            mapOf("policy9" to ClockRequests.Request(768000, 3801000)),
            mapOf("thermal-cpufreq-3" to 5),
            policies
        ).single()
        assertEquals(3801000, out.requestedMaxKhz)
        assertEquals(ClockRequests.CapSource.THERMAL, out.capSource)
    }

    @Test
    fun annotateBlamesSystemWithoutCooling() {
        val out = ClockRequests.annotate(
            listOf(dom("G3D", 226000, 692000, gpuFreqs)),
            mapOf("G3D" to ClockRequests.Request(226000, 980000)),
            mapOf("thermal-gpufreq-0" to 0, "thermal-cpufreq-3" to 4),
            policies
        ).single()
        assertEquals(980000, out.requestedMaxKhz)
        assertEquals(ClockRequests.CapSource.SYSTEM, out.capSource)
    }

    @Test
    fun annotateLeavesDomainAloneWhenRequestHolds() {
        val d = dom("policy9", 768000, 3801000, primeFreqs)
        val out = ClockRequests.annotate(listOf(d), mapOf("policy9" to ClockRequests.Request(768000, 3801000)), emptyMap(), policies)
        assertEquals(d, out.single())
        // Request outside the frequency table does not trigger a warning.
        val odd = ClockRequests.annotate(listOf(dom("policy9", 768000, 2400000, primeFreqs)), mapOf("policy9" to ClockRequests.Request(768000, 3000000)), emptyMap(), policies)
        assertNull(odd.single().requestedMaxKhz)
    }

    @Test
    fun staleWhenKernelShowsMoreThanRequested() {
        val doms = listOf(dom("policy9", 768000, 3801000, primeFreqs), dom("G3D", 226000, 692000, gpuFreqs))
        val req = mapOf("policy9" to ClockRequests.Request(768000, 2400000), "G3D" to ClockRequests.Request(226000, 980000))
        assertEquals(setOf("policy9"), ClockRequests.stale(doms, req))
    }

    @Test
    fun annotateKeepsRequestedMinUnderSystemBoost() {
        // GPU under load: a system boost raises the effective floor to the current clock.
        val out = ClockRequests.annotate(
            listOf(dom("G3D", 692000, 980000, gpuFreqs)),
            mapOf("G3D" to ClockRequests.Request(226000, 980000)),
            emptyMap(),
            policies
        ).single()
        assertEquals(226000, out.requestedMinKhz)
        assertNull(out.requestedMaxKhz)
        assertTrue(ClockRequests.stale(listOf(dom("G3D", 692000, 980000, gpuFreqs)), mapOf("G3D" to ClockRequests.Request(226000, 980000))).isEmpty())
    }

    @Test
    fun staleWhenKernelShowsLessThanRequestedMin() {
        val req = mapOf("G3D" to ClockRequests.Request(500000, 980000))
        assertEquals(setOf("G3D"), ClockRequests.stale(listOf(dom("G3D", 226000, 980000, gpuFreqs)), req))
        // Thermal ceiling below requested min: floor is clamped to ceiling, request remains valid.
        assertTrue(ClockRequests.stale(listOf(dom("G3D", 226000, 226000, gpuFreqs)), req).isEmpty())
    }

    @Test
    fun baselineOnlyForUntouchedFullRange() {
        val doms = listOf(
            dom("policy0", 400000, 2764000, listOf(400000, 1500000, 2764000)),
            dom("policy9", 1500000, 3801000, primeFreqs),
            dom("G3D", 226000, 980000, gpuFreqs)
        )
        val base = ClockRequests.baseline(doms, mapOf("G3D" to ClockRequests.Request(226000, 692000)))
        assertEquals(mapOf("policy0" to ClockRequests.Request(400000, 2764000)), base)
    }

    @Test
    fun coolingTypeFollowsClusterOrder() {
        assertEquals("thermal-gpufreq-0", ClockRequests.coolingType("G3D", policies))
        assertEquals("thermal-cpufreq-0", ClockRequests.coolingType("policy0", policies))
        assertEquals("thermal-cpufreq-3", ClockRequests.coolingType("policy9", policies))
        assertNull(ClockRequests.coolingType("policy7", policies))
    }

    @Test
    fun cpuRestoreNeverKeepsThermalCeiling() {
        val req = ClockRequests.Request(768000, 3264000)
        assertEquals(3264000, ClockRequests.cpuMaxToRestore(req, 2400000, 3801000, cooled = true))
        assertEquals(3801000, ClockRequests.cpuMaxToRestore(null, 2400000, 3801000, cooled = true))
        assertEquals(2400000, ClockRequests.cpuMaxToRestore(null, 2400000, 3801000, cooled = false))
    }

    @Test
    fun gpuRestoreOnlyForNarrowedRequest() {
        assertEquals(
            ClockRequests.Request(226000, 692000),
            ClockRequests.gpuRangeToRestore(ClockRequests.Request(226000, 692000), 226000, 980000)
        )
        assertEquals(
            ClockRequests.Request(500000, 980000),
            ClockRequests.gpuRangeToRestore(ClockRequests.Request(500000, 980000), 226000, 980000)
        )
        assertNull(ClockRequests.gpuRangeToRestore(ClockRequests.Request(226000, 980000), 226000, 980000))
        assertNull(ClockRequests.gpuRangeToRestore(null, 226000, 980000))
    }
}
