package com.exyvolt.app.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class CombinedProfileTest {
    private fun live(chip: ChipProfile): List<FvPoint> =
        (chip.clusters.associate { it.domainName to it.numLevels } + ("G3D" to chip.gpuLevels))
            .flatMap { (domain, size) ->
                List(size) { i ->
                    FvPoint(domain, i, 1500000 - i * 10000, 800000, if (i == 1) 793750 else 800000)
                }
            }

    @Test
    fun allClustersAndGpuRoundTripTogether() {
        for (chip in ChipProfiles.ALL) {
            val original = live(chip)
            val rows = ProfileCurves.capture(original.shuffled(), chip)
            val cpu = rows.filter { it.domain != "G3D" }
            val gpu = rows.filter { it.domain == "G3D" }
            val profile = TuningProfile("1", "Test", chip.soc, FvmapMath.activeCurveText(gpu),
                cpuCurve = cpu, cpuGovernors = chip.policies.associateWith { "schedutil" },
                cpuBounds = chip.policies.associateWith { 400000 to 1600000 })
            val decoded = TuningProfileStore.decodeAll(TuningProfileStore.encodeAll(listOf(profile))).single()
            assertEquals(profile, decoded)
            val fresh = rows.map { it.copy(curUv = it.origUv) }
            val steps = FvmapMath.computeCurveSteps(gpu, FvmapMath.parseCurvaText(decoded.curvaText!!, chip.gpuLevels))
            assertEquals(original, ProfileCurves.target(fresh, decoded.cpuCurve, steps, chip))
            assertEquals(chip.curveParams.keys, ProfileCurves.steps(rows).keys)
            val stockGpu = ProfileCurves.target(rows, null, List(chip.gpuLevels) { 0 }, chip)
            assertEquals(cpu, stockGpu.filter { it.domain != "G3D" })
            assertTrue(stockGpu.filter { it.domain == "G3D" }.all { it.curUv == it.origUv })
            val stockCpu = fresh.filter { it.domain != "G3D" }
            assertEquals(fresh, ProfileCurves.target(rows, stockCpu, List(chip.gpuLevels) { 0 }, chip))
        }
    }

    @Test
    fun incompatibleFirmwareTruncatedRowsAndInvalidStepsFailBeforeApplication() {
        for (chip in ChipProfiles.ALL) {
            val original = live(chip)
            val cpu = original.filter { it.domain != "G3D" }
            val gpu = List(chip.gpuLevels) { 0 }
            fun rejected(points: List<FvPoint>) =
                assertTrue(runCatching { ProfileCurves.target(original, points, gpu, chip) }.isFailure)
            rejected(cpu.dropLast(1))
            rejected(cpu.map { it.copy(rateKhz = it.rateKhz + 1) })
            rejected(cpu.map { it.copy(origUv = it.origUv + 6250) })
            rejected(cpu.map { it.copy(curUv = it.origUv - 1) })
            rejected(cpu.map { it.copy(curUv = it.origUv - 11 * 6250) })
            rejected(cpu.map { it.copy(curUv = it.origUv + 6250) })
        }
    }

    @Test
    fun factoryRestoresManualCpuAndGpuAndLeavesStockDomainsAlone() {
        for (chip in ChipProfiles.ALL) {
            val manual = live(chip)
            val stock = ProfileCurves.factory(manual, chip)
            assertTrue(stock.all { it.curUv == it.origUv })
            assertEquals(chip.curveParams.keys, ProfileCurves.changedDomains(manual, stock))
            val cpuOnly = ProfileCurves.target(manual, null, List(chip.gpuLevels) { 0 }, chip)
            assertEquals(setOf("G3D"), ProfileCurves.changedDomains(manual, cpuOnly))
            assertEquals(chip.curveParams.keys - "G3D", ProfileCurves.changedDomains(cpuOnly, stock))
            assertEquals(stock, ProfileCurves.factory(cpuOnly, chip))
            assertTrue(ProfileCurves.changedDomains(stock, ProfileCurves.factory(stock, chip)).isEmpty())
        }
    }

    @Test
    fun switchFromManualCpuToAnotherProfileAndBack() {
        for (chip in ChipProfiles.ALL) {
            val before = live(chip)
            val cpu = before.filter { it.domain != "G3D" }
            val target = cpu.map { it.copy(curUv = it.origUv - 2 * HardwareSpec.STEP_UV) }
            val gpuSteps = ProfileCurves.steps(before).getValue("G3D")
            val next = ProfileCurves.target(before, target, gpuSteps, chip)
            assertEquals(target, next.filter { it.domain != "G3D" })
            assertEquals(chip.curveParams.keys - "G3D", ProfileCurves.changedDomains(before, next))
            assertEquals(before, ProfileCurves.target(next, cpu, gpuSteps, chip))
            assertTrue(runCatching { ProfileCurves.changedDomains(before, next.reversed()) }.isFailure)
        }
    }

    @Test
    fun factoryUsesHardwareBoundsEvenWhenThrottledAndRejectsMissingClusters() {
        for (chip in ChipProfiles.ALL) {
            val domains = chip.policies.map { key ->
                ClockDomainCaps(key, key, 800000, 600000, 900000, 400000, 1600000,
                    "schedutil", listOf("schedutil"), listOf(400000, 600000, 900000, 1600000))
            }
            val ranges = ProfileSession.factoryRanges(domains, chip)
            assertEquals(0 to 0, ranges["G3D"])
            chip.policies.forEach { assertEquals(400000 to 1600000, ranges[it]) }
            assertTrue(runCatching { ProfileSession.factoryRanges(domains.dropLast(1), chip) }.isFailure)
            assertTrue(runCatching {
                ProfileSession.factoryRanges(domains.map { it.copy(hwMinKhz = 0) }, chip)
            }.isFailure)
        }
    }

    @Test
    fun versionOneMigratesWithoutReplacingCpuOrOtherChips() {
        val dir = Files.createTempDirectory("profiles-v1").toFile()
        try {
            val f = dir.resolve("tuning_profiles.txt")
            f.writeText("EXYVOLT_PROFILES_V1\n1|Old|s5e9965||||policy0:100:200|1|22|\n")
            val old = TuningProfileStore.loadForSoc(dir, "s5e9965").single()
            assertNull(old.cpuCurve)
            assertEquals(100 to 200, old.cpuBounds["policy0"])
            TuningProfileStore.updateForSoc(dir, "s5e8845") { listOf(TuningProfile("2", "Two", "s5e8845", null)) }
            assertTrue(f.readText().startsWith("EXYVOLT_PROFILES_V2"))
            assertEquals(old, TuningProfileStore.loadForSoc(dir, "s5e9965").single())
        } finally {
            dir.deleteRecursively()
        }
    }
}
