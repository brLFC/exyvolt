package com.exyvolt.app.ui

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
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
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoGraph
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WarningAmber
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.exyvolt.app.BuildConfig
import com.exyvolt.app.R
import com.exyvolt.app.core.ChipProfiles
import com.exyvolt.app.ui.theme.LocalExyPalette
import kotlinx.coroutines.delay

@Composable
internal fun FrozenPixelBackdrop(
    gpuTempC: Double? = null,
    gpuCurKhz: Int = 0
) {
    val pal = LocalExyPalette.current
    val temp = (gpuTempC ?: 34.0).toFloat()
    val heatFrac = ((temp - 40f) / 38f).coerceIn(0f, 1f)
    val loadFrac = (gpuCurKhz.toFloat() / ChipProfiles.current.gpuMaxKhz).coerceIn(0f, 1f)
    val animHeat by animateFloatAsState(heatFrac, ExpressiveSpring, label = "hudHeat")
    val animLoad by animateFloatAsState(loadFrac, ExpressiveSpring, label = "hudLoad")

    // Top glow warms up with GPU temperature: blue -> amber -> pink.
    val liveAura1 = if (animHeat < 0.55f) {
        lerp(pal.aura1, Color(0x3CF59E0B), animHeat / 0.55f)
    } else {
        lerp(Color(0x3CF59E0B), Color(0x42FB7185), (animHeat - 0.55f) / 0.45f)
    }

    // No continuous animation: the backdrop only updates with telemetry (the app measures power, so avoid wasting it).
    Canvas(modifier = Modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        if (w <= 0f || h <= 0f) return@Canvas
        fun aura(color: Color, center: Offset, radius: Float) {
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(color, color.copy(alpha = color.alpha * 0.25f), Color.Transparent),
                    center = center,
                    radius = radius
                ),
                radius = radius,
                center = center
            )
        }

        drawRect(brush = Brush.verticalGradient(listOf(pal.bgTop, pal.bgMid, pal.bgBot)))
        // Ambient light spots behind the glass: translucent cards pick up their tint from these.
        aura(liveAura1, Offset(w * 0.16f, h * 0.08f), w * (0.90f + 0.10f * animLoad))
        aura(pal.aura2, Offset(w * 0.94f, h * 0.46f), w * 0.80f)
        aura(pal.aura3, Offset(w * 0.06f, h * 0.88f), w * 0.85f)
        // Top-right cyan glow: brightens with GPU load.
        aura(pal.accent2.copy(alpha = 0.05f + 0.10f * animLoad), Offset(w * 0.86f, h * 0.10f), w * 0.55f)
    }
}

@Composable
internal fun PixelGlacierGlyph(
    modifier: Modifier = Modifier.size(22.dp),
    tint: Color = LocalExyPalette.current.accent,
    centerTint: Color = LocalExyPalette.current.accent2
) {
    val pattern = remember {
        intArrayOf(
            1, 0, 1, 0, 1,
            0, 1, 0, 1, 0,
            1, 0, 2, 0, 1,
            0, 1, 0, 1, 0,
            1, 0, 1, 0, 1
        )
    }
    Canvas(modifier = modifier) {
        val gap = 1.2.dp.toPx()
        val cell = (size.minDimension - gap * 4f) / 5f
        for (r in 0 until 5) {
            for (c in 0 until 5) {
                val v = pattern[r * 5 + c]
                if (v > 0) {
                    drawRect(
                        color = if (v == 2) centerTint else tint,
                        topLeft = Offset(c * (cell + gap), r * (cell + gap)),
                        size = Size(cell, cell)
                    )
                }
            }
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
        val count = (size.width / step).toInt().coerceAtLeast(8)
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
        val count = (size.width / step).toInt().coerceAtLeast(8)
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

/**
 * Full-screen "Dry Ice" modal overlay rendered in its own window layer so the backdrop covers the
 * entire screen (header, tabs, margins, and floating dock) without clipping to the active tab pane.
 */
@Composable
internal fun DryIceMorphOverlay(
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
                .background(Color(0xCC04070E))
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
                        .clip(RoundedCornerShape(24.dp))
                        .background(Brush.verticalGradient(listOf(Color(0xFA121C2E), Color(0xFC090D16))))
                        .border(1.2.dp, Brush.linearGradient(listOf(pal.dryIceRimTop, pal.dryIceRimBottom)), RoundedCornerShape(24.dp))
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
                                Text(subtitle, fontSize = 11.sp, color = pal.inkMuted, maxLines = 1)
                            }
                        }
                        IconButton(onClick = onDismiss, modifier = Modifier.size(32.dp)) {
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
        enter = fadeIn(tween(140)) + expandVertically(spring(dampingRatio = 0.78f, stiffness = 460f)),
        exit = fadeOut(tween(110)) + shrinkVertically(tween(130))
    ) {
        Column(modifier = Modifier.fillMaxWidth().padding(top = 7.dp)) {
            Canvas(modifier = Modifier.padding(start = 14.dp).size(width = 12.dp, height = 6.dp)) {
                val p = Path().apply {
                    moveTo(0f, size.height)
                    lineTo(size.width * 0.5f, 0f)
                    lineTo(size.width, size.height)
                    close()
                }
                drawPath(p, color = pal.popoverBg)
                drawLine(pal.rimActive, Offset(0f, size.height), Offset(size.width * 0.5f, 0f), strokeWidth = 1.dp.toPx())
                drawLine(pal.rimActive, Offset(size.width * 0.5f, 0f), Offset(size.width, size.height), strokeWidth = 1.dp.toPx())
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(15.dp))
                    .background(pal.popoverBg)
                    .border(1.dp, pal.rimActive, RoundedCornerShape(15.dp))
                    .padding(horizontal = 12.dp, vertical = 10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Box(modifier = Modifier.size(5.dp).background(pal.accent2))
                        Text(tag, fontFamily = FontFamily.Monospace, fontSize = 10.5.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.3.sp, color = pal.accent)
                    }
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close),
                        tint = pal.popoverInk.copy(alpha = 0.7f),
                        modifier = Modifier.size(16.dp).clip(CircleShape).clickable(onClick = onClose)
                    )
                }
                Spacer(Modifier.height(5.dp))
                Text(explanation, fontSize = 11.5.sp, lineHeight = 16.5.sp, color = pal.popoverInk.copy(alpha = 0.92f))
            }
        }
    }
}

/** Info "i" chip that opens a card's explanation. [warning] switches to an alert icon (used only for real risk). */
@Composable
internal fun InfoChip(
    expanded: Boolean,
    warning: Boolean = false,
    onClick: () -> Unit
) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val scale by animateFloatAsState(if (expanded) 1.12f else 1f, ExpressiveSpring, label = "wScale")
    val rot by animateFloatAsState(if (expanded) -8f else 0f, ExpressiveSpring, label = "wRot")
    // 32 dp touch target around the 25 dp visual chip.
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier
            .size(32.dp)
            .clip(CircleShape)
            .clickable { view.hapticTick(); onClick() }
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .graphicsLayer { scaleX = scale; scaleY = scale; rotationZ = rot }
                .size(25.dp)
                .glass(
                    pal,
                    9.dp,
                    fill = if (expanded) listOf(pal.dryIceTop, pal.dryIceBottom) else null,
                    rim = if (expanded) Brush.linearGradient(listOf(pal.dryIceRimTop, pal.dryIceRimBottom)) else null
                )
        ) {
            Icon(
                imageVector = if (warning) Icons.Outlined.WarningAmber else Icons.Outlined.Info,
                contentDescription = stringResource(if (expanded) R.string.cd_close_info else R.string.cd_open_info),
                tint = when {
                    warning -> pal.warn
                    expanded -> pal.accent2
                    else -> pal.accent
                },
                modifier = Modifier.size(15.dp)
            )
        }
    }
}

@Composable
internal fun FrostedSurface(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = 20.dp,
    highlighted: Boolean = false,
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val pal = LocalExyPalette.current
    val baseModifier = modifier
        .glass(pal, cornerRadius, highlighted = highlighted)
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)

    Column(modifier = baseModifier.padding(14.dp), content = content)
}

@Composable
internal fun FrostedHeaderBar(
    title: String,
    showStage: Boolean,
    rootAvailable: Boolean,
    inSettings: Boolean,
    onToggleSettings: () -> Unit,
    editing: Boolean? = null,
    onToggleEdit: () -> Unit = {}
) {
    val pal = LocalExyPalette.current
    val rot by animateFloatAsState(if (inSettings) 90f else 0f, ExpressiveSpring, label = "cfgRot")
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            PixelGlacierGlyph(
                modifier = Modifier.size(23.dp),
                tint = if (rootAvailable) pal.accent else pal.danger,
                centerTint = pal.accent2
            )
            AnimatedContent(
                targetState = title,
                transitionSpec = { fadeIn(tween(120)) togetherWith fadeOut(tween(90)) },
                label = "headerTitle"
            ) { text ->
                Text(
                    text = text,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 2.4.sp,
                    fontSize = 15.sp,
                    color = pal.inkPrimary
                )
            }
            // Pre-release badge: hides automatically once versionName no longer carries an alpha/beta suffix.
            val stage = BuildConfig.VERSION_NAME.substringAfter('-', "").uppercase()
            if (showStage && stage.isNotEmpty()) {
                Text(
                    text = stage,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp,
                    fontSize = 10.sp,
                    color = pal.warn,
                    modifier = Modifier
                        .clip(RoundedCornerShape(6.dp))
                        .border(1.dp, pal.warn.copy(alpha = 0.55f), RoundedCornerShape(6.dp))
                        .padding(horizontal = 6.dp, vertical = 1.dp)
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // Dashboard: pencil icon to choose and reorder cards (turns into a checkmark while editing).
            if (editing != null) {
                IconButton(
                    onClick = onToggleEdit,
                    modifier = Modifier
                        .size(40.dp)
                        .glass(
                            pal,
                            20.dp,
                            fill = if (editing) listOf(pal.dryIceTop, pal.dryIceBottom) else null,
                            rim = if (editing) Brush.linearGradient(listOf(pal.dryIceRimTop, pal.dryIceRimBottom)) else null
                        )
                ) {
                    Icon(
                        imageVector = if (editing) Icons.Outlined.Check else Icons.Outlined.Edit,
                        contentDescription = stringResource(if (editing) R.string.cd_done_dash_edit else R.string.cd_edit_dash),
                        tint = pal.accent2,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
            IconButton(
                onClick = onToggleSettings,
                modifier = Modifier
                    .size(40.dp)
                    .glass(
                        pal,
                        20.dp,
                        fill = if (inSettings) listOf(pal.dryIceTop, pal.dryIceBottom) else null,
                        rim = if (inSettings) Brush.linearGradient(listOf(pal.dryIceRimTop, pal.dryIceRimBottom)) else null
                    )
            ) {
                Icon(
                    imageVector = if (inSettings) Icons.Outlined.Close else Icons.Outlined.Settings,
                    contentDescription = stringResource(R.string.cd_settings),
                    tint = pal.accent2,
                    modifier = Modifier.size(19.dp).graphicsLayer { rotationZ = rot }
                )
            }
        }
    }
}

@Composable
internal fun FrostedToast(text: String, accent: Color, onDismiss: () -> Unit) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glass(
                pal,
                14.dp,
                fill = listOf(accent.copy(alpha = 0.20f), accent.copy(alpha = 0.07f)),
                rim = Brush.linearGradient(listOf(accent.copy(alpha = 0.65f), accent.copy(alpha = 0.20f)))
            )
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text, color = accent, fontSize = 12.sp, modifier = Modifier.weight(1f))
        TextButton(onClick = onDismiss, contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)) {
            Text(stringResource(R.string.action_ok), color = accent, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/**
 * Success confirmation: floating blue toast above the dock that auto-dismisses after 2.5 s
 * (longer messages stay slightly longer). Tapping dismisses immediately.
 */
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
                .glass(
                    pal,
                    16.dp,
                    fill = listOf(pal.popoverBg, pal.popoverBg),
                    rim = Brush.linearGradient(listOf(pal.accent.copy(alpha = 0.75f), pal.accent.copy(alpha = 0.25f)))
                )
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

/** Persistent banner shown when su is denied: without root nothing works, so it must stay prominent. */
@Composable
internal fun NoRootBanner(busy: Boolean, onRetry: () -> Unit) {
    val pal = LocalExyPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .glass(
                pal,
                14.dp,
                fill = listOf(pal.warn.copy(alpha = 0.16f), pal.warn.copy(alpha = 0.05f)),
                rim = Brush.linearGradient(listOf(pal.warn.copy(alpha = 0.60f), pal.warn.copy(alpha = 0.18f)))
            )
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
        GlassMiniButton(stringResource(R.string.action_grant), pal.warn, enabled = !busy, onClick = onRetry)
    }
}

/**
 * Liquid Glass / Dry Ice capsule: top specular highlight, frosted translucency, and luminous rim.
 */
@Composable
internal fun LiquidDryIceCapsule(
    modifier: Modifier,
    cornerRadius: Dp = 22.dp
) {
    val pal = LocalExyPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    Box(
        modifier = modifier
            .clip(shape)
            .background(
                Brush.verticalGradient(
                    0.0f to pal.dryIceTop,
                    0.42f to pal.dryIceMid,
                    1.0f to pal.dryIceBottom
                )
            )
            .border(
                width = 1.2.dp,
                brush = Brush.linearGradient(
                    colors = listOf(pal.dryIceRimTop, pal.dryIceRimBottom, pal.dryIceRimTop.copy(alpha = 0.55f))
                ),
                shape = shape
            )
            .drawWithContent {
                drawContent()
                // Thin top specular highlight in frosted liquid-glass style
                val inset = 12.dp.toPx()
                drawLine(
                    brush = Brush.horizontalGradient(
                        listOf(Color.Transparent, Color(0xA6FFFFFF), Color.Transparent)
                    ),
                    start = Offset(inset, 2.dp.toPx()),
                    end = Offset(size.width - inset, 2.dp.toPx()),
                    strokeWidth = 1.2.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
    )
}

/**
 * Floating frosted-glass dock: icons only (22 dp) centered in each slot; the active tab name
 * is shown in the header bar.
 */
@Composable
internal fun FloatingGlassDock(selected: MainTab, onSelect: (MainTab) -> Unit, busyTab: MainTab? = null) {
    val pal = LocalExyPalette.current
    val view = LocalView.current
    val density = LocalDensity.current
    // Matches MainTab enum order: the capsule slides by ordinal.
    val entries = remember {
        listOf(
            MainTab.DASHBOARD to Icons.Outlined.GridView,
            MainTab.SWEEP to Icons.Outlined.AutoGraph,
            MainTab.DIAGNOSTICS to Icons.Outlined.GraphicEq,
            MainTab.SYSTEM to Icons.Outlined.Memory
        )
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxWidth()
            .glass(
                pal,
                30.dp,
                fill = listOf(pal.dockTop, pal.dockBottom),
                rim = Brush.verticalGradient(listOf(pal.rimBright, pal.rimSoft))
            )
            .padding(horizontal = 7.dp, vertical = 6.dp)
    ) {
        val slotWidth = maxWidth / entries.size
        val slotPx = with(density) { slotWidth.toPx() }
        val pillX by animateFloatAsState(
            targetValue = slotPx * selected.ordinal,
            animationSpec = ExpressiveSpring,
            label = "dockSlidePx"
        )

        // Roomy Liquid Glass / Dry Ice capsule gliding on the GPU at 120 Hz
        LiquidDryIceCapsule(
            modifier = Modifier
                .graphicsLayer { translationX = pillX }
                .width(slotWidth)
                .height(48.dp)
                .padding(horizontal = 3.dp),
            cornerRadius = 20.dp
        )

        // Icons only, centered: tab name is displayed in the header.
        Row(
            modifier = Modifier.fillMaxWidth().height(48.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            entries.forEach { (tab, icon) ->
                val isSel = selected == tab
                val icoScale by animateFloatAsState(if (isSel) 1.1f else 1.0f, ExpressiveSpring, label = "dScale")

                Box(
                    contentAlignment = Alignment.Center,
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(20.dp))
                        .clickable { if (selected != tab) view.hapticTick(); onSelect(tab) }
                ) {
                    Box {
                        Icon(
                            imageVector = icon,
                            contentDescription = stringResource(tab.labelRes),
                            tint = if (isSel) pal.inkPrimary else pal.inkMuted,
                            modifier = Modifier
                                .size(22.dp)
                                .graphicsLayer {
                                    scaleX = icoScale
                                    scaleY = icoScale
                                }
                        )
                        // Active test running in this tab: pulsing dot visible from any other tab.
                        if (tab == busyTab) {
                            val pulse = rememberInfiniteTransition(label = "dockBusy")
                            val busyAlpha by pulse.animateFloat(
                                initialValue = 0.35f,
                                targetValue = 1f,
                                animationSpec = infiniteRepeatable(tween(650, easing = LinearEasing), RepeatMode.Reverse),
                                label = "dockBusyAlpha"
                            )
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .offset(x = 5.dp, y = (-3).dp)
                                    .size(7.dp)
                                    .graphicsLayer { alpha = busyAlpha }
                                    .clip(CircleShape)
                                    .background(pal.accent2)
                            )
                        }
                    }
                }
            }
        }
    }
}
