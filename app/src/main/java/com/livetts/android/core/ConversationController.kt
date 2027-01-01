package com.livetts.android.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.livetts.android.live2d.Live2DController
import com.livetts.android.live2d.Live2DRenderSettings
import com.livetts.android.persona.Intent
import com.livetts.android.persona.IntentRouter
import com.livetts.android.persona.LineBank
import com.livetts.android.persona.PersonaLine
import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import com.livetts.android.persona.TtsText
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.reminder.ReminderRepeat
import com.livetts.android.reminder.ScheduleResult
import com.livetts.android.tts.AudioOut
import com.livetts.android.tts.SynthesisResult
import com.livetts.android.tts.TtsConfig
import com.livetts.android.tts.TtsEngine
import com.livetts.android.tts.TtsRuntimeConfig
import com.livetts.android.tts.VoiceCapability
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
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

        /**
         * RC03 DS-05：清掉上一轮"角色表现"——停口型 + 清气泡 + 表情回 neutral。
         *
         * 切卡 / 打断时由编排层调用，防止旧角色的口型包络、气泡、表情残留到新角色上。
         * 唯一实现：[Live2DSink]（角色页）；切页/测试里没有别的 Sink 实现。
         */
        fun clearPresentation()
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
     * 注意 fewshot 必须用**原始** [PersonaPrompts.DEFAULT_PROMPT] 去选：
     * `buildFewshot` 用 `system == DEFAULT_PROMPT` 判断内置人格，传去掉 `/no_think`
     * 的变体会让傲娇示例退化成中性示例。
     */
    private val systemCache =
        java.util.concurrent.ConcurrentHashMap<NoThinkMode, String>()

    val systemPrompt: String get() = systemPromptFor(noThinkMode)

    /**
     * 卡内人格（`.lcard` 的 `persona.txt`）。null = 内置 HK416 人格。
     *
     * 由 [CardStore.applyActive] 在切卡时写入。切换会**清空 system 缓存**：
     * system 变了 → A9 的 warm 快照失效 → 下一次生成本应重建（真机 ~33 s / 模拟器 ~10 s）。
     * UI 上必须提示"正在重建人格"（设置页的卡切换文案），不能让用户以为卡死。
     */
    @Volatile
    private var cardPersona: String? = null

    fun setCardPersona(text: String?) {
        val next = text?.trim()?.takeIf { it.isNotEmpty() }
        if (next == cardPersona) return
        cardPersona = next
        systemCache.clear()
        Log.i(
            TAG,
            "card persona -> ${if (next == null) "builtin" else "${next.length} chars"}；" +
                "system 缓存已清空，下一轮会重建 warm 快照",
        )
    }

    /** 当前人格来源（设置页显示用）。 */
    fun personaSource(): String = cardPersona?.let { "角色卡人格（${it.length} chars）" } ?: "内置 HK416 人格"

    private fun systemPromptFor(mode: NoThinkMode): String = systemCache.getOrPut(mode) {
        val card = cardPersona
        val base = PersonaPrompts.DEFAULT_PROMPT
        val noThink = when (mode) {
            NoThinkMode.SYSTEM_ONLY, NoThinkMode.NONE -> ""
            else -> "\n" + PersonaPrompts.NO_THINK
        }
        if (card != null) {
            // 卡内人格：正文直接用它（去掉 /no_think 的变体按 mode 处理，且不重复追加）。
            // fewshot 用卡内人格去选 → buildFewshot 判"非内置" → 中性示例（A11 的设计：
            // 卡人格 + 傲娇示例会互相打架，实测模型会直接复读示例）。
            val body = if (mode == NoThinkMode.SYSTEM_ONLY || mode == NoThinkMode.NONE) {
                card.removeSuffix(PersonaPrompts.NO_THINK).trimEnd()
            } else {
                card
            }
            val withNoThink =
                if (body.contains(PersonaPrompts.NO_THINK)) body else body + noThink
            FORMAT_RULES + WEATHER_LEAD + withNoThink + "\n" +
                PersonaPrompts.fewshotTurns(card) + EXTRA_FEWSHOT_ACTION + EXTRA_FEWSHOT_ZH_INPUT
        } else {
            FORMAT_RULES + WEATHER_LEAD + PERSONA_BODY + noThink +
                PersonaPrompts.fewshotTurns(base) + EXTRA_FEWSHOT_ACTION + EXTRA_FEWSHOT_ZH_INPUT
        }
    }

    /**
     * 只留人设本体。
     *
     * **不再使用 `PersonaPrompts.DEFAULT_PROMPT` 的整句**：它第二行是
     * 「右は漢字、動作描写禁止」——"右边是汉字"这句真机 4B 会理解成"两边都用汉字"，
     * 左槽因此写中文（2026-12-12 实测 2/3 轮格式崩）。格式约束改由 [FORMAT_RULES] 承担。
     * fewshot 仍然用原 `DEFAULT_PROMPT` 去选（`buildFewshot` 要做全等判断）。
     */
    private val PERSONA_BODY: String = "あなたはHK416。ツンデレ。"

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
        append("【例1】ふん、こんな時間に何？|||哼，这个时间干什么？\n")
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
        append("ふん、何よ急に…|||哼、干嘛突然……")
    }

    /**
     * 第 3 组 few-shot：**用户说中文 → 左槽仍然是日语**。
     * 这正对着真机最常见的失败（`哼，现在是深夜啊。|||…` 左槽中文）。
     */
    private val EXTRA_FEWSHOT_ZH_INPUT: String = buildString {
        append("<|im_end|>\n<|im_start|>user\n").append("今天好累")
        append("<|im_end|>\n<|im_start|>assistant\n")
        append("ふん、そんな日もあるわね。|||哼，也有这种日子呢。")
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
     * user 段全文：`(情境)\n输入` + `/no_think`（默认）。
     *
     * 与 [PersonaPrompts.buildUser] 逐字节相同，唯一区别是 [noThinkMode] 决定
     * 末尾的 `/no_think` 要不要 —— 那是 A/B 用的：native 拼的 `<think>\n\n</think>\n\n>`
     * 与 `/no_think` 可能重复，需要实测哪个才是"让模型不胡思乱想"的必要条件
     * （A11 记录过：删掉 `/no_think` 输出会崩成 `||| !`，所以默认必须保留）。
     */
    internal fun buildUserText(input: String, context: String): String {
        val head = if (context.isEmpty()) "" else "($context)\n"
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

    /** 渲染模式（生成期间"降帧"还是"暂停"由单一决策决定）；枚举与纯决策见文件末尾 [renderModeFor]。 */

    /** 已下发给页面的渲染模式（避免重复过桥）。 */
    private val appliedMode = java.util.concurrent.atomic.AtomicReference(RenderMode.IDLE)

    /** 生成中（LLM 正在 decode）。 */
    private val generating = AtomicBoolean(false)

    /** 暂停原因：当前不是角色页（对话页/设置页/提醒页盖在上面，渲染纯属空转烧 CPU） */
    private val pausedByUi = AtomicBoolean(false)

    /**
     * 正在朗读（音频实际播放中）。说话期间渲染**跟随「动画流畅度」设置**（可为无上限），
     * 不再锁 20fps——口型/动作与音频同步时 20fps 明显卡；生成等待期（还没出声）才降帧让推理优先。
     */
    private val speaking = AtomicBoolean(false)

    /** 朗读开始/结束：切换时重算渲染模式。幂等；在 Voice worker 线程调用。 */
    fun setSpeaking(active: Boolean) {
        if (speaking.getAndSet(active) == active) return
        applyRenderMode()
    }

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

    /** 当前应该下发的渲染模式（纯决策见文件末尾 [renderModeFor]，有 JVM 回归）。 */
    private fun computeRenderMode(): RenderMode = renderModeFor(
        pausedByUi = pausedByUi.get(),
        speaking = speaking.get(),
        generating = generating.get(),
        renderPauseEnabled = renderPauseEnabled,
        keepAnimatingDuringGeneration = keepAnimatingDuringGeneration,
    )


    /**
     * 页面切换：不在角色页时暂停渲染。
     *
     * 生成态与页面态是两个独立原因：回到角色页时如果还在 decode，
     * 按当前模式降帧（或暂停）；生成结束后自动回到设置里的帧率。
     */
    fun setUiHidden(hidden: Boolean) {
        if (pausedByUi.getAndSet(hidden) == hidden) return
        // 后台/离开角色页：清除上一轮情绪与待恢复任务，避免污染下一轮
        if (hidden) turnMood.clear()
        applyRenderMode()
    }

    private val main = Handler(Looper.getMainLooper())
    private val turnMoodHandler = Handler(Looper.getMainLooper())

    /**
     * AND-V3-007：默认关闭的「对话情绪跟随」。开关状态写本机 SharedPreferences，
     * 关闭时 [TurnMoodController] 的所有事件都是零开销 no-op。
     */
    private val turnMood = TurnMoodController(
        clock = { SystemClock.elapsedRealtime() },
        schedule = { task, delay -> turnMoodHandler.postDelayed(task, delay) },
        cancelTask = { task -> turnMoodHandler.removeCallbacks(task) },
        emitMood = { name -> mood(name) },
        emitMotion = { group -> motion(group) },
    )

    /** 当前 turn 的情绪令牌；[Voice] 的 audio/end 事件只认本轮令牌。 */
    @Volatile
    private var activeMoodToken: Any = TurnMoodController.DISABLED

    /**
     * RC03 DS-05：轮次代次（打断 / 切卡时自增）。
     *
     * 每轮 [runTurn] 开始时记下当前 epoch；流式回调（onPartial / onDone / 格式兜底）
     * 只认本轮 epoch。`stop()` / [onCardChanged] 自增后，在途生成的迟到回调全部丢弃：
     * 不会把旧角色的半截回复上屏或念出来，也不会在新角色上残留旧语音。
     */
    private val turnEpoch = java.util.concurrent.atomic.AtomicInteger(0)

    /** 本轮是否已被打断 / 切卡作废（Voice 层与流式回调共用）。 */
    private fun stale(epoch: Int): Boolean = turnEpoch.get() != epoch

    /**
     * RC04 DS-18：语音会话代次（只在切卡时自增）。
     *
     * 角色页连续对话的 200ms 轮询用它发现「切卡」：变化即结束连续对话/续听，
     * 避免旧角色的连续对话在新角色上自动重新打开麦克风。与 [turnEpoch] 分开：
     * 用户主动「停止朗读」只动 [turnEpoch]（续听要继续），切卡才动这里（续听必须停）。
     */
    private val voiceSession = java.util.concurrent.atomic.AtomicInteger(0)

    /** 当前语音会话代次（切卡自增）；只读，供角色页轮询。 */
    fun voiceSessionId(): Int = voiceSession.get()

    val turnMoodEnabled: Boolean get() = turnMood.enabled

    /** 启动时从本机偏好恢复开关（默认 false）。 */
    fun initTurnMood(context: Context) {
        val on = context.applicationContext
            .getSharedPreferences(TurnMood.SETTINGS_PREFS, Context.MODE_PRIVATE)
            .getBoolean(TurnMood.SETTINGS_KEY, false)
        turnMood.setEnabled(on)
    }

    /** 用户在设置页切换「对话情绪跟随」；关闭时立即清理并恢复默认表情。 */
    fun setTurnMoodEnabled(context: Context, enabled: Boolean) {
        context.applicationContext
            .getSharedPreferences(TurnMood.SETTINGS_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(TurnMood.SETTINGS_KEY, enabled).apply()
        turnMood.setEnabled(enabled)
        if (!enabled) mood(TurnMood.DEFAULT_MOOD)
        Log.i(TAG, "turn mood enabled=$enabled")
    }

    /**
     * 切卡：立即丢弃上一轮情绪/待恢复任务，并**真正停掉旧角色的语音与在途生成**。
     *
     * RC03 DS-05：旧实现只 `turnMood.clear()`：
     *  - 正在播的 AudioTrack 会把旧角色的话继续念完（新角色 Live2D 的口型还会跟着旧音频动）；
     *  - `greet` / [sayProactive] / 长按语气词都不占 busyFlag，切卡不被拦；
     *  - 在途生成的 onDone 迟到时会把旧角色的回复气泡/语音打到新角色上。
     *
     * 现在：作废本轮（epoch++）→ 停生成 → 停语音（排队段丢弃 + 当前段 AudioOut.cancel）→
     * 清情绪 / 渲染态 / 状态行。可重复调用（幂等）。
     */
    fun onCardChanged() {
        voiceSession.incrementAndGet()
        turnEpoch.incrementAndGet()
        turnMood.clear()
        activeMoodToken = TurnMoodController.DISABLED
        // 停掉在途生成：随后迟到的 onPartial/onDone 因 epoch 不匹配被丢弃（doneLatch 仍会 countDown）
        if (CloudChat.generating) runCatching { CloudChat.stop() }
        if (LlmSession.generating) runCatching { LlmSession.stop() }
        // 停掉旧语音：排队段由 speechGen 代际丢弃，正在播的那一段由 AudioOut.cancel() 立刻中止
        Voice.stopAll()
        // 清掉旧角色的口型 / 气泡 / 表情（同页 reload 或调试切卡时 WebView 不重建也能清干净）
        runCatching { sink?.clearPresentation() }
        setSpeaking(false)
        setGenerating(false)
        setStage("")
        Log.i(TAG, "card changed: voice/generation stopped (epoch=${turnEpoch.get()})")
    }

    /** 输入框有未发送草稿（B3 canOffer 门：用户正在输入时不插话）。 */
    @Volatile var composerDrafting: Boolean = false
    /** 正在切卡/重建渲染（B3 canOffer 门：避免跨角色误触发）。 */
    @Volatile var switchingCard: Boolean = false

    /**
     * B3（RC03 DS-01）：角色页此刻是否在前台可见（[pausedByUi] 的只读视图）。
     *
     * 仅给主动跟进的投递回调复核「现在还能不能算展示」用：ON_PAUSE / 切到非角色页时
     * [setUiHidden] 会把它置为隐藏。只读，不改变任何渲染/语音逻辑。
     */
    fun proactiveVisible(): Boolean = !pausedByUi.get()

    /**
     * B3 角色主动跟进任务的真实发声入口：不进 LLM、不生成，直接气泡 + 朗读，
     * 并在中文气泡/状态行明确标识「来自任务跟进」。
     *
     * AND-V3-004 / RC03 DS-05：朗读文本按「角色语种 + 本机声线实际能合成什么」选择
     * （[TurnMood.speechTextForVoice] + [VoiceCapability]）：
     *  - 本机 Android TTS 只移植了日语 kana G2P（`ja-kana-dict`），zh 卡的中文文本读不出来
     *    （G2P 丢掉全部汉字 → 只剩标点 → 无声 / 噪音）；所以 zh 卡在中文声线不可用时
     *    退回读日语台词 [jp]，与所有回复「气泡中文 + 声音日语」的既有形态一致；
     *  - ja 卡 / 内置声线读 [jp]；[jp] 为空（例如调用方只给了中文）→ 跳过朗读、只上屏气泡，
     *    绝不把读不出的文本送进合成链（避免"文本对了但无声"）。
     *
     * RC03 DS-01 投递语义：
     *  - 返回值 = 气泡是否**真正上屏**：只有 [sink] 存在、且 `bubble` 在主线程成功执行/入队
     *    才返回 true；sink 缺失、当前不在角色页前台（[proactiveVisible]=false）或 bubble
     *    抛异常返回 false（不设 stage、不朗读、不回调），调用方**不得消耗**一次性授权，
     *    应释放预占后下次再试。
     *  - [onDelivered]：气泡上屏 **且** 朗读结束（含被用户打断、20 s 等待超时）后于主线程回调，
     *    且仅当此时仍前台可见（[proactiveVisible]）才回调；调用方在回调内用本次
     *    `grantId + taskId + cardId` 凭据并复核当前状态后再消耗授权。
     *  - [onAborted]：与 [onDelivered] 二选一互斥。朗读/状态更新抛异常，或结束时已切页/进后台
     *    时回调；调用方据此释放进程内预占、**不**消耗授权（授权保留供下次触发）。
     *  - 两个回调都被 runCatching 包住，异常不外抛、不打断语音队列。
     *
     * @return 气泡是否真正上屏（false = 调用方不得消耗授权，应释放预占并稍后重试）
     */
    fun sayProactive(
        context: Context,
        zh: String,
        jp: String = "",
        source: String = "来自任务跟进",
        onDelivered: (() -> Unit)? = null,
        onAborted: (() -> Unit)? = null,
    ): Boolean {
        if (zh.isBlank() && jp.isBlank()) return false
        if (!proactiveVisible()) return false // 后台/非角色页：不算展示，不消耗
        val s = sink ?: return false
        val body = if (zh.isBlank()) jp else zh
        val appCtx = context.applicationContext
        val bubbleText = "$source · $body"
        // 真正上屏才算展示：主线程直接同步确认；其它线程 post 到主线程（post 失败 = false）。
        val shown = if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { s.bubble(jp, bubbleText) }.isSuccess
        } else {
            main.post {
                runCatching { s.bubble(jp, bubbleText) }
                    .onFailure { Log.w(TAG, "proactive bubble failed", it) }
            }
        }
        if (!shown) return false
        // 气泡与状态立刻上屏；朗读/等待必须在 convo 线程，避免阻塞主线程（ANR）
        setStage(source)
        convo.execute {
            var delivered = true
            var token: Any? = null
            try {
                val t = turnMood.beginTurn()
                token = t
                activeMoodToken = t
                turnMood.onFinalMood(t, TurnMood.moodFor(body), TurnMood.motionFor(body))
                val card = CardStore.active(context)
                val speech = TurnMood.speechTextForVoice(
                    card?.language,
                    zh,
                    jp,
                    VoiceCapability.supportsLanguage(card?.voice, "zh"),
                )
                if (speech.isNotBlank()) {
                    Voice.speak(appCtx, speech)
                    Voice.awaitIdle(20_000)
                }
            } catch (t: Throwable) {
                // 朗读链路异常：气泡已上屏但朗读未正常结束 -> 按未投递处理（释放预占，可重试）。
                delivered = false
                Log.w(TAG, "proactive speech failed", t)
            } finally {
                token?.let { t -> runCatching { turnMood.finishTurn(t) } }
                main.post {
                    setStage("")
                    val cb = if (delivered && proactiveVisible()) onDelivered else onAborted
                    cb?.let { runCatching { it() } }
                }
            }
        }
        return true
    }

    private val convo = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetts-convo")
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

    /** 把当前 [RenderMode] 下发给页面（只在模式真的变化时过桥）。 */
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

    /**
     * 出声前重算渲染模式（口型要动、帧率要跟随「动画流畅度」）。
     *
     * RC03 DS-06/DS-05：不能 `setGenerating(false)` —— 那会把整轮"生成中"标记清掉，
     * 首句出声后剩余 decode 不再回 20fps（生成期降帧失效）。
     * 只 `applyRenderMode()`：调用方已先 `setSpeaking(true)` → speaking 优先于 generating →
     * IDLE（跟随设置）；朗读结束 `setSpeaking(false)` 时若仍在生成 → GEN_FPS(20)/PAUSED；
     * 整轮结束 `setGenerating(false)` → IDLE。
     */
    private fun resumeRenderingForSpeech() {
        applyRenderMode()
    }

    private fun bubble(jp: String, zh: String) {
        val s = sink ?: return
        main.post { s.bubble(jp, zh) }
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
    val voiceBusy get()=busy || Voice.playing
    fun greet(ctx: Context,id: String?) {
        if (busy || CloudChat.generating || LlmSession.generating) return
        val (zh,jp) = Companion.greeting(ctx,id) ?: return
        com.livetts.android.core.FollowUpCoordinator.onProactiveShown(ctx.applicationContext, id)
        bubble(jp,zh)
        Voice.speak(ctx.applicationContext,jp)
    }

    fun submit(context: Context, text: String): Boolean {
        val input = text.trim()
        if (input.isEmpty() || CloudChat.generating || LlmSession.generating) return false
        if (!busyFlag.compareAndSet(false, true)) {
            Log.i(TAG, "submit ignored (busy)")
            setStage("上一条还没说完")
            return false
        }
        val ctx = context.applicationContext
        setStage("思考中…")
        convo.execute {
            try {
                runTurn(ctx, input)
            } catch (t: Throwable) {
                Log.e(TAG, "turn crashed", t)
                setStage("这一轮出错了：${t.javaClass.simpleName}: ${t.message}")
            } finally {
                Voice.flushStatus()
                // 静音 / TTS 失败 / 异常兜底：本轮情绪必须结束，不能留下待恢复任务
                turnMood.finishTurn(activeMoodToken)
                // 兜底：这一轮无论怎么结束（异常/超时/取消），渲染都必须恢复，
                // 绝不能让角色永久冻在最后一帧。
        setGenerating(false)
                setStage("")
                busyFlag.set(false)
                Log.i(TAG, "turn idle: ${LlmSession.describe()}")
            }
        }
        return true
    }

    private fun runTurn(ctx: Context, input: String) {
        // RC03 DS-05：本轮代次。stop()/onCardChanged() 自增后，本轮迟到的流式回调/播放全部作废。
        val epoch = turnEpoch.get()
        val id = CardStore.activeId(ctx)
        val dialogue = Dialogue.forCard(id)
        val moodToken = turnMood.beginTurn()
        activeMoodToken = moodToken

        Companion.local(ctx,id,input)?.let {
            if (stale(epoch)) return
            Companion.diary(ctx,id,input)
            dialogue.record(input,"",it)
            bubble("",it)
            turnMood.onFinalMood(moodToken, TurnMood.moodFor(it))
            return
        }
        val cloud = CloudChat.enabled
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "turn start: chars=${input.length} ${LlmSession.describe()}")

        // ---- 1) 意图优先（命中就绝不进 LLM）----
        val intentT0 = SystemClock.elapsedRealtime()
        val route = IntentRouter.route(input)
        val intentMs = SystemClock.elapsedRealtime() - intentT0
        Log.i(
            TAG,
            "intent=${route.intent.id} hit=${route.hit} intentMs=$intentMs " +
                "ja=\"${route.ja}\" zh=\"${route.zh}\"",
        )
        if (route.hit) {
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
                Intent.BATTERY -> { zh = Companion.battery(ctx); ja = "" }
                Intent.OPEN_APP -> {
                    zh = "当前版本暂不支持打开其他应用"
                    ja = ""
                    // 这两个还没有执行侧：如实记日志，台词仍是占位（不假成功）
                    Log.w(TAG, "skill not implemented yet: ${route.intent.id} chars=${input.length}")
                    onSkill?.let { hook -> main.post { runCatching { hook(route.intent, input) } } }
                }
                else -> Unit
            }
            // 切卡/打断发生在技能执行之后：不再把旧角色的台词上屏/念出来
            if (stale(epoch)) {
                Log.i(TAG, "turn superseded (epoch=$epoch != ${turnEpoch.get()}) before intent delivery")
                return
            }
            Companion.diary(ctx,id,input)
            dialogue.record(input, ja, zh)
            bubble(ja, zh)
            turnMood.onFinalMood(moodToken, TurnMood.moodFor(zh.ifBlank { ja }), TurnMood.motionFor(zh.ifBlank { ja }))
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
                "[wire] turn done (intent): chars=${input.length} intent=${route.intent.id} " +
                    "ja=\"$ja\" zh=\"$zh\" " +
                    "intentMs=$intentMs speakMs=$speakMs ${Voice.summaryText()} total=${total}ms",
            )
            return
        }

        // ---- 1.5) 没有模型：**绝不静默**（lead 验收项）----
        //
        // 全新用户打开 App 是"形象正常 + TTS 就绪 + 没有本地模型"。此时用户打字发送，
        // 旧行为是 `generate refused` 只写进日志，界面什么都不发生 —— 最糟的失败方式。
        // 现在：角色口吻说一句 + 状态行给出可操作提示，然后直接返回，不进 LLM 流程。
        if (!cloud && LlmSession.status.state == LlmSession.State.NO_MODEL) {
            if (stale(epoch)) return
            Log.w(TAG, "turn refused: NO_MODEL，给用户明确提示（不再静默）")
            bubble("まだ準備ができてないの。", "人家还没准备好呢。需要先放一个本地模型。")
            turnMood.onFinalMood(moodToken, TurnMood.moodFor("人家还没准备好呢。需要先放一个本地模型。"))
            setStage("需要先放一个本地模型：设置 → 本地模型（或把 .gguf 放进 models/）")
            Voice.resetTurn()
            Voice.speak(ctx, "まだ準備ができてないの。")
            Log.i(TAG, "[wire] turn done (no model): chars=${input.length}")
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
        val user = if (cloud) input else buildUserText(Companion.prompt(ctx,id,dialogue.prompt(input)), hm)
        Log.i(
            TAG,
            "llm user part: contextChars=${hm.length} userChars=${user.length} " +
                "mode=$contextMode noThink=$noThinkMode",
        )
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
                    // 已被打断/切卡：迟到的流式片段一律丢弃（不上气泡、不念）
                    if (stale(epoch)) return
                    // ---- 格式兜底：两个检查点，早停 ----
                    if (!cloud && guard && !text.contains(ReplyParser.SEPARATOR)) {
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
                        if (stale(epoch)) {
                            Log.i(
                                TAG,
                                "stale turn (epoch=$epoch != ${turnEpoch.get()}): " +
                                    "drop onDone bubble/speech/mood",
                            )
                            return
                        }
                        val parsed = ReplyParser.parse(result.raw, done = true)
                        if (parsed.isEmpty) {
                            Log.w(TAG, "empty reply: raw=<<<${result.raw}>>> err=${result.error}")
                            if (result.error != null) setStage("生成失败：${result.error}")
                            return
                        }
                        val (jp, zh) = normalizeBilingual(parsed.jp, parsed.zh)
                        // 收尾：还没念过的最后一句也要念（模型可能一直没吐句号）
                        val willSpeak = jp.isNotEmpty() && jp != spoken.get()
                        if (willSpeak) {
                            spoken.set(jp)
                            if (firstSentenceMs < 0) {
                                firstSentenceMs = SystemClock.elapsedRealtime() - llmStart
                            }
                            Voice.speak(ctx, jp)
                        }
                        // 收尾气泡：中文主行；zh 缺失时退回 jp（气泡主行不能是空的）
                        bubble(jp, zh)
                        // B2：整轮最终回复确定后才求目标情绪（绝不在 partial 首句切表情）
                        val fullText = zh.ifBlank { jp }
                        turnMood.onFinalMood(moodToken, TurnMood.moodFor(fullText), TurnMood.motionFor(fullText))
                        // B2：本轮不会再有新的朗读段、且音频已经播完（pending==0）→ final 情绪
                        // 晚于全部音频到达，已经不可能和声音同步；立刻收尾（end == final 时刻，
                        // Timeline 判定 end<=start，不会在静音时闪一下表情）。若音频还在播，
                        // 由 submit 的 finally（awaitIdle 之后）finishTurn 收尾，情绪照常跟着声音走。
                        // 本地格式兜底还会重试下一轮（attemptNo < MAX）：不能在这里提前收尾，
                        // 否则重试轮的 audio/final 会被当成迟到事件丢弃。
                        val lastAttempt = cloud || attemptNo >= MAX_LLM_ATTEMPTS ||
                            !isBadBilingualFormat(result.raw)
                        if (!willSpeak && !Voice.playing && lastAttempt) turnMood.finishTurn(moodToken)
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
            val accepted = if (cloud) CloudChat.generate(system, userText, listener)
                else LlmSession.generate(system, userText, LlamaNativeMaxTokens, listener)
            if (!accepted) return null
            val doneInTime =
                doneLatch.await(TURN_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!doneInTime) {
                Log.w(TAG, "attempt #$attemptNo timeout after ${TURN_TIMEOUT_MS} ms; stopping")
                if (cloud) CloudChat.stop() else LlmSession.stop()
            }
            Voice.awaitIdle(60_000)
            return resultRef.get()
        }

        // 生成期间暂停 Live2D 渲染：把 CPU 让给 llama / 音频线程。
        // 出声那一刻由 Voice.speakSegment 恢复（口型要动）；这里 finally 再兜一次。
        if (stale(epoch)) return
        setGenerating(true)
        try {
            var finalRaw = ""
            for (attempt in 1..MAX_LLM_ATTEMPTS) {
                val attemptUser = if (attempt == 1) user else user + RETRY_HINT
                val result = attemptLlm(attempt, guard = attempt < MAX_LLM_ATTEMPTS, userText = attemptUser)
                if (stale(epoch)) {
                    Log.i(TAG, "turn superseded (epoch=$epoch != ${turnEpoch.get()}) after attempt #$attempt")
                    return
                }
                if (result == null) {
                    if (cloud) { bubble("", "云端会话已关闭或仍在回复"); return }
                    setStage("本地模型未就绪：设置 → 本地模型")
                    Log.w(TAG, "LLM refused: ${LlmSession.describe()}")
                    bubble("まだ準備ができてないの。", "人家还没准备好呢。需要先放一个本地模型。")
                    return
                }
                if (cloud && result.error != null) { bubble("", result.error); return }
                finalRaw = result.raw
                if (cloud) break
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
            // 切卡/打断：不再用旧回复上屏、不记对话、不念兜底台词
            if (stale(epoch)) return
            if (finalRaw.isNotEmpty()) Log.i(TAG, "llm final raw=<<<$finalRaw>>>")
            // 两次都不合格 → 用台词库兜底：日语台词保证"她一定会说话"，
            // 气泡副行用模型给出的中文（有就留着，没有才用台词库自带的）。
            // 绝不把旁白/独白留在气泡里，也绝不念它。
            if (!cloud && finalRaw.isNotEmpty() && isBadBilingualFormat(finalRaw)) {
                val parsedBad = ReplyParser.parse(finalRaw, done = true)
                val modelZh = parsedBad.zh.ifBlank {
                    if (!ReplyParser.hasKana(parsedBad.jp)) parsedBad.jp else ""
                }
                val line = LineBank.random()
                Log.w(
                    TAG,
                    "format fallback: both attempts malformed, LineBank key=${line.key} " +
                        "ja=\"${line.text}\" modelZh=\"$modelZh\" raw=<<<$finalRaw>>>",
                )
                Companion.diary(ctx,id,input)
                dialogue.record(input, line.text, modelZh.ifBlank { line.zh })
                bubble(line.text, modelZh.ifBlank { line.zh })
                turnMood.onFinalMood(moodToken, TurnMood.moodFor(modelZh.ifBlank { line.zh }))
                Voice.speak(ctx, line.text)
                Voice.awaitIdle(30_000)
            } else if (finalRaw.isNotBlank()) {
                val reply = ReplyParser.parse(finalRaw, done = true)
                val (jp, zh) = normalizeBilingual(reply.jp, reply.zh)
                Companion.diary(ctx,id,input)
                dialogue.record(input, jp, zh)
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
                "[wire] turn done (llm): chars=${input.length} intent=${route.intent.id} " +
                    "intentMs=$intentMs firstToken=${stat.first} prefill=${stat.prefill} " +
                    "decode=${stat.decode} firstSentenceMs=$firstSentenceMs " +
                    "${Voice.summaryText()} llmTotal=${llmMs}ms total=${total}ms stats=[$stats]",
            )
        } finally {
        setGenerating(false)
        }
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
        val epoch = turnEpoch.get()
        convo.execute {
            try {
                val line: PersonaLine = if (head) LineBank.tapHead() else LineBank.tapBody()
                if (stale(epoch)) {
                    Log.i(TAG, "tap superseded (epoch=$epoch != ${turnEpoch.get()})")
                    return@execute
                }
                val group = if (head) "TapHead" else "TapBody"
                val t0 = SystemClock.elapsedRealtime()
                Log.i(
                    TAG,
                    "tap ${if (head) "head" else "body"}: key=${line.key} " +
                        "ja=\"${line.text}\" zh=\"${line.zh}\" source=${LineBank.source()}",
                )
                bubble(line.text, line.zh)
                motion(group)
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
        setGenerating(false)
                setStage("")
                busyFlag.set(false)
            }
        }
    }

    /**
     * 打断当前轮（对话页「停止」按钮）：
     *  - 作废本轮（epoch++）：在途生成的 onPartial/onDone 迟到回调全部丢弃，
     *    不会再念出 / 上屏半截回复；
     *  - 停掉生成（本地 / 云端）；
     *  - **真正停掉语音**：排队段丢弃（speechGen 代际）+ 正在播的那段 AudioOut.cancel()；
     *  - 清情绪（600ms 渐退任务一并撤销）。
     *
     * 旧实现只停生成、不停音频，而且 onDone 仍会把半截回复 speak 出来（"打断后还在念"）。
     */
    fun stop() {
        turnEpoch.incrementAndGet()
        turnMood.clear()
        activeMoodToken = TurnMoodController.DISABLED
        if (CloudChat.generating) runCatching { CloudChat.stop() }
        if (LlmSession.generating) runCatching { LlmSession.stop() }
        Voice.stopAll()
        runCatching { sink?.clearPresentation() }
        setSpeaking(false)
        setGenerating(false)
        Log.i(TAG, "interrupt: generation+voice stopped (epoch=${turnEpoch.get()})")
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
        // RC04 DS-15：重复规则（每天/每周X/工作日/周末/每月X号）——没有重复词 → null → 走原一次性逻辑
        val rep = ReminderRepeat.parse(input)
        val result: ScheduleResult
        var repeatZh = ""
        var repeatJa = ""
        if (rep != null) {
            val z = java.time.Instant.ofEpochMilli(parsed.triggerAtMillis)
                .atZone(java.time.ZoneId.systemDefault())
            val hm = String.format("%02d:%02d", z.hour, z.minute)
            repeatZh = ReminderRepeat.labelZh(rep.repeat, rep.daysOfWeek, rep.monthDay)
            repeatJa = ReminderRepeat.labelJa(rep.repeat, rep.daysOfWeek, rep.monthDay)
            result = ReminderScheduler.scheduleRepeatingRecorded(
                context = ctx,
                repeat = rep.repeat,
                hour = z.hour,
                minute = z.minute,
                daysOfWeek = rep.daysOfWeek,
                monthDay = rep.monthDay,
                title = "角色提醒",
                text = "到时间啦（$repeatZh $hm）",
                asAlarmClock = alarmStyle,
            )
        } else {
            val text = "到时间啦（${parsed.labelZh}）"
            // 记账版：分配单调递增 seq + 写进 reminders.json 的 pending（提醒页可见可取消、开机可重排）
            result = ReminderScheduler.scheduleOneShotRecorded(
                context = ctx,
                triggerAtMillis = parsed.triggerAtMillis,
                title = "角色提醒",
                text = text,
                asAlarmClock = alarmStyle,
            )
        }
        return when (result) {
            is ScheduleResult.Ok -> {
                if (rep != null) {
                    val z = java.time.Instant.ofEpochMilli(parsed.triggerAtMillis)
                        .atZone(java.time.ZoneId.systemDefault())
                    val hm = String.format("%02d:%02d", z.hour, z.minute)
                    Log.i(
                        TAG,
                        "skill ${if (alarmStyle) "alarm" else "reminder"} OK(repeat=${rep.repeat}): " +
                            "$repeatZh $hm",
                    )
                    "「$repeatZh」$repeatJa にセットしたわ。" to "${repeatZh} $hm 设好了。"
                } else {
                    Log.i(
                        TAG,
                        "skill ${if (alarmStyle) "alarm" else "reminder"} OK: " +
                            "${parsed.labelZh} at=${parsed.triggerAtMillis}（已记账，提醒页可见可取消）",
                    )
                    "${parsed.labelJa}セットしたわ。" to "${parsed.labelZh} 设好了。"
                }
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

    fun longPressReaction(context: Context, head: Boolean) {
        val t0 = SystemClock.elapsedRealtime()
        val group = if (head) "TapHead" else "TapBody"
        val moodName = if (head) "shy" else "happy"
        // 1) 立刻反应：动作/表情最先发（页面侧非阻塞），语气词从缓存播
        motion(group)
        mood(moodName)
        val cachedFiller = Voice.playFiller(context)
        val filler = cachedFiller ?: "ん？"
        bubble(filler, if (filler == "ん？") "嗯？" else "嗯")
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
        submit(context, actionText)
    }

    /** 当前模型/语音的一句话状态，给设置页用。 */
    fun setVoice(dir: java.io.File?) = Voice.select(dir)

    fun describeVoice(): String = Voice.describe()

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
        private var voiceDir: java.io.File? = null

        fun select(dir: java.io.File?) {
            speechGen++
            fillerPcm.clear()
            worker.execute {
                fillerPcm.clear()
                fillerPrefetchStarted = false
                if (voiceDir != dir) {
                    engine?.close()
                    engine = null
                    voiceDir = dir
                }
            }
        }

        private fun fallback() {
            engine?.close()
            engine = null
            voiceDir = null
            fillerPcm.clear()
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
        val playing get()=synchronized(lock) {pending>0}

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
            if (fillerPrefetchStarted) return
            fillerPrefetchStarted = true
            worker.execute {
                try {
                    val tts = ensureLocked(context)
                    for (phrase in FILLERS) {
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
            val phrase = fillerPcm.keys.randomOrNull() ?: return null
            val pcm = fillerPcm[phrase] ?: return null
            val queuedAt = SystemClock.elapsedRealtime()
            val gen = speechGen
            worker.execute {
                // 排队期间被切卡 / 打断 / 新一轮顶掉 → 不再播这个语气词（避免旧角色语气词落在新角色上）
                if (gen != speechGen) {
                    Log.i(TAG, "filler superseded (gen $gen != $speechGen), drop \"$phrase\"")
                    return@execute
                }
                // RC04 DS-18：语气词也可能是本机第一次出声 → 先播一次 AI 语音提示（成功播出才落盘）。
                try {
                    val tts = ensureLocked(context)
                    playVoiceNoticeOnce(context, tts, gen)
                } catch (t: Throwable) {
                    Log.w(TAG, "voice-notice before filler failed: ${t.message}")
                }
                if (gen != speechGen) {
                    Log.i(TAG, "filler superseded after voice notice (gen $gen != $speechGen), drop \"$phrase\"")
                    return@execute
                }
                // 语气词也是真实朗读：播放期间渲染跟随「动画流畅度」设置，不锁生成帧率。
                try {
                    setSpeaking(true)
                    val startedAt = SystemClock.elapsedRealtime()
                    val env = envelopeOf(pcm)
                    main.post { sink?.startLipSync(env, ENVELOPE_STEP_MS) }
                    val out = AudioOut(context.applicationContext)
                    currentOut = out
                    val playMs = try {
                        out.playBlocking(pcm)
                    } finally {
                        if (currentOut === out) currentOut = null
                        runCatching { out.close() }
                    }
                    Log.i(
                        TAG,
                        "filler played \"$phrase\" +${startedAt - queuedAt}ms(queue) " +
                            "${playMs}ms play ${pcm.size} samples",
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "filler play failed: ${t.message}")
                } finally {
                    setSpeaking(false)
                }
            }
            return phrase
        }

        fun ensureAsync(context: Context) {
            if (engine != null || warming) return
            synchronized(lock) {
                if (engine != null || warming) return
                warming = true
            }
            worker.execute {
                try {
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
            val created = try {
                TtsEngine.create(context.applicationContext, runtime = runtime, voiceDir = voiceDir)
            } catch (e: Throwable) {
                if (voiceDir == null) throw e
                fallback()
                return ensureLocked(context)
            }
            val createMs = SystemClock.elapsedRealtime() - t0
            val warmT0 = SystemClock.elapsedRealtime()
            try { created.warmUp() } catch (e: Throwable) {
                created.close()
                if (voiceDir == null) throw e
                fallback()
                return ensureLocked(context)
            }
            val warmMs = SystemClock.elapsedRealtime() - warmT0
            engine = created
            Log.i(TAG, "TTS ORT threads: intra=$ORT_INTRA_OP_THREADS inter=1")
            createError = null
            Log.i(TAG, "TTS ready: create=${createMs}ms warmUp=${warmMs}ms")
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

        /**
         * RC03 DS-05：正在播放的那一段的 AudioOut（切卡 / 打断时由 [stopAll] 协作式取消）。
         * 每段都新建 AudioOut（见 speakSegment 注释），在 speakSegment / playFiller 里设置与清空；
         * 只由 voice worker 线程写，[stopAll] 可从任意线程读。
         */
        @Volatile
        private var currentOut: AudioOut? = null

        /**
         * RC03 DS-05：立即停掉全部朗读（切卡 / 打断）。可从任意线程调用。
         *
         *  - `speechGen++`：队列里还没开始念的段在下一个检查点被丢弃；
         *  - 正在播的那一段：`currentOut.cancel()` → AudioOut pause()+flush()，
         *    playBlocking 在数毫秒内从 write / 轮询退出（不再等整句念完）；
         *  - `pending` 由各 speak 任务的 finally 自然递减并 notifyAll → [awaitIdle] 随后返回。
         */
        fun stopAll() {
            speechGen++
            currentOut?.let { runCatching { it.cancel() } }
        }

        /**
         * RC04 DS-18：首次朗读前播一次「以下内容由人工智能生成」（对齐鸿蒙
         * `Index.playAiVoiceNoticeOnce`）。
         *
         *  - 只在真正出声后写 `ai_voice_notice.txt`（[speakSegment] 返回 true 且本轮代次未被顶掉）；
         *    合成失败、被 [stopAll] 打断、切卡顶掉都不写 → 下次朗读重试（宁可重复，不可漏播）。
         *  - 开关关闭（`ai_voice_notice_enabled.txt = off`）时不播也不写标记，重新打开后仍会播一次。
         *  - 在 voice worker 内、正文之前同步播完（与正文同一串行链，不抢 TTS 上下文）。
         *  - 屏幕提示：状态行 + Toast 显示中文原句（与鸿蒙 report + showToast 一致）。
         */
        private fun playVoiceNoticeOnce(context: Context, tts: TtsEngine, myGen: Int): Boolean {
            if (myGen != speechGen) return false
            val app = context.applicationContext
            val done = AiDisclosure.voiceNoticeDone(app)
            val enabled = AiDisclosure.isVoiceNoticeEnabled(app)
            if (!AiDisclosure.shouldPlayVoiceNotice(done, enabled)) return false
            val zhVoice = VoiceCapability.zhVoiceUsable(voiceDir)
            val spoken = AiDisclosure.voiceSpoken(zhVoice)
            Log.i(TAG, "voice-notice: first TTS notice lang=${if (zhVoice) "zh" else "ja"}")
            main.post {
                sink?.status(AiDisclosure.AI_VOICE_TEXT)
                runCatching {
                    android.widget.Toast.makeText(
                        app, AiDisclosure.AI_VOICE_TEXT, android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            val played = try {
                speakSegment(context, tts, spoken, myGen)
            } catch (t: Throwable) {
                Log.w(TAG, "voice-notice: playback failed: ${t.message}")
                false
            }
            if (played && myGen == speechGen) {
                val persisted = AiDisclosure.markVoiceNoticeDone(app)
                Log.i(TAG, "voice-notice: played, marked=$persisted")
                return true
            }
            Log.i(TAG, "voice-notice: not played (cancelled/failed), will retry next time")
            return false
        }

        fun speak(context: Context, jp: String) {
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
            worker.execute {
                try {
                    val tts = ensureLocked(context)
                    // RC04 DS-18：首次朗读前先播一次 AI 语音提示（成功播出才写标记；被打断/失败下次重试）
                    playVoiceNoticeOnce(context, tts, myGen)
                    for (segment in segments) {
                        if (myGen != speechGen) {
                            Log.i(TAG, "speak superseded (gen $myGen != $speechGen), drop \"${segment}\"")
                            break
                        }
                        // 单段失败不能拖垮整轮：记下来、继续下一段
                        try {
                            speakSegment(context, tts, segment, myGen)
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
                    synchronized(lock) {
                        pending -= segments.size
                        if (pending < 0) pending = 0
                        lock.notifyAll()
                    }
                }
            }
        }

        private fun speakSegment(context: Context, tts: TtsEngine, segment: String, myGen: Int): Boolean {
            if (myGen != speechGen) {
                Log.i(TAG, "speak superseded before synth (gen $myGen != $speechGen), drop \"$segment\"")
                return false
            }
            val t0 = SystemClock.elapsedRealtime()
            val result: SynthesisResult = try {
                (engine ?: tts).synthesize(segment)
            } catch (e: Throwable) {
                if (voiceDir == null) throw e
                fallback()
                ensureLocked(context).synthesize(segment)
            }
            // 合成期间被切卡 / 打断 / 新一轮顶掉：不建包络、不建 AudioOut、不出声
            if (myGen != speechGen) {
                Log.i(TAG, "speak superseded after synth (gen $myGen != $speechGen), drop \"$segment\"")
                return false
            }
            val synthMs = SystemClock.elapsedRealtime() - t0
            if (result.pcm.isEmpty()) {
                Log.w(TAG, "synth empty (${result.note}): \"$segment\"")
                // B2：这里**不**调 turnMood.onAudioEnd —— 整轮朗读结束由 submit / sayProactive 的
                // finally → turnMood.finishTurn → onAudioEnd 统一触发。按段结束会让第一段播完
                // 600ms 就恢复 neutral（后段还在念），final 情绪晚到也会被当成迟到事件丢弃。
                // 静默失败检查（lead）：合成空结果时给用户一行提示，别让人以为"她没说话"
                main.post { sink?.status("没合成出声音（${result.note}）") }
                return false
            }
            val env = envelopeOf(result.pcm)
            var envMax = 0f
            for (v in env) if (v > envMax) envMax = v
            val s = sink
            val envCopy = env
            // 说话期间渲染跟随「动画流畅度」设置（可无上限），不锁 20fps。
            // 必须先 setSpeaking(true) 再 resumeRenderingForSpeech()：computeRenderMode 里
            // speaking 优先于 generating，才会得到 IDLE（跟随设置）；反过来会先落到 GEN_FPS/PAUSED。
            setSpeaking(true)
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
            currentOut = out
            val playMs = try {
                // 真正开始播放才触发情绪（B2）：整轮的 audio-end 不按段发，由 finishTurn 收尾
                turnMood.onAudio(activeMoodToken)
                out.playBlocking(result.pcm)
            } finally {
                if (currentOut === out) currentOut = null
                setSpeaking(false)
                runCatching { out.close() }
                // B2：朗读结束（含播放异常/被取消）不在这里发 onAudioEnd；
                // 整轮结束由 submit / sayProactive 的 finally → turnMood.finishTurn 统一触发，
                // 之后 TurnMoodController 延时 600ms 平滑恢复 neutral。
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
            // RC04 DS-18：真正出过声（playBlocking 走到了播放）且本轮代次没有被 stopAll/新一轮顶掉
            return playMs > 0L && myGen == speechGen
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
        val c = controller() ?: return
        c.say(jp, zh)
        // RC04 DS-18：气泡内「AI 生成」显式标识。Live2D 页的 app.js 把 1.0 的 aiTag 注释掉了，
        // 这里在气泡正文之后幂等追加一行小字（PMX 页已有 .bubble-ai → 只统一样式不重复建）。
        // 与 B3 的「来自任务跟进」正文前缀共存：标签是独立 DOM 子节点，不改正文。
        c.evalRaw(AiDisclosure.bubbleTagJs())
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

    /** RC03 DS-05：停口型 + 清气泡 + 表情回 neutral（切卡 / 打断清场）。 */
    override fun clearPresentation() {
        controller()?.resetSpeechPresentation()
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

/**
 * 渲染模式：
 *  - [IDLE]：跟随设置里的「动画流畅度」（30/45/60/90/120/无上限）；
 *  - [GEN_FPS]：LLM decode 期间降到 20fps（保持角色仍在呼吸/眨眼，不冻结画面）；
 *  - [PAUSED]：非角色页/后台，或关闭了"生成期间保持动画"时的省电模式。
 */
internal enum class RenderMode { IDLE, GEN_FPS, PAUSED }

/**
 * RC03 DS-05/DS-06：渲染模式的**纯决策**（无 Android 依赖，JVM 单测可驱动）。
 *
 * 优先级（从上到下，先命中先返回）：
 *  1. `pausedByUi`（不在角色页/后台）→ PAUSED（看不见就不渲染，即使正在说话/生成）；
 *  2. `speaking`（音频真正在播）→ IDLE（跟随「动画流畅度」设置，可无上限，**不锁 20fps**）；
 *  3. `generating && !renderPauseEnabled` → IDLE（调试 A/B：生成期间不降帧）；
 *  4. `generating && keepAnimatingDuringGeneration` → GEN_FPS(20)（decode 期间保动画）；
 *  5. `generating`（关闭了"生成期间保持动画"）→ PAUSED（老行为：把 CPU 全给 decode）；
 *  6. 其余 → IDLE。
 *
 * 时序：生成开始 `setGenerating(true)` → 20fps；首句真正开播 `setSpeaking(true)` →
 * IDLE（跟随设置）；一句播完 `setSpeaking(false)` 但仍在 decode → 回 20fps；
 * 整轮结束 `setGenerating(false)` → IDLE。
 */
internal fun renderModeFor(
    pausedByUi: Boolean,
    speaking: Boolean,
    generating: Boolean,
    renderPauseEnabled: Boolean,
    keepAnimatingDuringGeneration: Boolean,
): RenderMode = when {
    pausedByUi -> RenderMode.PAUSED
    speaking -> RenderMode.IDLE
    generating && !renderPauseEnabled -> RenderMode.IDLE
    generating && keepAnimatingDuringGeneration -> RenderMode.GEN_FPS
    generating -> RenderMode.PAUSED
    else -> RenderMode.IDLE
}
