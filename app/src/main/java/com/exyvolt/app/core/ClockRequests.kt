package com.exyvolt.app.core

/**
 * User-requested clock bounds per domain ("G3D" or CPU cpufreq policy).
 *
 * The kernel does not expose the raw user request: `scaling_max_freq` and devfreq `max_freq` report
 * the effective ceiling (the minimum of user request, thermal cooling, and Samsung performance QoS).
 * When the device is warm, raising the max succeeds in the kernel, but reading back returns the
 * current cap. Persisting the user request lets the UI display request and cap separately, and lets
 * frequency-cycling helpers restore the request (not the thermal cap) after applying a curve.
 *
 * Requests apply only to the current boot, after which the kernel resets to stock bounds.
 */
object ClockRequests {
    data class Request(val minKhz: Int, val maxKhz: Int)

    /** Profile snapshots omit unknown domains instead of turning a temporary boost or cap into a request. */
    fun forProfile(domains: List<ClockDomainCaps>, requests: Map<String, Request>): Map<String, Request> =
        domains.mapNotNull { domain ->
            val r = requests[domain.key] ?: return@mapNotNull null
            if (r.minKhz in domain.availableFreqsKhz && r.maxKhz in domain.availableFreqsKhz) domain.key to r else null
        }.toMap()

    /** Source holding the ceiling below the requested max. */
    enum class CapSource(val label: String) { THERMAL("pelo térmico"), SYSTEM("pelo sistema") }

    fun encode(bootHash: String, requests: Map<String, Request>): String = buildString {
        appendLine("boot=$bootHash")
        requests.forEach { (k, r) -> appendLine("$k ${r.minKhz} ${r.maxKhz}") }
    }

    /** Empty if the file belongs to another boot, boot hash is unavailable, or content is malformed. */
    fun parse(text: String?, bootHash: String?): Map<String, Request> {
        if (text == null || bootHash == null) return emptyMap()
        val lines = text.lines().filter { it.isNotBlank() }
        if (lines.firstOrNull() != "boot=$bootHash") return emptyMap()
        return lines.drop(1).mapNotNull { line ->
            val f = line.trim().split(Regex("\\s+"))
            val min = f.getOrNull(1)?.toIntOrNull()
            val max = f.getOrNull(2)?.toIntOrNull()
            if (f.size != 3 || min == null || max == null || min < 0 || max < min) null else f[0] to Request(min, max)
        }.toMap()
    }

    /** Cooling device name for the domain: GPU has its own, and the n-th CPU cluster uses thermal-cpufreq-n. */
    fun coolingType(key: String, policies: List<String>): String? =
        if (key == "G3D") "thermal-gpufreq-0" else policies.indexOf(key).takeIf { it >= 0 }?.let { "thermal-cpufreq-$it" }

    fun capSource(key: String, policies: List<String>, cooling: Map<String, Int>): CapSource =
        if ((coolingType(key, policies)?.let { cooling[it] } ?: 0) > 0) CapSource.THERMAL else CapSource.SYSTEM

    /**
     * Domains whose saved request is stale because another tool changed the bounds outside the app:
     * kernel shows a max above the request or a min below it. The effective floor is max(request,
     * system boosts), so it only drops below the request if the request itself changed; the exception
     * is a floor clamped to the ceiling (min == max) when thermal throttling drops the ceiling below
     * the requested min.
     */
    fun stale(domains: List<ClockDomainCaps>, requests: Map<String, Request>): Set<String> =
        domains.filter { d ->
            val r = requests[d.key] ?: return@filter false
            d.maxKhz > r.maxKhz || (d.minKhz > 0 && d.minKhz < r.minKhz && d.minKhz != d.maxKhz)
        }.map { it.key }.toSet()

    /**
     * Initial baseline requests for untouched domains currently reported at the full hardware range:
     * with no boost or cap active, that is the user range. Without this, an untouched domain's slider
     * minimum would jump up and down with system boosts.
     */
    fun baseline(domains: List<ClockDomainCaps>, requests: Map<String, Request>): Map<String, Request> =
        domains.filter { d ->
            d.key !in requests && d.hwMinKhz > 0 && d.hwMaxKhz > d.hwMinKhz &&
                d.minKhz == d.hwMinKhz && d.maxKhz == d.hwMaxKhz
        }.associate { it.key to Request(it.hwMinKhz, it.hwMaxKhz) }

    /**
     * Marks domains where the effective ceiling is below the requested max or the effective floor is
     * above the requested min (a system boost tracking load).
     */
    fun annotate(
        domains: List<ClockDomainCaps>,
        requests: Map<String, Request>,
        cooling: Map<String, Int>,
        policies: List<String>
    ): List<ClockDomainCaps> = domains.map { d ->
        val r = requests[d.key] ?: return@map d
        val capped = d.maxKhz > 0 && r.maxKhz > d.maxKhz && r.maxKhz in d.availableFreqsKhz
        val boosted = r.minKhz < d.minKhz && r.minKhz in d.availableFreqsKhz
        d.copy(
            requestedMaxKhz = if (capped) r.maxKhz else d.requestedMaxKhz,
            capSource = if (capped) capSource(d.key, policies, cooling) else d.capSource,
            requestedMinKhz = if (boosted) r.minKhz else d.requestedMinKhz
        )
    }

    /**
     * Max clock to restore after cycling a CPU cluster: saved request if present, otherwise what the
     * kernel showed if no cooling device was capping it. When cooled with no saved request, the kernel
     * value is the thermal cap and writing it back would lock it as a user limit, so restore hwMaxKhz.
     */
    fun cpuMaxToRestore(request: Request?, shownMaxKhz: Int, hwMaxKhz: Int, cooled: Boolean): Int =
        request?.maxKhz ?: if (cooled) hwMaxKhz else shownMaxKhz

    /**
     * GPU range to restore after cycling devfreq (null = stock): saved request only. Kernel readings
     * before the cycle cannot be trusted because min may be a system boost and max a thermal cap, and
     * writing them back would pin them as user limits. Full table range == stock.
     */
    fun gpuRangeToRestore(request: Request?, tableMinKhz: Int, tableMaxKhz: Int): Request? =
        request?.takeIf { it.maxKhz > 0 && (it.minKhz > tableMinKhz || it.maxKhz < tableMaxKhz) }
}
