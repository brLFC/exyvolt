package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SupportLogTest {

    @Test
    fun appSectionCarriesValidationSetCrcCheckAndModuleOutputs() {
        val set = KmiMath.ModuleSetInfo(
            "android14-6.1", "6.1.162-android14-11 SMP preempt mod_unload modversions aarch64", setOf("s5e9945"),
            listOf("te_asv", "te_curve", "te_gguard"), KmiMath.STAGE_VALIDATION
        )
        val report = AdaptReport(
            kernelRelease = "6.1.162-android14-11",
            kmi = KmiMath.parse("6.1.162-android14-11"),
            soc = "s5e9945",
            moduleSet = set,
            unsupportedReason = null,
            abi = null,
            symbols = emptyList(),
            modules = set.modules.map { ModuleAdaptResult(it, ready = true) },
            elapsedMs = 1200,
            crcCompared = 18,
            crcMismatches = listOf("register_kprobe")
        )
        val curve = ModuleOutput.parse(
            "@@P table\nS ok 0 pontos gravados\nH G3D idx=13 id=13 lv=12 ov=0x1a2c ok\nP G3D 0 1109000 893750 893750\n@@K\nte_curve: ok 0 pontos gravados\n"
        )
        val tests = listOf(
            KernelRepository.KernelModuleTest("te_asv", KernelRepository.KernelModuleTest.Status.ACCEPTED, "loaded and unloaded",
                kmsg = listOf("te_asv G MIF 3")),
            KernelRepository.KernelModuleTest("te_curve", KernelRepository.KernelModuleTest.Status.ACCEPTED, "loaded and unloaded",
                curve.params, curve.kmsg)
        )
        val text = SupportLog.appSection("0.0.6-alpha", 12, "2026-12-06 19:00", "s5e9945", "6.1.162-android14-11", report, tests)

        assertTrue(text, text.contains("module set: android14-6.1 (chips s5e9945) · te_asv te_curve te_gguard · in validation (read-only)"))
        assertTrue(text, text.contains("Build × device CRCs: 17 equal, 1 different (register_kprobe)"))
        assertTrue(text, text.contains("accepted te_asv: loaded and unloaded · 1 ASV groups read"))
        assertTrue(text, text.contains("accepted te_curve: loaded and unloaded · voltage table verified by the module: 1 points in 1 domains"))
        assertTrue(text, text.contains("    [table]\n    S ok 0 pontos gravados\n    H G3D idx=13"))
        assertTrue(text, text.contains("    [kernel log]\n    te_curve: ok 0 pontos gravados"))
        // App section goes through the same sanitizer as the rest of the log.
        assertEquals(SupportLog.sanitize(text), text)
    }

    @Test
    fun sanitizeRemovesIdentifiers() {
        val raw = """
            ro.serialno=R5CX123ABC
            androidboot.serialno=R5CX123ABC
            imei: 356938035643809
            unique_id = 0x1234abcd
            wlan0 mac 02:00:5e:10:00:fa
            numero 356938035643809 solto
            ro.product.model=SM-S947B
        """.trimIndent()
        val out = SupportLog.sanitize(raw)
        assertFalse(out.contains("R5CX123ABC"))
        assertFalse(out.contains("356938035643809"))
        assertFalse(out.contains("0x1234abcd"))
        assertFalse(out.contains("02:00:5e:10:00:fa"))
        // Fields required for support remain intact.
        assertTrue(out.contains("ro.product.model=SM-S947B"))
    }

    @Test
    fun appSectionWithoutReportSaysModulesWereAlreadyAdapted() {
        fun section(adapted: Int, total: Int) =
            SupportLog.appSection("0.0.8-beta", 10, "2026-12-29 19:19", "s5e9965", "6.12.69-android16-6", null, null, adapted, total)
        assertTrue(section(4, 4).contains("Auto-Adapt: not run this session (4/4 modules already adapted)\n"))
        assertTrue(section(0, 0).contains("Auto-Adapt: not run this session\n"))
    }

    @Test
    fun assembleListsEverySymbolAsFoundOrMissing() {
        val device = """
            ## PROPERTIES
            ro.product.model=SM-S947B

            ## EXYVOLT MODULE SYMBOLS
            K get_fvmap_base exynos_esca
            K register_kprobe vmlinux

            ## CPUFREQ
            policy0: cpus=0 1 2
        """.trimIndent()
        val out = SupportLog.assemble("# header\n", device, listOf("register_kprobe", "get_fvmap_base", "cal_dfs_set_rate"))
        assertTrue(out.contains("✓ get_fvmap_base [exynos_esca]"))
        assertTrue(out.contains("✓ register_kprobe [vmlinux]"))
        assertTrue(out.contains("✗ cal_dfs_set_rate (not exported)"))
        // Raw "K ..." lines are stripped; formatted list is inserted right under the section heading.
        assertFalse(out.lines().any { it.startsWith("K ") })
        val lines = out.lines()
        val title = lines.indexOf("## EXYVOLT MODULE SYMBOLS")
        assertEquals("✗ cal_dfs_set_rate (not exported)", lines[title + 1])
    }

    @Test
    fun assembleListsProbeTargetsAndLeavesTheAnnexesAlone() {
        val device = """
            ## EXYVOLT MODULE SYMBOLS
            K get_fvmap_base exynos_acpm
            P amdgpu_device_gpu_recover sgpu
            P some_missing_target

            ## ATTACHMENT · FULL ECT
            K 0x10 firmware line
            P 3 another line
        """.trimIndent()
        val out = SupportLog.assemble("# header\n", device, listOf("get_fvmap_base"))
        val lines = out.lines()
        val title = lines.indexOf("## EXYVOLT MODULE SYMBOLS")
        assertEquals(
            listOf(
                "✓ get_fvmap_base [exynos_acpm]",
                "✓ amdgpu_device_gpu_recover [sgpu] · kprobe target",
                "✗ some_missing_target (kprobe target: missing from this kernel)"
            ),
            lines.subList(title + 1, title + 4)
        )
        // Outside the symbols section, lines starting with K or P are left untouched.
        assertTrue(lines.contains("K 0x10 firmware line"))
        assertTrue(lines.contains("P 3 another line"))
        assertFalse(out.contains("0x10 [firmware"))
    }

    @Test
    fun collectScriptStaysReadOnlyAndAvoidsBlockedNodes() {
        val script = SupportLog.collectScript(listOf("get_fvmap_base", "bad;rm -rf /"))
        // Symbol names with unexpected characters never enter the script.
        assertFalse(script.contains("rm -rf"))
        assertTrue(script.contains("get_fvmap_base"))
        // Nothing blocked by ProbePolicy, nor kernel cmdline or chip unique_id.
        listOf("power-rail-dbg", "thermal_status", "time_in_state_json", "/sys/kernel/margin/margin", "/proc/cmdline", "unique_id", "insmod", "rmmod")
            .forEach { assertFalse("script contains $it", script.contains(it)) }
        ProbePolicy.assertSafeCommand(script)
        // Per-cluster boot OPP comes from the device's own policies, never a single-chip hardcoded list.
        assertTrue(script.contains("cpufreq/policy*; do c=\$(cut -d' ' -f1 \$p/related_cpus"))
        assertFalse(Regex("for d in cpu\\d").containsMatchIn(script))
        // kprobe targets, DVFS ids, and both annexes.
        SupportLog.KPROBE_TARGETS.forEach { assertTrue(script.contains(it)) }
        listOf("g3d_cmu_cal_id", "dfs_id", "/proc/config.gz", "head -n 20000 \$D/ect/all_dump")
            .forEach { assertTrue("script lacks $it", script.contains(it)) }
        // debugfs is unmounted only after the ECT annex, and only if this script mounted it.
        assertTrue(script.indexOf("umount") > script.indexOf("ATTACHMENT · FULL ECT"))
        // Last reboot precedes the annexes, inside a subshell, without the rejected reset_summary node.
        assertTrue(script.indexOf("LAST REBOOT") in 1 until script.indexOf("ATTACHMENT · KERNEL CONFIG"))
        assertTrue(script.contains("@@last_kmsg"))
        assertFalse(script.contains("reset_summary"))
        // Porting probes added for 1-shot new SoC/kernel onboarding.
        listOf("abi_config:", "cooling_device*", "battery_probe:", "regulator-offset", "power-rail-offset", "current_utilization", "gpu_busy", "dvfs_table")
            .forEach { assertTrue("script lacks $it", script.contains(it)) }
    }

    @Test
    fun assembleBuildsPortingReadinessDigestForNewAndKnownSocs() {
        val device = """
            ## PROPERTIES
            ro.soc.model=s5e9955

            ## EXYVOLT MODULE SYMBOLS
            K get_fvmap_base exynos_esca
            K cal_dfs_set_rate cmupmucal
            K cal_asv_get_grp cmupmucal
            K get_esca_dump_addr exynos_esca
            P amdgpu_device_gpu_recover sgpu

            ## GPU
            gpu_busy: 12
            sgpu time_in_state: 14 clocks

            ## POWER
            battery_probe: status=Discharging current_now=-485000 voltage_now=3950000 slate=yes

            ## DEVICE TREE (PROFILER AND DVFS IDS)
            exynos-gpu-profiler: power-coefficient=0x00003430
            rail_dt cal-if/regulator-offset=0x000017d4

            ## DEBUGFS
            O cpu0 1800000000 750000
            ect: 82 tables
        """.trimIndent()
        val out = SupportLog.assemble("# header\n", device, listOf("get_fvmap_base", "cal_dfs_set_rate", "cal_asv_get_grp", "get_esca_dump_addr"))
        assertTrue(out, out.contains("## PORTING SUMMARY"))
        assertTrue(out, out.contains("app profile: new chip (Exynos 2500 (s5e9955))"))
        assertTrue(out, out.contains("fvmap=yes · cal=yes · esca_dump=yes · kprobe_gpu=yes"))
        assertTrue(out, out.contains("gpu power: sgpu time_in_state + gpu_busy/utilization"))
        assertTrue(out, out.contains("driver current (no fg_data) · current_now unit ≈ uA · profiler DT=yes"))
        assertTrue(out, out.contains("debugfs opp=yes · ect=yes · DT rail offsets=yes"))
        // Blank line separates readiness digest from ## PROPERTIES.
        assertTrue(out, out.contains("DT rail offsets=yes\n\n## PROPERTIES"))
        // ACPM chip (Exynos 2400) clarifies esca_dump=no (ACPM).
        val acpmOut = SupportLog.assemble("# header\n", device.replace("exynos_esca", "exynos_acpm").replace("K get_esca_dump_addr exynos_acpm\n", ""), listOf("get_fvmap_base"))
        assertTrue(acpmOut, acpmOut.contains("esca_dump=no (ACPM)"))
    }
}
