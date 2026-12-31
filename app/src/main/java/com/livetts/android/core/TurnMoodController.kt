package com.livetts.android.core

/**
 * [TurnMood] 的业务编排层：把纯时序状态机接到 `Sink.mood/motion` 与主线程延迟队列。
 *
 * 调度器由外部注入（真实链路传 `android.os.Handler` 与 `SystemClock.elapsedRealtime`；
 * 单元测试传可控假时钟与假队列），所以测试跑的就是生产同一份状态机与延迟逻辑。
 *
 * 清理路径（切卡 / `stop()` / `setUiHidden(true)` / 新一轮 / 关闭开关）全部走 [clear]：
 * 先撤销待执行的渐入与恢复任务，再视情况补一次 `neutral`，防止上一轮表情污染下一轮。
 */
internal class TurnMoodController(
    private val clock: () -> Long,
    private val schedule: (Runnable, Long) -> Unit,
    private val cancelTask: (Runnable) -> Unit,
    private val emitMood: (String) -> Unit,
    private val emitMotion: (String) -> Unit = {},
    initialEnabled: Boolean = false,
) {
    @Volatile
    var enabled: Boolean = initialEnabled
        private set

    private val timeline = TurnMood.Timeline()
    private var activeToken: Any? = null
    private var pendingMotion: String? = null
    private var appliedMood: String? = null
    private var fadeInTask: Runnable? = null
    private var restoreTask: Runnable? = null

    @Synchronized fun setEnabled(on: Boolean) {
        if (enabled == on) return
        enabled = on
        if (!on) clear()
    }

    /**
     * 新一轮生成开始：先清理上一轮，再按开关决定是否建轮。
     * 关闭时返回共享的 [DISABLED] 标记，后续所有事件都是零开销 no-op。
     */
    @Synchronized fun beginTurn(): Any {
        clear()
        if (!enabled) return DISABLED
        val token = Any()
        activeToken = token
        pendingMotion = null
        timeline.start(token)
        return token
    }

    /** 朗读真正开始出声（audio-end 之前必须至少一次）。 */
    @Synchronized fun onAudio(token: Any) {
        if (!enabled || token === DISABLED) return
        if (timeline.event(token, "audio", clock())) tryDeliver(token)
    }

    /** 整轮回复完成后，基于完整文本求出的目标情绪；早到/晚到都由 [TurnMood.Timeline] 裁决。 */
    @Synchronized fun onFinalMood(token: Any, mood: String?, motion: String? = null) {
        if (!enabled || token === DISABLED || mood.isNullOrBlank()) return
        if (timeline.event(token, "final", clock(), mood)) {
            pendingMotion = motion
            tryDeliver(token)
        }
    }

    /** 朗读真正结束（AudioOut 播完 / 合成失败 / 静音兜底）。 */
    @Synchronized fun onAudioEnd(token: Any) {
        if (!enabled || token === DISABLED) return
        if (!timeline.event(token, "end", clock())) return
        // 极短音频：final 与 audio 在 end 前都已到达，仍给一次渐入机会（若 start < end）
        tryDeliver(token, at = clock() + 1)
        scheduleRestore()
    }

    /** 一轮收尾兜底（TTS 失败/静音/异常）：确保不会留下未结束的情绪与待恢复任务。 */
    @Synchronized fun finishTurn(token: Any) {
        if (token === DISABLED || !enabled || activeToken != token) return
        onAudioEnd(token)
    }

    /**
     * 立即清理当前轮：撤销待执行任务；[restoreDefault] 为 true 且之前已切过表情时，
     * 发一次 `neutral` 恢复默认表情（PMX/scene 页无表情接口时由 Sink 安全降级 no-op）。
     */
    @Synchronized fun clear(restoreDefault: Boolean = true) {
        fadeInTask?.let(cancelTask)
        restoreTask?.let(cancelTask)
        fadeInTask = null
        restoreTask = null
        val applied = appliedMood
        val token = activeToken
        if (token != null) timeline.cancel(token)
        activeToken = null
        pendingMotion = null
        appliedMood = null
        if (restoreDefault && applied != null) emitMood(TurnMood.DEFAULT_MOOD)
    }

    private fun tryDeliver(token: Any, at: Long = clock()) {
        if (activeToken != token) return
        // sample 要求 at > max(firstAudio, finalAt)：刚好同毫秒时等渐入窗口再试
        if (timeline.sample(token, at) == null) {
            if (fadeInTask == null) {
                val task = Runnable {
                    fadeInTask = null
                    tryDeliver(token, clock())
                }
                fadeInTask = task
                schedule(task, TurnMood.FADE_IN_MS + 20)
            }
            return
        }
        fadeInTask?.let(cancelTask)
        fadeInTask = null
        val mood = timeline.targetMood ?: return
        if (appliedMood == mood) return
        appliedMood = mood
        emitMood(mood)
        pendingMotion?.let(emitMotion)
        pendingMotion = null
    }

    private fun scheduleRestore() {
        restoreTask?.let(cancelTask)
        val token = activeToken ?: return
        val task = Runnable {
            restoreTask = null
            if (activeToken != token) return@Runnable
            clear(restoreDefault = true)
        }
        restoreTask = task
        // 明确时序：audio-end 后保持 FADE_OUT_MS（600ms）再平滑回到 neutral，不突然跳变
        schedule(task, TurnMood.FADE_OUT_MS)
    }

    internal companion object {
        /** 开关关闭时的哨兵 token：所有事件立即返回，不分配对象、不排任务。 */
        val DISABLED = Any()
    }
}
