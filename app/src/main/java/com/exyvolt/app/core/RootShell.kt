package com.exyvolt.app.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.util.UUID
import java.util.concurrent.TimeUnit

data class ShellResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val stderrUi: CoreText? = null
) {
    val isSuccess: Boolean get() = exitCode == 0
    val stderrText: CoreText get() = stderrUi ?: CoreText.Raw(stderr)
}

/** Like [runCatching], but always rethrows coroutine [CancellationException]. */
internal inline fun <R> runSuspendCatching(block: () -> R): Result<R> = try {
    Result.success(block())
} catch (exc: CancellationException) {
    throw exc
} catch (exc: Throwable) {
    Result.failure(exc)
}

/**
 * Closed-allowlist safety policy: blocks hazardous sysfs/debugfs nodes that trigger kernel panics
 * or reset kernel counters, and restricts root writes to explicitly approved prefixes.
 */
object ProbePolicy {
    private val FORBIDDEN_SUBSTRINGS = listOf(
        "power-rail-dbg",
        "thermal_status",
        "time_in_state_json",
        "/sys/kernel/margin/margin",
        "/proc/reset_summary"
    )

    /** GPU and cpufreq policies come from the active chip profile so only this SoC's nodes are allowed. */
    private val ALLOWED_WRITE_PREFIXES: List<String> by lazy { allowedWritePrefixes(ChipProfiles.current) }

    fun allowedWritePrefixes(profile: ChipProfile): List<String> =
        listOf(
            "${profile.gpuDevfreqDir}/",
            "/sys/kernel/gpu/gpu_max_clock",
            "/sys/kernel/gpu/gpu_siop_max_clock",
            "/sys/class/devfreq/17000010"
        ) +
            profile.policies.map { "/sys/devices/system/cpu/cpufreq/$it/" } +
            listOf(
                "/sys/devices/platform/exynos-dsufreq/dsufreq/",
                "/sys/class/power_supply/battery/batt_slate_mode",
                "${HardwareSpec.KSU_MOD_DIR}/"
            )

    /** Private directories owned by this app (registered at runtime for multi-user support). */
    private val appDirPrefixes = java.util.concurrent.CopyOnWriteArraySet<String>()

    fun registerAppDir(path: String) {
        appDirPrefixes += path.trimEnd('/') + "/"
    }

    fun assertSafeCommand(cmd: String) {
        FORBIDDEN_SUBSTRINGS.forEach { bad ->
            coreRequire(
                !cmd.contains(bad),
                uiText = { CoreText.Res(CoreTextKey.SHELL_POLICY_READ_BLOCKED, bad) },
                debugMessage = { "Operação bloqueada por segurança (ProbePolicy): acesso proibido a '$bad'." }
            )
        }
    }

    fun assertWritablePath(path: String) {
        FORBIDDEN_SUBSTRINGS.forEach { bad ->
            coreRequire(
                !path.contains(bad),
                uiText = { CoreText.Res(CoreTextKey.SHELL_POLICY_WRITE_BLOCKED, path, bad) },
                debugMessage = { "Escrita bloqueada por segurança: '$path' contém '$bad'." }
            )
        }
        val allowed = path == HardwareSpec.SIOP_DISABLE_FILE ||
            ALLOWED_WRITE_PREFIXES.any { path.startsWith(it) } ||
            appDirPrefixes.any { path.startsWith(it) }
        coreRequire(
            allowed,
            uiText = { CoreText.Res(CoreTextKey.SHELL_POLICY_ALLOWLIST_BLOCKED, path) },
            debugMessage = { "Escrita bloqueada por lista fechada (ProbePolicy): '$path'." }
        )
    }
}

class RootShell(private val timeoutSeconds: Long = 20L) {

    suspend fun requestRootDirect(): Boolean {
        val res = exec("id -u")
        return res.isSuccess && res.stdout.lineSequence().lastOrNull()?.trim() == "0"
    }

    suspend fun exec(command: String): ShellResult = withContext(Dispatchers.IO) {
        ProbePolicy.assertSafeCommand(command)
        RootSessions.exec(command, TimeUnit.SECONDS.toMillis(timeoutSeconds))
    }

    suspend fun readFile(path: String): String? {
        ProbePolicy.assertSafeCommand(path)
        val res = exec("cat ${shellQuote(path)} 2>/dev/null")
        return if (res.isSuccess && res.stdout.isNotBlank()) res.stdout else null
    }

    suspend fun writeFile(path: String, value: String): ShellResult {
        ProbePolicy.assertWritablePath(path)
        return exec("printf '%s\\n' ${shellQuote(value)} > ${shellQuote(path)}")
    }

    companion object {
        fun shellQuote(raw: String): String = "'" + raw.replace("'", "'\"'\"'") + "'"
    }
}

/**
 * Pooled persistent `su` sessions. Spawning a fresh `su` costs ~30 ms (plus a toast and log entry
 * on Magisk), while running a command in an open session takes ~2 ms.
 *
 * Each session runs one command at a time. When all are busy, another opens up to [MAX_OPEN] so
 * telemetry never blocks behind a long operation. Beyond that, commands fall back to one-shot `su -c`.
 */
internal object RootSessions {
    private const val MAX_OPEN = 3
    private const val MAX_IDLE = 2

    private val idle = ArrayList<RootSession>()
    private var open = 0

    fun exec(command: String, timeoutMs: Long): ShellResult {
        repeat(2) {
            val session = try {
                acquire()
            } catch (exc: IOException) {
                return ShellResult(
                    127,
                    "",
                    exc.message ?: "Binário 'su' não encontrado.",
                    exc.message?.let { CoreText.Raw(it) } ?: CoreText.Res(CoreTextKey.SHELL_SU_NOT_FOUND)
                )
            } ?: return oneShot(command, timeoutMs)
            val res = try {
                session.run(command, timeoutMs)
            } catch (t: Throwable) {
                // Interrupted mid-command: session state is uncertain, drop it from the pool.
                session.close()
                release(session)
                throw t
            }
            release(session)
            // null: idle session died before receiving the command; retry on another session.
            if (res != null) return res
        }
        return oneShot(command, timeoutMs)
    }

    private fun acquire(): RootSession? {
        synchronized(this) {
            while (idle.isNotEmpty()) {
                val s = idle.removeAt(idle.size - 1)
                if (s.alive) return s
                open--
                s.close()
            }
            if (open >= MAX_OPEN) return null
            open++
        }
        return try {
            RootSession.start(listOf("su"))
        } catch (exc: IOException) {
            synchronized(this) { open-- }
            throw exc
        }
    }

    private fun release(s: RootSession) {
        val keep = synchronized(this) {
            if (s.alive && idle.size < MAX_IDLE) {
                idle.add(s)
                true
            } else {
                open--
                false
            }
        }
        if (!keep) s.close()
    }

    /** One `su` per command (fallback): used only when all pooled sessions are busy. */
    private fun oneShot(command: String, timeoutMs: Long): ShellResult {
        val process = try {
            ProcessBuilder("su", "-c", command).start()
        } catch (exc: IOException) {
            return ShellResult(
                127,
                "",
                exc.message ?: "Binário 'su' não encontrado.",
                exc.message?.let { CoreText.Raw(it) } ?: CoreText.Res(CoreTextKey.SHELL_SU_NOT_FOUND)
            )
        }
        val stdoutBuilder = StringBuilder()
        val stderrBuilder = StringBuilder()

        val outThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                    reader.lineSequence().forEach { stdoutBuilder.appendLine(it) }
                }
            }
        }
        val errThread = Thread {
            runCatching {
                BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                    reader.lineSequence().forEach { stderrBuilder.appendLine(it) }
                }
            }
        }
        outThread.start()
        errThread.start()

        val finished = try {
            process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (exc: InterruptedException) {
            process.destroyForcibly()
            Thread.currentThread().interrupt()
            throw exc
        }
        if (!finished) {
            process.destroyForcibly()
            outThread.join(300)
            errThread.join(300)
            return ShellResult(
                124,
                stdoutBuilder.toString().trim(),
                timeoutMessage(timeoutMs),
                timeoutText(timeoutMs)
            )
        }
        outThread.join(1000)
        errThread.join(1000)

        return ShellResult(
            exitCode = process.exitValue(),
            stdout = stdoutBuilder.toString().trim(),
            stderr = stderrBuilder.toString().trim()
        )
    }

    fun timeoutMessage(timeoutMs: Long): String = "Timeout após ${TimeUnit.MILLISECONDS.toSeconds(timeoutMs)}s"

    fun timeoutText(timeoutMs: Long): CoreText = CoreText.Res(CoreTextKey.SHELL_TIMEOUT, TimeUnit.MILLISECONDS.toSeconds(timeoutMs))
}

/**
 * Single persistent shell process. Each command runs as `( eval ' <cmd>' ) </dev/null`: the subshell
 * isolates cd, variables, and exit; eval receives the single-quoted command so syntax errors only
 * abort the subshell (matching `su -c`, and the leading space keeps a leading '-' from being parsed
 * as an eval flag); /dev/null keeps the command from consuming subsequent lines. Unique stdout (with
 * exit code) and stderr sentinel markers delimit command completion.
 */
internal class RootSession private constructor(private val process: Process) {
    private val token = "exv" + UUID.randomUUID().toString().replace("-", "")
    private val outMark = "\n$token "
    private val errMark = "\n$token\n"

    private val lock = Object()
    /** 0: stdout, 1: stderr. */
    private val bufs = arrayOf(StringBuilder(), StringBuilder())
    private val scan = intArrayOf(0, 0)
    private val eof = booleanArrayOf(false, false)
    private val stdin = OutputStreamWriter(process.outputStream, Charsets.UTF_8)
    private var used = false
    @Volatile private var closed = false

    init {
        pump(process.inputStream, 0)
        pump(process.errorStream, 1)
    }

    val alive: Boolean get() = !closed && process.isAlive && synchronized(lock) { !eof[0] && !eof[1] }

    /**
     * Runs [command] and waits for both sentinel markers. Returns null only when a previously used
     * session had already closed before the command was written, so the caller can safely retry.
     */
    fun run(command: String, timeoutMs: Long): ShellResult? {
        val line = "( eval ${RootShell.shellQuote(" $command")} ) </dev/null; r=\$?; echo; echo \"$token \$r\"; echo >&2; echo $token >&2\n"
        synchronized(lock) { reset() }
        try {
            stdin.write(line)
            stdin.flush()
        } catch (exc: IOException) {
            if (used) return null
            return ended()
        }
        used = true
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        synchronized(lock) {
            while (true) {
                val out = find(0, outMark)
                val err = find(1, errMark)
                if (out >= 0 && err >= 0) {
                    val codeEnd = bufs[0].indexOf("\n", out + outMark.length)
                    if (codeEnd >= 0) {
                        val code = bufs[0].substring(out + outMark.length, codeEnd).trim().toIntOrNull() ?: -1
                        val res = ShellResult(code, clean(bufs[0].substring(0, out)), clean(bufs[1].substring(0, err)))
                        reset()
                        return res
                    }
                }
                if (eof[0] || eof[1]) break
                val left = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (left <= 0) {
                    val partial = clean(bufs[0].toString())
                    close()
                    return ShellResult(
                        124,
                        partial,
                        RootSessions.timeoutMessage(timeoutMs),
                        RootSessions.timeoutText(timeoutMs)
                    )
                }
                lock.wait(left)
            }
        }
        return ended()
    }

    /** Closes stdin so the shell exits after the current command (app UID cannot signal root shells). */
    fun close() {
        closed = true
        runCatching { stdin.close() }
        process.destroy()
    }

    /** Session terminated before sentinel markers (su denied or killed): return su's exit code and output. */
    private fun ended(): ShellResult {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1)
        synchronized(lock) {
            while (!(eof[0] && eof[1])) {
                val left = TimeUnit.NANOSECONDS.toMillis(until - System.nanoTime())
                if (left <= 0) break
                lock.wait(left)
            }
        }
        val code = if (process.waitFor(1, TimeUnit.SECONDS)) process.exitValue() else -1
        close()
        return synchronized(lock) {
            val cleanedErr = clean(bufs[1].toString())
            ShellResult(
                if (code == 0) -1 else code,
                clean(bufs[0].toString()),
                cleanedErr.ifEmpty { "Sessão root encerrada." },
                if (cleanedErr.isEmpty()) CoreText.Res(CoreTextKey.SHELL_SESSION_CLOSED) else null
            )
        }
    }

    /** Finds sentinel position in buffer [i], scanning only newly arrived bytes. */
    private fun find(i: Int, mark: String): Int {
        val b = bufs[i]
        val at = b.indexOf(mark, maxOf(0, scan[i] - mark.length))
        if (at < 0) scan[i] = b.length
        return at
    }

    private fun reset() {
        for (i in 0..1) {
            if (bufs[i].capacity() > 1 shl 18) bufs[i] = StringBuilder() else bufs[i].setLength(0)
            scan[i] = 0
        }
    }

    private fun pump(stream: InputStream, i: Int) {
        Thread({
            val chars = CharArray(8192)
            try {
                InputStreamReader(stream, Charsets.UTF_8).use { reader ->
                    while (true) {
                        val n = reader.read(chars)
                        if (n < 0) break
                        synchronized(lock) {
                            bufs[i].append(chars, 0, n)
                            lock.notifyAll()
                        }
                    }
                }
            } catch (_: IOException) {
            } finally {
                synchronized(lock) {
                    eof[i] = true
                    lock.notifyAll()
                }
            }
        }, if (i == 0) "exyvolt-su-out" else "exyvolt-su-err").apply { isDaemon = true }.start()
    }

    companion object {
        /** [argv]: `su` in the app; JVM unit tests spawn plain `sh`. */
        fun start(argv: List<String>): RootSession = RootSession(ProcessBuilder(argv).start())

        /** Matches one-shot normalization (\n line endings, trimmed ends). */
        private fun clean(s: String): String = s.replace("\r\n", "\n").replace('\r', '\n').trim()
    }
}
