package com.exyvolt.app.core

/**
 * SIOP (Samsung's thermal policy in SDHMS) reads ssrm.disable only at process startup. SDHMS is a
 * persistent app: once killed, Android restarts it in 1-2 s, reading the updated file. The toggle
 * restarts SDHMS so changes take effect immediately without rebooting.
 *
 * Disabling SIOP removes SDHMS limits on CPU, GPU, and NPU clocks, modem thermal limits, and screen
 * brightness limits. Kernel thermal throttling (TMU, GPU around 90 C) and AFM stay active.
 *
 * Pending state: the file exists, but was created after SDHMS started (disabled outside the app, or
 * restart failed). SDHMS's data directory cannot be used as reference because thermal logs rotate
 * there; process start time (btime + starttime from /proc/pid/stat) is used instead.
 */
object SiopSync {
    private const val PKG = "com.sec.android.sdhms"
    private const val SIOP_LEVEL = "/sys/class/power_supply/battery/siop_level"

    /** Ticks per second for /proc/pid/stat starttime (USER_HZ on Android). */
    private const val CLK_TCK = 100.0

    /** Tolerance between file mtime (whole seconds) and process start time. */
    private const val SLACK_S = 1.0

    private val FILE = HardwareSpec.SIOP_DISABLE_FILE
    private val DIR = FILE.substringBeforeLast('/')

    /** Emits SIOP_FILE, and when present: SIOP_MT (file mtime), SIOP_BT (btime), and SIOP_ST (SDHMS starttime in ticks). */
    fun syncScript(): String = """
        F=$FILE
        if [ -e §F ]; then
          echo SIOP_FILE=1
          echo "SIOP_MT=§(stat -c %Y §F)"
          while read -r k v _; do [ "§k" = btime ] && echo "SIOP_BT=§v"; done < /proc/stat
          p=§(pidof $PKG); p=§{p%% *}
          if [ -n "§p" ] && read -r l < /proc/§p/stat; then
            l=§{l##*) }
            f() { echo "SIOP_ST=§{20}"; }
            f §l
          fi
        else
          echo SIOP_FILE=0
        fi
    """.trimIndent().replace('§', '$')

    /** Whether SDHMS is still running with SIOP active despite the file. False if not running (reads file on launch). */
    fun pending(kv: Map<String, String>): Boolean {
        if (kv["SIOP_FILE"] != "1") return false
        val mt = kv["SIOP_MT"]?.toLongOrNull() ?: return false
        val bt = kv["SIOP_BT"]?.toLongOrNull() ?: return false
        val st = kv["SIOP_ST"]?.toLongOrNull() ?: return false
        return mt > bt + st / CLK_TCK + SLACK_S
    }

    /**
     * Updates the file ([disable] null: restart only), kills SDHMS, and waits for the new PID (up to
     * 8 s). When disabling SIOP, also waits for battery siop_level to return to 100 (up to 4 s).
     * Emits FILE_OK, OLD, NEW, LVL (when file exists and process restarted), and HAS (final file state).
     */
    fun restartScript(disable: Boolean?): String {
        val fileOp = when (disable) {
            true -> "mkdir -p $DIR && touch §F && chown system:system §F && chmod 600 §F && echo FILE_OK=1"
            false -> "rm -f §F && echo FILE_OK=1"
            null -> "echo FILE_OK=1"
        }
        return """
            F=$FILE
            o=§(pidof $PKG); o=§{o%% *}
            $fileOp
            n=
            if [ -n "§o" ]; then
              kill §o
              i=0
              while [ §i -lt 32 ]; do
                n=§(pidof $PKG); n=§{n%% *}
                [ -n "§n" ] && [ "§n" != "§o" ] && break
                n=; sleep 0.25; i=§((i + 1))
              done
            fi
            echo "OLD=§o"
            echo "NEW=§n"
            if [ -n "§n" ] && [ -e §F ]; then
              i=0
              while [ §i -lt 16 ]; do
                l=; read -r l 2>/dev/null < $SIOP_LEVEL
                [ "§l" = 100 ] && break
                sleep 0.25; i=§((i + 1))
              done
              echo "LVL=§l"
            fi
            [ -e §F ] && echo HAS=1 || echo HAS=0
            true
        """.trimIndent().replace('§', '$')
    }

    data class Restart(val fileOk: Boolean, val oldPid: String, val newPid: String, val siopLevel: String?, val fileExists: Boolean) {
        val restarted: Boolean get() = newPid.isNotEmpty()

        /** Disabled and restarted, but the SDHMS charging limit remained stuck below 100. */
        val chargeStillLimited: Boolean get() = restarted && fileExists && siopLevel != null && siopLevel != "100"
    }

    /** Parses KEY=value lines from script output. */
    fun kv(out: String): Map<String, String> = out.lineSequence().mapNotNull { ln ->
        val i = ln.indexOf('=')
        if (i > 0) ln.substring(0, i).trim() to ln.substring(i + 1).trim() else null
    }.toMap()

    fun parseRestart(out: String): Restart {
        val kv = kv(out)
        return Restart(kv["FILE_OK"] == "1", kv["OLD"].orEmpty(), kv["NEW"].orEmpty(), kv["LVL"]?.takeIf { it.isNotEmpty() }, kv["HAS"] == "1")
    }

    /** User-facing status message describing what occurred ([disable] as in [restartScript]). */
    fun message(disable: Boolean?, r: Restart): String {
        val off = r.fileExists
        return when {
            r.oldPid.isEmpty() ->
                (if (off) "SIOP desligado" else "SIOP ligado") + ": o SDHMS não está rodando, a mudança vale quando ele abrir."
            !r.restarted ->
                (if (off) "SIOP desligado" else "SIOP ligado") + ", mas o SDHMS não voltou em 8 s. O Android costuma reabri-lo; " +
                    "se o SIOP seguir pendente, reinicie o aparelho."
            off -> "SIOP desligado na hora: o SDHMS reiniciou sem os limites de CPU, GPU, NPU, modem e brilho. " +
                "O térmico do kernel continua ativo." +
                (if (r.chargeStillLimited) " O limite de carga do SDHMS ficou em ${r.siopLevel}: a carga segue limitada até ele mudar ou o aparelho reiniciar." else "")
            disable == null -> "SDHMS reiniciado com o SIOP ligado."
            else -> "SIOP religado na hora: o SDHMS reiniciou com os limites dele."
        }
    }

    /** Localized [CoreText] equivalent of [message] for user-facing banners. */
    fun uiMessage(disable: Boolean?, r: Restart): CoreText {
        val off = r.fileExists
        return when {
            r.oldPid.isEmpty() -> CoreText.Res(if (off) CoreTextKey.SIOP_OFF_SDHMS_STOPPED else CoreTextKey.SIOP_ON_SDHMS_STOPPED)
            !r.restarted -> CoreText.Res(if (off) CoreTextKey.SIOP_OFF_SDHMS_TIMEOUT else CoreTextKey.SIOP_ON_SDHMS_TIMEOUT)
            off -> if (r.chargeStillLimited) {
                CoreText.Joined(
                    listOf(
                        CoreText.Res(CoreTextKey.SIOP_OFF_IMMEDIATE),
                        CoreText.Res(CoreTextKey.SIOP_CHARGE_STILL_LIMITED, r.siopLevel.orEmpty())
                    )
                )
            } else {
                CoreText.Res(CoreTextKey.SIOP_OFF_IMMEDIATE)
            }
            disable == null -> CoreText.Res(CoreTextKey.SIOP_SDHMS_RESTARTED_ON)
            else -> CoreText.Res(CoreTextKey.SIOP_ON_IMMEDIATE)
        }
    }
}
