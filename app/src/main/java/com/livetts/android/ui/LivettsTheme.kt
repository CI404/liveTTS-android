package com.livetts.android.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.LocalContentColor as MaterialLocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme as materialDarkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.LocalContentColor
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.darkColorScheme

/**
 * liveTTS 的 Miuix 主题（暗色，和鸿蒙版同一套色值）。
 *
 * 鸿蒙版的设计令牌：背景 `#0E1016`、卡片 `#161A22`、主色 `#5FD3A0`。
 * Miuix 没有 `keyColor` 入口，等价做法是 [darkColorScheme] 的 `primary`；
 * 这里把所有会和主色/背景/卡片一起出现的槽位都对齐到同一套色值，
 * 而不是只改 primary（否则开关、按钮、分组卡片会各自回到 Miuix 默认蓝）。
 *
 * 对比度（WCAG 2.x 相对亮度）由 `UiContrastTest` 固定为回归测试：
 * 正文/说明/按钮/禁用态在下列所有深色表面上都 >= 4.5:1；非文字描边 >= 3:1。
 */
internal object LivettsPalette {
    // ---- 背景层级 ----
    val background = Color(0xFF0E1016)
    val card = Color(0xFF161A22)
    val cardHigh = Color(0xFF1C212B)
    val cardHighest = Color(0xFF222836)

    // ---- 主色 ----
    val primary = Color(0xFF5FD3A0)
    val onPrimary = Color(0xFF08160F)
    val primaryVariant = Color(0xFF4CC493)
    val onPrimaryVariant = Color(0xFF0E2B20)
    val primaryContainer = Color(0xFF2E7F63)
    val onPrimaryContainer = Color(0xFFFFFFFF)
    val tertiaryContainer = Color(0xFF1B2A22)

    // ---- 文字 ----
    val text = Color(0xFFE8ECF1)
    val textSecondary = Color(0xFFC3CAD6)
    val textDim = Color(0xFFAAB5C6)
    val textFaint = Color(0xFF9BA8BC)

    // ---- 状态 ----
    val error = Color(0xFFFF6B6B)
    val onError = Color(0xFF2A0A0A)
    val errorContainer = Color(0xFF2A1418)
    val onErrorContainer = Color(0xFFFFDADA)

    // ---- 表面/控件 ----
    val secondary = Color(0xFF2A323F)
    val secondaryContainerVariant = Color(0xFF232B37)
    val disabledPrimary = Color(0xFF243B31)
    val disabledPrimaryButton = Color(0xFF243B31)
    val disabledOnPrimaryButton = Color(0xFF93A89C)
    val disabledSecondary = Color(0xFF232A35)
    val disabledOnSecondary = Color(0xFF8B95A5)
    // Miuix Button/TextButton 的默认底色取 secondaryVariant，不是 primary。
    val pill = Color(0xFF1F2630)
    val pillDisabled = Color(0xFF191E26)
    // 禁用态文字：在 background/card/cardHigh/cardHighest/pill 以及 Miuix 的
    // secondary(#2A323F) 与 disabledPrimary(#243B31) 上都 >= 4.5:1
    // （RC02 的 #8B95A5 在后两者上只有 4.27 / 3.98）。
    val textDisabled = Color(0xFF9BA5B5)

    // ---- 线 ----
    val outline = Color(0xFF272D38)
    val divider = Color(0xFF232936)
    // 输入框/描边等「非文字 UI」需要 >= 3:1 才看得见。Miuix 的 outline(#272D38)
    // 是分割线色，在卡片上只有 1.26:1，不能拿来当 Material 输入框边框。
    val outlineStrong = Color(0xFF76839A)

    // ---- 陪伴空间「场景卡」背景（Label/Pill 文字在其上仍 >= 4.5:1）----
    val sceneDay = Color(0xFF20334B)
    val sceneDusk = Color(0xFF352A47)
    val sceneNight = Color(0xFF193835)
}

/** Miuix 暗色主题（页面主色板）。 */
internal val livettsDarkColors: Colors = darkColorScheme(
    primary = LivettsPalette.primary,
    onPrimary = LivettsPalette.onPrimary,
    primaryVariant = LivettsPalette.primaryVariant,
    onPrimaryVariant = LivettsPalette.onPrimaryVariant,
    primaryContainer = LivettsPalette.primaryContainer,
    onPrimaryContainer = LivettsPalette.onPrimaryContainer,
    error = LivettsPalette.error,
    onError = LivettsPalette.onError,
    errorContainer = LivettsPalette.errorContainer,
    onErrorContainer = LivettsPalette.onErrorContainer,

    disabledPrimary = LivettsPalette.disabledPrimary,
    disabledOnPrimary = LivettsPalette.disabledOnPrimaryButton,
    disabledPrimaryButton = LivettsPalette.disabledPrimaryButton,
    disabledOnPrimaryButton = LivettsPalette.disabledOnPrimaryButton,
    disabledPrimarySlider = LivettsPalette.disabledPrimary,

    secondary = LivettsPalette.secondary,
    onSecondary = LivettsPalette.text,
    secondaryVariant = LivettsPalette.pill,
    onSecondaryVariant = LivettsPalette.text,
    disabledSecondary = LivettsPalette.disabledSecondary,
    disabledOnSecondary = LivettsPalette.disabledOnSecondary,
    disabledSecondaryVariant = LivettsPalette.pillDisabled,
    disabledOnSecondaryVariant = LivettsPalette.disabledOnSecondary,
    secondaryContainer = LivettsPalette.pill,
    onSecondaryContainer = LivettsPalette.textDim,
    secondaryContainerVariant = LivettsPalette.secondaryContainerVariant,
    onSecondaryContainerVariant = LivettsPalette.textDim,

    tertiaryContainer = LivettsPalette.tertiaryContainer,
    onTertiaryContainer = LivettsPalette.primary,
    tertiaryContainerVariant = LivettsPalette.secondaryContainerVariant,

    background = LivettsPalette.background,
    onBackground = LivettsPalette.text,
    onBackgroundVariant = LivettsPalette.textDim,

    surface = LivettsPalette.background,
    onSurface = LivettsPalette.text,
    surfaceVariant = LivettsPalette.card,
    onSurfaceSecondary = LivettsPalette.textSecondary,
    onSurfaceVariantSummary = LivettsPalette.textDim,
    onSurfaceVariantActions = LivettsPalette.textFaint,
    disabledOnSurface = LivettsPalette.textDisabled,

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

/**
 * Material3 色板：和 [LivettsPalette] 一一对齐。
 *
 * 为什么必须有：Miuix 的 `LocalContentColor` 与 Material3 的是两个不同的 CompositionLocal。
 * 只包 `MiuixTheme` 时，`androidx.compose.material3.Text` / `TextButton` / `AlertDialog` /
 * `OutlinedTextField` 读到的 Material3 `LocalContentColor` 仍是默认的 `Color.Black`，
 * 于是「动画流畅度」的说明文字在深色卡片上变成黑底黑字（RC02 截图 settings2.png）；
 * 未指定颜色的 TextButton 也会回到 M3 基线紫色。这里给 Material3 一套完整暗色方案，
 * 根因上消除黑字/紫按钮，而不是逐个组件补颜色。
 */
internal val livettsMaterialColors: ColorScheme = materialDarkColorScheme(
    primary = LivettsPalette.primary,
    onPrimary = LivettsPalette.onPrimary,
    primaryContainer = LivettsPalette.primaryContainer,
    onPrimaryContainer = LivettsPalette.onPrimaryContainer,
    inversePrimary = LivettsPalette.primaryVariant,
    secondary = LivettsPalette.secondary,
    onSecondary = LivettsPalette.text,
    secondaryContainer = LivettsPalette.pill,
    onSecondaryContainer = LivettsPalette.text,
    tertiary = LivettsPalette.primary,
    onTertiary = LivettsPalette.onPrimary,
    tertiaryContainer = LivettsPalette.tertiaryContainer,
    onTertiaryContainer = LivettsPalette.primary,
    background = LivettsPalette.background,
    onBackground = LivettsPalette.text,
    surface = LivettsPalette.background,
    onSurface = LivettsPalette.text,
    surfaceVariant = LivettsPalette.card,
    onSurfaceVariant = LivettsPalette.textDim,
    surfaceTint = LivettsPalette.primary,
    inverseSurface = LivettsPalette.text,
    inverseOnSurface = LivettsPalette.background,
    error = LivettsPalette.error,
    onError = LivettsPalette.onError,
    errorContainer = LivettsPalette.errorContainer,
    onErrorContainer = LivettsPalette.onErrorContainer,
    outline = LivettsPalette.outlineStrong,
    outlineVariant = LivettsPalette.divider,
    scrim = Color(0xFF000000),
    surfaceBright = LivettsPalette.cardHighest,
    surfaceDim = LivettsPalette.background,
    surfaceContainerLowest = LivettsPalette.background,
    surfaceContainerLow = LivettsPalette.card,
    surfaceContainer = LivettsPalette.card,
    surfaceContainerHigh = LivettsPalette.cardHigh,
    surfaceContainerHighest = LivettsPalette.cardHighest,
)

@Composable
internal fun LivettsTheme(content: @Composable () -> Unit) {
    MiuixTheme(colors = livettsDarkColors) {
        // 同时提供 Material3 的 MaterialTheme：Material3 组件（Text/TextButton/AlertDialog/
        // OutlinedTextField/Surface…）读的是它自己的 LocalContentColor（缺省 Color.Black）
        // 与 colorScheme。不提供的话，任何没写 color 的 Material3 Text 在深色卡片上都是黑字。
        // 注意：Material3 1.4.0 的 MaterialTheme 没有 contentColor 参数，必须在里层用
        // CompositionLocalProvider 显式提供 material3.LocalContentColor。
        MaterialTheme(colorScheme = livettsMaterialColors) {
            CompositionLocalProvider(
                MaterialLocalContentColor provides LivettsPalette.text,
                // Miuix defaults to black outside components that supply a content color.
                LocalContentColor provides MiuixTheme.colorScheme.onBackground,
            ) {
                content()
            }
        }
    }
}
