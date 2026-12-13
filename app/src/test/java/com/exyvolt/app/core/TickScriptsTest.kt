package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class TickScriptsTest {
    private fun sh(script: String): Pair<Int, String> {
        val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return p.exitValue() to out
    }

    @Test
    fun scriptsUseOnlyShellBuiltins() {
        ChipProfiles.ALL.forEach { p ->
            val all = TickScripts.tick(p, withPower = true, withClocks = true, withBattery = true, batterySlow = true, fgPath = "/sys/class/power_supply/max77775-fuelgauge/fg_data")
            ProbePolicy.assertSafeCommand(all)
            assertFalse(all.contains('§'))
            // Only id -u (outside mksh) and head for CISD history (when batterySlow=true) fork external processes.
            val rest = all.replace("u=\$(id -u 2>/dev/null || echo -1)", "")
            listOf("$(", "`", "cat ", "awk", "sed ", "grep", "| tr", "ls -d", "printf").forEach { bad ->
                assertFalse("${p.soc}: $bad", rest.contains(bad))
            }
            assertEquals(2, Regex("head -c 4096").findAll(all).count())
            // Fast 1.0 s tick (batterySlow=false) must spawn ZERO head/external processes!
            val fast = TickScripts.tick(p, withPower = true, withClocks = false, withBattery = true, batterySlow = false, fgPath = "/sys/class/power_supply/max77775-fuelgauge/fg_data")
            assertEquals(0, Regex("head -c 4096").findAll(fast).count())
            assertTrue(fast.contains("echo \"FG\$fgv\""))
            assertTrue(fast.contains("echo \"BL \$bl \$bm\""))
        }
    }

    @Test
    fun cpuCurveIndicatorChecksEveryMappedClusterIndependentlyFromGpu() {
        val dir = Files.createTempDirectory("curve-status").toFile()
        try {
            for (chip in ChipProfiles.ALL) {
                val module = File(dir, chip.soc)
                val params = File(module, "parameters").apply { mkdirs() }
                val script = TickScripts.READ_FNS + "\n" +
                    TickScripts.cpuCurveStatus(chip).replace("/sys/module/te_curve", module.absolutePath)
                fun status() = sh(script).second.trim()
                File(params, "g3d").writeText("-1,0\n")
                assertEquals("CURVE_CPU=?", status())
                chip.clusters.forEach { File(params, it.key).writeText("\n") }
                assertEquals("CURVE_CPU=0", status())
                for (cluster in chip.clusters) {
                    val file = File(params, cluster.key)
                    file.writeText("0,-1,0\n")
                    assertEquals("CURVE_CPU=1", status())
                    file.writeText("0,0,0\n")
                }
                assertEquals("CURVE_CPU=0", status())
            }
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun tickPutsTheSectionsInOrder() {
        val p = ChipProfiles.EXYNOS_2600
        val t = TickScripts.tick(p, withPower = false, withClocks = true, withBattery = true)
        assertTrue(t.indexOf("echo ${TickScripts.SEC_CLOCKS}") in 1 until t.indexOf("echo ${TickScripts.SEC_BATTERY}"))
        assertTrue(t.endsWith("\ntrue"))
        val plain = TickScripts.tick(p, withPower = false, withClocks = false, withBattery = false)
        assertFalse(plain.contains("@@EXV"))
        assertFalse(plain.contains("WALL="))
        assertEquals(TickScripts.telemetry(p, false) + "\ntrue", plain)
        assertTrue(TickScripts.tick(p, withPower = true, withClocks = false, withBattery = false).contains(p.powerCountersScript()))
        // Slow battery attributes are included only when requested.
        assertTrue(t.contains(TickScripts.battery()))
        val fast = TickScripts.tick(p, withPower = false, withClocks = false, withBattery = true, batterySlow = false)
        assertTrue(fast.contains(TickScripts.battery(withSlow = false)))
        BatteryMath.SLOW_KEYS.forEach { k ->
            assertTrue(TickScripts.battery().contains(" $k "))
            assertFalse(fast.contains(k))
        }
    }

    @Test
    fun sectionsSplitTheOutput() {
        val c = TickScripts.SEC_CLOCKS
        val b = TickScripts.SEC_BATTERY
        val out = "UID=0\nGPU_CUR=1\n$c\nG_CUR=2 \n$b\nBAT_OK\ncapacity=80"
        assertEquals("UID=0\nGPU_CUR=1\n", TickScripts.head(out))
        assertEquals("\nG_CUR=2 \n", TickScripts.section(out, c))
        assertEquals("\nBAT_OK\ncapacity=80", TickScripts.section(out, b))
        // Script stopped before the section: return null rather than an empty list.
        assertNull(TickScripts.section("UID=0", c))
        assertEquals("UID=0", TickScripts.head("UID=0"))
        val onlyBattery = "UID=0\n$b\nBAT_OK"
        assertNull(TickScripts.section(onlyBattery, c))
        assertEquals("UID=0\n", TickScripts.head(onlyBattery))
    }

    @Test
    fun readFunctionsKeepTheOldDefaults() {
        val dir = Files.createTempDirectory("exv-tick").toFile()
        try {
            File(dir, "one").writeText("874000\n")
            File(dir, "multi").writeText("a\nb\n")
            File(dir, "noeol").writeText("x y")
            File(dir, "empty").writeText("")
            val d = dir.absolutePath
            val (code, out) = sh(
                TickScripts.READ_FNS + "\n" + """
                    rd $d/one; echo "A=§v"
                    rd $d/missing; echo "B=§v"
                    rd $d/missing 0; echo "C=§v"
                    rd $d/missing ''; echo "D=§v"
                    rd $d/multi; echo "E=§v"
                    rl $d/multi; echo "F=§v"
                    rl $d/noeol; echo "G=§v"
                    rl $d/missing; echo "H=§{v:--}"
                    rd $d/empty; echo "I=§v"
                """.trimIndent().replace('§', '$')
            )
            assertEquals(0, code)
            assertEquals(listOf("A=874000", "B=-", "C=0", "D=", "E=a", "F=a b ", "G=x y ", "H=-", "I="), out.trimEnd('\n').lines())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun wholeTickRunsInAPlainShell() {
        // Off-device almost no sysfs node exists: the script must still complete cleanly.
        val p = ChipProfiles.EXYNOS_2600
        val (code, out) = sh(TickScripts.tick(p, withPower = true, withClocks = true, withBattery = true))
        assertEquals(0, code)
        val lines = out.lines()
        listOf("UID=", "MODS=", "SIOP=", "GPU_CUR=", "GGUARD_ST=", "DSU_CUR=", "MIF_MAX=", "BAT_SLATE=", "WALL=", "G_FREQS=", "---CISDD---")
            .forEach { k -> assertTrue(k, lines.any { it.startsWith(k) }) }
        p.policies.forEach { pol ->
            val cpu = lines.single { it.startsWith("CPU_$pol=") }
            assertEquals(6, cpu.substringAfter('=').split('|').size)
            assertTrue(lines.any { it.startsWith("C_${pol}_FREQS=") })
        }
        assertTrue(lines.indexOf(TickScripts.SEC_CLOCKS) in 1 until lines.indexOf(TickScripts.SEC_BATTERY))
    }
}
