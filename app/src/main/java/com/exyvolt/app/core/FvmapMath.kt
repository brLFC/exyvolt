package com.exyvolt.app.core

import androidx.compose.runtime.Immutable

@Immutable
data class FvPoint(
    val domain: String,
    val index: Int,
    val rateKhz: Int,
    val origUv: Int,
    val curUv: Int
) {
    val deltaSteps: Int
        get() = (curUv - origUv) / HardwareSpec.STEP_UV
}

data class ParsedFvTable(
    val status: String,
    val points: List<FvPoint>
)

object FvmapMath {
    private val whitespace = Regex("\\s+")

    fun parseTeCurveTable(raw: String): ParsedFvTable {
        var status = ""
        val pts = mutableListOf<FvPoint>()
        raw.lineSequence().forEach { line ->
            val parts = line.trim().split(whitespace)
            if (parts.isEmpty() || parts[0].isBlank()) return@forEach
            when (parts[0]) {
                "S" -> status = parts.drop(1).joinToString(" ")
                "P" -> if (parts.size >= 6) {
                    val idx = parts[2].toIntOrNull() ?: return@forEach
                    val rateKhz = parts[3].toIntOrNull() ?: return@forEach
                    val origUv = parts[4].toIntOrNull() ?: return@forEach
                    val curUv = parts[5].toIntOrNull() ?: return@forEach
                    pts += FvPoint(
                        domain = parts[1],
                        index = idx,
                        rateKhz = rateKhz,
                        origUv = origUv,
                        curUv = curUv
                    )
                }
            }
        }
        return ParsedFvTable(status = status, points = pts)
    }

    /** curva.txt: one entry per G3D fvmap level ([levels] = chip levels: 15 on 2600, 12 on 2400, 10 on 1580). */
    fun parseCurvaText(raw: String, levels: Int = HardwareSpec.GPU_LEVELS): List<CurvaPoint> {
        val last = levels - 1
        val out = mutableMapOf<Int, CurvaPoint>()
        raw.lineSequence().forEachIndexed { idx0, line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val parts = trimmed.split(whitespace)
            val lineNo = idx0 + 1
            coreRequire(
                parts.size >= 3,
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_FORMAT, lineNo) },
                debugMessage = { "curva.txt line $lineNo: expected '<index> <MHz> <target_uV>'." }
            )
            val index = coreRequireNotNull(
                parts[0].toIntOrNull(),
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_BAD_INDEX, lineNo, parts[0]) },
                debugMessage = { "curva.txt line $lineNo: invalid index '${parts[0]}'." }
            )
            val mhz = coreRequireNotNull(
                parts[1].toIntOrNull(),
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_BAD_CLOCK, lineNo, parts[1]) },
                debugMessage = { "curva.txt line $lineNo: invalid clock '${parts[1]}'." }
            )
            val uv = coreRequireNotNull(
                parts[2].toIntOrNull(),
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_BAD_VOLT, lineNo, parts[2]) },
                debugMessage = { "curva.txt line $lineNo: invalid voltage '${parts[2]}'." }
            )
            coreRequire(
                index in 0..last,
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_INDEX_RANGE, lineNo, index, last) },
                debugMessage = { "curva.txt line $lineNo: G3D index $index outside 0..$last." }
            )
            coreRequire(
                uv % HardwareSpec.STEP_UV == 0,
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_NOT_STEP, lineNo, uv, HardwareSpec.STEP_UV) },
                debugMessage = { "curva.txt line $lineNo: $uv uV is not a multiple of ${HardwareSpec.STEP_UV} uV." }
            )
            coreRequire(
                uv >= HardwareSpec.FLOOR_UV,
                uiText = { CoreText.Res(CoreTextKey.FVMAP_LINE_BELOW_FLOOR, lineNo, uv, HardwareSpec.FLOOR_UV) },
                debugMessage = { "curva.txt line $lineNo: $uv uV is below the ${HardwareSpec.FLOOR_UV} uV floor." }
            )
            coreRequire(index !in out, { CoreText.Res(CoreTextKey.REPO_CURVA_FINGERPRINT_MISMATCH) }) {
                "Duplicate G3D index $index"
            }
            out[index] = CurvaPoint(index, mhz, uv)
        }
        coreRequire(
            out.size == levels,
            uiText = { CoreText.Res(CoreTextKey.FVMAP_COUNT_MISMATCH, levels, last, out.size) },
            debugMessage = { "curva.txt: expected $levels points (0..$last), found ${out.size}." }
        )
        return (0..last).map { out.getValue(it) }
    }

    fun activeCurveText(points: List<FvPoint>): String = buildString {
        appendLine("# G3D curve saved manually")
        appendLine(fingerprintHeader(points))
        points.forEach { appendLine("${it.index} ${it.rateKhz / 1000} ${it.curUv}") }
    }

    fun matchesTable(points: List<FvPoint>, curve: List<CurvaPoint>): Boolean {
        if (points.isEmpty() || points.size != curve.size) return false
        val floor = HardwareSpec.gpuFloorUv(points)
        return points.sortedBy { it.index }.withIndex().all { (i, point) ->
            val target = curve[i]
            point.domain == "G3D" && point.index == i && target.index == i &&
                target.mhz == point.rateKhz / 1000 && target.targetUv in floor..point.origUv
        }
    }

    /** Steps for te_curve's g3d= parameter: one per read G3D level (the module requires all levels). */
    fun computeCurveSteps(g3dPoints: List<FvPoint>, curva: List<CurvaPoint>): List<Int> {
        val byIdx = g3dPoints.associateBy { it.index }
        val curvaByIdx = curva.associateBy { it.index }
        return g3dPoints.map { it.index }.sorted().map { idx ->
            val orig = byIdx.getValue(idx).origUv
            val target = coreRequireNotNull(
                curvaByIdx[idx],
                uiText = { CoreText.Res(CoreTextKey.FVMAP_MISSING_INDEX, idx) },
                debugMessage = { "curva.txt does not contain G3D index $idx." }
            ).targetUv
            if (target < orig) {
                val drop = ((orig - target) / HardwareSpec.STEP_UV).coerceAtMost(HardwareSpec.MAX_GPU_DROP_STEPS)
                -drop
            } else {
                0
            }
        }
    }

    fun formatStepsParam(steps: List<Int>): String = steps.joinToString(",")

    /** Detects the origin of the current curva.txt from the header written by each generator. */
    fun detectCurvaSource(raw: String?): CurvaSource {
        if (raw.isNullOrBlank()) return CurvaSource(CurvaOrigin.MISSING)
        val comments = raw.lineSequence().map { it.trim() }.filter { it.startsWith("#") }.toList()
        val origin = when {
            comments.any { it.contains("Auto-Sweep", ignoreCase = true) } -> CurvaOrigin.AUTO_SWEEP
            comments.any { it.contains("manually", ignoreCase = true) || it.contains("manualmente", ignoreCase = true) } -> CurvaOrigin.MANUAL
            // Header of legacy bundled sample curves from early builds: never apply.
            comments.any { it.contains("Curva UV validada", ignoreCase = true) } -> CurvaOrigin.LEGACY
            else -> CurvaOrigin.CUSTOM
        }
        val fingerprint = comments.firstNotNullOfOrNull { line ->
            line.removePrefix("#").trim().takeIf { it.startsWith(FINGERPRINT_KEY) }
                ?.removePrefix(FINGERPRINT_KEY)?.trim()?.takeIf { it.isNotEmpty() }
        }
        return CurvaSource(origin, fingerprint)
    }

    private const val FINGERPRINT_KEY = "fvmap "

    /**
     * Fingerprint of the stock G3D table (frequency + original voltage at each level).
     *
     * Stock voltages come from each chip's ASV fuses, so two devices (or the same device after a
     * bootloader table change) yield different fingerprints. A curve stores the fingerprint where it
     * was measured and is only applied if it matches the live table.
     */
    fun fvmapFingerprint(points: List<FvPoint>): String? {
        val g3d = points.filter { it.domain == "G3D" }.sortedBy { it.index }
        if (g3d.isEmpty()) return null
        val crc = java.util.zip.CRC32()
        g3d.forEach { p -> crc.update("${p.index}:${p.rateKhz}:${p.origUv};".toByteArray(Charsets.US_ASCII)) }
        return "%08x".format(crc.value)
    }

    /** Header line with the fingerprint (empty when the table has not been read). */
    fun fingerprintHeader(points: List<FvPoint>): String =
        fvmapFingerprint(points)?.let { "# $FINGERPRINT_KEY$it" }.orEmpty()
}

enum class CurvaOrigin(val label: String) {
    AUTO_SWEEP("Auto-Sweep"),
    MANUAL("Manual"),
    LEGACY("Test curve"),
    CUSTOM("Unknown"),
    MISSING("No curve")
}

@Immutable
data class CurvaSource(
    val origin: CurvaOrigin,
    /** Fingerprint of the stock table where the curve was measured (missing on older curves). */
    val fingerprint: String? = null
) {
    /** Curve measured on this device via the Sweep tab (Auto-Sweep or manual Advanced tuning). */
    val calibrated: Boolean get() = origin == CurvaOrigin.AUTO_SWEEP || origin == CurvaOrigin.MANUAL
    val label: String get() = origin.label

    /** Whether the curve matches this stock table; null when fingerprint or live table is unavailable. */
    fun matches(liveFingerprint: String?): Boolean? =
        if (fingerprint == null || liveFingerprint == null) null else fingerprint == liveFingerprint
}
