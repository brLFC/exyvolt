package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ChipProfileTest {

    private val e2600 = ChipProfiles.EXYNOS_2600
    private val e2400 = ChipProfiles.EXYNOS_2400

    /** Excerpts from the SM-S926B validation log (te_curve without parameters and debugfs/opp). */
    private fun fixture(name: String): String = File("src/test/resources/e2400/$name").readText()

    private val s24Table by lazy { fixture("te_curve_table.txt") }
    private val s24Opp by lazy { fixture("boot_opp.txt") }

    private fun cpuDirs(p: ChipProfile) = p.clusters.associate { "cpu${it.cpus.substringBefore('-')}" to it.domainName }

    private val e1580 = ChipProfiles.EXYNOS_1580

    /** Excerpts from the SM-A566E validation log (te_curve without parameters and debugfs/opp). */
    private fun a56Fixture(name: String): String = File("src/test/resources/e1580/$name").readText()

    private val a56Table by lazy { a56Fixture("te_curve_table.txt") }
    private val a56Opp by lazy { a56Fixture("boot_opp.txt") }

    @Test
    fun exynos1580ProfileMatchesTheDeviceLayout() {
        assertEquals(e1580, ChipProfiles.forSoc("s5e8855"))
        assertEquals("/sys/class/devfreq/10e00000.sgpu", e1580.gpuDevfreqDir)
        assertEquals("platform-10e00000.sgpu", e1580.gpuOppDir)
        assertEquals(102000 to 1300000, e1580.gpuMinKhz to e1580.gpuMaxKhz)
        // Policies and cores from the log (cpufreq) and thermal zones (thermal_zone0..3).
        assertEquals(listOf("policy0", "policy4", "policy7"), e1580.policies)
        assertEquals(listOf("0-3", "4-6", "7"), e1580.clusters.map { it.cpus })
        assertEquals(mapOf("G3D" to "g3d", "CPUCL0" to "cl0", "CPUCL1" to "cl1", "CPUCL2" to "cl2"), e1580.curveParams)
        assertEquals("CPUCL2", e1580.prime.domainName)
        assertEquals("BIG", e1580.prime.thermalZone)
        assertEquals(listOf("G3D", "CPUCL2", "CPUCL1", "CPUCL0"), e1580.displayOrder)
        // 9 of the 10 G3D points are driver clocks (1408 MHz is above): per-clock Auto-Sweep, like 2400.
        val g3d = FvmapMath.parseTeCurveTable(a56Table).points.filter { it.domain == "G3D" }
        assertEquals(9, g3d.count { it.rateKhz in e1580.gpuFreqsKhz })
        assertTrue(e1580.autoSweep)
        assertFalse(e1580.autoSweepPointwise)
        assertTrue(e1580.siliconDecode)
        assertEquals(AsvLayout.EXYNOS_1580, e1580.asvLayout)
        // android15-6.6 sec_battery queries uA from the fuel gauge; only 2400 queries mA.
        assertFalse(e1580.batteryCurrentMa)
        assertTrue(e2400.batteryCurrentMa)
        assertFalse(e2600.batteryCurrentMa)
    }

    @Test
    fun exynos1580ProfileMatchesTheFvmapTheModuleRead() {
        // te_curve H headers from the A56 kernel test: id, level count, and offset per domain.
        val headers = a56Table.lines().filter { it.startsWith("H ") }.associate { ln ->
            val p = ln.split(" ")
            fun field(k: String) = p.first { it.startsWith("$k=") }.substringAfter('=')
            p[1] to Triple(field("id").toInt(), field("lv").toInt(), field("ov").removePrefix("0x").toInt(16))
        }
        assertEquals(setOf("G3D", "CPUCL0", "CPUCL1", "CPUCL2"), headers.keys)
        e1580.clusters.forEach { c ->
            assertEquals(c.domainName, Triple(c.domainId, c.numLevels, c.fvmapOffset), headers[c.domainName])
        }
        assertEquals(Triple(13, e1580.gpuLevels, 0xCA8), headers["G3D"])

        val points = FvmapMath.parseTeCurveTable(a56Table).points
        assertEquals(61, points.size)
        assertEquals(e1580.gpuLevels, points.count { it.domain == "G3D" })
        e1580.clusters.forEach { c -> assertEquals(c.domainName, c.numLevels, points.count { it.domain == c.domainName }) }
        // Chart reference is the stock table itself at driver clocks.
        val stock = points.filter { it.domain == "G3D" }.associate { it.rateKhz / 1000 to it.origUv }
        e1580.referenceG3d.forEach { (mhz, uv) -> assertEquals("$mhz", stock[mhz], uv) }
    }

    @Test
    fun exynos1580FvmapIsCleanAgainstTheBootOpp() {
        val fv = FvmapMath.parseTeCurveTable(a56Table).points
        val boot = SiliconMath.parseBootOpp(a56Opp, cpuDirs(e1580))
        assertEquals(setOf("CPUCL0", "CPUCL1", "CPUCL2", "G3D"), boot.keys)
        // 15 + 22 + 24 CPU clocks and the 12 GPU clocks inside the table (102, 252, and 356 MHz excluded).
        assertEquals(listOf(15, 22, 24, 12), listOf("CPUCL0", "CPUCL1", "CPUCL2", "G3D").map { boot.getValue(it).size })
        for (dom in boot.keys) {
            val check = SiliconMath.checkAgainstBoot(dom, fv, boot[dom])
            assertEquals(dom, FvTrust.CLEAN, check.trust)
        }
    }

    @Test
    fun exynos1580SiliconReportUsesKernelGroups() {
        // ASV groups read by te_asv on the A56 (validation log).
        val te = SiliconMath.parseTeAsv(
            listOf("MIF 6", "INT 6", "CPUCL0 7", "CPUCL1 7", "CPUCL2 8", "DSU 7", "G3D 7").joinToString("\n") { "te_asv G $it" } +
                "\nte_asv A 0x0c ret=0 val=0x00000d84"
        )
        val fv = FvmapMath.parseTeCurveTable(a56Table).points
        val boot = SiliconMath.parseBootOpp(a56Opp, cpuDirs(e1580))
        val rep = SiliconMath.buildReport(emptyMap(), te, null, fv, emptyMap(), "", emptyList(), boot, emptyMap(), e1580)
        assertEquals(listOf("CPUCL2", "CPUCL1", "CPUCL0", "G3D", "DSU", "MIF", "INT"), rep.domains.map { it.key })
        assertEquals(8, rep.domains.first { it.key == "CPUCL2" }.group)
        assertEquals(7, rep.domains.first { it.key == "G3D" }.group)
        assertEquals(4, rep.asvTableVersion)
        assertEquals(13, rep.asbVersion)
        assertNull(rep.groupCheck)
        listOf("CPUCL2", "CPUCL1", "CPUCL0", "G3D").forEach { k ->
            assertEquals(k, FvTrust.CLEAN, rep.domains.first { it.key == k }.check?.trust)
        }
        assertEquals("CL2 G8 · G3D G7 · MIF G6", SiliconMath.compactSummary(te.groups.entries.joinToString("\n") { "G ${it.key} ${it.value}" }, e1580))
    }

    @Test
    fun profilesAreChosenBySocCode() {
        assertEquals(e2600, ChipProfiles.forSoc("s5e9965"))
        assertEquals(e2400, ChipProfiles.forSoc(" S5E9945 "))
        assertNull(ChipProfiles.forSoc("s5e9955"))
        assertNull(ChipProfiles.forSoc("s5e9925"))
        assertNull(ChipProfiles.forSoc(null))
        // Upcoming Exynos chips are recognized read-only without pretending to have a kernel bundle.
        val e2500 = ChipProfiles.upcomingForSoc("s5e9955")!!
        assertEquals("Exynos 2500", e2500.name)
        assertEquals("Xclipse 950", e2500.gpuName)
        val e2200 = ChipProfiles.upcomingForSoc(" S5E9925 ")!!
        assertEquals("Exynos 2200", e2200.name)
        assertEquals("Xclipse 920", e2200.gpuName)
        assertNull(ChipProfiles.upcomingForSoc("s5e9965"))
        // Without a device (JVM unit tests) the profile defaults to 2600, matching pre-profile behavior.
        assertEquals(e2600, ChipProfiles.current)
    }

    @Test
    fun everyBundledSetHasAChipProfile() {
        val sets = File("src/main/assets/${ModuleEngine.ASSET_ROOT}").listFiles { f -> f.isDirectory }.orEmpty()
        assertTrue(sets.isNotEmpty())
        sets.forEach { set ->
            val socs = KmiMath.manifestSocs(KmiMath.parseSetManifest(File(set, "set.prop").readText()))
            assertTrue(set.name, socs.isNotEmpty())
            socs.forEach { soc -> assertTrue("${set.name}: $soc sem perfil de chip", ChipProfiles.forSoc(soc) != null) }
        }
    }

    @Test
    fun exynos2600ProfileKeepsTheOldConstants() {
        assertEquals("/sys/class/devfreq/23400000.sgpu", e2600.gpuDevfreqDir)
        assertEquals(15, e2600.gpuLevels)
        assertEquals(226000, e2600.gpuMinKhz)
        assertEquals(980000, e2600.gpuMaxKhz)
        assertEquals(listOf("policy0", "policy3", "policy6", "policy9"), e2600.policies)
        assertEquals(listOf("CPUCL0", "CPUCL1", "CPUCL2", "CPUCL3"), e2600.clusters.map { it.domainName })
        assertEquals(mapOf("G3D" to "g3d", "CPUCL0" to "cl0", "CPUCL1" to "cl1", "CPUCL2" to "cl2", "CPUCL3" to "cl3"), e2600.curveParams)
        assertEquals(mapOf("G3D" to "GPU", "CPUCL3" to "Prime", "CPUCL2" to "CL2", "CPUCL1" to "CL1", "CPUCL0" to "CL0"), e2600.shortLabels)
        assertEquals(listOf("G3D", "CPUCL3", "CPUCL2", "CPUCL1", "CPUCL0"), e2600.displayOrder)
        assertEquals(
            listOf(
                "CPUCL3" to "Prime · CL3", "CPUCL2" to "Mid Alto · CL2", "CPUCL1" to "Mid Baixo · CL1", "CPUCL0" to "Little · CL0",
                "G3D" to "GPU · G3D", "DSU" to "DSU · cache L3", "MIF" to "MIF · memória", "INT" to "INT · barramento"
            ),
            SiliconMath.displayDomains(e2600)
        )
        assertTrue(e2600.autoSweep && e2600.autoSweepPointwise && e2600.siliconDecode)
    }

    @Test
    fun exynos2400ProfileMatchesTheFvmapTheModuleRead() {
        // te_curve H headers: id, level count, and table offset per domain.
        val headers = s24Table.lines().filter { it.startsWith("H ") }.associate { ln ->
            val p = ln.split(" ")
            fun field(k: String) = p.first { it.startsWith("$k=") }.substringAfter('=')
            p[1] to Triple(field("id").toInt(), field("lv").toInt(), field("ov").removePrefix("0x").toInt(16))
        }
        assertEquals(setOf("G3D", "CPUCL0", "CPUCL1L", "CPUCL1H", "CPUCL2"), headers.keys)
        e2400.clusters.forEach { c ->
            assertEquals(c.domainName, Triple(c.domainId, c.numLevels, c.fvmapOffset), headers[c.domainName])
        }
        assertEquals(e2400.gpuLevels, headers.getValue("G3D").second)

        val points = FvmapMath.parseTeCurveTable(s24Table).points
        assertEquals(84, points.size)
        assertEquals(e2400.gpuLevels, points.count { it.domain == "G3D" })
        e2400.clusters.forEach { c -> assertEquals(c.domainName, c.numLevels, points.count { it.domain == c.domainName }) }
    }

    @Test
    fun exynos2400ProfileMatchesTheDeviceLayout() {
        assertEquals("/sys/class/devfreq/22200000.sgpu", e2400.gpuDevfreqDir)
        assertEquals("platform-22200000.sgpu", e2400.gpuOppDir)
        assertEquals(252000, e2400.gpuMinKhz)
        assertEquals(1095000, e2400.gpuMaxKhz)
        // Policies and cores from the log (cpufreq) and thermal zones (thermal_zone0..3).
        assertEquals(listOf("policy0", "policy4", "policy7", "policy9"), e2400.policies)
        assertEquals(listOf("0-3", "4-6", "7-8", "9"), e2400.clusters.map { it.cpus })
        // 2400 Prime is CPUCL2 and maps to te_curve's cl3 parameter, matching the 2400 module.
        assertEquals(mapOf("G3D" to "g3d", "CPUCL0" to "cl0", "CPUCL1L" to "cl1", "CPUCL1H" to "cl2", "CPUCL2" to "cl3"), e2400.curveParams)
        assertEquals("CPUCL2", e2400.prime.domainName)
        assertEquals("BIG", e2400.prime.thermalZone)
        assertEquals(listOf("G3D", "CPUCL2", "CPUCL1H", "CPUCL1L", "CPUCL0"), e2400.displayOrder)
        // Only 4 of 12 G3D points are driver clocks: Auto-Sweep measures per clock (SweepPlan.SegmentSweep).
        val g3d = FvmapMath.parseTeCurveTable(s24Table).points.filter { it.domain == "G3D" }
        assertEquals(4, g3d.count { it.rateKhz in e2400.gpuFreqsKhz })
        assertTrue(e2400.autoSweep)
        assertFalse(e2400.autoSweepPointwise)
        assertTrue(e2400.siliconDecode)
        assertEquals(AsvLayout.EXYNOS_2400, e2400.asvLayout)
    }

    @Test
    fun exynos2400FvmapIsCleanAgainstTheBootOpp() {
        val fv = FvmapMath.parseTeCurveTable(s24Table).points
        val boot = SiliconMath.parseBootOpp(s24Opp, cpuDirs(e2400))
        assertEquals(setOf("CPUCL0", "CPUCL1L", "CPUCL1H", "CPUCL2", "G3D"), boot.keys)
        assertEquals(104, boot.values.sumOf { it.size })
        for (dom in boot.keys) {
            val check = SiliconMath.checkAgainstBoot(dom, fv, boot[dom])
            assertEquals(dom, FvTrust.CLEAN, check.trust)
        }
    }

    @Test
    fun exynos2400SiliconReportDecodesFusesAndVTablesFromRealHardwareLog() {
        // Real SM-S926B te_asv output (suporte-s5e9945-20261206-1854.txt).
        val rawAsv = """
            te_asv G MIF 6
            te_asv G INT 7
            te_asv G CPUCL0 6
            te_asv G CPUCL1L 7
            te_asv G CPUCL1H 6
            te_asv G CPUCL2 8
            te_asv G DSU 7
            te_asv G G3D 8
            te_asv A 0x00 ret=0 val=0x67876768
            te_asv A 0x04 ret=0 val=0x76777676
            te_asv A 0x08 ret=0 val=0x00077777
            te_asv A 0x0c ret=0 val=0x00052588
        """.trimIndent()
        val s24Ect = """
            #GROUPS 12
            #T MCPUCL2
            8 0 400 3207 960 400
            #T MG3D
            8 0 80 1109 80 80
            #T VCPUCL2
            8 3110 2496 1152 672 1150000 1012500 712500 637500
            #T VG3D
            8 1095 806 456 252 887500 750000 643750 575000
        """.trimIndent()
        val te = SiliconMath.parseTeAsv(rawAsv)
        val ect = SiliconMath.parseEctExtract(s24Ect, 8, e2400)
        val fv = FvmapMath.parseTeCurveTable(s24Table).points
        val boot = SiliconMath.parseBootOpp(s24Opp, cpuDirs(e2400))
        val rep = SiliconMath.buildReport(emptyMap(), te, ect, fv, emptyMap(), rawAsv, emptyList(), boot, emptyMap(), e2400)

        assertEquals(listOf("CPUCL2", "CPUCL1H", "CPUCL1L", "CPUCL0", "G3D", "DSU", "MIF", "INT"), rep.domains.map { it.key })
        assertEquals(8, rep.asvTableVersion)
        assertEquals(37, rep.asbVersion)
        assertEquals(12, rep.groupCount)
        assertEquals(8 to 8, rep.groupCheck)
        assertEquals("V* (ASV v8)", rep.referenceTable)
        assertEquals(3207, rep.domains.first { it.key == "CPUCL2" }.maxMhz)
        assertEquals(1109, rep.domains.first { it.key == "G3D" }.maxMhz)
        // G3D at 1095 MHz: stock 712.5 mV vs VG3D ref 887.5 mV -> +175 mV margin!
        val g3d = rep.domains.first { it.key == "G3D" }
        assertEquals(4, g3d.measured.size)
        assertEquals(175_000, g3d.anchors.first().marginUv)
        assertTrue(rep.overallMarginMv!! > 100.0)
        assertTrue(rep.otherGroups.any { it.first == "NPU0" && it.second == 6 })
        listOf("CPUCL2", "CPUCL1H", "CPUCL1L", "CPUCL0", "G3D").forEach { k ->
            assertEquals(k, FvTrust.CLEAN, rep.domains.first { it.key == k }.check?.trust)
        }
        assertEquals("ASV v8 · CL3 G8 · G3D G8 · MIF G6", SiliconMath.compactSummary(rawAsv, e2400))
        // Exynos 2400 version 0 promotes to version 3 (asv_s5e9945.h).
        assertEquals(3, SiliconMath.decodeHeader(0x00052500L, AsvLayout.EXYNOS_2400).tableVersion)
    }

    @Test
    fun exynos1580DecodesBasePlusModifyAsvGroups() {
        // Construct A0..A3 per asv_s5e8855.h: base group + modify_group nibbles.
        // A0: big=5(0), mid=4(1), lit=3(2), g3d=6(3), mif=5(4), int=4(5), cam=3(6), npu=2(7)
        // A2: big_mod=1, mid_mod=2, lit_mod=0, g3d_mod=1, mif_mod=0, int_mod=1, cam_mod=0, npu_mod=1
        // A1: cp_cpu=3(0), cp=4(1), dsu=5(2), sci=6(3), sci_mod=1(4), dsu_mod=2(5), cp_mod=0(6), cp_cpu_mod=1(7)
        // A3: version=5, asb=12 (0x0c), asvg=2
        val rawAsv = """
            te_asv G CPUCL2 6
            te_asv G CPUCL1 6
            te_asv G CPUCL0 3
            te_asv G G3D 7
            te_asv G MIF 5
            te_asv G INT 5
            te_asv G DSU 7
            te_asv A 0x00 ret=0 val=0x23456345
            te_asv A 0x04 ret=0 val=0x10216543
            te_asv A 0x08 ret=0 val=0x10101021
            te_asv A 0x0c ret=0 val=0x00020c05
        """.trimIndent()
        val te = SiliconMath.parseTeAsv(rawAsv)
        val otp = SiliconMath.decodeOtpGroups(te.words, AsvLayout.EXYNOS_1580)
        assertEquals(6, otp["CPUCL2"])
        assertEquals(6, otp["CPUCL1"])
        assertEquals(3, otp["CPUCL0"])
        assertEquals(7, otp["G3D"])
        assertEquals(5, otp["MIF"])
        assertEquals(5, otp["INT"])
        assertEquals(7, otp["DSU"])
        assertEquals(7, otp["INTSCI"])
        assertEquals(4, otp["CP_CPU"])
        assertEquals(4, otp["CP"])
        assertEquals(3, otp["NPU"])
        val fv = FvmapMath.parseTeCurveTable(a56Table).points
        val boot = SiliconMath.parseBootOpp(a56Opp, cpuDirs(e1580))
        val rep = SiliconMath.buildReport(emptyMap(), te, null, fv, emptyMap(), rawAsv, emptyList(), boot, emptyMap(), e1580)
        assertEquals(5, rep.asvTableVersion)
        assertEquals(12, rep.asbVersion)
        assertEquals(7 to 7, rep.groupCheck)
        assertEquals("ASV v5 · CL2 G6 · G3D G7 · MIF G5", SiliconMath.compactSummary(rawAsv, e1580))
    }

    @Test
    fun exynos1580SiliconReportMatchesRealA56HardwareDump() {
        // Real SM-A566E (Exynos 1580) te_asv OTP + ECT V*/M* tables (ASV v4).
        val rawAsv = """
            te_asv G MIF 6
            te_asv G INT 6
            te_asv G CPUCL0 7
            te_asv G CPUCL1 7
            te_asv G CPUCL2 8
            te_asv G DSU 7
            te_asv G G3D 7
            te_asv A 0x00 ret=0 val=0x66667778
            te_asv A 0x04 ret=0 val=0x00006766
            te_asv A 0x08 ret=0 val=0x00000000
            te_asv A 0x0c ret=0 val=0x00000d84
        """.trimIndent()
        val a56Ect = """
            #GROUPS 12
            #T MCPUCL2
            4 0 720 2910 1056 720
            #T MG3D
            4 0 450 1300 450 450
            #T VCPUCL0
            4 1950 1700 1000 350 1075000 862500 693750 625000
            #T VCPUCL1
            4 2600 2400 1350 547 1143750 1043750 731250 631250
            #T VCPUCL2
            4 2910 2450 1350 720 1150000 1018750 731250 631250
            #T VG3D
            4 1300 1025 750 450 893750 750000 650000 562500
            #T VDSU
            4 1800 1500 864 270 1056250 862500 700000 625000
        """.trimIndent()
        val te = SiliconMath.parseTeAsv(rawAsv)
        val ect = SiliconMath.parseEctExtract(a56Ect, 4, e1580)
        val fv = FvmapMath.parseTeCurveTable(a56Table).points
        val boot = SiliconMath.parseBootOpp(a56Opp, cpuDirs(e1580))
        val rep = SiliconMath.buildReport(emptyMap(), te, ect, fv, emptyMap(), rawAsv, emptyList(), boot, emptyMap(), e1580)

        assertEquals(4, rep.asvTableVersion)
        assertEquals(13, rep.asbVersion)
        assertEquals(7 to 7, rep.groupCheck)
        assertEquals("V* (ASV v4)", rep.referenceTable)
        assertEquals(4, rep.measuredDomains.size)
        assertEquals(75.0, rep.domains.first { it.key == "G3D" }.meanMarginMv!!, 0.05)
        assertEquals(139.0625, rep.domains.first { it.key == "CPUCL2" }.meanMarginMv!!, 0.05)
        assertEquals(202.083, rep.domains.first { it.key == "CPUCL1" }.meanMarginMv!!, 0.05)
        assertEquals(168.75, rep.domains.first { it.key == "CPUCL0" }.meanMarginMv!!, 0.05)
        assertEquals(146.22, rep.overallMarginMv!!, 0.1)
        // DSU has ECT VDSU anchors (unexposed voltage); MIF/INT have no V* ECT reference table.
        assertEquals(4, rep.domains.first { it.key == "DSU" }.anchors.size)
        assertTrue(rep.domains.first { it.key == "MIF" }.anchors.isEmpty())
    }

    @Test
    fun gpuTimeComesFromEachChipsSource() {
        assertTrue(e2600.gpuTimeScript().contains("/sys/kernel/gpu/gpu_clock_stats"))
        assertTrue(e2600.gpuTimeScript().contains("echo \"GS "))
        assertTrue(e2400.gpuTimeScript().contains("/sys/class/devfreq/22200000.sgpu/interface/time_in_state"))
        assertTrue(e2400.gpuTimeScript().contains("echo \"GM "))
        assertTrue(e2400.gpuTimeScript().contains("/sys/kernel/gpu/gpu_busy"))
        assertTrue(e2400.gpuTimeScript().contains("echo \"GU "))
        // On A56 gpu_clock_stats is sgpu's time_in_state already in us (sgpu_devfreq_time_in_state_show).
        assertTrue(ChipProfiles.EXYNOS_1580.gpuTimeScript().contains("/sys/kernel/gpu/gpu_clock_stats"))
        ChipProfiles.ALL.forEach { ProbePolicy.assertSafeCommand(it.gpuTimeScript()) }
        // sgpu time_in_state in ms converts to us; gpu_clock_stats is already in us; GU captures active util %.
        val c = PowerMath.parseCounters("WALL=100.000000\nGM 545000 1234\nGM 252000 7\nGU 35\n")!!
        assertEquals(mapOf(545000 to 1_234_000L, 252000 to 7_000L), c.gpuTimeUs)
        assertEquals(35, c.gpuBusyPct)
        val s = PowerMath.parseCounters("WALL=100.000000\nGS 980000 555\n")!!
        assertEquals(mapOf(980000 to 555L), s.gpuTimeUs)
        assertNull(s.gpuBusyPct)
    }

    @Test
    fun powerCountersUseOnlyShellBuiltins() {
        ChipProfiles.ALL.forEach { p ->
            val plain = p.powerCountersScript()
            val withCur = p.powerCountersScript(withCur = true)
            ProbePolicy.assertSafeCommand(withCur)
            // Spawning a process per file skewed later reads relative to WALL.
            listOf("$(", "`", "awk", "sed ", "grep", "cat ", "tr ").forEach { bad ->
                assertFalse("${p.soc}: $bad", withCur.contains(bad))
            }
            assertFalse(plain.contains('§'))
            p.policies.forEach { pol -> assertTrue(plain.contains(pol)) }
            assertTrue(plain.startsWith("echo \"WALL=\$EPOCHREALTIME\""))
            assertTrue(plain.contains(p.gpuTimeScript()))
            assertFalse(plain.contains("echo \"CF "))
            assertTrue(withCur.contains("echo \"CF \$p \$f\"") && withCur.contains("echo \"GF \$g\""))
            assertTrue(withCur.endsWith("true"))
        }
    }

    @Test
    fun bootScriptFollowsTheChip() {
        val old = BootScript.curvaLigar("/data/adb/modules/exyvolt_gpu", e2600)
        assertTrue(old.contains("DF=/sys/class/devfreq/23400000.sgpu"))
        assertTrue(old.contains("while [ \$i -le 14 ]; do"))
        assertTrue(old.contains("echo 980000 > \$DF/max_freq; echo 980000 > \$DF/min_freq"))
        assertTrue(old.contains("/ 6250 ))"))
        val s24 = BootScript.curvaLigar("/data/adb/modules/exyvolt_gpu", e2400)
        assertTrue(s24.contains("DF=/sys/class/devfreq/22200000.sgpu"))
        assertTrue(s24.contains("while [ \$i -le 11 ]; do"))
        assertTrue(s24.contains("echo 1095000 > \$DF/max_freq"))
        listOf(old, s24).forEach {
            assertFalse(it.contains('§'))
            assertFalse(it.contains("\\b"))
            assertTrue(it.contains("insmod \$D/te_curve.ko || exit 1"))
            assertTrue(it.contains("!/^#/"))
            ProbePolicy.assertSafeCommand(it)
        }
    }

    @Test
    fun writeAllowlistOnlyHasThisChipsNodes() {
        val p = ProbePolicy.allowedWritePrefixes(e2400)
        assertTrue("/sys/class/devfreq/22200000.sgpu/" in p)
        assertTrue("/sys/devices/system/cpu/cpufreq/policy4/" in p)
        assertTrue("/sys/devices/system/cpu/cpufreq/policy7/" in p)
        assertFalse(p.any { it.contains("23400000") || it.endsWith("policy3/") || it.endsWith("policy6/") })
        val q = ProbePolicy.allowedWritePrefixes(e2600)
        assertTrue("/sys/class/devfreq/23400000.sgpu/" in q)
        assertTrue("/sys/devices/system/cpu/cpufreq/policy3/" in q && "/sys/devices/system/cpu/cpufreq/policy6/" in q)
        val a56 = ProbePolicy.allowedWritePrefixes(ChipProfiles.EXYNOS_1580)
        assertTrue("/sys/class/devfreq/10e00000.sgpu/" in a56)
        assertTrue("/sys/devices/system/cpu/cpufreq/policy4/" in a56 && "/sys/devices/system/cpu/cpufreq/policy7/" in a56)
        assertFalse(a56.any { it.contains("22200000") || it.contains("23400000") || it.endsWith("policy9/") })
        val a55 = ProbePolicy.allowedWritePrefixes(ChipProfiles.EXYNOS_1480)
        assertTrue("/sys/class/devfreq/10e00000.sgpu/" in a55)
        assertTrue("/sys/devices/system/cpu/cpufreq/policy0/" in a55 && "/sys/devices/system/cpu/cpufreq/policy4/" in a55)
        assertFalse(a55.any { it.contains("22200000") || it.contains("23400000") || it.endsWith("policy7/") || it.endsWith("policy9/") })
    }

    @Test
    fun exynos1480ProfileMatchesHardwareLogAndDecodesAsvAndRails() {
        val e1480 = ChipProfiles.EXYNOS_1480
        assertEquals(e1480, ChipProfiles.forSoc("S5E8845"))
        assertEquals(listOf("policy0", "policy4"), e1480.policies)
        assertEquals(13, e1480.gpuLevels)
        assertEquals(9, e1480.gpuFreqsKhz.size)
        assertTrue(e1480.batteryCurrentMa)
        assertEquals(GpuTimeSource.DEVFREQ_TIME_IN_STATE, e1480.gpuTime)

        val a55Table = File("src/test/resources/e1480/te_curve_table.txt").readText()
        val a55Opp = File("src/test/resources/e1480/boot_opp.txt").readText()
        val fv = FvmapMath.parseTeCurveTable(a55Table).points
        assertEquals(46, fv.size)
        val headers = a55Table.lineSequence()
            .filter { it.startsWith("H ") }
            .associate { ln ->
                val p = ln.split(' ')
                p[1] to Triple(
                    p[3].substringAfter('=').toInt(),
                    p[4].substringAfter('=').toInt(),
                    p[5].substringAfter("=0x").toInt(16)
                )
            }
        assertEquals(Triple(8, 13, 0xBC4), headers["G3D"])
        e1480.clusters.forEach { c ->
            assertEquals(c.domainName, Triple(c.domainId, c.numLevels, c.fvmapOffset), headers[c.domainName])
        }

        val boot = SiliconMath.parseBootOpp(a55Opp, cpuDirs(e1480))
        assertEquals(setOf("CPUCL0", "CPUCL1", "G3D", "MIF", "INT"), boot.keys)
        assertEquals(16, boot["CPUCL0"]?.size)
        assertEquals(24, boot["CPUCL1"]?.size)
        assertEquals(9, boot["G3D"]?.size)
        assertEquals(e1480.referenceG3d.map { it.first * 1000 to it.second }, boot["G3D"])
        for (dom in listOf("CPUCL0", "CPUCL1", "G3D")) {
            assertEquals(dom, FvTrust.CLEAN, SiliconMath.checkAgainstBoot(dom, fv, boot[dom]).trust)
        }

        // Real SM-A556E te_asv output from suporte-s5e8845-20261208-2101.txt.
        val rawAsv = """
            te_asv G MIF 5
            te_asv G INT 5
            te_asv G CPUCL0 6
            te_asv G CPUCL1 7
            te_asv G DSU 7
            te_asv G G3D 6
            te_asv A 0x00 ret=0 val=0x55556657
            te_asv A 0x04 ret=0 val=0x00005755
            te_asv A 0x08 ret=0 val=0x00000000
            te_asv A 0x0c ret=0 val=0x00000b83
        """.trimIndent()
        val te = SiliconMath.parseTeAsv(rawAsv)
        val otp = SiliconMath.decodeOtpGroups(te.words, AsvLayout.EXYNOS_1480)
        assertEquals(7, otp["CPUCL1"])
        assertEquals(6, otp["CPUCL0"])
        assertEquals(6, otp["G3D"])
        assertEquals(5, otp["MIF"])
        assertEquals(5, otp["INT"])
        assertEquals(7, otp["DSU"])
        assertEquals(5, otp["INTSCI"])
        assertEquals(5, otp["CP_CPU"])
        assertEquals(5, otp["CP"])
        assertEquals(5, otp["NPU"])
        assertEquals(5, otp["CAM"])
        assertEquals(null, otp["CPUCL2"])

        // Real SM-A556E VG3D / VCPUCL1 / MCPUCL1 ECT rows for ASV table version 3.
        val a55Ect = """
            #GROUPS 12
            #T VG3D
            3 1300 1025 750 450 887500 781250 706250 637500
            #T VCPUCL1
            3 2750 2350 1300 704 1150000 1031250 800000 725000
            #T MCPUCL1
            3 0 533 2750 960 533
        """.trimIndent()
        val ect = SiliconMath.parseEctExtract(a55Ect, 3, e1480)
        val rep = SiliconMath.buildReport(emptyMap(), te, ect, fv, emptyMap(), rawAsv, emptyList(), boot, emptyMap(), e1480)
        assertEquals(3, rep.asvTableVersion)
        assertEquals(11, rep.asbVersion)
        assertEquals(6 to 6, rep.groupCheck)
        assertEquals(2750, rep.domains.first { it.key == "CPUCL1" }.maxMhz)
        val g3d = rep.domains.first { it.key == "G3D" }
        assertEquals(4, g3d.measured.size)
        // G3D at 1300 MHz: stock 750 mV vs VG3D ref 887.5 mV -> +137.5 mV margin!
        assertEquals(137_500, g3d.anchors.first().marginUv)
        assertEquals(FvTrust.CLEAN, g3d.check?.trust)

        // Real SM-A556E te_rail output (7 rails at fvmap + 0x17E0, incl. VDD_G3D held by MIF minlock).
        val rails = RailParser.parse(listOf(
            "te_rail V VDD_MIF volt=130 id=0 dom=DVFS_MIF own=1",
            "te_rail V VDD_CAM volt=72 id=35 dom=IDLE_VOLT_ID own=1",
            "te_rail V VDD_G3D volt=93 id=0 dom=DVFS_MIF own=0",
            "te_rail V VDD_NPU volt=72 id=35 dom=IDLE_VOLT_ID own=1",
            "te_rail V VDD_CPUCL1 volt=100 id=27 dom=DVFS_CPUCL1 own=1",
            "te_rail V VDD_CPUCL0 volt=131 id=24 dom=DVFS_CPUCL0 own=1",
            "te_rail V VDD_INT volt=118 id=20 dom=DVFS_INTSCI own=1"
        ))
        assertEquals(7, rails.size)
        // When VDD_G3D is held by MIF minlock (own=0), gpuRailMv returns null rather than misreporting.
        assertNull(RailParser.gpuRailMv(rails))
        val railsOwnG3d = RailParser.parse(listOf("te_rail V VDD_G3D volt=120 id=28 dom=DVFS_IP_G3D own=1"))
        assertEquals(750.0, RailParser.gpuRailMv(railsOwnG3d)!!, 0.001)

        // Boot script adapts to 10e00000.sgpu and 13 levels (0..12).
        val bootSh = BootScript.curvaLigar("/data/adb/modules/exyvolt_gpu", e1480)
        assertTrue(bootSh.contains("DF=/sys/class/devfreq/10e00000.sgpu"))
        assertTrue(bootSh.contains("while [ \$i -le 12 ]; do"))
        assertTrue(bootSh.contains("echo 1300000 > \$DF/max_freq"))
        ProbePolicy.assertSafeCommand(bootSh)
    }

    @Test
    fun curvaTxtHasOnePointPerFvmapLevel() {
        val g3d = FvmapMath.parseTeCurveTable(s24Table).points.filter { it.domain == "G3D" }.sortedBy { it.index }
        val text = buildString {
            appendLine("# Curva G3D salva manualmente na aba Avançado")
            g3d.forEach { p -> appendLine("${p.index} ${p.rateKhz / 1000} ${p.origUv - 2 * HardwareSpec.STEP_UV}") }
        }
        val curva = FvmapMath.parseCurvaText(text, e2400.gpuLevels)
        assertEquals(12, curva.size)
        assertEquals(List(12) { -2 }, FvmapMath.computeCurveSteps(g3d, curva))
        // One chip's curve does not pass validation on another.
        assertEquals(
            "curva.txt: esperados 15 pontos (0..14), encontrados 12.",
            runCatching { FvmapMath.parseCurvaText(text, e2600.gpuLevels) }.exceptionOrNull()?.message
        )
    }
}
