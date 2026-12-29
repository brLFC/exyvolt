package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ShareFileNamesTest {

    @Test
    fun sanitizeStripsTraversalAndGuaranteesExtension() {
        assertEquals("report.txt", ShareFileNames.sanitize("../../etc/report.txt", "txt"))
        assertEquals("foo-bar.txt", ShareFileNames.sanitize("foo bar/..\\foo bar", "txt"))
        assertEquals("ExyVolt_Card.png", ShareFileNames.sanitize("   ...  ", "png", fallbackBase = "ExyVolt_Card"))
        assertEquals("sample.png", ShareFileNames.sanitize("sample.PNG", ".PNG"))
    }

    @Test
    fun sanitizeCapsExcessiveBaseLength() {
        val long = "a".repeat(200)
        val out = ShareFileNames.sanitize(long, "txt")
        assertTrue(out.endsWith(".txt"))
        assertEquals(96 + 4, out.length)
        assertFalse(out.contains("/"))
    }

    @Test
    fun socTokenNormalizesOrFallsBack() {
        assertEquals("s5e9965", ShareFileNames.socToken("S5E-9965"))
        assertEquals("exynos", ShareFileNames.socToken(null))
        assertEquals("exynos", ShareFileNames.socToken("///"))
    }

    @Test
    fun standardLogAndPngFileNames() {
        assertEquals("support-s5e9965-20261209-0615.txt", ShareFileNames.supportLogFileName("s5e9965", "20261209-0615"))
        assertEquals("exyvolt-autosweep-s5e8845-20261209-0615.txt", ShareFileNames.logFileName("autosweep", "s5e8845", "20261209-0615"))
        assertEquals("exyvolt-boot-exynos-20261209-0615.txt", ShareFileNames.logFileName("boot", null, "20261209-0615"))
        assertEquals("ExyVolt_SiliconDNA_s5e9965_20261209-0615.png", ShareFileNames.pngFileName("SiliconDNA", "s5e9965", "20261209-0615"))
        assertEquals("ExyVolt_SiliconQuality_s5e9945_20261209-0615.png", ShareFileNames.pngFileName("SiliconQuality", "s5e9945", "20261209-0615"))
        assertEquals("exyvolt-hud-s5e9965-20261209-0615.csv", ShareFileNames.csvFileName("hud", "s5e9965", "20261209-0615"))
        assertEquals("exyvolt-curve-s5e8845-20261209-0615.txt", ShareFileNames.curveFileName("s5e8845", "20261209-0615"))
    }
}
