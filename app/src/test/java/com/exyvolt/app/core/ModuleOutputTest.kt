package com.exyvolt.app.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ModuleOutputTest {

    private val curveOk = """
        @@P table
        S ok 0 pontos gravados
        H G3D idx=13 id=13 lv=12 ov=0x1a2c ok
        H CPUCL0 idx=2 id=2 lv=15 ov=0x1100 ok
        P G3D 0 1109000 893750 893750
        P G3D 1 1095000 887500 887500
        P CPUCL0 0 2112000 1050000 1050000
        @@K
        te_curve: ok 0 pontos gravados
    """.trimIndent()

    @Test
    fun parseSplitsParamsAndKernelLog() {
        val p = ModuleOutput.parse(curveOk)
        assertEquals(setOf("table"), p.params.keys)
        assertTrue(p.params.getValue("table").startsWith("S ok 0 pontos gravados\nH G3D"))
        assertTrue(p.params.getValue("table").endsWith("P CPUCL0 0 2112000 1050000 1050000"))
        assertEquals(listOf("te_curve: ok 0 pontos gravados"), p.kmsg)
    }

    @Test
    fun validatedCurveIsSummarizedByPointsAndDomains() {
        val p = ModuleOutput.parse(curveOk)
        assertTrue(ModuleOutput.curveValidated(p.params))
        assertEquals(mapOf("G3D" to 2, "CPUCL0" to 1), ModuleOutput.curvePoints(p.params["table"]))
        assertEquals(
            "tabela de tensões conferida pelo módulo: 3 pontos em 2 domínios",
            ModuleOutput.summary("te_curve", p.params, p.kmsg)
        )
    }

    @Test
    fun refusedCurveShowsWhyAndWhatItRead() {
        val out = """
            @@P table
            S erro G3D frequencia no ponto 0: 1162000 kHz 900000 uV (esperado 1109000 kHz)
            H G3D idx=13 id=13 lv=12 ov=0x1a2c frequencia
            X G3D 0 1162000 900000
            X G3D 1 1109000 893750
            @@K
            te_curve: erro G3D frequencia no ponto 0: 1162000 kHz 900000 uV (esperado 1109000 kHz)
        """.trimIndent()
        val p = ModuleOutput.parse(out)
        assertFalse(ModuleOutput.curveValidated(p.params))
        assertEquals(mapOf("G3D" to 2), ModuleOutput.curvePoints(p.params["table"], tag = "X"))
        assertTrue(ModuleOutput.curvePoints(p.params["table"]).isEmpty())
        assertEquals(
            "tabela de tensões recusada pelo módulo: erro G3D frequencia no ponto 0: 1162000 kHz 900000 uV (esperado 1109000 kHz)",
            ModuleOutput.summary("te_curve", p.params, p.kmsg)
        )
    }

    @Test
    fun asvGuardAndRailSummaries() {
        val asv = ModuleOutput.parse("@@K\nte_asv: inicio (so leitura)\nte_asv G MIF 3\nte_asv G INT 2\nte_asv A 0x00 ret=0 val=0x12345678\nte_asv: fim\n")
        assertTrue(asv.params.isEmpty())
        assertEquals(5, asv.kmsg.size)
        assertEquals("2 grupos ASV lidos", ModuleOutput.summary("te_asv", asv.params, asv.kmsg))

        val guard = ModuleOutput.parse(
            "@@P status\narmada (arm=1): ponto0 1109000 kHz 893750 uV\n@@K\n" +
                "te_gguard: armada (arm=1): ponto0 1109000 kHz 893750 uV, kprobe em amdgpu_device_gpu_recover+0x0/0x5c0 [sgpu]\n"
        )
        assertEquals("armada (arm=1): ponto0 1109000 kHz 893750 uV", ModuleOutput.summary("te_gguard", guard.params, guard.kmsg))

        val rail = ModuleOutput.parse("@@K\nte_rail R BUCK1 cur=900\nte_rail R BUCK2 cur=800\nte_rail Q x\n")
        assertEquals("2 trilhos lidos", ModuleOutput.summary("te_rail", rail.params, rail.kmsg))

        // ACPM format (2400): one V line per rail.
        val acpm = ModuleOutput.parse(
            "@@K\nte_rail: inicio (so leitura)\nte_rail V VDD_CPUCL0 volt=88 id=35 dom=DVFS_IP_CPUCL0 own=1\n" +
                "te_rail V VDD_G3D volt=0 id=0 dom=DVFS_MIF own=0\nte_rail V VDD_MIF volt=104 id=0 dom=DVFS_MIF own=1\nte_rail: fim\n"
        )
        assertEquals("3 trilhos lidos", ModuleOutput.summary("te_rail", acpm.params, acpm.kmsg))
        val none = ModuleOutput.parse("@@K\nte_rail: inicio (so leitura)\nte_rail: sem fvmap\nte_rail: fim\n")
        assertNull(ModuleOutput.summary("te_rail", none.params, none.kmsg))
    }

    @Test
    fun emptyOrMissingOutputSaysNothing() {
        val p = ModuleOutput.parse("@@P table\n\n@@K\n")
        assertTrue(p.params.isEmpty())
        assertTrue(p.kmsg.isEmpty())
        assertNull(ModuleOutput.summary("te_curve", p.params, p.kmsg))
        assertNull(ModuleOutput.summary("te_asv", p.params, p.kmsg))
        assertNull(ModuleOutput.summary("te_gguard", emptyMap(), emptyList()))
        assertFalse(ModuleOutput.curveValidated(emptyMap()))
    }
}
