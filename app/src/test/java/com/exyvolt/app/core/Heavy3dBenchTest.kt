package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class Heavy3dBenchTest {

    @Test
    fun tileGridCoversCalibratedFlagshipAndMidrangeTiers() {
        val flagship = Heavy3dBench.Config.forTier(Heavy3dTier.FLAGSHIP)
        assertEquals(2048, flagship.width)
        assertEquals(1152, flagship.height)
        assertEquals(128, flagship.hashGroupsX)
        assertEquals(72, flagship.hashGroupsY)
        assertEquals(9_216, flagship.hashTileCount)
        assertEquals(24, flagship.lightCount)
        assertEquals("1152p", flagship.label)

        val mid = Heavy3dBench.Config.forTier(Heavy3dTier.MIDRANGE)
        assertEquals(1920, mid.width)
        assertEquals(1080, mid.height)
        assertEquals(120, mid.hashGroupsX)
        assertEquals(68, mid.hashGroupsY)
        assertEquals(8_160, mid.hashTileCount)
        assertEquals(20, mid.lightCount)
        assertEquals("1080p", mid.label)

        assertEquals(65_536, Heavy3dBench.TOTAL_TRIS)
        assertEquals(16_384, Heavy3dBench.PARTICLE_COUNT)
        assertEquals(Heavy3dTier.FLAGSHIP, ChipProfiles.EXYNOS_2600.heavy3dTier)
        assertEquals(Heavy3dTier.FLAGSHIP, ChipProfiles.EXYNOS_2400.heavy3dTier)
        assertEquals(Heavy3dTier.MIDRANGE, ChipProfiles.EXYNOS_1580.heavy3dTier)
        assertEquals(Heavy3dTier.MIDRANGE, ChipProfiles.EXYNOS_1480.heavy3dTier)
    }

    @Test
    fun foldTileHashesRejectsUniformFramesAndDetectsSingleBitFlip() {
        val n = 16
        // Blank / solid frame: every tile has identical hash and zero internal pixel variance.
        val blank = IntArray(n * 2) { idx -> if (idx % 2 == 0) 0x12345678 else 0 }
        assertNull(Heavy3dBench.foldTileHashes(blank, n))

        // Valid rendered frame: distinct tile hashes and non-zero pixel variance.
        val valid = IntArray(n * 2) { idx ->
            if (idx % 2 == 0) (idx * 2654435761L).toInt() else 0x00FF33AA
        }
        val digestA = Heavy3dBench.foldTileHashes(valid, n)
        assertNotNull(digestA)
        assertEquals(digestA, Heavy3dBench.foldTileHashes(valid.copyOf(), n))

        // Flipping a single bit in a single tile hash must change the 64-bit frame digest.
        val mutated = valid.copyOf()
        mutated[10] = mutated[10] xor 1
        val digestB = Heavy3dBench.foldTileHashes(mutated, n)
        assertNotNull(digestB)
        assertNotEquals(digestA, digestB)
    }
}
