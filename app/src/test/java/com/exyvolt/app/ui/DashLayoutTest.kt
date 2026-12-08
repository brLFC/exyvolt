package com.exyvolt.app.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DashLayoutTest {

    @Test
    fun decodesSavedLayout() {
        assertEquals(DashCard.DEFAULT, DashLayout.decode(null))
        assertTrue(DashLayout.decode("").isEmpty())
        // Unknown IDs (from a future version) and duplicates are ignored.
        assertEquals(listOf(DashCard.POWER, DashCard.GPU_CURVE), DashLayout.decode("power,nao_existe,gpu_curve,power"))
        val cards = listOf(DashCard.SHORTCUTS, DashCard.TEMPS, DashCard.BATTERY)
        assertEquals(cards, DashLayout.decode(DashLayout.encode(cards)))
    }

    @Test
    fun editsKeepOrderAndUniqueness() {
        val base = listOf(DashCard.GPU_CURVE, DashCard.CPU_PRIME, DashCard.POWER)
        assertEquals(base, DashLayout.add(base, DashCard.POWER))
        assertEquals(base + DashCard.DNA, DashLayout.add(base, DashCard.DNA))
        assertEquals(listOf(DashCard.GPU_CURVE, DashCard.POWER), DashLayout.remove(base, DashCard.CPU_PRIME))
        assertEquals(listOf(DashCard.CPU_PRIME, DashCard.GPU_CURVE, DashCard.POWER), DashLayout.move(base, DashCard.CPU_PRIME, -1))
        assertEquals(listOf(DashCard.GPU_CURVE, DashCard.POWER, DashCard.CPU_PRIME), DashLayout.move(base, DashCard.CPU_PRIME, +1))
        // At the ends, moving does not shift position.
        assertEquals(base, DashLayout.move(base, DashCard.GPU_CURVE, -1))
        assertEquals(base, DashLayout.move(base, DashCard.POWER, +1))
        assertTrue(DashCard.GPU_CURVE !in DashLayout.available(base))
        assertEquals(DashCard.entries.size - 3, DashLayout.available(base).size)
    }

    @Test
    fun halfCardsPairIntoRows() {
        // Default: full-width curve, Prime + Power, SIOP + Curve.
        assertEquals(
            listOf(listOf(DashCard.GPU_CURVE), listOf(DashCard.CPU_PRIME, DashCard.POWER), listOf(DashCard.SIOP, DashCard.CURVE_STATUS)),
            DashLayout.rows(DashCard.DEFAULT)
        )
        // A lone half-width card before a full-width card gets its own row.
        assertEquals(
            listOf(listOf(DashCard.TEMPS), listOf(DashCard.POWER_BLOCKS), listOf(DashCard.BATTERY, DashCard.GPU), listOf(DashCard.DNA)),
            DashLayout.rows(listOf(DashCard.TEMPS, DashCard.POWER_BLOCKS, DashCard.BATTERY, DashCard.GPU, DashCard.DNA))
        )
    }

    @Test
    fun idsAreUnique() {
        assertEquals(DashCard.entries.size, DashCard.entries.map { it.id }.toSet().size)
    }
}
