package com.exyvolt.app.core

import androidx.compose.runtime.Immutable

/**
 * Single ASV-G3 anchor frequency: ECT reference voltage and this chip's stock voltage.
 * On Exynos 2600, stock voltages are fused at 8 anchor frequencies per domain and firmware (ACPM/ESCA)
 * interpolates intermediate levels, producing fvmap's "orig" column.
 */
@Immutable
data class SiliconAnchor(val mhz: Int, val refUv: Int, val chipUv: Int?) {
    val marginUv: Int? get() = chipUv?.let { refUv - it }
}

/** How a domain's fvmap "orig" column compares against boot OPP reference. */
enum class FvTrust {
    /** Matches boot table: unmodified stock voltage. */
    CLEAN,
    /** All levels shifted by an equal step count (uniform UV applied prior to reading). */
    SHIFTED,
    /** Differs from reference without uniform pattern: table was modified before reading. */
    ALTERED,
    /** No reference available to verify against. */
    UNVERIFIED
}

@Immutable
data class FvCheck(
    val domain: String,
    val trust: FvTrust,
    /** SHIFTED: steps needed to return to stock (positive = fvmap was lower due to UV). */
    val offsetSteps: Int = 0,
    /** Number of reference points compared. */
    val compared: Int = 0
)

/** Provenance of a domain's stock voltage in the Silicon report. */
enum class StockSource(val label: String) {
    FVMAP("fvmap conferida"),
    CORRECTED("UV descontado"),
    SNAPSHOT("cópia de fábrica"),
    BOOT("tabela do boot"),
    FUSES("fusíveis"),
    UNVERIFIED("não conferida")
}

@Immutable
data class SiliconDomain(
    /** ACPM/ESCA domain name (CPUCL3, G3D...). */
    val key: String,
    val label: String,
    /** ASV group fused in this chip. */
    val group: Int?,
    /** Max frequency for this ASV version (ECT M<domain> table); anchors above it are excluded. */
    val maxMhz: Int?,
    val anchors: List<SiliconAnchor>,
    /** fvmap - fuse voltage at each anchor (uV); null for domains whose fuses te_asv does not read. */
    val otpDeltasUv: List<Int>? = null,
    /** Provenance of stock voltage; null for domains without voltage readings. */
    val source: StockSource? = null,
    /** Boot OPP check result for this domain; null if outside fvmap. */
    val check: FvCheck? = null
) {
    /** Verified stock voltage (included in overall average). */
    val trusted: Boolean get() = source != null && source != StockSource.UNVERIFIED

    /** Anchors with chip voltage within the frequency ceiling of this ASV version. */
    val measured: List<SiliconAnchor>
        get() = anchors.filter { it.chipUv != null && (maxMhz == null || it.mhz <= maxMhz) }

    /** Mean margin below ECT reference voltage (mV; positive = lower than reference). */
    val meanMarginMv: Double?
        get() = measured.takeIf { it.isNotEmpty() }?.map { (it.refUv - it.chipUv!!) / 1000.0 }?.average()

    val meanMarginPct: Double?
        get() = measured.takeIf { it.isNotEmpty() }?.map { (it.refUv - it.chipUv!!) * 100.0 / it.refUv }?.average()
}

@Immutable
data class SiliconReport(
    val socId: String?,
    val productId: String?,
    val evt: String?,
    val lotId: String?,
    val asvTableVersion: Int?,
    val asbVersion: Int?,
    /** ECT "NUM OF ASV GROUP" (groups range 0..n-1). */
    val groupCount: Int?,
    val domains: List<SiliconDomain>,
    /** ASV groups for blocks without exposed voltage tables (NPU, camera, display...), read from fuses. */
    val otherGroups: List<Pair<String, Int>>,
    /** Kernel API groups matching OTP fuses: (matched, compared). */
    val groupCheck: Pair<Int, Int>?,
    /** GPU dvfs_table - fvmap at anchor frequencies (uV); null if either reading is missing. */
    val gpuTableDeltasUv: List<Int>?,
    /** Reference table used (e.g. G3_ASVG_7); null if ECT was not read. */
    val referenceTable: String?,
    val notes: List<String>,
    val rawAsv: String,
    /** Domains whose fvmap arrived modified (UV applied before read). */
    val uvChecks: List<FvCheck> = emptyList(),
    /** Verified stock tables from this read (kHz -> uV) to persist as a clean snapshot. */
    val cleanStock: Map<String, Map<Int, Int>> = emptyMap(),
    /** Localizable counterpart of [notes] for UI display. */
    val noteTexts: List<CoreText> = notes.map { CoreText.Raw(it) }
) {
    val socName: String? get() = SiliconMath.marketingName(socId)

    /** Only domains with verified stock voltages contribute to the overall mean. */
    val measuredDomains: List<SiliconDomain> get() = domains.filter { it.meanMarginMv != null && it.trusted }

    val overallMarginMv: Double?
        get() = measuredDomains.mapNotNull { it.meanMarginMv }.takeIf { it.isNotEmpty() }?.average()

    val overallMarginPct: Double?
        get() = measuredDomains.mapNotNull { it.meanMarginPct }.takeIf { it.isNotEmpty() }?.average()
}

object SiliconMath {

    /** Domain index in Exynos 2600 ACPM table (acpm_dvfs_s5e9965.h) == column 0 of G3_ASVG tables. */
    val ACPM_DOMAIN_ID = mapOf(
        "MIF" to 0, "INT" to 1, "CPUCL0" to 2, "CPUCL1" to 3, "CPUCL2" to 4, "CPUCL3" to 5, "DSU" to 8, "G3D" to 10
    )

    /** Display order on the Silicon screen: chip clusters from Prime down to Little, then shared domains. */
    fun displayDomains(profile: ChipProfile): List<Pair<String, String>> =
        profile.clusters.reversed().map { it.domainName to it.siliconLabel } + listOf(
            "G3D" to "GPU · G3D",
            "DSU" to "DSU · cache L3",
            "MIF" to "MIF · memória",
            "INT" to "INT · barramento"
        )

    val DISPLAY_DOMAINS: List<Pair<String, String>> get() = displayDomains(ChipProfiles.current)

    /** ECT M<domain> tables: per-domain frequency ceiling by ASV version. */
    fun minMaxTables(profile: ChipProfile = ChipProfiles.current): List<String> =
        displayDomains(profile).map { "M" + it.first }

    /** ECT V<domain> tables: per-domain 4-anchor reference voltages by ASV version (2400/1580). */
    fun voltRefTables(profile: ChipProfile = ChipProfiles.current): List<String> =
        displayDomains(profile).map { "V" + it.first }

    val MINMAX_TABLES: List<String> get() = minMaxTables(ChipProfiles.current)

    private val OTHER_GROUP_LABELS = linkedMapOf(
        "NPU0" to "NPU0", "NPU1" to "NPU1", "NPU" to "NPU", "INTSCI" to "SCI",
        "MFC" to "Vídeo", "MM1" to "Áudio/VPS", "AUD" to "Áudio", "DSP" to "DSP",
        "CAM" to "Câmera", "DISP" to "Tela", "ICPU" to "ICPU",
        "CP" to "Modem", "CP_CPU" to "Modem CPU", "CP_MCW" to "MCW", "GNSS" to "GNSS"
    )

    fun marketingName(socId: String?): String? = ExynosChips.name(socId)

    // --- te_asv (OTP fuses, read-only) ---

    data class TeAsvData(
        /** Groups reported by kernel API (cal_asv_get_grp). */
        val groups: Map<String, Int>,
        /** ASV table words (0x10009000 + 4*i) indexed by i. */
        val words: Map<Int, Long>,
        /** ID block words (0x10000000 + offset) indexed by byte offset. */
        val idWords: Map<Int, Long>
    )

    private val groupRe = Regex("""^G (\S+) (-?\d+)$""")
    private val wordRe = Regex("""^A 0x([0-9a-fA-F]+) ret=(\d+) val=0x([0-9a-fA-F]+)""")
    private val idRe = Regex("""^I 0x([0-9a-fA-F]+) val=0x([0-9a-fA-F]+)""")

    /** Accepts raw dmesg lines ("[...] te_asv G MIF 7") or stripped lines ("G MIF 7"). */
    fun parseTeAsv(raw: String): TeAsvData {
        val groups = linkedMapOf<String, Int>()
        val words = sortedMapOf<Int, Long>()
        val ids = sortedMapOf<Int, Long>()
        raw.lineSequence().map { it.substringAfter("te_asv").trim() }.forEach { line ->
            groupRe.find(line)?.let { m ->
                m.groupValues[2].toIntOrNull()?.let { groups[m.groupValues[1]] = it }
                return@forEach
            }
            wordRe.find(line)?.let { m ->
                // ret != 0: SMC secure read failed; value is invalid.
                if (m.groupValues[2] == "0") {
                    val off = m.groupValues[1].toIntOrNull(16)
                    val v = m.groupValues[3].toLongOrNull(16)
                    if (off != null && v != null) words[off / 4] = v
                }
                return@forEach
            }
            idRe.find(line)?.let { m ->
                val off = m.groupValues[1].toIntOrNull(16)
                val v = m.groupValues[2].toLongOrNull(16)
                if (off != null && v != null) ids[off] = v
            }
        }
        return TeAsvData(groups, words, ids)
    }

    data class AsvHeader(val tableVersion: Int, val asbVersion: Int, val asbG3Version: Int)

    /**
     * Word A3 of `struct asv_tbl_info`: ASV table version (bits 0-6), ASB (8-14), and G3/ASV-G
     * version (bits 28-31 on 2600; bits 16-19 on 2400/1580). Exynos 2400 promotes version 0 to 3
     * matching `asv_s5e9945.h`.
     */
    fun decodeHeader(w3: Long, layout: AsvLayout = AsvLayout.EXYNOS_2600): AsvHeader {
        val rawVer = (w3 and 0x7f).toInt()
        val ver = if (layout == AsvLayout.EXYNOS_2400 && rawVer == 0) 3 else rawVer
        val gVer = if (layout == AsvLayout.EXYNOS_2600) ((w3 shr 28) and 0xf).toInt() else ((w3 shr 16) and 0xf).toInt()
        return AsvHeader(
            tableVersion = ver,
            asbVersion = ((w3 shr 8) and 0x7f).toInt(),
            asbG3Version = gVer
        )
    }

    private fun nibble(w: Long, i: Int): Int = ((w shr (4 * i)) and 0xf).toInt()

    /**
     * Groups decoded from A0..A2 nibbles, matching `struct asv_tbl_info` for each SoC:
     * - 2600 (`asv_s5e9965.h`): direct 4-bit nibbles.
     * - 2400 (`asv_s5e9945.h`): direct 4-bit nibbles across 21 domains.
     * - 1580 (`asv_s5e8855.h`): base group + `*_modify_group` nibble (`asv_get_grp`).
     * - 1480 (`asv_s5e8845.h`): base group + `*_modify_group` nibble (`CPUCL1` big, `CPUCL0` little).
     */
    fun decodeOtpGroups(words: Map<Int, Long>, layout: AsvLayout = AsvLayout.EXYNOS_2600): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        when (layout) {
            AsvLayout.EXYNOS_2600 -> {
                words[0]?.let { a0 ->
                    out["CPUCL3"] = nibble(a0, 0)
                    out["CPUCL2"] = nibble(a0, 1)
                    out["CPUCL0"] = nibble(a0, 2) // midlf1
                    out["CPUCL1"] = nibble(a0, 3) // midlf0
                    out["DSU"] = nibble(a0, 4)
                    out["G3D"] = nibble(a0, 5)
                    out["NPU1"] = nibble(a0, 7)
                }
                words[1]?.let { a1 ->
                    out["NPU0"] = nibble(a1, 0)
                    out["MIF"] = nibble(a1, 1)
                    out["INTSCI"] = nibble(a1, 2)
                    out["INT"] = nibble(a1, 3)
                    out["MFC"] = nibble(a1, 4)
                    out["MM1"] = nibble(a1, 5)
                    out["CAM"] = nibble(a1, 6)
                    out["DISP"] = nibble(a1, 7)
                }
                words[2]?.let { a2 -> out["ICPU"] = nibble(a2, 0) }
            }
            AsvLayout.EXYNOS_2400 -> {
                words[0]?.let { a0 ->
                    out["CPUCL2"] = nibble(a0, 0) // bigcpu
                    out["CPUCL1H"] = nibble(a0, 1) // midhcpu
                    out["CPUCL1L"] = nibble(a0, 2) // midlcpu
                    out["CPUCL0"] = nibble(a0, 3) // littlecpu
                    out["DSU"] = nibble(a0, 4)
                    out["G3D"] = nibble(a0, 5)
                    out["CP_CPU"] = nibble(a0, 6)
                    out["CP"] = nibble(a0, 7)
                }
                words[1]?.let { a1 ->
                    out["NPU0"] = nibble(a1, 0)
                    out["NPU1"] = nibble(a1, 1)
                    out["MIF"] = nibble(a1, 2)
                    out["INT"] = nibble(a1, 3)
                    out["INTSCI"] = nibble(a1, 4)
                    out["CAM"] = nibble(a1, 5)
                    out["DSP"] = nibble(a1, 6)
                    out["AUD"] = nibble(a1, 7)
                }
                words[2]?.let { a2 ->
                    out["DISP"] = nibble(a2, 0)
                    out["ICPU"] = nibble(a2, 1)
                    out["CP_MCW"] = nibble(a2, 2)
                    out["GNSS"] = nibble(a2, 3)
                    out["ALIVE"] = nibble(a2, 4)
                }
            }
            AsvLayout.EXYNOS_1580 -> {
                val a2 = words[2] ?: 0L
                words[0]?.let { a0 ->
                    out["CPUCL2"] = nibble(a0, 0) + nibble(a2, 0) // bigcpu
                    out["CPUCL1"] = nibble(a0, 1) + nibble(a2, 1) // midcpu
                    out["CPUCL0"] = nibble(a0, 2) + nibble(a2, 2) // littlecpu
                    out["G3D"] = nibble(a0, 3) + nibble(a2, 3)
                    out["MIF"] = nibble(a0, 4) + nibble(a2, 4)
                    out["INT"] = nibble(a0, 5) + nibble(a2, 5)
                    out["CAM"] = nibble(a0, 6) + nibble(a2, 6)
                    out["NPU"] = nibble(a0, 7) + nibble(a2, 7)
                }
                words[1]?.let { a1 ->
                    out["CP_CPU"] = nibble(a1, 0) + nibble(a1, 7)
                    out["CP"] = nibble(a1, 1) + nibble(a1, 6)
                    out["DSU"] = nibble(a1, 2) + nibble(a1, 5)
                    out["INTSCI"] = nibble(a1, 3) + nibble(a1, 4)
                }
            }
            AsvLayout.EXYNOS_1480 -> {
                val a2 = words[2] ?: 0L
                words[0]?.let { a0 ->
                    out["CPUCL1"] = nibble(a0, 0) + nibble(a2, 0) // bigcpu (nibble 1 reserved)
                    out["CPUCL0"] = nibble(a0, 2) + nibble(a2, 2) // littlecpu
                    out["G3D"] = nibble(a0, 3) + nibble(a2, 3)
                    out["MIF"] = nibble(a0, 4) + nibble(a2, 4)
                    out["INT"] = nibble(a0, 5) + nibble(a2, 5)
                    out["CAM"] = nibble(a0, 6) + nibble(a2, 6)
                    out["NPU"] = nibble(a0, 7) + nibble(a2, 7)
                }
                words[1]?.let { a1 ->
                    out["CP_CPU"] = nibble(a1, 0) + nibble(a1, 7)
                    out["CP"] = nibble(a1, 1) + nibble(a1, 6)
                    out["DSU"] = nibble(a1, 2) + nibble(a1, 5)
                    out["INTSCI"] = nibble(a1, 3) + nibble(a1, 4)
                }
            }
            AsvLayout.NONE -> Unit
        }
        return out
    }

    /**
     * Fused anchor voltages (uV) across the 8 anchors, highest frequency to lowest (Exynos 2600):
     * CPUCL3 in A4/A5 and CPUCL2 in A6/A7, one byte per anchor in 6.25 mV steps.
     */
    fun decodeFusedOtp(words: Map<Int, Long>, layout: AsvLayout = AsvLayout.EXYNOS_2600): Map<String, List<Int>> {
        if (layout != AsvLayout.EXYNOS_2600) return emptyMap()
        fun bytes(w: Long) = (0 until 4).map { ((w shr (8 * it)) and 0xff).toInt() * HardwareSpec.STEP_UV }
        val out = linkedMapOf<String, List<Int>>()
        val a4 = words[4]
        val a5 = words[5]
        val a6 = words[6]
        val a7 = words[7]
        if (a4 != null && a5 != null) out["CPUCL3"] = bytes(a4) + bytes(a5)
        if (a6 != null && a7 != null) out["CPUCL2"] = bytes(a6) + bytes(a7)
        return out.filterValues { list -> list.all { it > 0 } }
    }

    // --- ECT (extracted on-device) ---

    data class G3Row(val domainId: Int, val freqsMhz: List<Int>, val voltsUv: List<Int>)

    data class EctSilicon(
        val groupCount: Int?,
        val g3Table: String,
        val g3Rows: List<G3Row>,
        val maxMhz: Map<String, Int>,
        /** Per-domain 4-anchor reference voltages from ECT V<domain> tables (Exynos 2400 / 1580). */
        val domainAnchors: Map<String, Pair<List<Int>, List<Int>>> = emptyMap()
    ) {
        val hasAnchors: Boolean get() = g3Rows.isNotEmpty() || domainAnchors.isNotEmpty()
        val hasAnyData: Boolean get() = groupCount != null || hasAnchors || maxMhz.isNotEmpty()
    }

    /**
     * Parses extraction script output: "#GROUPS n", "#T <table>", and numeric rows per table.
     * - G3_ASVG_<version>: domain ID, 8 frequencies (MHz), 8 reference voltages (uV) (Exynos 2600).
     * - V<domain>: ASV version, 4 frequencies (MHz), 4 reference voltages (uV) (Exynos 2400/1580).
     * - M<domain>: ASV version, table, min, max, boot, resume (MHz).
     */
    fun parseEctExtract(text: String, version: Int, profile: ChipProfile = ChipProfiles.current): EctSilicon {
        var groups: Int? = null
        var current: String? = null
        val tables = linkedMapOf<String, MutableList<List<Long>>>()
        text.lineSequence().map { it.trim() }.forEach { line ->
            when {
                line.startsWith("#GROUPS") -> groups = line.substringAfter("#GROUPS").trim().toIntOrNull()
                line.startsWith("#T ") -> {
                    val name = line.substringAfter("#T ").trim()
                    current = name
                    tables.getOrPut(name) { mutableListOf() }
                }
                line.isEmpty() || line.startsWith("#") -> Unit
                else -> {
                    val name = current ?: return@forEach
                    val nums = line.split(Regex("\\s+")).mapNotNull { it.toLongOrNull() }
                    if (nums.isNotEmpty()) tables[name]?.add(nums)
                }
            }
        }
        val g3Name = "G3_ASVG_$version"
        val g3Rows = tables[g3Name].orEmpty().filter { it.size >= 17 }.map { r ->
            G3Row(r[0].toInt(), r.subList(1, 9).map { it.toInt() }, r.subList(9, 17).map { it.toInt() })
        }
        val shown = displayDomains(profile)
        val domainAnchors = linkedMapOf<String, Pair<List<Int>, List<Int>>>()
        shown.forEach { (key, _) ->
            val row = tables["V$key"].orEmpty().firstOrNull { it.size >= 9 && it[0] == version.toLong() }
            if (row != null) {
                val freqs = row.subList(1, 5).map { it.toInt() }
                val volts = row.subList(5, 9).map { it.toInt() }
                if (freqs.any { it > 0 } && volts.any { it > 0 }) domainAnchors[key] = freqs to volts
            }
        }
        val maxMhz = linkedMapOf<String, Int>()
        shown.forEach { (key, _) ->
            val row = tables["M$key"].orEmpty().firstOrNull { it.size >= 4 && it[0] == version.toLong() }
            row?.get(3)?.toInt()?.takeIf { it in 1..100_000 }?.let { maxMhz[key] = it }
        }
        val refName = if (g3Rows.isEmpty() && domainAnchors.isNotEmpty()) "V* (ASV v$version)" else g3Name
        return EctSilicon(groups, refName, g3Rows, maxMhz, domainAnchors)
    }

    // --- Boot OPP reference (debugfs/opp) and fvmap verification ---

    /**
     * Domain for a /sys/kernel/debug/opp subdirectory. cpufreq, devfreq, and GPU drivers register
     * these tables at probe time before any boot module loads, and nothing in the app modifies them.
     */
    fun oppDirDomain(dir: String, cpuDirs: Map<String, String>): String? = when {
        dir in cpuDirs -> cpuDirs[dir]
        dir.contains("sgpu") -> "G3D"
        dir.contains("dsufreq") -> "DSU"
        dir.endsWith("devfreq_mif") -> "MIF"
        dir.endsWith("devfreq_int") -> "INT"
        else -> null
    }

    /** "O <dir> <freq> <uV>" lines -> domain -> (kHz, uV). CPU freq is in Hz; devfreq/sgpu in kHz. */
    fun parseBootOpp(raw: String, cpuDirs: Map<String, String>): Map<String, List<Pair<Int, Int>>> {
        val out = linkedMapOf<String, java.util.TreeMap<Int, Int>>()
        raw.lineSequence().forEach { ln ->
            val p = ln.trim().split(Regex("\\s+"))
            if (p.size < 4 || p[0] != "O") return@forEach
            val dom = oppDirDomain(p[1], cpuDirs) ?: return@forEach
            val f = p[2].toLongOrNull() ?: return@forEach
            val uv = p[3].toIntOrNull()?.takeIf { it > 0 } ?: return@forEach
            val khz = (if (f >= 10_000_000L) f / 1000L else f).toInt()
            out.getOrPut(dom) { java.util.TreeMap() }[khz] = uv
        }
        return out.mapValues { (_, m) -> m.entries.map { it.key to it.value } }.filterValues { it.isNotEmpty() }
    }

    private fun origPoints(fv: List<FvPoint>): List<Pair<Int, Int>> =
        fv.associate { it.rateKhz to it.origUv }.entries.sortedBy { it.key }.map { it.key to it.value }

    /**
     * Compares a domain's fvmap "orig" column against a boot OPP table. The driver constructs OPP by
     * linearly interpolating fvmap and rounding up to PMIC step, so a clean stock fvmap matches every
     * in-range reference point with zero residual; even a 1-step UV shows up.
     */
    fun checkAgainstBoot(domain: String, fv: List<FvPoint>, boot: List<Pair<Int, Int>>?): FvCheck {
        val pts = origPoints(fv.filter { it.domain == domain })
        if (pts.size < 2 || boot.isNullOrEmpty()) return FvCheck(domain, FvTrust.UNVERIFIED)
        val lo = pts.first().first
        val hi = pts.last().first
        val ref = boot.filter { it.first in lo..hi }
        if (ref.isEmpty()) return FvCheck(domain, FvTrust.UNVERIFIED)
        fun residuals(table: List<Pair<Int, Int>>) = ref.map { (f, v) -> v - (PowerMath.interpCeil(table, f) ?: v) }
        val r = residuals(pts)
        if (r.all { it == 0 }) return FvCheck(domain, FvTrust.CLEAN, compared = ref.size)
        val median = r.sorted()[r.size / 2]
        val k = Math.round(median.toDouble() / HardwareSpec.STEP_UV).toInt()
        if (k != 0) {
            val shifted = pts.map { it.first to it.second + k * HardwareSpec.STEP_UV }
            if (residuals(shifted).all { it == 0 }) return FvCheck(domain, FvTrust.SHIFTED, offsetSteps = k, compared = ref.size)
        }
        return FvCheck(domain, FvTrust.ALTERED, compared = ref.size)
    }

    /**
     * Fuse-based check when boot OPP is unavailable: firmware may add margin above fuses, never
     * subtract. fvmap below a fuse at any anchor proves UV was applied prior to reading.
     */
    fun checkAboveFuses(domain: String, fv: List<FvPoint>, fusedByKhz: List<Pair<Int, Int>>): FvCheck {
        val orig = fv.filter { it.domain == domain }.associate { it.rateKhz to it.origUv }
        val pairs = fusedByKhz.mapNotNull { (khz, fuse) -> orig[khz]?.let { fuse - it } }
        if (pairs.isEmpty()) return FvCheck(domain, FvTrust.UNVERIFIED)
        return FvCheck(domain, if (pairs.all { it <= 0 }) FvTrust.CLEAN else FvTrust.ALTERED, compared = pairs.size)
    }

    /** Verified stock table (kHz -> uV) permitted by [check]; null if fvmap cannot be trusted. */
    fun trustedStock(fv: List<FvPoint>, check: FvCheck): Map<Int, Int>? = when (check.trust) {
        FvTrust.CLEAN -> fv.associate { it.rateKhz to it.origUv }
        FvTrust.SHIFTED -> fv.associate { it.rateKhz to it.origUv + check.offsetSteps * HardwareSpec.STEP_UV }
        else -> null
    }

    // --- Report assembly ---

    /**
     * Combines chip identity, fuses, ECT reference, and verified stock voltage into a report.
     * Stock voltage is never taken from a UV-modified table: fvmap is accepted only when verified
     * against [boot] (boot OPP; plus sgpu dvfs_table for GPU) or fuses. If altered, falls back to
     * uniform shift correction, saved clean [snapshot], or exact boot/fuse points. Domains without a
     * reference are marked unverified and excluded from the mean.
     */
    fun buildReport(
        chip: Map<String, String>,
        te: TeAsvData,
        ect: EctSilicon?,
        fvmap: List<FvPoint>,
        gpuTableUvByKhz: Map<Int, Int>,
        rawAsv: String,
        notes: List<String>,
        boot: Map<String, List<Pair<Int, Int>>> = emptyMap(),
        snapshot: Map<String, Map<Int, Int>> = emptyMap(),
        profile: ChipProfile = ChipProfiles.current,
        noteTexts: List<CoreText> = notes.map { CoreText.Raw(it) }
    ): SiliconReport {
        val layout = profile.asvLayout
        val decode = profile.siliconDecode
        val header = if (decode) te.words[3]?.let { decodeHeader(it, layout) } else null
        val otpGroups = if (decode) decodeOtpGroups(te.words, layout) else emptyMap()
        val fused = if (decode) decodeFusedOtp(te.words, layout) else emptyMap()
        val checks = mutableListOf<FvCheck>()
        val cleanStock = linkedMapOf<String, Map<Int, Int>>()
        var gpuStock: Map<Int, Int>? = null
        val shown = displayDomains(profile)

        val domains = shown.map { (key, label) ->
            val refPair = ect?.g3Rows?.firstOrNull { it.domainId == ACPM_DOMAIN_ID[key] }?.let { it.freqsMhz to it.voltsUv }
                ?: ect?.domainAnchors?.get(key)
            val fvDom = fvmap.filter { it.domain == key }
            val otp = fused[key]?.takeIf { refPair != null && it.size == refPair.first.size }
            val bootRef = boot[key]

            val check = if (fvDom.isEmpty()) null else when {
                bootRef != null -> checkAgainstBoot(key, fvDom, bootRef)
                key == "G3D" && gpuTableUvByKhz.isNotEmpty() ->
                    checkAgainstBoot(key, fvDom, gpuTableUvByKhz.entries.sortedBy { it.key }.map { it.key to it.value })
                otp != null && refPair != null -> checkAboveFuses(key, fvDom, refPair.first.mapIndexed { i, mhz -> mhz * 1000 to otp[i] })
                else -> FvCheck(key, FvTrust.UNVERIFIED)
            }
            check?.let { checks += it }
            val corrected = check?.let { trustedStock(fvDom, it) }
            val (stock, source) = when {
                check == null -> null to null
                corrected != null -> corrected to (if (check.trust == FvTrust.CLEAN) StockSource.FVMAP else StockSource.CORRECTED)
                snapshot[key] != null -> snapshot.getValue(key) to StockSource.SNAPSHOT
                check.trust == FvTrust.UNVERIFIED -> fvDom.associate { it.rateKhz to it.origUv } to StockSource.UNVERIFIED
                else -> null to null
            }
            // Save stock snapshot only when confirmed by boot table (fuses miss small UVs above fused voltage).
            val checkedByBoot = bootRef != null || (key == "G3D" && gpuTableUvByKhz.isNotEmpty())
            if (check?.trust == FvTrust.CLEAN && corrected != null && checkedByBoot) cleanStock[key] = corrected
            if (key == "G3D" && source != null && source != StockSource.UNVERIFIED) gpuStock = stock

            val bootExact = bootRef?.toMap()
            var fromBoot = 0
            var fromFuse = 0
            val anchors = refPair?.let { (freqsMhz, voltsUv) ->
                freqsMhz.indices.mapNotNull { i ->
                    val mhz = freqsMhz[i]
                    val ref = voltsUv[i]
                    if (mhz <= 0 || ref <= 0) return@mapNotNull null
                    val khz = mhz * 1000
                    // Stock sources by priority: verified table, exact boot OPP point, fuse, dvfs_table.
                    val chipUv = stock?.get(khz)
                        ?: bootExact?.get(khz)?.also { fromBoot++ }
                        ?: (if (stock == null) otp?.get(i) else null)?.also { fromFuse++ }
                        ?: (if (key == "G3D") gpuTableUvByKhz[khz] else null)?.also { fromBoot++ }
                    SiliconAnchor(mhz, ref, chipUv)
                }
            }.orEmpty()
            val finalSource = source ?: when {
                fromBoot > 0 -> StockSource.BOOT
                fromFuse > 0 -> StockSource.FUSES
                else -> null
            }

            val otpDeltas = if (otp != null && stock != null && source != StockSource.UNVERIFIED &&
                anchors.size == otp.size && anchors.all { stock[it.mhz * 1000] != null }
            ) {
                anchors.mapIndexed { i, a -> stock.getValue(a.mhz * 1000) - otp[i] }
            } else {
                null
            }
            SiliconDomain(key, label, te.groups[key] ?: otpGroups[key], ect?.maxMhz?.get(key), anchors, otpDeltas, finalSource, check)
        }

        val compared = shown.mapNotNull { (k, _) ->
            val api = te.groups[k]
            val otp = otpGroups[k]
            if (api != null && otp != null) api == otp else null
        }
        val gpuAnchors = domains.firstOrNull { it.key == "G3D" }?.anchors.orEmpty()
        val gpuDeltas = gpuStock?.let { st ->
            gpuAnchors.mapNotNull { a ->
                val t = gpuTableUvByKhz[a.mhz * 1000]
                val f = st[a.mhz * 1000]
                if (t != null && f != null) t - f else null
            }.takeIf { it.isNotEmpty() && it.size == gpuAnchors.size }
        }

        return SiliconReport(
            socId = chip["soc_id"]?.takeIf { it.isNotBlank() },
            productId = chip["product_id"]?.takeIf { it.isNotBlank() },
            evt = chip["evt_ver"]?.takeIf { it.isNotBlank() },
            lotId = chip["lot_id"]?.takeIf { it.isNotBlank() },
            asvTableVersion = header?.tableVersion,
            asbVersion = header?.asbVersion,
            groupCount = ect?.groupCount,
            domains = domains,
            otherGroups = OTHER_GROUP_LABELS.mapNotNull { (k, label) -> otpGroups[k]?.let { label to it } },
            groupCheck = compared.takeIf { it.isNotEmpty() }?.let { c -> c.count { it } to c.size },
            gpuTableDeltasUv = gpuDeltas,
            referenceTable = ect?.takeIf { it.hasAnchors }?.g3Table,
            notes = notes,
            rawAsv = rawAsv,
            uvChecks = checks.filter { it.trust == FvTrust.SHIFTED || it.trust == FvTrust.ALTERED },
            cleanStock = cleanStock,
            noteTexts = noteTexts
        )
    }

    /** "CL0–CL3" / "CL1, G3D": compact domain names for single-line notices. */
    fun shortDomains(keys: List<String>): String {
        val short = keys.map { it.removePrefix("CPU") }.distinct()
        val cl = mutableListOf<Int>()
        val other = mutableListOf<String>()
        short.forEach { s ->
            val n = if (s.startsWith("CL")) s.removePrefix("CL").toIntOrNull() else null
            if (n != null) cl += n else other += s
        }
        cl.sort()
        val clText = when {
            cl.size >= 3 && cl.last() - cl.first() == cl.size - 1 -> "CL${cl.first()}–CL${cl.last()}"
            else -> cl.joinToString(", ") { "CL$it" }
        }
        return (listOf(clText).filter { it.isNotEmpty() } + other).joinToString(", ")
    }

    /** Compact ASV summary for reports: "ASV v7 · CL3 G6 · G3D G6 · MIF G7". */
    fun compactSummary(raw: String, profile: ChipProfile = ChipProfiles.current): String {
        val te = parseTeAsv(raw)
        val decode = profile.siliconDecode
        val groups = te.groups.ifEmpty { if (decode) decodeOtpGroups(te.words, profile.asvLayout) else emptyMap() }
        val parts = mutableListOf<String>()
        if (decode) te.words[3]?.let { parts += "ASV v${decodeHeader(it, profile.asvLayout).tableVersion}" }
        // Prime maps to cl3 on 2600 (CPUCL3) and 2400 (CPUCL2), or cl2 on 1580.
        listOf(profile.prime.domainName to profile.prime.key.uppercase(), "G3D" to "G3D", "MIF" to "MIF").forEach { (k, short) ->
            groups[k]?.let { parts += "$short G$it" }
        }
        return parts.joinToString(" · ")
    }
}
