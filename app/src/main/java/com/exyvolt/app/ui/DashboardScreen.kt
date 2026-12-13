package com.exyvolt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.PowerMath
import com.exyvolt.app.ui.theme.LocalExyPalette

private fun degText(c: Double?): String = c?.let { "%.0f °C".format(it) } ?: "—"

/** Dashboard: user-chosen cards in custom order; Edit in the header toggles edit mode. */
@Composable
internal fun InstrumentDashboard(state: KernelUiState, vm: KernelViewModel) {
    if (state.dashEditing) {
        DashEditor(state, vm)
        return
    }
    val pal = LocalExyPalette.current
    val config = androidx.compose.ui.platform.LocalConfiguration.current
    val singleColumn = config.screenWidthDp / config.fontScale < 350
    val rows = remember(state.dashCards, singleColumn) {
        if (singleColumn) state.dashCards.map { listOf(it) } else DashLayout.rows(state.dashCards)
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        if (rows.isEmpty()) {
            item {
                Panel(modifier = Modifier.fillMaxWidth(), onClick = vm::toggleDashEdit) {
                    Text(stringResource(R.string.dash_empty_title), style = CardTitleStyle, color = pal.accent2)
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.dash_empty_body), fontSize = 12.sp, color = pal.inkMuted)
                }
            }
        }
        items(rows, key = { r -> r.joinToString("+") { it.id } }) { row ->
            if (row.size == 1) {
                DashCardView(row[0], state, vm, Modifier.fillMaxWidth())
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)
                ) {
                    row.forEach { c -> DashCardView(c, state, vm, Modifier.weight(1f).fillMaxHeight()) }
                }
            }
        }
    }
}

@Composable
private fun DashCardView(card: DashCard, state: KernelUiState, vm: KernelViewModel, modifier: Modifier) {
    val pal = LocalExyPalette.current
    val t = state.telemetry
    val hw = state.canMutateHardware
    when (card) {
        DashCard.GPU_CURVE -> GpuCurveCard(state, vm, modifier)

        DashCard.CPU_PRIME -> {
            val prime = t?.clusters?.lastOrNull()
            Readout(
                stringResource(R.string.dash_header_prime),
                prime?.curKhz?.toIntOrNull()?.let { "${it / 1000} MHz" } ?: "—",
                t?.thermalsC?.get(ChipProfiles.current.prime.thermalZone)?.let { "%.1f °C".format(it) } ?: "—",
                pal.accent2,
                modifier
            ) { vm.openClockDomain(ChipProfiles.current.prime.policy) }
        }

        DashCard.POWER -> Readout(
            stringResource(R.string.dash_header_power),
            t?.batteryPowerW?.let { "%.2f W".format(it) } ?: "—",
            "${t?.batteryPct ?: "-"}% · ${batteryStatusUi(t?.batteryStatus)}",
            pal.accent,
            modifier
        ) { vm.openDiag(DiagSubTab.POWER) }

        DashCard.SIOP -> Panel(modifier = modifier) {
            Text(stringResource(R.string.dash_header_thermal_charge), style = CardTitleStyle, color = pal.accent2)
            val disabled = t?.siopDisabled
            if (disabled == null) {
                Text(stringResource(if (t == null) R.string.siop_reading else R.string.siop_unavailable),
                    fontSize = 12.sp, color = pal.inkMuted, modifier = Modifier.padding(vertical = 12.dp))
            } else {
                val label = if (disabled && state.siopPending) stringResource(R.string.dash_siop_pending) else "SIOP"
                SwitchLine(label, !disabled, hw, vm::setSiopEnabled)
            }
            SwitchLine(stringResource(R.string.dash_pause_charge), t?.batterySlateMode == true, hw) { vm.setBatterySlateMode(it) }
        }

        DashCard.CURVE_STATUS -> {
            // Capture only the boolean so clicking doesn't capture full UI state and force recomposition every tick.
            val usable = curveUsable(state)
            CurvaStatusCard(
                src = state.curvaSource,
                ksu = state.ksuStatus,
                rootGranted = state.rootGranted,
                guardOn = t?.activeModules?.contains("te_gguard") == true,
                usable = usable,
                modifier = modifier
            ) { vm.openSweep(if (usable) SweepSubTab.ADVANCED else SweepSubTab.AUTO) }
        }

        DashCard.POWER_BLOCKS -> PowerBlocksMiniCard(state, vm, modifier) { vm.openDiag(DiagSubTab.POWER) }

        DashCard.TEMPS -> {
            val th = t?.thermalsC.orEmpty()
            MiniStatCard(
                stringResource(R.string.dash_header_temps),
                pal.warn,
                listOf("Prime" to degText(th[ChipProfiles.current.prime.thermalZone]), "GPU" to degText(th["G3D"]), stringResource(R.string.dash_label_battery) to degText(th["battery"])),
                modifier
            ) { vm.openDiag(DiagSubTab.POWER) }
        }

        DashCard.BATTERY -> {
            val b = state.battery
            MiniStatCard(
                stringResource(R.string.dash_header_battery),
                pal.accent,
                listOf(
                    stringResource(R.string.dash_label_charge) to ((b?.levelPct ?: t?.batteryPct?.toIntOrNull())?.let { "$it%" } ?: "—"),
                    stringResource(R.string.dash_label_temp_short) to degText(b?.tempC ?: t?.thermalsC?.get("battery")),
                    stringResource(R.string.dash_label_current) to (b?.currentNowMa?.let { "${kotlin.math.abs(it)} mA" } ?: batteryStatusUi(t?.batteryStatus))
                ),
                modifier
            ) { vm.openDiag(DiagSubTab.POWER) }
        }

        DashCard.GPU -> MiniStatCard(
            stringResource(R.string.dash_header_gpu),
            pal.accent2,
            listOf(
                stringResource(R.string.dash_label_clock) to (t?.gpuEffectiveMhz ?: "—"),
                stringResource(R.string.dash_label_range) to "${khzToMhzLabel(t?.gpuMinKhz)}..${khzToMhzLabel(t?.gpuMaxKhz)}",
                stringResource(R.string.dash_label_gov_short) to (state.gpuGov?.subGovernor ?: "sgpu")
            ),
            modifier
        ) { vm.openClockDomain("G3D") }

        DashCard.MEMORY -> MiniStatCard(
            stringResource(R.string.dash_header_memory),
            pal.accent,
            listOf(
                "MIF" to "${khzToMhzLabel(t?.mifCur)} MHz",
                "DSU" to "${khzToMhzLabel(t?.dsuCur)} MHz",
                stringResource(R.string.dash_label_mif_temp) to degText(t?.thermalsC?.get("MIF"))
            ),
            modifier
        ) { vm.selectTab(MainTab.SYSTEM) }

        DashCard.CPU_CLUSTERS -> Panel(modifier = modifier) {
            Text(stringResource(R.string.dash_header_clusters), style = CardTitleStyle, color = pal.accent2)
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val clusters = t?.clusters.orEmpty()
                if (clusters.isEmpty()) Text("—", fontSize = 12.sp, color = pal.inkDim)
                clusters.forEach { c ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .clip(androidx.compose.ui.graphics.RectangleShape)
                            .background(pal.track)
                            .clickable { vm.openClockDomain(c.spec.policy) }
                            .padding(vertical = 6.dp)
                    ) {
                        Text(PowerMath.SHORT_LABELS[c.spec.domainName] ?: c.spec.key, fontSize = 10.sp, color = pal.inkMuted, maxLines = 1)
                        Text(c.curKhz.toIntOrNull()?.let { "${it / 1000}" } ?: "—", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = pal.inkPrimary)
                        Text(degText(t?.thermalsC?.get(c.spec.thermalZone)), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
                    }
                }
            }
        }

        DashCard.SILICON -> {
            val rep = state.silicon
            Readout(
                stringResource(R.string.dash_header_silicon),
                rep?.overallMarginMv?.let { marginMvText(it) } ?: "—",
                rep?.let { r -> stringResource(R.string.dash_silicon_domains, r.measuredDomains.size) + (r.asvTableVersion?.let { " · ASV v$it" } ?: "") }
                    ?: stringResource(R.string.dash_silicon_tap_read),
                pal.accent2,
                modifier
            ) { vm.openDiag(DiagSubTab.SILICON) }
        }

        DashCard.DNA -> {
            val rep = state.dna.report
            Readout(
                stringResource(R.string.dash_header_dna),
                rep?.let { dnaHeadlineUi(it) } ?: "—",
                rep?.let { stringResource(R.string.dash_dna_blocks, it.lockMhz, it.blocksUsed, it.blocksTotal) }
                    ?: stringResource(R.string.dash_dna_measure_hint),
                pal.accent,
                modifier
            ) { vm.openSweep(SweepSubTab.AUTO) }
        }

        DashCard.SHORTCUTS -> ShortcutsCard(state, vm, modifier)
    }
}

/** G3D silicon oscilloscope and stock/undervolt toggle (primary Dashboard card). */
@Composable
private fun GpuCurveCard(state: KernelUiState, vm: KernelViewModel, modifier: Modifier) {
    val t = state.telemetry
    val hasCurve = t?.gpuCurveActive == true
    Panel(modifier = modifier, highlighted = hasCurve) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            val usable = curveUsable(state)
            SiliconOscilloscope(
                clockLabel = t?.gpuEffectiveMhz ?: "-",
                liveKhz = t?.gpuCurKhz?.toIntOrNull() ?: 0,
                modeLabel = stringResource(if (hasCurve) R.string.mode_undervolt else R.string.mode_stock),
                isUvActive = hasCurve,
                tempC = t?.thermalsC?.get("G3D"),
                liveG3d = state.fvmapPoints.filter { it.domain == "G3D" },
                factoryG3d = state.factoryG3d,
                curva = if (usable) state.curvaPoints else emptyList()
            )
            SlidingModeToggle(
                isUv = hasCurve,
                enabled = state.canMutateHardware,
                uvReady = usable,
                uvSubtitle = uvToggleSubtitle(state),
                onSelectStk = { vm.setUvMode(false) },
                onSelectUv = { vm.setUvMode(true) }
            )
        }
    }
}

@Composable
private fun SwitchLine(label: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val pal = LocalExyPalette.current
    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, fontSize = 12.sp, color = pal.inkPrimary, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
        InstrumentSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

/** Half-width card with up to three label/value rows. */
@Composable
private fun MiniStatCard(title: String, accent: Color, lines: List<Pair<String, String>>, modifier: Modifier, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    Panel(modifier = modifier, onClick = onClick) {
        Text(title, style = CardTitleStyle, color = accent, maxLines = 1)
        Spacer(Modifier.height(4.dp))
        lines.forEach { (k, v) ->
            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 1.5.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(k, fontSize = 11.sp, color = pal.inkMuted, maxLines = 1)
                Text(v, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 11.5.sp, color = pal.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ShortcutsCard(state: KernelUiState, vm: KernelViewModel, modifier: Modifier) {
    val pal = LocalExyPalette.current
    Panel(modifier = modifier) {
        Text(stringResource(R.string.dash_header_shortcuts), style = CardTitleStyle, color = pal.accent2)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            PanelButton(stringResource(R.string.subtab_auto_sweep), pal.accent2) { vm.openSweep(SweepSubTab.AUTO) }
            PanelButton(stringResource(R.string.subtab_profiles), pal.accent) { vm.selectTab(MainTab.PROFILES) }
            PanelButton(stringResource(R.string.subtab_advanced), pal.accent) { vm.openSweep(SweepSubTab.ADVANCED) }
            PanelButton(stringResource(R.string.subtab_silicon), pal.accent) { vm.openDiag(DiagSubTab.SILICON) }
            PanelButton(stringResource(R.string.dash_shortcut_clocks), pal.inkPrimary) { vm.selectTab(MainTab.SYSTEM) }
            PanelButton(stringResource(R.string.dash_shortcut_support_log), pal.inkMuted, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
        }
    }
}

// --- Dashboard layout editor ---

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DashEditor(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val cards = state.dashCards
    val available = DashLayout.available(cards)
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                stringResource(R.string.dash_editor_hint),
                fontSize = 11.5.sp,
                color = pal.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        itemsIndexed(cards, key = { _, c -> c.id }) { i, c ->
            Panel(modifier = Modifier.fillMaxWidth()) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(c.titleRes), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = pal.inkPrimary)
                        Text(
                            stringResource(c.hintRes) + if (c.half) stringResource(R.string.dash_editor_half_suffix) else "",
                            fontSize = 10.5.sp,
                            color = pal.inkMuted,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    EditIcon(Icons.Outlined.KeyboardArrowUp, stringResource(R.string.dash_editor_move_up), enabled = i > 0) { vm.moveDashCard(c, -1) }
                    EditIcon(Icons.Outlined.KeyboardArrowDown, stringResource(R.string.dash_editor_move_down), enabled = i < cards.lastIndex) { vm.moveDashCard(c, +1) }
                    EditIcon(Icons.Outlined.Close, stringResource(R.string.dash_editor_remove), tint = pal.danger) { vm.removeDashCard(c) }
                }
            }
        }
        item {
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.dash_editor_add_title), style = CardTitleStyle, color = pal.accent2, modifier = Modifier.padding(horizontal = 4.dp))
            Spacer(Modifier.height(6.dp))
            if (available.isEmpty()) {
                Text(stringResource(R.string.dash_editor_all_added), fontSize = 11.5.sp, color = pal.inkDim, modifier = Modifier.padding(horizontal = 4.dp))
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    available.forEach { c -> PanelButton("+ ${stringResource(c.titleRes)}", pal.accent) { vm.addDashCard(c) } }
                }
            }
        }
        item {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PanelButton(stringResource(R.string.dash_editor_reset), pal.inkMuted, onClick = vm::resetDash)
                PanelButton(stringResource(R.string.action_done), pal.accent2, onClick = vm::toggleDashEdit)
            }
        }
    }
}

@Composable
private fun EditIcon(icon: ImageVector, label: String, enabled: Boolean = true, tint: Color? = null, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .padding(start = 6.dp)
            .size(36.dp)
            .alpha(if (enabled) 1f else 0.3f)
            .panelKey(pal)
            .clickable(enabled = enabled) { view.hapticTick(); onClick() }
    ) {
        Icon(icon, contentDescription = label, tint = tint ?: pal.inkPrimary, modifier = Modifier.size(18.dp))
    }
}
