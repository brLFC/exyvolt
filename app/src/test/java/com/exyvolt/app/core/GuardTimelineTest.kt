package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class GuardTimelineTest {

    private fun s(seconds: Double) = (seconds * 1e9).toLong()

    @Test
    fun aLateFireBlamesTheShallowestStepStillInTheWindow() {
        // ~2.5 s steps, as in S24+ Auto-Sweep; stock returns at 7.5 s.
        val t = GuardTimeline()
        t.applied(1, s(0.0))
        t.applied(2, s(2.5))
        t.applied(3, s(5.0))
        t.restored(s(7.5))
        // Trigger between 10 and 10.25 s: GPU hung after 4 s while -2 or -3 was active.
        assertEquals(2, t.culprit(s(10.0), s(10.25)))
    }

    @Test
    fun theS24FireIsBlamedOnThe545MhzStepsNotOnThe500MhzBaseline() {
        // 545 MHz -12 active until stock restored; trigger arrived during 500 MHz baseline, ~2 s later.
        val t = GuardTimeline()
        t.applied(11, s(0.0))
        t.applied(12, s(2.6))
        t.restored(s(5.0))
        assertEquals(11, t.culprit(s(6.5), s(7.4)))
    }

    @Test
    fun aFireWithOnlyTheFactoryCurveInTheWindowHasNoCulprit() {
        val t = GuardTimeline()
        t.applied(1, s(0.0))
        t.restored(s(1.0))
        assertNull(t.culprit(s(8.0), s(8.25)))
    }

    @Test
    fun onlyStepsOnAirInTheLookbackAreBlamed() {
        val t = GuardTimeline()
        t.applied(1, s(0.0))
        t.applied(2, s(10.0))
        // With a 5 s timeout, a trigger right after switching comes from a hang at -1, around 6 s.
        assertEquals(1, t.culprit(s(11.0), s(11.5)))
        // Once 6 s have elapsed, -1 can no longer have hung the GPU: -2 is to blame.
        assertEquals(2, t.culprit(s(17.0), s(17.5)))
    }

    @Test
    fun clearForgetsThePreviousClock() {
        val t = GuardTimeline()
        t.applied(4, s(0.0))
        t.restored(s(1.0))
        t.clear()
        assertNull(t.culprit(s(1.5), s(2.0)))
    }

    @Test
    fun settleCoversTheSgpuJobTimeoutsOfAllChips() {
        // sgpu gfx_timeout: 5 s on 2400 (amdgpu_device.c), 2.5 s on 1580 (sgpu_gfx_timeout).
        assertEquals(true, GuardTimeline.SETTLE_MS > 5_000L)
        assertEquals(true, GuardTimeline.LOOKBACK_NS >= GuardTimeline.SETTLE_MS * 1_000_000L)
    }
}
