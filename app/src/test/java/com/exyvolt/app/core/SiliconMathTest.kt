package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Real data from an SM-S947B (Exynos 2600, EVT1.3, ASV v7) read via te_asv, ECT, and fvmap. */
class SiliconMathTest {

    private val teAsvRaw = """
        [  812.104] te_asv: inicio (so leitura)
        [  812.104] te_asv G MIF 7
        [  812.104] te_asv G INT 4
        [  812.104] te_asv G CPUCL0 4
        [  812.104] te_asv G CPUCL1 4
        [  812.104] te_asv G CPUCL2 6
        [  812.104] te_asv G CPUCL3 6
        [  812.104] te_asv G DSU 5
        [  812.104] te_asv G G3D 6
        [  812.105] te_asv A 0x00 ret=0 val=0x50654466
        [  812.105] te_asv A 0x04 ret=0 val=0x55554475
        [  812.105] te_asv A 0x08 ret=0 val=0x00000005
        [  812.105] te_asv A 0x0c ret=0 val=0x30002307
        [  812.105] te_asv A 0x10 ret=0 val=0x95a2afb7
        [  812.105] te_asv A 0x14 ret=0 val=0x57657587
        [  812.105] te_asv A 0x18 ret=0 val=0x7c8a969c
        [  812.105] te_asv A 0x1c ret=0 val=0x565d666e
        [  812.105] te_asv I 0x18 val=0x95744a69
        [  812.105] te_asv: fim
    """.trimIndent()

    private val ectExtract = """
        #GROUPS 12
        #T MDSU
        7 4294967295 200 2304 1056 1056
        #T MCPUCL0
        6 4294967295 267 2764 1056 2054
        7 4294967295 267 2764 1056 2054
        #T MCPUCL2
        7 4294967295 267 3264 1056 2304
        #T MCPUCL3
        0 0 267 2342 1056 768
        7 4294967295 267 3801 1056 768
        #T MG3D
        7 4294967295 180 980 226 226
        #T G3_ASVG_7
        5 3901 3801 3552 3149 2745 2208 1536 960 1200000 1150000 1125000 1000000 931250 850000 718750 618750
        4 3264 3110 2803 2304 1843 1603 1104 802 1150000 1081250 1000000 862500 775000 725000 650000 600000
        2 2764 2515 2054 1708 1497 1113 796 400 1106250 1006250 862500 800000 756250 687500 631250 568750
        10 980 874 730 605 509 408 298 226 887500 825000 750000 693750 643750 612500 575000 556250
    """.trimIndent()

    private fun fv(domain: String, vararg pts: Pair<Int, Int>) =
        pts.mapIndexed { i, (mhz, uv) -> FvPoint(domain, i, mhz * 1000, uv, uv) }

    private val fvmap =
        fv(
            "CPUCL3", 3901 to 1143750, 3801 to 1093750, 3705 to 1062500, 3552 to 1012500, 3149 to 931250,
            2745 to 843750, 2208 to 731250, 1536 to 631250, 960 to 543750
        ) + fv(
            "CPUCL2", 3264 to 981250, 3110 to 937500, 2803 to 862500, 2304 to 775000, 1843 to 687500,
            1603 to 637500, 1104 to 581250, 802 to 537500
        ) + fv(
            "CPUCL0", 2764 to 975000, 2515 to 906250, 2054 to 775000, 1708 to 706250, 1497 to 662500,
            1113 to 606250, 796 to 562500, 400 to 500000
        ) + fv(
            "G3D", 980 to 743750, 874 to 706250, 730 to 643750, 605 to 606250, 509 to 562500,
            408 to 543750, 298 to 512500, 226 to 487500
        )

    private val chip = mapOf("soc_id" to "S5E9965", "product_id" to "E9965000", "evt_ver" to "EVT1.3", "lot_id" to "001F61E8")

    @Test
    fun parsesGroupsAndWords() {
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        assertEquals(8, te.groups.size)
        assertEquals(7, te.groups["MIF"])
        assertEquals(6, te.groups["CPUCL3"])
        assertEquals(0x30002307L, te.words[3])
        assertEquals(0x95744a69L, te.idWords[0x18])
    }

    @Test
    fun ignoresWordsWhoseSecureReadFailed() {
        val te = SiliconMath.parseTeAsv("te_asv A 0x00 ret=1 val=0xdeadbeef\nte_asv A 0x04 ret=0 val=0x00000010")
        assertNull(te.words[0])
        assertEquals(0x10L, te.words[1])
    }

    @Test
    fun decodesHeaderWord() {
        val h = SiliconMath.decodeHeader(0x30002307L)
        assertEquals(7, h.tableVersion)
        assertEquals(35, h.asbVersion)
        assertEquals(3, h.asbG3Version)
    }

    @Test
    fun otpNibblesMatchKernelGroups() {
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val otp = SiliconMath.decodeOtpGroups(te.words)
        te.groups.forEach { (k, v) -> assertEquals("grupo $k", v, otp[k]) }
        assertEquals(5, otp["NPU1"])
        assertEquals(5, otp["ICPU"])
        assertEquals(4, otp["INTSCI"])
    }

    @Test
    fun decodesFusedAnchorVoltages() {
        val fused = SiliconMath.decodeFusedOtp(SiliconMath.parseTeAsv(teAsvRaw).words)
        assertEquals(
            listOf(1143750, 1093750, 1012500, 931250, 843750, 731250, 631250, 543750),
            fused["CPUCL3"]
        )
        assertEquals(
            listOf(975000, 937500, 862500, 775000, 687500, 637500, 581250, 537500),
            fused["CPUCL2"]
        )
    }

    @Test
    fun parsesEctExtractForTheChipVersion() {
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        assertEquals(12, ect.groupCount)
        assertEquals(4, ect.g3Rows.size)
        assertEquals(3801, ect.maxMhz["CPUCL3"])
        assertEquals(2764, ect.maxMhz["CPUCL0"])
        assertEquals(980, ect.maxMhz["G3D"])
        val cl3 = ect.g3Rows.first { it.domainId == 5 }
        assertEquals(3901, cl3.freqsMhz.first())
        assertEquals(618750, cl3.voltsUv.last())
    }

    @Test
    fun otherVersionFindsNoReferenceTable() {
        val ect = SiliconMath.parseEctExtract(ectExtract, 6)
        assertTrue(ect.g3Rows.isEmpty())
        assertEquals(2764, ect.maxMhz["CPUCL0"])
        assertNull(ect.maxMhz["CPUCL3"])
    }

    private val gpuTable = mapOf(
        980000 to 743750, 874000 to 706250, 730000 to 643750, 605000 to 606250,
        509000 to 562500, 408000 to 543750, 298000 to 512500, 226000 to 487500
    )

    /** OPP table as built by the driver at boot: fvmap interpolated and rounded up to step size. */
    private fun bootFrom(points: List<FvPoint>, domain: String, freqsKhz: List<Int>): List<Pair<Int, Int>> {
        val pts = points.filter { it.domain == domain }.map { it.rateKhz to it.origUv }
        return freqsKhz.map { it to PowerMath.interpCeil(pts, it)!! }
    }

    private val cl0Boot = bootFrom(fvmap, "CPUCL0", listOf(400000, 576000, 796000, 1113000, 1248000, 1497000, 2054000, 2764000))
    private val cl3Boot = bootFrom(fvmap, "CPUCL3", listOf(960000, 1056000, 1536000, 2208000, 2745000, 3149000, 3552000, 3801000, 3901000))

    private fun uvDomain(points: List<FvPoint>, domain: String, stepsAt: (Int) -> Int) =
        points.map { if (it.domain == domain) it.copy(origUv = it.origUv - stepsAt(it.index) * 6250, curUv = it.curUv - stepsAt(it.index) * 6250) else it }

    @Test
    fun buildsReportWithMarginsAndCrossChecks() {
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        // CL0 verified via boot OPP; CL2/CL3 via fuses; GPU via dvfs_table.
        val rep = SiliconMath.buildReport(chip, te, ect, fvmap, gpuTable, teAsvRaw, emptyList(), boot = mapOf("CPUCL0" to cl0Boot))

        assertEquals("Exynos 2600", rep.socName)
        assertEquals(7, rep.asvTableVersion)
        assertEquals("G3_ASVG_7", rep.referenceTable)
        assertEquals(8 to 8, rep.groupCheck)
        assertEquals(List(8) { 0 }, rep.gpuTableDeltasUv)

        val cl3 = rep.domains.first { it.key == "CPUCL3" }
        // 3901 MHz exceeds the version ceiling (3801): excluded from the mean.
        assertEquals(7, cl3.measured.size)
        assertEquals(56250, cl3.measured.first().marginUv)
        assertEquals(List(8) { 0 }, cl3.otpDeltasUv)
        val expectedMv = listOf(56.25, 112.5, 68.75, 87.5, 118.75, 87.5, 75.0).average()
        assertEquals(expectedMv, cl3.meanMarginMv!!, 1e-9)

        // CL2: firmware applies +1 step over the fuse at 3264 MHz.
        val cl2 = rep.domains.first { it.key == "CPUCL2" }
        assertEquals(listOf(6250, 0, 0, 0, 0, 0, 0, 0), cl2.otpDeltasUv)

        val gpu = rep.domains.first { it.key == "G3D" }
        assertEquals(143750, gpu.measured.first().marginUv)
        assertEquals(6, gpu.group)

        // Neither G3 row nor fvmap: group only.
        val mif = rep.domains.first { it.key == "MIF" }
        assertEquals(7, mif.group)
        assertTrue(mif.anchors.isEmpty())
        assertNull(mif.meanMarginMv)

        assertNotNull(rep.overallMarginMv)
        assertEquals(4, rep.measuredDomains.size)
        assertTrue(rep.uvChecks.isEmpty())
        assertEquals(StockSource.FVMAP, rep.domains.first { it.key == "CPUCL0" }.source)
        // Only domains confirmed by boot tables become clean stock snapshots (CL2/CL3 came from fuses here).
        assertEquals(setOf("CPUCL0", "G3D"), rep.cleanStock.keys)
    }

    @Test
    fun parsesBootOppTables() {
        val dirs = mapOf("cpu0" to "CPUCL0", "cpu9" to "CPUCL3")
        val raw = """
            O cpu0 1056000000 600000
            O cpu0 400000000 500000
            O cpu9 3901000000 1143750
            O platform-23400000.sgpu 226000 487500
            O platform-exynos-dsufreq 2304000 850000
            O platform-17000010.devfreq_mif 421000 550000
            O platform-17000020.devfreq_int 100000 0
            O platform-1a000000.npu 1066000 700000
        """.trimIndent()
        val boot = SiliconMath.parseBootOpp(raw, dirs)
        assertEquals(listOf(400000 to 500000, 1056000 to 600000), boot["CPUCL0"])
        assertEquals(listOf(3901000 to 1143750), boot["CPUCL3"])
        assertEquals(listOf(226000 to 487500), boot["G3D"])
        assertEquals(listOf(2304000 to 850000), boot["DSU"])
        assertEquals(listOf(421000 to 550000), boot["MIF"])
        // Voltage 0 is invalid; domains outside the report are skipped.
        assertNull(boot["INT"])
        assertEquals(setOf("CPUCL0", "CPUCL3", "G3D", "DSU", "MIF"), boot.keys)
    }

    @Test
    fun cleanFvmapMatchesBootExactly() {
        val check = SiliconMath.checkAgainstBoot("CPUCL3", fvmap, cl3Boot)
        assertEquals(FvTrust.CLEAN, check.trust)
        assertEquals(cl3Boot.size, check.compared)
        // Even a single UV step on one level is caught.
        val oneStep = uvDomain(fvmap, "CPUCL3") { if (it == 6) 1 else 0 }
        assertEquals(FvTrust.ALTERED, SiliconMath.checkAgainstBoot("CPUCL3", oneStep, cl3Boot).trust)
    }

    @Test
    fun uniformUvIsDetectedAndDiscounted() {
        // Boot module shifted the whole Prime table down by 3 steps before the app read fvmap.
        val uv = uvDomain(fvmap, "CPUCL3") { 3 }
        val check = SiliconMath.checkAgainstBoot("CPUCL3", uv, cl3Boot)
        assertEquals(FvTrust.SHIFTED, check.trust)
        assertEquals(3, check.offsetSteps)

        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        val rep = SiliconMath.buildReport(chip, te, ect, uv, gpuTable, teAsvRaw, emptyList(), boot = mapOf("CPUCL3" to cl3Boot))
        val cl3 = rep.domains.first { it.key == "CPUCL3" }
        assertEquals(StockSource.CORRECTED, cl3.source)
        // Same margin as the unshifted read: UV is not counted as "stock".
        assertEquals(56250, cl3.measured.first().marginUv)
        assertEquals(List(8) { 0 }, cl3.otpDeltasUv)
        assertEquals(listOf("CPUCL3"), rep.uvChecks.map { it.domain })
        assertTrue("CPUCL3" !in rep.cleanStock)
    }

    @Test
    fun alteredTableFallsBackToBootPointsOrSnapshot() {
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        val uv = uvDomain(fvmap, "CPUCL3") { it % 3 + 1 }
        val rep = SiliconMath.buildReport(chip, te, ect, uv, gpuTable, teAsvRaw, emptyList(), boot = mapOf("CPUCL3" to cl3Boot))
        val cl3 = rep.domains.first { it.key == "CPUCL3" }
        assertEquals(FvTrust.ALTERED, cl3.check?.trust)
        assertEquals(StockSource.BOOT, cl3.source)
        assertTrue(cl3.trusted)
        // Anchors use exact boot points (the UV-altered fvmap is excluded).
        assertEquals(56250, cl3.measured.first().marginUv)
        assertNull(cl3.otpDeltasUv)

        // With a stock snapshot saved from a clean read, it is used in full.
        val snapshot = mapOf("CPUCL3" to fvmap.filter { it.domain == "CPUCL3" }.associate { it.rateKhz to it.origUv })
        val rep2 = SiliconMath.buildReport(chip, te, ect, uv, gpuTable, teAsvRaw, emptyList(), boot = mapOf("CPUCL3" to cl3Boot), snapshot = snapshot)
        val cl3b = rep2.domains.first { it.key == "CPUCL3" }
        assertEquals(StockSource.SNAPSHOT, cl3b.source)
        assertEquals(List(8) { 0 }, cl3b.otpDeltasUv)
    }

    @Test
    fun uvBelowFusesIsCaughtWithoutBootTables() {
        // Without debugfs, CL3 is still verified via fuses: fvmap below fuse = UV.
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        val uv = uvDomain(fvmap, "CPUCL3") { 2 }
        val rep = SiliconMath.buildReport(chip, te, ect, uv, gpuTable, teAsvRaw, emptyList())
        val cl3 = rep.domains.first { it.key == "CPUCL3" }
        assertEquals(FvTrust.ALTERED, cl3.check?.trust)
        // Without snapshot or boot table, anchors fall back to fuses.
        assertEquals(StockSource.FUSES, cl3.source)
        assertEquals(56250, cl3.measured.first().marginUv)
    }

    @Test
    fun unverifiedDomainStaysOutOfTheAverage() {
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        val rep = SiliconMath.buildReport(chip, te, ect, fvmap, gpuTable, teAsvRaw, emptyList())
        val cl0 = rep.domains.first { it.key == "CPUCL0" }
        assertEquals(StockSource.UNVERIFIED, cl0.source)
        assertNotNull(cl0.meanMarginMv)
        assertTrue(!cl0.trusted)
        assertEquals(3, rep.measuredDomains.size)
        assertTrue(rep.uvChecks.isEmpty())
    }

    @Test
    fun mifGetsChipVoltageFromBootOpp() {
        val ectWithMif = ectExtract + "\n0 4206 3738 3172 2730 2288 1716 1014 421 812500 787500 750000 700000 662500 625000 587500 562500"
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectWithMif, 7)
        val boot = mapOf("MIF" to listOf(421000 to 550000, 1014000 to 575000, 4206000 to 793750))
        val rep = SiliconMath.buildReport(chip, te, ect, fvmap, gpuTable, teAsvRaw, emptyList(), boot = boot)
        val mif = rep.domains.first { it.key == "MIF" }
        assertEquals(StockSource.BOOT, mif.source)
        assertEquals(3, mif.measured.size)
        assertEquals(12500, mif.measured.first { it.mhz == 421 }.marginUv)
        assertTrue(mif.trusted)
    }

    @Test
    fun shortDomainNames() {
        assertEquals("CL0–CL3", SiliconMath.shortDomains(listOf("CPUCL0", "CPUCL1", "CPUCL2", "CPUCL3")))
        assertEquals("CL1, G3D", SiliconMath.shortDomains(listOf("CPUCL1", "G3D")))
        assertEquals("CL0, CL2", SiliconMath.shortDomains(listOf("CPUCL2", "CPUCL0")))
    }

    @Test
    fun gpuFallsBackToDvfsTableWithoutFvmap() {
        val te = SiliconMath.parseTeAsv(teAsvRaw)
        val ect = SiliconMath.parseEctExtract(ectExtract, 7)
        val gpuTable = mapOf(980000 to 743750, 874000 to 706250)
        val rep = SiliconMath.buildReport(chip, te, ect, emptyList(), gpuTable, teAsvRaw, emptyList())
        val gpu = rep.domains.first { it.key == "G3D" }
        assertEquals(2, gpu.measured.size)
        assertNull(rep.gpuTableDeltasUv)
        assertNull(rep.domains.first { it.key == "CPUCL3" }.otpDeltasUv)
    }

    @Test
    fun compactSummaryForDuelCard() {
        assertEquals("ASV v7 · CL3 G6 · G3D G6 · MIF G7", SiliconMath.compactSummary(teAsvRaw))
    }

    @Test
    fun shortDomainsPreservesExynos2400MidClustersAndDeduplicates() {
        assertEquals("CL0, CL2, CL1L, CL1H", SiliconMath.shortDomains(listOf("CPUCL0", "CPUCL1L", "CPUCL1H", "CPUCL2")))
        assertEquals("CL1L, CL1H", SiliconMath.shortDomains(listOf("CPUCL1L", "CPUCL1H")))
        assertEquals("CL0–CL3, G3D", SiliconMath.shortDomains(listOf("CPUCL3", "CPUCL0", "CPUCL1", "CPUCL2", "CPUCL2", "G3D")))
    }

    @Test
    fun marketingNameCoversAllSupportedExynosChips() {
        assertEquals("Exynos 2600", SiliconMath.marketingName("S5E9965"))
        assertEquals("Exynos 2400", SiliconMath.marketingName("s5e9945"))
        assertEquals("Exynos 1580", SiliconMath.marketingName("S5E8855"))
        assertEquals("Exynos 1480", SiliconMath.marketingName("s5e8845"))
        assertEquals("Exynos 2200", SiliconMath.marketingName("s5e9925"))
    }

    @Test
    fun parseTeAsvSkipsMalformedNumericLines() {
        val raw = """
            te_asv G G3D 8
            te_asv G BAD 999999999999999
            te_asv A 0x00 ret=0 val=0x12345678
            te_asv A 0xffffffffffff ret=0 val=0x1234
        """.trimIndent()
        val parsed = SiliconMath.parseTeAsv(raw)
        assertEquals(mapOf("G3D" to 8), parsed.groups)
        assertEquals(mapOf(0 to 0x12345678L), parsed.words)
    }
}
