package com.livetts.android.live2d

import android.util.Log

/**
 * 外置 Live2D 模型库 / 卡↔模型绑定的统一日志出口（logcat tag = [TAG]）。
 *
 * 纯 Kotlin 数据层不直接引用 `android.util.Log`（保证 JVM 单测能跑），由上层的
 * [AvatarLibrary] / [AvatarLoader] / 模型库 UI 把结果记到这里。lead 验收可 grep：
 * ```
 * adb logcat -s LivettsAvatar
 * ```
 */
object AvatarLog {
    const val TAG = "LivettsAvatar"

    fun i(message: String) {
        Log.i(TAG, message)
    }

    fun w(message: String) {
        Log.w(TAG, message)
    }

    fun e(message: String, error: Throwable? = null) {
        if (error != null) Log.e(TAG, message, error) else Log.e(TAG, message)
    }
}
