package com.exyvolt.app.core

import com.exyvolt.app.BuildConfig

/**
 * Focused repository helper for KernelSU / Magisk boot module installation, anti-bootloop failure
 * tracking, and live status probing (extracted from [KernelRepository]).
 */
internal class KsuBootRepository(
    private val shell: RootShell,
    private val moduleEngine: ModuleEngine,
    private val dataDir: String,
    private val curvaPath: String
) {
    suspend fun getStatus(): KsuModuleStatus {
        val m = HardwareSpec.KSU_MOD_DIR
        val out = shell.exec(
            """
            [ -d $m ] && echo "EXISTS=1" || echo "EXISTS=0"
            v=0; read -r v 2>/dev/null < $m/falhas; echo "FALHAS=${'$'}v"
            echo "FALHAS_T=$(stat -c %Y $m/falhas 2>/dev/null)"
            while read -r k v _; do [ "${'$'}k" = btime ] && { echo "BTIME=${'$'}v"; break; }; done < /proc/stat
            if [ -e $m/disable ] || [ -e $m/remove ]; then echo "DISABLED=1"; else echo "DISABLED=0"; fi
            u=0; read -r u _ 2>/dev/null < /proc/uptime; echo "UPTIME=${'$'}{u%.*}"
            v=; read -r v 2>/dev/null < $m/kernel.txt; echo "KERNEL=${'$'}v"
            cmp -s $m/curva.txt ${RootShell.shellQuote(curvaPath)} && echo "SYNC=1" || echo "SYNC=0"
            grep -qi "Curva UV validada" $m/curva.txt 2>/dev/null && echo "LEGACY=1" || echo "LEGACY=0"
            echo "---LOG---"
            tail -n 12 $m/aplicacao.log 2>/dev/null || true
            """.trimIndent()
        ).stdout
        val head = out.substringBefore("---LOG---")
        val log = out.substringAfter("---LOG---", "").trim()
        val kv = head.lines().mapNotNull { ln ->
            val eq = ln.indexOf('=')
            if (eq > 0) ln.substring(0, eq) to ln.substring(eq + 1).trim() else null
        }.toMap()
        if (kv["EXISTS"] != "1") {
            return KsuModuleStatus(installed = false, failures = 0, logTail = "")
        }
        val moduleKernel = kv["KERNEL"]?.ifBlank { null }
        val failures = kv["FALHAS"]?.toIntOrNull() ?: 0
        val uptime = kv["UPTIME"]?.toLongOrNull() ?: Long.MAX_VALUE
        val stabilizing = isStabilizing(failures, uptime, kv["FALHAS_T"]?.toLongOrNull(), kv["BTIME"]?.toLongOrNull())
        return KsuModuleStatus(
            installed = true,
            failures = failures,
            stabilizing = stabilizing,
            bootBlocked = failures >= 1 && !stabilizing,
            logTail = log,
            enabled = kv["DISABLED"] != "1",
            moduleKernel = moduleKernel,
            kernelMatches = moduleKernel == null || moduleKernel == moduleEngine.currentKernelRelease(),
            curvaInSync = kv["SYNC"] == "1",
            legacyCurve = kv["LEGACY"] == "1"
        )
    }

    suspend fun install(koCurve: String, koGuard: String): CoreText {
        val mod = HardwareSpec.KSU_MOD_DIR
        val moduleProp = """
            id=${HardwareSpec.KSU_MOD_ID}
            name=ExyVolt GPU (Curva UV)
            version=v${BuildConfig.VERSION_NAME}
            versionCode=${BuildConfig.VERSION_CODE}
            author=ExyVolt
            description=Aplica curva UV sem perda + guarda te_gguard no boot (sem trava de uname -r).
        """.trimIndent()

        val serviceSh = """
            #!/system/bin/sh
            MODDIR=${'$'}{0%/*}; F=${'$'}MODDIR/falhas; LOG=${'$'}MODDIR/aplicacao.log
            (
              until [ "$(getprop sys.boot_completed)" = 1 ]; do sleep 5; done
              sleep 30
              K=$(cat ${'$'}MODDIR/kernel.txt 2>/dev/null)
              if [ -n "${'$'}K" ] && [ "${'$'}K" != "$(uname -r)" ]; then
                echo "$(date) pulado: kernel mudou (${'$'}K -> $(uname -r)); reinstale o modulo pelo ExyVolt" >> ${'$'}LOG; exit 0
              fi
              n=$(cat ${'$'}F 2>/dev/null || echo 0)
              if [ -n "${'$'}n" ] && [ "${'$'}n" -ge 1 ] 2>/dev/null; then
                echo "$(date) pulado: aplicacao anterior nao ficou 10 min estavel" >> ${'$'}LOG; exit 0
              fi
              echo 1 > ${'$'}F; sync
              if D=${'$'}MODDIR sh ${'$'}MODDIR/curva_ligar.sh >> ${'$'}LOG 2>&1; then
                echo "$(date) curva UV aplicada" >> ${'$'}LOG
              else
                echo "$(date) falha ao aplicar a curva (codigo ${'$'}?)" >> ${'$'}LOG
              fi
              sleep 600
              echo 0 > ${'$'}F; sync
              echo "$(date) estavel por 10 min" >> ${'$'}LOG
            ) &
        """.trimIndent()

        val actionSh = """
            #!/system/bin/sh
            MODDIR=${'$'}{0%/*}
            cat /sys/module/te_gguard/parameters/status 2>/dev/null || echo "te_gguard nao carregado"
            head -n 1 /sys/module/te_curve/parameters/table 2>/dev/null || echo "te_curve nao carregado"
            echo "falhas=$(cat ${'$'}MODDIR/falhas 2>/dev/null || echo 0)"
        """.trimIndent()

        val curvaLigarSh = BootScript.curvaLigar(mod, ChipProfiles.current)

        // Build and check the whole module aside; the installed one stays untouched until then.
        val stage = "$mod/.staging"
        val copies = listOf(koCurve to "te_curve.ko", koGuard to "te_gguard.ko", "$dataDir/curva.txt" to "curva.txt")
        val setup = shell.exec(
            "rm -rf $stage && mkdir -p $stage && " + copies.joinToString(" && ") { (src, name) ->
                val q = RootShell.shellQuote(src)
                "[ -s $q ] && cp $q $stage/$name && cmp -s $q $stage/$name"
            }
        )
        coreRequire(
            setup.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_KSU_COPY_FAILED, setup.stderrText) },
            debugMessage = { "Falha ao copiar arquivos do módulo KSU: ${setup.stderr}" }
        )

        val files = listOf(
            "module.prop" to moduleProp,
            "service.sh" to serviceSh,
            "action.sh" to actionSh,
            "curva_ligar.sh" to curvaLigarSh,
            "kernel.txt" to moduleEngine.currentKernelRelease()
        )
        for ((name, content) in files) {
            val res = shell.writeFile("$stage/$name", content)
            coreRequire(
                res.isSuccess,
                uiText = { CoreText.Res(CoreTextKey.REPO_KSU_WRITE_FAILED, name, res.stderrText) },
                debugMessage = { "Falha ao gravar $name do módulo KSU: ${res.stderr}" }
            )
        }
        val swap = shell.exec(swapScript(mod, stage, copies.map { it.second } + files.map { it.first }))
        coreRequire(
            swap.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_KSU_COPY_FAILED, swap.stderrText) },
            debugMessage = { "KSU module swap failed: ${swap.stderr}" }
        )
        return CoreText.Res(CoreTextKey.REPO_KSU_INSTALLED, mod)
    }

    suspend fun resetFailures(): CoreText {
        val res = shell.writeFile("${HardwareSpec.KSU_MOD_DIR}/falhas", "0")
        coreRequire(
            res.isSuccess,
            uiText = { CoreText.Res(CoreTextKey.REPO_KSU_FAILS_RESET_FAILED, res.stderrText) },
            debugMessage = { "Falha ao zerar contador: ${res.stderr}" }
        )
        return CoreText.Res(CoreTextKey.REPO_KSU_FAILS_RESET)
    }

    companion object {
        /**
         * With one failure recorded: true if this boot recorded it (curve applied, 10 minutes still
         * running), false if it comes from an earlier boot, in which case this boot skipped the curve.
         */
        fun isStabilizing(failures: Int, uptimeS: Long, recordedAt: Long?, bootedAt: Long?): Boolean =
            failures >= 1 && uptimeS <= 720 && recordedAt != null && bootedAt != null && recordedAt > bootedAt

        /**
         * Moves a checked [stage] over [mod]. The failure counter is raised first, so if the phone
         * restarts halfway, boot skips the curve instead of running mixed versions.
         */
        fun swapScript(mod: String, stage: String, names: List<String>): String {
            val scripts = names.filter { it.endsWith(".sh") }.joinToString(" ") { "$stage/$it" }
            return "( for f in $scripts; do sh -n \$f || exit 1; done; " +
                "chmod 644 $stage/* && chmod 755 $scripts && sync && " +
                "echo 1 > $mod/falhas && sync || exit 1; " +
                names.joinToString(" ") { "mv -f $stage/$it $mod/$it || exit 1;" } +
                " sync; rm -rf $stage; echo 0 > $mod/falhas && sync )"
        }
    }
}
