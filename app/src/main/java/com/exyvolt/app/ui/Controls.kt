package com.exyvolt.app.ui

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.ui.theme.LocalExyPalette

internal val ExpressiveSpring = spring<Float>(dampingRatio = 0.86f, stiffness = 920f)
internal fun View.hapticTick() {
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

internal fun View.hapticConfirm() {
    val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
        HapticFeedbackConstants.CONFIRM
    } else {
        HapticFeedbackConstants.VIRTUAL_KEY
    }
    performHapticFeedback(code)
}

/**
 * Dry-ice edge fade: true alpha masking (DstIn, no opaque black strip) on scrollable edges.
 */
internal fun Modifier.dryIceFadeEdges(
    topFadeDp: Dp = 20.dp,
    bottomFadeDp: Dp = 26.dp
): Modifier = this
    .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
    .drawWithContent {
        drawContent()
        val h = size.height
        if (h > 1f) {
            val topFrac = (topFadeDp.toPx() / h).coerceIn(0.01f, 0.20f)
            val botFrac = (bottomFadeDp.toPx() / h).coerceIn(0.01f, 0.22f)
            // Pure alpha mask: fades only scrolled content without drawing bars over empty space.
            drawRect(
                brush = Brush.verticalGradient(
                    0.0f to Color.Transparent,
                    topFrac to Color.Black,
                    (1f - botFrac) to Color.Black,
                    1.0f to Color.Transparent
                ),
                blendMode = BlendMode.DstIn
            )
        }
    }

@Composable
internal fun FrostedMetricCell(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val pal = LocalExyPalette.current
    FrostedSurface(modifier = modifier, cornerRadius = 18.dp, onClick = onClick) {
        Text(label, style = CardTitleStyle, color = accent)
        Spacer(Modifier.height(4.dp))
        Text(value, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = pal.inkPrimary)
        Spacer(Modifier.height(2.dp))
        Text(sub, fontSize = 11.sp, color = pal.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun FrostedSegmentedRow(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val density = LocalDensity.current
    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .glass(pal, 999.dp)
            .padding(3.dp)
    ) {
        val segW = maxWidth / items.size.coerceAtLeast(1)
        val segPx = with(density) { segW.toPx() }
        val slidePx by animateFloatAsState(segPx * selectedIndex, ExpressiveSpring, label = "segPx")
        LiquidDryIceCapsule(
            modifier = Modifier
                .graphicsLayer { translationX = slidePx }
                .width(segW)
                .height(34.dp),
            cornerRadius = 999.dp
        )
        Row(modifier = Modifier.fillMaxWidth().height(34.dp), verticalAlignment = Alignment.CenterVertically) {
            items.forEachIndexed { idx, label ->
                val sel = idx == selectedIndex
                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier.weight(1f).fillMaxHeight().clip(RoundedCornerShape(999.dp)).clickable { if (idx != selectedIndex) view.hapticTick(); onSelect(idx) }
                ) {
                    Text(label, fontSize = 11.sp, fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal, color = if (sel) pal.inkPrimary else pal.inkMuted, maxLines = 1)
                }
            }
        }
    }
}

@Composable
internal fun LegendDot(label: String, color: Color) {
    val pal = LocalExyPalette.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
        Box(modifier = Modifier.size(6.dp).background(color))
        Text(label, fontSize = 10.sp, color = pal.inkMuted)
    }
}

@Composable
internal fun DryIceSwitch(
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Switch(
        checked = checked,
        enabled = enabled,
        onCheckedChange = { view.hapticTick(); onCheckedChange(it) },
        colors = SwitchDefaults.colors(
            checkedThumbColor = pal.inkPrimary,
            checkedTrackColor = pal.accent,
            checkedBorderColor = pal.dryIceRimTop,
            uncheckedThumbColor = pal.inkMuted,
            uncheckedTrackColor = pal.track,
            uncheckedBorderColor = pal.rimBright
        )
    )
}

/**
 * Frosted glass action button. Disabled ([enabled] == false) dims it and blocks taps while a
 * hardware op, Auto-Sweep, Silicon DNA, or 15 s confirmation is active.
 */
@Composable
internal fun GlassMiniButton(text: String, accent: Color, enabled: Boolean = true, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minHeight = 38.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .glass(
                pal,
                14.dp,
                fill = listOf(accent.copy(alpha = 0.14f), pal.glassBottom),
                rim = Brush.linearGradient(listOf(accent.copy(alpha = 0.70f), accent.copy(alpha = 0.16f)))
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp)
    ) {
        Text(text, fontSize = 12.sp, color = accent, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** 44 dp -/+ step button for fine voltage tuning (generous touch target). */
@Composable
internal fun StepButton(symbol: String, accent: Color, enabled: Boolean = true, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(44.dp)
            .alpha(if (enabled) 1f else 0.30f)
            .glass(
                pal,
                14.dp,
                fill = listOf(accent.copy(alpha = 0.14f), pal.glassBottom),
                rim = Brush.linearGradient(listOf(accent.copy(alpha = 0.70f), accent.copy(alpha = 0.16f)))
            )
            .clickable(enabled = enabled) { view.hapticTick(); onClick() }
    ) {
        Text(symbol, fontSize = 20.sp, color = accent, fontWeight = FontWeight.Bold)
    }
}

/** Switch row with label and single status subtitle line. */
@Composable
internal fun LabeledSwitchRow(label: String, sub: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    val pal = LocalExyPalette.current
    Row(modifier = Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(modifier = Modifier.weight(1f)) {
            Text(label, fontWeight = FontWeight.SemiBold, fontSize = 13.5.sp, color = pal.inkPrimary)
            Text(sub, fontSize = 11.sp, color = pal.inkMuted)
        }
        DryIceSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
internal fun ExpandToggleRow(label: String, expanded: Boolean, onToggle: () -> Unit) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onToggle)
            .padding(vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, color = pal.inkPrimary)
        Text(if (expanded) "▲" else "▼", fontSize = 10.sp, color = pal.inkMuted)
    }
}

@Composable
internal fun SpecRow(label: String, value: String) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 11.5.sp, color = pal.inkMuted, modifier = Modifier.padding(end = 10.dp))
        Text(value, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = pal.inkPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
