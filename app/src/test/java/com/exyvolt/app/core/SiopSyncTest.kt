package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

class SiopSyncTest {
    private fun sh(script: String): Pair<Int, String> {
        val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        assertTrue(p.waitFor(20, TimeUnit.SECONDS))
        return p.exitValue() to out
    }

    private val pkg = "com.sec.android.sdhms"

    @Test
    fun scriptsPassThePolicyAndHaveNoPlaceholders() {
        listOf(SiopSync.syncScript(), SiopSync.restartScript(true), SiopSync.restartScript(false), SiopSync.restartScript(null)).forEach { s ->
            ProbePolicy.assertSafeCommand(s)
            assertFalse(s.contains('§'))
            // No `exit`: the su session is reused.
            assertFalse(Regex("\\bexit\\b").containsMatchIn(s))
        }
        // Only restart kills, and only the SDHMS pid read beforehand.
        assertFalse(SiopSync.syncScript().contains("kill"))
        assertTrue(SiopSync.restartScript(null).contains("kill \$o"))
        assertFalse(SiopSync.restartScript(null).contains("rm -f"))
        assertFalse(SiopSync.restartScript(null).contains("touch"))
        assertTrue(SiopSync.restartScript(false).contains("rm -f \"\$F\""))
        assertTrue(SiopSync.restartScript(true).contains("touch \"\$F\""))
        assertTrue(SiopSync.restartScript(true).contains("chcon"))
    }

    @Test
    fun pendingWhenTheFileIsNewerThanTheRunningSdhms() {
        // SDHMS started at btime + 8496 s; file created 100 s later: still running with SIOP enabled.
        val started = 1_796_673_377L + 849_602 / 100
        fun kv(mt: Long) = mapOf("SIOP_FILE" to "1", "SIOP_MT" to "$mt", "SIOP_BT" to "1796673377", "SIOP_ST" to "849602")
        assertTrue(SiopSync.pending(kv(started + 100)))
        // File predates startup (or same second): already loaded.
        assertFalse(SiopSync.pending(kv(started - 3600)))
        assertFalse(SiopSync.pending(kv(started + 1)))
        // Missing file, missing process, or truncated output: do not flag pending.
        assertFalse(SiopSync.pending(mapOf("SIOP_FILE" to "0")))
        assertFalse(SiopSync.pending(kv(started + 100) - "SIOP_ST"))
        assertFalse(SiopSync.pending(kv(started + 100) + ("SIOP_BT" to "x")))
        assertFalse(SiopSync.pending(emptyMap()))
    }

    @Test
    fun syncScriptReadsTheFileTimeBootTimeAndProcessStart() {
        val dir = Files.createTempDirectory("siop").toFile()
        try {
            val f = File(dir, "ssrm.disable")
            // Substitute this shell's pid for SDHMS to verify field 22 of /proc/pid/stat.
            val base = SiopSync.syncScript()
                .replace(HardwareSpec.SIOP_DISABLE_FILE, f.path)
                .replace("pidof $pkg", "echo \$\$")
            assertEquals("SIOP_FILE=0", sh(base).second.trim())
            f.writeText("")
            val (code, out) = sh(base + "\necho \"REF=\$(cut -d' ' -f22 /proc/\$\$/stat)\"\necho \"NOW=\$(date +%s)\"")
            assertEquals(out, 0, code)
            val kv = SiopSync.kv(out)
            assertEquals("1", kv["SIOP_FILE"])
            val now = kv.getValue("NOW").toLong()
            assertTrue(out, kotlin.math.abs(kv.getValue("SIOP_MT").toLong() - now) <= 5)
            // Without root /proc/stat may be restricted: only check btime when present.
            kv["SIOP_BT"]?.let { assertTrue(out, it.toLong() in 1..now) }
            assertEquals(out, kv.getValue("REF"), kv["SIOP_ST"])
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun restartScriptChangesTheFileAndReportsWithoutAProcess() {
        val dir = Files.createTempDirectory("siop").toFile()
        try {
            val f = File(dir, "ssrm.disable").apply { writeText("") }
            // Without SDHMS (pidof replaced with a no-op), nothing is killed.
            fun run(disable: Boolean?): SiopSync.Restart {
                val s = SiopSync.restartScript(disable).replace(HardwareSpec.SIOP_DISABLE_FILE, f.path).replace("pidof $pkg", ":")
                assertFalse(s.contains("pidof"))
                val (code, out) = sh(s)
                assertEquals(out, 0, code)
                return SiopSync.parseRestart(out)
            }
            val keep = run(null)
            assertTrue(keep.fileOk)
            assertTrue(keep.fileExists)
            assertFalse(keep.restarted)
            val on = run(false)
            assertTrue(on.fileOk)
            assertFalse(on.fileExists)
            assertFalse(f.exists())
            assertEquals("", on.oldPid)
            assertNull(on.siopLevel)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun systemViewIsSharedByTelemetryAndRestartAndOnlyOneMarkerIsWritable() {
        val marker = HardwareSpec.SIOP_DISABLE_FILE
        assertEquals("/proc/1/root/data/data/$pkg/ssrm.disable", marker)
        ProbePolicy.assertWritablePath(marker)
        listOf("$marker.bak", marker.substringBeforeLast('/'), "/data/user/0/$pkg/ssrm.disable").forEach {
            assertTrue(runCatching { ProbePolicy.assertWritablePath(it) }.isFailure)
        }
        for (chip in ChipProfiles.ALL) {
            val tick = TickScripts.telemetry(chip, false)
            assertTrue(tick.contains(marker))
            assertFalse(tick.contains("/data/user/0/$pkg"))
        }
        assertNull(SiopSync.disabled(null))
        assertNull(SiopSync.disabled("?"))
        assertEquals(false, SiopSync.disabled("0"))
        assertEquals(true, SiopSync.disabled("1"))
    }

    @Test
    fun missingDirectoryAndMismatchedServiceDoNotCreateFilesOrRestart() {
        val dir = Files.createTempDirectory("isolated-siop").toFile()
        try {
            val isolated = File(dir, "isolated")
            val target = File(isolated, "ssrm.disable")
            val script = SiopSync.restartScript(true)
                .replace(HardwareSpec.SIOP_DISABLE_FILE, target.path)
                .replace("pidof $pkg", "echo 123")
                .replace("kill \$o", "echo RESTARTED")
                .replace("/proc/\$1/root\${D#/proc/1/root}", dir.path)
            assertFalse(script.contains("mkdir"))
            val read = SiopSync.syncScript().replace(HardwareSpec.SIOP_DISABLE_FILE, target.path)
            assertEquals("SIOP_FILE=?", sh(read).second.trim())
            assertTrue(sh(script).first != 0)
            assertFalse(isolated.exists())
            assertTrue(isolated.mkdir())
            val (code, out) = sh(script)
            assertTrue(code != 0)
            assertFalse(out.contains("RESTARTED"))
            assertFalse(target.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun bothDirectionsPersistAcrossFreshShellsWithSimulatedService() {
        val dir = Files.createTempDirectory("siop-flip").toFile()
        try {
            val file = File(dir, "ssrm.disable")
            val pid = File(dir, "pid")
            fun toggle(off: Boolean, killResult: String = "echo 456 > ${pid.path}"): Pair<Int, String> {
                pid.writeText("123\n")
                val script = SiopSync.restartScript(off)
                    .replace(HardwareSpec.SIOP_DISABLE_FILE, file.path)
                    .replace("/proc/\$1/root\${D#/proc/1/root}", dir.path)
                    .replace("pidof $pkg", "cat ${pid.path}")
                    .replace("kill \$o", killResult)
                    .replace("chown system:system", ":")
                    .replace("chcon u:object_r:system_app_data_file:s0", ":")
                    .replace("/sys/class/power_supply/battery/siop_level", File(dir, "level").path)
                assertFalse(script.contains("kill "))
                assertFalse(script.contains("pidof"))
                return sh(script)
            }
            fun readMarker() = sh(SiopSync.markerProbe.replace(HardwareSpec.SIOP_DISABLE_FILE, file.path) +
                "\necho \"\$marker\"").second.trim()
            File(dir, "level").writeText("100\n")
            assertEquals("0", readMarker())
            for (off in listOf(true, false)) {
                val (code, output) = toggle(off)
                assertEquals(output, 0, code)
                val result = SiopSync.parseRestart(output)
                assertTrue(output, result.verified(off))
                assertFalse(result.verified(!off))
                assertEquals(if (off) "1" else "0", readMarker())
            }
            val (failure, partial) = toggle(true, "false")
            assertTrue(failure != 0)
            assertFalse(SiopSync.parseRestart(partial).verified(true))
            assertEquals("0", readMarker())
            file.writeText("")
            assertTrue(toggle(false, "false").first != 0)
            assertEquals("1", readMarker())
            assertFalse(SiopSync.parseRestart("FILE_OK=1\nOLD=123\nNEW=123\nHAS=1").verified(true))
            assertFalse(SiopSync.parseRestart("FILE_OK=1\nOLD=123\nNEW=456").verified(false))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun messagesSayWhatHappened() {
        fun r(old: String, new: String, lvl: String?, has: Boolean) = SiopSync.Restart(true, old, new, lvl, has)
        assertTrue(SiopSync.message(true, r("", "", null, true)).contains("is not running"))
        assertTrue(SiopSync.message(true, r("11100", "", null, true)).contains("did not come back within 8 s"))
        val off = SiopSync.message(true, r("11100", "12001", "100", true))
        assertTrue(off.startsWith("SIOP turned off immediately"))
        assertTrue(off.contains("Kernel thermal protection stays active"))
        assertFalse(off.contains("charge limit"))
        val limited = r("11100", "12001", "70", true)
        assertTrue(limited.chargeStillLimited)
        assertTrue(SiopSync.message(true, limited).contains("stayed at 70"))
        assertTrue(SiopSync.message(false, r("11100", "12001", null, false)).startsWith("SIOP turned back on immediately"))
        assertFalse(r("11100", "12001", null, false).chargeStillLimited)
        assertTrue(SiopSync.message(null, r("11100", "12001", null, false)).startsWith("SDHMS restarted"))
        assertEquals(
            SiopSync.Restart(true, "11100", "12001", "100", true),
            SiopSync.parseRestart("FILE_OK=1\nOLD=11100\nNEW=12001\nLVL=100\nHAS=1\n")
        )
        assertFalse(SiopSync.parseRestart("OLD=\nNEW=\nHAS=0").fileOk)
    }
}
