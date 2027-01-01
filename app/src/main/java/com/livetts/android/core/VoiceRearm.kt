package com.livetts.android.core

/**
 * RC04 DS-18：连续语音「打断后重新监听」的纯逻辑（对齐鸿蒙 `services/VoiceInputController.ets`
 * 与 `pages/Index.ets` 的 rearm / notifyPlaybackIdle / stopConversation）。
 *
 * 鸿蒙语义（只读参考）：
 *  - 连续对话开启后，识别成功提交 → 等回复播完（`canListen` 复查）→ 250ms 后自动再听；
 *  - 等回复的上限 `REARM_WAIT_LIMIT_MS = 300000`（到点给明确提示并结束连续对话）；
 *  - 连续模式下单轮录音上限 60s（到点停止并结束连续对话）；
 *  - 用户按「打断」/「结束连续对话」→ `voiceInput.cancel()` → `setContinuous(false)` 并清掉续听；
 *  - 切页/后台 → `voiceInput.suspend()/cancel()`；识别错误/无结果/权限拒绝 → `setContinuous(false)`，不自动重试；
 *  - 页面隐藏时气泡隐藏事件 `notifyPlaybackIdle()` 立刻复查续听，而不是死等固定轮询。
 *
 * Android 侧的差异（RC03 已有行为，本任务保持）：角色页的「■ 停止朗读」按钮只调
 * `ConversationController.stop()`（停生成/停音频/清气泡/清表情），不清 `continuous`；
 * 因此用户主动打断朗读后，在连续对话开启且角色页前台时，等音频真正释放再静置一段
 * （[SETTLE_DELAY_MS]，避免把 TTS 尾音/残响识别进去）后自动重新开始监听。
 * 听写中打断 / 点「停止连聊」/ 点麦克风手动停止 → 按鸿蒙 `cancel()` 语义结束连续对话，不续听。
 */
object VoiceRearm {

    /**
     * 续听前的静置延迟（毫秒）：等音频释放、TTS 尾音/残响过去，再打开麦克风。
     * 取 900ms（比鸿蒙提交后的 250ms 更保守：这里打断后要等 AudioTrack flush/释放）。
     */
    const val SETTLE_DELAY_MS: Long = 900L

    /** 等待本轮回复（生成 + 朗读）结束的安全上限；对齐鸿蒙 `REARM_WAIT_LIMIT_MS = 300000`。 */
    const val WAIT_LIMIT_MS: Long = 300_000L

    /** 连续模式下单轮录音上限；对齐鸿蒙 `captureLimit = 60000`。 */
    const val LISTEN_LIMIT_MS: Long = 60_000L

    /** 等待期间的复查间隔；对齐鸿蒙 `REARM_POLL_MS = 600`。 */
    const val POLL_MS: Long = 600L

    enum class Action { REARM, STOP }

    /**
     * 语音提交成功（onResult → submit 返回 true）后是否安排续听：
     * 连续对话开启 + 角色页前台 + 输入框草稿为空 + 未在听写 + 无权限/识别错误。
     */
    fun afterReply(
        continuous: Boolean,
        foreground: Boolean,
        draftBlank: Boolean,
        listening: Boolean,
        blocked: Boolean,
    ): Action =
        if (continuous && foreground && draftBlank && !listening && !blocked) Action.REARM else Action.STOP

    /**
     * 用户主动打断（角色页「停止朗读」）后是否续听：
     *  - 连续对话开启 + 角色页前台 + 当前不是听写中 + 无权限/识别错误 → [Action.REARM]；
     *  - 听写中打断/手动停止/关闭连续对话/切页/后台/切卡/错误/权限拒绝 → [Action.STOP]
     *    （按鸿蒙 `stopConversation → voiceInput.cancel` 的语义结束连续对话，不自动重试）。
     */
    fun afterUserInterrupt(
        continuous: Boolean,
        foreground: Boolean,
        listening: Boolean,
        blocked: Boolean,
    ): Action = if (continuous && foreground && !listening && !blocked) Action.REARM else Action.STOP

    /** 等待回复/音频释放期间是否还应继续等（仍在连续对话 + 前台 + 未到上限）。 */
    fun shouldKeepWaiting(continuous: Boolean, foreground: Boolean, elapsedMs: Long): Boolean =
        continuous && foreground && elapsedMs < WAIT_LIMIT_MS

    /** 音频释放并静置后，是否真的可以开始下一轮监听。 */
    fun canStartListening(
        continuous: Boolean,
        foreground: Boolean,
        draftBlank: Boolean,
        listening: Boolean,
        voiceBusy: Boolean,
        blocked: Boolean,
    ): Boolean =
        continuous && foreground && draftBlank && !listening && !voiceBusy && !blocked

    /** 切页/后台/关闭连续对话：必须停止续听并结束连续对话。 */
    fun shouldStopOnLeave(continuous: Boolean, foreground: Boolean): Boolean =
        !continuous || !foreground
}
