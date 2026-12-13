package com.exyvolt.app.ui

import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.foundation.border
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.exyvolt.app.ui.theme.LocalExyPalette

internal val ExpressiveSpring = spring<Float>(dampingRatio = 0.86f, stiffness = 920f)
internal fun View.hapticTick() {
    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
}

internal fun View.hapticConfirm() {
    performHapticFeedback(HapticFeedbackConstants.CONFIRM)
}

@Composable
internal fun Readout(
    label: String,
    value: String,
    sub: String,
    accent: Color,
    modifier: Modifier,
    onClick: () -> Unit
) {
    val pal = LocalExyPalette.current
    Panel(modifier = modifier, onClick = onClick) {
        Text(label, style = CardTitleStyle, color = accent)
        Spacer(Modifier.height(4.dp))
        Text(value, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, fontSize = 21.sp, color = pal.inkPrimary)
        Spacer(Modifier.height(2.dp))
        Text(sub, fontSize = 11.sp, color = pal.inkMuted, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
internal fun SegmentSelector(
    items: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp).height(IntrinsicSize.Min).selectableGroup().background(pal.rimSoft), horizontalArrangement = Arrangement.spacedBy(1.dp)) {
        items.forEachIndexed { index, label ->
            val selected = index == selectedIndex
            Box(Modifier.weight(1f).fillMaxHeight()
                .background(if (selected) pal.inkPrimary else pal.surfaceCore)
                .selectable(selected, role = Role.Tab, onClick = {
                    if (!selected) {
                        view.hapticTick()
                        onSelect(index)
                    }
                }).padding(5.dp), contentAlignment = Alignment.Center) {
                Text(label, fontSize = 13.sp, textAlign = TextAlign.Center, fontWeight = FontWeight.SemiBold,
                    color = if (selected) pal.surfaceCore else pal.inkPrimary)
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
internal fun InstrumentSwitch(
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Box(Modifier.size(50.dp, 48.dp).alpha(if (enabled) 1f else .4f)
        .toggleable(checked, enabled = enabled, role = Role.Switch) {
            view.hapticTick()
            onCheckedChange(it)
        }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(44.dp, 23.dp).background(if (checked) pal.accent else pal.inkMuted)
            .padding(3.dp), contentAlignment = if (checked) Alignment.CenterEnd else Alignment.CenterStart) {
            Box(Modifier.size(17.dp).background(pal.surfaceCore))
        }
    }
}

@Composable
internal fun PanelButton(text: String, accent: Color, enabled: Boolean = true, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .defaultMinSize(minHeight = 48.dp)
            .alpha(if (enabled) 1f else 0.38f)
            .background(pal.surfaceCore)
            .border(1.dp, accent)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 8.dp)
    ) {
        Text(text, fontSize = 13.sp, color = accent, fontWeight = FontWeight.SemiBold, textAlign = androidx.compose.ui.text.style.TextAlign.Center)
    }
}

/** 48 dp -/+ step button for fine voltage tuning (generous touch target). */
@Composable
internal fun StepButton(symbol: String, accent: Color, enabled: Boolean = true, onClick: () -> Unit) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(48.dp)
            .alpha(if (enabled) 1f else 0.30f)
            .background(pal.surfaceCore)
            .border(1.dp, accent)
            .clickable(enabled = enabled, role = Role.Button) { view.hapticTick(); onClick() }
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
            Text(sub, fontSize = 13.sp, lineHeight = 18.sp, color = pal.inkMuted)
        }
        InstrumentSwitch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
internal fun ExpandToggleRow(label: String, expanded: Boolean, onToggle: () -> Unit) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(androidx.compose.ui.graphics.RectangleShape)
            .clickable(role = Role.Button, onClick = onToggle)
            .defaultMinSize(minHeight = 48.dp)
            .padding(vertical = 9.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, modifier = Modifier.weight(1f), fontSize = 14.sp, fontWeight = FontWeight.Medium, color = pal.inkPrimary)
        Text(if (expanded) "−" else "+", fontSize = 18.sp, color = pal.inkMuted)
    }
}

@Composable
internal fun SpecRow(label: String, value: String) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(label, fontSize = 11.5.sp, color = pal.inkMuted, modifier = Modifier.weight(1f).padding(end = 10.dp))
        Text(value, modifier = Modifier.weight(1.2f), textAlign = androidx.compose.ui.text.style.TextAlign.End, fontFamily = FontFamily.Monospace, fontSize = 11.sp, fontWeight = FontWeight.Medium, color = pal.inkPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
