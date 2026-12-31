package com.livetts.android.live2d

import android.content.Context
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/**
 * 动画流畅度（渲染帧率）设置。
 *
 * 为什么需要：角色是待机立绘，
 *  - 待机/播放中：60fps 观感顺滑（30fps 用户实测"明显卡"）；
 *  - LLM 生成中：由编排层 `setRenderPaused(true)` 完全暂停（画面保留最后一帧），把 CPU 让给 llama；
 *  - 非角色页：同样暂停（看不见就不烧 CPU）。
 * 低端机/省电模式下用户可以降到 30fps，所以做成可配置项而不是写死。
 *
 * 持久化用 SharedPreferences（进程重启后仍生效）；[fpsState] 是 Compose 状态，
 * `Live2DView` 观察它做运行时切换（不用重建 WebView）。
 */
object Live2DRenderSettings {

    private const val PREFS = "live2d_render"
    private const val KEY_FPS = "target_fps"

    /** 默认 60fps（待机/播放都顺滑）。 */
    const val DEFAULT_FPS = 60

    /** 0 = 无上限：跟随屏幕刷新率（PIXI Ticker.maxFPS=0 / scene·PMX 帧循环不节流）。 */
    const val UNLIMITED = 0

    /** 可选项：省电 / 均衡 / 流畅 / 高刷 / 极致 / 无上限。 */
    val CHOICES: List<Pair<Int, String>> = listOf(
        30 to "省电 30fps",
        45 to "均衡 45fps",
        60 to "流畅 60fps",
        90 to "高刷 90fps",
        120 to "极致 120fps",
        UNLIMITED to "无上限",
    )

    /** 归一化用户输入：0 = 无上限；其余允许 15..240（覆盖 90/120/165 等高刷屏）。 */
    fun normalize(fps: Int): Int = if (fps <= 0) UNLIMITED else fps.coerceIn(15, 240)

    private val state = mutableStateOf(DEFAULT_FPS)

    /** 观察这个值即可在设置变化时重组（`Live2DView` 内部用它做 `setTargetFps`）。 */
    val fpsState: State<Int> get() = state

    /** 当前生效帧率（未初始化时是默认值）。 */
    val fps: Int get() = state.value

    /** 从磁盘读回用户选择；在 Activity/Composable 启动时调一次。 */
    fun load(context: Context): Int {
        val saved = normalize(prefs(context).getInt(KEY_FPS, DEFAULT_FPS))
        if (state.value != saved) state.value = saved
        return state.value
    }

    /** 写入用户选择（同时更新 Compose 状态，正在显示的 WebView 会立刻切帧率）。 */
    fun set(context: Context, fps: Int) {
        val v = normalize(fps)
        state.value = v
        prefs(context).edit().putInt(KEY_FPS, v).apply()
    }

    private fun prefs(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
