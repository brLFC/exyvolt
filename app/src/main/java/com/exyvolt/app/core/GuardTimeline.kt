package com.exyvolt.app.core

/**
 * When the GPU hangs, sgpu only enters recovery (triggering te_gguard) after the job timeout:
 * 5 s for graphics work (gfx_timeout in amdgpu_device.c). The trigger can arrive one or two steps
 * after the offending step, or after stock has been restored on the way to the next clock.
 *
 * This timeline records when each step's UV was active so the shallowest step that could have hung
 * the GPU is blamed: that step and all deeper ones fail.
 */
class GuardTimeline(private val lookbackNs: Long = LOOKBACK_NS) {

    private class Span(val step: Int, val fromNs: Long, var toNs: Long = OPEN)

    private val spans = mutableListOf<Span>()

    /** Step [step] UV became active at [nowNs] (closing the previous active step, if any). */
    fun applied(step: Int, nowNs: Long) {
        restored(nowNs)
        spans += Span(step, nowNs)
    }

    /** Stock voltages were restored at [nowNs] (te_curve rmmod). */
    fun restored(nowNs: Long) {
        spans.lastOrNull()?.let { if (it.toNs == OPEN) it.toNs = nowNs }
    }

    /**
     * te_gguard fired between [fromNs] and [toNs]; the GPU hung up to [lookbackNs] earlier.
     * Returns the shallowest step active in that window, or null if only stock was active.
     */
    fun culprit(fromNs: Long, toNs: Long): Int? =
        spans.filter { it.fromNs <= toNs && it.toNs >= fromNs - lookbackNs }.minOfOrNull { it.step }

    fun clear() = spans.clear()

    companion object {
        private const val OPEN = Long.MAX_VALUE

        /** sgpu gfx_timeout (5 s) plus 1 s margin. */
        const val LOOKBACK_NS = 6_000_000_000L

        /** Wait duration after restoring stock so late hangs from the final steps surface. */
        const val SETTLE_MS = 6_000L
    }
}
