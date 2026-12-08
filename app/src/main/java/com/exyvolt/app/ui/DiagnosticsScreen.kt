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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.core.BatteryDetails
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.RailReading
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlin.math.abs

internal fun batteryStatusPt(raw: String?): String = when (raw?.trim()) {
    null, "", "-" -> "-"
    "Charging" -> "carregando"
    "Discharging" -> "descarregando"
    "Full" -> "cheia"
    "Not charging" -> "sem carga"
    "Unknown" -> "desconhecido"
    else -> raw.trim()
}

internal fun batteryHealthPt(raw: String?): String = when (raw?.trim()) {
    null, "" -> "-"
    "Good" -> "boa"
    "Overheat" -> "superaquecida"
    "Cold" -> "fria"
    "Over voltage" -> "sobretensão"
    "Dead" -> "defeituosa"
    "Unspecified failure" -> "falha"
    else -> raw.trim().lowercase()
}

/**
 * Diagnostics tab:
 * 1) Energy: detailed battery (including CISD history), per-block power, SIOP & charge pause,
 *    expandable PMIC rails (loaded via te_rail on expand), and thermal sensors.
 * 2) Silicon: ASV-G3 chip quality report.
 */
@Composable
internal fun InstrumentDiagnostics(state: KernelUiState, vm: KernelViewModel) {
    Column(modifier = Modifier.fillMaxSize()) {
        FrostedSegmentedRow(
            items = DiagSubTab.entries.map { it.label },
            selectedIndex = state.diagSubTab.ordinal,
            onSelect = { vm.selectDiagSubTab(DiagSubTab.entries[it]) }
        )
        Spacer(Modifier.height(6.dp))
        Box(modifier = Modifier.weight(1f)) {
            when (state.diagSubTab) {
                DiagSubTab.POWER -> PowerDiagPane(state, vm)
                DiagSubTab.SILICON -> LazyColumn(
                    modifier = Modifier.fillMaxSize().dryIceFadeEdges(),
                    contentPadding = PaddingValues(top = 6.dp, bottom = 18.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    item { SiliconQualityCard(state.silicon, state.siliconError, state.busy, state.canMutateHardware, vm) }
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
        modifier = Modifier.fillMaxSize().dryIceFadeEdges(),
        contentPadding = PaddingValues(top = 6.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Dashboard's Energy card opens this tab, so Battery goes first.
        item { BatteryDetailCard(state) }
        item { PowerBlocksCard(state, vm) }

        // SIOP and charge pause grouped in a single card.
        item {
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("TÉRMICO E CARGA", style = CardTitleStyle, color = pal.accent2)
                    InfoChip(expanded = showSwitchInfo) { showSwitchInfo = !showSwitchInfo }
                }
                InfoBubbleSection(
                    tag = "SIOP · PAUSA DE CARGA",
                    explanation = "SIOP é o térmico da Samsung, no app SDHMS (ssrm.disable). Desligado, saem os limites que ele põe na CPU, " +
                        "GPU e NPU, o limite térmico do modem e o do brilho; o térmico do kernel (~90 °C na GPU) e o AFM continuam ativos. " +
                        "O SDHMS só lê a escolha ao abrir, então o switch o reinicia e vale na hora. A pausa de carga (batt_slate_mode) " +
                        "deixa o aparelho no cabo sem carregar a bateria e não persiste no boot.",
                    expanded = showSwitchInfo,
                    onClose = { showSwitchInfo = false }
                )
                val siopOn = t?.siopDisabled != true
                val siopSub = when {
                    state.siopPending -> "pendente: o SDHMS ainda usa o SIOP"
                    siopOn -> "limites do SDHMS ativos"
                    else -> "só o térmico do kernel"
                }
                LabeledSwitchRow("SIOP", siopSub, siopOn, hw) { vm.setSiopEnabled(it) }
                if (state.siopPending) {
                    Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Desligado depois que o SDHMS abriu: reiniciá-lo aplica agora.",
                            modifier = Modifier.weight(1f),
                            fontSize = 10.5.sp,
                            color = pal.warn
                        )
                        GlassMiniButton("Aplicar agora", pal.accent2, enabled = hw, onClick = vm::restartSdhms)
                    }
                }
                LabeledSwitchRow("Pausa de carga", "bateria em espera no cabo", t?.batterySlateMode == true, hw) { vm.setBatterySlateMode(it) }
            }
        }

        // PMIC rails: tapping the header expands the list and triggers the first te_rail read.
        if (state.railsAvailable) item {
            FrostedSurface(
                modifier = Modifier.fillMaxWidth(),
                highlighted = railsOpen,
                onClick = {
                    railsOpen = !railsOpen
                    if (railsOpen && state.rails.isEmpty() && hw) vm.loadRails()
                }
            ) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("TRILHOS PMIC", style = CardTitleStyle, color = pal.accent2)
                        Text(
                            when {
                                state.rails.isNotEmpty() -> "${state.rails.size} trilhos"
                                railsOpen && state.busy -> "Lendo…"
                                else -> "Toque para ler (te_rail)"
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
                        GlassMiniButton("Ler de novo", pal.accent2, enabled = hw, onClick = vm::loadRails)
                        if (state.rails.size > primaryRails.size && primaryRails.isNotEmpty()) {
                            GlassMiniButton(if (showAllRails) "Principais" else "Todos (${state.rails.size})", pal.inkMuted) { showAllRails = !showAllRails }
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
            FrostedSurface(modifier = Modifier.fillMaxWidth()) {
                Text("SENSORES TÉRMICOS", style = CardTitleStyle, color = pal.inkMuted)
                Spacer(Modifier.height(6.dp))
                val thermals = t?.thermalsC.orEmpty()
                if (thermals.isEmpty()) {
                    Text(if (state.rootGranted) "Lendo sensores…" else "Sem acesso root.", fontSize = 12.sp, color = pal.inkDim)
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
                                modifier = Modifier.weight(1f).clip(RoundedCornerShape(10.dp)).background(pal.track).padding(horizontal = 8.dp, vertical = 5.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(thermalZoneLabel(zone), fontSize = 10.5.sp, color = pal.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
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

/** Short label for a thermal zone (kernel type string). */
internal fun thermalZoneLabel(zone: String): String =
    ChipProfiles.current.clusters.firstOrNull { it.thermalZone == zone }?.shortLabel ?: when (zone) {
        "G3D" -> "GPU"
        "battery" -> "Bateria"
        "ac" -> "Carreg."
        else -> zone
    }

@Composable
internal fun RailRow(rail: RailReading) {
    val pal = LocalExyPalette.current
    val frac = ((rail.curMv - 400.0) / 800.0).toFloat().coerceIn(0.06f, 1f)
    FrostedSurface(modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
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
                Text("min ${"%.1f".format(minMv)} · max ${"%.1f".format(maxMv)} mV · frio ${rail.coldInfo ?: "?"}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
            rail.curMv <= 0.0 ->
                Text("nenhum domínio pedindo tensão", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
            rail.holder != null && rail.holderOwn ->
                Text("pedida por ${rail.holder}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
            rail.holder != null ->
                Text("presa pela trava mínima de ${rail.holder}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.warn)
        }
        if (rail.crossLocks.isNotEmpty()) {
            Text("trava cruzada: ${rail.crossLocks.joinToString(", ")}", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.warn)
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

    FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = true) {
        val level = b?.levelPct ?: t?.batteryPct?.toIntOrNull()
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Column(modifier = Modifier.weight(1f)) {
                Text("BATERIA", style = CardTitleStyle, color = pal.accent2)
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(level?.let { "$it%" } ?: "-", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 24.sp, color = pal.inkPrimary)
                    Spacer(Modifier.width(8.dp))
                    Text(batteryStatusPt(b?.status ?: t?.batteryStatus), fontSize = 12.sp, color = pal.inkMuted, modifier = Modifier.padding(bottom = 4.dp))
                }
            }
            val watts = b?.powerNowW?.let { abs(it) } ?: t?.batteryPowerW
            Text(watts?.let { "%.2f W".format(it) } ?: "-", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 16.sp, color = pal.accent, modifier = Modifier.padding(bottom = 4.dp))
        }
        Spacer(Modifier.height(4.dp))
        PixelProgressBar(progress = ((level ?: 0) / 100f).coerceIn(0.03f, 1f), color = pal.accent)
        Spacer(Modifier.height(6.dp))
        if (b == null) {
            Text("Lendo os detalhes da bateria…", fontSize = 11.sp, color = pal.inkDim)
            return@FrostedSurface
        }
        SpecRow("Temperatura · corrente", "${deg(b.tempC)} · ${b.currentNowMa?.let { "${abs(it)} mA" } ?: "-"}")
        SpecRow(
            "Saúde",
            listOfNotNull(batteryHealthPt(b.health), b.capacityPct?.let { "%.1f%% da nominal".format(it) }, b.cycles?.let { "$it ciclos" }).joinToString(" · ")
        )
        ExpandToggleRow("Detalhes", showDetails) { showDetails = !showDetails }
        AnimatedVisibility(visible = showDetails) {
            Column {
                SpecRow("Restante", mah(b.remainingMah))
                SpecRow("Potência média", b.powerAvgW?.let { "%.2f W".format(abs(it)) } ?: "-")
                SpecRow("Corrente média", b.currentAvgMa?.let { "${abs(it)} mA" } ?: "-")
                SpecRow("Tensão", "${volts(b.voltageNowMv)} · média ${volts(b.voltageAvgMv)}")
                SpecRow("Tensão em repouso", volts(b.ocvMv))
                SpecRow("Carregador · USB", "${b.chargerTempC?.let { "%.1f".format(it) } ?: "-"} · ${deg(b.usbTempC)}")
                SpecRow("Carregamento", if (b.chargingType.isNullOrBlank() || b.chargingType == "NONE") "sem carregador" else b.chargingType)
                SpecRow("Capacidade aprendida", b.learnedFullMah?.let { "%,d mAh".format(it) } ?: "-")
                SpecRow("Capacidade nominal", mah(b.designMah))
                SpecRow("ASOC (Samsung)", b.asocPct?.let { "$it%" } ?: "-")
                SpecRow("Tecnologia", listOfNotNull(b.technology, b.fullVoltageMv?.let { "até %.2f V".format(it / 1000.0) }).joinToString(" · ").ifEmpty { "-" })
                val h = b.history
                if (h != null) {
                    ExpandToggleRow("Histórico desde a fabricação", showHistory) { showHistory = !showHistory }
                    if (showHistory) {
                        fun times(v: Int?) = v?.let { if (it == 1) "1 vez" else "%,d vezes".format(it) } ?: "-"
                        SpecRow("Cargas até 100%", "${h.fullCharges ?: "-"}${h.todayFullCharges?.let { " · hoje $it" }.orEmpty()}")
                        SpecRow("Conexões", "${h.wiredConnections?.let { "%,d".format(it) } ?: "-"} cabo · ${h.wirelessConnections ?: "-"} sem fio")
                        SpecRow("Temperatura mín. · máx.", "${h.tempMinC?.let { "%.1f".format(it) } ?: "-"} · ${deg(h.tempMaxC)}")
                        SpecRow("Máxima carregando", deg(h.chargingTempMaxC))
                        h.todayTempMaxC?.let { SpecRow("Máxima hoje", deg(it)) }
                        SpecRow("Carga limitada por calor", times(h.heatLimited))
                        SpecRow("Carga cortada por calor", times(h.overheatStops))
                        SpecRow("Carregador fora da faixa", times(h.inputVoltageFaults))
                        SpecRow("Alertas de tensão baixa", times(h.lowVoltageAlerts))
                    }
                }
            }
        }
    }
}
