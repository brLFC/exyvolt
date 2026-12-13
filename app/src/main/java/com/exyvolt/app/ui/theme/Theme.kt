package com.exyvolt.app.ui.theme

import androidx.compose.foundation.shape.CutCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.exyvolt.app.core.InstrumentFinish

@Immutable
class ExyPalette(finish: InstrumentFinish) {
    val bgMid = Color(finish.base)
    val surfaceCore = Color(finish.paper)
    val inkPrimary = Color(finish.ink)
    val inkMuted = Color(finish.muted)
    val inkDim = inkMuted
    val accent = Color(finish.red)
    val accent2 = inkPrimary
    val warn = Color(finish.amber)
    val danger = accent
    val signal = Color(finish.signal)
    val rimSoft = Color(finish.rule)
    val rimBright = inkMuted
    val rimActive = accent
    val popoverBg = surfaceCore
    val popoverInk = inkPrimary
    val track = rimSoft
}

private val graphite = ExyPalette(InstrumentFinish.DARK)
private val ivory = ExyPalette(InstrumentFinish.LIGHT)
val LocalExyPalette = staticCompositionLocalOf { graphite }
private val square = CutCornerShape(0.dp)
private val shapes = Shapes(square, square, square, square, square)

@Composable
fun ExyVoltTheme(finish: InstrumentFinish, content: @Composable () -> Unit) {
    val dark = finish == InstrumentFinish.DARK
    val p = if (dark) graphite else ivory
    val scheme = remember(dark) {
        (if (dark) darkColorScheme() else lightColorScheme()).copy(
            primary = p.accent, onPrimary = p.surfaceCore, secondary = p.inkPrimary,
            onSecondary = p.bgMid, tertiary = p.signal, background = p.bgMid,
            onBackground = p.inkPrimary, surface = p.surfaceCore, onSurface = p.inkPrimary,
            surfaceVariant = p.bgMid, onSurfaceVariant = p.inkMuted, outline = p.rimBright,
            error = p.danger, surfaceTint = Color.Transparent, surfaceContainerHigh = p.surfaceCore
        )
    }
    CompositionLocalProvider(LocalExyPalette provides p) {
        MaterialTheme(colorScheme = scheme, shapes = shapes, content = content)
    }
}
