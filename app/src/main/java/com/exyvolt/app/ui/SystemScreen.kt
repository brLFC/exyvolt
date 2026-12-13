package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.ClockRequests
import com.exyvolt.app.core.GpuGovernorInfo
import com.exyvolt.app.ui.theme.LocalExyPalette

/** Display order for sgpu sub-governors (unknown names sort last). */
internal val SGPU_GOVERNOR_ORDER = listOf("conservative", "interactive", "profiler", "static")

@Composable
internal fun sgpuGovernorDescription(name: String, info: GpuGovernorInfo): String {
    val hs = info.highspeedKhz?.let { khz ->
        stringResource(R.string.sys_gov_hs_suffix, info.highspeedLoad ?: 99, khz / 1000)
    }.orEmpty()
    return when (name) {
        "conservative" -> stringResource(R.string.sys_gov_desc_conservative, hs)
        "interactive" -> stringResource(R.string.sys_gov_desc_interactive, hs)
        "profiler" -> stringResource(R.string.sys_gov_desc_profiler)
        "static" -> stringResource(R.string.sys_gov_desc_static)
        else -> stringResource(R.string.sys_gov_desc_other)
    }
}

@Composable
internal fun GovernorChip(label: String, active: Boolean, enabled: Boolean, warning: Boolean = false, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .alpha(if (enabled || active) 1f else 0.45f)
            .panelKey(pal, active)
            .clickable(enabled = enabled && !active, onClick = onClick)
            .padding(horizontal = 13.dp, vertical = 8.dp)
    ) {
        Text(
            text = label,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
            color = when {
                active -> pal.inkPrimary
                warning -> pal.warn
                else -> pal.inkMuted
            }
        )
    }
}

/** GPU governor card: Samsung sgpu sub-governors hosted inside devfreq `sgpu_governor`. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun GpuGovernorCard(info: GpuGovernorInfo?, hw: Boolean, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    var showInfo by remember { mutableStateOf(false) }
    var showTable by remember { mutableStateOf(false) }
    Panel(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(modifier = Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.sys_gov_sgpu_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.inkMuted)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            info?.subGovernor?.let { Text(it, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.accent2) }
        }
        InfoBubbleSection(
            tag = stringResource(R.string.sys_gov_info_tag),
            explanation = stringResource(R.string.sys_gov_info_body),
            expanded = showInfo,
            onClose = { showInfo = false }
        )
        Spacer(Modifier.height(8.dp))
        when {
            info == null -> Text(stringResource(R.string.sys_gov_reading), fontSize = 11.5.sp, color = pal.inkDim)
            !info.sgpuActive -> {
                Text(
                    stringResource(R.string.sys_gov_not_sgpu, info.devfreqGovernor),
                    fontSize = 11.5.sp,
                    color = pal.warn
                )
                Spacer(Modifier.height(8.dp))
                PanelButton(stringResource(R.string.sys_gov_restore_btn), pal.accent2, enabled = hw) {
                    view.hapticConfirm()
                    vm.restoreSgpuGovernor()
                }
            }
            info.subAvailable.isEmpty() -> Text(stringResource(R.string.sys_gov_none_listed), fontSize = 11.5.sp, color = pal.inkDim)
            else -> {
                val ordered = info.subAvailable.sortedBy { g -> SGPU_GOVERNOR_ORDER.indexOf(g).let { if (it < 0) 99 else it } }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    ordered.forEach { gov ->
                        GovernorChip(
                            label = if (gov == "conservative") stringResource(R.string.sys_gov_default_chip, gov) else gov,
                            active = gov == info.subGovernor,
                            enabled = hw,
                            warning = gov == "static"
                        ) {
                            view.hapticTick()
                            vm.setGpuSubGovernor(gov)
                        }
                    }
                }
                info.subGovernor?.let { cur ->
                    Spacer(Modifier.height(8.dp))
                    Text(sgpuGovernorDescription(cur, info), fontSize = 13.sp, lineHeight = 18.sp, color = pal.inkMuted)
                }
                if (showInfo) {
                    Spacer(Modifier.height(8.dp))
                    SpecRow(stringResource(R.string.sys_spec_polling), info.pollingMs?.let { "$it ms" } ?: "—")
                    // Keep value short so SpecRow doesn't ellipsize; show delay only when non-zero.
                    SpecRow(
                        stringResource(R.string.sys_spec_highspeed),
                        info.highspeedKhz?.let { khz ->
                            val delay = info.highspeedDelayMs?.takeIf { it > 0 }?.let { " · $it ms" }.orEmpty()
                            stringResource(R.string.sys_highspeed_val, khz / 1000, info.highspeedLoad?.toString() ?: "?", delay)
                        } ?: "—"
                    )
                    SpecRow(stringResource(R.string.sys_spec_util_source), info.utilizationSource ?: "—")
                }
                if (info.levels.isNotEmpty()) {
                    ExpandToggleRow(stringResource(R.string.sys_expand_thresholds, info.levels.size), showTable) { showTable = !showTable }
                    AnimatedVisibility(visible = showTable) {
                        Column {
                            Text(stringResource(R.string.sys_thresholds_header), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                            info.levels.forEach { l ->
                                Text(
                                    "%6d %7.1f   >%2d%%   <%2d%%  %3d ms".format(l.khz / 1000, l.uv / 1000.0, l.upPct, l.downPct, l.downstayMs),
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 10.sp,
                                    color = pal.inkPrimary
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                stringResource(R.string.sys_thresholds_note),
                                fontSize = 10.5.sp,
                                color = pal.inkMuted
                            )
                        }
                    }
                }
            }
        }
    }
}

/** Converts "980000" (kHz, optionally followed by other tokens) -> "980"; empty/invalid -> "-". */
internal fun khzToMhzLabel(raw: String?): String =
    raw?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull()?.takeIf { it > 0 }?.let { "${it / 1000}" } ?: "-"

/**
 * System tab: GPU and CPU cluster governor/clock manager (from active chip profile) plus MIF/DSU.
 */
@Composable
internal fun GovernorClockManagerPane(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val hw = state.canMutateHardware
    val domainTabs = remember {
        listOf("G3D" to "GPU") + ChipProfiles.current.clusters.map { it.policy to it.shortLabel }
    }
    val selKey = state.selectedClockDomain
    val selIdx = domainTabs.indexOfFirst { it.first == selKey }.coerceAtLeast(0)
    val dom = state.clockDomains.firstOrNull { it.key == selKey }
    val lists = androidx.compose.runtime.saveable.rememberSaveableStateHolder()

    Column(modifier = Modifier.fillMaxSize()) {
        SegmentSelector(
            items = domainTabs.map { it.second },
            selectedIndex = selIdx,
            onSelect = { vm.selectClockDomain(domainTabs[it].first) }
        )
        Spacer(Modifier.height(8.dp))

        lists.SaveableStateProvider(selKey) {
            LazyColumn(
                modifier = Modifier.weight(1f),
                contentPadding = PaddingValues(top = 4.dp, bottom = 18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (dom == null) {
                    item {
                        Panel(modifier = Modifier.fillMaxWidth()) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    stringResource(if (state.rootGranted) R.string.sys_reading_clocks else R.string.no_root_period),
                                    fontSize = 12.sp,
                                    color = pal.inkMuted
                                )
                                PanelButton(stringResource(R.string.sys_btn_read_now), pal.accent2, onClick = vm::loadClockDomains)
                            }
                        }
                    }
                } else {
                    val freqs = dom.availableFreqsKhz
                    // Unconstrained limit (0) represents the full hardware table.
                    val shownMinK = if (dom.minKhz <= 0) freqs.firstOrNull() ?: dom.hwMinKhz else dom.minKhz
                    val curMaxK = if (dom.maxKhz <= 0) freqs.lastOrNull() ?: dom.hwMaxKhz else dom.maxKhz
                    // Kernel reports effective floor/ceiling (boosted floor, thermally capped ceiling);
                    // keep the slider at the user-requested bounds.
                    val curMinK = dom.requestedMinKhz?.takeIf { it in freqs } ?: shownMinK
                    val reqMaxK = dom.requestedMaxKhz?.takeIf { it in freqs && it >= curMinK }
                    val govLabel = if (dom.key == "G3D") state.gpuGov?.subGovernor?.let { "sgpu · $it" } ?: dom.governor else dom.governor
                    // Slider does not block on busy bar: writes serialize cleanly in the ViewModel queue.
                    val rangeEnabled = state.rootGranted && !state.sweep.running && !state.dna.running &&
                        !state.powerCalState.running && state.pendingConfirm == null

                    // Card 1: live clock and allowed range (applied on slider release).
                    item {
                        Panel(modifier = Modifier.fillMaxWidth(), highlighted = true) {
                            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Top) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(clockDomainLabelUi(dom.label).uppercase(), style = CardTitleStyle, color = pal.accent2, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Spacer(Modifier.height(4.dp))
                                    Row(verticalAlignment = Alignment.Bottom) {
                                        Text(
                                            if (dom.curKhz > 0) "${dom.curKhz / 1000}" else stringResource(R.string.idle_label),
                                            fontFamily = FontFamily.Monospace,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 30.sp,
                                            color = pal.inkPrimary
                                        )
                                        if (dom.curKhz > 0) {
                                            Text(" MHz", fontSize = 13.sp, color = pal.inkMuted, modifier = Modifier.padding(bottom = 5.dp))
                                        }
                                    }
                                    Text(govLabel, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                PanelButton(stringResource(R.string.sys_btn_default), pal.inkMuted, enabled = hw) {
                                    view.hapticTick()
                                    vm.resetDomainClocks(dom.key)
                                }
                            }
                            Spacer(Modifier.height(14.dp))
                            if (freqs.size >= 2) {
                                key(dom.key) {
                                    ClockRangeSlider(
                                        freqsKhz = freqs,
                                        minKhz = curMinK,
                                        maxKhz = reqMaxK ?: curMaxK,
                                        curKhz = dom.curKhz,
                                        enabled = rangeEnabled,
                                        onCommit = { lo, hi -> vm.setDomainFreqRange(dom.key, lo, hi) }
                                    )
                                }
                                Text(stringResource(R.string.sys_range_hint), fontSize = 13.sp,
                                    lineHeight = 18.sp, color = pal.inkMuted)
                                if (reqMaxK != null) {
                                    Spacer(Modifier.height(8.dp))
                                    Text(
                                        stringResource(
                                            R.string.sys_cap_notice,
                                            reqMaxK / 1000,
                                            curMaxK / 1000,
                                            (dom.capSource ?: ClockRequests.CapSource.SYSTEM).uiLabel()
                                        ),
                                        fontSize = 11.5.sp,
                                        color = pal.warn
                                    )
                                }
                            } else {
                                Text(stringResource(R.string.sys_no_clocks), fontSize = 11.5.sp, color = pal.inkDim)
                            }
                        }
                    }

                    // Card 2: governor. GPU uses sgpu sub-governors; CPU clusters use cpufreq governors.
                    if (dom.key == "G3D") {
                        item { GpuGovernorCard(state.gpuGov, hw, vm) }
                    } else {
                        item {
                            Panel(modifier = Modifier.fillMaxWidth()) {
                                Text(stringResource(R.string.sys_gov_title), style = CardTitleStyle, color = pal.inkMuted)
                                Spacer(Modifier.height(8.dp))
                                if (dom.availableGovernors.isEmpty()) {
                                    Text(stringResource(R.string.sys_no_govs), fontSize = 11.5.sp, color = pal.inkDim)
                                } else {
                                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        items(dom.availableGovernors) { gov ->
                                            GovernorChip(gov, active = gov == dom.governor, enabled = hw) {
                                                view.hapticTick()
                                                vm.setDomainGovernor(dom.key, gov)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                // Overview card: all clock domains plus memory (MIF) and shared L3 cache (DSU).
                item {
                    val tel = state.telemetry
                    val idleStr = stringResource(R.string.idle_label)
                    Panel(modifier = Modifier.fillMaxWidth()) {
                        Text(stringResource(R.string.sys_overview_title), style = CardTitleStyle, color = pal.inkMuted)
                        Spacer(Modifier.height(4.dp))
                        state.clockDomains.forEach { d ->
                            val cStr = if (d.curKhz > 0) "${d.curKhz / 1000} MHz" else idleStr
                            val govLabel = if (d.key == "G3D") state.gpuGov?.subGovernor ?: d.governor else d.governor
                            SpecRow(d.label.substringBefore(" ·").substringBefore(" ("), "$cStr · $govLabel")
                        }
                        if (tel != null && tel.rootAvailable) {
                            SpecRow("MIF · DSU", "${khzToMhzLabel(tel.mifCur)} · ${khzToMhzLabel(tel.dsuCur)} MHz")
                        }
                    }
                }
            }
        }
    }
}
