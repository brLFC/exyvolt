package com.exyvolt.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.core.PowerMath
import com.exyvolt.app.core.SiliconDnaEngine
import com.exyvolt.app.ui.theme.LocalExyPalette

private fun degText(c: Double?): String = c?.let { "%.0f °C".format(it) } ?: "—"

/** Dashboard: user-chosen cards in custom order; pencil icon in header toggles edit mode. */
@Composable
internal fun InstrumentDashboard(state: KernelUiState, vm: KernelViewModel) {
    if (state.dashEditing) {
        DashEditor(state, vm)
        return
    }
    val pal = LocalExyPalette.current
    val rows = remember(state.dashCards) { DashLayout.rows(state.dashCards) }
    LazyColumn(
        modifier = Modifier.fillMaxSize().dryIceFadeEdges(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (rows.isEmpty()) {
            item {
                FrostedSurface(modifier = Modifier.fillMaxWidth(), onClick = vm::toggleDashEdit) {
                    Text("PAINEL VAZIO", style = CardTitleStyle, color = pal.accent2)
                    Spacer(Modifier.height(4.dp))
                    Text("Toque aqui (ou no lápis) para escolher os cartões.", fontSize = 12.sp, color = pal.inkMuted)
                }
            }
        }
        items(rows, key = { r -> r.joinToString("+") { it.id } }) { row ->
            if (row.size == 1 && !row[0].half) {
                DashCardView(row[0], state, vm, Modifier.fillMaxWidth())
            } else {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min)
                ) {
                    row.forEach { c -> DashCardView(c, state, vm, Modifier.weight(1f).fillMaxHeight()) }
                    if (row.size == 1) Spacer(Modifier.weight(1f))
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
            FrostedMetricCell(
                "PRIME",
                prime?.curKhz?.toIntOrNull()?.let { "${it / 1000} MHz" } ?: "—",
                t?.thermalsC?.get(ChipProfiles.current.prime.thermalZone)?.let { "%.1f °C".format(it) } ?: "—",
                pal.accent2,
                modifier
            ) { vm.openClockDomain(ChipProfiles.current.prime.policy) }
        }

        DashCard.POWER -> FrostedMetricCell(
            "ENERGIA",
            t?.batteryPowerW?.let { "%.2f W".format(it) } ?: "—",
            "${t?.batteryPct ?: "-"}% · ${batteryStatusPt(t?.batteryStatus)}",
            pal.accent,
            modifier
        ) { vm.openDiag(DiagSubTab.POWER) }

        DashCard.SIOP -> FrostedSurface(modifier = modifier, cornerRadius = 18.dp) {
            Text("TÉRMICO · CARGA", style = CardTitleStyle, color = pal.accent2)
            SwitchLine(if (state.siopPending) "SIOP · pendente" else "SIOP", t?.siopDisabled != true, hw) { vm.setSiopEnabled(it) }
            SwitchLine("Pausar carga", t?.batterySlateMode == true, hw) { vm.setBatterySlateMode(it) }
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

        DashCard.POWER_BLOCKS -> PowerBlocksMiniCard(state, modifier) { vm.openDiag(DiagSubTab.POWER) }

        DashCard.TEMPS -> {
            val th = t?.thermalsC.orEmpty()
            MiniStatCard(
                "TEMPERATURAS",
                pal.warn,
                listOf("Prime" to degText(th[ChipProfiles.current.prime.thermalZone]), "GPU" to degText(th["G3D"]), "Bateria" to degText(th["battery"])),
                modifier
            ) { vm.openDiag(DiagSubTab.POWER) }
        }

        DashCard.BATTERY -> {
            val b = state.battery
            MiniStatCard(
                "BATERIA",
                pal.accent,
                listOf(
                    "Carga" to ((b?.levelPct ?: t?.batteryPct?.toIntOrNull())?.let { "$it%" } ?: "—"),
                    "Temp." to degText(b?.tempC ?: t?.thermalsC?.get("battery")),
                    "Corrente" to (b?.currentNowMa?.let { "${kotlin.math.abs(it)} mA" } ?: batteryStatusPt(t?.batteryStatus))
                ),
                modifier
            ) { vm.openDiag(DiagSubTab.POWER) }
        }

        DashCard.GPU -> MiniStatCard(
            "GPU",
            pal.accent2,
            listOf(
                "Clock" to (t?.gpuEffectiveMhz ?: "—"),
                "Faixa" to "${khzToMhzLabel(t?.gpuMinKhz)}..${khzToMhzLabel(t?.gpuMaxKhz)}",
                "Gov." to (state.gpuGov?.subGovernor ?: "sgpu")
            ),
            modifier
        ) { vm.openClockDomain("G3D") }

        DashCard.MEMORY -> MiniStatCard(
            "MEMÓRIA · CACHE",
            pal.accent,
            listOf(
                "MIF" to "${khzToMhzLabel(t?.mifCur)} MHz",
                "DSU" to "${khzToMhzLabel(t?.dsuCur)} MHz",
                "Temp. MIF" to degText(t?.thermalsC?.get("MIF"))
            ),
            modifier
        ) { vm.selectTab(MainTab.SYSTEM) }

        DashCard.CPU_CLUSTERS -> FrostedSurface(modifier = modifier, cornerRadius = 18.dp) {
            Text("CLUSTERS", style = CardTitleStyle, color = pal.accent2)
            Spacer(Modifier.height(6.dp))
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val clusters = t?.clusters.orEmpty()
                if (clusters.isEmpty()) Text("—", fontSize = 12.sp, color = pal.inkDim)
                clusters.forEach { c ->
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .weight(1f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(pal.track)
                            .clickable { vm.openClockDomain(c.spec.policy) }
                            .padding(vertical = 6.dp)
                    ) {
                        Text(PowerMath.SHORT_LABELS[c.spec.domainName] ?: c.spec.key, fontSize = 10.sp, color = pal.inkMuted, maxLines = 1)
                        Text(c.curKhz.toIntOrNull()?.let { "${it / 1000}" } ?: "—", fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, color = pal.inkPrimary)
                        Text(degText(t?.thermalsC?.get(c.spec.domainName)), fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkMuted)
                    }
                }
            }
        }

        DashCard.SILICON -> {
            val rep = state.silicon
            FrostedMetricCell(
                "SILÍCIO",
                rep?.overallMarginMv?.let { marginMvText(it) } ?: "—",
                rep?.let { r -> "${r.measuredDomains.size} domínios" + (r.asvTableVersion?.let { " · ASV v$it" } ?: "") } ?: "toque para ler",
                pal.accent2,
                modifier
            ) { vm.openDiag(DiagSubTab.SILICON) }
        }

        DashCard.DNA -> {
            val rep = state.dna.report
            FrostedMetricCell(
                "SILICON DNA",
                rep?.let { SiliconDnaEngine.dnaHeadline(it) } ?: "—",
                rep?.let { "${it.lockMhz} MHz · ${it.blocksUsed}/${it.blocksTotal} blocos" } ?: "meça no Sweep",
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
    val hasCurve = t?.activeModules?.contains("te_curve") == true
    FrostedSurface(modifier = modifier, highlighted = hasCurve) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            val usable = curveUsable(state)
            SiliconOscilloscope(
                clockLabel = t?.gpuEffectiveMhz ?: "-",
                liveKhz = t?.gpuCurKhz?.toIntOrNull() ?: 0,
                modeLabel = if (hasCurve) "UNDERVOLT" else "FÁBRICA",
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
        DryIceSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

/** Half-width card with up to three label/value rows. */
@Composable
private fun MiniStatCard(title: String, accent: Color, lines: List<Pair<String, String>>, modifier: Modifier, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    FrostedSurface(modifier = modifier, cornerRadius = 18.dp, onClick = onClick) {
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
    FrostedSurface(modifier = modifier, cornerRadius = 18.dp) {
        Text("ATALHOS", style = CardTitleStyle, color = pal.accent2)
        Spacer(Modifier.height(8.dp))
        FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            GlassMiniButton("Auto-Sweep", pal.accent2) { vm.openSweep(SweepSubTab.AUTO) }
            GlassMiniButton("Avançado", pal.accent) { vm.openSweep(SweepSubTab.ADVANCED) }
            GlassMiniButton("Silício", pal.accent) { vm.openDiag(DiagSubTab.SILICON) }
            GlassMiniButton("Clocks", pal.inkPrimary) { vm.selectTab(MainTab.SYSTEM) }
            GlassMiniButton("Log de suporte", pal.inkMuted, enabled = !state.supportLogBusy, onClick = vm::generateSupportLog)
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
        modifier = Modifier.fillMaxSize().dryIceFadeEdges(),
        contentPadding = PaddingValues(top = 8.dp, bottom = 18.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            Text(
                "Ordene com as setas e remova com ✕. Dois cartões de meia largura seguidos ficam lado a lado.",
                fontSize = 11.5.sp,
                color = pal.inkMuted,
                modifier = Modifier.padding(horizontal = 4.dp)
            )
        }
        itemsIndexed(cards, key = { _, c -> c.id }) { i, c ->
            FrostedSurface(modifier = Modifier.fillMaxWidth(), cornerRadius = 16.dp) {
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(c.title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = pal.inkPrimary)
                        Text(c.hint + if (c.half) " · meia largura" else "", fontSize = 10.5.sp, color = pal.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    EditIcon(Icons.Outlined.KeyboardArrowUp, "Subir", enabled = i > 0) { vm.moveDashCard(c, -1) }
                    EditIcon(Icons.Outlined.KeyboardArrowDown, "Descer", enabled = i < cards.lastIndex) { vm.moveDashCard(c, +1) }
                    EditIcon(Icons.Outlined.Close, "Remover", tint = pal.danger) { vm.removeDashCard(c) }
                }
            }
        }
        item {
            Spacer(Modifier.height(4.dp))
            Text("ADICIONAR", style = CardTitleStyle, color = pal.accent2, modifier = Modifier.padding(horizontal = 4.dp))
            Spacer(Modifier.height(6.dp))
            if (available.isEmpty()) {
                Text("Todos os cartões já estão no Painel.", fontSize = 11.5.sp, color = pal.inkDim, modifier = Modifier.padding(horizontal = 4.dp))
            } else {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
                    available.forEach { c -> GlassMiniButton("+ ${c.title}", pal.accent) { vm.addDashCard(c) } }
                }
            }
        }
        item {
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassMiniButton("Restaurar padrão", pal.inkMuted, onClick = vm::resetDash)
                GlassMiniButton("Concluir", pal.accent2, onClick = vm::toggleDashEdit)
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
            .glass(pal, 12.dp)
            .clickable(enabled = enabled) { view.hapticTick(); onClick() }
    ) {
        Icon(icon, contentDescription = label, tint = tint ?: pal.inkPrimary, modifier = Modifier.size(18.dp))
    }
}
