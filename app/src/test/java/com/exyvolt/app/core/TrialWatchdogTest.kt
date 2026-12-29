package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/** Runs the real scripts in a plain shell, with a fake uptime and a marker file instead of the voltage restore. */
class TrialWatchdogTest {
    private class Box(val dir: File) {
        val file = File(dir, "uv trial").path
        val uptime = File(dir, "uptime")
        val fired = File(dir, "restored")
        fun clock(seconds: Int) = uptime.writeText("$seconds.50 1.00\n")
        fun sh(script: String): String {
            val p = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start()
            return p.inputStream.bufferedReader().readText().trim().also { p.waitFor() }
        }
        fun arm(token: String) = sh(
            TrialWatchdog.armScript(file, token, "echo x >> '${fired.path}'", 45, uptime.path, File(dir, "no/cgroup").path)
        )
        fun waitFired(ms: Long): Boolean {
            val end = System.nanoTime() + ms * 1_000_000
            while (System.nanoTime() < end) {
                if (fired.exists()) return true
                Thread.sleep(50)
            }
            return fired.exists()
        }
    }

    private fun box(block: Box.() -> Unit) {
        assumeTrue(System.getenv("PATH").orEmpty().split(':').any { File(it, "setsid").canExecute() })
        val dir = Files.createTempDirectory("trial").toFile()
        try {
            Box(dir).apply { clock(100) }.block()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun expiresOnItsOwnAndThenRefusesToDisarm() = box {
        assertEquals("ARMED", arm("aaa"))
        clock(144)
        assertFalse(waitFired(1_500))
        clock(145)
        assertTrue(waitFired(5_000))
        assertEquals("", sh(TrialWatchdog.disarmScript(file, "aaa")))
        assertEquals("x\n", fired.readText())
    }

    @Test
    fun disarmedTrialNeverRestores() = box {
        assertEquals("ARMED", arm("aaa"))
        assertEquals("DISARMED", sh(TrialWatchdog.disarmScript(file, "aaa")))
        clock(500)
        assertFalse(waitFired(2_500))
    }

    @Test
    fun rearmingReplacesTheOlderCountdown() = box {
        assertEquals("ARMED", arm("aaa"))
        clock(130)
        assertEquals("ARMED", arm("bbb"))
        clock(150)
        assertFalse(waitFired(2_500))
        assertEquals("", sh(TrialWatchdog.disarmScript(file, "aaa")))
        assertEquals("DISARMED", sh(TrialWatchdog.disarmScript(file, "bbb")))
    }

    @Test
    fun refusesToArmWithoutARunningCountdown() = box {
        uptime.delete()
        assertFalse(arm("aaa").contains("ARMED"))
        assertFalse(File("$file.aaa").exists())
    }

    @Test
    fun stockRestoreUnloadsTheCurveBeforeTheGuard() {
        for (chip in ChipProfiles.ALL) {
            val s = TrialWatchdog.restoreStockScript(chip.gpuDevfreqDir, chip.gpuMinKhz, "", chip.policies.associateWith { 1_600_000 })
            val curve = s.indexOf("rmmod te_curve")
            val cycle = s.indexOf("echo ${chip.gpuMinKhz} > ${chip.gpuDevfreqDir}/max_freq")
            val guard = s.indexOf("rmmod te_gguard")
            assertTrue(curve in 0 until cycle && cycle < guard)
            chip.policies.forEach { assertTrue("echo 1600000 > /sys/devices/system/cpu/cpufreq/$it/scaling_max_freq" in s) }
            assertEquals(0, ProcessBuilder("sh", "-n", "-c", s).start().waitFor())
        }
    }
}
