package com.livetts.android.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.livetts.android.core.bubble.BubbleSync
import com.livetts.android.core.cloud.CLOUD_LLM_FALLBACK_NOTICE
import com.livetts.android.core.cloud.CloudCallResult
import com.livetts.android.core.cloud.CloudChatHandlers
import com.livetts.android.core.cloud.CloudLlm
import com.livetts.android.core.cloud.FallbackDecision
import com.livetts.android.core.cloud.decideFallback
import com.livetts.android.core.cloud.fallbackErrorMessage
import com.livetts.android.core.compliance.ComplianceSession
import com.livetts.android.core.compliance.PrivacyConsent
import com.livetts.android.core.compliance.ReplyEngine
import com.livetts.android.core.cloud.InferenceMode
import com.livetts.android.core.controls.UserControlsState
import com.livetts.android.core.memory.CardHistory
import com.livetts.android.core.memory.CardState
import com.livetts.android.core.memory.MemoryEvents
import com.livetts.android.core.memory.MemoryPrompt
import com.livetts.android.core.memory.MemoryRecorder
import com.livetts.android.core.memory.MemoryStore
import com.livetts.android.core.nlreminder.NlReminderService
import com.livetts.android.core.proactive.ProactiveUtterance
import com.livetts.android.live2d.Live2DController
import com.livetts.android.live2d.Live2DRenderSettings
import com.livetts.android.core.persona.PersonaOrigin
import com.livetts.android.persona.Intent
import com.livetts.android.persona.IntentRouter
import com.livetts.android.persona.LineBank
import com.livetts.android.persona.PersonaLine
import com.livetts.android.persona.PersonaPromptAssembler
import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import com.livetts.android.persona.TtsText
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.reminder.ScheduleResult
import com.livetts.android.tts.AudioOut
import com.livetts.android.tts.SynthesisResult
import com.livetts.android.tts.TtsConfig
import com.livetts.android.tts.TtsEngine
import com.livetts.android.tts.TtsRuntimeConfig
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * 端到端串联（A12）：**用户一句话 → 意图 → LLM → 解析 → TTS → 口型 → 气泡**。
 *
 * ---------------------------------------------------------------------------
 * 为什么逻辑放在这里而不是 Live2DScreen 里
 * ---------------------------------------------------------------------------
 * 角色页（一级界面）、对话页（二级）以后都会接同一条链路；把"什么时候念、念哪一句、
 * 包络怎么算"写进 composable，切页就会丢状态（A9 已经踩过一次）。所以这里是一个
 * **与界面无关的对象**，界面只实现 [Sink] 的五个回调。
 *
 * ---------------------------------------------------------------------------
 * 两条链路（A11 契约，照抄）
 * ---------------------------------------------------------------------------
 * ```
 * 用户输入 text
 *  → IntentRouter.route(text)
 *      hit == true  → Live2D.say(ja, zh) + TTS 念 ja + 气泡 za   （0 延迟，不进 LLM）
 *                     intent ∈ {BATTERY, OPEN_APP, REMINDER, ALARM} 是"执行侧技能"，
 *                     这里只播占位台词，真正的执行交给 [onSkill] 回调（提醒/闹钟/开应用）
 *      hit == false → LlmSession.generate(system, user, ...)
 *                     → 每个 partial：ReplyParser.parse(partial) 更新气泡（中文主行）
 *                     → jp 首句完整且与上次不同 → TTS 合成 → 用 PCM 算包络
 *                       → Live2D.startLipSync(env, 20ms) → 播放（音频与口型同源）
 *                     → done：收尾（没念过的最后一句也念；zh 空时兜底显示 jp）
 * ```
 *
 * ---------------------------------------------------------------------------
 * 线程（三个执行者，各管一段，不要合并）
 * ---------------------------------------------------------------------------
 * | 线程 | 干什么 | 为什么不能放主线程 |
 * |---|---|---|
 * | `livetts-convo` | 一轮对话的编排（意图判定、调用 LlmSession、等 TTS） | 一轮 3~10 s |
 * | `livetts-llm` / `-poll` | 见 [LlmSession]（native 阻塞 + 轮询） | decode 是 CPU 密集 |
 * | `livetts-voice` | TTS 合成 + 包络计算 + 播放（`say` 阻塞到播完） | 合成 1~3 s、播放 2~3 s |
 *
 * 所有 [Sink] 回调都**回到主线程**执行（Compose 的 mutableStateOf 只能主线程写）。
 *
 * ---------------------------------------------------------------------------
 * 为什么口型包络由 PCM 算、而不是"按字数估"
 * ---------------------------------------------------------------------------
 * 包络只跟真实音频幅度有关：每 20 ms 取一段 RMS、按本句最大值归一化、再过一条
 * 轻微感知曲线（`v^0.65`）并砍掉底噪（< 0.08）。这样静音处嘴是闭的，
 * 浊音处张得开，和播放时长严格同长（`env.size * 20ms ≈ 音频时长`）。
 * 页面的 `startLipSync(envJson, stepMs)` 会按 `performance.now()` 自推进（见
 * `web/app.js:706`），所以**推一次就够**，不需要每帧过桥。
 */
object ConversationController {

    const val TAG = "LivettsWire"

    /** 气泡生命周期独立日志 tag：show / arm-hide / hide by=audio-end|fallback|ui-hidden。 */
    const val BUBBLE_TAG = "LivettsBubble"

    // ------------------------------------------------------------------
    // 对外接口
    // ------------------------------------------------------------------

    /**
     * 界面侧的回调。全部在主线程调用。
     *
     * 实现方（角色页）通常就是这么五句话：`controller.say(jp, zh)` / 状态行文本 /
     * `controller.playMotion(group)` / `controller.startLipSync(env, 20)` / `stopLipSync()`。
     */
    interface Sink {
        /** 双语气泡：中文主行 [zh]、日语副行 [jp]（[zh] 为空时主行显示 [jp]）。 */
        fun bubble(jp: String, zh: String)

        /** 一行状态（加载中/生成中/这次的耗时），给页面底部的小字用。 */
        fun status(text: String)

        /** 动作组：`TapHead` / `TapBody` / `Idle`。 */
        fun motion(group: String)

        /** 情绪：`angry` / `shy` / `happy` / `sad` / `neutral`（约 3 秒后自动回落）。 */
        fun mood(name: String)

        /** 把整段 0..1 开口度包络交给 Live2D（页面按 [stepMs] 自推进）。 */
        fun startLipSync(envelope: FloatArray, stepMs: Int)

        /**
         * 隐藏角色气泡（只隐藏 DOM，不停止任何语音/生成）。默认 no-op，
         * 测试里的 fake sink 不必实现；角色页由 [Live2DSink] 覆盖。
         */
        fun hideBubble() {}

        /**
         * 渲染开关：LLM 生成期间**暂停 Live2D 渲染**，把 CPU 让给 llama；出声前必须恢复。
         *
         * 为什么由编排层控制而不是 Live2D 自己判断：只有这里知道"什么时候在 decode、
         * 什么时候要开始播"。真机实测（小米 15 / 4B / 角色页）：Live2D 常驻渲染时
         * decode 178 ms/token，A8 无 WebView 时是 111 ms；同时音频被饿到
         * 「1.67 s 音频播了 3.67 s」。暂停期间画面停在最后一帧（不黑屏），
         * 播放前恢复，口型照常驱动。
         */
        fun setRenderPaused(paused: Boolean)

        /** 设置目标帧率；0 = 跟随设置里的「动画流畅度」。生成期间降帧用。 */
        fun setTargetFps(fps: Int)
    }
    /** 绑定界面。传 null 解绑（切页时必须解，避免把气泡打到已经销毁的 WebView 上）。 */
    @Volatile
    var sink: Sink? = null

    /**
     * "执行侧技能"回调：`BATTERY / OPEN_APP / REMINDER / ALARM` 命中时触发。
     *
     * 这一层只负责识别与播占位台词，**不执行**（提醒/闹钟是 reminder/ 的所有权）。
     * 由 MainActivity 注入，没人注入就只打日志。
     */
    @Volatile
    var onSkill: ((Intent, String) -> Unit)? = null

    /** 一轮是否在跑（生成 + 念完才算完）。UI 用它禁掉发送按钮。 */
    private val busyFlag = AtomicBoolean(false)

    val busy: Boolean get() = busyFlag.get()

    /** 最近一轮的阶段文字（主线程可读；也用于门禁取证）。 */
    @Volatile
    var stage: String = ""
        private set

    /** 最近一轮的分段耗时，一行可读文本（给设置页/取证用；**不上角色页面包屑**）。 */
    @Volatile
    var lastTiming: String = ""
        private set

    /**
     * 人格 system prompt：**整个进程只有这一份**（按 [noThinkMode] 缓存）。
     *
     * 角色页（[ConversationController]）和对话页（[ChatScreen]）都从这里取，
     * 保证送进 `LlmSession.generate(system, …)` 的 system 字符串**逐字节一致** ——
     * A9 的 warm 快照是按 system 建块的，任何一次拼进动态内容（时间/日期/电量）
     * 都会让快照失效、退化成每轮全量 prefill。时间情境走 user 段，不进 system。
     *
     * 2026-12-12 加了一行**固定**的天气说明：它每轮都一样，所以落在快照里（第 2 轮起免费）。
     * 2.0 起 few-shot 全应用只有一份中性示例（[PersonaPrompts.buildFewshot] 恒返回
     * [PersonaPrompts.FEWSHOT_NEUTRAL]），不再按人格分支；默认人格也已去角色化。
     */
    private val systemCache =
        java.util.concurrent.ConcurrentHashMap<NoThinkMode, String>()

    val systemPrompt: String get() = systemPromptFor(noThinkMode)

    // ------------------------------------------------------------------
    // 常驻 AI 标识：最近一次**实际产出回复**的引擎（本地 / 云端）
    // ------------------------------------------------------------------

    /**
     * 最近一次实际产出回复的引擎：null = 还没有回复；[ReplyEngine.LOCAL] = 本机模型 / 本地规则 /
     * 内置短句；[ReplyEngine.CLOUD] = 云端模型成功返回。角色页按「当前模式 + 这个值」选常驻 AI 标识，
     * 保证云端回复不会显示「内容由本机模型输出」，云端失败回落本地后也会切回本机文案。
     */
    @Volatile
    var lastReplyEngine: ReplyEngine? = null
        private set

    private val replyEngineObservers =
        java.util.concurrent.CopyOnWriteArrayList<(ReplyEngine?) -> Unit>()

    /** 订阅最近回复引擎变化（角色页常驻标识用）；返回取消订阅函数。可在任意线程回调。 */
    fun addReplyEngineObserver(observer: (ReplyEngine?) -> Unit): () -> Unit {
        replyEngineObservers.add(observer)
        return { replyEngineObservers.remove(observer) }
    }

    private fun noteReplyEngine(engine: ReplyEngine) {
        if (lastReplyEngine == engine) return
        lastReplyEngine = engine
        replyEngineObservers.forEach { runCatching { it(engine) } }
    }

    /**
     * 对话页（ChatScreen）直接走本地 LlmSession、不经过本对象：它产出本地回复后调用这里，
     * 让角色页的常驻 AI 标识仍然反映「最近一次回复由本机模型生成」。
     */
    fun noteLocalReplyFromChat() {
        noteReplyEngine(ReplyEngine.LOCAL)
    }

    /**
     * 当前生效人格正文：`override（trim 非空）> 卡内 persona.txt（trim 非空）> null（内置中性默认）`。
     *
     * 由 [CardStore.applyActive] 在冷启、切卡、人格编辑保存/恢复默认后写入最终文本
     * （override 或卡人格；都没有则 null）。null = 默认人格（无角色卡 / 无卡人格 / 无 override）。
     *
     * 切换会**清空 system 缓存**：system 变了 → A9 的 warm 快照失效 → 下一次生成本应重建
     * （真机 ~33 s / 模拟器 ~10 s）。UI 上必须提示"正在重建人格"（设置页的卡切换文案），
     * 不能让用户以为卡死。native 侧按 system 字符串指纹拒绝旧快照；清空本层 `systemCache` 后
     * 下一轮必然把新 system 交给 `LlmSession.generate`，所以不会复用旧人格的 KV。
     */
    @Volatile
    private var cardPersona: String? = null

    /** 当前生效人格的来源（只影响展示文案；prompt 只认 [cardPersona] 文本）。 */
    @Volatile
    private var personaOrigin: PersonaOrigin = PersonaOrigin.DEFAULT

    fun setCardPersona(text: String?, origin: PersonaOrigin = PersonaOrigin.CARD) {
        val next = text?.trim()?.takeIf { it.isNotEmpty() }
        val effectiveOrigin = if (next == null) PersonaOrigin.DEFAULT else origin
        if (next == cardPersona) {
            // 文本没变（例如卡片人格恰好等于刚保存的 override）：不用清缓存，只更新来源标签。
            personaOrigin = effectiveOrigin
            Log.i(
                TAG,
                "card persona unchanged (${next?.length ?: 0} chars, source=$effectiveOrigin)",
            )
            return
        }
        cardPersona = next
        personaOrigin = effectiveOrigin
        systemCache.clear()
        Log.i(
            TAG,
            "card persona -> ${if (next == null) "builtin" else "${next.length} chars"}" +
                " (source=$effectiveOrigin)；system 缓存已清空，下一轮会重建 warm 快照",
        )
    }

    /** 当前人格来源（设置页显示用）。 */
    fun personaSource(): String {
        val p = cardPersona ?: return "默认台词/人格（无角色卡）"
        return when (personaOrigin) {
            PersonaOrigin.OVERRIDE -> "自定义人格（${p.length} chars）"
            else -> "角色卡人格（${p.length} chars）"
        }
    }

    /**
     * 云端对话用的人格文本：当前生效人格（override > 卡内人格）优先，否则内置默认人格。
     * 对应鸿蒙 `currentPersonaPrompt()`（personaOverride > DEFAULT_PROMPT）；格式/工具/安全段由云端 prompt 另加。
     */
    fun cloudPersonaPrompt(): String =
        cardPersona?.takeIf { it.isNotBlank() } ?: PersonaPrompts.DEFAULT_PROMPT

    /**
     * 当前对话归属的角色卡 id（记忆 / 状态 / 日记 / 最近对话都按它分目录）。
     * 由 [CardStore.applyActive] 在冷启与切卡时同步设置；默认人格（无角色卡） 用隐藏的 `.builtin`。
     * 一轮开始时捕获到局部变量，回复途中切卡也只写回发起时那张卡。
     */
    @Volatile
    private var memoryCardId: String = MemoryPrompt.BUILTIN_CARD_ID

    fun setMemoryCardId(cardId: String?) {
        memoryCardId = cardId?.trim()?.takeIf { it.isNotEmpty() } ?: MemoryPrompt.BUILTIN_CARD_ID
    }

    /**
     * system prompt = 固定格式规则 + 固定天气行 + 当前生效人格（override > 卡人格 > 内置中性默认）
     * + 中性 few-shot。拼装逻辑抽在纯函数 [PersonaPromptAssembler] 里（JVM 单测直接断言三条路径逐字节结果）。
     */
    private fun systemPromptFor(mode: NoThinkMode): String = systemCache.getOrPut(mode) {
        PersonaPromptAssembler.buildSystem(
            effectivePersona = cardPersona,
            stripNoThink = mode == NoThinkMode.SYSTEM_ONLY || mode == NoThinkMode.NONE,
            formatRules = FORMAT_RULES,
            weatherLead = WEATHER_LEAD,
            defaultBody = PERSONA_BODY,
            noThinkToken = PersonaPrompts.NO_THINK,
            extraFewshotAction = EXTRA_FEWSHOT_ACTION,
            extraFewshotZhInput = EXTRA_FEWSHOT_ZH_INPUT,
        )
    }

    /**
     * 只留人设本体。
     *
     * **不再使用 `PersonaPrompts.DEFAULT_PROMPT` 的整句**：它第二行是
     * 「右は漢字、動作描写禁止」——"右边是汉字"这句真机 4B 会理解成"两边都用汉字"，
     * 左槽因此写中文（2026-12-12 实测 2/3 轮格式崩）。格式约束改由 [FORMAT_RULES] 承担。
     *
     * 2.0 起默认人格去角色化（中性、不含任何角色名），与鸿蒙 2.0.1 的 `DEFAULT_PROMPT` 同句；
     * 卡内人格仍由 `cardPersona` 覆盖。
     *
     * warm KV 快照：native 侧按 system 字符串指纹（内存 `warmSystem` + 磁盘头 `sysHash1/2`）判定复用，
     * 默认人格 / few-shot 变化后 system 必然不同 → 自动重建快照；切卡时 [setCardPersona] 清空本层
     * `systemCache`。这里改文案不会复用旧人格的 KV。
     */
    private val PERSONA_BODY: String = PersonaPrompts.NEUTRAL_PERSONA_BODY

    /**
     * system **最前面**的硬格式规则（可判定的规则，不是风格建议）。
     *
     * 关键一条是「左は日本語：ひらがな・カタカナを必ず含む」—— 这是 [ReplyParser.hasKana]
     * 能直接验证的判据，重试与兜底都按它判。真机教训：
     *  - 「右は漢字」这类描述被 4B 当成"两边都写汉字"；
     *  - 只说「動作描写禁止」压不住括号旁白，必须给正例/反例。
     */
    private val FORMAT_RULES: String = buildString {
        append("【形式】必ず1行だけ: 左=日本語 / 右=簡体字中国語。区切りは |||\n")
        append("【左は日本語】ひらがな・カタカナを必ず含む。漢字だけの中国語文を左に書くのは禁止。\n")
        append("【右は簡体字中国語】\n")
        append("【禁止】()による動作描写・ナレーション・英語・「日本語:」などのラベル・入力の復唱・改行\n")
        append("【例1】こんにちは。|||你好。\n")
        append("【例2】まだ起きてたの。|||你还没睡啊。\n")
        append("【例3】おやすみ。|||晚安。\n")
    }

    /**
     * 第 2 组 few-shot：**用户做了动作 → 角色只用台词回应**（不描写动作）。
     * 用 [PersonaPrompts.TAP_HEAD_USER]（A11 原文 `（頭を撫でられた）`）当 user 段。
     */
    private val EXTRA_FEWSHOT_ACTION: String = buildString {
        append("<|im_end|>\n<|im_start|>user\n").append(PersonaPrompts.TAP_HEAD_USER)
        append("<|im_end|>\n<|im_start|>assistant\n")
        append("はい、なんでしょう？|||嗯，怎么了？")
    }

    /**
     * 第 3 组 few-shot：**用户说中文 → 左槽仍然是日语**。
     * 这正对着真机最常见的失败（`哼，现在是深夜啊。|||…` 左槽中文）。
     */
    private val EXTRA_FEWSHOT_ZH_INPUT: String = buildString {
        append("<|im_end|>\n<|im_start|>user\n").append("今天好累")
        append("<|im_end|>\n<|im_start|>assistant\n")
        append("そうなんだ。ゆっくり休んでね。|||这样啊，好好休息吧。")
    }

    /** 重试时追加到 user 段末尾的指令（真机失败后重来一次用的）。 */
    private val RETRY_HINT: String = "\nもう一度。左は必ず日本語で。"

    /**
     * `/no_think` 放在哪（A/B 用）。Qwen3.5 的 `/no_think` 在 HarmonyOS 版的 prompt 里
     * 同时出现在 system 末尾和 user 末尾（PORT §2.4），但真机 4B 的复读样本里出现过
     * `/no_think` 字面量——需要实测到底哪一处是必要的。
     *
     * | 模式 | system 末尾 | user 末尾 |
     * |---|---|---|
     * | BOTH（默认） | ✓ | ✓ |
     * | USER_ONLY | ✗ | ✓ |
     * | SYSTEM_ONLY | ✓ | ✗ |
     * | NONE | ✗ | ✗（只靠 native 的 `<think>\n\n</think>\n\n>`）|
     *
     * 切换会让 system 变化 → 该模式第一轮重建一次快照（~10 s），之后恢复 snapshot。
     * 调试通道：`--es livetts.debug.nothink both|user|system|none`。
     */
    enum class NoThinkMode { BOTH, USER_ONLY, SYSTEM_ONLY, NONE }

    @Volatile
    var noThinkMode: NoThinkMode = NoThinkMode.BOTH
        private set

    fun setNoThinkMode(mode: NoThinkMode) {
        noThinkMode = mode
        Log.i(TAG, "noThinkMode=$mode")
    }

    /**
     * user 段里带多少"情境"（时间/天气）。**只能靠实验决定**，因为 user 段的每个
     * token 都要在每轮 prefill 里重算（真机实测 ~92 ms/token）。
     *
     * | 模式 | user 段情境 | 预期新增 token |
     * |---|---|---|
     * | FULL  | `今は午後のじゅうななじじゅうなっぷん。外の天気は見えない。` | ~20 |
     * | TIME  | `今は午後。`（小时段，分钟不进 prompt） | ~5 |
     * | NONE  | 无 | 0 |
     *
     * 由调试通道 `--es livetts.debug.context full|time|none` 切换，默认 [ContextMode.TIME]。
     * 分钟级时间只在 `IntentRouter` 的 TIME 意图里出现（那条 0 延迟、不进 LLM），
     * LLM 只需要"现在是深夜/午后"这种语气级信息。
     */
    enum class ContextMode { FULL, TIME, NONE }

    @Volatile
    var contextMode: ContextMode = ContextMode.TIME
        private set

    fun setContextMode(mode: ContextMode) {
        contextMode = mode
        Log.i(TAG, "contextMode=$mode")
    }

    /** 按 [contextMode] 组本轮 user 段的情境。 */
    internal fun buildUserContext(): String {
        val calendar = java.util.Calendar.getInstance()
        val hour = calendar.get(java.util.Calendar.HOUR_OF_DAY)
        val minute = calendar.get(java.util.Calendar.MINUTE)
        return when (contextMode) {
            ContextMode.FULL -> PersonaPrompts.buildContext(hour, minute)
            ContextMode.TIME -> "今は" + timeOfDayJa(hour) + "。"
            ContextMode.NONE -> ""
        }
    }

    /**
     * user 段全文：`(情境)\n[记忆段]\n[最近对话段]\n输入` + `/no_think`（默认）。
     *
     * 与 [PersonaPrompts.buildUser] 逐字节相同，唯一区别是 [noThinkMode] 决定
     * 末尾的 `/no_think` 要不要 —— 那是 A/B 用的：native 拼的 `<think>\n\n</think>\n\n>`
     * 与 `/no_think` 可能重复，需要实测哪个才是"让模型不胡思乱想"的必要条件
     * （A11 记录过：删掉 `/no_think` 输出会崩成 `||| !`，所以默认必须保留）。
     *
     * @param memoryBlock `MemoryStore.promptBlock` 的结果（「关于用户的记忆：…」）；空串不注入
     * @param historyBlock `CardHistory.promptBlock` 的结果（最近 2 轮）；空串不注入
     *
     * 记忆 / 历史按鸿蒙 §4.2 放在 user 前缀（情境 → 记忆 → 最近对话 → 用户文本），
     * **不进 system**：system 是 warm KV 快照的边界，必须每轮逐字节一致。
     * 两段合计预算由 [MemoryPrompt.fitBlocks] 兜底（≤241 字 / 估算 ≤300 token）。
     */
    internal fun buildUserText(
        input: String,
        context: String,
        memoryBlock: String = "",
        historyBlock: String = "",
    ): String {
        val (mem, his) = MemoryPrompt.fitBlocks(memoryBlock, historyBlock)
        val head = PersonaPrompts.buildUserPrefix(context, mem, his)
        val withSuffix = noThinkMode == NoThinkMode.BOTH || noThinkMode == NoThinkMode.USER_ONLY
        return if (withSuffix) head + input + PersonaPrompts.NO_THINK else head + input
    }

    /**
     * 双语兜底：**日语槽里没有假名 = 那不是日语**（真机 4B 实测的中文输入场景）。
     *
     * 判据直接用 A11 已经公开的 [ReplyParser.hasKana]（只认平假名/片假名区），
     * 不在这里重写字符表 —— 与 `ReplyParser.parse` 内部判断"右侧是不是假名"用的是同一个函数。
     *
     * 规则（只影响显示与"要不要念"，不改 raw 输出）：
     *  - jp 有假名 → 原样（正常双语）；
     *  - jp 没有假名、zh 有内容 → 丢掉 jp（否则气泡副行会出现一行中文），主行用 zh；
     *  - jp 没有假名、zh 为空 → 把 jp 当中文放主行（总比空气泡好）。
     *
     * 调用方据此决定要不要送 TTS：jp 为空就不念（TTS 对纯中文本来也只会产出空音频）。
     */
    fun normalizeBilingual(jp: String, zh: String): Pair<String, String> = when {
        jp.isEmpty() -> jp to zh
        ReplyParser.hasKana(jp) -> jp to zh
        zh.isNotBlank() -> "" to zh
        else -> "" to jp
    }

    /** 小时段（与 [PersonaPrompts.buildContext] 的分段一致）。 */
    private fun timeOfDayJa(hour: Int): String = when {
        hour < 6 -> "深夜"
        hour < 12 -> "午前"
        hour < 18 -> "午後"
        else -> "夜"
    }

    /** 渲染当前是否处于"暂停"状态（供日志/设置页对账）。 */
    /** 渲染模式（生成期间"降帧"还是"暂停"由这里的单一状态决定）。 */
    private enum class RenderMode { IDLE, GEN_FPS, PAUSED }

    /** 已下发给页面的渲染模式（避免重复过桥）。 */
    private val appliedMode = java.util.concurrent.atomic.AtomicReference(RenderMode.IDLE)

    /** 生成中（LLM 正在 decode）。 */
    private val generating = AtomicBoolean(false)

    /** 暂停原因：当前不是角色页（对话页/设置页/提醒页盖在上面，渲染纯属空转烧 CPU） */
    private val pausedByUi = AtomicBoolean(false)

    /**
     * 生成期间降到的帧率（用户反馈"思考中人物定住" → 从"暂停"改成"降帧"）。
     *
     * 用户报的问题是：prefill+decode 那 2~7 秒角色完全不动，以为卡死。
     * 20fps 下人物仍在呼吸/眨眼；A10 实测 30fps=48% CPU、暂停=6%。
     */
    private val GEN_FPS = 20

    /**
     * 生成期间保持角色动画（默认 true = 降到 [GEN_FPS]）。
     *
     * false = 老行为（暂停渲染，decode 最快）。用户可在设置页切换；
     * 调试通道 `--es livetts.debug.nopause true` 仍然可以把两者都关掉（A/B 用）。
     */
    @Volatile
    var keepAnimatingDuringGeneration: Boolean = true
        private set

    fun setKeepAnimatingDuringGeneration(enabled: Boolean) {
        if (keepAnimatingDuringGeneration == enabled) return
        keepAnimatingDuringGeneration = enabled
        Log.i(TAG, "keepAnimatingDuringGeneration=$enabled")
        applyRenderMode()
    }

    /** 生成期间是否允许让出渲染（调试 A/B 用）。 */
    @Volatile
    var renderPauseEnabled: Boolean = true
        private set

    fun setRenderPauseEnabled(enabled: Boolean) {
        if (renderPauseEnabled == enabled) return
        renderPauseEnabled = enabled
        Log.i(TAG, "renderPauseEnabled=$enabled")
        applyRenderMode()
    }

    /** 当前应该下发的渲染模式。 */
    private fun computeRenderMode(): RenderMode = when {
        pausedByUi.get() -> RenderMode.PAUSED
        generating.get() && !renderPauseEnabled -> RenderMode.IDLE
        generating.get() && keepAnimatingDuringGeneration -> RenderMode.GEN_FPS
        generating.get() -> RenderMode.PAUSED
        else -> RenderMode.IDLE
    }

    /** 每进程只打一次完整 prompt 字节串（取证用，见 runTurn）。 */
    private var promptDumpLogged = false

    /**
     * 页面切换：不在角色页时暂停渲染。
     *
     * 生成态与页面态是两个独立原因：回到角色页时如果还在 decode，
     * 按当前模式降帧（或暂停）；生成结束后自动回到设置里的帧率。
     */
    fun setUiHidden(hidden: Boolean) {
        // 气泡：切到非角色页 → 立即隐藏并取消隐藏计划（只隐藏 DOM，绝不打断语音）；
        // 隐藏期间的新气泡不渲染，回角色页后旧气泡不复活。与下面的渲染暂停互相独立。
        onMain { bubbleSync.setUiHidden(hidden) }
        if (pausedByUi.getAndSet(hidden) == hidden) return
        applyRenderMode()
    }

    /**
     * 主动关怀是否可以开口：当前没有对话/播报、角色页可见、已有气泡接收方。
     *
     * 与鸿蒙 `VitsHost.isProactiveIdle()` 同口径：不打断正在进行的对话/播放，
     * 也不在设置/对话/提醒页背后偷偷说话（那页看不到角色气泡）。
     */
    fun isProactiveIdle(): Boolean = !busyFlag.get() && !pausedByUi.get() && sink != null

    /**
     * 主动关怀台词：不打断正在进行的对话/播放；与 `IntentRouter` 直答走同一条「气泡 + 朗读」路径
     * （气泡主行中文、副行日语；朗读按角色语言的 [ProactiveUtterance.text]），不写记忆/最近对话。
     *
     * @return true = 已受理（气泡已排队显示，朗读在 voice 队列里）；false = 忙/页面不可见/没接收方，本次丢弃。
     */
    fun sayProactive(context: Context, u: ProactiveUtterance): Boolean {
        if (busyFlag.get() || pausedByUi.get() || sink == null) return false
        if (!busyFlag.compareAndSet(false, true)) return false
        val ctx = context.applicationContext
        setStage("主动关怀")
        convo.execute {
            // 气泡 hold：整个流程期间（气泡 → speak → awaitIdle）不隐藏；finally 释放。
            bubbleHoldBegin()
            try {
                bubble(u.textJa, u.textZh)
                noteReplyEngine(ReplyEngine.LOCAL)
                Voice.resetTurn()
                resumeRenderingForSpeech()
                Voice.speak(ctx, u.text)
                Voice.awaitIdle(20_000)
                Log.i(
                    TAG,
                    "[wire] proactive done: kind=${u.kind} slot=${u.slot} reason=${u.reason} " +
                        "source=${u.source} eventId=${u.eventId}",
                )
            } catch (t: Throwable) {
                Log.e(TAG, "proactive crashed", t)
            } finally {
                bubbleHoldEnd()
                setGenerating(false)
                setStage("")
                busyFlag.set(false)
            }
        }
        return true
    }

    private val main = Handler(Looper.getMainLooper())
    private val convo = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetts-convo")
    }

    // ------------------------------------------------------------------
    // 气泡生命周期（对齐鸿蒙 docs/BUBBLE_TTS_SYNC.md；详见 docs/BUBBLE_TTS_ANDROID.md）
    // ------------------------------------------------------------------

    /**
     * 纯状态机（[BubbleSync]）与宿主接线分离：本对象只负责把各线程的事件按发生顺序
     * post 到主线程（Sink 回调、定时器、气泡显示/隐藏都只在主线程执行）。
     *
     * - 语音入队：Voice.speak 入口（静音/空文本提前返回时不会触发）/ playFiller 入队；
     * - audio-end：Voice.speak / playFiller 的 worker 任务 finally（AudioOut 返回之后）；
     * - hold：runTurn / sayProactive / tapSpeak / longPressReaction 整段流程；
     * - UI 隐藏：setUiHidden(true)（非角色页）立即 hide 并作废旧计划。
     *
     * 状态机只拿得到 [BubbleSync.Renderer]（show / hide），**没有任何**停止 TTS、
     * 音频或 LLM 生成的能力：兜底/超时/隐藏都不会截断语音。
     */
    private val bubbleSync = BubbleSync(
        clock = { SystemClock.elapsedRealtime() },
        scheduler = object : BubbleSync.Scheduler {
            override fun schedule(delayMs: Long, task: Runnable): BubbleSync.Cancellable {
                main.postDelayed(task, delayMs.coerceAtLeast(0L))
                return BubbleSync.Cancellable { main.removeCallbacks(task) }
            }
        },
        renderer = object : BubbleSync.Renderer {
            override fun show(jp: String, zh: String) {
                sink?.bubble(jp, zh)
            }

            override fun hide() {
                sink?.hideBubble()
            }
        },
        logger = { msg -> Log.i(BUBBLE_TAG, msg) },
    )

    /** 气泡语音 id（Voice.speak 与 playFiller 共用），用于去重/忽略重复或旧代次 audio-end。 */
    private val bubbleSpeechSeq = AtomicLong(0L)

    private fun nextBubbleSpeechId(): Long = bubbleSpeechSeq.incrementAndGet()

    /** 语音段真正进入队列（调用线程任意）。 */
    private fun bubbleSpeechQueued(id: Long) {
        main.post { bubbleSync.speechQueued(id) }
    }

    /**
     * 语音段结束 = audio-end（AudioOut 播完 / 失败 / 被静音丢弃）。
     * 必须在 Voice 的 finally 里、`pending` 递减并 notifyAll **之前**调用，保证主线程
     * 队列里 speech-end 排在 runTurn 的 hold-end 之前。
     */
    private fun bubbleSpeechEnded(id: Long, hadAudio: Boolean) {
        main.post { bubbleSync.speechEnded(id, hadAudio) }
    }

    private fun bubbleHoldBegin() {
        main.post { bubbleSync.holdBegin() }
    }

    private fun bubbleHoldEnd() {
        main.post { bubbleSync.holdEnd() }
    }

    /** 已在主线程就直接执行（保持与已入队主线程消息的先后关系），否则 post。 */
    private fun onMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun setStage(text: String) {
        stage = text
        val s = sink
        main.post { s?.status(text) }
    }

    /** 生成开始/结束：统一走 [applyRenderMode]（暂停模式 / 降帧模式都在这里决定）。 */
    private fun setGenerating(active: Boolean) {
        if (generating.getAndSet(active) == active) return
        applyRenderMode()
    }

    /**
     * 把当前 [RenderMode] 下发给页面（只在模式真的变化时过桥）。
     * [force] = 渲染页刚被重建（切卡 / 换渲染后端）时强制重发一次当前模式，
     * 否则新 WebView 不知道「当前不在角色页 / 正在生成」而按满帧空转。
     */
    fun applyRenderMode(force: Boolean = false) {
        val mode = computeRenderMode()
        if (appliedMode.getAndSet(mode) == mode && !force) return
        val s = sink
        Log.i(
            TAG,
            "render mode=$mode (gen=${generating.get()} ui=${pausedByUi.get()} " +
                "keepAnim=$keepAnimatingDuringGeneration pauseAllowed=$renderPauseEnabled)",
        )
        main.post {
            when (mode) {
                RenderMode.PAUSED -> s?.setRenderPaused(true)
                RenderMode.GEN_FPS -> {
                    // 必须先解除暂停，否则只设帧率不会恢复 ticker
                    s?.setRenderPaused(false)
                    s?.setTargetFps(GEN_FPS)
                }
                RenderMode.IDLE -> {
                    s?.setRenderPaused(false)
                    s?.setTargetFps(0) // 0 = 跟随设置里的「动画流畅度」
                }
            }
        }
    }

    /** 出声前必须恢复完整帧率（口型要动）。 */
    private fun resumeRenderingForSpeech() {
        setGenerating(false)
    }

    private fun bubble(jp: String, zh: String) {
        // Sink 未绑定时与旧行为一致：不显示、不进入状态机。
        if (sink == null) return
        main.post { bubbleSync.show(jp, zh) }
    }

    private fun motion(group: String) {
        val s = sink ?: return
        main.post { s.motion(group) }
    }

    private fun mood(name: String) {
        val s = sink ?: return
        main.post { s.mood(name) }
    }

    // ------------------------------------------------------------------
    // 用户输入
    // ------------------------------------------------------------------

    /**
     * 处理一句用户输入。**立即返回**；结果全部通过 [Sink] 与日志体现。
     *
     * @param text 用户原话（中文/日语都行；意图层自己会判）
     */
    fun submit(context: Context, text: String) {
        submit(context, text, remember = true)
    }

    /**
     * @param remember 是否算作一轮真实用户对话（写最近对话 / 记忆 / 日记 / 状态）。
     *   长按摸头 / 戳肩也走 LLM 链路，但按规范 §3.1 / §4.2 不计入、也不注入记忆与历史。
     */
    private fun submit(context: Context, text: String, remember: Boolean) {
        val input = text.trim()
        if (input.isEmpty()) return
        if (!busyFlag.compareAndSet(false, true)) {
            Log.i(TAG, "submit ignored (busy): $input")
            setStage("上一条还没说完")
            return
        }
        val ctx = context.applicationContext
        // 在提交时捕获发起卡：回复途中切卡，落盘仍写回这张卡，不串到新卡。
        val convCardId = memoryCardId
        setStage("思考中…")
        convo.execute {
            try {
                runTurn(ctx, input, if (remember) convCardId else "", remember)
            } catch (t: Throwable) {
                Log.e(TAG, "turn crashed", t)
                setStage("这一轮出错了：${t.javaClass.simpleName}: ${t.message}")
            } finally {
                Voice.flushStatus()
                // 兜底：这一轮无论怎么结束（异常/超时/取消），渲染都必须恢复，
                // 绝不能让角色永久冻在最后一帧。
        setGenerating(false)
                setStage("")
                busyFlag.set(false)
                Log.i(TAG, "turn idle: ${LlmSession.describe()}")
            }
        }
    }

    /**
     * 一轮对话的气泡 hold 外壳：从入口（NL 提醒 / 意图直答 / 云端 / 本地流式）到最后一句
     * 语音播完（各分支的 awaitIdle）整段持有，finally 必释放。流式多句之间的空档
     * （上句 audio-end 已到、下句还在生成）holds>0，气泡不闪、不提前隐藏。
     *
     * 注意：这里只影响气泡生命周期，不改变 busy / generating / Voice 队列语义。
     */
    private fun runTurn(ctx: Context, input: String, convCardId: String, remember: Boolean) {
        bubbleHoldBegin()
        try {
            runTurnBody(ctx, input, convCardId, remember)
        } finally {
            bubbleHoldEnd()
        }
    }

    private fun runTurnBody(ctx: Context, input: String, convCardId: String, remember: Boolean) {
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "turn start: \"$input\" ${LlmSession.describe()}")

        // ---- 0) 自然语言提醒 / 闹钟 / 日程（先在 IntentRouter 之前拦截）----
        // 「下周二下午3点开会」没有「提醒」关键词，只有 NL 解析认得出；「明天下午3点天气怎么样」
        // 不会被接管（none → 不拦截），继续走 IntentRouter → 天气直答。
        // 命中后不进 LLM，气泡 + 朗读一句话确认/追问（与 IntentRouter 直答同一条路径）。
        if (NlReminderService.shouldIntercept(input)) {
            val nr = try {
                NlReminderService.handle(ctx, input)
            } catch (t: Throwable) {
                Log.e(TAG, "nlreminder crashed", t)
                bubble("ごめんね、うまくいかなかったわ。", "提醒助手出错了：${t.message}")
                noteReplyEngine(ReplyEngine.LOCAL)
                setStage("提醒失败")
                Voice.resetTurn()
                resumeRenderingForSpeech()
                Voice.speak(ctx, "ごめんね、うまくいかなかったわ。")
                Voice.awaitIdle(20_000)
                return
            }
            Log.i(
                TAG,
                "nlreminder: action=${nr.action} handled=${nr.handled} ok=${nr.ok} " +
                    "reason=${nr.reason} at=${nr.at} repeat=${nr.repeat}",
            )
            bubble(nr.confirmJa, nr.confirmText)
            noteReplyEngine(ReplyEngine.LOCAL)
            setStage("提醒")
            Voice.resetTurn()
            resumeRenderingForSpeech()
            val speakStart = SystemClock.elapsedRealtime()
            Voice.speak(ctx, nr.confirmJa)
            Voice.awaitIdle(20_000)
            lastTiming = "intent=nlreminder action=${nr.action} ok=${nr.ok} " +
                "speak=${SystemClock.elapsedRealtime() - speakStart}ms total=${SystemClock.elapsedRealtime() - t0}ms"
            return
        }

        // ---- 1) 意图优先（命中就绝不进 LLM）----
        // 云端就绪时，天气交给云端（auto 走 weather 工具 / prompt 走注入）；时间/日期/提醒等仍本地直答。
        val cloudActive = CloudLlm.ready(ctx)
        val intentT0 = SystemClock.elapsedRealtime()
        val route = IntentRouter.route(input)
        val intentMs = SystemClock.elapsedRealtime() - intentT0
        Log.i(
            TAG,
            "intent=${route.intent.id} hit=${route.hit} intentMs=$intentMs " +
                "ja=\"${route.ja}\" zh=\"${route.zh}\"",
        )
        if (route.hit && !(cloudActive && route.intent == Intent.WEATHER)) {
            var ja = route.ja
            var zh = route.zh
            // ---- 执行侧：闹钟 / 提醒（"她答应了就得做到"）----
            // 用户说「明天早上八点叫我」，IntentRouter 只会返回占位台词「稍等」。
            // 如果这层不执行，她说完"稍等"就什么都不发生 —— 比听不懂更糟（lead 验收项）。
            when (route.intent) {
                Intent.ALARM, Intent.REMINDER -> {
                    val (ejp, ezh) = executeReminderSkill(ctx, input, route.intent == Intent.ALARM)
                    ja = ejp
                    zh = ezh
                }
                Intent.BATTERY, Intent.OPEN_APP -> {
                    // 这两个还没有执行侧：如实记日志，台词仍是占位（不假成功）
                    Log.w(TAG, "skill not implemented yet: ${route.intent.id} input=\"$input\"")
                    onSkill?.let { hook -> main.post { runCatching { hook(route.intent, input) } } }
                }
                else -> Unit
            }
            bubble(ja, zh)
            noteReplyEngine(ReplyEngine.LOCAL)
            setStage("意图：${route.intent.id}")
            Voice.resetTurn()
            resumeRenderingForSpeech()
            val speakStart = SystemClock.elapsedRealtime()
            Voice.speak(ctx, ja)
            Voice.awaitIdle(20_000)
            val speakMs = SystemClock.elapsedRealtime() - speakStart
            val total = SystemClock.elapsedRealtime() - t0
            lastTiming = "intent=${route.intent.id} intentMs=$intentMs " +
                "tts=${Voice.summaryText()} total=${total}ms"
            Log.i(
                TAG,
                "[wire] turn done (intent): input=\"$input\" intent=${route.intent.id} " +
                    "ja=\"$ja\" zh=\"$zh\" " +
                    "intentMs=$intentMs speakMs=$speakMs ${Voice.summaryText()} total=${total}ms",
            )
            return
        }

        // ---- 1.4) 云端对话（联网模式 + 配置完整 + Key + 隐私同意）----
        // 放在本地 NO_MODEL 检查之前：云端不占本地 LLM 内存，本地模型没就绪也能聊。
        // 失败时按 fallbackLocal / 本地模型状态决定：回落本地（继续走下面的本地链路并提示）或明确报错。
        if (cloudActive) {
            val cloudResult = runCloudTurn(ctx, input, remember, convCardId, t0, route.intent.id, intentMs)
            if (cloudResult != CloudTurnResult.FALLBACK_LOCAL) return
        }

        // ---- 1.45) 选了联网模式但云端尚未配置完成：明确引导去设置，不静默用本地 / 不假装云端可用 ----
        // 云端就绪要求「联网模式 + 配置完整 + API Key + 隐私同意」；任一不满足且当前是联网模式时，
        // 自由对话在这里给出可操作提示；本地直答意图（时间/日期等）仍在上面照常工作。
        if (InferenceMode.isCloud(ctx)) {
            Log.w(TAG, "turn refused: cloud mode selected but cloud not ready")
            bubble(
                "クラウドのじゅんびが まだできてないみたい。",
                "当前为联网模式，但云端对话还没有配置好。" +
                    "请到「设置 → 云端对话」填写 Base URL、模型和 API Key，并同意云端隐私说明；" +
                    "也可以在那里切回本地模式。",
            )
            setStage("联网模式未就绪：请到「设置 → 云端对话」配置（或在云端对话页切回本地模式）")
            return
        }

        // ---- 1.5) 没有模型：**绝不静默**（lead 验收项）----
        //
        // 全新用户打开 App 是"形象正常 + TTS 就绪 + 没有本地模型"。此时用户打字发送，
        // 旧行为是 `generate refused` 只写进日志，界面什么都不发生 —— 最糟的失败方式。
        // 现在：角色口吻说一句 + 状态行给出可操作提示，然后直接返回，不进 LLM 流程。
        if (LlmSession.status.state == LlmSession.State.NO_MODEL) {
            Log.w(TAG, "turn refused: NO_MODEL，给用户明确提示（不再静默）")
            bubble("まだ準備ができてないの。", "人家还没准备好呢。需要先放一个本地模型。")
            noteReplyEngine(ReplyEngine.LOCAL)
            setStage("需要先放一个本地模型：设置 → 本地模型（或把 .gguf 放进 models/）")
            Voice.resetTurn()
            Voice.speak(ctx, "まだ準備ができてないの。")
            Log.i(TAG, "[wire] turn done (no model): input=\"$input\"")
            return
        }

        // ---- 2) LLM 流式 ----
        val system = systemPrompt
        // 每轮都打一行 system 指纹：取证"两个入口/每一轮送进 native 的 system 完全一致"
        Log.i(
            TAG,
            "llm system: chars=${system.length} hash=${system.hashCode()} (constant) " +
                "renderPause=$renderPauseEnabled contextMode=$contextMode",
        )
        val hm = buildUserContext()
        // 每轮从磁盘读本卡记忆 / 最近对话（小文件），用户删除后下一轮立即生效。
        // 长按动作（remember=false）不注入，保持与鸿蒙长按路径一致。
        val memBlock = if (remember) MemoryStore.promptBlock(ctx.filesDir, convCardId) else ""
        val hisBlock = if (remember) CardHistory.promptBlock(ctx.filesDir, convCardId) else ""
        val user = buildUserText(input, hm, memBlock, hisBlock)
        Log.i(
            TAG,
            "llm user part: contextChars=${hm.length} userChars=${user.length} " +
                "memoryChars=${memBlock.length} historyChars=${hisBlock.length} " +
                "mode=$contextMode noThink=$noThinkMode",
        )
        // 一次性打出**完整 prompt 的字节序列**（按 A9 的 native 模板重建）。
        // native 侧也有一套（`prompt cost:` / `prompt bytes:`，见 llama_jni.cpp 的
        // LogPromptCostOnce），但它只在 .so 重新编译后才在设备上；这里先在 Kotlin 侧
        // 落一份可对账的证据，格式与 PORT §2.4 一致。
        if (!promptDumpLogged) {
            promptDumpLogged = true
            // 记忆 / 历史原文不写日志（规范 §6）：对账 dump 里只保留长度占位。
            val dumpUser = if (remember && (memBlock.isNotEmpty() || hisBlock.isNotEmpty())) {
                buildUserText(
                    input,
                    hm,
                    if (memBlock.isEmpty()) "" else "<memory:${memBlock.length} chars>",
                    if (hisBlock.isEmpty()) "" else "<history:${hisBlock.length} chars>",
                )
            } else {
                user
            }
            val prompt = buildString {
                append("<|im_start|>system\n").append(system).append("<|im_end|>\n")
                append("<|im_start|>user\n").append(dumpUser).append("<|im_end|>\n")
                append("<|im_start|>assistant\n").append(ASSISTANT_PREFIX)
            }
            Log.i(TAG, "prompt chars=${prompt.length} bytes=<<<" +
                prompt.replace("\n", "\\n") + ">>>")
        }
        Voice.resetTurn()
        val llmStart = SystemClock.elapsedRealtime()
        var firstSentenceMs = -1L
        var lastBubbleAt = 0L
        var lastBubbleText = ""
        val spoken = java.util.concurrent.atomic.AtomicReference("")
        val resultRef =
            java.util.concurrent.atomic.AtomicReference<LlmSession.GenerateResult?>(null)

        /**
         * 跑一次生成并等它结束；返回结果（null = 未受理）。
         *
         * [guard] 打开时做"格式兜底早停"：模型在写中文动作旁白/复读输入时，
         * 不等到 30 token 跑完才后悔 —— 判据是"还没有 `|||` + 没有假名 + 出现括号"，
         * 一命中就 `LlmSession.stop()`，外层立刻重来一次（采样是随机的，重来常能过）。
         */
        fun attemptLlm(attemptNo: Int, guard: Boolean, userText: String): LlmSession.GenerateResult? {
            val doneLatch = java.util.concurrent.CountDownLatch(1)
            resultRef.set(null)
            val listener = object : LlmSession.GenerateListener {
                override fun onPartial(text: String) {
                    // ---- 格式兜底：两个检查点，早停 ----
                    if (guard && !text.contains(ReplyParser.SEPARATOR)) {
                        val kana = ReplyParser.hasKana(text)
                        val hit1 = text.length >= CHAR_CHECKPOINT_1 && !kana
                        val hit2 = text.length >= CHAR_CHECKPOINT_2
                        if (hit1 || hit2) {
                            Log.i(
                                TAG,
                                "format guard: abort attempt #$attemptNo " +
                                    "cp=${if (hit1) 1 else 2} len=${text.length} kana=$kana " +
                                    "raw=<<<$text>>>",
                            )
                            LlmSession.stop()
                        }
                    }
                    val parsed = ReplyParser.parse(text, done = false)
                    if (parsed.isEmpty) return
                    val (jp, zh) = normalizeBilingual(parsed.jp, parsed.zh)
                    // 气泡节流：120 ms 或文本变化才推（WebView 的桥调用在主线程）
                    val now = SystemClock.elapsedRealtime()
                    val line = zh.ifEmpty { jp }
                    if (line != lastBubbleText && (now - lastBubbleAt >= 120 || lastBubbleAt == 0L)) {
                        lastBubbleAt = now
                        lastBubbleText = line
                        bubble(jp, zh)
                    }
                    // 首句完整且与上次不同 → 念（只念第一句，与 ReplyParser 的切句一致）。
                    // 括号没闭合时先不念：小模型常先吐「(ハッ！」这类动作描写，等右括号到了
                    // ReplyParser 才会把它剥掉（实测念出「(ハッ！」这种半截台词）。
                    // **没有 `|||` 时一律不念**：那说明模型还在写旁白/独白，念出来就是
                    // "她在念旁白"（真机失败样本 `(深夜の部屋で…) 何？` 就是这样）。
                    if (!text.contains(ReplyParser.SEPARATOR)) return
                    if (unclosedBrackets(text) > 0) return
                    if (ReplyParser.isSentenceComplete(jp) && jp != spoken.get()) {
                        spoken.set(jp)
                        if (firstSentenceMs < 0) {
                            firstSentenceMs = SystemClock.elapsedRealtime() - llmStart
                            Log.i(TAG, "first complete sentence in ${firstSentenceMs} ms: \"$jp\"")
                        }
                        setStage("正在说话…")
                        Voice.speak(ctx, jp)
                    }
                }

                override fun onDone(result: LlmSession.GenerateResult) {
                    try {
                        resultRef.set(result)
                        val parsed = ReplyParser.parse(result.raw, done = true)
                        if (parsed.isEmpty) {
                            Log.w(TAG, "empty reply: raw=<<<${result.raw}>>> err=${result.error}")
                            if (result.error != null) setStage("生成失败：${result.error}")
                            return
                        }
                        val (jp, zh) = normalizeBilingual(parsed.jp, parsed.zh)
                        noteReplyEngine(ReplyEngine.LOCAL)
                        // 收尾：还没念过的最后一句也要念（模型可能一直没吐句号）
                        if (jp.isNotEmpty() && jp != spoken.get()) {
                            spoken.set(jp)
                            if (firstSentenceMs < 0) {
                                firstSentenceMs = SystemClock.elapsedRealtime() - llmStart
                            }
                            Voice.speak(ctx, jp)
                        }
                        // 收尾气泡：中文主行；zh 缺失时退回 jp（气泡主行不能是空的）
                        bubble(jp, zh)
                        Log.i(
                            TAG,
                            "reply parsed: jp=\"$jp\" zh=\"$zh\" err=${result.error} " +
                                "raw=<<<${result.raw}>>>",
                        )
                    } finally {
                        doneLatch.countDown()
                    }
                }
            }
            if (!LlmSession.generate(system, userText, LlamaNativeMaxTokens, listener)) return null
            val doneInTime =
                doneLatch.await(TURN_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!doneInTime) {
                Log.w(TAG, "attempt #$attemptNo timeout after ${TURN_TIMEOUT_MS} ms; stopping")
                LlmSession.stop()
            }
            Voice.awaitIdle(60_000)
            return resultRef.get()
        }

        // 生成期间暂停 Live2D 渲染：把 CPU 让给 llama / 音频线程。
        // 出声那一刻由 Voice.speakSegment 恢复（口型要动）；这里 finally 再兜一次。
        setGenerating(true)
        try {
            var finalRaw = ""
            for (attempt in 1..MAX_LLM_ATTEMPTS) {
                val attemptUser = if (attempt == 1) user else user + RETRY_HINT
                val result = attemptLlm(attempt, guard = attempt < MAX_LLM_ATTEMPTS, userText = attemptUser)
                if (result == null) {
                    setStage("本地模型未就绪：设置 → 本地模型")
                    Log.w(TAG, "LLM refused: ${LlmSession.describe()}")
                    bubble("まだ準備ができてないの。", "人家还没准备好呢。需要先放一个本地模型。")
                    noteReplyEngine(ReplyEngine.LOCAL)
                    return
                }
                finalRaw = result.raw
                val bad = isBadBilingualFormat(result.raw)
                Log.i(
                    TAG,
                    "llm attempt #$attempt len=${result.raw.length} badFormat=$bad " +
                        "err=${result.error}",
                )
                if (!bad || attempt == MAX_LLM_ATTEMPTS) break
                Log.i(TAG, "format retry: attempt #${attempt + 1} (previous raw=<<<${result.raw}>>>)")
                spoken.set("")
            }
            if (finalRaw.isNotEmpty()) Log.i(TAG, "llm final raw=<<<$finalRaw>>>")
            // 两次都不合格 → 用台词库兜底：日语台词保证"她一定会说话"，
            // 气泡副行用模型给出的中文（有就留着，没有才用台词库自带的）。
            // 绝不把旁白/独白留在气泡里，也绝不念它。
            var fallbackLine: PersonaLine? = null
            var fallbackZh = ""
            if (finalRaw.isNotEmpty() && isBadBilingualFormat(finalRaw)) {
                val parsedBad = ReplyParser.parse(finalRaw, done = true)
                val modelZh = parsedBad.zh.ifBlank {
                    if (!ReplyParser.hasKana(parsedBad.jp)) parsedBad.jp else ""
                }
                val line = LineBank.random()
                fallbackLine = line
                fallbackZh = modelZh.ifBlank { line.zh }
                Log.w(
                    TAG,
                    "format fallback: both attempts malformed, LineBank key=${line.key} " +
                        "ja=\"${line.text}\" modelZh=\"$modelZh\" raw=<<<$finalRaw>>>",
                )
                bubble(line.text, fallbackZh)
                noteReplyEngine(ReplyEngine.LOCAL)
                Voice.speak(ctx, line.text)
                Voice.awaitIdle(30_000)
            }
            // ---- 一轮正常完成：落盘最近对话 → 记忆抽取/摘要 → 当天日记 → 角色状态 ----
            // 只有在回复真的生成并播完之后才写；意图 / 无模型降级在更早的分支已 return，
            // 长按（remember=false）不计入。写回提交时捕获的 convCardId，串不了新卡。
            val finalReply = if (fallbackLine != null) {
                // 与上面的兜底气泡同一份台词：用台词库那句当这次回复。
                fallbackLine.text to fallbackZh
            } else if (finalRaw.isNotEmpty()) {
                val parsedFinal = ReplyParser.parse(finalRaw, done = true)
                if (parsedFinal.isEmpty) {
                    "" to ""
                } else {
                    normalizeBilingual(parsedFinal.jp, parsedFinal.zh)
                }
            } else {
                "" to ""
            }
            if (remember && (finalReply.first.isNotEmpty() || finalReply.second.isNotEmpty())) {
                val saved = MemoryRecorder.recordTurn(
                    ctx.filesDir, convCardId, input, finalReply.first, finalReply.second,
                )
                if (saved) {
                    // 只有当前仍展示这张卡时才通知面板刷新；旧卡已落盘，切回即可见。
                    if (convCardId == memoryCardId) MemoryEvents.notifyChanged(convCardId)
                    Log.i(TAG, "memory saved: card=$convCardId talk=${input.length} chars")
                } else {
                    Log.w(TAG, "memory save failed: card=$convCardId")
                }
            }
            val llmMs = SystemClock.elapsedRealtime() - llmStart
            val total = SystemClock.elapsedRealtime() - t0
            val stats = LlmSession.lastStats()
            val stat = parseStats(stats)
            lastTiming = "intentMs=$intentMs firstToken=${stat.first} prefill=${stat.prefill} " +
                "decode=${stat.decode} firstSentence=${firstSentenceMs} " +
                "${Voice.summaryText()} llm=$llmMs total=${total}ms"
            Log.i(
                TAG,
                "[wire] turn done (llm): input=\"$input\" intent=${route.intent.id} " +
                    "intentMs=$intentMs firstToken=${stat.first} prefill=${stat.prefill} " +
                    "decode=${stat.decode} firstSentenceMs=$firstSentenceMs " +
                    "${Voice.summaryText()} llmTotal=${llmMs}ms total=${total}ms stats=[$stats]",
            )
        } finally {
        setGenerating(false)
        }
    }

    // ------------------------------------------------------------------
    // 云端对话链路（对齐 CLOUD_LLM.md §6/§7）
    // ------------------------------------------------------------------

    private enum class CloudTurnResult { DONE, FALLBACK_LOCAL }

    /**
     * 一轮云端对话（阻塞直到结束或判定回落）。成功：流式句子直接 TTS，收尾气泡 + 记忆落盘；
     * 失败：不回落则气泡/状态明确报错并返回 DONE；可回落且本地模型就绪则提示「云端失败，已切本地」并返回 FALLBACK_LOCAL，
     * 由调用方继续执行本地 LLM 链路（同一 busy 占用内）。
     */
    private fun runCloudTurn(
        ctx: Context,
        input: String,
        remember: Boolean,
        convCardId: String,
        t0: Long,
        intentId: String,
        intentMs: Long,
    ): CloudTurnResult {
        val engine = CloudLlm.get(ctx)
        val cloudT0 = SystemClock.elapsedRealtime()
        val spoken = java.util.concurrent.atomic.AtomicReference("")
        var firstSentenceMs = -1L
        var finalJa = ""
        var finalZh = ""
        var sawDone = false
        val handlers = object : CloudChatHandlers {
            override fun onSentence(sentence: String) {
                if (sentence.isBlank()) return
                if (firstSentenceMs < 0) firstSentenceMs = SystemClock.elapsedRealtime() - cloudT0
                spoken.set(sentence)
                setStage("正在说话…")
                Voice.speak(ctx, sentence)
            }

            override fun onDone(ja: String, zh: String) {
                sawDone = true
                val (jp, zhN) = normalizeBilingual(ja, zh)
                finalJa = jp
                finalZh = zhN
                if (jp.isNotEmpty() && jp != spoken.get()) {
                    spoken.set(jp)
                    if (firstSentenceMs < 0) firstSentenceMs = SystemClock.elapsedRealtime() - cloudT0
                    Voice.speak(ctx, jp)
                }
                bubble(jp, zhN)
            }

            override fun onError(message: String) {
                // 错误文案由引擎返回值携带；这里只记录，统一走下面的失败分支。
                Log.i(TAG, "cloudllm: onError len=${message.length}")
            }

            override fun onStatus(text: String) {
                setStage(text)
            }
        }
        setStage("正在等待云端回复…")
        Voice.resetTurn()
        val raw = try {
            engine.chatStream(input, buildUserContext(), handlers)
        } catch (t: Throwable) {
            Log.e(TAG, "cloudllm: turn crashed ${t.javaClass.simpleName}")
            CloudCallResult(ok = false, kind = "protocol", userMessage = "云端响应解析失败")
        }
        if (raw.ok && sawDone) {
            noteReplyEngine(ReplyEngine.CLOUD)
            Voice.awaitIdle(60_000)
            if (remember && (finalJa.isNotEmpty() || finalZh.isNotEmpty())) {
                val saved = MemoryRecorder.recordTurn(
                    ctx.filesDir, convCardId, input, finalJa, finalZh,
                )
                if (saved) {
                    if (convCardId == memoryCardId) MemoryEvents.notifyChanged(convCardId)
                    Log.i(TAG, "memory saved (cloud): card=$convCardId talk=${input.length} chars")
                } else {
                    Log.w(TAG, "memory save failed (cloud): card=$convCardId")
                }
            }
            val total = SystemClock.elapsedRealtime() - t0
            lastTiming = "intent=$intentId intentMs=$intentMs cloud firstSentence=$firstSentenceMs " +
                "${Voice.summaryText()} cloud=${raw.ms}ms toolRounds=${raw.toolRounds} " +
                "mode=${raw.mode} total=${total}ms"
            Log.i(
                TAG,
                "[wire] turn done (cloud): inputLen=${input.length} intent=$intentId " +
                    "cloudMs=${raw.ms} firstSentenceMs=$firstSentenceMs toolRounds=${raw.toolRounds} " +
                    "mode=${raw.mode} total=${total}ms",
            )
            return CloudTurnResult.DONE
        }
        // 成功但没收到 onDone（例如回调被异常打断）按空回复处理。
        val result = if (raw.ok && !sawDone) {
            CloudCallResult(false, "empty", raw.status, "云端没有返回内容", raw.ms, raw.toolRounds, raw.mode)
        } else {
            raw
        }
        val config = engine.currentConfig()
        val localReady = LlmSession.status.state != LlmSession.State.NO_MODEL
        val decision = decideFallback(result, config.fallbackLocal, localReady)
        Log.i(
            TAG,
            "cloudllm: fail kind=${result.kind} status=${result.status} ms=${result.ms} " +
                "fallback=${config.fallbackLocal} localReady=$localReady decision=$decision",
        )
        if (decision == FallbackDecision.LOCAL) {
            // 提示「云端失败，已切本地」，随后继续执行本地 LLM 链路补全回复。
            setStage(CLOUD_LLM_FALLBACK_NOTICE)
            bubble("ごめんね、いま つながらないみたい。", CLOUD_LLM_FALLBACK_NOTICE)
            Log.i(TAG, "cloudllm: fallback to=local kind=${result.kind} status=${result.status} ms=${result.ms}")
            return CloudTurnResult.FALLBACK_LOCAL
        }
        val message = fallbackErrorMessage(result, config.fallbackLocal, localReady)
        Log.i(TAG, "cloudllm: error kind=${result.kind} status=${result.status} msgLen=${message.length}")
        bubble("ごめんね、いま つながらないみたい。", message)
        setStage("云端对话失败：$message")
        Voice.resetTurn()
        resumeRenderingForSpeech()
        Voice.speak(ctx, "ごめんね、いま つながらないみたい。")
        Voice.awaitIdle(20_000)
        lastTiming = "intent=$intentId intentMs=$intentMs cloudFailed kind=${result.kind} " +
            "ms=${result.ms} total=${SystemClock.elapsedRealtime() - t0}ms"
        return CloudTurnResult.DONE
    }

    // ------------------------------------------------------------------
    // 轻点角色 / 长按（台词库）
    // ------------------------------------------------------------------

    /**
     * 轻点角色说一句台词：`LineBank.tapHead()/tapBody()` → 气泡 + 动作 + TTS（带口型）。
     *
     * 逻辑与 [submit] 一样放在这里，理由是「点角色说话」以后也要复用（自动待机台词、
     * 提醒预览）。UI 只传"点了头还是身体"。
     */
    fun tapSpeak(context: Context, head: Boolean) {
        if (!busyFlag.compareAndSet(false, true)) {
            Log.i(TAG, "tapSpeak ignored (busy)")
            return
        }
        val ctx = context.applicationContext
        val tapCardId = memoryCardId
        convo.execute {
            bubbleHoldBegin()
            try {
                val line: PersonaLine = if (head) LineBank.tapHead() else LineBank.tapBody()
                val group = if (head) "TapHead" else "TapBody"
                val t0 = SystemClock.elapsedRealtime()
                Log.i(
                    TAG,
                    "tap ${if (head) "head" else "body"}: key=${line.key} " +
                        "ja=\"${line.text}\" zh=\"${line.zh}\" source=${LineBank.source()}",
                )
                bubble(line.text, line.zh)
                noteReplyEngine(ReplyEngine.LOCAL)
                motion(group)
                // 轻点台词也更新「最近心情」（来源与驱动 Live2D 的同一套词表）；不计对话轮数。
                MemoryRecorder.observeMood(ctx.filesDir, tapCardId, line.text)
                if (tapCardId == memoryCardId) MemoryEvents.notifyChanged(tapCardId)
                Voice.resetTurn()
                resumeRenderingForSpeech()
                Voice.speak(ctx, line.text)
                Voice.awaitIdle(20_000)
                val total = SystemClock.elapsedRealtime() - t0
                lastTiming = "tap intentMs=0 ${Voice.summaryText()} total=${total}ms"
                Log.i(TAG, "[wire] tap done: key=${line.key} ${Voice.summaryText()} total=${total}ms")
            } catch (t: Throwable) {
                Log.e(TAG, "tapSpeak crashed", t)
            } finally {
                bubbleHoldEnd()
        setGenerating(false)
                setStage("")
                busyFlag.set(false)
            }
        }
    }

    /**
     * 停掉生成（不打断正在播的音频：TTS 队列会把这一句播完）。
     * 气泡不在 stop() 里立即隐藏：正在播的语音由 audio-end 收尾，刚显示的内容由
     * 各流程 finally 的 hold-end（无语音则兜底）收尾；这里没有任何打断语音的动作。
     */
    fun stop() {
        LlmSession.stop()
        CloudLlm.peek()?.stop()
    }


    /**
     * 执行侧：把「明天早上八点叫我」真正落到系统闹钟。
     *
     * 三条硬要求（lead 验收）：
     *  1. **真的注册**：`ReminderScheduler.scheduleOneShot` → `AlarmManager.setExactAndAllowWhileIdle`
     *     （ALARM 意图用 `setAlarmClock`，状态栏会出现闹钟图标）；
     *  2. **成功后用真实结果替换占位台词**：`あしたのあさ、はちじにセットしたわ。|||明天 08:00 设好了。`
     *     —— 日语侧全假名（G2P 会丢阿拉伯数字），中文侧可以用数字；
     *  3. **失败如实说**：解析不出时间 → 问「几点？」；时间已过 / 超过 7 天 / 精确闹钟权限没给
     *     → 把 `ScheduleResult.Failed.message` 原样放进中文气泡，**绝不说"好了"**。
     *
     * @return (日语台词, 中文台词)
     */
    private fun executeReminderSkill(
        ctx: Context,
        input: String,
        alarmStyle: Boolean,
    ): Pair<String, String> {
        val parsed = TimeParser.parse(input)
        if (parsed == null) {
            Log.i(TAG, "skill ${if (alarmStyle) "alarm" else "reminder"}: no parseable time in \"$input\"")
            return "何時にするの？" to "几点？"
        }
        val text = "到时间啦（${parsed.labelZh}）"
        // 记账版：分配单调递增 seq + 写进 reminders.json 的 pending（提醒页可见可取消、开机可重排）
        val result = ReminderScheduler.scheduleOneShotRecorded(
            context = ctx,
            triggerAtMillis = parsed.triggerAtMillis,
            title = "角色提醒",
            text = text,
            asAlarmClock = alarmStyle,
        )
        return when (result) {
            is ScheduleResult.Ok -> {
                Log.i(
                    TAG,
                    "skill ${if (alarmStyle) "alarm" else "reminder"} OK: " +
                        "${parsed.labelZh} at=${parsed.triggerAtMillis}（已记账，提醒页可见可取消）",
                )
                "${parsed.labelJa}セットしたわ。" to "${parsed.labelZh} 设好了。"
            }
            is ScheduleResult.Failed -> {
                Log.w(TAG, "skill failed: ${result.code} ${result.message}")
                "ごめん、セットできなかったわ。" to "没设成：${result.message}"
            }
        }
    }

    /**
     * 长按角色 = **就地互动，不导航**（用户明确否掉了"长按进对话"）。
     *
     * 做三件事：动作 + 情绪 + 一句台词气泡。**不念**：长按是轻量的即兴互动，
     * 出声会打断正在进行的流程（而且 TTS 一响就是 1~3 s）。
     * 完整对话只走角色页右上角「对话」按钮这一个明确入口。
     *
     * 也不占用 [busy]：这是一个纯 UI 反馈，没有生成、没有播放，随时可以再点。
     */
    /**
     * 长按 = 一次 LLM 互动（用户要求"每次反应都不一样"，不能抽台词库）。
     *
     * 时序（lead 定的最终设计）：
     *  1. **立刻**（<100ms）：动作 + 表情 + 气泡「ん？」+ 播**预合成缓存**的语气词 PCM；
     *  2. 同时后台把动作描述当 user 文本走主链路（LLM → ReplyParser → TTS → 口型）；
     *  3. LLM 首句到 → 气泡替换成真实回复（sink.say 覆盖），语气词播完才轮到回复（同一 worker 队列，不叠音）；
     *  4. `NO_MODEL` → 语气词照播，随后由主链路的 NO_MODEL 分支给明确提示（不静默）；
     *  5. 生成中/1.5s 内同一动作重复长按 → 语气词照播，但**不发 LLM**（去重，避免请求打架）。
     */
    /** 长按去重：同一动作在这么短时间内重复长按，只播语气词、不发 LLM。 */
    private val LONG_PRESS_DEDUP_MS = 1_500L

    @Volatile
    private var lastLongPressAtMs = 0L

    @Volatile
    private var lastLongPressHead = false

    /**
     * 长按气泡 hold 外壳：覆盖「语气词 / 兜底台词气泡 → 语音入队 → （可选）submit →
     * LLM 生成」这段同步流程；后续 runTurn 有自己的 hold 接力，中间不会空档。
     * finally 释放后若语气词还在播 / 生成还在跑，由 pending / 另一层 hold 兜住。
     */
    fun longPressReaction(context: Context, head: Boolean) {
        bubbleHoldBegin()
        try {
            longPressReactionBody(context, head)
        } finally {
            bubbleHoldEnd()
        }
    }

    private fun longPressReactionBody(context: Context, head: Boolean) {
        val t0 = SystemClock.elapsedRealtime()
        val group = if (head) "TapHead" else "TapBody"
        val moodName = if (head) "shy" else "happy"
        // 1) 立刻反应：动作/表情最先发（页面侧非阻塞），语气词从缓存播
        motion(group)
        mood(moodName)
        // 最近心情 = 此刻驱动 Live2D 的同一个 mood 参数；不算用户对话，不写记忆 / 日记。
        val pressCardId = memoryCardId
        runCatching { CardState.observeMood(context.filesDir, pressCardId, moodName) }
        if (pressCardId == memoryCardId) MemoryEvents.notifyChanged(pressCardId)
        val cachedFiller = Voice.playFiller(context)
        val filler = cachedFiller ?: "ん？"
        bubble(filler, if (filler == "ん？") "嗯？" else "嗯")
        noteReplyEngine(ReplyEngine.LOCAL)
        val reactedMs = SystemClock.elapsedRealtime() - t0
        Log.i(
            TAG,
            "long-press ${if (head) "head" else "body"}: filler=\"$filler\" " +
                "cached=${cachedFiller != null} react=${reactedMs}ms motion=$group mood=$moodName -> LLM turn",
        )
        if (cachedFiller == null) {
            // 缓存没就绪（首进角色页时预合成还没完成）：退回实时合成，慢一点但有声音
            Voice.speak(context, filler)
        }
        // 2) 去重：同一动作 1.5s 内不重复发 LLM（连点长按只播语气词）
        val now = SystemClock.elapsedRealtime()
        if (now - lastLongPressAtMs < LONG_PRESS_DEDUP_MS && lastLongPressHead == head) {
            Log.i(TAG, "long-press dedup: same action within ${LONG_PRESS_DEDUP_MS}ms, LLM skipped")
            return
        }
        lastLongPressAtMs = now
        lastLongPressHead = head
        if (busyFlag.get()) {
            Log.i(TAG, "long-press: turn in progress, LLM skipped (filler only)")
            return
        }
        // 3) 后台走主链路：动作描述作为 user 文本（气泡只显示她的回复）
        val actionText = if (head) "（指揮官に頭を撫でられた）" else "（肩を叩かれた）"
        Log.i(TAG, "long-press -> llm action=\"$actionText\"")
        // 长按动作不是用户说的话：走 LLM 但不计入对话计数 / 记忆 / 日记，也不注入记忆段。
        submit(context, actionText, remember = false)
    }

    /** 当前模型/语音的一句话状态，给设置页用。 */
    fun describeVoice(): String = Voice.describe()

    /**
     * 切换角色声音（[CardStore.applyActive] 在冷启 / 切卡 / 切回内置时调用）。
     * null = 内置 ONNX 语音；非 null = 卡内 MindSpore Lite `.ms` 语音目录。
     * 只排队切引擎，不合成、不播放，因此不绕过合规闸门 / 静音 / 首次 AI 语音提示。
     */
    fun setVoice(dir: java.io.File?) = Voice.select(dir)

    /** 预热 TTS（进角色页时调一次；幂等，失败只是第一次说话慢一点）。 */
    fun warmVoice(context: Context) {
        Voice.ensureAsync(context.applicationContext)
        // 长按"立刻出声"的前提：语气词在进角色页时就合成好并缓存 PCM
        Voice.prefetchFillers(context.applicationContext)
    }

    // ------------------------------------------------------------------
    // 内部工具
    // ------------------------------------------------------------------

    /** 从 `LlamaNative.stats()` 里挑出三个门禁要的数字。 */
    internal data class Stats(val prefill: String, val decode: String, val first: String)

    internal fun parseStats(raw: String): Stats {
        fun pick(key: String): String {
            val i = raw.indexOf("$key=")
            if (i < 0) return "-"
            val j = raw.indexOf(' ', i)
            return raw.substring(i + key.length + 1, if (j < 0) raw.length else j)
        }
        return Stats(prefill = pick("prefill"), decode = pick("decode"), first = pick("first"))
    }

    private const val TURN_TIMEOUT_MS = 300_000L

    /** 一轮最多生成几次（1 次正常 + 1 次格式兜底重试）。 */
    private const val MAX_LLM_ATTEMPTS = 2

    /**
     * 格式兜底的**两个检查点**（字符数 ≈ CJK 的 token 数）。
     *
     * 真机 4B 的坏样本有两类：
     *  - 中文旁白：`（翻了个白眼）啊？明明是深夜吗……`（没有假名）
     *  - **日文**旁白：`(深夜の部屋で、冷ややかな視線を向ける) 何？…(日本語:…)`（有假名，但同样没有 `|||`）
     *
     * 第一版只判"没有假名"，所以第二类（有假名）漏掉了、跑满 30 token 也没重试。
     * 现在按检查点判：
     *  - **检查点 1**（≥12 字）：没有 `|||` **且**没有假名 → 中文旁白/复读，立刻中止；
     *  - **检查点 2**（≥32 字）：仍然没有 `|||` → 不管有没有假名都算失败，中止。
     *
     * 32 的依据：`ReplyParser.firstSentence` 的日语首句上限是 30 字（PORT §5.2），
     * 所以"32 字还没出现分隔符"一定不是正常台词；而 12/24 字卡点会把合法的长首句
     * （比如 `おはよう、まだ寝てないのか。` 之后才出 `|||`）误杀。
     */
    private const val CHAR_CHECKPOINT_1 = 12
    private const val CHAR_CHECKPOINT_2 = 32

    /**
     * 这一轮的原始输出是否"格式坏了"（重试用）。
     *
     * 两条都算坏：
     *  1. 完全没有 `|||`（模型在写独白/旁白 —— 不管中英日）；
     *  2. 有 `|||` 但左边（日语槽）没有假名（中文塞进了日语槽）。
     */
    internal fun isBadBilingualFormat(raw: String): Boolean {
        if (raw.isBlank()) return false
        if (!raw.contains(ReplyParser.SEPARATOR)) return raw.length >= CHAR_CHECKPOINT_1
        val jpSlot = raw.substringBefore(ReplyParser.SEPARATOR)
        if (jpSlot.isEmpty()) return false
        return !ReplyParser.hasKana(jpSlot)
    }

    /**
     * native 拼的 assistant 前缀（`llama_jni.cpp` 的 `kAssistantPrefix`，默认 think=full）。
     * 只用于在 Kotlin 侧还原"完整 prompt 长什么样"的取证日志；真正的拼装永远在 native。
     */
    private const val ASSISTANT_PREFIX = "<think>\n\n</think>\n\n"

    /**
     * system prompt 开头那行**固定**的天气说明。
     *
     * 必须每轮完全一样（落在 A9 快照里），所以这里用卡片自带的同一句
     * [PersonaPrompts.WEATHER_UNKNOWN]，不拼任何动态内容。
     */
    private val WEATHER_LEAD: String = PersonaPrompts.WEATHER_UNKNOWN + "\n"

    /**
     * 未闭合的括号数（`(`/`（` 多于 `)`/`）`）。
     *
     * 用来挡住"边吐边念"念出半截动作描写：2B 实测会先吐 `(ハッ！`，右括号要等几个 token
     * 才到，`ReplyParser` 也才把整段括号当动作剥掉。这一行是纯字符串计数，开销可忽略。
     */
    internal fun unclosedBrackets(text: String): Int {
        var open = 0
        for (ch in text) {
            when (ch) {
                '(', '（' -> open++
                ')', '）' -> open--
            }
        }
        return open.coerceAtLeast(0)
    }

    /** 与 LlamaNative.MAX_TOKENS 一致；单独写一个常量避免把 nativellama 包拉进本文件的 import。 */
    private const val LlamaNativeMaxTokens = 48

    /**
     * ONNX Runtime 的 intra-op 线程数（A2 默认 4）。
     *
     * 为什么压到 2：llama 自己占 4 个线程，mel2wav 再开 4 个，真机上就是 8 线程互踩；
     * 首句合成恰好落在 decode 尾部，二者重叠时 decode 从 ~130 ms/token 掉到 ~178+。
     * VITS 的 mel2wav 以串行为主，2 线程带来的合成变慢远小于 decode 的收益。
     */
    private const val ORT_INTRA_OP_THREADS = 2

    private object Voice {

        @Volatile
        private var engine: TtsEngine? = null

        /** 当前选中的卡内语音目录；null = 内置 ONNX。只在 [worker] 上改写（[select] 排队）。 */
        @Volatile
        private var voiceDir: java.io.File? = null

        /** 最近一次 [select] 请求的目标（调用线程写，用来识别重复 select / 连续切卡）。 */
        @Volatile
        private var selectedVoiceDir: java.io.File? = null

        /**
         * 切换角色声音。只做状态切换（关闭旧引擎、清空属于旧声音的语气词缓存），
         * 实际重建在下次 [ensureLocked] 时按新 [voiceDir] 进行；正在朗读的旧段由
         * [speechGen] 门闩丢弃。同一个声音重复 select 是空操作（不清语气词缓存）。
         */
        fun select(dir: java.io.File?) {
            if (selectedVoiceDir == dir) return
            selectedVoiceDir = dir
            speechGen++
            fillerPcm.clear()
            // 同步清标记：调用方（切卡）随后调 warmVoice() 时 prefetchFillers 才会重新排队，
            // 该任务排在下面的 select 任务之后，会用新 voiceDir 创建引擎并重合成语气词。
            fillerPrefetchStarted = false
            worker.execute {
                fillerPcm.clear()
                fillerPrefetchStarted = false
                if (voiceDir != dir) {
                    Log.i(
                        TAG,
                        "voice select: ${voiceDir?.absolutePath ?: "builtin"} -> ${dir?.absolutePath ?: "builtin"}",
                    )
                    runCatching { engine?.close() }
                        .onFailure { Log.w(TAG, "closing previous TTS engine failed: ${it.message}") }
                    engine = null
                    voiceDir = dir
                    createError = null
                }
            }
        }

        /**
         * 卡内声音加载或合成失败：关闭卡内引擎、清空旧声音缓存，退回内置 ONNX 语音。
         * 只在 [worker] 线程调用（[ensureLocked] / [speakSegment]）；下一次 [ensureLocked]
         * 会按 [voiceDir] == null 重新创建内置引擎。状态行如实提示用户，不静默失败。
         */
        private fun fallback() {
            Log.w(
                TAG,
                "card voice unusable (${voiceDir?.absolutePath ?: "?"}); falling back to builtin ONNX voice",
            )
            runCatching { engine?.close() }
                .onFailure { Log.w(TAG, "closing card voice engine failed: ${it.message}") }
            engine = null
            voiceDir = null
            fillerPcm.clear()
            fillerPrefetchStarted = false
            createError = null
            main.post { sink?.status("角色声音不兼容，已使用内置语音") }
        }

        @Volatile
        private var createError: String? = null

        @Volatile
        private var warming: Boolean = false

        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread({
                // 播放在本线程上阻塞进行：提到 AUDIO 优先级（nice -16）。
                // 真机上 decode 跑满 CPU 时，普通优先级会让 AudioTrack 写不够快 → 断音/拖长。
                runCatching {
                    android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_AUDIO)
                }
                runnable.run()
            }, "livetts-voice")
        }

        private val lock = Object()

        /** 还没播完的语音段数（[awaitIdle] 用它判断"念完了没有"） */
        private var pending = 0

        // 一轮的累计统计（[resetTurn] 清零）
        private var turnSegments = 0
        private var turnSynthMs = 0L
        private var turnPlayMs = 0L
        private var turnSamples = 0
        private var turnEnvMax = 0f
        private var turnSpeechSec = 0.0

        /** 预热：创建引擎 + 打开 ORT 会话。**幂等**，重复调用只排队一次。 */
        /** 长按"立刻出声"用的语气词（进角色页时预合成，长按时直接播缓存 PCM）。 */
        private val FILLERS = listOf("ん？", "ふん？", "なに？", "うん？")
        private val fillerPcm = java.util.concurrent.ConcurrentHashMap<String, FloatArray>()

        @Volatile
        private var fillerPrefetchStarted = false

        /**
         * 预合成语气词池（异步、幂等、失败不致命）。
         *
         * 为什么必须预合成：长按手感全在"立刻"两个字上。实时合成要 150~400ms
         * （m2w 占大头），长按后要等半秒才出声就不叫"立刻反应"了。
         */
        fun prefetchFillers(context: Context) {
            // 静音：不预热、不预合成（"跳过 TTS 合成与播放"包括缓存语气词），也不置已预热标记，
            // 以便取消静音后 warmVoice() 还能补上预合成。
            if (UserControlsState.voiceMuted) {
                Log.i(TAG, "filler prefetch skipped (voice muted)")
                return
            }
            if (fillerPrefetchStarted) return
            fillerPrefetchStarted = true
            worker.execute {
                try {
                    if (UserControlsState.voiceMuted) {
                        fillerPrefetchStarted = false
                        Log.i(TAG, "filler prefetch skipped in worker (voice muted)")
                        return@execute
                    }
                    val tts = ensureLocked(context)
                    for (phrase in FILLERS) {
                        if (UserControlsState.voiceMuted) {
                            fillerPrefetchStarted = false
                            Log.i(TAG, "filler prefetch stopped (voice muted)")
                            break
                        }
                        if (fillerPcm.containsKey(phrase)) continue
                        val t0 = SystemClock.elapsedRealtime()
                        val r = tts.synthesize(phrase)
                        if (r.pcm.isEmpty()) {
                            Log.w(TAG, "filler synth empty: \"$phrase\" (${r.note})")
                        } else {
                            fillerPcm[phrase] = r.pcm
                            Log.i(
                                TAG,
                                "filler cached \"$phrase\" ${r.pcm.size} samples " +
                                    "in ${SystemClock.elapsedRealtime() - t0}ms",
                            )
                        }
                    }
                    Log.i(TAG, "fillers ready: ${fillerPcm.keys.joinToString()}")
                } catch (t: Throwable) {
                    Log.w(TAG, "filler prefetch failed: ${t.message}")
                }
            }
        }

        /**
         * 立刻播一个缓存语气词（走同一个 worker 队列 → 与后续回复天然串行，不叠音）。
         *
         * @return 选中的词；null = 缓存还没就绪（调用方退回实时合成）
         */
        fun playFiller(context: Context): String? {
            // 静音：长按语气词也属于角色朗读 → 不取缓存、不排队、不播放。
            // 返回 null 让调用方回落到 Voice.speak()，后者同样会被静音拦截（不会出声）。
            if (UserControlsState.voiceMuted) {
                Log.i(TAG, "filler skipped (voice muted)")
                return null
            }
            val phrase = fillerPcm.keys.randomOrNull() ?: return null
            val pcm = fillerPcm[phrase] ?: return null
            val queuedAt = SystemClock.elapsedRealtime()
            // 气泡通知：语气词进了播放队列（长按流程里 playFiller 先于 bubble() 调用，
            // 所以状态机在 show 时会把这段在途语音自动对齐到新气泡）。
            val speechId = nextBubbleSpeechId()
            bubbleSpeechQueued(speechId)
            worker.execute {
                var hadAudio = false
                try {
                    // 纵深防御：未同意（且本次会话未放行）时绝不发声
                    if (!ComplianceSession.isAgreed(context.filesDir)) {
                        Log.w(TAG, "filler blocked: privacy not agreed")
                        return@execute
                    }
                    if (UserControlsState.voiceMuted) {
                        Log.i(TAG, "filler skipped in worker (voice muted): \"$phrase\"")
                        return@execute
                    }
                    // 长按的缓存语气词也是真正朗读：第一次出声前同样先播 AI 语音提示（同一 worker 串行）
                    maybePlayVoiceNotice(context)
                    val startedAt = SystemClock.elapsedRealtime()
                    val env = envelopeOf(pcm)
                    main.post { sink?.startLipSync(env, ENVELOPE_STEP_MS) }
                    val out = AudioOut(context.applicationContext)
                    val playMs = try {
                        out.playBlocking(pcm)
                    } finally {
                        runCatching { out.close() }
                    }
                    if (playMs > 0L) hadAudio = true
                    Log.i(
                        TAG,
                        "filler played \"$phrase\" +${startedAt - queuedAt}ms(queue) " +
                            "${playMs}ms play ${pcm.size} samples",
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "filler play failed: ${t.message}")
                } finally {
                    // audio-end：AudioOut 返回（或提前失败/被静音丢弃）后通知气泡状态机。
                    bubbleSpeechEnded(speechId, hadAudio)
                }
            }
            return phrase
        }

        fun ensureAsync(context: Context) {
            // 静音：不建 TTS 引擎、不做 warmUp 合成（取消静音后下一次朗读或 warmVoice() 会按需创建）。
            if (UserControlsState.voiceMuted) {
                Log.i(TAG, "TTS warm-up skipped (voice muted)")
                return
            }
            if (engine != null || warming) return
            synchronized(lock) {
                if (engine != null || warming) return
                warming = true
            }
            worker.execute {
                try {
                    if (UserControlsState.voiceMuted) {
                        Log.i(TAG, "TTS warm-up skipped in worker (voice muted)")
                        return@execute
                    }
                    ensureLocked(context)
                } catch (t: Throwable) {
                    createError = "${t.javaClass.simpleName}: ${t.message}"
                    Log.e(TAG, "TTS warm-up failed: $createError", t)
                } finally {
                    warming = false
                }
            }
        }

        /** 必须在 [worker] 线程调用。 */
        private fun ensureLocked(context: Context): TtsEngine {
            engine?.let { return it }
            val t0 = SystemClock.elapsedRealtime()
            // ORT 线程数**必须显式压小**：A2 的默认是 intra=4（= 4 个 llama 线程之外
            // 再开 4 个），真机上首句合成与 decode 尾部重叠时会在 8 个核上互相踩。
            // 2 个 intra-op 对 mel2wav 足够（串行图为主），把核让给 llama / 音频线程。
            val runtime = TtsRuntimeConfig(
                intraOpThreads = ORT_INTRA_OP_THREADS,
                interOpThreads = 1,
            )
            val requestedVoice = voiceDir
            val created = try {
                TtsEngine.create(context.applicationContext, runtime = runtime, voiceDir = requestedVoice)
            } catch (t: Throwable) {
                if (requestedVoice == null) throw t
                Log.w(TAG, "card voice create failed: ${t.javaClass.simpleName}: ${t.message}", t)
                fallback()
                return ensureLocked(context)
            }
            val createMs = SystemClock.elapsedRealtime() - t0
            val warmT0 = SystemClock.elapsedRealtime()
            try {
                created.warmUp()
            } catch (t: Throwable) {
                runCatching { created.close() }
                if (requestedVoice == null) throw t
                Log.w(TAG, "card voice warm-up failed: ${t.javaClass.simpleName}: ${t.message}", t)
                fallback()
                return ensureLocked(context)
            }
            val warmMs = SystemClock.elapsedRealtime() - warmT0
            engine = created
            Log.i(TAG, "TTS ORT threads: intra=$ORT_INTRA_OP_THREADS inter=1")
            createError = null
            Log.i(
                TAG,
                "TTS ready: voice=${requestedVoice?.let { "card:${it.name}" } ?: "builtin"} " +
                    "create=${createMs}ms warmUp=${warmMs}ms",
            )
            return created
        }

        /**
         * 排队念一句（**立即返回**）。内部按 `TtsText.split` 切段逐段合成/播放，
         * 每段都是「合成 → 算包络 → startLipSync → 播放」。
         *
         * ⚠ 不要在外面再套一层 `saySentences`：`TtsEngine.say` 自己不切句，
         * 切句只在这里做一次（重复切会把同一句念两遍）。
         *
         * ⚠ 短文本**整段合成**（≤ [TtsText.MAX_CHARS] 40 字不再按句切）：这既是
         * TtsText 文档里的推荐用法（模型自己处理停顿最自然），也是模拟器上唯一稳的做法 ——
         * 模拟器的音频 sink 消费速率慢于实时，一次播放写满 AudioTrack 缓冲后，同一轮里
         * 第二次 `AudioTrack.write` 会返回 0（AudioOut 抛 TtsSynthesisException）。
         * 实测：切两段必挂第二段，整段一次写完则正常。真机没有这个限制。
         */
        /**
         * 语音"代次"门闩：每次调用 speak() 自增。
         *
         * 用途：**长按连点**——用户连着长按三次，不应该把三句排队叠着念。
         * 检查点放在每段合成前：被新调用顶掉的旧段直接跳过，队列里只会剩下最新那句。
         * 正在播的那一段不打断（AudioTrack 是阻塞写，硬停会让口型/包络错位）。
         */
        @Volatile
        private var speechGen = 0

        fun speak(context: Context, jp: String) {
            // ---- 静音唯一闸门（所有角色朗读路径：本地/云端回复、轻点/长按台词、主动问候、提醒台词、
            // 意图直答、首次 AI 语音提示、语气词都会经过 speak / playFiller / maybePlayVoiceNotice）----
            // 静音时不切句、不占 pending、不合成、不播放、不驱动口型；调用方的 awaitIdle() 立即返回，
            // 对话 busy/generating 状态照常复位，气泡/历史/记忆记录不受影响。开关从下一次朗读起生效。
            if (UserControlsState.voiceMuted) {
                Log.i(TAG, "speak skipped (voice muted): \"$jp\"")
                return
            }
            val text = TtsText.normalize(jp)
            if (text.isEmpty()) return
            val segments = if (text.length <= TtsText.MAX_CHARS) {
                listOf(text)
            } else {
                TtsText.split(text)
            }
            if (segments.isEmpty()) {
                Log.i(TAG, "speak: nothing to say in \"$jp\"")
                return
            }
            val myGen = ++speechGen
            synchronized(lock) { pending += segments.size }
            // 气泡通知：本段语音真正进入队列。静音/空文本在上面已提前返回 → 不触发，
            // 气泡状态机据此走无语音文本兜底。
            val speechId = nextBubbleSpeechId()
            bubbleSpeechQueued(speechId)
            worker.execute {
                var hadAudio = false
                try {
                    // 纵深防御：未同意（且本次会话未放行）时绝不发声
                    if (!ComplianceSession.isAgreed(context.filesDir)) {
                        Log.w(TAG, "speak blocked: privacy not agreed")
                        return@execute
                    }
                    // 排队期间被静音：这一段还没开始合成 → 直接丢弃（finally 照常扣减 pending）。
                    if (UserControlsState.voiceMuted) {
                        Log.i(TAG, "speak skipped in worker (voice muted): \"$text\"")
                        return@execute
                    }
                    // **唯一发声队列**：所有经 ConversationController 的朗读（对话回复 / 点击台词 /
                    // 长按 / 主动问候 / 提醒台词 / 云端流式）都先走这里——首次真正出声前先播一次 AI 提示。
                    // 提示与本句在同一个 worker 上串行，不会并发叠音；提示不计入 turn 统计 / 口型。
                    maybePlayVoiceNotice(context)
                    val tts = ensureLocked(context)
                    for (segment in segments) {
                        if (myGen != speechGen) {
                            Log.i(TAG, "speak superseded (gen $myGen != $speechGen), drop \"${segment}\"")
                            break
                        }
                        // 正在播的这一段不硬停；从下一段（下一次朗读）起生效，且不残留口型。
                        if (UserControlsState.voiceMuted) {
                            Log.i(TAG, "speak stopped (voice muted), drop \"${segment}\"")
                            break
                        }
                        // 单段失败不能拖垮整轮：记下来、继续下一段
                        try {
                            // 卡内声音合成失败时 speakSegment 会回退并替换 engine：后续段用新引擎。
                            if (speakSegment(context, engine ?: tts, segment)) hadAudio = true
                        } catch (t: Throwable) {
                            Log.e(TAG, "segment failed: \"$segment\" (${segments.size} segs)", t)
                            main.post { sink?.status("语音失败：${t.message}") }
                        }
                    }
                } catch (t: Throwable) {
                    createError = "${t.javaClass.simpleName}: ${t.message}"
                    Log.e(TAG, "speak failed: \"$text\"", t)
                    main.post { sink?.status("语音失败：${t.message}") }
                } finally {
                    // 气泡 audio-end：本次 speak 的提示音 + 全部切段都结束（每段 playBlocking
                    // 阻塞到真正播完/失败）之后才通知。必须放在 `pending` 递减与 notifyAll
                    // 之前，保证主线程里 speech-end 先于 runTurn 的 hold-end。
                    // 只发通知，不改变 pending / awaitIdle / speechGen 语义。
                    bubbleSpeechEnded(speechId, hadAudio)
                    synchronized(lock) {
                        pending -= segments.size
                        if (pending < 0) pending = 0
                        lock.notifyAll()
                    }
                }
            }
        }

        /**
         * 首次 AI 语音提示（对齐鸿蒙 `VitsHost.playAiVoiceNoticeOnce`）。
         *
         * 条件：已同意 + `!voiceNoticeDone` + 开关开（文件不存在 = 开）。
         * 行为：主线程 Toast + 状态行显示中文 [PrivacyConsent.AI_VOICE_TEXT]，TTS 直接合成
         * [PrivacyConsent.voiceSpokenFor] 的句子（中文卡中文原句 / 其余假名同义句），用独立 AudioOut
         * 播完——**不经过 speakSegment**，所以不写气泡、不计入 turn 统计、不驱动口型、不写记忆/历史。
         * 只有真正播放完成（非空 PCM + AudioTrack 播到结尾）才写 `ai_voice_notice.txt`；
         * 合成失败 / 播放被音频焦点等打断 / 异常 → 不写，下次朗读前重试（宁可重复不可漏播）。
         * 必须在 [worker] 线程调用（由 [speak] / [playFiller] 的队列任务调用，天然串行）。
         */
        private fun maybePlayVoiceNotice(context: Context): Boolean {
            // 静音时首次提示也不播（"以下内容由人工智能生成"本身也是一次朗读），且不写 ai_voice_notice.txt；
            // 取消静音后若尚未播过且开关开启，下一次真正朗读前仍会按原规则补播一次。
            if (UserControlsState.voiceMuted) {
                Log.i(TAG, "ai voice notice skipped (voice muted)")
                return false
            }
            val ctx = context.applicationContext
            val files = ctx.filesDir
            if (!PrivacyConsent.shouldPlayVoiceNotice(
                    agreed = ComplianceSession.isAgreed(files),
                    noticeDone = PrivacyConsent.voiceNoticeDone(files),
                    enabled = PrivacyConsent.isVoiceNoticeEnabled(files),
                )
            ) return false
            val cardLang = try {
                CardStore.active(ctx)?.language ?: "ja"
            } catch (_: Throwable) {
                "ja"
            }
            val spoken = PrivacyConsent.voiceSpokenFor(cardLang)
            // 屏幕上同步显示中文原句：Toast（主线程序列）+ 状态行兜底；先于合成/播放发出
            main.post {
                runCatching {
                    android.widget.Toast.makeText(
                        ctx,
                        PrivacyConsent.AI_VOICE_TEXT,
                        android.widget.Toast.LENGTH_LONG,
                    ).show()
                }
                sink?.status(PrivacyConsent.AI_VOICE_TEXT)
            }
            Log.i(TAG, "ai voice notice: lang=$cardLang text=\"$spoken\"")
            return try {
                val tts = ensureLocked(ctx)
                val result = tts.synthesize(spoken)
                if (result.pcm.isEmpty()) {
                    Log.w(TAG, "ai voice notice synth empty (${result.note}) -> retry next time")
                    main.post { sink?.status("首次 AI 语音提示未能播放，下次朗读前会重试") }
                    return false
                }
                val out = AudioOut(ctx)
                val playMs = try {
                    out.playBlocking(result.pcm)
                } finally {
                    runCatching { out.close() }
                }
                if (!out.lastPlaybackCompleted || playMs <= 0L) {
                    Log.w(
                        TAG,
                        "ai voice notice incomplete (completed=${out.lastPlaybackCompleted} playMs=$playMs)" +
                            " -> retry next time",
                    )
                    main.post { sink?.status("首次 AI 语音提示未能完整播放，下次朗读前会重试") }
                    return false
                }
                val marked = PrivacyConsent.markVoiceNoticeDone(files)
                Log.i(
                    TAG,
                    "ai voice notice played: lang=$cardLang samples=${result.pcm.size} " +
                        "playMs=$playMs marked=$marked",
                )
                true
            } catch (t: Throwable) {
                Log.w(TAG, "ai voice notice failed: ${t.javaClass.simpleName}: ${t.message} -> retry next time")
                false
            }
        }

        /** @return 本段是否真的把非空 PCM 送进 AudioOut 并正常返回（played，不一定完整到结尾）。 */
        private fun speakSegment(context: Context, tts: TtsEngine, segment: String): Boolean {
            val t0 = SystemClock.elapsedRealtime()
            val result: SynthesisResult = try {
                tts.synthesize(segment)
            } catch (t: Throwable) {
                // 卡内声音推理失败（不支持的算子 / x86_64 无原生库 / 图不兼容）：回退内置 ONNX 重试本段。
                if (voiceDir == null) throw t
                Log.w(TAG, "card voice synthesis failed: ${t.javaClass.simpleName}: ${t.message}", t)
                fallback()
                ensureLocked(context).synthesize(segment)
            }
            val synthMs = SystemClock.elapsedRealtime() - t0
            if (result.pcm.isEmpty()) {
                Log.w(TAG, "synth empty (${result.note}): \"$segment\"")
                // 静默失败检查（lead）：合成空结果时给用户一行提示，别让人以为"她没说话"
                main.post { sink?.status("没合成出声音（${result.note}）") }
                return false
            }
            val env = envelopeOf(result.pcm)
            var envMax = 0f
            for (v in env) if (v > envMax) envMax = v
            val s = sink
            val envCopy = env
            // 出声前恢复 Live2D 渲染：生成期间它是暂停的（让 CPU 给 llama），
            // 但播口型那一刻必须恢复，否则画面停在最后一帧、嘴不动。
            resumeRenderingForSpeech()
            val startedAt = SystemClock.elapsedRealtime()
            if (s != null) {
                // startLipSync 立即推给页面；页面按 20 ms 自推进（与音频同一份 PCM 算出来）
                main.post { s.startLipSync(envCopy, ENVELOPE_STEP_MS) }
            }
            // 播放：**每句用一个新建的 AudioOut**（用完就 close 释放 AudioTrack）。
            //
            // 为什么不是复用同一个实例：真机实测"同一进程里第一条播放正常、
            // 后面几条会被拖长 2~3 倍"（1.67 s 正常 vs 0.86 s 播了 2.87 s）。
            // AudioOut 内部复用同一个 AudioTrack（flush + stop + write + play），
            // 第二次起播放头推进明显变慢。每条换新 track 后稳定回到 ≈音频时长；
            // 建轨开销 ~10 ms，可以忽略。PCM 仍来自 TtsEngine.synthesize（数值不变）。
            val out = AudioOut(context.applicationContext)
            val playMs = try {
                out.playBlocking(result.pcm)
            } finally {
                runCatching { out.close() }
            }
            val playWall = SystemClock.elapsedRealtime() - startedAt
            val speechSec = result.durationSeconds
            synchronized(lock) {
                turnSegments += 1
                turnSynthMs += synthMs
                turnPlayMs += playMs
                turnSamples += result.pcm.size
                turnSpeechSec += speechSec
                if (envMax > turnEnvMax) turnEnvMax = envMax
            }
            Log.i(
                TAG,
                "speak seg: \"$segment\" chars=${segment.length} " +
                    "synth=${synthMs}ms (g2p=${result.timing.g2pMs} t2d=${result.timing.text2DurMs} " +
                    "align=${result.timing.alignMs} m2w=${result.timing.mel2WavMs}) " +
                    "samples=${result.pcm.size} audio=${speechSec}s " +
                    "env=${env.size}x${ENVELOPE_STEP_MS}ms envMax=$envMax " +
                    "play=${playMs}ms playWall=${playWall}ms",
            )
            return true
        }

        /** 等 TTS 队列清空（含播放结束）。返回是否真的等到。 */
        fun awaitIdle(timeoutMs: Long): Boolean {
            val deadline = System.currentTimeMillis() + timeoutMs
            synchronized(lock) {
                while (pending > 0) {
                    val left = deadline - System.currentTimeMillis()
                    if (left <= 0) {
                        Log.w(TAG, "awaitIdle timeout, pending=$pending")
                        return false
                    }
                    try {
                        lock.wait(min(left, 200L))
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return false
                    }
                }
            }
            return true
        }

        fun resetTurn() {
            synchronized(lock) {
                turnSegments = 0
                turnSynthMs = 0
                turnPlayMs = 0
                turnSamples = 0
                turnEnvMax = 0f
                turnSpeechSec = 0.0
            }
        }

        /** 本轮 TTS 的一行摘要（耗时分解里"首句 TTS 合成 / 播放"就从这里取）。 */
        fun summaryText(): String {
            synchronized(lock) {
                if (turnSegments == 0) return "tts=none"
                val rtf = if (turnSpeechSec > 0) turnSynthMs / 1000.0 / turnSpeechSec else 0.0
                return "ttsSegs=$turnSegments ttsSynth=${turnSynthMs}ms ttsPlay=${turnPlayMs}ms " +
                    "audio=${String.format("%.2f", turnSpeechSec)}s " +
                    "rtf=${String.format("%.2f", rtf)} envMax=${String.format("%.2f", turnEnvMax)}"
            }
        }

        fun flushStatus() {
            val err = createError
            if (err != null) main.post { sink?.status("语音不可用：$err") }
        }

        fun describe(): String {
            val e = engine
            return if (e == null) {
                "TTS=未创建${createError?.let { "（$it）" } ?: ""}"
            } else {
                "TTS=已就绪（${e.meta().name}）"
            }
        }
    }

    // ------------------------------------------------------------------
    // 包络
    // ------------------------------------------------------------------

    /**
     * PCM → 0..1 开口度包络（每 [stepMs] 一格）。
     *
     * 算法（照 A10 的页面契约：`startLipSync(envJson, 20)` 是"每格 20 ms"）：
     *  1. 每 20 ms 取一段 RMS（441 个采样 @22050 Hz）；
     *  2. 按本句**最大值**归一化 → 0..1；
     *  3. 感知曲线 `v^0.65`（小音量也能张嘴，纯线性会显得嘴几乎不动）；
     *  4. 低于 0.08 的当底噪，归零（静音/换气处闭嘴）；
     *  5. 最后 1 格强制 0（播完立刻闭嘴，免得停在半张嘴）。
     *
     * 长度与音频严格对应：`env.size * 20ms ≈ pcm.size / 22050`。
     */
    fun envelopeOf(
        pcm: FloatArray,
        stepMs: Int = ENVELOPE_STEP_MS,
        sampleRate: Int = TtsConfig.SAMPLE_RATE,
    ): FloatArray {
        if (pcm.isEmpty()) return FloatArray(0)
        val window = (sampleRate * stepMs / 1000).coerceAtLeast(1)
        val frames = (pcm.size + window - 1) / window
        val rms = FloatArray(frames)
        var maxRms = 0f
        for (i in 0 until frames) {
            val start = i * window
            val end = min(pcm.size, start + window)
            var sum = 0.0
            for (j in start until end) {
                val v = pcm[j].toDouble()
                sum += v * v
            }
            val value = sqrt(sum / (end - start).coerceAtLeast(1)).toFloat()
            rms[i] = value
            if (value > maxRms) maxRms = value
        }
        val out = FloatArray(frames)
        if (maxRms < 1e-5f) return out
        for (i in 0 until frames) {
            var v = (rms[i] / maxRms).coerceIn(0f, 1f)
            v = v.pow(0.65f)
            out[i] = if (v < 0.08f) 0f else v
        }
        out[frames - 1] = 0f
        return out
    }

    const val ENVELOPE_STEP_MS = 20
}

/**
 * 角色页的 `Sink` 实现：把回调翻成 [Live2DController] 的调用。
 *
 * 单独抽成一个类而不是让 `Live2DScreen` 内联实现，是因为 WebView 的 controller
 * 是异步到手的（`onController` 回调），页面重组时会把 lambda 换掉；这个适配器
 * 持有的是"最新的 controller 引用"，页面重新组合不需要重新绑 Sink。
 */
class Live2DSink(
    private val controller: () -> Live2DController?,
    private val onStatus: (String) -> Unit,
) : ConversationController.Sink {

    override fun bubble(jp: String, zh: String) {
        controller()?.say(jp, zh)
    }

    /** 气泡隐藏：只调 JS 的 __bubbleTts.hide()，不触碰 TTS / 生成。 */
    override fun hideBubble() {
        controller()?.hideBubble()
    }

    override fun status(text: String) {
        onStatus(text)
    }

    override fun motion(group: String) {
        controller()?.playMotion(group, 0)
    }

    override fun mood(name: String) {
        controller()?.setMood(name)
    }

    override fun startLipSync(envelope: FloatArray, stepMs: Int) {
        controller()?.startLipSync(envelope, stepMs)
    }

    /**
     * 生成期间暂停渲染 / 出声前恢复。
     *
     * 两条通道，优先用 A10 准备加的正式接口，拿不到就退回到"停 PIXI ticker"：
     *  1. `window.vits.setRenderPaused(bool)` —— A10 的 Live2D 门面（若已上线）；
     *  2. `window.__probe.app.ticker.stop()/start()` —— A10 的 probe.js 已经在
     *     `PIXI.Application` 构造时把实例挂在 `__probe.app` 上（见
     *     `assets/live2d/probe.js` 的 WrappedApp），停 ticker = 停止渲染循环，
     *     canvas 保留最后一帧（不黑屏），`start()` 后恢复。
     *
     * 两条都不动 `live2d/` 下任何文件；桥上的调用都套了 try/catch，
     * 页面还没就绪时返回 `no-controller`（不会抛）。
     */
    /**
     * 生成期间降到 [fps]；0 = 跟随设置里的「动画流畅度」。
     *
     * 用户反馈"思考中人物定住" → 从"暂停"改成"降帧"；A10 的 setTargetFps 是运行时接口，
     * 不重建 WebView、不动 JS。
     */
    override fun setTargetFps(fps: Int) {
        val c = controller() ?: return
        val actual = if (fps <= 0) Live2DRenderSettings.fpsState.value else fps.coerceIn(1, 120)
        c.setTargetFps(actual)
    }

    override fun setRenderPaused(paused: Boolean) {
        val c = controller() ?: return
        val flag = if (paused) "true" else "false"
        val js = "(function(){" +
            "try{" +
            "if(window.vits&&typeof window.vits.setRenderPaused==='function')" +
            "{window.vits.setRenderPaused($flag);return 'vits:'+$flag;}" +
            "var probe=window.__probe,app=probe&&probe.app;" +
            "if(!app||!app.ticker)return 'no-ticker';" +
            "if($flag){" +
            "if(!window.__a12RenderPaused){app.ticker.stop();window.__a12RenderPaused=true;}" +
            "return 'ticker:stop';}" +
            "if(window.__a12RenderPaused){app.ticker.start();window.__a12RenderPaused=false;return 'ticker:start';}" +
            "return 'ticker:idle';" +
            "}catch(e){return 'err:'+e;}" +
            "})()"
        c.evalRaw(js) { raw -> Log.i(ConversationController.TAG, "render paused=$paused -> $raw") }
    }
}
