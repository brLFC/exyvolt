package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.exyvolt.app.BuildConfig
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlinx.coroutines.delay

import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role


@Composable
internal fun RegistrationScale(modifier: Modifier = Modifier) {
    val p = LocalExyPalette.current
    Canvas(modifier.fillMaxWidth().height(10.dp)) {
        val n = ((size.width / 6.dp.toPx()).toInt() / 10 * 10).coerceAtLeast(10)
        for (i in 0..n) {
            val x = i * (size.width - 1f) / n
            val h = when { i % 10 == 0 -> 1f; i % 5 == 0 -> .68f; else -> .34f }
            drawLine(if (i == 0) p.accent else p.inkDim, Offset(x, size.height), Offset(x, size.height * (1 - h)), if (i == 0) 3.dp.toPx() else 1.dp.toPx())
        }
    }
}

@Composable
internal fun PixelProgressBar(
    progress: Float,
    color: Color = LocalExyPalette.current.accent,
    modifier: Modifier = Modifier.fillMaxWidth().height(5.dp)
) {
    val pal = LocalExyPalette.current
    val animProgress by animateFloatAsState(progress.coerceIn(0f, 1f), ExpressiveSpring, label = "pixProgress")
    Canvas(modifier = modifier) {
        val segW = 6.dp.toPx()
        val gap = 2.dp.toPx()
        val step = segW + gap
        val count = (size.width / step).toInt().coerceAtLeast(1)
        val activeCount = (count * animProgress).toInt()
        for (i in 0 until count) {
            drawRect(
                color = if (i < activeCount) color else pal.track,
                topLeft = Offset(i * step, 0f),
                size = Size(segW.coerceAtMost(size.width - i * step), size.height)
            )
        }
    }
}

/** Indeterminate bar: a pixel block travels across the track while an operation is in progress. */
@Composable
internal fun ActivityBar(
    color: Color = LocalExyPalette.current.accent,
    modifier: Modifier = Modifier.fillMaxWidth().height(3.dp)
) {
    val pal = LocalExyPalette.current
    val transition = rememberInfiniteTransition(label = "activity")
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
        label = "activityPhase"
    )
    Canvas(modifier = modifier) {
        val segW = 6.dp.toPx()
        val gap = 2.dp.toPx()
        val step = segW + gap
        val count = (size.width / step).toInt().coerceAtLeast(1)
        val window = (count * 0.28f).toInt().coerceAtLeast(3)
        val head = (phase * (count + window)).toInt()
        for (i in 0 until count) {
            drawRect(
                color = if (i in (head - window) until head) color else pal.track,
                topLeft = Offset(i * step, 0f),
                size = Size(segW.coerceAtMost(size.width - i * step), size.height)
            )
        }
    }
}

@Composable
internal fun InstrumentOverlay(
    visible: Boolean,
    title: String,
    subtitle: String? = null,
    onDismiss: () -> Unit,
    actions: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    if (!visible) return
    val pal = LocalExyPalette.current
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            decorFitsSystemWindows = false
        )
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = .62f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss
                )
                .systemBarsPadding()
                .padding(horizontal = 14.dp, vertical = 20.dp)
        ) {
            AnimatedVisibility(
                visible = entered,
                enter = fadeIn(tween(150)) + scaleIn(
                    initialScale = 0.94f,
                    animationSpec = spring(dampingRatio = 0.82f, stiffness = 420f)
                ),
                exit = fadeOut(tween(120))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(androidx.compose.ui.graphics.RectangleShape)
                        .background(pal.surfaceCore)
                        .border(1.dp, pal.rimBright)
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = {}
                        )
                        .padding(16.dp)
                ) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(title, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 13.sp, letterSpacing = 1.6.sp, color = pal.accent2)
                            if (!subtitle.isNullOrBlank()) {
                                Text(subtitle, fontSize = 13.sp, color = pal.inkMuted)
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                            Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.cd_close), tint = pal.inkMuted, modifier = Modifier.size(18.dp))
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    content()
                    Spacer(Modifier.height(12.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        actions()
                    }
                }
            }
        }
    }
}

@Composable
internal fun InfoBubbleSection(
    tag: String,
    explanation: String,
    expanded: Boolean,
    onClose: () -> Unit
) {
    val pal = LocalExyPalette.current
    AnimatedVisibility(
        visible = expanded,
        enter = expandVertically(tween(180)) + fadeIn(tween(150)),
        exit = shrinkVertically(tween(150)) + fadeOut(tween(100))
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = 10.dp)
            .background(pal.popoverBg).border(1.dp, pal.rimActive)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(6.dp).background(pal.accent))
                Text(tag, modifier = Modifier.weight(1f).padding(start = 8.dp),
                    style = CardTitleStyle, color = pal.popoverInk)
                IconButton(onClick = onClose) {
                    Icon(Icons.Outlined.Close, stringResource(R.string.cd_close_info),
                        Modifier.size(18.dp), tint = pal.popoverInk)
                }
            }
            Text(explanation, fontSize = 14.sp, lineHeight = 20.sp, color = pal.popoverInk,
                modifier = Modifier.padding(start = 12.dp, end = 12.dp, bottom = 14.dp))
        }
    }
}

@Composable
private fun HeaderAction(label: String, tint: Color, onClick: () -> Unit) {
    Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = tint,
        modifier = Modifier.clickable(role = Role.Button, onClick = onClick)
            .heightIn(min = 48.dp).padding(horizontal = 8.dp)
            .wrapContentHeight())
}

@Composable
internal fun InfoChip(expanded: Boolean, warning: Boolean = false, onClick: () -> Unit) {
    val p = LocalExyPalette.current
    val view = LocalView.current
    val ink = when {
        warning -> p.warn
        expanded -> p.accent2
        else -> p.inkMuted
    }
    Box(Modifier.size(48.dp).selectable(selected = expanded, role = Role.Button) {
        view.hapticTick()
        onClick()
    }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(29.dp).background(if (expanded) ink else p.surfaceCore)
            .border(1.dp, if (expanded || warning) ink else p.rimBright),
            contentAlignment = Alignment.Center) {
            Icon(if (warning) Icons.Outlined.WarningAmber else Icons.Outlined.Info,
                stringResource(if (expanded) R.string.cd_close_info else R.string.cd_open_info),
                Modifier.size(18.dp), tint = if (expanded) p.surfaceCore else ink)
        }
    }
}

@Composable
internal fun Panel(
    modifier: Modifier = Modifier,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val p = LocalExyPalette.current
    Column(modifier.background(p.surfaceCore)
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)) {
        Box(Modifier.fillMaxWidth().height(if (highlighted) 3.dp else 1.dp)
            .background(if (highlighted) p.accent else p.rimSoft))
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), content = content)
    }
}

@Composable
internal fun InstrumentHeader(
    title: String,
    showStage: Boolean,
    inSettings: Boolean,
    onToggleSettings: () -> Unit,
    editing: Boolean? = null,
    onToggleEdit: () -> Unit = {}
) {
    val p = LocalExyPalette.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = p.inkPrimary, fontWeight = FontWeight.Bold, fontSize = 21.sp,
                letterSpacing = (-.5).sp, modifier = Modifier.semantics { heading() })
            val stage = BuildConfig.VERSION_NAME.substringAfter('-', "").uppercase()
            val label = ChipProfiles.current.name + if (showStage && stage.isNotEmpty()) "  /  $stage" else ""
            Text(label, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = p.inkMuted)
        }
        if (editing != null) {
            HeaderAction(stringResource(if (editing) R.string.cd_done_dash_edit else R.string.cd_edit_dash),
                if (editing) p.accent else p.inkMuted, onToggleEdit)
        }
        if (editing != true) {
            HeaderAction(stringResource(if (inSettings) R.string.cd_close else R.string.cd_settings),
                p.inkPrimary, onToggleSettings)
        }
    }
}

@Composable
internal fun InstrumentTabs(selected: MainTab, onSelect: (MainTab) -> Unit, busyTab: MainTab?) {
    val p = LocalExyPalette.current
    val view = LocalView.current
    BoxWithConstraints(Modifier.fillMaxWidth().background(p.surfaceCore)) {
        val density = LocalDensity.current
        val scroll = rememberScrollState()
        val minWidth = with(density) { 64.sp.toDp() }
        val tabWidth = maxOf(maxWidth / MainTab.entries.size, minWidth)
        val tabPx = with(density) { tabWidth.roundToPx() }
        val viewport = constraints.maxWidth
        LaunchedEffect(selected, tabPx, viewport) {
            val center = selected.ordinal * tabPx + tabPx / 2
            scroll.animateScrollTo((center - viewport / 2).coerceAtLeast(0))
        }
        Row(Modifier.horizontalScroll(scroll).selectableGroup()
            .height(androidx.compose.foundation.layout.IntrinsicSize.Min)) {
            MainTab.entries.forEach { tab ->
                val active = selected == tab
                val running = busyTab == tab
                Box(Modifier.width(tabWidth).fillMaxHeight()
                    .background(if (active) p.inkPrimary else p.surfaceCore)
                    .selectable(active, role = Role.Tab, onClick = {
                        if (!active) {
                            view.hapticTick()
                            onSelect(tab)
                        }
                    }), contentAlignment = Alignment.Center) {
                    Text(stringResource(tab.labelRes), color = if (active) p.surfaceCore else p.inkPrimary,
                        fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                        fontSize = 13.sp, textAlign = TextAlign.Center,
                        modifier = Modifier.heightIn(min = 48.dp).padding(vertical = 6.dp, horizontal = 2.dp).wrapContentHeight())
                    val rail = Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(3.dp)
                    if (running) ActivityBar(modifier = rail)
                    else if (active) Box(rail.background(p.accent))
                }
            }
        }
    }
}

@Composable
internal fun StatusNotice(text: String, accent: Color, onDismiss: () -> Unit) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .panelKey(pal, true)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = accent, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Text(stringResource(R.string.action_ok), color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}


@Composable
internal fun SuccessToast(message: String?, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val pal = LocalExyPalette.current
    // Keep the last message text so the exit animation does not render blank.
    var lastText by remember { mutableStateOf("") }
    LaunchedEffect(message) {
        if (message != null) {
            lastText = message
            delay((2500L + (message.length - 70).coerceAtLeast(0) * 30L).coerceAtMost(6000L))
            onDismiss()
        }
    }
    AnimatedVisibility(
        visible = message != null,
        modifier = modifier,
        enter = fadeIn(tween(160)) + slideInVertically(tween(220)) { it / 2 },
        exit = fadeOut(tween(220)) + slideOutVertically(tween(220)) { it / 2 }
    ) {
        Row(
            modifier = Modifier
                .padding(horizontal = 10.dp)
                .panelKey(pal, true)
                .clickable(onClick = onDismiss)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(9.dp)
        ) {
            Box(modifier = Modifier.size(6.dp).background(pal.accent2))
            Text(message ?: lastText, color = pal.inkPrimary, fontSize = 12.sp, lineHeight = 16.sp)
        }
    }
}


@Composable
internal fun NoRootBanner(busy: Boolean, onRetry: () -> Unit) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .panelKey(pal, true)
            .padding(start = 12.dp, end = 6.dp, top = 5.dp, bottom = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Text(
            stringResource(R.string.banner_no_root),
            color = pal.warn,
            fontSize = 12.sp,
            modifier = Modifier.weight(1f)
        )
        PanelButton(stringResource(R.string.action_grant), pal.warn, enabled = !busy, onClick = onRetry)
    }
}
@Composable
internal fun SelectionPlate(modifier: Modifier) {
    val p = LocalExyPalette.current
    Box(modifier.background(p.surfaceCore).border(1.dp, p.inkPrimary))
}
