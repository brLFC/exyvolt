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
        assertFalse(e1580.siliconDecode)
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
        assertNull(rep.asvTableVersion)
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
        assertNull(ChipProfiles.forSoc(null))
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
        assertFalse(e2400.siliconDecode)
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
    fun exynos2400SiliconReportUsesKernelGroupsAndSkipsThe2600Decoders() {
        val te = SiliconMath.parseTeAsv(
            listOf("MIF 6", "INT 7", "CPUCL0 6", "CPUCL1L 7", "CPUCL1H 6", "CPUCL2 8", "DSU 7", "G3D 8").joinToString("\n") { "te_asv G $it" } +
                "\nte_asv A 0x0c ret=0 val=0x00052588"
        )
        val fv = FvmapMath.parseTeCurveTable(s24Table).points
        val boot = SiliconMath.parseBootOpp(s24Opp, cpuDirs(e2400))
        val rep = SiliconMath.buildReport(emptyMap(), te, null, fv, emptyMap(), "", emptyList(), boot, emptyMap(), e2400)
        assertEquals(listOf("CPUCL2", "CPUCL1H", "CPUCL1L", "CPUCL0", "G3D", "DSU", "MIF", "INT"), rep.domains.map { it.key })
        assertEquals(8, rep.domains.first { it.key == "CPUCL2" }.group)
        assertEquals(6, rep.domains.first { it.key == "MIF" }.group)
        // Word 3 would be the ASV version on 2600; on 2400 the layout is unmapped and nothing is decoded.
        assertNull(rep.asvTableVersion)
        assertNull(rep.groupCheck)
        listOf("CPUCL2", "CPUCL1H", "CPUCL1L", "CPUCL0", "G3D").forEach { k ->
            assertEquals(k, FvTrust.CLEAN, rep.domains.first { it.key == k }.check?.trust)
        }
        assertEquals("CL3 G8 · G3D G8 · MIF G6", SiliconMath.compactSummary(te.groups.entries.joinToString("\n") { "G ${it.key} ${it.value}" }, e2400))
    }

    @Test
    fun gpuTimeComesFromEachChipsSource() {
        assertTrue(e2600.gpuTimeScript().contains("/sys/kernel/gpu/gpu_clock_stats"))
        assertTrue(e2600.gpuTimeScript().contains("echo \"GS "))
        assertTrue(e2400.gpuTimeScript().contains("/sys/class/devfreq/22200000.sgpu/interface/time_in_state"))
        assertTrue(e2400.gpuTimeScript().contains("echo \"GM "))
        // On A56 gpu_clock_stats is sgpu's time_in_state already in us (sgpu_devfreq_time_in_state_show).
        assertTrue(ChipProfiles.EXYNOS_1580.gpuTimeScript().contains("/sys/kernel/gpu/gpu_clock_stats"))
        ChipProfiles.ALL.forEach { ProbePolicy.assertSafeCommand(it.gpuTimeScript()) }
        // sgpu time_in_state in ms converts to us; gpu_clock_stats is already in us.
        val c = PowerMath.parseCounters("WALL=100.000000\nGM 545000 1234\nGM 252000 7\n")!!
        assertEquals(mapOf(545000 to 1_234_000L, 252000 to 7_000L), c.gpuTimeUs)
        val s = PowerMath.parseCounters("WALL=100.000000\nGS 980000 555\n")!!
        assertEquals(mapOf(980000 to 555L), s.gpuTimeUs)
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
