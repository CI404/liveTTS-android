package com.livetts.android.core

/**
 * AND-V3-007｜B2 对话情绪跟随的**纯逻辑**（无 Android 依赖，可在 JVM 单元测试直接驱动）。
 *
 * 对照鸿蒙 Joint-02（`Index.ets` 的 `turnMoodEnabled` / `beginReplyMood` / `deliverReplyMood` /
 * `releaseExpression`）与 joint-01 离线原型 `experiment.cjs` 的 `Expression` 四时序：
 *
 *  1. 情绪只在**整轮回复完成**（onDone / 最终文本已确定）后求出，绝不在第一句 partial 时切表情；
 *  2. 音频（真正开始出声）与最终情绪**都到达**才允许渐入；音频早到就等情绪，情绪早到就等音频；
 *  3. 朗读真正结束（audio-end，或 TTS 失败/静音兜底）后渐退，随后恢复 `neutral`；
 *  4. 迟到情绪（end 之后才到）、过期 token、切卡/打断/后台/新一轮全部立即丢弃。
 *
 * 情绪识别是**可解释、可测试的关键词/标点规则**，不依赖真实模型；输出映射只使用
 * `web/app.js` 的 `MOODS` 实际支持的 4 种表情 + neutral，PMX/scene 页调用 `setMood`
 * 时会安全降级为 no-op。
 */
object TurnMood {
    /**
     * 按角色语种选择朗读文本（纯函数）：zh 卡读中文，其余读日语，日语为空则不朗读。
     *
     * ⚠ 这个函数只看 `manifest.language`，**不看本机声线是否真的能合成中文**。
     * RC04 DS-11 起本机已移植 zh G2P（`tts/G2P` + `tts/VoiceCapability`），但中文要真出声还要求
     * 卡内有真实 `.ms` 模型且设备是 arm64 真机（x86_64 模拟器 / 占位卡读不出中文）→ 直接把中文
     * 送进合成链可能得到"文本对了但无声"。需要真实出声的调用方（B3 跟进 / 任何主动发声）请用
     * [speechTextForVoice] 并传入声线能力。保留本函数是为了兼容旧调用与既有回归断言
     * （`V3AuditFixTest.speechTextFollowsCardLanguage`）。
     */
    fun speechTextFor(language: String?, zh: String, jp: String): String = when (language ?: "ja") {
        "zh" -> zh.ifBlank { jp }
        else -> jp
    }

    /**
     * RC03 B3：**结合「本机声线实际能合成什么」**的朗读文本选择（纯函数）。
     *
     * 规则（宁可不读，也不把读不出的文本送进合成链）：
     *  - `zh` 卡且 [zhVoiceUsable]（`VoiceCapability.supportsLanguage(voiceDir, "zh")`）→ 读中文；
     *    中文为空退回日语；
     *  - 其余情况（ja 卡 / 内置声线 / zh 卡但本机中文声线不可用：无真实 `.ms` 模型、占位卡、
     *    或 x86_64 模拟器无 MindSpore 原生库）→ 读日语台词 [jp]；
     *    [jp] 为空返回空串 = 跳过朗读（气泡照常显示）。
     *
     * 为什么 zh 卡读不出中文时要退回日语：Android 的 TTS 内置声线是 HK416 日语
     * （zh 卡内声线不可用时 `Voice.fallback()` 会回退到它），气泡用中文、声音用日语是本 App
     * 所有回复的既有形态；跟进消息也照此办理才能"真实出声"，而不是只弹一个中文气泡。
     * RC04 DS-11 后 zh 卡在 arm64 真机 + 真实 `.ms` 声线（如 furina_zh_v3）时
     * `zhVoiceUsable=true` → 朗读中文。
     */
    fun speechTextForVoice(
        language: String?,
        zh: String,
        jp: String,
        zhVoiceUsable: Boolean,
    ): String {
        val lang = language?.trim()?.lowercase()
        if (lang == "zh" && zhVoiceUsable) return zh.ifBlank { jp }
        return jp
    }
    const val DEFAULT_MOOD = "neutral"
    const val FADE_IN_MS = 200L
    const val FADE_OUT_MS = 600L
    const val SETTINGS_PREFS = "livetts.settings"
    const val SETTINGS_KEY = "turn_mood_enabled"

    /** 可解释的情绪类别 → 目标 Live2D 表情与动作组。 */
    enum class Emotion(val mood: String?, val motion: String?) {
        /** 疑问：好奇，眉眼轻微抬起 */
        QUESTION("shy", "TapHead"),
        /** 开心：笑意 */
        HAPPY("happy", "TapBody"),
        /** 安慰/鼓励：温和笑意 */
        COMFORT("happy", null),
        /** 惊讶：眉眼抬起 */
        SURPRISE("shy", "TapHead"),
        /** 生气/不悦 */
        ANGRY("angry", "TapBody"),
        /** 害羞/傲娇 */
        SHY("shy", "TapHead"),
        /** 难过/歉意 */
        SAD("sad", "Idle"),
        /** 没有匹配到明确情绪：保持默认表情，零开销 */
        NEUTRAL(null, null);
    }

    /**
     * 有序规则表：前面的规则优先（例如「别生气了」算安慰，不算生气）。
     * 中/日双语关键词共用一张表，判断对象是**整轮最终回复**，不是流式片段。
     */
    private val rules: List<Pair<Emotion, Regex>> = listOf(
        Emotion.COMFORT to Regex("别怕|不用怕|没事的?|没关系|别难过|抱抱|陪着你|陪你|辛苦了|好好休息|别勉强|加油|安心|大丈夫|がんば|心配しない|いたわり"),
        Emotion.ANGRY to Regex("生气|愤怒|恼|火大|烦死了|别烦|不许|真是的|太过分|怒って|ムカつく|起こる|許さない"),
        Emotion.SHY to Regex("害羞|脸红|笨蛋|别看|才不是|讨厌啦|哼、|照れて|恥ずかしい|ばか|見ないで|してない"),
        Emotion.SURPRISE to Regex("居然|竟然|哇|诶[？!！]|真的吗|没想到|惊喜|まさか|びっくり|えっ|本当に"),
        Emotion.HAPPY to Regex("哈哈|太好了|开心|高兴|喜欢|真棒|好棒|笑死|祝你好运|嬉しい|うれしい|楽しい|ありがとう|いいね|すごい"),
        Emotion.SAD to Regex("难过|抱歉|对不起|遗憾|寂寞|孤独|舍不得|悲しい|ごめん|申し訳|寂しい|かなしい"),
        Emotion.QUESTION to Regex("[?？]|吗|呢|是不是|为什么|怎么(了|啦|回事)?|哪里|什么(时候|意思)?|どうして|なんで|どこ|何[？?]|か[？?]"),
    )

    @JvmStatic
    fun detectEmotion(text: String): Emotion {
        val s = text.trim()
        if (s.isEmpty()) return Emotion.NEUTRAL
        for ((emotion, regex) in rules) {
            if (regex.containsMatchIn(s)) return emotion
        }
        return Emotion.NEUTRAL
    }

    @JvmStatic
    fun moodFor(text: String): String? = detectEmotion(text).mood

    @JvmStatic
    fun motionFor(text: String): String? = detectEmotion(text).motion

    data class Frame(val mood: String, val weight: Float)

    /**
     * 一轮的情绪时序状态机。所有时间由调用方注入（主线程 `SystemClock.elapsedRealtime()` 或测试时钟），
     * 不直接读时钟、不碰 UI，便于 4 时序 + 迟到/取消等边界的完整回归。
     */
    class Timeline {
        private var token: Any? = null
        private var firstAudioAt: Long? = null
        private var finalMood: String? = null
        private var finalAt: Long? = null
        private var endAt: Long? = null
        private var delivered = false
        private var finished = false

        val isDelivered: Boolean get() = delivered
        val isFinished: Boolean get() = finished
        val targetMood: String? get() = finalMood

        /** 开始新一轮；旧轮的所有状态立即作废。 */
        @Synchronized fun start(newToken: Any) {
            token = newToken
            firstAudioAt = null
            finalMood = null
            finalAt = null
            endAt = null
            delivered = false
            finished = false
        }

        /** 切卡 / 打断 / 后台 / 关闭开关：立即清空，丢弃全部迟到事件。 */
        @Synchronized fun cancel(expected: Any? = null) {
            if (expected != null && token != expected) return
            token = null
            firstAudioAt = null
            finalMood = null
            finalAt = null
            endAt = null
            delivered = false
            finished = false
        }

        /**
         * 投递一个时序事件：
         *  - `audio`：第一次真正出声的时间（重复 audio 不覆盖）；
         *  - `final`：整轮回复完成后的目标情绪（audio-end 之后到达的一律丢弃）；
         *  - `end`：朗读真正结束（含静音兜底）。
         *
         * @return 事件是否被本轮接受。
         */
        @Synchronized fun event(activeToken: Any, kind: String, at: Long, value: String = ""): Boolean {
            if (token != activeToken || at < 0 || endAt != null) return false
            return when (kind) {
                "audio" -> {
                    if (firstAudioAt == null) firstAudioAt = at
                    true
                }
                "final" -> {
                    if (finalMood == null && value.isNotBlank()) {
                        finalMood = value.trim()
                        finalAt = at
                    }
                    true
                }
                "end" -> {
                    endAt = at
                    true
                }
                else -> false
            }
        }

        /** 当前情绪帧：音频与最终情绪都到达且在渐入/渐退窗口内才返回非 null。 */
        @Synchronized fun sample(activeToken: Any, at: Long): Frame? {
            if (token != activeToken || at < 0) return null
            val first = firstAudioAt ?: return null
            val mood = finalMood ?: return null
            val finalTime = finalAt ?: return null
            val start = maxOf(first, finalTime)
            val end = endAt
            if (at <= start || (end != null && end <= start)) return null
            val upTo = if (end == null) at else minOf(at, end)
            val gain = minOf(1f, (upTo - start).toFloat() / FADE_IN_MS)
            val tail = if (end == null) 1f else maxOf(0f, 1f - maxOf(0L, at - end).toFloat() / FADE_OUT_MS)
            if (tail <= 0f) {
                finished = true
                return null
            }
            delivered = true
            return Frame(mood, gain * tail)
        }
    }
}
