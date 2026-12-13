package com.exyvolt.app.core

/** One hardware operation, serialized by the ViewModel. No disk curve changes before confirmation. */
internal class ProfileSession(private val repo: KernelRepository) {
    private lateinit var before: List<FvPoint>
    private lateinit var trial: List<FvPoint>
    private val undo = mutableListOf<suspend () -> Unit>()

    suspend fun stage(raw: String?, cpu: List<FvPoint>? = null, unlockCpu: Boolean = false) {
        before = repo.liveCurves()
        trial = repo.planCurves(before, cpu, raw)
        if (!unlockCpu && cpu != null && cpu.indices.any { i ->
                cpu[i] != before[i] && cpu[i].deltaSteps < -HardwareSpec.CPU_UV_HARD_CAP
            }) coreError(CoreTextKey.PROFILE_UNLOCK, "CPU curve requires Advanced unlock")
        repo.replaceCurves(before, trial)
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
        repo.replaceCurves(before, trial)
    }

    suspend fun confirmCurves(sweep: String? = null): CoreText? {
        try {
            checkCompatible(repo.liveCurves() == trial)
            return sweep?.let { repo.saveCustomCurva(it) }
        } catch (failure: Exception) {
            rollback()
            throw failure
        }
    }

    suspend fun rollback() {
        var failed = false
        for (action in undo.asReversed()) {
            if (runCatching { action() }.isFailure) failed = true
        }
        repo.restoreCurves(before)
        if (failed) coreError(CoreTextKey.PROFILE_RESTORE, "Settings rollback incomplete")
    }

    private suspend fun setRange(key: String, lo: Int, hi: Int) {
        if (key == "G3D") repo.setGpuFreq(lo, hi) else repo.setCpuFreq(key, lo, hi)
    }

    private suspend fun changeRange(key: String, lo: Int, hi: Int, old: ClockRequests.Request?) {
        if (old != null) undo += { setRange(key, old.minKhz, old.maxKhz) }
        else undo += { coreError(CoreTextKey.PROFILE_RESTORE, "Previous request unavailable") }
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
                changeRange(key, range.first, range.second, previous[key])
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
            checkCompatible(repo.liveCurves() == trial)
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
                val old = previous[key]
                if (old != null && old.minKhz == range.first && old.maxKhz == range.second) continue
                changeRange(key, range.first, range.second, old)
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
