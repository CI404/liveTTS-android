package com.livetts.android.ui

import androidx.compose.ui.graphics.Color
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * RC03 UI 对比度基线（WCAG 2.x 相对亮度），纯 JVM 单测，防止令牌回退。
 *
 * 背景：RC02 的「设置 → 角色形象 → 动画流畅度」说明文字是黑底黑字——该组件用
 * `androidx.compose.material3.Text` 且没写 color，而页面只包了 MiuixTheme，
 * Material3 的 LocalContentColor 缺省是 Color.Black（黑字 #000000 在卡片 #161A22 上
 * 只有约 1.2:1）。RC03 在 LivettsTheme 里同时提供 Material3 MaterialTheme + 显式
 * LocalContentColor，并在组件里显式给色；本测试固定令牌本身的对比度下限。
 *
 * 阈值：正文/说明/按钮/禁用态文字 >= 4.5:1；输入框边框等非文字 UI >= 3:1。
 */
class UiContrastTest {

    private fun linear(c: Float): Double {
        val v = c.toDouble()
        return if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun luminance(c: Color): Double =
        0.2126 * linear(c.red) + 0.7152 * linear(c.green) + 0.0722 * linear(c.blue)

    private fun contrast(fg: Color, bg: Color): Double {
        val a = luminance(fg)
        val b = luminance(bg)
        return (max(a, b) + 0.05) / (min(a, b) + 0.05)
    }

    private fun hex(c: Color): String = "#%02X%02X%02X".format(
        Math.round(c.red * 255f), Math.round(c.green * 255f), Math.round(c.blue * 255f),
    )

    private fun assertAA(what: String, fg: Color, bg: Color, min: Double = 4.5) {
        val r = contrast(fg, bg)
        assertTrue(
            "$what: ${hex(fg)} on ${hex(bg)} = ${"%.2f".format(r)}:1 < ${min}:1",
            r >= min,
        )
    }

    /** 页面里实际作为文字/按钮标签出现的令牌。 */
    private val textTokens: List<Pair<String, Color>> = listOf(
        "text" to LivettsPalette.text,
        "textSecondary" to LivettsPalette.textSecondary,
        "textDim" to LivettsPalette.textDim,
        "textFaint" to LivettsPalette.textFaint,
        "primary" to LivettsPalette.primary,
        "error" to LivettsPalette.error,
        "textDisabled" to LivettsPalette.textDisabled,
    )

    /** 文字实际落到的深色表面（含 Miuix 按钮底 pill、分段按钮底 secondaryContainerVariant、错误横幅底）。 */
    private val surfaces: List<Pair<String, Color>> = listOf(
        "background" to LivettsPalette.background,
        "card" to LivettsPalette.card,
        "cardHigh" to LivettsPalette.cardHigh,
        "cardHighest" to LivettsPalette.cardHighest,
        "pill" to LivettsPalette.pill,
        "pillDisabled" to LivettsPalette.pillDisabled,
        "secondary" to LivettsPalette.secondary,
        "secondaryContainerVariant" to LivettsPalette.secondaryContainerVariant,
        "tertiaryContainer" to LivettsPalette.tertiaryContainer,
        "errorContainer" to LivettsPalette.errorContainer,
    )

    @Test
    fun textAndButtonLabelsMeetWcagAAOnEverySurface() {
        for ((bn, bg) in surfaces) {
            for ((tn, fg) in textTokens) {
                assertAA("$tn on $bn", fg, bg)
            }
        }
    }

    @Test
    fun textAndDisabledTextMeetWcagAAOnDisabledPrimary() {
        // Miuix 的 disabledPrimary(#243B31) 底色：正文/说明/禁用文字都要 >= 4.5:1
        // （error 不会画在这个底色上，不参与断言）。
        assertAA("text on disabledPrimary", LivettsPalette.text, LivettsPalette.disabledPrimary)
        assertAA("textDim on disabledPrimary", LivettsPalette.textDim, LivettsPalette.disabledPrimary)
        assertAA("textFaint on disabledPrimary", LivettsPalette.textFaint, LivettsPalette.disabledPrimary)
        assertAA("primary on disabledPrimary", LivettsPalette.primary, LivettsPalette.disabledPrimary)
        assertAA("textDisabled on disabledPrimary", LivettsPalette.textDisabled, LivettsPalette.disabledPrimary)
    }

    @Test
    fun onColorsMeetWcagAA() {
        assertAA("onPrimary on primary", LivettsPalette.onPrimary, LivettsPalette.primary)
        assertAA("onPrimary on primaryVariant", LivettsPalette.onPrimary, LivettsPalette.primaryVariant)
        assertAA("onPrimaryVariant on primaryVariant", LivettsPalette.onPrimaryVariant, LivettsPalette.primaryVariant)
        assertAA("onError on error", LivettsPalette.onError, LivettsPalette.error)
        assertAA("onErrorContainer on errorContainer", LivettsPalette.onErrorContainer, LivettsPalette.errorContainer)
        assertAA("onPrimaryContainer on primaryContainer", LivettsPalette.onPrimaryContainer, LivettsPalette.primaryContainer)
        assertAA("text on pill (secondaryVariant)", LivettsPalette.text, LivettsPalette.pill)
        assertAA("primary on tertiaryContainer", LivettsPalette.primary, LivettsPalette.tertiaryContainer)
    }

    @Test
    fun disabledTokensMeetWcagAA() {
        for ((bn, bg) in surfaces) {
            assertAA("textDisabled on $bn", LivettsPalette.textDisabled, bg)
        }
        assertAA(
            "disabledOnPrimaryButton on disabledPrimaryButton",
            LivettsPalette.disabledOnPrimaryButton, LivettsPalette.disabledPrimaryButton,
        )
        assertAA(
            "disabledOnSecondary on disabledSecondary",
            LivettsPalette.disabledOnSecondary, LivettsPalette.disabledSecondary,
        )
        assertAA(
            "disabledOnSecondaryVariant on pillDisabled",
            LivettsPalette.disabledOnSecondary, LivettsPalette.pillDisabled,
        )
    }

    @Test
    fun nonTextOutlineIsVisibleOnEverySurface() {
        // 输入框/描边等非文字 UI：WCAG 1.4.11 要求 >= 3:1
        for ((bn, bg) in listOf(
            "background" to LivettsPalette.background,
            "card" to LivettsPalette.card,
            "cardHigh" to LivettsPalette.cardHigh,
            "cardHighest" to LivettsPalette.cardHighest,
        )) {
            assertAA("outlineStrong on $bn", LivettsPalette.outlineStrong, bg, min = 3.0)
        }
    }

    @Test
    fun spaceSceneCardsMeetWcagAA() {
        val scenes = listOf(
            "sceneDay" to LivettsPalette.sceneDay,
            "sceneDusk" to LivettsPalette.sceneDusk,
            "sceneNight" to LivettsPalette.sceneNight,
        )
        for ((sn, bg) in scenes) {
            assertAA("text on $sn", LivettsPalette.text, bg)
            assertAA("textSecondary on $sn", LivettsPalette.textSecondary, bg)
            assertAA("textDim on $sn", LivettsPalette.textDim, bg)
            assertAA("primary on $sn", LivettsPalette.primary, bg)
        }
    }

    /**
     * RC02 回归点：「动画流畅度」说明文字（material3.Text 无 color → Color.Black）
     * 在卡片 #161A22 上只有约 1.2:1；修复后显式用 textDim，且选中/未选中按钮文字
     * primary / textSecondary 都在卡片上 >= 4.5:1。
     */
    @Test
    fun smoothnessRowDescriptionAndChoicesMeetWcagAA() {
        val blackOnCard = contrast(Color.Black, LivettsPalette.card)
        assertTrue("Color.Black on card should document the RC02 failure, was $blackOnCard", blackOnCard < 4.5)
        assertAA("smoothness description (textDim) on card", LivettsPalette.textDim, LivettsPalette.card)
        assertAA("smoothness selected choice (primary) on card", LivettsPalette.primary, LivettsPalette.card)
        assertAA("smoothness idle choice (textSecondary) on card", LivettsPalette.textSecondary, LivettsPalette.card)
        assertAA("smoothness title (text) on card", LivettsPalette.text, LivettsPalette.card)
    }

    /**
     * 根因修复的结构性检查：Material3 色板必须与 Livetts 令牌一致，
     * 否则 Material3 组件（AlertDialog/OutlinedTextField/TextButton）会回到 M3 基线紫/黑。
     */
    @Test
    fun materialColorSchemeMirrorsLivettsPalette() {
        val m = livettsMaterialColors
        assertEquals("material onBackground", LivettsPalette.text, m.onBackground)
        assertEquals("material onSurface", LivettsPalette.text, m.onSurface)
        assertEquals("material onSurfaceVariant", LivettsPalette.textDim, m.onSurfaceVariant)
        assertEquals("material primary", LivettsPalette.primary, m.primary)
        assertEquals("material onPrimary", LivettsPalette.onPrimary, m.onPrimary)
        assertEquals("material surface", LivettsPalette.background, m.surface)
        assertEquals("material surfaceContainerHigh", LivettsPalette.cardHigh, m.surfaceContainerHigh)
        assertEquals("material surfaceContainerHighest", LivettsPalette.cardHighest, m.surfaceContainerHighest)
        assertEquals("material outline", LivettsPalette.outlineStrong, m.outline)
        assertEquals("material error", LivettsPalette.error, m.error)
        assertEquals("material onErrorContainer", LivettsPalette.onErrorContainer, m.onErrorContainer)
    }
}
