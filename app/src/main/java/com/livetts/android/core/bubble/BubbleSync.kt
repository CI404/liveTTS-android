package com.livetts.android.core.bubble

/**
 * 角色对话气泡生命周期状态机（Android 对齐鸿蒙 2.0.1 `docs/BUBBLE_TTS_SYNC.md`）。
 *
 * 语义铁律：
 *  - **有语音可对齐时，气泡只由「语音真正播完」（AudioOut.playBlocking 返回后的 audio-end）
 *    触发隐藏**；合成再慢、句间排队再久、流式生成间隙再长都不提前隐藏。
 *  - 文本估算只在没有任何语音可对齐时兜底：`max(2000ms, 字数 × 180ms)`，上限 20s。
 *  - 任何定时器到点都会重新检查 pending / holds，不满足就绝不隐藏、也不重排。
 *  - 本类**只输出 [Renderer.show] / [Renderer.hide]**，不持有也无法调用任何停止
 *    TTS / 音频 / LLM 生成的接口：兜底、超时、隐藏都不可能截断语音。
 *
 * 线程约定：所有公开方法必须在同一串行上下文里调用（生产代码 = 主线程 Handler），
 * [Scheduler] 的回调也必须投递到同一上下文；内部不加锁。这样 Host 侧各线程只负责
 * 「按事件发生顺序 post 到主线程」，状态迁移与页面调用天然串行、无竞态。
 *
 * 状态与规则（详见 docs/BUBBLE_TTS_ANDROID.md）：
 *  - [token]：每次 show / hide 自增。隐藏定时器捕获排程时的 token，旧轮或被替换的
 *    气泡回调一律失效 → 新气泡重置计时/兜底，旧 audio-end/定时器不能隐藏新气泡。
 *  - [visible]：宿主认为页面上当前有气泡。
 *  - [uiHidden]：非角色页。立即 hide（只隐藏 DOM，不碰语音）并取消计划；期间的 show
 *    不渲染、不排计时；`setUiHidden(false)` 后旧气泡不复活，只允许后续新气泡显示。
 *  - [activeSpeech]：已真正进入语音队列、尚未 audio-end 的语音 id 集合。静音/空文本/
 *    合规拦截在入队前就返回时不会进来，因此自然走无语音兜底。
 *  - [bubbleSpeech]：属于**当前**气泡的语音 id：show 时仍在途的 + show 之后入队的。
 *  - [bubbleHadAudio]：当前气泡对齐的语音里，是否至少有一段真的播完（hadAudio=true）。
 *  - [holds]：正在产出回复/气泡的流程数（runTurn / sayProactive / tapSpeak /
 *    longPressReaction 整段流程）。流式生成期间 >0，避免上句播完、下句还在生成时闪烁。
 *  - [hideTimer]：唯一的隐藏定时器，带原因（audio-end / fallback）与 token。
 *
 * 隐藏只允许四类原因：audio-end（+150ms，pending==0 && holds==0）、fallback（无语音
 * 对齐的文本兜底，同样要求 pending==0 && holds==0）、ui-hidden（非角色页立即隐藏）、
 * 以及浏览器侧被新气泡覆盖（不调用 hide，由 token 使旧计划失效并在日志里记 replace）。
 */
class BubbleSync(
    private val clock: () -> Long,
    private val scheduler: Scheduler,
    private val renderer: Renderer,
    private val logger: (String) -> Unit = {},
) {

    fun interface Scheduler {
        /** 延迟 [delayMs] 后在状态机所在串行上下文执行 [task]。 */
        fun schedule(delayMs: Long, task: Runnable): Cancellable
    }

    fun interface Cancellable {
        fun cancel()
    }

    /**
     * 状态机对页面的全部能力：只显示、只隐藏。
     * 刻意不提供任何语音或生成控制入口（interrupt / stop / requestStop 等都不存在）。
     */
    interface Renderer {
        fun show(jp: String, zh: String)
        fun hide()
    }

    enum class Reason(val wire: String) {
        AUDIO_END("audio-end"),
        FALLBACK("fallback"),
        UI_HIDDEN("ui-hidden"),
    }

    /** 只读快照，给诊断日志与单测用。 */
    data class Snapshot(
        val token: Long,
        val visible: Boolean,
        val uiHidden: Boolean,
        val pending: Int,
        val holds: Int,
        val bubbleHadAudio: Boolean,
        val bubbleChars: Int,
        val fallbackMs: Long,
        val timerArmed: Boolean,
        val timerReason: String?,
    )

    private var token = 0L
    private var visible = false
    private var uiHidden = false
    private val activeSpeech = LinkedHashSet<Long>()
    private val bubbleSpeech = HashSet<Long>()
    private var bubbleHadAudio = false
    private var holds = 0
    private var hideTimer: Cancellable? = null
    private var hideReason: Reason? = null
    private var shownAt = 0L
    private var bubbleChars = 0
    private var fallbackMs = FALLBACK_MIN_MS

    // ------------------------------------------------------------------
    // 事件入口
    // ------------------------------------------------------------------

    /**
     * 气泡显示 / 内容更新（每次 `ConversationController.bubble(jp, zh)`）。
     *
     * 每次都是新 token：取消旧的隐藏计划与兜底定时器；重置对齐的语音集合与
     * `bubbleHadAudio`。若此刻已有语音在途（例如云端先 onSentence→speak、onDone 才
     * 出气泡，或长按先排语气词再出气泡），它们自动算作当前气泡的语音；否则在
     * 无 hold 时按文本长度排兜底。
     */
    fun show(jp: String, zh: String) {
        val chars = countBubbleChars(jp, zh)
        val wasVisible = visible
        token += 1
        val myToken = token
        cancelTimer()
        bubbleChars = chars
        fallbackMs = fallbackDurationMs(chars)
        shownAt = clock()
        bubbleSpeech.clear()
        bubbleHadAudio = false
        if (uiHidden) {
            visible = false
            logger(
                "show token=$myToken chars=$chars suppressed by=ui-hidden " +
                    "pending=${activeSpeech.size} holds=$holds",
            )
            return
        }
        visible = true
        bubbleSpeech.addAll(activeSpeech)
        renderer.show(jp, zh)
        logger(
            "show token=$myToken chars=$chars fallback=${fallbackMs}ms " +
                "pending=${activeSpeech.size} holds=$holds" +
                if (wasVisible) " replace=1" else "",
        )
        maybeArmAfterIdle()
    }

    /**
     * 一段语音真正进入播放队列（[ConversationController] 的 Voice.speak 入口 /
     * playFiller 入队处）。静音、空文本、合规拦截在入口直接返回时不会调用这里。
     * 入队后取消兜底计时：有语音时只等 audio-end。
     */
    fun speechQueued(id: Long) {
        if (!activeSpeech.add(id)) {
            logger("speech-queued id=$id ignored (duplicate)")
            return
        }
        if (visible) bubbleSpeech.add(id)
        cancelTimer()
        logger(
            "speech-queued id=$id pending=${activeSpeech.size} holds=$holds " +
                "visible=$visible token=$token",
        )
    }

    /**
     * 一段语音的 worker 任务结束（合成 + 全部切段播放完成 / 失败 / 被静音丢弃）。
     * [hadAudio] = 这一段是否真的把 PCM 播完（AudioOut.playBlocking 正常返回）。
     *
     * 重复或未知 id（旧代次/重复 audio-end）直接忽略；只有 `activeSpeech` 清空、
     * 当前气泡仍可见且无 hold 时才会排隐藏：
     *  - 当前气泡对齐的语音里有过真实出声 → [+AUDIO_END_GRACE_MS] 后 audio-end；
     *  - 否则（静音竞态 / 合成空 / 播放异常）→ 按文本长度兜底。
     */
    fun speechEnded(id: Long, hadAudio: Boolean) {
        if (!activeSpeech.remove(id)) {
            logger("speech-end id=$id ignored (unknown-or-duplicate) hadAudio=$hadAudio")
            return
        }
        val aligned = bubbleSpeech.remove(id)
        if (visible && aligned && hadAudio) bubbleHadAudio = true
        logger(
            "speech-end id=$id hadAudio=$hadAudio pending=${activeSpeech.size} holds=$holds " +
                "visible=$visible aligned=$aligned bubbleHadAudio=$bubbleHadAudio token=$token",
        )
        if (!visible || uiHidden || activeSpeech.isNotEmpty() || holds > 0) return
        maybeArmAfterIdle()
    }

    /**
     * 一段「产出气泡内容的流程」开始（runTurn / sayProactive / tapSpeak /
     * longPressReaction）。holds>0 期间不隐藏、不排隐藏；开始前已排的定时器取消，
     * 由 [holdEnd] 或后续语音事件重新决定时机。
     */
    fun holdBegin() {
        holds += 1
        cancelTimer()
        logger("hold-begin holds=$holds pending=${activeSpeech.size} visible=$visible token=$token")
    }

    /** 流程结束（finally 必达）。仍有其它 hold 或语音在途则等它们；否则重新排隐藏。 */
    fun holdEnd() {
        if (holds > 0) holds -= 1
        logger(
            "hold-end holds=$holds pending=${activeSpeech.size} visible=$visible " +
                "hadAudio=$bubbleHadAudio token=$token",
        )
        if (!visible || uiHidden || activeSpeech.isNotEmpty() || holds > 0) return
        maybeArmAfterIdle()
    }

    /**
     * 角色页可见性（ConversationController.setUiHidden）：
     *  - hidden=true：取消全部隐藏计划、token 失效、立即 hide 当前气泡并抑制后续 show；
     *    只隐藏 DOM，绝不停止语音；隐藏期间到来的 audio-end 只扣减 pending，不排隐藏。
     *  - hidden=false：恢复允许显示；旧气泡不会复活，只等下一次 show。
     */
    fun setUiHidden(hidden: Boolean) {
        if (uiHidden == hidden) return
        uiHidden = hidden
        if (!hidden) {
            logger(
                "ui-shown token=$token visible=$visible pending=${activeSpeech.size} holds=$holds",
            )
            return
        }
        val wasVisible = visible
        val age = if (wasVisible) (clock() - shownAt).coerceAtLeast(0L) else 0L
        cancelTimer()
        token += 1
        visible = false
        bubbleSpeech.clear()
        bubbleHadAudio = false
        // 幂等清一次页面：同时收掉任何绕过宿主状态机的残留气泡（调试直调 sayBi 等）。
        renderer.hide()
        if (wasVisible) {
            logger(
                "hide token=$token by=${Reason.UI_HIDDEN.wire} age=${age}ms " +
                    "pending=${activeSpeech.size} holds=$holds",
            )
        } else {
            logger("ui-hidden token=$token (no visible bubble) pending=${activeSpeech.size} holds=$holds")
        }
    }

    fun snapshot(): Snapshot = Snapshot(
        token = token,
        visible = visible,
        uiHidden = uiHidden,
        pending = activeSpeech.size,
        holds = holds,
        bubbleHadAudio = bubbleHadAudio,
        bubbleChars = bubbleChars,
        fallbackMs = fallbackMs,
        timerArmed = hideTimer != null,
        timerReason = hideReason?.wire,
    )

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    /** 只有在「可见、未隐藏页面、无语音在途、无 hold」时才排唯一隐藏定时器。 */
    private fun maybeArmAfterIdle() {
        if (!visible || uiHidden || activeSpeech.isNotEmpty() || holds > 0) return
        if (bubbleHadAudio) {
            scheduleHide(AUDIO_END_GRACE_MS, Reason.AUDIO_END)
        } else {
            scheduleHide(fallbackMs, Reason.FALLBACK)
        }
    }

    private fun scheduleHide(delayMs: Long, reason: Reason) {
        if (!visible || uiHidden || activeSpeech.isNotEmpty() || holds > 0) return
        cancelTimer()
        val myToken = token
        hideReason = reason
        logger(
            "arm-hide token=$myToken by=${reason.wire} delay=${delayMs}ms " +
                "pending=${activeSpeech.size} holds=$holds hadAudio=$bubbleHadAudio",
        )
        hideTimer = scheduler.schedule(
            delayMs,
            Runnable { onTimer(myToken, reason) },
        )
    }

    private fun onTimer(myToken: Long, reason: Reason) {
        hideTimer = null
        hideReason = null
        if (myToken != token || !visible || uiHidden) {
            // 已被新气泡替换 / 已隐藏 / 页面隐藏：旧计划作废，不隐藏、不重排。
            logger(
                "timer-drop token=$myToken current=$token by=${reason.wire} " +
                    "visible=$visible uiHidden=$uiHidden",
            )
            return
        }
        if (activeSpeech.isNotEmpty() || holds > 0) {
            // 到点仍有人在途（例如调度器取消失败 / 事件竞态）：绝不隐藏，也不重排；
            // 随后的 audio-end 或 holdEnd 会按正确时机重新排。
            logger(
                "timer-blocked token=$myToken by=${reason.wire} " +
                    "pending=${activeSpeech.size} holds=$holds",
            )
            return
        }
        hide(reason)
    }

    private fun hide(reason: Reason) {
        cancelTimer()
        val wasVisible = visible
        val age = if (wasVisible) (clock() - shownAt).coerceAtLeast(0L) else 0L
        token += 1
        visible = false
        bubbleSpeech.clear()
        bubbleHadAudio = false
        renderer.hide()
        if (wasVisible) {
            logger(
                "hide token=$token by=${reason.wire} age=${age}ms chars=$bubbleChars " +
                    "pending=${activeSpeech.size} holds=$holds",
            )
        } else {
            logger("hide token=$token by=${reason.wire} skipped (not visible)")
        }
    }

    private fun cancelTimer() {
        hideTimer?.cancel()
        hideTimer = null
        hideReason = null
    }

    companion object {
        /** 语音播完后稍等一点再收气泡（对应鸿蒙 BUBBLE_AUDIO_END_GRACE_MS）。 */
        const val AUDIO_END_GRACE_MS = 150L

        /** 无语音兜底：最短阅读时长 / 每字毫秒 / 上限（对应鸿蒙 BUBBLE_FALLBACK_*）。 */
        const val FALLBACK_MIN_MS = 2_000L
        const val FALLBACK_CHAR_MS = 180L
        const val FALLBACK_MAX_MS = 20_000L

        /** `min(20000, max(2000, chars × 180))`。 */
        fun fallbackDurationMs(chars: Int): Long {
            val est = chars.coerceAtLeast(0).toLong() * FALLBACK_CHAR_MS
            return est.coerceIn(FALLBACK_MIN_MS, FALLBACK_MAX_MS)
        }

        /**
         * 兜底字数：中文主行 + 日语副行去掉空白后的字符总数（英文/数字/标点都算 1 个），
         * 与鸿蒙 `bubbleCharCount(zh, ja)` 同口径。气泡显示的主/副行正是 zh 与 jp 两段：
         * zh 空时主行显示 jp；zh 非空时主行 zh、副行 jp。
         */
        fun countBubbleChars(jp: String, zh: String): Int {
            var n = 0
            for (s in arrayOf(jp, zh)) {
                for (ch in s) {
                    if (ch != ' ' && ch != '\u3000' && ch != '\n' && ch != '\r' && ch != '\t') n++
                }
            }
            return n
        }
    }
}
