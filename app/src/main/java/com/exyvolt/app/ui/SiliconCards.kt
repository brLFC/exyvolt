package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.core.DnaMath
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

internal fun siliconHowToRead(rep: SiliconReport?): String {
    val ref = rep?.referenceTable ?: "G3_ASVG"
    val ver = rep?.asvTableVersion?.let { "v$it" } ?: "deste chip"
    val gMax = (rep?.groupCount ?: 12) - 1
    val intro = if (ref.startsWith("G3_ASVG")) {
        "Cada chip sai da fábrica com a tensão de 8 frequências gravada em fusíveis (ASV-G3). A referência é a tabela $ref " +
            "do ECT, igual para todo chip com ASV $ver: quanto mais abaixo dela, melhor o silício."
    } else {
        "Cada domínio é comparado em 4 frequências-âncora com a tabela $ref do ECT, igual para todo chip com ASV $ver: " +
            "quanto mais abaixo dela a tensão de fábrica estiver, melhor o silício."
    }
    return "$intro O grupo (0–$gMax) é a classe de " +
        "velocidade: maior pede menos tensão e vaza mais. A tensão de fábrica só entra conferida com a tabela do boot, então um UV " +
        "aplicado antes não conta. Margem de fábrica não garante undervolt: o limite real quem mede é o Auto-Sweep."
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
                    .background(if (group != null && i <= group) pal.accent2 else pal.track)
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
                Text(d.label, fontSize = 12.sp, color = pal.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    pct == null -> if (d.anchors.isEmpty()) "sem ref. no ECT" else "tensão não exposta"
                    source != null -> "${"%.1f".format(pct)}% · ${source.label}"
                    else -> "${"%.1f".format(pct)}% · ${d.measured.size} âncoras"
                },
                fontSize = 10.sp,
                color = if (source == StockSource.UNVERIFIED) pal.warn else pal.inkMuted
            )
        }
    }
}

/** Text summary of a domain's fvmap cross-check against boot. */
internal fun fvCheckLine(c: FvCheck): String {
    val k = c.domain.removePrefix("CPU")
    return when (c.trust) {
        FvTrust.CLEAN -> "$k: fvmap = boot (${c.compared} pontos)"
        FvTrust.SHIFTED -> "$k: fvmap ${c.offsetSteps} passo${if (abs(c.offsetSteps) == 1) "" else "s"} abaixo do boot (UV descontado)"
        FvTrust.ALTERED -> "$k: fvmap difere do boot (UV aplicado antes da leitura)"
        FvTrust.UNVERIFIED -> "$k: sem referência do boot para conferir"
    }
}

/** Text summary of a domain's fuse vs. fvmap cross-check. */
internal fun otpCheckLine(d: SiliconDomain): String? {
    val deltas = d.otpDeltasUv ?: return null
    val diffs = d.anchors.zip(deltas).filter { it.second != 0 }
    return if (diffs.isEmpty()) {
        "${d.key}: fusível = fvmap nas ${deltas.size} âncoras"
    } else {
        "${d.key}: fusível = fvmap em ${deltas.size - diffs.size} de ${deltas.size} (" +
            diffs.joinToString(", ") { (a, delta) -> "${a.mhz} MHz: fvmap ${if (delta > 0) "+" else "−"}${"%.2f".format(kotlin.math.abs(delta) / 1000.0)} mV" } + ")"
    }
}

/** Silicon quality (X-Ray › Silicon). Receives only the fields it uses so it does not recompose on every telemetry tick. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun SiliconQualityCard(rep: SiliconReport?, readError: String?, busy: Boolean, hw: Boolean, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    var showInfo by remember { mutableStateOf(false) }
    var showAnchors by remember { mutableStateOf(false) }
    var showRaw by remember { mutableStateOf(false) }
    val groupMax = ((rep?.groupCount ?: 12) - 1).coerceIn(1, 15)

    FrostedSurface(modifier = Modifier.fillMaxWidth()) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("QUALIDADE DO SILÍCIO", style = CardTitleStyle, color = pal.accent2)
                InfoChip(expanded = showInfo) { showInfo = !showInfo }
            }
            GlassMiniButton("Atualizar", pal.accent, enabled = hw, onClick = vm::loadSiliconHealth)
        }
        InfoBubbleSection(tag = "COMO LER", explanation = siliconHowToRead(rep), expanded = showInfo, onClose = { showInfo = false })
        Spacer(Modifier.height(8.dp))

        if (rep == null) {
            Text(
                when {
                    readError != null -> readError
                    busy -> "Lendo fusíveis, ECT e tensão de fábrica..."
                    else -> "Toque em Atualizar para ler os fusíveis ASV, a referência do ECT e a tensão de fábrica deste chip."
                },
                fontSize = 12.sp,
                color = if (readError != null) pal.warn else pal.inkMuted
            )
            return@FrostedSurface
        }

        Text(
            listOfNotNull(rep.socName, rep.socId, rep.evt).joinToString(" · ").ifBlank { "Exynos" },
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold,
            color = pal.inkPrimary
        )
        Text(
            listOfNotNull(rep.asvTableVersion?.let { "ASV v$it" }, rep.lotId?.let { "lote $it" }).joinToString(" · "),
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
                    "${"%.1f".format(overallPct)}% abaixo da referência\nmédia de ${rep.measuredDomains.size} domínios conferidos",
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
                "UV detectado em ${SiliconMath.shortDomains(rep.uvChecks.map { it.domain })}: a tensão de fábrica veio do boot, sem o UV.",
                fontSize = 11.sp,
                lineHeight = 15.sp,
                color = pal.warn
            )
        }

        Spacer(Modifier.height(8.dp))
        rep.domains.forEach { d -> SiliconDomainRow(d, groupMax) }
        rep.notes.forEach { note ->
            Spacer(Modifier.height(6.dp))
            Text(note, fontSize = 10.5.sp, color = pal.warn)
        }

        Spacer(Modifier.height(4.dp))
        ExpandToggleRow("Detalhes por frequência", showAnchors) { showAnchors = !showAnchors }
        AnimatedVisibility(visible = showAnchors) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                rep.domains.filter { it.anchors.isNotEmpty() }.forEach { d ->
                    Spacer(Modifier.height(4.dp))
                    Text(
                        d.label + (d.maxMhz?.let { " · teto $it MHz" } ?: ""),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = pal.accent2
                    )
                    Text("   MHz      ref     chip   abaixo", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkDim)
                    d.anchors.forEach { a ->
                        val over = d.maxMhz != null && a.mhz > d.maxMhz
                        val chip = a.chipUv?.let { "%7.1f".format(it / 1000.0) } ?: "      —"
                        val margin = a.marginUv?.let { "%6.1f".format(it / 1000.0) } ?: "     —"
                        Text(
                            "%6d %8.1f %s %s%s".format(a.mhz, a.refUv / 1000.0, chip, margin, if (over) "  (acima do teto)" else ""),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 10.sp,
                            color = if (over) pal.inkDim else pal.inkPrimary
                        )
                    }
                }
                if (rep.domains.none { it.anchors.isNotEmpty() }) {
                    Text("Sem referência do ECT para comparar.", fontSize = 11.sp, color = pal.inkMuted)
                }
            }
        }

        ExpandToggleRow("Conferências e leitura bruta", showRaw) { showRaw = !showRaw }
        AnimatedVisibility(visible = showRaw) {
            Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                val checks = buildList {
                    rep.referenceTable?.let { add("Referência: ECT $it" + (rep.groupCount?.let { n -> " · $n grupos ASV" } ?: "")) }
                    rep.domains.mapNotNull { it.check }.forEach { c -> add(fvCheckLine(c)) }
                    rep.groupCheck?.let { (same, total) -> add("Grupos: API do kernel = fusíveis em $same de $total domínios") }
                    rep.domains.mapNotNull { otpCheckLine(it) }.forEach { add(it) }
                    rep.gpuTableDeltasUv?.let { deltas ->
                        val diff = deltas.count { it != 0 }
                        add(if (diff == 0) "G3D: dvfs_table = fvmap nas ${deltas.size} âncoras" else "G3D: dvfs_table difere da fvmap em $diff de ${deltas.size} âncoras")
                    }
                    rep.asbVersion?.let { add("ASB v$it") }
                    if (rep.otherGroups.isNotEmpty()) add("Outros grupos: " + rep.otherGroups.joinToString(" · ") { (k, g) -> "$k G$g" })
                }
                checks.forEach { Text(it, fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.inkPrimary) }
                Spacer(Modifier.height(4.dp))
                Text("te_asv (fusíveis, somente leitura):", fontSize = 10.5.sp, color = pal.inkMuted)
                Text(rep.rawAsv.ifBlank { "(sem saída)" }, fontFamily = FontFamily.Monospace, fontSize = 9.5.sp, lineHeight = 12.5.sp, color = pal.inkMuted)
            }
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
internal fun SiliconDnaCard(
    dna: SiliconDnaState,
    hw: Boolean,
    usable: Boolean,
    charging: Boolean,
    railsAvailable: Boolean,
    busy: Boolean,
    vm: KernelViewModel
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    var showInfo by remember { mutableStateOf(false) }
    FrostedSurface(modifier = Modifier.fillMaxWidth(), highlighted = dna.running) {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column(modifier = Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("SILICON DNA", fontFamily = FontFamily.Monospace, fontSize = 10.sp, letterSpacing = 1.3.sp, color = pal.accent2)
                    Spacer(Modifier.width(6.dp))
                    InfoChip(expanded = showInfo) { showInfo = !showInfo }
                }
                Text("Economia real da sua curva", fontSize = 11.sp, color = pal.inkMuted)
            }
            if (!dna.running) {
                GlassMiniButton("Medir", pal.accent2, enabled = hw && usable && !charging) {
                    view.hapticConfirm()
                    vm.startSiliconDna()
                }
            } else {
                GlassMiniButton("Parar", pal.danger, onClick = vm::stopSiliconDna)
            }
        }
        InfoBubbleSection(
            tag = "MÉTODO",
            explanation = "Trava a GPU num clock, roda uma carga 3D e alterna fábrica e curva em 6 blocos A-B-B-A, medindo pelo contador " +
                "de carga da bateria. Resultado com intervalo de 95%. Leva ~3 min: aparelho parado e tela ligada.",
            expanded = showInfo,
            onClose = { showInfo = false }
        )
        when {
            dna.running -> Unit
            !usable -> {
                Spacer(Modifier.height(6.dp))
                Text("Rode o Auto-Sweep primeiro: o teste mede a curva medida neste aparelho.", fontSize = 11.sp, color = pal.warn)
            }
            charging -> {
                Spacer(Modifier.height(6.dp))
                Text("Desconecte o carregador: a medida vem da bateria.", fontSize = 11.sp, color = pal.warn)
            }
        }
        if (dna.running || (dna.progress > 0f && dna.report == null)) {
            Spacer(Modifier.height(8.dp))
            Text(dna.phase, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, color = pal.accent2)
            Spacer(Modifier.height(4.dp))
            PixelProgressBar(progress = dna.progress, color = pal.accent)
            dna.partialSavingMw?.let { mean ->
                Spacer(Modifier.height(4.dp))
                val ci = dna.partialCiMw?.let { " ± ${"%.0f".format(it)}" }.orEmpty()
                Text(
                    "Parcial (${dna.partialBlocks} bloco${if (dna.partialBlocks == 1) "" else "s"}): ${"%.0f".format(mean)}$ci mW de economia",
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.5.sp,
                    color = pal.inkMuted
                )
            }
        }
        dna.report?.let { rep -> DnaReportBody(rep, railsAvailable, busy, vm) }
    }
}

@Composable
internal fun DnaReportBody(rep: SiliconDnaReport, railsAvailable: Boolean, busy: Boolean, vm: KernelViewModel) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val good = rep.verdict == DnaMath.Verdict.SAVES
    val bad = rep.verdict == DnaMath.Verdict.UNSTABLE || rep.verdict == DnaMath.Verdict.COSTS_MORE
    Spacer(Modifier.height(10.dp))
    Text(
        SiliconDnaEngine.dnaHeadline(rep),
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        fontSize = 22.sp,
        color = when {
            good -> pal.accent2
            bad -> pal.danger
            else -> pal.inkPrimary
        }
    )
    Text(SiliconDnaEngine.dnaVerdictText(rep.verdict), fontSize = 11.sp, color = if (bad) pal.danger else pal.inkMuted)
    Spacer(Modifier.height(6.dp))
    fun fmtOrDash(v: Double, fmt: String): String = if (v.isFinite()) fmt.format(v) else "—"
    if (rep.verdict != DnaMath.Verdict.INCONCLUSIVE && rep.verdict != DnaMath.Verdict.UNSTABLE) {
        val pctLoad = rep.savingPctLoad?.takeIf { it.isFinite() }?.let { " · ${"%.1f".format(it)}% da carga 3D" }.orEmpty()
        SpecRow("Economia", "${fmtOrDash(rep.savingPctDevice, "%.1f")}% do aparelho$pctLoad")
    }
    SpecRow("Consumo do aparelho", "${fmtOrDash(rep.factoryPowerMw / 1000, "%.2f")} → ${fmtOrDash(rep.uvPowerMw / 1000, "%.2f")} W")
    SpecRow(
        "Quadros conferidos (UV)",
        if (rep.uvRenderErrors > 0) "${rep.uvRenderErrors} errados de ${rep.uvCheckedFrames}" else "${rep.uvCheckedFrames}, nenhum errado"
    )
    if (rep.railFactoryMv != null && rep.railUvMv != null && rep.railUvMv >= rep.railFactoryMv) {
        Text("O PMIC não mostrou queda de tensão com a curva.", fontSize = 11.sp, color = pal.warn)
    }
    var showDetails by rememberSaveable { mutableStateOf(false) }
    ExpandToggleRow("Detalhes da medição", showDetails) { showDetails = !showDetails }
    AnimatedVisibility(visible = showDetails) {
        Column {
            SpecRow("Clock do teste", "${rep.lockMhz} MHz (travado)")
            SpecRow("Tensão (fvmap)", "${"%.2f".format(rep.factoryMv)} → ${"%.2f".format(rep.uvMv)} mV")
            // Without te_rail in the chip bundle there is no PMIC reading: hide this row.
            if (railsAvailable) {
                val rail = if (rep.railFactoryMv != null && rep.railUvMv != null) {
                    "${"%.2f".format(rep.railFactoryMv)} → ${"%.2f".format(rep.railUvMv)} mV"
                } else "não lida"
                SpecRow("Tensão no PMIC", rail)
            }
            rep.idlePowerMw?.let { SpecRow("Sem a carga 3D", "${"%.2f".format(it / 1000)} W") }
            SpecRow("Energia por quadro", "${fmtOrDash(rep.factoryMjPerFrame, "%.2f")} → ${fmtOrDash(rep.uvMjPerFrame, "%.2f")} mJ")
            SpecRow("Quadros por segundo", "${fmtOrDash(rep.factoryFps, "%.0f")} → ${fmtOrDash(rep.uvFps, "%.0f")}")
            SpecRow("GPU (início → fim)", "${rep.gpuTempStartC?.let { "%.1f".format(it) } ?: "—"} → ${rep.gpuTempEndC?.let { "%.1f".format(it) } ?: "—"} °C")
            SpecRow("Blocos válidos", "${rep.blocksUsed} de ${rep.blocksTotal}")
            SpecRow("Fonte", rep.source.label)
        }
    }
    Spacer(Modifier.height(8.dp))
    GlassMiniButton("Exportar PNG", pal.accent, enabled = !busy) {
        view.hapticConfirm()
        vm.exportSiliconDnaCard()
    }
    rep.exportedPath?.let { ep ->
        Spacer(Modifier.height(5.dp))
        Text("Salvo em: $ep", fontFamily = FontFamily.Monospace, fontSize = 10.sp, color = pal.accent2)
    }
}
