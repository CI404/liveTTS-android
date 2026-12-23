package com.livetts.android.core.proactive

import android.util.Log
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * 主动关怀服务（对齐鸿蒙 2.0.1 `Proactive.ets` 的服务类；Android 版是线程安全的单例对象）。
 *
 * 触发（宿主 MainActivity 调用；本服务只产出台词，不自己播音）：
 *  - 冷启：`onColdStart(lang)` → [ProactiveUtterance]?（Activity 首次 onResume）
 *  - 回前台：`onForeground(lang)`（之后每次 onResume）
 *  - 前台定时器：`startForegroundTimer(...)`（60 秒 tick：先试问候，跨时段时可再问候；否则按概率/间隔试随机事件）
 *    `onPause` 里 `stopForegroundTimer()` —— 只在 App 可见时跑。
 *
 * 规则（详见 docs/ASSISTANT_PROACTIVE.md §1，鸿蒙为只读参考）：
 *  - 每时段（早 5–11 / 午 11–17 / 晚 17–23 / 深夜 23–5）每天最多 1 次，key 写 `proactive.json`；
 *  - 安静时段默认 23:30–07:30（[start, end)），可配；安静时段内不问候、不随机事件；
 *  - 随机事件：默认低频率（冷却 180 分钟、每次 tick 20% 机会、每天最多 2 次）；首次只写基线；
 *  - 并发/空闲：先问宿主 `idleCheck`（对话/播放中、页面不可见、无气泡接收方 → 本次不产出），
 *    再「先 markGreeted + 落盘」—— 同一时段不会因为冷启/回前台/定时撞车而重复开口；
 *  - 天气：Android 端没有联网天气能力，恒为 unknown（不用天气附加句、不编造天气）；
 *  - LLM：保留 `setLlmGenerator` 注入点与 `llmEnabled`/格式校验；Android 默认不注入（避免抢本地模型
 *    与打断对话），因此走本地双语模板（ja 含假名、无阿拉伯数字，zh 可读）；
 *  - 隐私：日志只记 slot/trigger/source/eventId，不记台词正文。
 */
object ProactiveController {

    private const val TAG = "Proactive"
    private val lock = Any()

    @Volatile
    private var filesDir: File? = null

    private var config: ProactiveConfig = ProactiveRules.defaultConfig()
    private var state: ProactiveState = ProactiveRules.defaultState()

    @Volatile
    private var rng: () -> Double = { Math.random() }

    /** 日志出口（默认 android.util.Log；JVM 单测可替换为 no-op） */
    @Volatile
    var logger: (String) -> Unit = { msg -> runCatching { Log.i(TAG, msg) } }

    private fun log(msg: String) {
        runCatching { logger(msg) }
    }

    /** 宿主空闲判定：false = 对话/播放中、页面不可见或没有气泡接收方 → 本次不产出（不占坑） */
    @Volatile
    var idleCheck: (() -> Boolean)? = null

    /** 可选 LLM 润色注入：返回「日本語|||中文」一行；不合规自动回落模板。默认不注入 */
    @Volatile
    private var llmGenerator: ((String) -> String?)? = null

    private var timerExecutor: ScheduledExecutorService? = null
    private var timerFuture: ScheduledFuture<*>? = null

    @Volatile
    private var timerRunning: Boolean = false

    // ------------------------------------------------------------------
    // 初始化 / 读写
    // ------------------------------------------------------------------

    fun init(filesDir: File) {
        synchronized(lock) {
            this.filesDir = filesDir
            loadLocked()
        }
    }

    fun isInitialized(): Boolean = filesDir != null

    private fun loadLocked() {
        val dir = filesDir ?: return
        val data = ProactiveStore.load(dir)
        config = data.config
        state = data.state
        if (data.error != null) log("[proactive] load: ${data.error}")
    }

    private fun persistLocked() {
        val dir = filesDir ?: return
        val err = ProactiveStore.save(dir, config, state)
        // 写失败不打断本次问候（内存里的去重仍生效）；留一条诊断但不记台词
        if (err != null) log("[proactive] persist failed: $err")
    }

    fun getConfig(): ProactiveConfig = synchronized(lock) { config.copy() }

    fun setGreetingEnabled(on: Boolean): Boolean {
        synchronized(lock) {
            config.greetingEnabled = on
            persistLocked()
        }
        return true
    }

    /** 设置安静时段（HH:MM）。返回 '' = 成功；否则是错误文案（页面原样展示） */
    fun setQuietHours(startRaw: String, endRaw: String): String {
        val err = ProactiveRules.validateQuiet(startRaw, endRaw)
        if (err.isNotEmpty()) return err
        synchronized(lock) {
            config.quietStart = ProactiveRules.normalizeHHMM(startRaw)
            config.quietEnd = ProactiveRules.normalizeHHMM(endRaw)
            persistLocked()
        }
        return ""
    }

    fun setEventEnabled(on: Boolean): Boolean {
        synchronized(lock) {
            config.eventEnabled = on
            persistLocked()
        }
        return true
    }

    /** 随机事件频率档位：low / medium / high；未知档位返回 false 不改配置 */
    fun setEventFrequency(level: String): Boolean {
        synchronized(lock) {
            if (!ProactiveRules.applyFrequency(config, level)) return false
            persistLocked()
        }
        return true
    }

    fun setWeatherEnabled(on: Boolean): Boolean {
        synchronized(lock) {
            config.weatherEnabled = on
            persistLocked()
        }
        return true
    }

    fun setLlmEnabled(on: Boolean): Boolean {
        synchronized(lock) {
            config.llmEnabled = on
            persistLocked()
        }
        return true
    }

    /** 清掉「今天」的问候去重（设置页「重置今日记录」） */
    fun clearTodayGreetings(nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            ProactiveRules.clearDayGreetings(state, nowMs)
            persistLocked()
        }
    }

    /** 今天已问候过的时段数（设置页状态展示用，0..4） */
    fun greetedTodayCount(nowMs: Long = System.currentTimeMillis()): Int {
        synchronized(lock) {
            val prefix = ProactiveRules.dateKey(nowMs) + "|"
            return state.greeted.keys.count { it.startsWith(prefix) }
        }
    }

    // ------------------------------------------------------------------
    // 依赖注入（宿主接线；测试可注入 mock）
    // ------------------------------------------------------------------

    fun setRandom(rng: (() -> Double)?) {
        this.rng = rng ?: { Math.random() }
    }

    fun setLlmGenerator(generator: ((String) -> String?)?) {
        llmGenerator = generator
    }

    // ------------------------------------------------------------------
    // 主动问候 / 随机事件
    // ------------------------------------------------------------------

    /** 冷启触发（Activity 首次 onResume；与回前台共用去重） */
    fun onColdStart(lang: String, nowMs: Long = System.currentTimeMillis()): ProactiveUtterance? =
        greet(TRIGGER_COLD_START, lang, nowMs)

    /** 回前台触发（Activity 之后每次 onResume） */
    fun onForeground(lang: String, nowMs: Long = System.currentTimeMillis()): ProactiveUtterance? =
        greet(TRIGGER_FOREGROUND, lang, nowMs)

    /**
     * 主动问候：开关 → 安静时段 → 当日该时段去重 → 空闲门 → 先占坑落盘 → （可选 LLM）→ 模板。
     * 返回 null = 这次不该说（不打扰）。
     */
    fun greet(trigger: String, lang: String, nowMs: Long = System.currentTimeMillis()): ProactiveUtterance? {
        synchronized(lock) {
            val ready = idleCheck?.invoke() ?: true
            val skip = ProactiveRules.greetingSkipReason(config, state, nowMs, busy = !ready)
            if (skip.isNotEmpty()) return null
            val slot = ProactiveRules.slotOfMs(nowMs)
            // ★ 先占坑再产出：冷启/回前台/定时同时触发也只有一次能说出去
            ProactiveRules.markGreeted(state, nowMs, slot)
            persistLocked()

            var line: ProactiveLine? = null
            var source = SOURCE_TEMPLATE
            val gen = llmGenerator
            if (config.llmEnabled && gen != null) {
                val raw = try {
                    gen(ProactiveRules.buildPrompt(slot, WEATHER_UNKNOWN))
                } catch (t: Throwable) {
                    null
                }
                line = ProactiveRules.parseBiLine(raw)
                if (line != null) source = SOURCE_LLM
            }
            if (line == null) {
                line = ProactiveRules.pickLine(ProactiveRules.greetingTemplates(slot), rng())
            }
            val l = ProactiveRules.normalizeLang(lang)
            val textJa = line.ja
            val textZh = line.zh
            val u = ProactiveUtterance(
                kind = "greeting", slot = slot, textJa = textJa, textZh = textZh,
                text = if (l == "ja") textJa else textZh, lang = l, reason = "$trigger:$slot",
                source = source, weather = WEATHER_UNKNOWN, at = nowMs, eventId = "",
            )
            log("[proactive] greeting slot=$slot trigger=$trigger source=$source weather=unknown")
            return u
        }
    }

    /**
     * 随机小事件：开关 → 安静时段 → 空闲门 → 首次只建基线（不立刻触发）→ 上限/冷却/概率
     * → 事件池挑一条（排除最近用过）→ 写状态 → 返回台词。
     */
    fun maybeEvent(lang: String, nowMs: Long = System.currentTimeMillis()): ProactiveUtterance? {
        synchronized(lock) {
            if (!config.eventEnabled) return null
            if (ProactiveRules.isQuiet(ProactiveRules.minuteOfDay(nowMs), config.quietStart, config.quietEnd)) return null
            val ready = idleCheck?.invoke() ?: true
            if (!ready) return null
            // 跨天：内存里的计数先归零（文件在真正触发或下次 persist 时更新）
            val today = ProactiveRules.dateKey(nowMs)
            if (state.eventDay != today) {
                state.eventDay = today
                state.eventCount = 0
            }
            if (state.lastEventAt <= 0L) {
                // 首次评估：只记录「从现在开始冷却」，不立刻抛事件
                state.lastEventAt = nowMs
                persistLocked()
                return null
            }
            if (!ProactiveRules.rollEvent(config, state, nowMs, rng())) return null
            val id = ProactiveRules.pickEvent(WEATHER_UNKNOWN, state.recentEvents, rng())
            if (id.isEmpty()) return null
            val def = ProactiveRules.eventById(id) ?: return null
            ProactiveRules.consumeEvent(state, nowMs, id)
            ProactiveRules.pruneGreeted(state, nowMs, 8)
            persistLocked()
            val l = ProactiveRules.normalizeLang(lang)
            val u = ProactiveUtterance(
                kind = "event", slot = SLOT_EVENT, textJa = def.ja, textZh = def.zh,
                text = if (l == "ja") def.ja else def.zh, lang = l, reason = "event:$id",
                source = SOURCE_EVENT_POOL, weather = WEATHER_UNKNOWN, at = nowMs, eventId = id,
            )
            log("[proactive] event id=$id weather=unknown")
            return u
        }
    }

    /** 前台定时器 tick：先试问候（跨时段时），没有可说就按概率试随机事件 */
    fun tick(lang: String, nowMs: Long = System.currentTimeMillis()): ProactiveUtterance? {
        val g = greet(TRIGGER_TIMER, lang, nowMs)
        if (g != null) return g
        return maybeEvent(lang, nowMs)
    }

    /**
     * 启动 App 内前台定时器（默认 60 秒一次；最小 5 秒；首次 tick 在一个周期之后）。
     * 只应在 App 可见时运行：Activity.onResume 启动、onPause 调 [stopForegroundTimer]。
     * getLang 每次 tick 调用；onUtterance 在后台线程回调，宿主负责切主线程显示气泡 + 朗读。
     */
    fun startForegroundTimer(
        getLang: () -> String,
        onUtterance: (ProactiveUtterance) -> Unit,
        intervalMs: Long = 60000L,
    ) {
        stopForegroundTimer()
        val ms = if (intervalMs < 5000L) 5000L else intervalMs
        val ex = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "livetts-proactive").apply { isDaemon = true }
        }
        timerExecutor = ex
        timerRunning = true
        timerFuture = ex.scheduleWithFixedDelay({
            if (!timerRunning) return@scheduleWithFixedDelay
            try {
                val lang = try {
                    getLang()
                } catch (t: Throwable) {
                    "zh"
                }
                val u = tick(lang, System.currentTimeMillis())
                if (u != null) {
                    try {
                        onUtterance(u)
                    } catch (t: Throwable) {
                        log("[proactive] sink failed: ${t.message}")
                    }
                }
            } catch (t: Throwable) {
                // 忽略：下一 tick 继续
                log("[proactive] tick failed: ${t.message}")
            }
        }, ms, ms, TimeUnit.MILLISECONDS)
    }

    fun stopForegroundTimer() {
        timerRunning = false
        runCatching { timerFuture?.cancel(false) }
        timerFuture = null
        runCatching { timerExecutor?.shutdownNow() }
        timerExecutor = null
    }

    fun isTimerRunning(): Boolean = timerRunning
}
