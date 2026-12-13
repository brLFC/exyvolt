package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class TuningProfileStoreTest {

    @Test
    fun encodeDecodeRoundTripPreservesMultilineCurveAndMetadata() {
        val curva = """
            # ExyVolt curve
            0 980 862.50 825.00 -6
            1 903 837.50 800.00 -6
        """.trimIndent()
        val p1 = TuningProfile(
            id = "p-1",
            name = "Gaming UV",
            soc = "s5e9965",
            curvaText = curva,
            gpuMinKhz = 226_000,
            gpuMaxKhz = 903_000,
            gpuSubGov = "interactive",
            cpuBounds = linkedMapOf(
                "policy0" to (400_000 to 1_900_000),
                "policy9" to (800_000 to 3_400_000)
            ),
            siopDisabled = true,
            createdAtMs = 1_700_000_000_000L
        )
        val p2 = TuningProfile(
            id = "p-2",
            name = "Stock Safe",
            soc = "s5e9945",
            curvaText = null,
            gpuMinKhz = null,
            gpuMaxKhz = null,
            gpuSubGov = null,
            cpuBounds = emptyMap(),
            siopDisabled = false,
            createdAtMs = 1_700_000_100_000L
        )

        val encoded = TuningProfileStore.encodeAll(listOf(p1, p2))
        val decoded = TuningProfileStore.decodeAll(encoded)

        assertEquals(2, decoded.size)
        assertEquals(p1, decoded[0])
        assertTrue(decoded[0].hasCurve)
        assertEquals(p2, decoded[1])
        assertFalse(decoded[1].hasCurve)
        assertNull(decoded[1].curvaText)
    }

    @Test
    fun sanitizeNameStripsDelimitersAndEnforcesMaxLength() {
        assertEquals("Daily UV Max", TuningProfileStore.sanitizeName("Daily|UV=Max;\n\r"))
        assertEquals(36, TuningProfileStore.sanitizeName("A".repeat(80)).length)
    }

    @Test
    fun loadForSocFiltersStrictlyByChipAndIgnoresCorruptLines() {
        val tmpDir: File = Files.createTempDirectory("exyvolt-profiles-test").toFile()
        try {
            val valid = listOf(
                TuningProfile("1", "E2600 Daily", "s5e9965", "0 980 862.5 825.0 -6", createdAtMs = 10L),
                TuningProfile("2", "E1480 Daily", "s5e8845", "0 1300 900.0 875.0 -4", createdAtMs = 20L)
            )
            val payload = TuningProfileStore.encodeAll(valid) + "malformed|short|line\n"
            File(tmpDir, "tuning_profiles.txt").writeText(payload, Charsets.UTF_8)

            val for2600 = TuningProfileStore.loadForSoc(tmpDir, "S5E9965")
            assertEquals(1, for2600.size)
            assertEquals("E2600 Daily", for2600.single().name)

            val for1480 = TuningProfileStore.loadForSoc(tmpDir, "s5e8845")
            assertEquals(1, for1480.size)
            assertEquals("E1480 Daily", for1480.single().name)

            assertTrue(TuningProfileStore.loadForSoc(tmpDir, "s5e9945").isEmpty())
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun decodeRejectsUnknownMagic() {
        assertTrue(TuningProfileStore.decodeAll("WRONG_HEADER\n1|Test|s5e9965||||||0|").isEmpty())
    }
}
