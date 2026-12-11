package com.livetts.android.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.livetts.android.live2d.Live2DController
import com.livetts.android.persona.Intent
import com.livetts.android.persona.IntentRouter
import com.livetts.android.persona.LineBank
import com.livetts.android.persona.PersonaLine
import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import com.livetts.android.persona.TtsText
import com.livetts.android.tts.SynthesisResult
import com.livetts.android.tts.TtsConfig
import com.livetts.android.tts.TtsEngine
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

        /** 把整段 0..1 开口度包络交给 Live2D（页面按 [stepMs] 自推进）。 */
        fun startLipSync(envelope: FloatArray, stepMs: Int)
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

    /** 最近一轮的分段耗时，一行可读文本（直接给页面/取证用）。 */
    @Volatile
    var lastTiming: String = ""
        private set

    private val main = Handler(Looper.getMainLooper())
    private val convo = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "livetts-convo")
    }

    private fun setStage(text: String) {
        stage = text
        val s = sink
        main.post { s?.status(text) }
    }

    private fun bubble(jp: String, zh: String) {
        val s = sink ?: return
        main.post { s.bubble(jp, zh) }
    }

    private fun motion(group: String) {
        val s = sink ?: return
        main.post { s.motion(group) }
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
        val input = text.trim()
        if (input.isEmpty()) return
        if (!busyFlag.compareAndSet(false, true)) {
            Log.i(TAG, "submit ignored (busy): $input")
            setStage("上一条还没说完")
            return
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
                busyFlag.set(false)
                Log.i(TAG, "turn idle: ${LlmSession.describe()}")
            }
        }
    }

    private fun runTurn(ctx: Context, input: String) {
        val t0 = SystemClock.elapsedRealtime()
        Log.i(TAG, "turn start: \"$input\" ${LlmSession.describe()}")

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
            bubble(route.ja, route.zh)
            setStage("意图：${route.intent.id}")
            if (route.intent != Intent.TIME && route.intent != Intent.DATE &&
                route.intent != Intent.WEATHER
            ) {
                // 执行侧技能：这里只播占位台词，真正的执行交给注入方
                Log.i(TAG, "skill handoff: ${route.intent.id} input=\"$input\"")
                val hook = onSkill
                if (hook == null) {
                    Log.w(TAG, "no skill executor wired for ${route.intent.id}")
                } else {
                    main.post { runCatching { hook(route.intent, input) } }
                }
            }
            Voice.resetTurn()
            val speakStart = SystemClock.elapsedRealtime()
            Voice.speak(ctx, route.ja)
            Voice.awaitIdle(20_000)
            val speakMs = SystemClock.elapsedRealtime() - speakStart
            val total = SystemClock.elapsedRealtime() - t0
            lastTiming = "intent=${route.intent.id} intentMs=$intentMs " +
                "tts=${Voice.summaryText()} total=${total}ms"
            Log.i(
                TAG,
                "[wire] turn done (intent): input=\"$input\" intent=${route.intent.id} " +
                    "intentMs=$intentMs speakMs=$speakMs ${Voice.summaryText()} total=${total}ms",
            )
            setStage("意图 ${route.intent.id} · $intentMs ms · 念了 ${speakMs} ms")
            return
        }

        // ---- 2) LLM 流式 ----
        val system = PersonaPrompts.buildSystem(PersonaPrompts.DEFAULT_PROMPT)
        val hm = PersonaPrompts.buildContext(
            java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY),
            java.util.Calendar.getInstance().get(java.util.Calendar.MINUTE),
        )
        val user = PersonaPrompts.buildUser(input, hm)
        Voice.resetTurn()
        val llmStart = SystemClock.elapsedRealtime()
        var firstSentenceMs = -1L
        var lastBubbleAt = 0L
        var lastBubbleText = ""
        val spoken = java.util.concurrent.atomic.AtomicReference("")
        // onDone 在 livetts-llm-poll 线程触发；本线程用它等"这一轮真的结束"，
        // 不再靠"轮询 generating 标志 + 超时"（那会在慢设备上把还在跑的生成当结束）。
        val doneLatch = java.util.concurrent.CountDownLatch(1)

        val listener = object : LlmSession.GenerateListener {
            override fun onPartial(text: String) {
                val parsed = ReplyParser.parse(text, done = false)
                if (parsed.isEmpty) return
                // 气泡节流：120 ms 或文本变化才推（WebView 的桥调用在主线程）
                val now = SystemClock.elapsedRealtime()
                val line = parsed.zh.ifEmpty { parsed.jp }
                if (line != lastBubbleText && (now - lastBubbleAt >= 120 || lastBubbleAt == 0L)) {
                    lastBubbleAt = now
                    lastBubbleText = line
                    bubble(parsed.jp, parsed.zh)
                }
                // 首句完整且与上次不同 → 念（只念第一句，与 ReplyParser 的切句一致）。
                // 括号没闭合时先不念：小模型常先吐「(ハッ！」这类动作描写，等右括号到了
                // ReplyParser 才会把它剥掉（实测念出「(ハッ！」这种半截台词）。
                if (unclosedBrackets(text) > 0) return
                if (ReplyParser.isSentenceComplete(parsed.jp) && parsed.jp != spoken.get()) {
                    spoken.set(parsed.jp)
                    if (firstSentenceMs < 0) {
                        firstSentenceMs = SystemClock.elapsedRealtime() - llmStart
                        Log.i(TAG, "first complete sentence in ${firstSentenceMs} ms: \"${parsed.jp}\"")
                    }
                    setStage("出声：${parsed.jp}")
                    Voice.speak(ctx, parsed.jp)
                }
            }

            override fun onDone(result: LlmSession.GenerateResult) {
                try {
                    val parsed = ReplyParser.parse(result.raw, done = true)
                    if (parsed.isEmpty) {
                        Log.w(TAG, "empty reply: raw=<<<${result.raw}>>> err=${result.error}")
                        if (result.error != null) setStage("生成失败：${result.error}")
                        return
                    }
                    // 收尾：还没念过的最后一句也要念（模型可能一直没吐句号）
                    if (parsed.jp.isNotEmpty() && parsed.jp != spoken.get()) {
                        spoken.set(parsed.jp)
                        if (firstSentenceMs < 0) {
                            firstSentenceMs = SystemClock.elapsedRealtime() - llmStart
                        }
                        Voice.speak(ctx, parsed.jp)
                    }
                    // 收尾气泡：中文主行；zh 缺失时退回 jp（气泡主行不能是空的）
                    bubble(parsed.jp, parsed.zh)
                    Log.i(
                        TAG,
                        "reply parsed: jp=\"${parsed.jp}\" zh=\"${parsed.zh}\" err=${result.error} " +
                            "raw=<<<${result.raw}>>>",
                    )
                } finally {
                    doneLatch.countDown()
                }
            }
        }

        if (!LlmSession.generate(system, user, LlamaNativeMaxTokens, listener)) {
            setStage("模型没就绪：${LlmSession.describe()}")
            Log.w(TAG, "LLM refused: ${LlmSession.describe()}")
            bubble("", "模型还没加载好，去设置页看一下。")
            return
        }

        // 等生成结束（onDone），再等把最后一句念完 —— 两段都要计入这一轮的墙钟时间
        val doneInTime = doneLatch.await(TURN_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!doneInTime) Log.w(TAG, "turn timeout after ${TURN_TIMEOUT_MS} ms; stopping")
        Voice.awaitIdle(60_000)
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
        setStage("完成 · 首字 ${stat.first} · 句 ${firstSentenceMs} · 总 ${total} ms")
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
        convo.execute {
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
                motion(group)
                Voice.resetTurn()
                Voice.speak(ctx, line.text)
                Voice.awaitIdle(20_000)
                val total = SystemClock.elapsedRealtime() - t0
                lastTiming = "tap intentMs=0 ${Voice.summaryText()} total=${total}ms"
                Log.i(TAG, "[wire] tap done: key=${line.key} ${Voice.summaryText()} total=${total}ms")
                setStage("轻点 · ${line.zh} · ${total} ms")
            } catch (t: Throwable) {
                Log.e(TAG, "tapSpeak crashed", t)
            } finally {
                busyFlag.set(false)
            }
        }
    }

    /** 停掉生成（不打断正在播的音频：TTS 队列会把这一句播完）。 */
    fun stop() {
        LlmSession.stop()
    }

    /** 当前模型/语音的一句话状态，给设置页用。 */
    fun describeVoice(): String = Voice.describe()

    /** 预热 TTS（进角色页时调一次；幂等，失败只是第一次说话慢一点）。 */
    fun warmVoice(context: Context) = Voice.ensureAsync(context.applicationContext)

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
    private const val LlamaNativeMaxTokens = 30

    private object Voice {

        @Volatile
        private var engine: TtsEngine? = null

        @Volatile
        private var createError: String? = null

        @Volatile
        private var warming: Boolean = false

        private val worker = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "livetts-voice").apply { priority = Thread.NORM_PRIORITY - 1 }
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
            val created = TtsEngine.create(context.applicationContext)
            val createMs = SystemClock.elapsedRealtime() - t0
            val warmT0 = SystemClock.elapsedRealtime()
            created.warmUp()
            val warmMs = SystemClock.elapsedRealtime() - warmT0
            engine = created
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
            synchronized(lock) { pending += segments.size }
            worker.execute {
                try {
                    val tts = ensureLocked(context)
                    for (segment in segments) {
                        // 单段失败不能拖垮整轮：记下来、继续下一段
                        try {
                            speakSegment(tts, segment)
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

        private fun speakSegment(tts: TtsEngine, segment: String) {
            val t0 = SystemClock.elapsedRealtime()
            val result: SynthesisResult = tts.synthesize(segment)
            val synthMs = SystemClock.elapsedRealtime() - t0
            if (result.pcm.isEmpty()) {
                Log.w(TAG, "synth empty (${result.note}): \"$segment\"")
                return
            }
            val env = envelopeOf(result.pcm)
            var envMax = 0f
            for (v in env) if (v > envMax) envMax = v
            val s = sink
            val envCopy = env
            val startedAt = SystemClock.elapsedRealtime()
            if (s != null) {
                // startLipSync 立即推给页面；页面按 20 ms 自推进（与音频同一份 PCM 算出来）
                main.post { s.startLipSync(envCopy, ENVELOPE_STEP_MS) }
            }
            val playMs = tts.play(result.pcm)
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

    override fun status(text: String) {
        onStatus(text)
    }

    override fun motion(group: String) {
        controller()?.playMotion(group, 0)
    }

    override fun startLipSync(envelope: FloatArray, stepMs: Int) {
        controller()?.startLipSync(envelope, stepMs)
    }
}
