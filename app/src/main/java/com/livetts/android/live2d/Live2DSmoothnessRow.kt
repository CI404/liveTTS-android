package com.livetts.android.live2d

import com.livetts.android.ui.LivettsPalette

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 「设置页 / 动画流畅度」选项（60 / 45 / 30fps）。
 *
 * 设置页在 `MainActivity.kt`（lead 负责），所以这里只提供一个可以整块放进设置页的 Composable：
 *
 * ```kotlin
 * // SettingsScreen 里加一行即可
 * Live2DSmoothnessRow()
 * ```
 *
 * 选择会写进 SharedPreferences（[Live2DRenderSettings]），正在显示的 Live2D WebView 会
 * 通过 `fpsState` 立刻切帧率，不用重建页面。默认 60fps；生成回复期间由编排层调
 * `setRenderPaused(true)` 完全暂停，跟这个设置无关。
 */
@Composable
fun Live2DSmoothnessRow(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val fps by Live2DRenderSettings.fpsState

    LaunchedEffect(Unit) { Live2DRenderSettings.load(context) }

    Column(modifier = modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Text(
            text = "动画流畅度",
            color = Color(0xFFE8ECF1),
            fontSize = 15.sp,
        )
        Text(
            text = "待机与说话时 $fps fps；生成回复期间降到 20 fps（人物继续动，同时给推理让出 CPU）",
            color = LivettsPalette.textDim,
            fontSize = 12.sp,
            modifier = Modifier.padding(top = 2.dp, bottom = 2.dp),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            Live2DRenderSettings.CHOICES.forEach { (value, label) ->
                TextButton(onClick = { Live2DRenderSettings.set(context, value) }) {
                    Text(
                        text = if (fps == value) "● $label" else label,
                        fontSize = 13.sp,
                        color = if (fps == value) Color(0xFF5FD3A0) else Color(0xFFC3CAD6),
                    )
                }
            }
        }
    }
}
