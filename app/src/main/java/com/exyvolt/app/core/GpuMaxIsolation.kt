package com.exyvolt.app.core

/** Record of the `gpu_max_clock` mode this app replaced, tied to the boot in which it did so. */
internal object GpuMaxIsolation {
    private val MODE_RE = Regex("^[0-7]{3}$")

    /** Null when the current mode is unreadable or already read-only: there is nothing of ours to undo. */
    fun record(mode: String, bootHash: String?): String? =
        if (bootHash != null && MODE_RE.matches(mode) && mode != "444") "$mode $bootHash" else null

    /** Mode to put back, or null for a malformed record or one from another boot. */
    fun modeToRestore(record: String, bootHash: String?): String? {
        val f = record.trim().split(' ')
        return f[0].takeIf { f.size == 2 && f[1] == bootHash && record(it, bootHash) != null }
    }
}
