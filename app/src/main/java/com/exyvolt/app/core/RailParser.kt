package com.exyvolt.app.core

import androidx.compose.runtime.Immutable

/**
 * Single PMIC rail reading from te_rail. Format depends on the chip's power firmware:
 *  - ESCA (2600 and 1580): full regulator table. Each R line provides current, min, max, and cold
 *    compensation voltage; each Q line lists a per-domain request.
 *  - ACPM (2400): only the highest requested voltage and requesting domain (V line). Min, max, and
 *    cold compensation are null.
 */
@Immutable
data class RailReading(
    val name: String,
    /** Rail voltage in mV: live PMIC voltage (ESCA) or highest requested (ACPM). 0 = no request. */
    val curMv: Double,
    val minMv: Double? = null,
    val maxMv: Double? = null,
    val coldInfo: String? = null,
    /** Minimum-voltage locks requested by other domains (ESCA type-1 requests). */
    val crossLocks: List<String> = emptyList(),
    /** DVFS domain holding the highest request on this rail (ACPM). */
    val holder: String? = null,
    /** false: rail is pinned by a minimum-voltage lock from a domain it does not power. */
    val holderOwn: Boolean = true
)

/** Parses te_rail lines from the kernel log. */
object RailParser {
    /** PMIC voltage step size (mV). */
    const val STEP_MV = 6.25

    private val REG_RE = Regex("""te_rail R (\S+) .*?cur=(\d+) max=(\d+) min=(\d+) req=(\d+) cold_en=(\d+) cold=(\d+)""")
    private val REQ_RE = Regex("""te_rail Q (\S+) (\d+) type=(\d+) id=(\d+) volt=(\d+)""")
    private val VOLT_RE = Regex("""te_rail V (\S+) volt=(\d+) id=(\d+) dom=(\S+) own=([01])""")

    /** ESCA request type 1: minimum-voltage cross-lock from another domain. */
    private const val TYPE_MIN_LOCK = 1

    fun parse(lines: List<String>): List<RailReading> {
        val locks = mutableMapOf<String, MutableList<String>>()
        lines.forEach { ln ->
            val m = REQ_RE.find(ln) ?: return@forEach
            val volt = m.groupValues[5].toIntOrNull() ?: return@forEach
            val type = m.groupValues[3].toIntOrNull() ?: return@forEach
            if (type == TYPE_MIN_LOCK && volt > 0) {
                locks.getOrPut(m.groupValues[1]) { mutableListOf() }
                    .add("id=${m.groupValues[4]}:${"%.2f".format(volt * STEP_MV)}mV")
            }
        }
        return lines.mapNotNull { ln -> regulator(ln, locks) ?: acpmRail(ln) }
    }

    private fun regulator(ln: String, locks: Map<String, List<String>>): RailReading? {
        val m = REG_RE.find(ln) ?: return null
        val name = m.groupValues[1]
        val cold = m.groupValues[7]
        val cur = m.groupValues[2].toIntOrNull() ?: return null
        val max = m.groupValues[3].toIntOrNull() ?: return null
        val min = m.groupValues[4].toIntOrNull() ?: return null
        val coldEn = m.groupValues[6].toIntOrNull() ?: return null
        return RailReading(
            name = name,
            curMv = cur * STEP_MV,
            maxMv = max * STEP_MV,
            minMv = min * STEP_MV,
            coldInfo = if (coldEn == 1) "on(+$cold)" else "off($cold)",
            crossLocks = locks[name].orEmpty()
        )
    }

    private fun acpmRail(ln: String): RailReading? {
        val m = VOLT_RE.find(ln) ?: return null
        val volt = m.groupValues[2].toIntOrNull() ?: return null
        val dom = m.groupValues[4]
        return RailReading(
            name = m.groupValues[1],
            curMv = volt * STEP_MV,
            holder = if (volt == 0) null else if (dom == "?") "id=${m.groupValues[3]}" else dom,
            holderOwn = m.groupValues[5] == "1"
        )
    }

    /**
     * GPU rail voltage (mV), only when it reflects the GPU's own request: on ACPM the rail may be
     * held up by another domain, in which case it proves nothing about the GPU curve.
     */
    fun gpuRailMv(rails: List<RailReading>): Double? {
        val r = rails.firstOrNull { it.name.contains("G3D", ignoreCase = true) } ?: return null
        if (r.curMv <= 0.0) return null
        if (r.holder != null && !r.holder.contains("G3D", ignoreCase = true)) return null
        return r.curMv
    }
}
