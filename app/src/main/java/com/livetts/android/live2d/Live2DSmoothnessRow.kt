package com.livetts.android.live2d

import com.livetts.android.ui.LivettsPalette

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp

/**
 * 「设置页 / 动画流畅度」选项（30 / 45 / 60 / 90 / 120 / 无上限）。
 *
 * 设置页在 `MainActivity.kt`（lead 负责），所以这里只提供一个可以整块放进设置页的 Composable：
 *
 * ```kotlin
 * // SettingsScreen 里加一行即可
 * Live2DSmoothnessRow()
 * ```
 *
 * 选择会写进 SharedPreferences（[Live2DRenderSettings]），正在显示的 Live2D / PMX 页面会
 * 通过 `fpsState` 立刻切帧率，不用重建页面。默认 60fps；「无上限」= 跟随屏幕刷新率。
 * 说话（朗读）期间始终跟随这个设置；只有「生成中且还没出声」才降到 20 fps 让推理优先。
 */
@Composable
fun Live2DSmoothnessRow(
    modifier: Modifier = Modifier,
    /** 放进已有左右内边距的卡片时传 0.dp，让标题和同卡片里的其它文字对齐。 */
    horizontalPadding: Dp = 16.dp,
) {
    val context = LocalContext.current
    val fps by Live2DRenderSettings.fpsState

    LaunchedEffect(Unit) { Live2DRenderSettings.load(context) }

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = 8.dp)) {
        Text(
            text = "动画流畅度",
            color = LivettsPalette.text,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            lineHeight = 22.sp,
        )
        Text(
            text = if (fps == Live2DRenderSettings.UNLIMITED) {
                "待机与说话时跟随屏幕刷新率（无上限）；生成回复期间（未出声）降到 20 fps 让推理优先"
            } else {
                "待机与说话时 $fps fps；生成回复期间（未出声）降到 20 fps 让推理优先"
            },
            // 说明文字必须显式给色：本组件也可能被放在没有 LivettsTheme 的预览/宿主里。
            color = LivettsPalette.textDim,
            fontSize = 12.sp,
            lineHeight = 18.sp,
            modifier = Modifier.padding(top = 2.dp, bottom = 4.dp),
        )
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalArrangement = Arrangement.spacedBy(0.dp),
        ) {
            Live2DRenderSettings.CHOICES.forEach { (value, label) ->
                val picked = fps == value
                TextButton(
                    onClick = { Live2DRenderSettings.set(context, value) },
                    colors = ButtonDefaults.textButtonColors(
                        contentColor = if (picked) LivettsPalette.primary else LivettsPalette.textSecondary,
                    ),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    modifier = Modifier.semantics {
                        selected = picked
                    },
                ) {
                    Text(
                        text = if (picked) "● $label" else label,
                        fontSize = 13.sp,
                        lineHeight = 18.sp,
                        color = if (picked) LivettsPalette.primary else LivettsPalette.textSecondary,
                    )
                }
            }
        }
    }
}
