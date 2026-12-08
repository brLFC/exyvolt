package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KmiMathTest {

    private val running = "6.12.69-android16-6-p888a996-abogkiS947BXXS6BZK1-4k"
    private val builtVermagic = "6.12.69-android16-6-p846a4c5-abogkiS947BXXS4BZIG-4k SMP preempt mod_unload modversions aarch64"
    private val flags = "SMP preempt mod_unload modversions aarch64"

    @Test
    fun parsesGkiReleaseAndVermagic() {
        val k = KmiMath.parse(running)!!
        assertEquals(6, k.major)
        assertEquals(12, k.minor)
        assertEquals(69, k.sublevel)
        assertEquals(16, k.androidRelease)
        assertEquals(6, k.generation)
        assertEquals("4k", k.pageSize)
        assertEquals("android16-6.12", k.branch)
        assertEquals(k, KmiMath.parse("vermagic=$running $flags"))
    }

    @Test
    fun parsesOtherFamilyKernels() {
        val k66 = KmiMath.parse("6.6.66-android15-8-g1234abcd-4k")!!
        assertEquals("android15-6.6", k66.branch)
        assertEquals(8, k66.generation)
        val k510 = KmiMath.parse("5.10.198-android12-9-27940245")!!
        assertEquals("android12-5.10", k510.branch)
        assertNull(k510.pageSize)
        val plain = KmiMath.parse("6.1.0")!!
        assertNull(plain.androidRelease)
        assertEquals("6.1", plain.branch)
        assertNull(KmiMath.parse("unknown"))
        assertNull(KmiMath.parse(""))
    }

    @Test
    fun otaInsideTheSameKmiIsCompatible() {
        val built = KmiMath.parse(builtVermagic)!!
        assertTrue(built.sameKmi(KmiMath.parse(running)!!))
        // Newer sublevel (OTA) remains within the same KMI.
        assertTrue(built.sameKmi(KmiMath.parse("6.12.81-android16-6-gabcdef-4k")!!))
        assertFalse(built.sameKmi(KmiMath.parse("6.12.69-android16-7-gabcdef-4k")!!))
        assertFalse(built.sameKmi(KmiMath.parse("6.12.69-android17-6-gabcdef-4k")!!))
        assertFalse(built.sameKmi(KmiMath.parse("6.12.69-android16-6-gabcdef-16k")!!))
        assertFalse(built.sameKmi(KmiMath.parse("6.6.66-android15-8-gabcdef-4k")!!))
    }

    @Test
    fun abiProblemsAcceptTheDeviceAndRefuseOtherKernels() {
        val ok = KmiMath.abiProblems(builtVermagic, 0x640, KmiMath.parse(running), "$running $flags", 0x640)
        assertTrue(ok.toString(), ok.isEmpty())

        val k66 = KmiMath.abiProblems(builtVermagic, 0x640, KmiMath.parse("6.6.66-android15-8-g1-4k"), null, null)
        assertEquals(1, k66.size)
        assertTrue(k66.single(), k66.single().contains("não atravessa versões de kernel"))

        val gen = KmiMath.abiProblems(builtVermagic, 0x640, KmiMath.parse("6.12.69-android16-7-g1-4k"), null, null)
        assertTrue(gen.single(), gen.single().contains("geração KMI"))

        val layout = KmiMath.abiProblems(builtVermagic, 0x640, KmiMath.parse(running), "$running $flags", 0x680)
        assertTrue(layout.single(), layout.single().contains("struct module"))

        val opts = KmiMath.abiProblems(builtVermagic, 0x640, KmiMath.parse(running), "$running SMP mod_unload modversions aarch64", 0x640)
        assertTrue(opts.single(), opts.single().contains("opções do kernel"))

        assertEquals(listOf("versão do kernel em uso ilegível"), KmiMath.abiProblems(builtVermagic, 0x640, null, null, null))
    }

    @Test
    fun vermagicFlagsSkipTheVersion() {
        assertEquals(flags, KmiMath.vermagicFlags(builtVermagic))
        assertEquals("", KmiMath.vermagicFlags("6.12.69"))
    }

    @Test
    fun modeCountsAgreement() {
        assertEquals(0x640 to 3, KmiMath.mode(listOf(0x640, 0x680, 0x640, 0x640)))
        assertNull(KmiMath.mode(emptyList<Int>()))
    }

    private val kallsyms = """
        0000000000000000 r __ksymtab__printk
        0000000000000000 r __ksymtab_get_fvmap_base	[exynos_esca]
        0000000000000000 r __ksymtab_get_fvmap_base_extra	[exynos_esca]
        0000000000000000 r __ksymtab_cal_asv_get_grp	[cmupmucal]
        0000000000000000 r __ksymtab_register_kprobe
        0000000000000000 T get_fvmap_base	[exynos_esca]
    """.trimIndent()

    @Test
    fun ksymtabLinesTellWhoExports() {
        val wanted = setOf("_printk", "get_fvmap_base", "cal_asv_get_grp", "register_kprobe", "gone_symbol")
        val ex = KmiMath.parseKsymtabExports(kallsyms, wanted)
        assertEquals(mapOf("_printk" to "", "get_fvmap_base" to "exynos_esca", "cal_asv_get_grp" to "cmupmucal", "register_kprobe" to ""), ex)
    }

    @Test
    fun symbolsAreClassifiedByCrcOrigin() {
        val needed = listOf("_printk", "get_fvmap_base", "cal_asv_get_grp", "register_kprobe", "gone_symbol")
        val ex = KmiMath.parseKsymtabExports(kallsyms, needed.toSet())
        val st = KmiMath.classifySymbols(needed, harvested = setOf("_printk", "cal_asv_get_grp"), exports = ex, sameKmi = true)
            .associateBy { it.name }
        assertEquals(KmiMath.CrcSource.DEVICE, st.getValue("_printk").source)
        assertEquals(KmiMath.CrcSource.DEVICE, st.getValue("cal_asv_get_grp").source)
        assertEquals(KmiMath.CrcSource.KMI_FROZEN, st.getValue("register_kprobe").source)
        assertEquals(KmiMath.CrcSource.KERNEL_CHECKED, st.getValue("get_fvmap_base").source)
        assertEquals("exynos_esca", st.getValue("get_fvmap_base").exporter)
        assertEquals(KmiMath.CrcSource.NOT_EXPORTED, st.getValue("gone_symbol").source)

        // Outside the same KMI, GKI CRCs no longer apply; without kallsyms absence cannot be asserted.
        val otherKmi = KmiMath.classifySymbols(needed, setOf("_printk"), ex, sameKmi = false).associateBy { it.name }
        assertEquals(KmiMath.CrcSource.KERNEL_CHECKED, otherKmi.getValue("register_kprobe").source)
        val blind = KmiMath.classifySymbols(needed, setOf("_printk"), exports = null, sameKmi = true).associateBy { it.name }
        assertEquals(KmiMath.CrcSource.KERNEL_CHECKED, blind.getValue("gone_symbol").source)
        assertNull(blind.getValue("gone_symbol").exporter)
    }

    @Test
    fun importsWithoutCrcOnlyNeedToExist() {
        val withCrc = listOf("_printk")
        val noCrc = listOf("_printk", "get_fvmap_base", "gone_symbol")
        val ex = KmiMath.parseKsymtabExports(kallsyms, (withCrc + noCrc).toSet())
        val st = KmiMath.classifySymbols(withCrc, setOf("_printk"), ex, sameKmi = true, unversioned = noCrc).associateBy { it.name }
        assertEquals(3, st.size)
        assertEquals(KmiMath.CrcSource.DEVICE, st.getValue("_printk").source)
        assertTrue(st.getValue("_printk").versioned)
        assertEquals(KmiMath.CrcSource.NO_CRC, st.getValue("get_fvmap_base").source)
        assertEquals("exynos_esca", st.getValue("get_fvmap_base").exporter)
        assertFalse(st.getValue("get_fvmap_base").versioned)
        // Missing in the kernel still shows as NOT_EXPORTED, with or without CRC.
        assertEquals(KmiMath.CrcSource.NOT_EXPORTED, st.getValue("gone_symbol").source)
    }

    private val s26Set = KmiMath.ModuleSetInfo("android16-6.12", builtVermagic, setOf("s5e9965"))

    @Test
    fun moduleSetNeedsTheChipAndTheKmi() {
        val ready = KmiMath.chooseModuleSet(listOf(s26Set), KmiMath.parse(running), "S5E9965")
        assertEquals(KmiMath.SetChoice.Ready(s26Set), ready)

        val otherChip = KmiMath.chooseModuleSet(listOf(s26Set), KmiMath.parse("6.12.69-android16-6-g1-4k"), "s5e9955")
        assertTrue(otherChip is KmiMath.SetChoice.Unsupported)
        assertTrue((otherChip as KmiMath.SetChoice.Unsupported).reason.contains("Exynos 2500 (s5e9955)"))

        val otherKernel = KmiMath.chooseModuleSet(listOf(s26Set), KmiMath.parse("6.12.69-android16-7-g1-4k"), "s5e9965")
        assertTrue((otherKernel as KmiMath.SetChoice.Unsupported).reason.contains("compilar os módulos"))

        assertTrue(KmiMath.chooseModuleSet(emptyList(), KmiMath.parse(running), "s5e9965") is KmiMath.SetChoice.Unsupported)
        assertTrue(KmiMath.chooseModuleSet(listOf(s26Set), KmiMath.parse(running), null) is KmiMath.SetChoice.Unsupported)
    }

    @Test
    fun aSecondSetForAnotherKernelIsPicked() {
        val flip7 = KmiMath.ModuleSetInfo("android15-6.6", "6.6.66-android15-8-g1-4k $flags", setOf("s5e9955"))
        val choice = KmiMath.chooseModuleSet(listOf(s26Set, flip7), KmiMath.parse("6.6.70-android15-8-g2-4k"), "s5e9955")
        assertEquals(KmiMath.SetChoice.Ready(flip7), choice)
    }

    private val s24Set = KmiMath.ModuleSetInfo(
        "android14-6.1", "6.1.162-android14-11 $flags", setOf("s5e9945"),
        listOf("te_asv", "te_curve", "te_gguard"), KmiMath.STAGE_VALIDATION
    )

    @Test
    fun exynos2400SetIsPickedOnlyOnTheS24Kernel() {
        val sets = listOf(s24Set, s26Set)
        // S24+ uname (support log): no page-size suffix or hash.
        assertEquals(KmiMath.SetChoice.Ready(s24Set), KmiMath.chooseModuleSet(sets, KmiMath.parse("6.1.162-android14-11"), "s5e9945"))
        assertTrue(s24Set.validationOnly)
        assertFalse(s26Set.validationOnly)
        // S26+ stays on its own bundle: a bundle never runs on another chip.
        assertEquals(KmiMath.SetChoice.Ready(s26Set), KmiMath.chooseModuleSet(sets, KmiMath.parse(running), "s5e9965"))
        assertTrue(KmiMath.chooseModuleSet(listOf(s24Set), KmiMath.parse(running), "s5e9965") is KmiMath.SetChoice.Unsupported)
        // A 2400 on a different branch or KMI generation does not pick the android14-6.1 bundle.
        assertTrue(KmiMath.chooseModuleSet(sets, KmiMath.parse("6.6.50-android15-8-g1-4k"), "s5e9945") is KmiMath.SetChoice.Unsupported)
        assertTrue(KmiMath.chooseModuleSet(sets, KmiMath.parse("6.1.170-android14-12"), "s5e9945") is KmiMath.SetChoice.Unsupported)
        // Another sublevel of the same GKI (firmware update) remains within the same KMI.
        assertEquals(KmiMath.SetChoice.Ready(s24Set), KmiMath.chooseModuleSet(sets, KmiMath.parse("6.1.170-android14-11"), "s5e9945"))
    }

    @Test
    fun setManifestModulesAndStage() {
        val p = KmiMath.parseSetManifest("modules = te_asv, te_curve ,te_foo, te_asv\nstage=Validacao\n")
        assertEquals(listOf("te_asv", "te_curve"), KmiMath.manifestModules(p))
        assertEquals(KmiMath.STAGE_VALIDATION, KmiMath.manifestStage(p))
        val none = KmiMath.parseSetManifest("kmi=android16-6.12\nsocs=s5e9965\n")
        assertEquals(KmiMath.KNOWN_MODULES, KmiMath.manifestModules(none))
        assertNull(KmiMath.manifestStage(none))
        // Only unknown names = invalid list: fall back to defaults.
        assertEquals(KmiMath.KNOWN_MODULES, KmiMath.manifestModules(KmiMath.parseSetManifest("modules=te_foo\n")))
    }

    @Test
    fun crcMismatchesCompareLow32BitsOfKnownSymbols() {
        val built = mapOf("module_layout" to 0xea759d7fL, "_printk" to 0x92997ed8L, "msleep" to 0xf9a482f9L)
        // msleep was not found in vendor modules: excluded from comparison.
        val device = mapOf("module_layout" to (0xea759d7fL or (1L shl 40)), "_printk" to 0x12345678L)
        assertEquals(listOf("_printk"), KmiMath.crcMismatches(built, device))
        assertEquals(emptyList<String>(), KmiMath.crcMismatches(built, emptyMap()))
    }

    @Test
    fun manifestParsing() {
        val props = KmiMath.parseSetManifest("# comentário\nkmi=android16-6.12\nsocs = s5e9965, S5E9955 \n\nlixo\n")
        assertEquals("android16-6.12", props["kmi"])
        assertEquals(setOf("s5e9965", "s5e9955"), KmiMath.manifestSocs(props))
    }

    @Test
    fun insmodFailuresAreTranslated() {
        val crc = "insmod: failed to load te_curve.ko: Exec format error\n[ 12.3] te_curve: disagrees about version of symbol get_fvmap_base"
        assertTrue(KmiMath.explainInsmodFailure("te_curve", crc).contains("CRC de get_fvmap_base"))
        val unknown = "insmod: failed: No such file or directory\n[ 1.0] te_rail: Unknown symbol get_esca_dump_addr (err -2)"
        assertTrue(KmiMath.explainInsmodFailure("te_rail", unknown).contains("não exporta get_esca_dump_addr"))
        assertTrue(KmiMath.explainInsmodFailure("te_asv", "te_asv: version magic 'x' should be 'y'").contains("vermagic"))
        assertTrue(KmiMath.explainInsmodFailure("te_gguard", "insmod: failed to load: File exists").contains("já estava carregado"))
        assertEquals("Falha ao carregar o te_rail: erro qualquer", KmiMath.explainInsmodFailure("te_rail", "\nerro qualquer\n"))
    }

    @Test
    fun chipNames() {
        assertEquals("Exynos 2600 (s5e9965)", ExynosChips.label("S5E9965"))
        assertEquals("Exynos 1580 (s5e8855)", ExynosChips.label("s5e8855"))
        assertEquals("s5e8835", ExynosChips.label("s5e8835"))
        assertEquals("chip desconhecido", ExynosChips.label(null))
    }
}
