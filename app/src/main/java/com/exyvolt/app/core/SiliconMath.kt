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
    val cleanStock: Map<String, Map<Int, Int>> = emptyMap()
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
    val MINMAX_TABLES: List<String> get() = DISPLAY_DOMAINS.map { "M" + it.first }

    private val OTHER_GROUP_LABELS = linkedMapOf(
        "NPU0" to "NPU0", "NPU1" to "NPU1", "INTSCI" to "SCI", "MFC" to "Vídeo", "MM1" to "Áudio/VPS",
        "CAM" to "Câmera", "DISP" to "Tela", "ICPU" to "ICPU"
    )

    fun marketingName(socId: String?): String? = when (socId?.uppercase()) {
        "S5E9965" -> "Exynos 2600"
        "S5E9955" -> "Exynos 2500"
        "S5E9945" -> "Exynos 2400"
        else -> null
    }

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
                groups[m.groupValues[1]] = m.groupValues[2].toInt()
                return@forEach
            }
            wordRe.find(line)?.let { m ->
                // ret != 0: SMC secure read failed; value is invalid.
                if (m.groupValues[2] == "0") words[m.groupValues[1].toInt(16) / 4] = m.groupValues[3].toLong(16)
                return@forEach
            }
            idRe.find(line)?.let { m -> ids[m.groupValues[1].toInt(16)] = m.groupValues[2].toLong(16) }
        }
        return TeAsvData(groups, words, ids)
    }

    data class AsvHeader(val tableVersion: Int, val asbVersion: Int, val asbG3Version: Int)

    /** Word A3 of struct asv_tbl_info: ASV table version (bits 0-6), ASB (8-14), ASB-G3 (28-31). */
    fun decodeHeader(w3: Long): AsvHeader = AsvHeader(
        tableVersion = (w3 and 0x7f).toInt(),
        asbVersion = ((w3 shr 8) and 0x7f).toInt(),
        asbG3Version = ((w3 shr 28) and 0xf).toInt()
    )

    private fun nibble(w: Long, i: Int): Int = ((w shr (4 * i)) and 0xf).toInt()

    /** Groups decoded from A0..A2 nibbles, matching struct asv_tbl_info (asv_s5e9965.h). */
    fun decodeOtpGroups(words: Map<Int, Long>): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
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
        return out
    }

    /**
     * Fused anchor voltages (uV) across the 8 anchors, highest frequency to lowest:
     * CPUCL3 in A4/A5 and CPUCL2 in A6/A7, one byte per anchor in 6.25 mV steps.
     */
    fun decodeFusedOtp(words: Map<Int, Long>): Map<String, List<Int>> {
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
        val maxMhz: Map<String, Int>
    )

    /**
     * Parses extraction script output: "#GROUPS n", "#T <table>", and numeric rows per table.
     * G3_ASVG_<version>: domain ID, 8 frequencies (MHz), 8 reference voltages (uV).
     * M<domain>: ASV version, table, min, max, boot, resume (MHz).
     */
    fun parseEctExtract(text: String, version: Int): EctSilicon {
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
        val maxMhz = linkedMapOf<String, Int>()
        DISPLAY_DOMAINS.forEach { (key, _) ->
            val row = tables["M$key"].orEmpty().firstOrNull { it.size >= 4 && it[0] == version.toLong() }
            row?.get(3)?.toInt()?.takeIf { it in 1..100_000 }?.let { maxMhz[key] = it }
        }
        return EctSilicon(groups, g3Name, g3Rows, maxMhz)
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
        profile: ChipProfile = ChipProfiles.current
    ): SiliconReport {
        // Decoders follow Exynos 2600 struct asv_tbl_info; running them on other chips yields garbage.
        val decode = profile.siliconDecode
        val header = if (decode) te.words[3]?.let(::decodeHeader) else null
        val otpGroups = if (decode) decodeOtpGroups(te.words) else emptyMap()
        val fused = if (decode) decodeFusedOtp(te.words) else emptyMap()
        val checks = mutableListOf<FvCheck>()
        val cleanStock = linkedMapOf<String, Map<Int, Int>>()
        var gpuStock: Map<Int, Int>? = null
        val shown = displayDomains(profile)

        val domains = shown.map { (key, label) ->
            val row = ect?.g3Rows?.firstOrNull { it.domainId == ACPM_DOMAIN_ID[key] }
            val fvDom = fvmap.filter { it.domain == key }
            val otp = fused[key]?.takeIf { row != null && it.size == row.freqsMhz.size }
            val bootRef = boot[key]

            val check = if (fvDom.isEmpty()) null else when {
                bootRef != null -> checkAgainstBoot(key, fvDom, bootRef)
                key == "G3D" && gpuTableUvByKhz.isNotEmpty() ->
                    checkAgainstBoot(key, fvDom, gpuTableUvByKhz.entries.sortedBy { it.key }.map { it.key to it.value })
                otp != null && row != null -> checkAboveFuses(key, fvDom, row.freqsMhz.mapIndexed { i, mhz -> mhz * 1000 to otp[i] })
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
            val anchors = row?.let { r ->
                r.freqsMhz.indices.mapNotNull { i ->
                    val mhz = r.freqsMhz[i]
                    val ref = r.voltsUv[i]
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
            referenceTable = ect?.takeIf { it.g3Rows.isNotEmpty() }?.g3Table,
            notes = notes,
            rawAsv = rawAsv,
            uvChecks = checks.filter { it.trust == FvTrust.SHIFTED || it.trust == FvTrust.ALTERED },
            cleanStock = cleanStock
        )
    }

    /** "CL0–CL3" / "CL1, G3D": compact domain names for single-line notices. */
    fun shortDomains(keys: List<String>): String {
        val short = keys.map { it.removePrefix("CPU") }
        val cl = short.filter { it.startsWith("CL") }.mapNotNull { it.removePrefix("CL").toIntOrNull() }.sorted()
        val clText = when {
            cl.size >= 3 && cl.last() - cl.first() == cl.size - 1 -> "CL${cl.first()}–CL${cl.last()}"
            else -> cl.joinToString(", ") { "CL$it" }
        }
        return (listOf(clText).filter { it.isNotEmpty() } + short.filterNot { it.startsWith("CL") }).joinToString(", ")
    }

    /** Compact ASV summary for reports: "ASV v7 · CL3 G6 · G3D G6 · MIF G7". */
    fun compactSummary(raw: String, profile: ChipProfile = ChipProfiles.current): String {
        val te = parseTeAsv(raw)
        val decode = profile.siliconDecode
        val groups = te.groups.ifEmpty { if (decode) decodeOtpGroups(te.words) else emptyMap() }
        val parts = mutableListOf<String>()
        if (decode) te.words[3]?.let { parts += "ASV v${decodeHeader(it).tableVersion}" }
        // Prime maps to cl3 on 2600 (CPUCL3) and 2400 (CPUCL2), or cl2 on 1580.
        listOf(profile.prime.domainName to profile.prime.key.uppercase(), "G3D" to "G3D", "MIF" to "MIF").forEach { (k, short) ->
            groups[k]?.let { parts += "$short G$it" }
        }
        return parts.joinToString(" · ")
    }
}
