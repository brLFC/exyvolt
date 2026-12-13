package com.exyvolt.app.core

import androidx.compose.runtime.Immutable
import java.io.File
import java.util.Base64

/**
 * Named tuning profile capturing a complete device setup scoped strictly to one SoC:
 * saved GPU voltage curve (`curva.txt` contents, or null = stock), CPU/GPU clock bounds,
 * safe `sgpu` sub-governor, and SIOP state.
 */
@Immutable
data class TuningProfile(
    val id: String,
    val name: String,
    val soc: String,
    /** Raw validated `curva.txt` contents; null means restore stock GPU voltages. */
    val curvaText: String?,
    val gpuMinKhz: Int? = null,
    val gpuMaxKhz: Int? = null,
    /** `sgpu` sub-governor (`<devfreq>/interface/governor`); NEVER generic devfreq governor. */
    val gpuSubGov: String? = null,
    /** policyN -> (minKhz, maxKhz) */
    val cpuBounds: Map<String, Pair<Int, Int>> = emptyMap(),
    val siopDisabled: Boolean? = null,
    val createdAtMs: Long = System.currentTimeMillis(),
    val cpuCurve: List<FvPoint>? = null,
    val cpuGovernors: Map<String, String> = emptyMap()
) {
    val hasCurve: Boolean get() = !curvaText.isNullOrBlank()
}

/**
 * Pure-Kotlin codec and file persistence for named [TuningProfile] presets (zero external JSON
 * library dependencies, strict SoC scoping, and safe character sanitization).
 */
object TuningProfileStore {
    private const val LEGACY = "EXYVOLT_PROFILES_V1"
    private const val MAGIC = "EXYVOLT_PROFILES_V2"
    private const val FILE_NAME = "tuning_profiles.txt"
    private val BAD_NAME_CHARS = Regex("[\\r\\n|=;]+")

    fun sanitizeName(raw: String): String =
        raw.replace(BAD_NAME_CHARS, " ").trim().take(36)

    /** Encodes a list of profiles to a deterministic UTF-8 text payload. */
    fun encodeAll(profiles: List<TuningProfile>): String = buildString {
        appendLine(MAGIC)
        for (p in profiles) {
            val curvaB64 = p.curvaText?.takeIf { it.isNotBlank() }?.let {
                Base64.getEncoder().encodeToString(it.toByteArray(Charsets.UTF_8))
            }.orEmpty()
            val cpuSpec = p.cpuBounds.entries.sortedBy { it.key }.joinToString(",") { (pol, bounds) ->
                "$pol:${bounds.first}:${bounds.second}"
            }
            val siop = when (p.siopDisabled) {
                true -> "1"
                false -> "0"
                null -> ""
            }
            append(
                listOf(
                    p.id.replace("|", ""),
                    sanitizeName(p.name),
                    p.soc.trim().lowercase(),
                    p.gpuMinKhz?.toString().orEmpty(),
                    p.gpuMaxKhz?.toString().orEmpty(),
                    p.gpuSubGov?.trim().orEmpty().replace("|", ""),
                    cpuSpec,
                    siop,
                    p.createdAtMs.toString(),
                    curvaB64,
                    p.cpuCurve?.let(ProfileCurves::encode) ?: "-",
                    p.cpuGovernors.toSortedMap().entries.joinToString(",") { "${it.key}:${it.value}" }
                ).joinToString("|")
            ).append('\n')
        }
    }

    /** Decodes profiles saved by [encodeAll], silently skipping malformed rows. */
    fun decodeAll(raw: String?): List<TuningProfile> {
        if (raw.isNullOrBlank()) return emptyList()
        val lines = raw.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
        val legacy = lines.firstOrNull() == LEGACY
        if (!legacy && lines.firstOrNull() != MAGIC) return emptyList()
        return lines.drop(1).mapNotNull { line ->
            val f = line.split('|')
            if (f.size != (if (legacy) 10 else 12)) return@mapNotNull null
            val id = f[0].trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = sanitizeName(f[1]).takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val soc = f[2].trim().lowercase().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val cpuBounds = linkedMapOf<String, Pair<Int, Int>>()
            if (f[6].isNotBlank()) {
                f[6].split(',').forEach { entry ->
                    val parts = entry.split(':')
                    if (parts.size == 3) {
                        val pol = parts[0].trim()
                        val lo = parts[1].toIntOrNull()
                        val hi = parts[2].toIntOrNull()
                        if (pol.startsWith("policy") && lo != null && hi != null && lo in 1..hi) {
                            cpuBounds[pol] = lo to hi
                        }
                    }
                }
            }
            val siop = when (f[7].trim()) {
                "1" -> true
                "0" -> false
                else -> null
            }
            val curva = f[9].takeIf { it.isNotBlank() }?.let { b64 ->
                runCatching { String(Base64.getDecoder().decode(b64), Charsets.UTF_8) }.getOrNull()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            }
            val cpu = if (legacy || f[10] == "-") null else {
                runCatching { ProfileCurves.decode(f[10]) }.getOrNull() ?: return@mapNotNull null
            }
            val governors = if (legacy || f[11].isEmpty()) emptyMap() else f[11].split(',').associate {
                val parts = it.split(':')
                if (parts.size != 2 || !parts[0].startsWith("policy") || parts[1].isBlank()) return@mapNotNull null
                parts[0] to parts[1]
            }
            TuningProfile(
                cpuCurve = cpu,
                cpuGovernors = governors,                id = id,
                name = name,
                soc = soc,
                curvaText = curva,
                gpuMinKhz = f[3].toIntOrNull(),
                gpuMaxKhz = f[4].toIntOrNull(),
                gpuSubGov = f[5].ifBlank { null },
                cpuBounds = cpuBounds,
                siopDisabled = siop,
                createdAtMs = f[8].toLongOrNull() ?: 0L
            )
        }
    }

    fun loadForSoc(filesDir: File, soc: String): List<TuningProfile> {
        val file = File(filesDir, FILE_NAME)
        if (!file.exists()) return emptyList()
        val targetSoc = soc.trim().lowercase()
        return runCatching { decodeAll(file.readText(Charsets.UTF_8)) }
            .getOrDefault(emptyList())
            .filter { it.soc == targetSoc }
    }

    @Synchronized
    fun updateForSoc(
        filesDir: File,
        soc: String,
        change: (List<TuningProfile>) -> List<TuningProfile>
    ): List<TuningProfile> {
        val file = File(filesDir, FILE_NAME)
        val all = if (file.exists()) {
            val raw = file.readText()
            val decoded = decodeAll(raw)
            require(raw.lineSequence().firstOrNull() in setOf(MAGIC, LEGACY) &&
                raw.lineSequence().count { it.isNotBlank() } == decoded.size + 1)
            decoded
        } else emptyList()
        val (current, others) = all.partition { it.soc.equals(soc, ignoreCase = true) }
        val updated = change(current)
        require(updated.all { it.soc.equals(soc, ignoreCase = true) })
        saveAll(filesDir, others + updated)
        return updated
    }

    @Synchronized
    fun saveAll(filesDir: File, profiles: List<TuningProfile>) {
        val file = File(filesDir, FILE_NAME)
        file.writeAtomicText(encodeAll(profiles))
    }
}
