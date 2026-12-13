package com.exyvolt.app.core

import kotlin.math.pow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InstrumentFinishTest {
    @Test
    fun explicitAppearanceOverridesSystemForScreensAndReports() {
        for (night in listOf(true, false)) {
            assertEquals(InstrumentFinish.DARK, Appearance.DARK.finish(night))
            assertEquals(InstrumentFinish.LIGHT, Appearance.LIGHT.finish(night))
            assertEquals(if (night) InstrumentFinish.DARK else InstrumentFinish.LIGHT, Appearance.SYSTEM.finish(night))
        }
    }

    @Test
    fun textInksRemainLegibleOnBothPanelAndBackground() {
        fun luminance(rgb: Int): Double {
            fun linear(shift: Int): Double {
                val v = ((rgb shr shift) and 255) / 255.0
                return if (v <= .04045) v / 12.92 else ((v + .055) / 1.055).pow(2.4)
            }
            return .2126 * linear(16) + .7152 * linear(8) + .0722 * linear(0)
        }
        for (p in InstrumentFinish.entries) {
            for (bg in listOf(p.base, p.paper)) {
                for (fg in listOf(p.ink, p.muted, p.red, p.amber, p.signal)) {
                    val x = luminance(bg)
                    val y = luminance(fg)
                    val contrast = (maxOf(x, y) + .05) / (minOf(x, y) + .05)
                    assertTrue("$p ${fg.toUInt().toString(16)} contrast = $contrast", contrast >= 4.5)
                }
            }
        }
    }
}
