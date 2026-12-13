package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.R
import com.exyvolt.app.core.BatteryDetails
import com.exyvolt.app.core.RailReading
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlin.math.abs

/**
 * Diagnostics tab:
 * 1) Energy: detailed battery (including CISD history), per-block power, SIOP & charge pause,
 *    expandable PMIC rails (loaded via te_rail on expand), and thermal sensors.
 * 2) Silicon: ASV-G3 chip quality report.
 */
@Composable
internal fun InstrumentDiagnostics(state: KernelUiState, vm: KernelViewModel) {
    Column(modifier = Modifier.fillMaxSize()) {
        SegmentSelector(
            items = DiagSubTab.entries.map { stringResource(it.labelRes) },
            selectedIndex = state.diagSubTab.ordinal,
            onSelect = { vm.selectDiagSubTab(DiagSubTab.entries[it]) }
        )
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.weight(1f)) {
            val panes = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
            panes.SaveableStateProvider(state.diagSubTab.name) {
                when (state.diagSubTab) {
                    DiagSubTab.POWER -> PowerDiagPane(state, vm)
                    DiagSubTab.SILICON -> LazyColumn(
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 6.dp, bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        item { SiliconQualityCard(state.silicon, state.siliconError, state.busy, state.canMutateHardware, vm) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun PowerDiagPane(state: KernelUiState, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val t = state.telemetry
    val hw = state.canMutateHardware
    var showSwitchInfo by remember { mutableStateOf(false) }
    var railsOpen by rememberSaveable { mutableStateOf(false) }
    var showAllRails by rememberSaveable { mutableStateOf(false) }
    val keyNames = setOf("G3D", "CPUCL0", "CPUCL1", "CPUCL2", "CPUCL3", "MIF", "INT")
    val primaryRails = state.rails.filter { r -> keyNames.any { r.name.uppercase().contains(it) } }
    val railList = if (showAllRails || primaryRails.isEmpty()) state.rails else primaryRails

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(top = 6.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Dashboard's Energy card opens this tab, so Battery goes first.
        item { BatteryDetailCard(state) }
        item { PowerBlocksCard(state, vm) }
        item { PowerSparklineCard(vm) }

        // SIOP and charge pause grouped in a single card.
        item {
            Panel(modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.diag_thermal_charge_title), modifier = Modifier.weight(1f), style = CardTitleStyle, color = pal.accent2)
                    InfoChip(expanded = showSwitchInfo) { showSwitchInfo = !showSwitchInfo }
                }
                InfoBubbleSection(
                    tag = stringResource(R.string.diag_siop_tag),
                    explanation = stringResource(R.string.diag_siop_info),
                    expanded = showSwitchInfo,
                    onClose = { showSwitchInfo = false }
                )
                val disabled = t?.siopDisabled
                if (disabled == null) {
                    Text(stringResource(if (t == null) R.string.siop_reading else R.string.siop_unavailable),
                        fontSize = 13.sp, color = pal.inkMuted, modifier = Modifier.padding(vertical = 12.dp))
                } else {
                    val siopSub = stringResource(when {
                        disabled && state.siopPending -> R.string.diag_siop_sub_pending
                        disabled -> R.string.diag_siop_sub_off
                        else -> R.string.diag_siop_sub_on
                    })
                    LabeledSwitchRow("SIOP", siopSub, !disabled, hw, vm::setSiopEnabled)
                }
                if (disabled == true && state.siopPending) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            stringResource(R.string.diag_siop_pending_hint),
                            modifier = Modifier.weight(1f),
                            fontSize = 10.5.sp,
                            color = pal.warn
                        )
                        PanelButton(stringResource(R.string.diag_siop_apply_now), pal.accent2, enabled = hw, onClick = vm::restartSdhms)
                    }
                }
                LabeledSwitchRow(
                    stringResource(R.string.diag_charge_pause_label),
                    stringResource(R.string.diag_charge_pause_sub),
                    t?.batterySlateMode == true,
                    hw
                ) { vm.setBatterySlateMode(it) }
            }
        }

        // PMIC rails: tapping the header expands the list and triggers the first te_rail read.
        if (state.railsAvailable) item {
            Panel(
                modifier = Modifier.fillMaxWidth(),
                highlighted = railsOpen,
                onClick = {
                    railsOpen = !railsOpen
                    if (railsOpen && state.rails.isEmpty() && hw) vm.loadRails()
                }
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(stringResource(R.string.diag_rails_title), style = CardTitleStyle, color = pal.accent2)
                        Text(
                            when {
                                state.rails.isNotEmpty() -> stringResource(R.string.diag_rails_count, state.rails.size)
                                railsOpen && state.busy -> stringResource(R.string.diag_rails_reading)
                                else -> stringResource(R.string.diag_rails_tap)
                            },
                            fontSize = 11.sp,
                            color = pal.inkMuted
                        )
                    }
                    Text(if (railsOpen) "▲" else "▼", fontSize = 11.sp, color = pal.inkMuted)
                }
                if (railsOpen && state.rails.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        PanelButton(stringResource(R.string.diag_rails_reread), pal.accent2, enabled = hw, onClick = vm::loadRails)
                        if (state.rails.size > primaryRails.size && primaryRails.isNotEmpty()) {
                            PanelButton(
                                if (showAllRails) stringResource(R.string.diag_rails_primary) else stringResource(R.string.diag_rails_all, state.rails.size),
                                pal.inkMuted
                            ) { showAllRails = !showAllRails }
                        }
                    }
                }
            }
        }
        if (railsOpen) {
            items(railList, key = { it.name }) { rail -> RailRow(rail) }
        }

        // Thermal sensors grid: three per row, colored by temperature.
        item {
            Panel(modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.diag_thermals_title), style = CardTitleStyle, color = pal.inkMuted)
                Spacer(Modifier.height(6.dp))
                val thermals = t?.thermalsC.orEmpty()
                if (thermals.isEmpty()) {
                    Text(stringResource(if (state.rootGranted) R.string.diag_thermals_reading else R.string.no_root_period), fontSize = 12.sp, color = pal.inkDim)
                }
                thermals.entries.chunked(3).forEach { row ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        row.forEach { (zone, temp) ->
                            val col = when {
                                temp >= 85.0 -> pal.danger
                                temp >= 60.0 -> pal.warn
                                else -> pal.accent2
                            }
                            Row(
                                modifier = Modifier.weight(1f).clip(androidx.compose.ui.graphics.RectangleShape).background(pal.track).padding(horizontal = 8.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(thermalZoneUi(zone), fontSize = 10.5.sp, color = pal.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                                Text("%.0f°".format(temp), fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, fontSize = 11.sp, color = col)
                            }
                        }
                        repeat(3 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun RailRow(rail: RailReading) {
    val pal = LocalExyPalette.current
    val frac = ((rail.curMv - 400.0) / 800.0).toFloat().coerceIn(0.06f, 1f)
    Panel(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(rail.name, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = pal.inkPrimary)
            Text(
                if (rail.curMv > 0.0) "${"%.2f".format(rail.curMv)} mV" else "—",
                fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 12.sp, color = pal.accent2
            )
        }
        Spacer(Modifier.height(4.dp))
        PixelProgressBar(progress = frac, color = pal.accent)
        Spacer(Modifier.height(4.dp))
        // ESCA (2600, 1580): full regulator table. ACPM (2400): requesting domain only.
        val minMv = rail.minMv
        val maxMv = rail.maxMv
        when {
            minMv != null && maxMv != null ->
                Text(stringResource(R.string.rail_esca_meta, minMv, maxMv, rail.coldInfo ?: "?"), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
            rail.curMv <= 0.0 ->
                Text(stringResource(R.string.rail_no_requester), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
            rail.holder != null && rail.holderOwn ->
                Text(stringResource(R.string.rail_requested_by, rail.holder), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
            rail.holder != null ->
                Text(stringResource(R.string.rail_held_by, rail.holder), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.warn)
        }
        if (rail.crossLocks.isNotEmpty()) {
            Text(stringResource(R.string.rail_cross_lock, rail.crossLocks.joinToString(", ")), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.warn)
        }
    }
}

/** Battery card: live stats, health, and lifetime CISD history maintained by the driver. */
@Composable
internal fun BatteryDetailCard(state: KernelUiState) {
    val pal = LocalExyPalette.current
    val t = state.telemetry
    val b: BatteryDetails? = state.battery
    var showDetails by rememberSaveable { mutableStateOf(false) }
    var showHistory by rememberSaveable { mutableStateOf(false) }
    fun mah(v: Int?) = v?.let { "%,d mAh".format(it) } ?: "-"
    fun volts(mv: Int?) = mv?.let { "%.3f V".format(it / 1000.0) } ?: "-"
    fun deg(c: Double?) = c?.let { "%.1f °C".format(it) } ?: "-"

    Panel(modifier = Modifier.fillMaxWidth(), highlighted = true) {
        val level = b?.levelPct ?: t?.batteryPct?.toIntOrNull()
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Column(modifier = Modifier.weight(1f)) {
                Text(stringResource(R.string.bat_card_title), style = CardTitleStyle, color = pal.accent2)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(level?.let { "$it%" } ?: "-", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 24.sp, color = pal.inkPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text(batteryStatusUi(b?.status ?: t?.batteryStatus), fontSize = 12.sp, color = pal.inkMuted, modifier = Modifier.padding(bottom = 4.dp))
                }
            }
            val watts = b?.powerNowW?.let { abs(it) } ?: t?.batteryPowerW
            Text(watts?.let { "%.2f W".format(it) } ?: "-", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = pal.accent, modifier = Modifier.padding(bottom = 4.dp))
        }
        Spacer(Modifier.height(4.dp))
        PixelProgressBar(progress = ((level ?: 0) / 100f).coerceIn(0.03f, 1f), color = pal.accent)
        Spacer(Modifier.height(6.dp))
        if (b == null) {
            Text(stringResource(R.string.bat_reading), fontSize = 11.sp, color = pal.inkDim)
            return@Panel
        }
        SpecRow(stringResource(R.string.bat_spec_temp_current), "${deg(b.tempC)} · ${b.currentNowMa?.let { "${abs(it)} mA" } ?: "-"}")
        SpecRow(
            stringResource(R.string.bat_spec_health),
            listOfNotNull(
                batteryHealthUi(b.health),
                b.capacityPct?.let { stringResource(R.string.bat_pct_of_design, it) },
                b.cycles?.let { stringResource(R.string.bat_cycles, it) }
            ).joinToString(" · ")
        )
        ExpandToggleRow(stringResource(R.string.bat_expand_details), showDetails) { showDetails = !showDetails }
        AnimatedVisibility(visible = showDetails) {
            Column {
                SpecRow(stringResource(R.string.bat_spec_remaining), mah(b.remainingMah))
                SpecRow(stringResource(R.string.bat_spec_avg_power), b.powerAvgW?.let { "%.2f W".format(abs(it)) } ?: "-")
                SpecRow(stringResource(R.string.bat_spec_avg_current), b.currentAvgMa?.let { "${abs(it)} mA" } ?: "-")
                SpecRow(stringResource(R.string.bat_spec_voltage), stringResource(R.string.bat_voltage_with_avg, volts(b.voltageNowMv), volts(b.voltageAvgMv)))
                SpecRow(stringResource(R.string.bat_spec_ocv), volts(b.ocvMv))
                SpecRow(stringResource(R.string.bat_spec_charger_usb), "${b.chargerTempC?.let { "%.1f".format(it) } ?: "-"} · ${deg(b.usbTempC)}")
                SpecRow(
                    stringResource(R.string.bat_spec_charging),
                    if (b.chargingType.isNullOrBlank() || b.chargingType == "NONE") stringResource(R.string.bat_no_charger) else b.chargingType
                )
                SpecRow(stringResource(R.string.bat_spec_learned_cap), b.learnedFullMah?.let { "%,d mAh".format(it) } ?: "-")
                SpecRow(stringResource(R.string.bat_spec_design_cap), mah(b.designMah))
                SpecRow(stringResource(R.string.bat_spec_asoc), b.asocPct?.let { "$it%" } ?: "-")
                SpecRow(
                    stringResource(R.string.bat_spec_tech),
                    listOfNotNull(b.technology, b.fullVoltageMv?.let { stringResource(R.string.bat_up_to_v, it / 1000.0) }).joinToString(" · ").ifEmpty { "-" }
                )
                val h = b.history
                if (h != null) {
                    ExpandToggleRow(stringResource(R.string.bat_expand_history), showHistory) { showHistory = !showHistory }
                    if (showHistory) {
                        val oneTime = stringResource(R.string.bat_times_one)
                        val manyTimesFmt = stringResource(R.string.bat_times_many)
                        fun times(v: Int?) = v?.let { if (it == 1) oneTime else manyTimesFmt.format(it) } ?: "-"
                        SpecRow(
                            stringResource(R.string.bat_hist_full_charges),
                            "${h.fullCharges ?: "-"}${h.todayFullCharges?.let { stringResource(R.string.bat_hist_today, it) }.orEmpty()}"
                        )
                        SpecRow(
                            stringResource(R.string.bat_hist_connections),
                            stringResource(
                                R.string.bat_hist_connections_val,
                                h.wiredConnections?.let { "%,d".format(it) } ?: "-",
                                h.wirelessConnections?.toString() ?: "-"
                            )
                        )
                        SpecRow(stringResource(R.string.bat_hist_temp_minmax), "${h.tempMinC?.let { "%.1f".format(it) } ?: "-"} · ${deg(h.tempMaxC)}")
                        SpecRow(stringResource(R.string.bat_hist_max_charging), deg(h.chargingTempMaxC))
                        h.todayTempMaxC?.let { SpecRow(stringResource(R.string.bat_hist_max_today), deg(it)) }
                        SpecRow(stringResource(R.string.bat_hist_heat_limited), times(h.heatLimited))
                        SpecRow(stringResource(R.string.bat_hist_overheat_stops), times(h.overheatStops))
                        SpecRow(stringResource(R.string.bat_hist_input_faults), times(h.inputVoltageFaults))
                        SpecRow(stringResource(R.string.bat_hist_low_volt), times(h.lowVoltageAlerts))
                    }
                }
            }
        }
    }
}
