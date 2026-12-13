package com.exyvolt.app.core

/** CPU rows include factory clocks and voltages so a firmware change cannot silently shift indices. */
object ProfileCurves {
    fun encode(rows: List<FvPoint>): String = rows.joinToString(";") {
        "${it.domain},${it.index},${it.rateKhz},${it.origUv},${it.curUv}"
    }

    fun decode(raw: String): List<FvPoint> = raw.split(';').map { row ->
        val f = row.split(',')
        require(f.size == 5 && f[0].startsWith("CPUCL"))
        FvPoint(f[0], f[1].toInt(), f[2].toInt(), f[3].toInt(), f[4].toInt())
    }

    private fun checkTable(ok: Boolean) = coreRequire(ok,
        { CoreText.Res(CoreTextKey.PROFILE_TABLE_INVALID) }) { "Incomplete or incompatible voltage table" }

    fun capture(points: List<FvPoint>, chip: ChipProfile): List<FvPoint> {
        val groups = points.groupBy { it.domain }
        val sizes = chip.clusters.associate { it.domainName to it.numLevels } + ("G3D" to chip.gpuLevels)
        return sizes.flatMap { (domain, count) ->
            val rows = groups[domain].orEmpty().sortedBy { it.index }
            checkTable(rows.size == count)
            val gpu = domain == "G3D"
            val floor = if (gpu) HardwareSpec.gpuFloorUv(rows) else HardwareSpec.FLOOR_UV
            val limit = if (gpu) HardwareSpec.MAX_GPU_DROP_STEPS else HardwareSpec.CPU_UV_UNLOCKED_CAP
            rows.forEachIndexed { i, p ->
                checkTable(p.index == i && p.rateKhz > 0 && p.origUv > 0 && p.curUv > 0 &&
                    p.deltaSteps in -limit..0 && p.curUv == p.origUv + p.deltaSteps * HardwareSpec.STEP_UV &&
                    (p.curUv == p.origUv || p.curUv >= floor))
            }
            rows
        }
    }

    /** Null CPU data means a legacy or GPU-only change. Explicit zero rows mean stock CPU. */
    fun target(live: List<FvPoint>, cpu: List<FvPoint>?, gpu: List<Int>, chip: ChipProfile): List<FvPoint> {
        val current = capture(live, chip)
        val currentCpu = current.filter { it.domain != "G3D" }
        val nextCpu = cpu ?: currentCpu
        checkTable(nextCpu.size == currentCpu.size && nextCpu.indices.all { i ->
            val row = currentCpu[i]
            nextCpu[i].copy(curUv = row.curUv) == row
        })
        checkTable(gpu.size == chip.gpuLevels && gpu.all { it in -HardwareSpec.MAX_GPU_DROP_STEPS..0 })
        val nextGpu = current.filter { it.domain == "G3D" }.map {
            it.copy(curUv = it.origUv + gpu[it.index] * HardwareSpec.STEP_UV)
        }
        return capture(nextCpu + nextGpu, chip)
    }

    /** Explicit full reset. A GPU-only reset instead passes null CPU rows to target(). */
    fun factory(live: List<FvPoint>, chip: ChipProfile): List<FvPoint> =
        capture(live, chip).map { it.copy(curUv = it.origUv) }

    fun changedDomains(before: List<FvPoint>, after: List<FvPoint>): Set<String> {
        checkTable(before.size == after.size)
        return buildSet {
            after.forEachIndexed { i, row ->
                checkTable(row.copy(curUv = before[i].curUv) == before[i])
                if (row.curUv != before[i].curUv) add(row.domain)
            }
        }
    }

    fun steps(rows: List<FvPoint>): Map<String, List<Int>> =
        rows.groupBy { it.domain }.mapValues { (_, values) -> values.sortedBy { it.index }.map { it.deltaSteps } }
}
