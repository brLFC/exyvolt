package com.exyvolt.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SiliconCardRendererTest {

    @Test
    fun heightRespectsMinimumPortraitAspectForCompactChips() {
        // Exynos 1480 (3 domains) and Exynos 2400 (6 domains) fit inside standard 1080x1350.
        assertEquals(SiliconCardRenderer.MIN_HEIGHT, SiliconCardRenderer.computeHeight(3, hasUvNotice = false, hasOtherGroups = true))
        assertEquals(SiliconCardRenderer.MIN_HEIGHT, SiliconCardRenderer.computeHeight(6, hasUvNotice = false, hasOtherGroups = true))
    }

    @Test
    fun heightExpandsSmoothlyWhenManyDomainsAndNoticesArePresent() {
        val h7 = SiliconCardRenderer.computeHeight(7, hasUvNotice = false, hasOtherGroups = true)
        val h7Uv = SiliconCardRenderer.computeHeight(7, hasUvNotice = true, hasOtherGroups = true)
        val h9 = SiliconCardRenderer.computeHeight(9, hasUvNotice = true, hasOtherGroups = true)
        assertTrue("7 domains + other groups should expand past minimum height", h7 > SiliconCardRenderer.MIN_HEIGHT)
        assertTrue("UV notice should add vertical clearance", h7Uv > h7)
        assertTrue("More domains should increase card height monotonically", h9 > h7Uv)
    }
}
