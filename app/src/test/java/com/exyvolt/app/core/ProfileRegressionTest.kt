package com.exyvolt.app.core

import java.nio.file.Files
import org.junit.Assert.*
import org.junit.Test

class ProfileRegressionTest {
    private val chips = listOf(
        ChipProfiles.EXYNOS_2600, ChipProfiles.EXYNOS_2400,
        ChipProfiles.EXYNOS_1580, ChipProfiles.EXYNOS_1480
    )

    @Test
    fun activeCurveRoundTripsEveryTableSizeAndRejectsWrongClocks() {
        for (chip in chips) {
            val points = List(chip.gpuLevels) { i ->
                FvPoint("G3D", i, 1_400_000 - i * 50_000, 800_000, 793_750)
            }
            val text = FvmapMath.activeCurveText(points)
            val curve = FvmapMath.parseCurvaText(text, chip.gpuLevels)
            val source = FvmapMath.detectCurvaSource(text)
            assertTrue(source.calibrated)
            assertEquals(true, source.matches(FvmapMath.fvmapFingerprint(points)))
            assertTrue(FvmapMath.matchesTable(points.reversed(), curve))
            assertEquals(List(chip.gpuLevels) { -1 }, FvmapMath.computeCurveSteps(points, curve))
            assertFalse(FvmapMath.matchesTable(points, curve.drop(1)))
            assertFalse(FvmapMath.matchesTable(points, curve.map { it.copy(mhz = it.mhz + 1) }))
            assertFalse(FvmapMath.matchesTable(points, curve.map { it.copy(targetUv = 810_000) }))
            assertFalse(FvmapMath.matchesTable(points, curve.map { it.copy(targetUv = 750_000) }))
            assertTrue(runCatching { FvmapMath.parseCurvaText(text + "0 1400 800000", chip.gpuLevels) }.isFailure)
        }
    }

    @Test
    fun updatingOneChipPreservesOtherChipsAndRejectsCorruptPayloads() {
        val dir = Files.createTempDirectory("profile-regression").toFile()
        try {
            val entries = chips.map { TuningProfile(it.soc, "Test", it.soc, "curve") }
            TuningProfileStore.saveAll(dir, entries)
            TuningProfileStore.updateForSoc(dir, entries.first().soc) { emptyList() }
            val file = dir.listFiles()!!.single()
            assertEquals(entries.drop(1), TuningProfileStore.decodeAll(file.readText()))
            val damaged = file.readText().substringBeforeLast('|') + "|%%%\n"
            file.writeText(damaged)
            assertEquals(2, TuningProfileStore.decodeAll(damaged).size)
            assertTrue(runCatching {
                TuningProfileStore.updateForSoc(dir, entries.last().soc) { emptyList() }
            }.isFailure)
            assertEquals(damaged, file.readText())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun irregularSamplesExpireAndClockReversalResetsHistory() {
        fun sample(ms: Long) = PowerHistoryPoint(ms, null, 0.0, 0.0, null, null, 0, 0.0, 0, PowerSource.COULOMB)
        val window = listOf(sample(0), sample(25000), sample(45000))
        val updated = PowerHistory.append(window, sample(60000))
        assertEquals(listOf(25000L, 45000L, 60000L), updated.map { it.timestampMs })
        assertEquals(listOf(sample(10)), PowerHistory.append(updated, sample(10)))
    }
}
