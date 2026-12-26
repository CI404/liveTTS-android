package com.livetts.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import top.yukonga.miuix.kmp.theme.LocalContentColor
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme

/**
 * liveTTS 的 Miuix 主题（暗色，和鸿蒙版同一套色值）。
 *
 * 鸿蒙版的设计令牌：背景 `#0E1016`、卡片 `#161A22`、主色 `#5FD3A0`。
 * Miuix 没有 `keyColor` 入口，等价做法是 [darkColorScheme] 的 `primary`；
 * 这里把所有会和主色/背景/卡片一起出现的槽位都对齐到同一套色值，
 * 而不是只改 primary（否则开关、按钮、分组卡片会各自回到 Miuix 默认蓝）。
 */
internal object LivettsPalette {
    val background = Color(0xFF0E1016)
    val card = Color(0xFF161A22)
    val cardHigh = Color(0xFF1C212B)
    val cardHighest = Color(0xFF222836)
    val primary = Color(0xFF5FD3A0)
    val onPrimary = Color(0xFF08160F)
    val text = Color(0xFFE8ECF1)
    val textSecondary = Color(0xFFC3CAD6)
    val textDim = Color(0xFFAAB5C6)
    val textFaint = Color(0xFF9BA8BC)
    val error = Color(0xFFFF6B6B)
    val outline = Color(0xFF272D38)
    val divider = Color(0xFF232936)
    // Miuix Button/TextButton 的默认底色取 secondaryVariant，不是 primary。
    val pill = Color(0xFF1F2630)
    val pillDisabled = Color(0xFF191E26)
}

internal val livettsDarkColors: Colors = darkColorScheme(
    primary = LivettsPalette.primary,
    onPrimary = LivettsPalette.onPrimary,
    primaryVariant = Color(0xFF4CC493),
    onPrimaryVariant = Color(0xFF0E2B20),
    primaryContainer = Color(0xFF2E7F63),
    onPrimaryContainer = Color(0xFFFFFFFF),
    error = LivettsPalette.error,
    onError = Color(0xFF2A0A0A),
    errorContainer = Color(0xFF2A1418),
    onErrorContainer = Color(0xFFFFDADA),

    disabledPrimary = Color(0xFF243B31),
    disabledOnPrimary = Color(0xFF7C8A83),
    disabledPrimaryButton = Color(0xFF243B31),
    disabledOnPrimaryButton = Color(0xFF7C8A83),
    disabledPrimarySlider = Color(0xFF243B31),

    secondary = Color(0xFF2A323F),
    onSecondary = LivettsPalette.text,
    secondaryVariant = LivettsPalette.pill,
    onSecondaryVariant = LivettsPalette.text,
    disabledSecondary = Color(0xFF232A35),
    disabledOnSecondary = Color(0xFF5E6673),
    disabledSecondaryVariant = LivettsPalette.pillDisabled,
    disabledOnSecondaryVariant = Color(0xFF5E6673),
    secondaryContainer = Color(0xFF1F2630),
    onSecondaryContainer = LivettsPalette.textDim,
    secondaryContainerVariant = Color(0xFF232B37),
    onSecondaryContainerVariant = LivettsPalette.textDim,

    tertiaryContainer = Color(0xFF1B2A22),
    onTertiaryContainer = LivettsPalette.primary,
    tertiaryContainerVariant = Color(0xFF232B37),

    background = LivettsPalette.background,
    onBackground = LivettsPalette.text,
    onBackgroundVariant = LivettsPalette.textDim,

    surface = LivettsPalette.background,
    onSurface = LivettsPalette.text,
    surfaceVariant = LivettsPalette.card,
    onSurfaceSecondary = LivettsPalette.textSecondary,
    onSurfaceVariantSummary = LivettsPalette.textDim,
    onSurfaceVariantActions = LivettsPalette.textFaint,
    disabledOnSurface = Color(0xFF5E6673),

    surfaceContainer = LivettsPalette.card,
    onSurfaceContainer = LivettsPalette.text,
    onSurfaceContainerVariant = LivettsPalette.textDim,
    surfaceContainerHigh = LivettsPalette.cardHigh,
    onSurfaceContainerHigh = LivettsPalette.text,
    surfaceContainerHighest = LivettsPalette.cardHighest,
    onSurfaceContainerHighest = LivettsPalette.text,

    outline = LivettsPalette.outline,
    dividerLine = LivettsPalette.divider,
)

@Composable
internal fun LivettsTheme(content: @Composable () -> Unit) {
    MiuixTheme(colors = livettsDarkColors) {
        // Miuix defaults to black outside components that supply a content color.
        CompositionLocalProvider(LocalContentColor provides MiuixTheme.colorScheme.onBackground) {
            content()
        }
    }
}
