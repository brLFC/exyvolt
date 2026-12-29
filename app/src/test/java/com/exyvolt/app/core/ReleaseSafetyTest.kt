package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ReleaseSafetyTest {
    @Test
    fun clockIsolationIsUndoneOnlyWithARecordFromThisBoot() {
        val record = GpuMaxIsolation.record("644", "boot1")!!
        assertEquals("644", GpuMaxIsolation.modeToRestore(record, "boot1"))
        assertNull(GpuMaxIsolation.modeToRestore(record, "boot2"))
        assertNull(GpuMaxIsolation.modeToRestore("644", "boot1"))
        assertNull(GpuMaxIsolation.record("444", "boot1"))
        assertNull(GpuMaxIsolation.record("", "boot1"))
        assertNull(GpuMaxIsolation.record("644", null))
    }

    @Test
    fun pendingClocksKeepTheLatestOfEachDomain() {
        val q = LatestByKey<Int>()
        q.put("policy0", 1)
        q.put("G3D", 2)
        q.put("policy0", 3)
        assertEquals(listOf(3, 2), listOf(q.next(), q.next()))
        assertNull(q.next())
        assertTrue(q.isEmpty())
    }

    @Test
    fun unreadableOrDifferentPageSizeNeverMatchesABundle() {
        val built = KmiMath.parse("6.1.162-android14-11")!!
        val s24 = KmiMath.running("6.1.162-android14-11", 4096)!!
        assertEquals("4k", s24.pageSize)
        assertTrue(built.sameKmi(s24))
        assertFalse(built.sameKmi(KmiMath.running("6.1.162-android14-11", 16384)!!))
        assertNull(KmiMath.running("6.1.162-android14-11", -1))
        assertNull(KmiMath.running("6.12.69-android16-6-gabc-4k", 16384))
        assertTrue(KmiMath.abiProblems("6.1.162-android14-11 SMP", 1, KmiMath.running("6.1.162-android14-11", 16384), null, null).isNotEmpty())
    }

    @Test
    fun aFailureFromAnEarlierBootIsNotShownAsStabilizing() {
        assertTrue(KsuBootRepository.isStabilizing(1, 120, recordedAt = 1_060, bootedAt = 1_000))
        assertFalse(KsuBootRepository.isStabilizing(1, 120, recordedAt = 900, bootedAt = 1_000))
        assertFalse(KsuBootRepository.isStabilizing(1, 721, recordedAt = 1_060, bootedAt = 1_000))
        assertFalse(KsuBootRepository.isStabilizing(0, 120, recordedAt = 1_060, bootedAt = 1_000))
        assertFalse(KsuBootRepository.isStabilizing(1, 120, recordedAt = null, bootedAt = 1_000))
    }

    @Test
    fun bootModuleSwapIsAllOrBlocked() {
        val mod = Files.createTempDirectory("ksu").toFile()
        try {
            val stage = File(mod, ".staging").apply { mkdirs() }
            fun sh(script: String) = ProcessBuilder("sh", "-c", script).redirectErrorStream(true).start().waitFor()
            val names = listOf("te_curve.ko", "service.sh")
            fun fill(service: String) {
                stage.mkdirs()
                File(stage, "te_curve.ko").writeText("new")
                File(stage, "service.sh").writeText(service)
            }
            File(mod, "te_curve.ko").writeText("old")
            File(mod, "falhas").writeText("0\n")

            // Broken script: the installed module stays as it was.
            fill("if then")
            assertFalse(sh(KsuBootRepository.swapScript(mod.path, stage.path, names)) == 0)
            assertEquals("old", File(mod, "te_curve.ko").readText())
            assertEquals("0", File(mod, "falhas").readText().trim())

            // A file missing halfway: boot is left blocked instead of running mixed versions.
            fill("echo ok")
            assertFalse(sh(KsuBootRepository.swapScript(mod.path, stage.path, names.take(1) + "missing" + names.drop(1))) == 0)
            assertEquals("1", File(mod, "falhas").readText().trim())

            fill("echo ok")
            assertEquals(0, sh(KsuBootRepository.swapScript(mod.path, stage.path, names)))
            assertEquals("new", File(mod, "te_curve.ko").readText())
            assertTrue(File(mod, "service.sh").canExecute())
            assertEquals("0", File(mod, "falhas").readText().trim())
            assertFalse(stage.exists())
        } finally {
            mod.deleteRecursively()
        }
    }
}
