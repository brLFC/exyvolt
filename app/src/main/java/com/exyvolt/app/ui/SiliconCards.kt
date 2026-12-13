package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.DnaMath
import com.exyvolt.app.core.EfficiencyMapReport
import com.exyvolt.app.core.EfficiencyMapState
import com.exyvolt.app.core.FvCheck
import com.exyvolt.app.core.FvTrust
import com.exyvolt.app.core.SiliconDnaEngine
import com.exyvolt.app.core.SiliconDnaReport
import com.exyvolt.app.core.SiliconDnaState
import com.exyvolt.app.core.SiliconDomain
import com.exyvolt.app.core.SiliconMath
import com.exyvolt.app.core.SiliconReport
import com.exyvolt.app.core.StockSource
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlin.math.abs

/** "−56.3 mV" when the chip's voltage is below reference; "+x mV" (rare) when above. */
internal fun marginMvText(mv: Double): String =
    if (mv >= 0) "−${"%.1f".format(mv)} mV" else "+${"%.1f".format(-mv)} mV"

@Composable
internal fun siliconHowToRead(rep: SiliconReport?): String {
    val ref = rep?.referenceTable ?: "G3_ASVG"
    val ver = rep?.asvTableVersion?.let { "v$it" } ?: stringResource(R.string.silicon_ver_fallback)
    val gMax = (rep?.groupCount ?: 12) - 1
    return stringResource(if (ref.startsWith("G3_ASVG")) R.string.silicon_how_g3 else R.string.silicon_how_v, ref, ver, gMax)
}

/** ASV group bar: one segment per ECT group, lit up to the chip's group. */
@Composable
internal fun AsvGroupBar(group: Int?, groupMax: Int) {
    val pal = LocalExyPalette.current
    Row(modifier = Modifier.fillMaxWidth(0.92f), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        repeat(groupMax + 1) { i ->
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(4.dp)
                    .background(if (group != null && i <= group) pal.accent else pal.track)
            )
        }
    }
}

@Composable
internal fun SiliconDomainRow(d: SiliconDomain, groupMax: Int) {
    val pal = LocalExyPalette.current
    val mv = d.meanMarginMv
    val pct = d.meanMarginPct
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(siliconDomainUi(d.key, d.label), fontSize = 12.sp, color = pal.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    d.group?.let { "G$it" } ?: "G?",
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 10.5.sp,
                    color = pal.accent2
                )
            }
            Spacer(Modifier.height(4.dp))
            AsvGroupBar(group = d.group, groupMax = groupMax)
        }
        Spacer(Modifier.width(10.dp))
        Column(horizontalAlignment = Alignment.End) {
            Text(
                mv?.let { marginMvText(it) } ?: "—",
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Bold,
                fontSize = 13.sp,
                color = when {
                    mv == null -> pal.inkDim
                    mv >= 0 -> pal.inkPrimary
                    else -> pal.warn
                }
            )
            // Stock voltage origin is shown only when it does not come from the verified fvmap.
            val source = d.source?.takeIf { it != StockSource.FVMAP }
            Text(
                when {
                    pct == null -> stringResource(if (d.anchors.isEmpty()) R.string.silicon_no_ect_ref else R.string.silicon_volt_unexposed)
                    source != null -> "${"%.1f".format(pct)}% · ${source.uiLabel()}"
                    else -> stringResource(R.string.silicon_anchors_count, pct, d.measured.size)
                },
                fontSize = 10.sp,
                color = if (source == StockSource.UNVERIFIED) pal.warn else pal.inkMuted
            )
        }
    }
}

/** Text summary of a domain's fvmap cross-check against boot. */
@Composable
internal fun fvCheckLine(c: FvCheck): String {
    val k = c.domain.removePrefix("CPU")
    return when (c.trust) {
        FvTrust.CLEAN -> stringResource(R.string.silicon_fv_clean, k, c.compared)
        FvTrust.SHIFTED -> stringResource(
            if (abs(c.offsetSteps) == 1) R.string.silicon_fv_shifted_one else R.string.silicon_fv_shifted_many,
            k,
            c.offsetSteps
        )
        FvTrust.ALTERED -> stringResource(R.string.silicon_fv_altered, k)
        FvTrust.UNVERIFIED -> stringResource(R.string.silicon_fv_unverified, k)
    }
}

/** Text summary of a domain's fuse vs. fvmap cross-check. */
@Composable
internal fun otpCheckLine(d: SiliconDomain): String? {
    val deltas = d.otpDeltasUv ?: return null
    val diffs = d.anchors.zip(deltas).filter { it.second != 0 }
    return if (diffs.isEmpty()) {
        stringResource(R.string.silicon_otp_match, d.key, deltas.size)
    } else {
        val diffText = diffs.joinToString(", ") { (a, delta) ->
            "${a.mhz} MHz: fvmap ${if (delta > 0) "+" else "−"}${"%.2f".format(abs(delta) / 1000.0)} mV"
        }
        stringResource(R.string.silicon_otp_diff, d.key, deltas.size - diffs.size, deltas.size, diffText)
    }
}

/** Silicon quality (X-Ray › Silicon). Receives only the fields it uses so it does not recompose on every telemetry tick. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiliconQualityCard(rep: SiliconReport?, readError: String?, busy: Boolean, hw: Boolean, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    var showInfo by remember { mutableStateOf(false) }
    var showAnchors by remember { mutableStateOf(false) }
    var showRaw by remember { mutableStateOf(false) }
    val groupMax = ((rep?.groupCount ?: 12) - 1).coerceIn(1, 15)

    Panel(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.silicon_card_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent2)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            PanelButton(stringResource(R.string.action_refresh), pal.accent, enabled = hw, onClick = vm::loadSiliconHealth)
        }
        InfoBubbleSection(tag = stringResource(R.string.silicon_info_tag), explanation = siliconHowToRead(rep), expanded = showInfo, onClose = { showInfo = false })
        Spacer(Modifier.height(8.dp))

        if (rep == null) {
            Text(
                when {
                    readError != null -> readError
                    busy -> stringResource(R.string.silicon_reading)
                    else -> stringResource(R.string.silicon_tap_refresh)
                },
                fontSize = 12.sp,
                color = if (readError != null) pal.warn else pal.inkMuted
            )
            return@Panel
        }

        Text(
            listOfNotNull(rep.socName, rep.socId, rep.evt).joinToString(" · ").ifBlank { "Exynos" },
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = pal.inkPrimary
        )
        Text(
            listOfNotNull(rep.asvTableVersion?.let { "ASV v$it" }, rep.lotId?.let { stringResource(R.string.silicon_lot, it) }).joinToString(" · "),
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            color = pal.inkMuted
        )

        val overallMv = rep.overallMarginMv
        val overallPct = rep.overallMarginPct
        if (overallMv != null && overallPct != null) {
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(marginMvText(overallMv), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 24.sp, color = pal.inkPrimary)
                Text(
                    stringResource(R.string.silicon_overall_sub, overallPct, rep.measuredDomains.size),
                    fontSize = 11.sp,
                    lineHeight = 14.sp,
                    color = pal.inkMuted
                )
            }
        }

        // UV applied before reading (boot module): fvmap cannot be used as stock for those domains.
        if (rep.uvChecks.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Text(
                stringResource(R.string.silicon_uv_detected, SiliconMath.shortDomains(rep.uvChecks.map { it.domain })),
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = pal.warn
            )
        }

        Spacer(Modifier.height(8.dp))
        rep.domains.forEach { d -> SiliconDomainRow(d, groupMax) }
        rep.noteTexts.forEach { note ->
            Spacer(Modifier.height(6.dp))
            Text(note.resolve(), fontSize = 10.5.sp, color = pal.warn)
        }

        Spacer(Modifier.height(4.dp))
        ExpandToggleRow(stringResource(R.string.silicon_expand_freq), showAnchors) { showAnchors = !showAnchors }
        AnimatedVisibility(visible = showAnchors) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                val aboveCap = stringResource(R.string.silicon_above_cap)
                rep.domains.filter { it.anchors.isNotEmpty() }.forEach { d ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        siliconDomainUi(d.key, d.label) + (d.maxMhz?.let { stringResource(R.string.silicon_cap_mhz, it) } ?: ""),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = pal.accent2
                    )
                    Text(stringResource(R.string.silicon_freq_header), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                    d.anchors.forEach { a ->
                        val over = d.maxMhz != null && a.mhz > d.maxMhz
                        val chip = a.chipUv?.let { "%7.1f".format(it / 1000.0) } ?: "      —"
                        val margin = a.marginUv?.let { "%6.1f".format(it / 1000.0) } ?: "     —"
                        Text(
                            "%6d %8.1f %s %s%s".format(a.mhz, a.refUv / 1000.0, chip, margin, if (over) aboveCap else ""),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = if (over) pal.inkDim else pal.inkPrimary
                        )
                    }
                }
                if (rep.domains.none { it.anchors.isNotEmpty() }) {
                    Text(stringResource(R.string.silicon_no_ect), fontSize = 11.sp, color = pal.inkMuted)
                }
            }
        }

        ExpandToggleRow(stringResource(R.string.silicon_expand_checks), showRaw) { showRaw = !showRaw }
        AnimatedVisibility(visible = showRaw) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val checks = mutableListOf<String>()
                rep.referenceTable?.let { ref ->
                    val grpSuffix = rep.groupCount?.let { n -> stringResource(R.string.silicon_asv_groups_suffix, n) }.orEmpty()
                    checks += stringResource(R.string.silicon_ref_line, ref, grpSuffix)
                }
                rep.domains.mapNotNull { it.check }.forEach { c -> checks += fvCheckLine(c) }
                rep.groupCheck?.let { (same, total) -> checks += stringResource(R.string.silicon_group_check, same, total) }
                rep.domains.forEach { d -> otpCheckLine(d)?.let { checks += it } }
                rep.gpuTableDeltasUv?.let { deltas ->
                    val diff = deltas.count { it != 0 }
                    checks += if (diff == 0) {
                        stringResource(R.string.silicon_gpu_table_match, deltas.size)
                    } else {
                        stringResource(R.string.silicon_gpu_table_diff, diff, deltas.size)
                    }
                }
                rep.asbVersion?.let { checks += "ASB v$it" }
                if (rep.otherGroups.isNotEmpty()) {
                    val localizedOther = rep.otherGroups.map { (k, g) -> "${siliconOtherGroupUi(k)} G$g" }.joinToString(" · ")
                    checks += stringResource(R.string.silicon_other_groups, localizedOther)
                }
                checks.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkPrimary) }
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.silicon_raw_label), fontSize = 10.5.sp, color = pal.inkMuted)
                Text(rep.rawAsv.ifBlank { stringResource(R.string.silicon_raw_empty) }, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, lineHeight = 12.5.sp, color = pal.inkMuted)
            }
        }

        Spacer(Modifier.height(8.dp))
        PanelButton(stringResource(R.string.action_share_png), pal.accent, enabled = !busy) {
            view.hapticConfirm()
            vm.shareSiliconQualityCard()
        }
    }
}

/**
 * Silicon DNA: real power savings of the Sweep-measured curve. Lives in the Sweep tab because it tests
 * the curve rather than inspecting silicon fuses. Reports a 95% confidence interval: if no difference
 * rises above noise, it states so. [usable] = saved curve can be applied ([curveUsable]); [charging] =
 * charger connected. Receives only the fields it uses so it does not recompose on every telemetry tick.
 */
@Composable
private fun DnaClockChip(label: String, active: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minHeight = 32.dp)
            .alpha(if (enabled || active) 1f else 0.45f)
            .panelKey(pal, active)
            .clickable(enabled = enabled && !active, onClick = onClick)
            .padding(horizontal = 11.dp, vertical = 6.dp)
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = if (active) pal.inkPrimary else pal.inkMuted,
            maxLines = 1
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiliconDnaCard(
    dna: SiliconDnaState,
    effMap: EfficiencyMapState,
    hw: Boolean,
    usable: Boolean,
    charging: Boolean,
    siopOn: Boolean,
    railsAvailable: Boolean,
    busy: Boolean,
    clockOptions: List<DnaMath.ClockOption>,
    selectedKhz: Int?,
    vm: KernelViewModel
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    var showInfo by remember { mutableStateOf(false) }
    val anyRunning = dna.running || effMap.running
    val recOpt = remember(clockOptions) { clockOptions.firstOrNull { it.recommended } }
    val validSelectedKhz = remember(clockOptions, selectedKhz) {
        selectedKhz?.takeIf { k -> clockOptions.any { it.khz == k } }
    }
    val activeOpt = remember(clockOptions, validSelectedKhz, recOpt) {
        validSelectedKhz?.let { k -> clockOptions.firstOrNull { it.khz == k } } ?: recOpt
    }
    Panel(modifier = Modifier.fillMaxWidth(), highlighted = anyRunning) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.dash_header_dna), modifier = Modifier.weight(1f), fontFamily = FontFamily.Monospace, fontSize = 10.sp, letterSpacing = 1.3.sp, color = pal.accent2)
                Spacer(Modifier.width(6.dp))
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            Text(stringResource(R.string.dna_subtitle), fontSize = 11.sp, color = pal.inkMuted)
        }
        InfoBubbleSection(
            tag = stringResource(R.string.dna_info_tag),
            explanation = stringResource(R.string.dna_info_body),
            expanded = showInfo,
            onClose = { showInfo = false }
        )
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            when {
                dna.running -> {
                    PanelButton(stringResource(R.string.action_stop), pal.danger, onClick = vm::stopSiliconDna)
                }
                effMap.running -> {
                    PanelButton(stringResource(R.string.action_stop), pal.danger, onClick = vm::stopEfficiencyMap)
                }
                else -> {
                    PanelButton(stringResource(R.string.dna_btn_measure), pal.accent2, enabled = hw && usable && !charging) {
                        view.hapticConfirm()
                        vm.startSiliconDna(validSelectedKhz)
                    }
                    if (clockOptions.size >= 2) {
                        PanelButton(stringResource(R.string.effmap_btn_run), pal.accent, enabled = hw && usable && !charging) {
                            view.hapticConfirm()
                            vm.startEfficiencyMap()
                        }
                    }
                }
            }
        }
        if (usable && clockOptions.isNotEmpty()) {
            Spacer(Modifier.height(8.dp))
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    stringResource(R.string.dna_clock_picker_label),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 9.5.sp,
                    letterSpacing = 1.sp,
                    color = pal.inkMuted
                )
                activeOpt?.let { opt ->
                    Text(
                        stringResource(
                            R.string.dna_clock_preview,
                            opt.mhz,
                            opt.origUv / 1000.0,
                            opt.uvUv / 1000.0,
                            opt.dropMv
                        ),
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        color = pal.accent2
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
            val chipsEnabled = !anyRunning
            LazyRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                item(key = "auto") {
                    val autoLabel = recOpt?.let { stringResource(R.string.dna_clock_auto_mhz, it.mhz) }
                        ?: stringResource(R.string.dna_clock_auto)
                    DnaClockChip(
                        label = autoLabel,
                        active = validSelectedKhz == null,
                        enabled = chipsEnabled
                    ) {
                        view.hapticTick()
                        vm.selectDnaClock(null)
                    }
                }
                items(clockOptions, key = { it.khz }) { opt ->
                    DnaClockChip(
                        label = "${opt.mhz} MHz",
                        active = validSelectedKhz == opt.khz,
                        enabled = chipsEnabled
                    ) {
                        view.hapticTick()
                        vm.selectDnaClock(opt.khz)
                    }
                }
            }
            val maxGpuKhz = maxOf(ChipProfiles.current.gpuMaxKhz, clockOptions.maxOf { it.khz })
            if (!anyRunning && siopOn && activeOpt != null && DnaMath.isHighClock(activeOpt.khz, maxGpuKhz)) {
                Spacer(Modifier.height(5.dp))
                Text(
                    stringResource(R.string.dna_high_clock_siop_hint),
                    fontSize = 10.5.sp,
                    color = pal.warn
                )
            }
        }
        when {
            anyRunning -> Unit
            !usable -> {
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.dna_need_sweep), fontSize = 11.sp, color = pal.warn)
            }
            charging -> {
                Spacer(Modifier.height(6.dp))
                Text(stringResource(R.string.dna_unplug), fontSize = 11.sp, color = pal.warn)
            }
        }
        if (dna.running || (dna.progress > 0f && dna.report == null)) {
            Spacer(Modifier.height(8.dp))
            Text(dna.phaseUi.resolve(), fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.accent2)
            Spacer(Modifier.height(4.dp))
            PixelProgressBar(progress = dna.progress, color = pal.accent)
            dna.partialSavingMw?.let { mean ->
                Spacer(Modifier.height(4.dp))
                val ci = dna.partialCiMw?.let { " ± ${"%.0f".format(it)}" }.orEmpty()
                Text(
                    stringResource(
                        if (dna.partialBlocks == 1) R.string.dna_partial_one else R.string.dna_partial_many,
                        dna.partialBlocks,
                        mean,
                        ci
                    ),
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = pal.inkMuted
                )
            }
        }
        if (effMap.running || (effMap.progress > 0f && effMap.report == null)) {
            Spacer(Modifier.height(8.dp))
            Text(
                effMap.phaseUi.resolve().ifBlank { effMap.phase },
                fontFamily = FontFamily.Monospace,
                fontSize = 10.5.sp,
                color = pal.accent2,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.height(4.dp))
            PixelProgressBar(progress = effMap.progress, color = pal.accent2)
        }
        dna.report?.let { rep -> DnaReportBody(rep, railsAvailable, busy, vm) }
        effMap.report?.let { mapRep -> EfficiencyMapBody(mapRep, busy, vm) }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun EfficiencyMapBody(mapRep: EfficiencyMapReport, busy: Boolean, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Spacer(Modifier.height(10.dp))
    Text(
        stringResource(R.string.effmap_section_title, mapRep.points.size),
        fontFamily = FontFamily.Monospace,
        fontSize = 10.sp,
        letterSpacing = 1.2.sp,
        color = pal.accent2
    )
    Spacer(Modifier.height(6.dp))
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        mapRep.points.forEach { pt ->
            val good = pt.verdict == DnaMath.Verdict.SAVES
            val unstable = pt.verdict == DnaMath.Verdict.UNSTABLE
            val bad = unstable || pt.verdict == DnaMath.Verdict.COSTS_MORE
            val hasData = pt.blocksUsed > 0 && pt.savingMw.isFinite() && pt.factoryPowerMw.isFinite() && pt.uvPowerMw.isFinite()
            val savingColor = when {
                good -> pal.accent2
                bad -> pal.danger
                !hasData -> pal.warn
                else -> pal.inkPrimary
            }
            val rightLabel = when {
                unstable -> stringResource(R.string.effmap_point_unstable)
                !hasData -> stringResource(R.string.effmap_point_inconclusive, pt.blocksUsed, pt.blocksTotal)
                else -> {
                    val delta = if (abs(pt.savingMw) < 0.5) 0.0 else -pt.savingMw
                    val ci = if (pt.savingCiMw.isFinite()) pt.savingCiMw else 0.0
                    "${"%+.0f".format(delta)} ± ${"%.0f".format(ci)} mW"
                }
            }
            val stkW = if (pt.factoryPowerMw.isFinite()) "%.2f".format(pt.factoryPowerMw / 1000.0) else "—"
            val uvW = if (pt.uvPowerMw.isFinite()) "%.2f".format(pt.uvPowerMw / 1000.0) else "—"
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(androidx.compose.ui.graphics.RectangleShape)
                    .background(pal.bgMid)
                    .border(1.dp, pal.rimSoft, androidx.compose.ui.graphics.RectangleShape)
                    .padding(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "${pt.lockMhz} MHz",
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        color = pal.inkPrimary
                    )
                    Text(
                        rightLabel,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.5.sp,
                        color = savingColor
                    )
                }
                Text(
                    "${"%.1f".format(pt.factoryMv)}→${"%.1f".format(pt.uvMv)} mV · $stkW→$uvW W · ${SiliconDnaEngine.formatPairedTemp(pt)}",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    color = pal.inkMuted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
    Spacer(Modifier.height(8.dp))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        PanelButton(stringResource(R.string.action_share_png), pal.accent, enabled = !busy) {
            view.hapticConfirm()
            vm.shareEfficiencyMapCard()
        }
        if (mapRep.analysisLog.isNotBlank()) {
            PanelButton(stringResource(R.string.action_share_log), pal.accent2) {
                view.hapticTick()
                vm.shareEfficiencyMapLog()
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun DnaReportBody(rep: SiliconDnaReport, railsAvailable: Boolean, busy: Boolean, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val good = rep.verdict == DnaMath.Verdict.SAVES
    val bad = rep.verdict == DnaMath.Verdict.UNSTABLE || rep.verdict == DnaMath.Verdict.COSTS_MORE
    Spacer(Modifier.height(10.dp))
    Text(
        dnaHeadlineUi(rep),
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        color = when {
            good -> pal.accent2
            bad -> pal.danger
            else -> pal.inkPrimary
        }
    )
    Text(rep.verdict.uiText(), fontSize = 11.sp, color = if (bad) pal.danger else pal.inkMuted)
    Spacer(Modifier.height(6.dp))
    fun fmtOrDash(v: Double, fmt: String): String = if (v.isFinite()) fmt.format(v) else "—"
    if (rep.verdict != DnaMath.Verdict.INCONCLUSIVE && rep.verdict != DnaMath.Verdict.UNSTABLE) {
        val pctLoad = rep.savingPctLoad?.takeIf { it.isFinite() }?.let { stringResource(R.string.dna_savings_load_suffix, it) }.orEmpty()
        SpecRow(stringResource(R.string.dna_spec_savings), stringResource(R.string.dna_savings_val, fmtOrDash(rep.savingPctDevice, "%.1f"), pctLoad))
    }
    SpecRow(stringResource(R.string.dna_spec_device_draw), "${fmtOrDash(rep.factoryPowerMw / 1000, "%.2f")} → ${fmtOrDash(rep.uvPowerMw / 1000, "%.2f")} W")
    SpecRow(
        stringResource(R.string.dna_spec_checked_frames),
        when {
            rep.uvRenderErrors > 0 && rep.uvGuardFaults > 0 ->
                stringResource(R.string.dna_frames_errors_and_guard, rep.uvRenderErrors, rep.uvCheckedFrames, rep.uvGuardFaults)
            rep.uvGuardFaults > 0 ->
                stringResource(R.string.dna_frames_guard_only, rep.uvCheckedFrames, rep.uvGuardFaults)
            rep.uvRenderErrors > 0 ->
                stringResource(R.string.dna_frames_errors, rep.uvRenderErrors, rep.uvCheckedFrames)
            else -> stringResource(R.string.dna_frames_clean, rep.uvCheckedFrames)
        }
    )
    if (rep.railFactoryMv != null && rep.railUvMv != null && rep.railUvMv >= rep.railFactoryMv) {
        Text(stringResource(R.string.dna_pmic_no_drop), fontSize = 11.sp, color = pal.warn)
    }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    ExpandToggleRow(stringResource(R.string.dna_expand_details), showDetails) { showDetails = !showDetails }
    AnimatedVisibility(visible = showDetails) {
        Column {
            SpecRow(stringResource(R.string.dna_spec_test_clock), stringResource(R.string.dna_clock_locked, rep.lockMhz))
            SpecRow(stringResource(R.string.dna_spec_fvmap_v), "${"%.2f".format(rep.factoryMv)} → ${"%.2f".format(rep.uvMv)} mV")
            // Without te_rail in the chip bundle there is no PMIC reading: hide this row.
            if (railsAvailable) {
                val rail = if (rep.railFactoryMv != null && rep.railUvMv != null) {
                    "${"%.2f".format(rep.railFactoryMv)} → ${"%.2f".format(rep.railUvMv)} mV"
                } else stringResource(R.string.dna_not_read)
                SpecRow(stringResource(R.string.dna_spec_pmic_v), rail)
            }
            rep.idlePowerMw?.let { SpecRow(stringResource(R.string.dna_spec_no_3d), "${"%.2f".format(it / 1000)} W") }
            SpecRow(stringResource(R.string.dna_spec_mj_frame), "${fmtOrDash(rep.factoryMjPerFrame, "%.2f")} → ${fmtOrDash(rep.uvMjPerFrame, "%.2f")} mJ")
            SpecRow(stringResource(R.string.dna_spec_fps), "${fmtOrDash(rep.factoryFps, "%.0f")} → ${fmtOrDash(rep.uvFps, "%.0f")}")
            SpecRow(stringResource(R.string.dna_spec_gpu_temp), SiliconDnaEngine.formatPairedTemp(rep))
            val loT = rep.gpuTempMinC ?: rep.gpuTempStartC
            val hiT = rep.gpuTempPeakC ?: rep.gpuTempEndC
            if (loT != null && hiT != null) {
                SpecRow(stringResource(R.string.dna_spec_temp_range), "${"%.1f".format(loT)} – ${"%.1f".format(hiT)} °C")
            }
            SpecRow(stringResource(R.string.dna_spec_blocks), stringResource(R.string.dna_blocks_val, rep.blocksUsed, rep.blocksTotal))
            SpecRow(stringResource(R.string.dna_spec_source), rep.source.uiLabel())
        }
    }
    Spacer(Modifier.height(8.dp))
    val dnaLogSubject = stringResource(R.string.dna_log_share_subject)
    val shareLogChooser = stringResource(R.string.share_log_chooser)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
        PanelButton(stringResource(R.string.action_share_png), pal.accent, enabled = !busy) {
            view.hapticConfirm()
            vm.shareSiliconDnaCard()
        }
        if (rep.analysisLog.isNotBlank()) {
            PanelButton(stringResource(R.string.action_share_log), pal.accent2) {
                view.hapticTick()
                vm.shareTextLog(
                    kind = "silicon-dna",
                    content = rep.analysisLog,
                    subject = dnaLogSubject,
                    chooserTitle = shareLogChooser
                )
            }
        }
    }
    rep.exportedPath?.let { ep ->
        Spacer(Modifier.height(5.dp))
        Text(stringResource(R.string.dna_saved_to, ep), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.accent2)
    }
}
