package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Bundled .ko files must remain parseable by Auto-Adapt (ModuleEngine.parseElfModule), and each
 * bundle (assets/modules/<set>/) must accurately declare its KMI, chips, and modules.
 */
class BundledModulesTest {

    private val modulesRoot = File("src/main/assets/${ModuleEngine.ASSET_ROOT}")

    private val sets: List<File>
        get() = modulesRoot.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }

    private fun props(set: File): Map<String, String> =
        KmiMath.parseSetManifest(File(set, ModuleEngine.SET_MANIFEST).readText())

    /** Modules declared by the bundle (all modules if "modules=" is omitted). */
    private fun modulesOf(set: File): List<String> = KmiMath.manifestModules(props(set))

    private fun elf(set: File, mod: String) = ModuleEngine.parseElfModule(File(set, "$mod.ko").readBytes())

    private fun modinfoEntries(bytes: ByteArray): List<String> {
        // Same parsing as the kernel: NUL-separated "key=value" entries, skipping padding NULs.
        val text = String(bytes, Charsets.ISO_8859_1)
        val start = text.indexOf("license=")
        require(start >= 0) { "license= não encontrado" }
        return text.substring(start).split('\u0000').takeWhile { it.isEmpty() || it.contains('=') }.filter { it.isNotEmpty() }
    }

    @Test
    fun thereIsAtLeastOneSetAndNoLooseModules() {
        assertTrue("nenhum conjunto em $modulesRoot", sets.isNotEmpty())
        val loose = modulesRoot.listFiles { f -> f.isFile && f.name.endsWith(".ko") }.orEmpty()
        assertTrue("módulo fora de um conjunto: ${loose.map { it.name }}", loose.isEmpty())
    }

    @Test
    fun everySetDeclaresItsKmiChipsAndModules() {
        for (set in sets) {
            assertTrue("${set.name}: sem ${ModuleEngine.SET_MANIFEST}", File(set, ModuleEngine.SET_MANIFEST).exists())
            val p = props(set)
            assertTrue("${set.name}: socs vazio", KmiMath.manifestSocs(p).isNotEmpty())

            // The list in set.prop is authoritative: neither missing nor extra .ko files allowed.
            val declared = modulesOf(set)
            val present = set.listFiles { f -> f.name.endsWith(".ko") }.orEmpty().map { it.name.removeSuffix(".ko") }.toSet()
            assertEquals("${set.name}: .ko x modules=", declared.toSet(), present)
            p["modules"]?.let { raw ->
                assertEquals("${set.name}: nome desconhecido em modules=", raw.split(',').map { it.trim() }, declared)
            }

            val vermagics = declared.map { elf(set, it).vermagic }.toSet()
            assertEquals("${set.name}: módulos de builds diferentes", 1, vermagics.size)
            val kmi = KmiMath.parse(vermagics.single())
            assertNotNull("${set.name}: vermagic ilegível", kmi)
            assertEquals("${set.name}: kmi do set.prop", kmi!!.branch, p["kmi"])
            assertNotNull("${set.name}: vermagic sem geração KMI", kmi.generation)
        }
    }

    @Test
    fun allBundledModulesParseWithElfReader() {
        for (set in sets) for (mod in modulesOf(set)) {
            val info = elf(set, mod)
            assertTrue("${set.name}/$mod: vermagic ausente", info.vermagic.isNotBlank())
            assertTrue("${set.name}/$mod: struct module ausente", info.thisModuleSize > 0)
            assertTrue("${set.name}/$mod: __versions vazio", info.symbols.isNotEmpty())
            assertTrue("${set.name}/$mod: sem module_layout na __versions", "module_layout" in info.symbols)
            assertTrue("${set.name}/$mod: sem espaço para o vermagic", info.vermagicSlotBytes >= info.vermagic.length)
            // Every symbol with a CRC is also an import in .symtab (module_layout is just the layout check).
            assertTrue("${set.name}/$mod: .symtab sem imports", info.imports.isNotEmpty())
            val versionedNotImported = info.symbols.keys - info.imports - "module_layout"
            assertTrue("${set.name}/$mod: __versions fora da .symtab: $versionedNotImported", versionedNotImported.isEmpty())
        }
    }

    @Test
    fun importsWithoutCrcAreListed() {
        // Symbols from vendor boot modules and kprobes have no CRC in __versions; kallsyms and the
        // support log still need to see them.
        val set = sets.first { it.name == "android16-6.12" }
        val gguard = elf(set, "te_gguard")
        listOf("get_fvmap_base", "get_esca_dump_addr", "cal_dfs_set_rate", "register_kprobe").forEach {
            assertTrue("te_gguard deveria importar $it", it in gguard.allImports)
            assertTrue("$it não deveria ter CRC na __versions", it !in gguard.symbols)
        }
        assertTrue("module_layout" in gguard.allImports)
    }

    @Test
    fun exynos2600SetStaysComplete() {
        val set = sets.first { it.name == "android16-6.12" }
        val p = props(set)
        assertEquals(setOf("s5e9965"), KmiMath.manifestSocs(p))
        assertEquals(KmiMath.KNOWN_MODULES, modulesOf(set))
        assertEquals(null, KmiMath.manifestStage(p))
    }

    @Test
    fun exynos2400SetIsReleasedAndMatchesTheGkiKmi() {
        val set = sets.first { it.name == "android14-6.1" }
        val p = props(set)
        assertEquals(setOf("s5e9945"), KmiMath.manifestSocs(p))
        assertEquals(listOf("te_asv", "te_curve", "te_gguard", "te_rail"), modulesOf(set))
        val info = KmiMath.ModuleSetInfo(set.name, elf(set, "te_asv").vermagic, KmiMath.manifestSocs(p), modulesOf(set), KmiMath.manifestStage(p))
        // Released after the S24+ validation log (modules accepted, matching CRCs, fvmap verified against ECT).
        assertFalse("o conjunto do 2400 saiu da validação", info.validationOnly)
        assertEquals(null, KmiMath.manifestStage(p))

        for (mod in modulesOf(set)) {
            val e = elf(set, mod)
            // Official S24+ cfg80211.ko vermagic (first support log), exact build.
            assertEquals("$mod: vermagic", "6.1.162-android14-11 SMP preempt mod_unload modversions aarch64", e.vermagic)
            // android14-6.1 GKI struct module: bytesize 1088 in android/abi_gki_aarch64.stg.
            assertEquals("$mod: struct module", 0x440, e.thisModuleSize)
            // KMI CRCs from abi_gki_aarch64.stg, not from a local build.
            assertEquals("$mod: CRC de module_layout", 0xea759d7fL, e.symbols["module_layout"]!! and 0xffffffffL)
            e.symbols["_printk"]?.let { assertEquals("$mod: CRC de _printk", 0x92997ed8L, it and 0xffffffffL) }
            // Vendor boot module symbols have no CRC: the kernel only checks that they exist.
            listOf("get_fvmap_base", "cal_dfs_set_rate", "cal_dfs_cached_get_rate", "cal_asv_get_grp").forEach { s ->
                assertTrue("$mod: $s não deveria ter CRC", s !in e.symbols)
            }
            assertTrue("$mod: o 2400 não exporta get_esca_*", e.allImports.none { it.startsWith("get_esca_") })
        }
        assertTrue("register_kprobe" in elf(set, "te_gguard").symbols)
        assertTrue("get_fvmap_base" in elf(set, "te_curve").allImports)
        assertTrue("cal_asv_get_grp" in elf(set, "te_asv").allImports)
        // 2400 te_rail only reads fvmap (acpm_idle_data: requested voltage per rail), no memory mapping.
        val rail = elf(set, "te_rail")
        assertTrue("get_fvmap_base" in rail.allImports)
        assertTrue("te_rail do 2400 não mapeia memória", rail.allImports.none { it.startsWith("ioremap") })
    }

    @Test
    fun exynos1580SetIsReleasedAndMatchesTheGkiKmi() {
        val set = sets.first { it.name == "android15-6.6" }
        val p = props(set)
        assertEquals(setOf("s5e8855"), KmiMath.manifestSocs(p))
        assertEquals(listOf("te_asv", "te_curve", "te_gguard", "te_rail"), modulesOf(set))
        val info = KmiMath.ModuleSetInfo(set.name, elf(set, "te_asv").vermagic, KmiMath.manifestSocs(p), modulesOf(set), KmiMath.manifestStage(p))
        // Released after the A56 validation log (modules accepted, matching CRCs, fvmap verified against ECT and boot OPP).
        assertFalse("o conjunto do 1580 saiu da validação", info.validationOnly)
        assertEquals(null, KmiMath.manifestStage(p))

        for (mod in modulesOf(set)) {
            val e = elf(set, mod)
            // Official A56 cfg80211.ko vermagic (first support log), exact build.
            assertEquals("$mod: vermagic", "6.6.127-android15-8-abA566EXXUEDZJ1-4k SMP preempt mod_unload modversions aarch64", e.vermagic)
            // android15-6.6 GKI struct module: bytesize 1536 in android/abi_gki_aarch64.stg.
            assertEquals("$mod: struct module", 0x600, e.thisModuleSize)
            assertEquals("$mod: CRC de module_layout", 0x4e276f37L, e.symbols["module_layout"]!! and 0xffffffffL)
            e.symbols["_printk"]?.let { assertEquals("$mod: CRC de _printk", 0x92997ed8L, it and 0xffffffffL) }
            listOf("get_fvmap_base", "cal_dfs_set_rate", "cal_dfs_cached_get_rate", "cal_asv_get_grp").forEach { s ->
                assertTrue("$mod: $s não deveria ter CRC", s !in e.symbols)
            }
        }
        assertTrue("register_kprobe" in elf(set, "te_gguard").symbols)
        assertTrue("get_fvmap_base" in elf(set, "te_curve").allImports)
        assertTrue("cal_asv_get_grp" in elf(set, "te_asv").allImports)
        // 1580 te_rail reads the regulator table in SRAM already mapped by ESCA, without ioremap.
        val rail = elf(set, "te_rail")
        listOf("get_fvmap_base", "get_esca_dump_addr").forEach { s ->
            assertTrue("te_rail deveria importar $s", s in rail.allImports)
            assertTrue("te_rail: $s não deveria ter CRC", s !in rail.symbols)
        }
        assertTrue("te_rail do 1580 não mapeia memória", rail.allImports.none { it.startsWith("ioremap") })
        // 1580 te_asv only reads groups and the ASV table: no ioremap on the chip ID block.
        assertTrue("ioremap_prot" !in elf(set, "te_asv").allImports)
    }

    @Test
    fun exynos1480SetIsReleasedAndMatchesTheGkiKmi() {
        val set = sets.first { it.name == "android14-6.1-s5e8845" }
        val p = props(set)
        assertEquals(setOf("s5e8845"), KmiMath.manifestSocs(p))
        assertEquals(listOf("te_asv", "te_curve", "te_gguard", "te_rail"), modulesOf(set))
        val info = KmiMath.ModuleSetInfo(set.name, elf(set, "te_asv").vermagic, KmiMath.manifestSocs(p), modulesOf(set), KmiMath.manifestStage(p))
        // Released after SM-A556E validation log (4/4 modules accepted, 11/11 CRCs, 46/46 fvmap points, 6/6 ASV, 7/7 rails).
        assertFalse("o conjunto do 1480 saiu da validação", info.validationOnly)
        assertEquals(null, KmiMath.manifestStage(p))

        for (mod in modulesOf(set)) {
            val e = elf(set, mod)
            // Official A55 cfg80211.ko vermagic (SM-A556E support log), exact build.
            assertEquals("$mod: vermagic", "6.1.162-android14-11 SMP preempt mod_unload modversions aarch64", e.vermagic)
            // android14-6.1 GKI struct module: bytesize 1088 in android/abi_gki_aarch64.stg.
            assertEquals("$mod: struct module", 0x440, e.thisModuleSize)
            assertEquals("$mod: CRC de module_layout", 0xea759d7fL, e.symbols["module_layout"]!! and 0xffffffffL)
            e.symbols["_printk"]?.let { assertEquals("$mod: CRC de _printk", 0x92997ed8L, it and 0xffffffffL) }
            listOf("get_fvmap_base", "cal_dfs_set_rate", "cal_dfs_cached_get_rate", "cal_asv_get_grp").forEach { s ->
                assertTrue("$mod: $s não deveria ter CRC", s !in e.symbols)
            }
        }
        assertTrue("register_kprobe" in elf(set, "te_gguard").symbols)
        assertTrue("get_fvmap_base" in elf(set, "te_curve").allImports)
        assertTrue("cal_asv_get_grp" in elf(set, "te_asv").allImports)
        // 1480 te_rail reads acpm_idle_data at fvmap + 0x17E0 without ioremap.
        val rail = elf(set, "te_rail")
        assertTrue("get_fvmap_base" in rail.allImports)
        assertTrue("te_rail do 1480 não mapeia memória", rail.allImports.none { it.startsWith("ioremap") })
        // 1480 te_asv only reads groups and the ASV table via SMC: no ioremap on the chip ID block.
        assertTrue("ioremap_prot" !in elf(set, "te_asv").allImports)
    }

    @Test
    fun modinfoEntriesAreWellFormed() {
        for (set in sets) for (mod in modulesOf(set)) {
            val entries = modinfoEntries(File(set, "$mod.ko").readBytes())
            val keys = entries.map { it.substringBefore('=') }
            assertTrue("${set.name}/$mod: $keys", keys.containsAll(listOf("license", "description", "name", "vermagic")))
            assertEquals("${set.name}/$mod: name", "name=$mod", entries.first { it.startsWith("name=") })
        }
    }
}
