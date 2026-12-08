package com.exyvolt.app.core

/**
 * Captures module output during the kernel load test (loaded with no parameters, read-only): module
 * parameters read while loaded (`table` from te_curve, `status` from te_gguard) and kernel log lines
 * (te_asv, te_rail). Used by the validation screen summary and the support log.
 */
object ModuleOutput {
    /** Module parameters worth reading while loaded. */
    val PARAMS = listOf("table", "status")

    /** Delimiters injected by the test script (no module output line starts with these). */
    const val PARAM_MARK = "@@P "
    const val KMSG_MARK = "@@K"

    data class Probe(val params: Map<String, String>, val kmsg: List<String>)

    /** Splits test script output: "@@P <name>" starts a parameter block, "@@K" starts kernel logs. */
    fun parse(stdout: String): Probe {
        val params = linkedMapOf<String, StringBuilder>()
        val kmsg = mutableListOf<String>()
        var current: StringBuilder? = null
        var inKmsg = false
        stdout.lineSequence().forEach { raw ->
            val line = raw.trimEnd()
            when {
                line.startsWith(PARAM_MARK) -> {
                    inKmsg = false
                    current = StringBuilder().also { params[line.removePrefix(PARAM_MARK).trim()] = it }
                }
                line == KMSG_MARK -> {
                    inKmsg = true
                    current = null
                }
                inKmsg -> if (line.isNotBlank()) kmsg += line
                else -> current?.let { sb -> if (line.isNotBlank()) sb.append(line).append('\n') }
            }
        }
        return Probe(params.mapValues { it.value.toString().trimEnd() }.filterValues { it.isNotEmpty() }, kmsg)
    }

    /** te_curve status from the "S ..." line of the table parameter ("ok 0 pontos gravados", "erro ..."). */
    fun curveStatus(table: String?): String? =
        table?.lineSequence()?.firstOrNull { it.startsWith("S ") }?.removePrefix("S ")?.trim()

    /** Point counts per domain from "P <domain> ..." (matched) or "X ..." (mismatched) lines. */
    fun curvePoints(table: String?, tag: String = "P"): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        table?.lineSequence()?.forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size >= 3 && parts[0] == tag) out[parts[1]] = (out[parts[1]] ?: 0) + 1
        }
        return out
    }

    /** Single-line summary of what the module read; null if nothing notable was found. */
    fun summary(module: String, params: Map<String, String>, kmsg: List<String>): String? = when (module) {
        "te_curve" -> curveStatus(params["table"])?.let { st ->
            if (st.startsWith("ok")) {
                val pts = curvePoints(params["table"])
                "tabela de tensões conferida pelo módulo: ${pts.values.sum()} pontos em ${pts.size} domínios"
            } else {
                "tabela de tensões recusada pelo módulo: $st"
            }
        }
        "te_gguard" -> params["status"]?.lineSequence()?.firstOrNull()?.trim()?.ifEmpty { null }
        "te_asv" -> kmsg.count { "te_asv G " in it }.takeIf { it > 0 }?.let { "$it grupos ASV lidos" }
        // R: ESCA regulator table (2600, 1580); V: per-rail requested voltage in ACPM (2400).
        "te_rail" -> kmsg.count { "te_rail R " in it || "te_rail V " in it }.takeIf { it > 0 }?.let { "$it trilhos lidos" }
        else -> null
    }

    /** Localizable counterpart of [summary] for the onboarding validation card. */
    fun summaryUi(module: String, params: Map<String, String>, kmsg: List<String>): CoreText? = when (module) {
        "te_curve" -> curveStatus(params["table"])?.let { st ->
            if (st.startsWith("ok")) {
                val pts = curvePoints(params["table"])
                CoreText.Res(CoreTextKey.MODOUT_CURVE_OK, pts.values.sum(), pts.size)
            } else {
                CoreText.Res(CoreTextKey.MODOUT_CURVE_ERR, st)
            }
        }
        "te_gguard" -> params["status"]?.lineSequence()?.firstOrNull()?.trim()?.ifEmpty { null }?.let { CoreText.Raw(it) }
        "te_asv" -> kmsg.count { "te_asv G " in it }.takeIf { it > 0 }?.let { CoreText.Res(CoreTextKey.MODOUT_ASV_GROUPS, it) }
        "te_rail" -> kmsg.count { "te_rail R " in it || "te_rail V " in it }.takeIf { it > 0 }?.let { CoreText.Res(CoreTextKey.MODOUT_RAILS_READ, it) }
        else -> null
    }

    /** Whether te_curve read the table and passed its validation checks ("S ok ..."). */
    fun curveValidated(params: Map<String, String>): Boolean = curveStatus(params["table"])?.startsWith("ok") == true
}
