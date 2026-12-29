package com.exyvolt.app.core

/**
 * GKI kernel ABI identity parsed from `uname -r` or a `.ko` vermagic string:
 * "6.12.69-android16-6-p888a996-abogkiS947BXXS6BZK1-4k" -> base 6.12, sublevel 69, branch
 * android16, KMI generation 6, 4k pages.
 *
 * Within the same KMI (base version + branch + generation), Google freezes the kernel ABI: an OTA
 * that only bumps sublevel or build preserves struct module and vmlinux symbol CRCs. Across KMIs
 * (e.g. 6.6 -> 6.12) everything changes and binary patching cannot bridge the gap.
 */
data class KernelKmi(
    val major: Int,
    val minor: Int,
    val sublevel: Int,
    val androidRelease: Int?,
    val generation: Int?,
    /** "4k", "16k"...: page size changes the ABI and is not interchangeable. */
    val pageSize: String?
) {
    val base: String get() = "$major.$minor"

    /** GKI branch as named by Google: "android16-6.12". */
    val branch: String get() = androidRelease?.let { "android$it-$base" } ?: base

    val label: String
        get() = buildString {
            append("$major.$minor.$sublevel")
            if (androidRelease != null) append(" · $branch")
            if (generation != null) append(" · KMI $generation")
            if (pageSize != null) append(" · $pageSize")
        }

    fun sameKmi(other: KernelKmi): Boolean =
        major == other.major && minor == other.minor &&
            androidRelease == other.androidRelease && generation == other.generation &&
            pagesMatch(other)

    /**
     * android14-6.1 release strings have no page suffix, and those bundles are 4k. For the running
     * kernel, [KmiMath.running] always fills in the real size, so nothing unknown passes as a match.
     */
    fun pagesMatch(other: KernelKmi): Boolean = (pageSize ?: "4k") == (other.pageSize ?: "4k")
}

/** Known Exynos chips by SoC model (ro.soc.model): flagships and chips with bundled module sets. */
object ExynosChips {
    private val names = mapOf(
        "s5e8845" to "Exynos 1480",
        "s5e8855" to "Exynos 1580",
        "s5e9925" to "Exynos 2200",
        "s5e9945" to "Exynos 2400",
        "s5e9955" to "Exynos 2500",
        "s5e9965" to "Exynos 2600"
    )

    fun name(soc: String?): String? = soc?.lowercase()?.let { names[it] }

    fun label(soc: String?): String {
        val s = soc?.lowercase()?.takeIf { it.isNotBlank() } ?: return "chip desconhecido"
        return names[s]?.let { "$it ($s)" } ?: s
    }
}

object KmiMath {

    private val RELEASE_RE = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-android(\d+)-(\d+))?""")
    private val PAGE_RE = Regex("""-(4k|16k|64k)$""")

    fun parse(releaseOrVermagic: String?): KernelKmi? {
        val release = releaseOrVermagic?.trim()?.removePrefix("vermagic=")?.substringBefore(' ')
            ?.takeIf { it.isNotEmpty() } ?: return null
        val g = RELEASE_RE.find(release)?.groupValues ?: return null
        val major = g[1].toIntOrNull() ?: return null
        val minor = g[2].toIntOrNull() ?: return null
        val sublevel = g[3].toIntOrNull() ?: return null
        return KernelKmi(
            major = major,
            minor = minor,
            sublevel = sublevel,
            androidRelease = g[4].toIntOrNull(),
            generation = g[5].toIntOrNull(),
            pageSize = PAGE_RE.find(release)?.groupValues?.get(1)
        )
    }

    /** KMI of the running kernel with the page size it reports ([pageBytes]); null if either is unreadable. */
    fun running(release: String?, pageBytes: Long): KernelKmi? {
        if (pageBytes < 4096 || pageBytes % 1024 != 0L) return null
        val actual = "${pageBytes / 1024}k"
        return parse(release)?.takeIf { it.pageSize == null || it.pageSize == actual }?.copy(pageSize = actual)
    }

    /**
     * Portion of vermagic actually compared by the kernel for CRC-versioned modules (same_magic()
     * skips the release string): "SMP preempt mod_unload modversions aarch64". Differing flags mean
     * an incompatible kernel configuration.
     */
    fun vermagicFlags(vermagic: String): String =
        vermagic.trim().substringAfter(' ', "").trim().replace(Regex("\\s+"), " ")

    /** Most frequent value and its count. */
    fun <T> mode(values: List<T>): Pair<T, Int>? =
        values.groupingBy { it }.eachCount().maxByOrNull { it.value }?.let { it.key to it.value }

    /**
     * Reasons NOT to adapt a module to the running kernel (empty = compatible).
     * [referenceVermagic] and [referenceThisModuleSize] come from the device's stock modules.
     */
    fun abiProblems(
        moduleVermagic: String,
        moduleThisModuleSize: Int,
        running: KernelKmi?,
        referenceVermagic: String?,
        referenceThisModuleSize: Int?
    ): List<String> {
        val problems = mutableListOf<String>()
        val built = parse(moduleVermagic)
        when {
            running == null -> problems += "versão do kernel em uso ilegível"
            built == null -> problems += "vermagic do módulo ilegível"
            built.base != running.base ->
                problems += "kernel ${running.base} e módulo compilado para ${built.base}: a adaptação binária não atravessa versões de kernel"
            built.androidRelease != running.androidRelease ->
                problems += "ramo GKI ${running.branch} e módulo de ${built.branch}"
            built.generation != running.generation ->
                problems += "geração KMI ${running.generation ?: "?"} no kernel e ${built.generation ?: "?"} no módulo"
            !built.pagesMatch(running) ->
                problems += "kernel com páginas de ${running.pageSize ?: "4k"} e módulo de ${built.pageSize ?: "4k"}"
        }
        if (referenceVermagic != null) {
            val ref = vermagicFlags(referenceVermagic)
            val mod = vermagicFlags(moduleVermagic)
            if (ref != mod) problems += "opções do kernel diferentes (\"$ref\" no aparelho, \"$mod\" no módulo)"
        }
        if (referenceThisModuleSize != null && referenceThisModuleSize != moduleThisModuleSize) {
            problems += "struct module com 0x${referenceThisModuleSize.toString(16)} bytes no kernel e " +
                "0x${moduleThisModuleSize.toString(16)} no módulo"
        }
        return problems
    }

    /** Localizable counterpart of [abiProblems] for UI display in Settings › Auto-Adapt. */
    fun abiProblemTexts(
        moduleVermagic: String,
        moduleThisModuleSize: Int,
        running: KernelKmi?,
        referenceVermagic: String?,
        referenceThisModuleSize: Int?
    ): List<CoreText> {
        val problems = mutableListOf<CoreText>()
        val built = parse(moduleVermagic)
        when {
            running == null -> problems += CoreText.Res(CoreTextKey.KMI_SET_KERNEL_UNREADABLE)
            built == null -> problems += CoreText.Res(CoreTextKey.KMI_ABI_VERMAGIC_UNREADABLE)
            built.base != running.base ->
                problems += CoreText.Res(CoreTextKey.KMI_ABI_BASE_MISMATCH, running.base, built.base)
            built.androidRelease != running.androidRelease ->
                problems += CoreText.Res(CoreTextKey.KMI_ABI_BRANCH_MISMATCH, running.branch, built.branch)
            built.generation != running.generation ->
                problems += CoreText.Res(CoreTextKey.KMI_ABI_GEN_MISMATCH, running.generation?.toString() ?: "?", built.generation?.toString() ?: "?")
            !built.pagesMatch(running) ->
                problems += CoreText.Res(CoreTextKey.KMI_ABI_PAGESIZE_MISMATCH, running.pageSize ?: "4k", built.pageSize ?: "4k")
        }
        if (referenceVermagic != null) {
            val ref = vermagicFlags(referenceVermagic)
            val mod = vermagicFlags(moduleVermagic)
            if (ref != mod) problems += CoreText.Res(CoreTextKey.KMI_ABI_FLAGS_MISMATCH, ref, mod)
        }
        if (referenceThisModuleSize != null && referenceThisModuleSize != moduleThisModuleSize) {
            problems += CoreText.Res(
                CoreTextKey.KMI_ABI_STRUCT_SIZE,
                referenceThisModuleSize.toString(16),
                moduleThisModuleSize.toString(16)
            )
        }
        return problems
    }

    // --- Origin of each imported symbol's CRC ---

    enum class CrcSource(val label: String) {
        DEVICE("lido de um módulo oficial do aparelho"),
        KMI_FROZEN("do kernel GKI, congelado pela KMI"),
        KERNEL_CHECKED("exportado por um módulo de boot do fornecedor: só o kernel confere, no insmod"),
        NO_CRC("sem CRC no módulo: o kernel só confere se existe"),
        NOT_EXPORTED("o kernel em uso não exporta")
    }

    /**
     * [exporter]: module exporting the symbol ("" = vmlinux), null if unknown.
     * [versioned]: whether the module carries a CRC for it in __versions.
     */
    data class SymbolStatus(val name: String, val source: CrcSource, val exporter: String?, val versioned: Boolean = true)

    /**
     * kallsyms lines filtered by "__ksymtab_": "0000000000000000 r __ksymtab_get_fvmap_base\t[exynos_esca]".
     * Returns symbol -> exporting module ("" = vmlinux). Addresses are zeroed (kptr_restrict), but
     * symbol names are enough to know who exports what.
     */
    fun parseKsymtabExports(kallsyms: String, wanted: Set<String>): Map<String, String> {
        val out = HashMap<String, String>()
        kallsyms.lineSequence().forEach { line ->
            val parts = line.trim().split(Regex("\\s+"))
            if (parts.size < 3) return@forEach
            val name = parts[2]
            if (!name.startsWith("__ksymtab_")) return@forEach
            val sym = name.removePrefix("__ksymtab_")
            if (sym !in wanted) return@forEach
            val mod = parts.getOrNull(3)?.removeSurrounding("[", "]").orEmpty()
            out.putIfAbsent(sym, mod)
        }
        return out
    }

    /**
     * Classifies each imported symbol by the source of the CRC that the adapted module will carry.
     * [needed]: symbols with CRCs in __versions; [unversioned]: remaining imports (existence check only).
     * [exports] null = kallsyms unreadable (exporter unknown).
     */
    fun classifySymbols(
        needed: Collection<String>,
        harvested: Set<String>,
        exports: Map<String, String>?,
        sameKmi: Boolean,
        unversioned: Collection<String> = emptyList()
    ): List<SymbolStatus> {
        val withCrc = needed.toSet()
        return (withCrc + unversioned).sorted().map { sym ->
            val exporter = exports?.get(sym)
            val source = when {
                exports != null && exporter == null -> CrcSource.NOT_EXPORTED
                sym !in withCrc -> CrcSource.NO_CRC
                sym in harvested -> CrcSource.DEVICE
                exporter == "" && sameKmi -> CrcSource.KMI_FROZEN
                else -> CrcSource.KERNEL_CHECKED
            }
            SymbolStatus(sym, source, exporter, versioned = sym in withCrc)
        }
    }

    /**
     * Symbols whose build-time CRC (in the bundled .ko __versions) differs from the device's stock
     * modules. For a build-exact set, any mismatch makes insmod reject the module; for others,
     * Auto-Adapt patches in the device CRC.
     */
    fun crcMismatches(built: Map<String, Long>, device: Map<String, Long>): List<String> =
        built.filter { (sym, crc) -> device[sym]?.let { (it and 0xffffffffL) != (crc and 0xffffffffL) } == true }
            .keys.sorted()

    // --- Bundled module sets (assets/modules/<set>/) ---

    /** All kernel modules recognized by the app. Sets omitting "modules=" in set.prop bundle all four. */
    val KNOWN_MODULES = listOf("te_curve", "te_gguard", "te_rail", "te_asv")

    /** set.prop "stage=validacao": modules are still undergoing chip validation (see [ModuleSetInfo]). */
    const val STAGE_VALIDATION = "validacao"

    /**
     * A set of `.ko` modules built for one KMI and validated on [socs].
     * [modules]: modules included in this set. When [stage] == [STAGE_VALIDATION], the app only
     * load-tests modules (read-only, no parameters) and attaches their output to the support log,
     * keeping the main UI locked until validated.
     */
    data class ModuleSetInfo(
        val dir: String,
        val vermagic: String,
        val socs: Set<String>,
        val modules: List<String> = KNOWN_MODULES,
        val stage: String? = null
    ) {
        val kmi: KernelKmi? get() = parse(vermagic)
        val validationOnly: Boolean get() = stage == STAGE_VALIDATION
    }

    sealed class SetChoice {
        data class Ready(val set: ModuleSetInfo) : SetChoice()
        data class Unsupported(
            val reason: String,
            val uiReason: CoreText = CoreText.Raw(reason)
        ) : SetChoice()
    }

    /** "key=value" per line; lines starting with # are comments. */
    fun parseSetManifest(text: String): Map<String, String> = text.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && !it.startsWith("#") && it.contains('=') }
        .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }

    fun manifestSocs(props: Map<String, String>): Set<String> =
        props["socs"].orEmpty().split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }.toSet()

    /** "modules=te_asv,te_curve": known modules in listed order; defaults to all when omitted. */
    fun manifestModules(props: Map<String, String>): List<String> =
        props["modules"]?.split(',')?.map { it.trim() }?.filter { it in KNOWN_MODULES }?.distinct()
            ?.takeIf { it.isNotEmpty() } ?: KNOWN_MODULES

    fun manifestStage(props: Map<String, String>): String? = props["stage"]?.trim()?.lowercase()?.ifEmpty { null }

    /**
     * Selects the module set for this device. SoC is checked first: modules read fvmap and firmware
     * SRAM layouts that vary per chip, so a set never runs on an unlisted SoC even if KMI matches.
     */
    fun chooseModuleSet(sets: List<ModuleSetInfo>, running: KernelKmi?, soc: String?): SetChoice {
        if (sets.isEmpty()) {
            return SetChoice.Unsupported("este APK não traz módulos", CoreText.Res(CoreTextKey.KMI_SET_NO_MODULES))
        }
        val socL = soc?.lowercase()?.takeIf { it.isNotBlank() }
        val forChip = sets.filter { socL != null && socL in it.socs }
        if (forChip.isEmpty()) {
            val known = sets.flatMap { it.socs }.distinct().joinToString { ExynosChips.label(it) }
            val chipLabel = ExynosChips.label(soc)
            return SetChoice.Unsupported(
                "ainda não há módulos para o $chipLabel. Eles leem a tabela de tensões e a SRAM do " +
                    "firmware, que mudam de um chip para outro. Hoje: $known",
                CoreText.Res(CoreTextKey.KMI_SET_CHIP_UNSUPPORTED, chipLabel, known)
            )
        }
        if (running == null) {
            return SetChoice.Unsupported("versão do kernel em uso ilegível", CoreText.Res(CoreTextKey.KMI_SET_KERNEL_UNREADABLE))
        }
        forChip.firstOrNull { it.kmi?.sameKmi(running) == true }?.let { return SetChoice.Ready(it) }
        val built = forChip.joinToString { s -> s.kmi?.let { "${it.branch} (KMI ${it.generation ?: "?"})" } ?: s.dir }
        val gen = running.generation?.toString() ?: "?"
        return SetChoice.Unsupported(
            "o kernel em uso é ${running.branch} (KMI $gen) e os módulos deste chip foram " +
                "compilados para $built. Entre KMIs diferentes mudam struct module e os CRCs, então é preciso " +
                "compilar os módulos para este kernel",
            CoreText.Res(CoreTextKey.KMI_SET_KMI_MISMATCH, running.branch, gen, built)
        )
    }

    // --- Translated kernel insmod refusal messages ---

    private val DISAGREES_RE = Regex("""disagrees about version of symbol (\S+)""")
    private val UNKNOWN_RE = Regex("""Unknown symbol (\S+)""")

    /**
     * [stderr]: insmod stderr followed by matching kernel log lines
     * ("te_curve: disagrees about version of symbol get_fvmap_base").
     */
    fun explainInsmodFailure(mod: String, stderr: String): String {
        DISAGREES_RE.find(stderr)?.let {
            return "O kernel recusou o $mod: o CRC de ${it.groupValues[1]} não confere com este firmware. " +
                "Rode o Auto-Adapt (Configurações)."
        }
        UNKNOWN_RE.find(stderr)?.let {
            return "O kernel recusou o $mod: ele não exporta ${it.groupValues[1]} (firmware ou chip diferente)."
        }
        if (stderr.contains("version magic", ignoreCase = true)) {
            return "O kernel recusou o $mod pelo vermagic. Rode o Auto-Adapt (Configurações)."
        }
        if (stderr.contains("File exists")) return "O $mod já estava carregado."
        val last = stderr.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
        return "Falha ao carregar o $mod${last?.let { ": $it" }.orEmpty()}"
    }

    /** Localizable counterpart of [explainInsmodFailure] for user-facing error banners and kernel test rows. */
    fun explainInsmodFailureUi(mod: String, stderr: String): CoreText {
        DISAGREES_RE.find(stderr)?.let {
            return CoreText.Res(CoreTextKey.KMI_INSMOD_CRC, mod, it.groupValues[1])
        }
        UNKNOWN_RE.find(stderr)?.let {
            return CoreText.Res(CoreTextKey.KMI_INSMOD_UNKNOWN_SYM, mod, it.groupValues[1])
        }
        if (stderr.contains("version magic", ignoreCase = true)) {
            return CoreText.Res(CoreTextKey.KMI_INSMOD_VERMAGIC, mod)
        }
        if (stderr.contains("File exists")) return CoreText.Res(CoreTextKey.KMI_INSMOD_EXISTS, mod)
        val last = stderr.lines().map { it.trim() }.lastOrNull { it.isNotEmpty() }
        return CoreText.Res(CoreTextKey.KMI_INSMOD_GENERIC, mod, last?.let { ": $it" }.orEmpty())
    }
}
