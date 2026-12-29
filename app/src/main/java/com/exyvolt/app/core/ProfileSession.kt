package com.exyvolt.app.core

import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/** One hardware operation, serialized by the ViewModel. No disk curve changes before confirmation. */
internal class ProfileSession(private val repo: KernelRepository) {
    private lateinit var before: List<FvPoint>
    private lateinit var trial: List<FvPoint>
    private val undo = mutableListOf<suspend () -> Unit>()

    /** [trialRun]: false only for changes applied without the 15 s confirmation (GPU back to stock). */
    suspend fun stage(raw: String?, cpu: List<FvPoint>? = null, unlockCpu: Boolean = false, trialRun: Boolean = true) {
        before = repo.liveCurves()
        trial = repo.planCurves(before, cpu, raw)
        if (!unlockCpu && cpu != null && cpu.indices.any { i ->
                cpu[i] != before[i] && cpu[i].deltaSteps < -HardwareSpec.CPU_UV_HARD_CAP
            }) coreError(CoreTextKey.PROFILE_UNLOCK, "CPU curve requires Advanced unlock")
        if (trialRun) replaceAsTrial() else repo.replaceCurves(before, trial)
    }

    /** Domains whose voltage must move again if everything goes back to stock. */
    private fun undervolted(): Set<String> =
        (before + trial).filter { it.curUv != it.origUv }.map { it.domain }.toSet()

    /** Applies the trial with a root-side expiry, so it ends even if this process is killed. */
    private suspend fun replaceAsTrial() {
        if (before == trial) return
        repo.armTrial(undervolted())
        try {
            repo.replaceCurves(before, trial)
        } catch (failure: Throwable) {
            // replaceCurves put the previous curves back, or failed to: then the expiry stays armed.
            withContext(NonCancellable) {
                if (runCatching { repo.liveCurves() == before }.getOrDefault(false)) repo.disarmTrial()
            }
            throw failure
        }
    }

    suspend fun stageManual(source: List<FvPoint>, edits: Map<String, List<Int>>) {
        before = repo.liveCurves()
        val chip = ChipProfiles.current
        checkCompatible(ProfileCurves.capture(source, chip) == before)
        val current = ProfileCurves.steps(before)
        checkCompatible(edits.all { (key, values) -> current[key]?.size == values.size })
        trial = ProfileCurves.capture(before.map { row ->
            val step = edits[row.domain]?.get(row.index) ?: row.deltaSteps
            row.copy(curUv = row.origUv + step * HardwareSpec.STEP_UV)
        }, chip)
        replaceAsTrial()
    }

    suspend fun confirmCurves(sweep: String? = null): CoreText? {
        try {
            checkCompatible(repo.disarmTrial() && repo.liveCurves() == trial)
            return sweep?.let { repo.saveCustomCurva(it) }
        } catch (failure: Exception) {
            rollback()
            throw failure
        }
    }

    /** Back to the curves in place before the trial. If that fails, the expiry returns to stock. */
    suspend fun rollback() {
        // A fresh countdown covers this rollback too, instead of expiring in the middle of it.
        if (before != trial) runCatching { repo.armTrial(undervolted()) }
        var failed = false
        for (action in undo.asReversed()) {
            if (runCatching { action() }.isFailure) failed = true
        }
        repo.restoreCurves(before)
        repo.disarmTrial()
        if (failed) coreError(CoreTextKey.PROFILE_RESTORE, "Settings rollback incomplete")
    }

    private suspend fun setRange(key: String, lo: Int, hi: Int) {
        if (key == "G3D") repo.setGpuFreq(lo, hi) else repo.setCpuFreq(key, lo, hi)
    }

    /** With no known previous request, undoing releases [domain] to its full range and says so. */
    private suspend fun changeRange(key: String, lo: Int, hi: Int, old: ClockRequests.Request?, domain: ClockDomainCaps?) {
        undo += when {
            old != null -> suspend { setRange(key, old.minKhz, old.maxKhz) }
            else -> suspend {
                if (key == "G3D") setRange(key, 0, 0)
                else if (domain != null && domain.hwMinKhz in 1..domain.hwMaxKhz) setRange(key, domain.hwMinKhz, domain.hwMaxKhz)
                coreError(CoreTextKey.PROFILE_RESTORE, "Previous request unavailable")
            }
        }
        setRange(key, lo, hi)
    }

    /** The user confirmed resetting both processors. Leave SIOP, governors and saved files alone. */
    suspend fun resetToFactory() {
        val chip = ChipProfiles.current
        val domains = repo.readClockDomains()
        val ranges = factoryRanges(domains, chip)
        val previous = repo.profileClockRequests(domains)
        before = repo.liveCurves()
        trial = ProfileCurves.factory(before, chip)
        repo.replaceCurves(before, trial)
        try {
            // Restore known ranges first so they can be undone if a later write fails.
            for ((key, range) in ranges.entries.sortedBy { it.key !in previous }) {
                changeRange(key, range.first, range.second, previous[key], domains.firstOrNull { it.key == key })
            }
            checkCompatible(repo.liveCurves() == trial)
        } catch (failure: Exception) {
            rollback()
            throw failure
        }
    }

    companion object {
        fun factoryRanges(domains: List<ClockDomainCaps>, chip: ChipProfile): Map<String, Pair<Int, Int>> {
            val byKey = domains.associateBy { it.key }
            return chip.policies.associateWith { policy ->
                val domain = byKey[policy]
                if (domain == null || domain.hwMinKhz !in 1..domain.hwMaxKhz) {
                    coreError(CoreTextKey.PROFILE_TABLE_INVALID, "Missing hardware limits for $policy")
                }
                domain.hwMinKhz to domain.hwMaxKhz
            } + ("G3D" to (0 to 0))
        }
    }

    suspend fun confirm(profile: TuningProfile) {
        try {
            checkCompatible(repo.disarmTrial() && repo.liveCurves() == trial)
            val domains = repo.readClockDomains()
            val clocks = domains.associateBy { it.key }
            val previous = repo.profileClockRequests(domains)
            val gpuGov = repo.readGpuGovernorInfo()
            val gpuMin = profile.gpuMinKhz
            val gpuMax = profile.gpuMaxKhz
            checkCompatible((gpuMin == null) == (gpuMax == null))
            val bounds = profile.cpuBounds.toMutableMap()
            if (gpuMin != null && gpuMax != null) bounds["G3D"] = gpuMin to gpuMax
            for ((key, range) in bounds) {
                val frequencies = clocks[key]?.availableFreqsKhz.orEmpty()
                checkCompatible(range.first in frequencies && range.second in frequencies && range.first <= range.second)
            }
            for ((policy, gov) in profile.cpuGovernors) {
                val domain = clocks.getValue(policy)
                checkCompatible(gov in domain.availableGovernors && domain.governor in domain.availableGovernors)
            }
            val sub = profile.gpuSubGov
            if (sub != null && sub != gpuGov.subGovernor) {
                checkCompatible(gpuGov.sgpuActive && sub in gpuGov.subAvailable && gpuGov.subGovernor in gpuGov.subAvailable)
            }
            for ((policy, gov) in profile.cpuGovernors) {
                val old = clocks.getValue(policy).governor
                if (old == gov) continue
                undo += { repo.setCpuGovernor(policy, old) }
                repo.setCpuGovernor(policy, gov)
            }
            for ((key, range) in bounds) {
                val old = previous[key] ?: continue
                if (old.minKhz == range.first && old.maxKhz == range.second) continue
                changeRange(key, range.first, range.second, old, clocks[key])
            }
            if (sub != null && sub != gpuGov.subGovernor) {
                undo += { repo.setGpuSubGovernor(requireNotNull(gpuGov.subGovernor)) }
                repo.setGpuSubGovernor(sub)
            }
            profile.siopDisabled?.let { disabled ->
                val old = repo.readTelemetry().siopDisabled
                    ?: coreError(CoreTextKey.SIOP_UNVERIFIED, "SDHMS configuration is unreadable")
                if (old != disabled) {
                    undo += { repo.setSiopEnabled(!old) }
                    repo.setSiopEnabled(!disabled)
                } else if (disabled && repo.readSiopPending()) {
                    repo.restartSdhms()
                }
            }
            // Last, once every step that can be undone exactly has succeeded.
            for ((key, range) in bounds) {
                if (key !in previous) changeRange(key, range.first, range.second, null, clocks[key])
            }
            checkCompatible(repo.liveCurves() == trial)
            profile.curvaText?.let { repo.saveCustomCurva(it) }
        } catch (failure: Exception) {
            rollback()
            throw failure
        }
    }

    private fun checkCompatible(ok: Boolean) {
        if (!ok) coreError(CoreTextKey.PROFILE_TABLE_INVALID, "Incompatible profile or readback")
    }
}
