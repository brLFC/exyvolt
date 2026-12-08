package com.exyvolt.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * Single theme: Titanium Cobalt. Frosted translucent glass over a dark canvas with blue, cyan,
 * and violet ambient light pools; Exynos cobalt blue highlights active states.
 */
@Immutable
data class ExyPalette(
    val bgTop: Color,
    val bgMid: Color,
    val bgBot: Color,
    val surfaceCore: Color,
    val glassTop: Color,
    val glassBottom: Color,
    val glassActiveTop: Color,
    val glassActiveBottom: Color,
    val rimBright: Color,
    val rimSoft: Color,
    val rimActive: Color,
    val accent: Color,
    val accent2: Color,
    val warn: Color,
    val danger: Color,
    val inkPrimary: Color,
    val inkMuted: Color,
    val inkDim: Color,
    val dockTop: Color,
    val dockBottom: Color,
    val dryIceTop: Color,
    val dryIceMid: Color,
    val dryIceBottom: Color,
    val dryIceRimTop: Color,
    val dryIceRimBottom: Color,
    val popoverBg: Color,
    val popoverInk: Color,
    val track: Color,
    val trace: Color,
    val aura1: Color,
    val aura2: Color,
    /** Third background ambient glow (cool violet), bottom-left. */
    val aura3: Color,
    /** Diffuse top glare across the upper half of glass surfaces. */
    val glassGlare: Color,
    /** Thin specular sheen just below the top glass rim. */
    val glassSheen: Color
)

val TitaniumCobaltPalette = ExyPalette(
    bgTop = Color(0xFF101520),
    bgMid = Color(0xFF080A10),
    bgBot = Color(0xFF0E121B),
    surfaceCore = Color(0xFF10141E),
    glassTop = Color(0x24DCEBFF),         // frosted ice glass (~14% top tint, backdrop shows through)
    glassBottom = Color(0x8F0B0F18),
    glassActiveTop = Color(0x3D2E9BFF),   // highlighted Exynos blue glass
    glassActiveBottom = Color(0x9C0B1322),
    rimBright = Color(0x5CE8F2FF),        // ice-silver outer rim
    rimSoft = Color(0x14E2ECFA),
    rimActive = Color(0xC238BDF8),        // active glacial-blue rim
    accent = Color(0xFF2196F3),           // primary Exynos cobalt blue
    accent2 = Color(0xFF7DD3FC),          // luminous dry-ice cyan
    warn = Color(0xFFFBBF24),
    danger = Color(0xFFFB7185),
    inkPrimary = Color(0xFFF5F9FF),
    inkMuted = Color(0xFF9AA8BC),
    inkDim = Color(0xFF637186),
    dockTop = Color(0xB8151A25),
    dockBottom = Color(0xD60A0D14),
    // Liquid Glass / Dry-Ice active capsule
    dryIceTop = Color(0x52E0F2FE),        // icy blue-white top reflection
    dryIceMid = Color(0x2838BDF8),        // translucent cyan mist
    dryIceBottom = Color(0x1C1D8CF8),     // deep blue base
    dryIceRimTop = Color(0xC4E8F6FF),     // specular top rim highlight
    dryIceRimBottom = Color(0x4738BDF8),
    popoverBg = Color(0xF50F141F),
    popoverInk = Color(0xFFF5F9FF),
    track = Color(0x20E2ECFA),
    trace = Color(0x152196F3),
    aura1 = Color(0x401D8CF8),
    aura2 = Color(0x2E38BDF8),
    aura3 = Color(0x2E7C5CFF),
    glassGlare = Color(0x0FFFFFFF),
    glassSheen = Color(0x52FFFFFF)
)

val LocalExyPalette = staticCompositionLocalOf { TitaniumCobaltPalette }

private val TitaniumCobaltScheme = darkColorScheme(
    primary = TitaniumCobaltPalette.accent,
    secondary = TitaniumCobaltPalette.accent2,
    tertiary = TitaniumCobaltPalette.warn,
    background = TitaniumCobaltPalette.bgMid,
    onBackground = TitaniumCobaltPalette.inkPrimary,
    surface = TitaniumCobaltPalette.surfaceCore,
    onSurface = TitaniumCobaltPalette.inkPrimary,
    error = TitaniumCobaltPalette.danger
)

@Composable
fun ExyVoltTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalExyPalette provides TitaniumCobaltPalette) {
        MaterialTheme(
            colorScheme = TitaniumCobaltScheme,
            content = content
        )
    }
}
