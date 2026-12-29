package com.exyvolt.app.core

import android.content.Context
import android.os.Build
import android.system.Os
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder

data class ElfSection(
    val name: String,
    val offset: Int,
    val size: Int
)

data class ElfModuleInfo(
    val vermagic: String,
    val vermagicFileOffset: Int,
    val vermagicSlotBytes: Int,
    val thisModuleSize: Int,
    val versionsOffset: Int,
    val versionsSize: Int,
    /** __versions entries: symbol -> CRC. */
    val symbols: Map<String, Long>,
    /**
     * All undefined GLOBAL/WEAK symbols from .symtab. Some lack __versions entries (vendor boot
     * modules like get_fvmap_base): the kernel accepts them without CRC checks, provided they exist.
     */
    val imports: Set<String> = emptySet()
) {
    /** Everything the kernel must resolve to load the module (module_layout comes from __versions). */
    val allImports: Set<String> get() = symbols.keys + imports
}

/** Snapshot collected by Auto-Adapt from the running kernel and device stock modules. */
data class KernelAbiSnapshot(
    val unameRelease: String,
    val kmi: KernelKmi?,
    /** Most common vermagic and struct module size across scanned stock modules. */
    val referenceVermagic: String?,
    val referenceThisModuleSize: Int?,
    /** Count of scanned stock modules agreeing with the reference. */
    val referenceAgreeing: Int,
    val officialScanned: Int,
    val officialTotal: Int,
    val harvestedCrcs: Map<String, Long>,
    /** Symbol -> exporting module ("" = vmlinux); null if kallsyms could not be read. */
    val exports: Map<String, String>?
)

data class ModuleAdaptResult(
    val name: String,
    val ready: Boolean,
    val problems: List<String> = emptyList(),
    /** __versions entries whose CRC came from a device stock module. */
    val deviceCrcs: Int = 0,
    val symbols: Int = 0,
    val problemTexts: List<CoreText> = problems.map { CoreText.Raw(it) }
)

data class AdaptReport(
    val kernelRelease: String,
    val kmi: KernelKmi?,
    val soc: String?,
    val moduleSet: KmiMath.ModuleSetInfo?,
    /** Populated when no bundled module set matches this chip/kernel. */
    val unsupportedReason: String?,
    val abi: KernelAbiSnapshot?,
    val symbols: List<KmiMath.SymbolStatus>,
    val modules: List<ModuleAdaptResult>,
    val elapsedMs: Long,
    /** __versions CRCs compared against stock modules: count compared and mismatching symbol names. */
    val crcCompared: Int = 0,
    val crcMismatches: List<String> = emptyList(),
    val unsupportedReasonUi: CoreText? = unsupportedReason?.let { CoreText.Raw(it) }
) {
    val readyCount: Int get() = modules.count { it.ready }

    fun count(source: KmiMath.CrcSource): Int = symbols.count { it.source == source }

    fun summary(): String {
        unsupportedReason?.let { return "${ExynosChips.label(soc)} · kernel ${kmi?.branch ?: kernelRelease}: $it." }
        return buildString {
            append("${readyCount}/${modules.size} modules ready for ${kmi?.branch ?: kernelRelease}")
            if (symbols.isNotEmpty()) {
                append(" · CRCs: ${count(KmiMath.CrcSource.DEVICE)} from the device")
                count(KmiMath.CrcSource.KMI_FROZEN).takeIf { it > 0 }?.let { append(", $it from the GKI") }
                count(KmiMath.CrcSource.KERNEL_CHECKED).takeIf { it > 0 }?.let { append(", $it conferidos no insmod") }
                count(KmiMath.CrcSource.NO_CRC).takeIf { it > 0 }?.let { append(", $it without CRC") }
                count(KmiMath.CrcSource.NOT_EXPORTED).takeIf { it > 0 }?.let { append(", $it missing from the kernel") }
            }
            append(" · ${"%.1f".format(elapsedMs / 1000.0)} s")
        }
    }

    /** Localizable summary for UI toasts, Welcome screen, and Settings. */
    fun summaryUi(): CoreText {
        unsupportedReasonUi?.let { reason ->
            return CoreText.Res(CoreTextKey.KMI_SUMMARY_UNSUPPORTED, ExynosChips.label(soc), kmi?.branch ?: kernelRelease, reason)
        }
        val parts = mutableListOf<CoreText>()
        parts += CoreText.Res(CoreTextKey.KMI_SUMMARY_READY, readyCount, modules.size, kmi?.branch ?: kernelRelease)
        if (symbols.isNotEmpty()) {
            val crcParts = mutableListOf<CoreText>(
                CoreText.Res(CoreTextKey.KMI_SUMMARY_CRCS_DEVICE, count(KmiMath.CrcSource.DEVICE))
            )
            count(KmiMath.CrcSource.KMI_FROZEN).takeIf { it > 0 }?.let { crcParts += CoreText.Res(CoreTextKey.KMI_SUMMARY_CRCS_GKI, it) }
            count(KmiMath.CrcSource.KERNEL_CHECKED).takeIf { it > 0 }?.let { crcParts += CoreText.Res(CoreTextKey.KMI_SUMMARY_CRCS_INSMOD, it) }
            count(KmiMath.CrcSource.NO_CRC).takeIf { it > 0 }?.let { crcParts += CoreText.Res(CoreTextKey.KMI_SUMMARY_CRCS_NO_CRC, it) }
            count(KmiMath.CrcSource.NOT_EXPORTED).takeIf { it > 0 }?.let { crcParts += CoreText.Res(CoreTextKey.KMI_SUMMARY_CRCS_MISSING, it) }
            parts += CoreText.Joined(crcParts, ", ")
        }
        parts += CoreText.Raw("${"%.1f".format(elapsedMs / 1000.0)} s")
        return CoreText.Joined(parts, " · ")
    }
}

/**
 * ELF64 binary adapter patching APK-bundled `.ko` modules to match the running kernel.
 *
 * Modules live in sets (`assets/modules/<set>/`), each built for one KMI and validated on the SoCs
 * listed in its `set.prop`. A set is selected only when the chip is listed and the running kernel
 * matches its KMI (base version, GKI branch, generation, page size). Vermagic and `__versions` CRCs
 * are patched from device stock modules, and kallsyms confirms every imported symbol exists before
 * the kernel's final verification at `insmod`.
 */
class ModuleEngine(
    private val context: Context,
    private val shell: RootShell = RootShell(timeoutSeconds = 30L)
) {
    private val modulesRoot: File = File(context.filesDir, "modules")
    private val bundledDir: File = File(modulesRoot, "bundled")
    private val adaptedRoot: File = File(modulesRoot, "adapted")

    /** Serializes extraction/adaptation so concurrent calls never race on cached `.ko` files. */
    private val lock = Mutex()

    @Volatile
    private var cachedAbi: KernelAbiSnapshot? = null

    @Volatile
    private var bundledSynced = false

    @Volatile
    private var setChoice: KmiMath.SetChoice? = null

    companion object {
        val ALL_MODULES = KmiMath.KNOWN_MODULES

        const val ASSET_ROOT = "modules"
        const val SET_MANIFEST = "set.prop"

        /** Readable stock module directories post-boot (vendor_boot ramdisk modules are absent). */
        private const val OFFICIAL_DIRS = "/vendor_dlkm/lib/modules /vendor/lib/modules /system_dlkm/lib/modules /odm/lib/modules"

        /** First blind batch copied (covers common symbols). */
        private const val FIRST_BATCH = 40

        private const val SHT_SYMTAB = 2

        /** Cap for the second targeted batch matching missing symbol names via device grep. */
        private const val TARGETED_MAX = 40

        /** Parses ELF64 LE sections (.modinfo, .gnu.linkonce.this_module, __versions, .symtab). */
        fun parseElfModule(bytes: ByteArray): ElfModuleInfo {
            coreRequire(bytes.size >= 64, { CoreText.Res(CoreTextKey.KMI_ERR_TRUNCATED_KO) }) { "Truncated .ko file." }
            coreRequire(
                bytes[0] == 0x7F.toByte() && bytes[1] == 'E'.code.toByte() && bytes[2] == 'L'.code.toByte() && bytes[3] == 'F'.code.toByte(),
                { CoreText.Res(CoreTextKey.KMI_ERR_INVALID_ELF) }
            ) { "Not a valid ELF file." }
            coreRequire(
                bytes[4] == 2.toByte() && bytes[5] == 1.toByte(),
                { CoreText.Res(CoreTextKey.KMI_ERR_NOT_ELF64_LE) }
            ) { "Only little-endian ELF64 (aarch64) is supported." }

            val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            val shoffLong = bb.getLong(40)
            val shentsize = bb.getShort(58).toInt() and 0xFFFF
            val shnum = bb.getShort(60).toInt() and 0xFFFF
            val shstrndx = bb.getShort(62).toInt() and 0xFFFF
            coreRequire(
                shentsize >= 64 && shnum > 0 && shstrndx < shnum && shoffLong >= 0 && shoffLong + shnum.toLong() * shentsize <= bytes.size,
                { CoreText.Res(CoreTextKey.KMI_ERR_BAD_SECTIONS) }
            ) { "Invalid or truncated ELF section table." }
            val shoff = shoffLong.toInt()

            val shstrEnt = shoff + shstrndx * shentsize
            val shstrOffLong = bb.getLong(shstrEnt + 24)
            val shstrSizeLong = bb.getLong(shstrEnt + 32)
            coreRequire(
                shstrOffLong >= 0 && shstrSizeLong >= 0 && shstrOffLong + shstrSizeLong <= bytes.size,
                { CoreText.Res(CoreTextKey.KMI_ERR_BAD_SHSTRTAB) }
            ) { "Invalid or truncated .shstrtab section." }
            val shstrOff = shstrOffLong.toInt()
            val shstrSize = shstrSizeLong.toInt()

            fun readCString(buf: ByteArray, start: Int, limit: Int): String {
                val safeLimit = minOf(limit, buf.size)
                if (start < 0 || start >= safeLimit) return ""
                var end = start
                while (end < safeLimit && buf[end] != 0.toByte()) end++
                return String(buf, start, end - start, Charsets.US_ASCII)
            }

            val sections = HashMap<String, ElfSection>(shnum)
            val secOffs = IntArray(shnum)
            val secSizes = IntArray(shnum)
            var symtab = -1
            var symtabLink = -1
            var symtabEnt = 0
            for (i in 0 until shnum) {
                val ent = shoff + i * shentsize
                val nameOff = bb.getInt(ent)
                val secOff = bb.getLong(ent + 24).toInt()
                val secSize = bb.getLong(ent + 32).toInt()
                val secName = readCString(bytes, shstrOff + nameOff, shstrOff + shstrSize)
                sections[secName] = ElfSection(secName, secOff, secSize)
                secOffs[i] = secOff
                secSizes[i] = secSize
                if (bb.getInt(ent + 4) == SHT_SYMTAB && symtab < 0) {
                    symtab = i
                    symtabLink = bb.getInt(ent + 40)
                    symtabEnt = bb.getLong(ent + 56).toInt()
                }
            }

            // Undefined GLOBAL/WEAK symbols from .symtab (Elf64_Sym: 24 bytes; st_shndx 0 = SHN_UNDEF).
            val imports = linkedSetOf<String>()
            if (symtab >= 0 && symtabLink in 0 until shnum) {
                val entSize = symtabEnt.takeIf { it >= 24 } ?: 24
                val strOff = secOffs[symtabLink]
                val strEnd = minOf(strOff + secSizes[symtabLink], bytes.size)
                val count = secSizes[symtab] / entSize
                for (i in 1 until count) {
                    val s = secOffs[symtab] + i * entSize
                    if (s < 0 || s + 24 > bytes.size) break
                    val nameOff = bb.getInt(s)
                    val bind = (bytes[s + 4].toInt() and 0xFF) shr 4
                    val shndx = bb.getShort(s + 6).toInt() and 0xFFFF
                    if (shndx != 0 || (bind != 1 && bind != 2) || nameOff <= 0 || strOff + nameOff >= strEnd) continue
                    readCString(bytes, strOff + nameOff, strEnd).takeIf { it.isNotBlank() }?.let { imports += it }
                }
            }

            val modinfo = sections[".modinfo"] ?: coreError(CoreTextKey.KMI_ERR_NO_MODINFO, ".modinfo section missing from the .ko.")
            var vermagic = ""
            var vermagicOff = -1
            var vermagicSlot = 0
            var pos = modinfo.offset.coerceAtLeast(0)
            val modinfoEnd = minOf(modinfo.offset + modinfo.size, bytes.size)
            while (pos < modinfoEnd) {
                if (bytes[pos] == 0.toByte()) {
                    pos++
                    continue
                }
                val start = pos
                while (pos < modinfoEnd && bytes[pos] != 0.toByte()) pos++
                val entry = String(bytes, start, pos - start, Charsets.US_ASCII)
                if (entry.startsWith("vermagic=")) {
                    vermagic = entry.removePrefix("vermagic=")
                    vermagicOff = start + "vermagic=".length
                    var slotEnd = pos
                    while (slotEnd + 1 < modinfoEnd && bytes[slotEnd + 1] == 0.toByte()) slotEnd++
                    vermagicSlot = slotEnd - vermagicOff
                    break
                }
                pos++
            }

            val thisModSize = sections[".gnu.linkonce.this_module"]?.size ?: 0
            val vers = sections["__versions"]
            val symbols = linkedMapOf<String, Long>()
            if (vers != null && vers.offset >= 0) {
                val count = vers.size / 64
                for (i in 0 until count) {
                    val base = vers.offset + i * 64
                    if (base + 64 > bytes.size) break
                    val crc = bb.getLong(base)
                    val sym = readCString(bytes, base + 8, base + 64)
                    if (sym.isNotBlank()) symbols[sym] = crc
                }
            }

            return ElfModuleInfo(
                vermagic = vermagic,
                vermagicFileOffset = vermagicOff,
                vermagicSlotBytes = vermagicSlot,
                thisModuleSize = thisModSize,
                versionsOffset = vers?.offset ?: -1,
                versionsSize = vers?.size ?: 0,
                symbols = symbols,
                imports = imports
            )
        }
    }

    fun currentKernelRelease(): String =
        runCatching { Os.uname().release }.getOrNull()?.ifBlank { null } ?: "unknown"

    /** Lowercase SoC model code (ro.soc.model), e.g. "s5e9965". */
    fun currentSoc(): String? =
        listOf(Build.SOC_MODEL, Build.HARDWARE)
            .firstOrNull { !it.isNullOrBlank() && it != Build.UNKNOWN }
            ?.lowercase()

    fun adaptedCountForCurrentKernel(): Pair<Int, Int> {
        val dir = File(adaptedRoot, currentKernelRelease())
        val mods = activeModules()
        val ready = mods.count { mod ->
            val f = File(dir, "$mod.ko")
            f.exists() && f.length() > 0L
        }
        return ready to mods.size
    }

    private fun runningKmi(uname: String = currentKernelRelease()): KernelKmi? =
        KmiMath.running(uname, android.system.Os.sysconf(android.system.OsConstants._SC_PAGESIZE))

    /** Module set chosen for this device. Reads APK assets only (no extraction), safe at startup. */
    fun currentSetChoice(): KmiMath.SetChoice =
        setChoice ?: KmiMath.chooseModuleSet(bundledSets(), runningKmi(), currentSoc())
            .also { setChoice = it }

    /** Modules in this device's set; falls back to all known modules when unsupported (none become ready). */
    fun activeModules(): List<String> =
        (currentSetChoice() as? KmiMath.SetChoice.Ready)?.set?.modules ?: ALL_MODULES

    /** Whether this chip's set is in validation stage (read-only kernel load test and support log only). */
    fun validationOnly(): Boolean =
        (currentSetChoice() as? KmiMath.SetChoice.Ready)?.set?.validationOnly == true

    /** Bundled sets: `assets/modules/<set>/` containing `set.prop` and every `.ko` it lists. */
    private fun bundledSets(): List<KmiMath.ModuleSetInfo> =
        context.assets.list(ASSET_ROOT).orEmpty().sorted().mapNotNull { dir ->
            val files = context.assets.list("$ASSET_ROOT/$dir").orEmpty()
            if (SET_MANIFEST !in files) return@mapNotNull null
            runCatching {
                val props = context.assets.open("$ASSET_ROOT/$dir/$SET_MANIFEST").bufferedReader().use {
                    KmiMath.parseSetManifest(it.readText())
                }
                val mods = KmiMath.manifestModules(props)
                // Incomplete module set inside APK: never partially load.
                if (mods.any { "$it.ko" !in files }) return@runCatching null
                val vermagic = context.assets.open("$ASSET_ROOT/$dir/${mods.first()}.ko").use {
                    parseElfModule(it.readBytes()).vermagic
                }
                KmiMath.ModuleSetInfo(dir, vermagic, KmiMath.manifestSocs(props), mods, KmiMath.manifestStage(props))
            }.getOrNull()
        }

    /**
     * Ensures extracted `.ko` files match the right set for this device byte-for-byte against this
     * APK (an app update may ship updated `.ko` binaries). Whenever a module changes, it is
     * re-extracted and all cached adapted copies of it are purged.
     *
     * @return true if any module changed (requiring re-adaptation).
     */
    suspend fun syncBundledModules(): Boolean = withContext(Dispatchers.IO) {
        lock.withLock { syncBundledLocked() }
    }

    private fun deleteAdapted(predicate: (File) -> Boolean) {
        adaptedRoot.listFiles()?.forEach { kernelDir ->
            kernelDir.listFiles()?.filter(predicate)?.forEach { it.delete() }
        }
    }

    private fun syncBundledLocked(): Boolean {
        if (bundledSynced) return false
        bundledDir.mkdirs()
        adaptedRoot.mkdirs()

        // Remove obsolete `.ko` files no longer shipped by the app.
        val known = ALL_MODULES.map { "$it.ko" }.toSet()
        bundledDir.listFiles { f -> f.name.endsWith(".ko") && f.name !in known }?.forEach { it.delete() }
        deleteAdapted { it.name.endsWith(".ko") && it.name !in known }

        val set = (currentSetChoice() as? KmiMath.SetChoice.Ready)?.set

        var changed = false
        ALL_MODULES.forEach { mod ->
            val dstKo = File(bundledDir, "$mod.ko")
            val assetBytes = set?.takeIf { mod in it.modules }?.let { s ->
                runCatching { context.assets.open("$ASSET_ROOT/${s.dir}/$mod.ko").use { it.readBytes() } }.getOrNull()
            }
            if (assetBytes == null) {
                // Module not part of this chip/kernel set: never leave stale `.ko` files behind.
                if (dstKo.exists()) {
                    dstKo.delete()
                    deleteAdapted { it.name == "$mod.ko" }
                    changed = true
                }
                return@forEach
            }
            val same = dstKo.exists() && dstKo.length() == assetBytes.size.toLong() &&
                dstKo.readBytes().contentEquals(assetBytes)
            if (!same) {
                dstKo.writeBytes(assetBytes)
                deleteAdapted { it.name == "$mod.ko" }
                changed = true
            }
        }
        if (changed) cachedAbi = null
        bundledSynced = true
        return changed
    }

    /** Symbol -> build-time CRC across all `.ko` files in the active set. */
    private fun collectNeededSymbols(): Map<String, Long> {
        val needed = LinkedHashMap<String, Long>(64)
        ALL_MODULES.forEach { mod ->
            val f = File(bundledDir, "$mod.ko")
            if (f.exists() && f.length() > 0L) {
                runCatching { parseElfModule(f.readBytes()).symbols }
                    .onSuccess { syms -> syms.forEach { (s, crc) -> needed.putIfAbsent(s, crc) } }
            }
        }
        return needed
    }

    /** All symbols the active set must resolve in the kernel, with or without __versions CRCs. */
    private fun collectAllImports(): Set<String> {
        val out = sortedSetOf<String>()
        ALL_MODULES.forEach { mod ->
            val f = File(bundledDir, "$mod.ko")
            if (f.exists() && f.length() > 0L) {
                runCatching { parseElfModule(f.readBytes()).allImports }.onSuccess { out += it }
            }
        }
        return out
    }

    /**
     * Copies stock modules listed in [paths] into [probeDir] in a single su call and passes each
     * parsed ELF to [sink], deleting each temporary copy immediately after parsing.
     */
    private suspend fun copyAndParse(paths: List<String>, probeDir: File, prefix: String, sink: (ElfModuleInfo) -> Unit): Int {
        if (paths.isEmpty()) return 0
        val listFile = File(probeDir, "$prefix.txt").apply { writeText(paths.joinToString("\n", postfix = "\n")) }
        val dirQ = RootShell.shellQuote(probeDir.absolutePath)
        shell.exec(
            """
            i=0
            while IFS= read -r f; do
              [ -n "${'$'}f" ] || continue
              cp "${'$'}f" $dirQ/$prefix${'$'}i.ko 2>/dev/null && i=$((i+1))
            done < ${RootShell.shellQuote(listFile.absolutePath)}
            chmod 644 $dirQ/$prefix*.ko 2>/dev/null || true
            echo "${'$'}i"
            """.trimIndent()
        )
        var parsed = 0
        probeDir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(".ko") }?.forEach { ko ->
            runCatching { parseElfModule(ko.readBytes()) }.getOrNull()?.let { sink(it); parsed++ }
            ko.delete()
        }
        return parsed
    }

    /**
     * Harvests from the device: modal reference vermagic and struct module size across stock modules,
     * live CRCs for every symbol imported by our `.ko` files, and symbol exporters via kallsyms.
     *
     * 1) One su call lists stock modules and filters kallsyms.
     * 2) First batch covers common symbols.
     * 3) For remaining symbols, device-side grep locates only the modules referencing those names.
     *    Vendor ramdisk modules (ESCA, CAL) are absent post-boot; their symbols are verified at insmod.
     */
    private suspend fun inspectAbiLocked(forceRefresh: Boolean): KernelAbiSnapshot {
        if (!forceRefresh) cachedAbi?.let { return it }

        syncBundledLocked()
        val uname = currentKernelRelease()
        val needed = collectNeededSymbols().keys
        // kallsyms verifies all imports; CRCs exist only for symbols in __versions.
        val wanted = needed + collectAllImports()

        val probeDir = File(context.cacheDir, "abi_probe").apply {
            deleteRecursively()
            mkdirs()
        }

        val crcs = linkedMapOf<String, Long>()
        val sizes = mutableListOf<Int>()
        val vermagics = mutableListOf<String>()
        var official = emptyList<String>()
        var exports: Map<String, String>? = null

        fun absorb(info: ElfModuleInfo) {
            if (info.vermagic.isNotBlank() && info.thisModuleSize > 0) {
                sizes += info.thisModuleSize
                vermagics += info.vermagic
            }
            info.symbols.forEach { (sym, crc) -> if (sym in needed) crcs.putIfAbsent(sym, crc) }
        }

        try {
            val patFile = File(probeDir, "ksymtab.pat").apply {
                writeText(wanted.joinToString("\n", postfix = "\n") { "__ksymtab_$it" })
            }
            val listing = shell.exec(
                """
                echo '---LIST---'
                find $OFFICIAL_DIRS -name '*.ko' 2>/dev/null
                echo '---KSYMS---'
                grep -F -f ${RootShell.shellQuote(patFile.absolutePath)} /proc/kallsyms 2>/dev/null
                echo '---END---'
                """.trimIndent()
            ).stdout
            official = listing.substringAfter("---LIST---", "").substringBefore("---KSYMS---")
                .lines().map { it.trim() }.filter { it.endsWith(".ko") }
            val ksyms = listing.substringAfter("---KSYMS---", "").substringBefore("---END---")
            exports = KmiMath.parseKsymtabExports(ksyms, wanted).takeIf { it.isNotEmpty() || wanted.isEmpty() }

            var scanned = copyAndParse(official.take(FIRST_BATCH), probeDir, "a", ::absorb)

            val missing = needed - crcs.keys
            val rest = official.drop(FIRST_BATCH)
            if (missing.isNotEmpty() && rest.isNotEmpty()) {
                val missingFile = File(probeDir, "missing.pat").apply { writeText(missing.joinToString("\n", postfix = "\n")) }
                val restFile = File(probeDir, "rest.txt").apply { writeText(rest.joinToString("\n", postfix = "\n")) }
                val targets = shell.exec(
                    "xargs grep -l -F -f ${RootShell.shellQuote(missingFile.absolutePath)} " +
                        "< ${RootShell.shellQuote(restFile.absolutePath)} 2>/dev/null | head -n $TARGETED_MAX"
                ).stdout.lines().map { it.trim() }.filter { it.endsWith(".ko") }
                scanned += copyAndParse(targets, probeDir, "b", ::absorb)
            }

            val refSize = KmiMath.mode(sizes)
            val refVermagic = KmiMath.mode(vermagics)?.first
            val snap = KernelAbiSnapshot(
                unameRelease = uname,
                kmi = runningKmi(uname),
                referenceVermagic = refVermagic,
                referenceThisModuleSize = refSize?.first,
                referenceAgreeing = refSize?.second ?: 0,
                officialScanned = scanned,
                officialTotal = official.size,
                harvestedCrcs = crcs,
                exports = exports
            )
            cachedAbi = snap
            return snap
        } finally {
            probeDir.deleteRecursively()
        }
    }

    /**
     * Returns a `.ko` ready and ABI-compatible with the running kernel.
     * Always sources from the APK-bundled copy (never an external `.ko` file).
     */
    suspend fun resolveReadyModule(
        modName: String,
        preloadedAbi: KernelAbiSnapshot? = null
    ): String = withContext(Dispatchers.IO) {
        lock.withLock { resolveLocked(modName, preloadedAbi) }
    }

    private suspend fun resolveLocked(modName: String, preloadedAbi: KernelAbiSnapshot?): String {
        syncBundledLocked()
        (setChoice as? KmiMath.SetChoice.Unsupported)?.let {
            coreError(
                CoreText.Res(CoreTextKey.KMI_ERR_NO_MODULES_DEVICE, it.uiReason),
                "No modules for this device: ${it.reason}."
            )
        }
        val uname = preloadedAbi?.unameRelease ?: currentKernelRelease()
        val adaptedDir = File(adaptedRoot, uname).apply { mkdirs() }
        val cachedAdapted = File(adaptedDir, "$modName.ko")
        if (cachedAdapted.exists() && cachedAdapted.length() > 0L) {
            return cachedAdapted.absolutePath
        }

        val sourceKo = File(bundledDir, "$modName.ko").takeIf { it.exists() && it.length() > 0L }
            ?: coreError(CoreTextKey.KMI_ERR_MISSING_BUNDLE_KO, "Module $modName.ko not found in the bundled set.", modName)
        val rawBytes = sourceKo.readBytes()
        val srcInfo = parseElfModule(rawBytes)

        // Built for this exact kernel build: bundled CRCs already match.
        if (srcInfo.vermagic.startsWith("$uname ")) {
            sourceKo.copyTo(cachedAdapted, overwrite = true)
            return cachedAdapted.absolutePath
        }

        val abi = preloadedAbi ?: inspectAbiLocked(forceRefresh = false)
        val problems = KmiMath.abiProblems(
            moduleVermagic = srcInfo.vermagic,
            moduleThisModuleSize = srcInfo.thisModuleSize,
            running = abi.kmi,
            referenceVermagic = abi.referenceVermagic,
            referenceThisModuleSize = abi.referenceThisModuleSize
        ).toMutableList()
        val problemTexts = KmiMath.abiProblemTexts(
            moduleVermagic = srcInfo.vermagic,
            moduleThisModuleSize = srcInfo.thisModuleSize,
            running = abi.kmi,
            referenceVermagic = abi.referenceVermagic,
            referenceThisModuleSize = abi.referenceThisModuleSize
        ).toMutableList()
        abi.exports?.let { ex ->
            val absent = srcInfo.allImports.filter { it !in ex }.sorted()
            if (absent.isNotEmpty()) {
                val joined = absent.joinToString(", ")
                problems += "the kernel does not export $joined"
                problemTexts += CoreText.Res(CoreTextKey.KMI_ABI_KERNEL_MISSING_SYMS, joined)
            }
        }
        val targetVermagic = abi.referenceVermagic ?: "$uname ${KmiMath.vermagicFlags(srcInfo.vermagic)}"
        if (srcInfo.vermagicFileOffset <= 0) {
            problems += "vermagic missing from the .ko"
            problemTexts += CoreText.Res(CoreTextKey.KMI_ABI_VERMAGIC_MISSING)
        } else if (targetVermagic.length > srcInfo.vermagicSlotBytes) {
            problems += "this kernel's vermagic does not fit in the module slot"
            problemTexts += CoreText.Res(CoreTextKey.KMI_ABI_VERMAGIC_TOO_LONG)
        }
        coreRequire(
            problems.isEmpty(),
            uiText = { if (problemTexts.size == 1) problemTexts.first() else CoreText.Joined(problemTexts, "; ") },
            debugMessage = { problems.joinToString("; ") }
        )

        cachedAdapted.writeBytes(patchElfModule(rawBytes, srcInfo, targetVermagic, abi.harvestedCrcs))
        return cachedAdapted.absolutePath
    }

    private fun patchElfModule(
        original: ByteArray,
        info: ElfModuleInfo,
        targetVermagic: String,
        deviceCrcs: Map<String, Long>
    ): ByteArray {
        val out = original.copyOf()
        val bb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)

        val vmBytes = targetVermagic.toByteArray(Charsets.US_ASCII)
        for (i in 0 until info.vermagicSlotBytes) {
            out[info.vermagicFileOffset + i] = if (i < vmBytes.size) vmBytes[i] else 0.toByte()
        }

        if (info.versionsOffset >= 0 && info.versionsSize > 0) {
            val count = info.versionsSize / 64
            for (i in 0 until count) {
                val base = info.versionsOffset + i * 64
                var end = base + 8
                while (end < base + 64 && out[end] != 0.toByte()) end++
                val sym = String(out, base + 8, end - (base + 8), Charsets.US_ASCII)
                val newCrc = deviceCrcs[sym]
                if (newCrc != null) {
                    bb.putLong(base, newCrc)
                }
            }
        }
        return out
    }

    /** Union of all symbols imported by ExyVolt modules across all APK sets (for SupportLog). */
    suspend fun bundledImportedSymbols(): Set<String> = withContext(Dispatchers.IO) {
        val out = sortedSetOf<String>()
        runCatching { context.assets.list(ASSET_ROOT).orEmpty() }.getOrDefault(emptyArray()).forEach { dir ->
            ALL_MODULES.forEach { mod ->
                runCatching {
                    context.assets.open("$ASSET_ROOT/$dir/$mod.ko").use { out += parseElfModule(it.readBytes()).allImports }
                }
            }
        }
        out
    }

    /** Adapts all modules for the running kernel (one ABI scan + in-memory patch) and returns the report. */
    suspend fun adaptAllForCurrentKernel(forceRebuild: Boolean = true): AdaptReport = withContext(Dispatchers.IO) {
        lock.withLock {
            val t0 = System.nanoTime()
            syncBundledLocked()
            val uname = currentKernelRelease()
            val kmi = runningKmi(uname)
            val soc = currentSoc()
            fun elapsed() = ((System.nanoTime() - t0) / 1_000_000L).coerceAtLeast(1L)

            when (val choice = setChoice) {
                is KmiMath.SetChoice.Unsupported, null -> AdaptReport(
                    kernelRelease = uname,
                    kmi = kmi,
                    soc = soc,
                    moduleSet = null,
                    unsupportedReason = (choice as? KmiMath.SetChoice.Unsupported)?.reason ?: "module set not selected",
                    abi = null,
                    symbols = emptyList(),
                    modules = ALL_MODULES.map { ModuleAdaptResult(it, ready = false) },
                    elapsedMs = elapsed(),
                    unsupportedReasonUi = (choice as? KmiMath.SetChoice.Unsupported)?.uiReason ?: CoreText.Res(CoreTextKey.KMI_SET_NOT_CHOSEN)
                )

                is KmiMath.SetChoice.Ready -> {
                    if (forceRebuild) File(adaptedRoot, uname).deleteRecursively()
                    val abi = inspectAbiLocked(forceRefresh = true)
                    val results = choice.set.modules.map { mod ->
                        val syms = runCatching { parseElfModule(File(bundledDir, "$mod.ko").readBytes()).symbols.keys }
                            .getOrDefault(emptySet())
                        runSuspendCatching { resolveLocked(mod, preloadedAbi = abi) }.fold(
                            onSuccess = {
                                ModuleAdaptResult(mod, ready = true, deviceCrcs = syms.count { it in abi.harvestedCrcs }, symbols = syms.size)
                            },
                            onFailure = { exc ->
                                val ui = exc.toCoreText(CoreText.Res(CoreTextKey.KMI_ERR_UNKNOWN))
                                val uiList = if (ui is CoreText.Joined && ui.separator == "; ") ui.parts else listOf(ui)
                                ModuleAdaptResult(
                                    name = mod,
                                    ready = false,
                                    problems = listOf(exc.message ?: "unknown failure"),
                                    symbols = syms.size,
                                    problemTexts = uiList
                                )
                            }
                        )
                    }
                    val sameKmi = choice.set.kmi?.let { built -> kmi?.let { built.sameKmi(it) } } == true
                    val built = collectNeededSymbols()
                    AdaptReport(
                        kernelRelease = uname,
                        kmi = kmi,
                        soc = soc,
                        moduleSet = choice.set,
                        unsupportedReason = null,
                        abi = abi,
                        symbols = KmiMath.classifySymbols(
                            built.keys, abi.harvestedCrcs.keys, abi.exports, sameKmi,
                            unversioned = collectAllImports()
                        ),
                        modules = results,
                        elapsedMs = elapsed(),
                        crcCompared = built.keys.count { it in abi.harvestedCrcs },
                        crcMismatches = KmiMath.crcMismatches(built, abi.harvestedCrcs)
                    )
                }
            }
        }
    }
}
