package com.livetts.android.core.proactive

import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 主动关怀的纯函数区（对齐鸿蒙 2.0.1 `services/Proactive.ets` 的 PP_PURE 区间）。 */

const val SLOT_MORNING: String = "morning"
const val SLOT_NOON: String = "noon"
const val SLOT_EVENING: String = "evening"
const val SLOT_DEEP_NIGHT: String = "deep_night"
const val SLOT_EVENT: String = "event"

const val WEATHER_UNKNOWN: String = "unknown"
const val WEATHER_RAIN: String = "rain"
const val WEATHER_SNOW: String = "snow"
const val WEATHER_SUNNY: String = "sunny"
const val WEATHER_CLOUDY: String = "cloudy"

const val TRIGGER_COLD_START: String = "cold_start"
const val TRIGGER_FOREGROUND: String = "foreground"
const val TRIGGER_TIMER: String = "timer"

const val FREQ_LOW: String = "low"
const val FREQ_MEDIUM: String = "medium"
const val FREQ_HIGH: String = "high"

const val SOURCE_TEMPLATE: String = "template"
const val SOURCE_WEATHER_TEMPLATE: String = "weather_template"
const val SOURCE_LLM: String = "llm"
const val SOURCE_EVENT_POOL: String = "event_pool"

/** 主动关怀配置（持久化在 `files/proactive.json` 的 config 字段，字段名与鸿蒙一致） */
data class ProactiveConfig(
    var greetingEnabled: Boolean = true,
    /** 安静时段起点（HH:MM，含）；默认 23:30 */
    var quietStart: String = "23:30",
    /** 安静时段终点（HH:MM，不含）；默认 07:30。start == end 视为未启用 */
    var quietEnd: String = "07:30",
    var eventEnabled: Boolean = true,
    /** 两次随机事件的最小间隔（分钟） */
    var eventIntervalMin: Int = 180,
    /** 间隔满足后，每次 tick 触发随机事件的概率（0~1） */
    var eventChance: Double = 0.2,
    /** 设置页显示用档位：low / medium / high */
    var eventFrequency: String = FREQ_LOW,
    /** 每天随机事件上限 */
    var eventMaxPerDay: Int = 2,
    /** 天气感知（Android 端暂无联网天气能力；保留字段用于配置兼容） */
    var weatherEnabled: Boolean = true,
    /** 是否允许用注入的 LLM 生成问候（未注入时自动用模板） */
    var llmEnabled: Boolean = true,
    var weatherTimeoutMs: Int = 1200,
    var llmTimeoutMs: Int = 2500,
)

/** 去重/节流状态（持久化在 `files/proactive.json` 的 state 字段） */
data class ProactiveState(
    /** 'YYYY-MM-DD|slot' -> 已问候的时间戳（ms）；同一时段每天最多 1 次 */
    var greeted: MutableMap<String, Long> = LinkedHashMap(),
    /** 上次随机事件时间（ms）；0 = 尚未建立基线 */
    var lastEventAt: Long = 0L,
    /** 随机事件计数所属日期（YYYY-MM-DD） */
    var eventDay: String = "",
    /** 当天已触发随机事件次数 */
    var eventCount: Int = 0,
    /** 最近触发过的事件 id（避免连续重复；最多保留 5 个） */
    var recentEvents: MutableList<String> = ArrayList(),
)

/** 模板句：ja 供日语角色卡 TTS；zh 供中文卡 TTS 与气泡主行 */
data class ProactiveLine(val ja: String, val zh: String)

data class ProactiveEventDef(
    val id: String,
    val ja: String,
    val zh: String,
    /** 仅在匹配的天气下才出现；'' = 任意天气 */
    val weather: String = "",
)

/** 服务对外输出（上层用它显示气泡 + 朗读；服务从不自己播音） */
data class ProactiveUtterance(
    /** 'greeting' | 'event' */
    val kind: String,
    /** 'morning' | 'noon' | 'evening' | 'deep_night' | 'event' */
    val slot: String,
    val textJa: String,
    val textZh: String,
    /** 按角色语言选出的主台词 */
    val text: String,
    /** 'ja' | 'zh' */
    val lang: String,
    /** 'cold_start:morning' / 'foreground:noon' / 'timer:evening' / 'event:water' */
    val reason: String,
    /** 'template' | 'weather_template' | 'llm' | 'event_pool' */
    val source: String,
    /** rain / snow / sunny / cloudy / unknown */
    val weather: String,
    val at: Long,
    /** 随机事件 id；问候为空串 */
    val eventId: String,
)

object ProactiveRules {

    private fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

    private fun hasKana(s: String): Boolean {
        for (i in s.indices) {
            val c = s[i].code
            if ((c in 0x3041..0x3096) || (c in 0x30A1..0x30FA)) return true
        }
        return false
    }

    /** 角色语言归一：只区分 ja / zh（other → zh） */
    fun normalizeLang(lang: String?): String = if (lang == "ja") "ja" else "zh"

    fun defaultConfig(): ProactiveConfig = ProactiveConfig()

    fun defaultState(): ProactiveState = ProactiveState()

    /** 'HH:MM' / 'H:MM' → 两位补零 'HH:MM'；非法返回 '' */
    fun normalizeHHMM(raw: String?): String {
        if (raw == null) return ""
        val m = Regex("^([0-9]{1,2}):([0-9]{2})$").find(raw.trim()) ?: return ""
        val h = m.groupValues[1].toIntOrNull() ?: return ""
        val mi = m.groupValues[2].toIntOrNull() ?: return ""
        if (h < 0 || h > 23 || mi < 0 || mi > 59) return ""
        return pad2(h) + ":" + pad2(mi)
    }

    /** 用户改安静时段：返回 '' = 成功；否则错误文案（start === end 视为无效） */
    fun validateQuiet(startRaw: String, endRaw: String): String {
        val s = normalizeHHMM(startRaw)
        val e = normalizeHHMM(endRaw)
        if (s.isEmpty() || e.isEmpty()) return "时间格式应为 HH:MM（例如 23:30 / 07:30）"
        if (s == e) return "安静时段的开始和结束不能相同"
        return ""
    }

    /** 某时刻的本地分钟数 0..1439 */
    fun minuteOfDay(ms: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val d = Instant.ofEpochMilli(ms).atZone(zone)
        return d.hour * 60 + d.minute
    }

    /** 时段：早 05:00–10:59 / 午 11:00–16:59 / 晚 17:00–22:59 / 深夜 23:00–04:59 */
    fun slotOfHour(hour: Int): String = when {
        hour in 5..10 -> SLOT_MORNING
        hour in 11..16 -> SLOT_NOON
        hour in 17..22 -> SLOT_EVENING
        else -> SLOT_DEEP_NIGHT
    }

    fun slotOfMs(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        slotOfHour(Instant.ofEpochMilli(ms).atZone(zone).hour)

    fun slotLabelZh(slot: String): String = when (slot) {
        SLOT_MORNING -> "早上"
        SLOT_NOON -> "中午"
        SLOT_EVENING -> "晚上"
        SLOT_DEEP_NIGHT -> "深夜"
        else -> "现在"
    }

    /** 安静时段：[start, end) 半开区间，支持跨午夜（23:30–07:30）。非法/起止相同 → 未启用 */
    fun isQuiet(minuteOfDay: Int, startRaw: String, endRaw: String): Boolean {
        val sStr = normalizeHHMM(startRaw)
        val eStr = normalizeHHMM(endRaw)
        if (sStr.isEmpty() || eStr.isEmpty()) return false
        val s = sStr.substring(0, 2).toInt() * 60 + sStr.substring(3, 5).toInt()
        val e = eStr.substring(0, 2).toInt() * 60 + eStr.substring(3, 5).toInt()
        if (s == e) return false
        val m = ((minuteOfDay % 1440) + 1440) % 1440
        return if (s < e) m >= s && m < e else m >= s || m < e
    }

    /** 本地日期 key：YYYY-MM-DD */
    fun dateKey(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String {
        val d = Instant.ofEpochMilli(ms).atZone(zone)
        return "${d.year}-${pad2(d.monthValue)}-${pad2(d.dayOfMonth)}"
    }

    /** 去重 key：'YYYY-MM-DD|slot'（同一时段每天最多 1 次） */
    fun greetingKey(ms: Long, slot: String, zone: ZoneId = ZoneId.systemDefault()): String =
        dateKey(ms, zone) + "|" + slot

    fun alreadyGreeted(state: ProactiveState, ms: Long, slot: String, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        state.greeted.containsKey(greetingKey(ms, slot, zone))

    /** 只保留最近 keepDays 天（含今天）的问候记录，避免文件无限增长 */
    fun pruneGreeted(state: ProactiveState, nowMs: Long, keepDays: Int, zone: ZoneId = ZoneId.systemDefault()) {
        val days = if (keepDays < 1) 1 else keepDays
        val cutoff = dateKey(nowMs - (days - 1) * 86400000L, zone)
        val kept = LinkedHashMap<String, Long>()
        for ((k, v) in state.greeted) {
            if (k.length >= 10 && k.substring(0, 10) >= cutoff) kept[k] = v
        }
        state.greeted = kept
    }

    /** 标记某时段今天已问候（同时清理过期记录） */
    fun markGreeted(state: ProactiveState, ms: Long, slot: String, zone: ZoneId = ZoneId.systemDefault()) {
        state.greeted[greetingKey(ms, slot, zone)] = ms
        pruneGreeted(state, ms, 8, zone)
    }

    fun clearDayGreetings(state: ProactiveState, ms: Long, zone: ZoneId = ZoneId.systemDefault()) {
        val day = dateKey(ms, zone) + "|"
        val kept = LinkedHashMap<String, Long>()
        for ((k, v) in state.greeted) {
            if (!k.startsWith(day)) kept[k] = v
        }
        state.greeted = kept
    }

    // ---------------- 随机事件档位 / 节流 ----------------

    /** 把档位预设写到 cfg（low=180 分钟冷却 + 20% 机会 + 每天最多 2 次） */
    fun applyFrequency(cfg: ProactiveConfig, levelRaw: String?): Boolean {
        val level = levelRaw?.trim()?.lowercase() ?: ""
        return when (level) {
            FREQ_LOW -> {
                cfg.eventFrequency = FREQ_LOW
                cfg.eventIntervalMin = 180
                cfg.eventChance = 0.2
                cfg.eventMaxPerDay = 2
                true
            }
            FREQ_MEDIUM -> {
                cfg.eventFrequency = FREQ_MEDIUM
                cfg.eventIntervalMin = 90
                cfg.eventChance = 0.3
                cfg.eventMaxPerDay = 3
                true
            }
            FREQ_HIGH -> {
                cfg.eventFrequency = FREQ_HIGH
                cfg.eventIntervalMin = 30
                cfg.eventChance = 0.5
                cfg.eventMaxPerDay = 4
                true
            }
            else -> false
        }
    }

    fun frequencyLabel(level: String): String = when (level) {
        FREQ_MEDIUM -> "中：至少间隔 90 分钟，约 30% 机会，每天最多 3 次"
        FREQ_HIGH -> "高：至少间隔 30 分钟，约 50% 机会，每天最多 4 次"
        else -> "低（默认）：至少间隔 180 分钟，约 20% 机会，每天最多 2 次"
    }

    /** 冷却是否已过（lastEventAt<=0 表示尚无基线 → false，由服务首次调用时写入基线） */
    fun eventCooldownOk(state: ProactiveState, cfg: ProactiveConfig, nowMs: Long): Boolean {
        if (state.lastEventAt <= 0) return false
        return nowMs - state.lastEventAt >= cfg.eventIntervalMin * 60000L
    }

    /** 当日是否已达随机事件上限（跨天按 0 计） */
    fun eventCapReached(state: ProactiveState, cfg: ProactiveConfig, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        val today = dateKey(nowMs, zone)
        if (state.eventDay != today) return false
        return state.eventCount >= cfg.eventMaxPerDay
    }

    /** 本 tick 是否触发随机事件：开关 → 每日上限 → 冷却 → 概率（rngValue 由调用方注入） */
    fun rollEvent(cfg: ProactiveConfig, state: ProactiveState, nowMs: Long, rngValue: Double, zone: ZoneId = ZoneId.systemDefault()): Boolean {
        if (!cfg.eventEnabled) return false
        if (eventCapReached(state, cfg, nowMs, zone)) return false
        if (!eventCooldownOk(state, cfg, nowMs)) return false
        if (rngValue < 0 || rngValue >= 1) return false
        return rngValue < cfg.eventChance
    }

    /** 记一次随机事件（服务在真正产出 utterance 前调用） */
    fun consumeEvent(state: ProactiveState, nowMs: Long, eventId: String, zone: ZoneId = ZoneId.systemDefault()) {
        val today = dateKey(nowMs, zone)
        if (state.eventDay != today) {
            state.eventDay = today
            state.eventCount = 1
        } else {
            state.eventCount += 1
        }
        state.lastEventAt = nowMs
        state.recentEvents.add(eventId)
        while (state.recentEvents.size > 5) state.recentEvents.removeAt(0)
    }

    // ---------------- 模板句（ja + zh，逐字对齐鸿蒙） ----------------

    val greetings: Map<String, List<ProactiveLine>> = mapOf(
        SLOT_MORNING to listOf(
            ProactiveLine("おはよう。今日もいい一日にしようね。", "早上好，今天也一起加油吧。"),
            ProactiveLine("おはよう。ちゃんと眠れた？", "早上好，睡得好吗？"),
            ProactiveLine("おはよう。朝ごはん、抜かないでね。", "早上好，别不吃早饭哦。"),
        ),
        SLOT_NOON to listOf(
            ProactiveLine("お昼だね。少し休んで、ちゃんとごはん食べた？", "中午啦，休息一下，好好吃饭了吗？"),
            ProactiveLine("こんにちは。午後も無理しすぎないでね。", "下午好，下午也别太勉强自己哦。"),
            ProactiveLine("お昼の時間だよ。ちょっと一息つこうか。", "到午休时间啦，稍微歇一会儿吧。"),
        ),
        SLOT_EVENING to listOf(
            ProactiveLine("おつかれさま。今日も一日、よくがんばったね。", "辛苦啦，今天也努力了一整天呢。"),
            ProactiveLine("こんばんは。今日はどんな一日だった？", "晚上好，今天过得怎么样？"),
            ProactiveLine("夕方だね。そろそろ一息ついてもいいんじゃない？", "到傍晚了，差不多可以歇一歇了吧？"),
        ),
        SLOT_DEEP_NIGHT to listOf(
            ProactiveLine("こんばんは。まだ起きてるの？早く休んでね。", "晚上好，还没睡吗？早点休息哦。"),
            ProactiveLine("夜更かしはダメだよ。ちゃんと休もうね。", "别熬夜啦，好好休息吧。"),
            ProactiveLine("静かな夜だね。おやすみ、また明日。", "安静的夜晚呢，晚安，明天见。"),
        ),
    )

    val weatherAddons: Map<String, ProactiveLine> = mapOf(
        WEATHER_RAIN to ProactiveLine("外は雨みたい。傘、忘れないでね。", "外面好像在下雨，别忘了带伞。"),
        WEATHER_SNOW to ProactiveLine("雪が降ってるみたい。あたたかくしてね。", "好像在下雪，注意保暖哦。"),
        WEATHER_SUNNY to ProactiveLine("今日はいいお天気みたいだね。", "今天天气好像不错呢。"),
        WEATHER_CLOUDY to ProactiveLine("空はちょっと曇ってるみたい。", "外面好像有点阴天。"),
    )

    val events: List<ProactiveEventDef> = listOf(
        ProactiveEventDef("water", "突然だけど、ちゃんとお水飲んでる？", "突然想问你…今天有没有好好喝水？"),
        ProactiveEventDef("stretch", "ねえ、ちょっと肩を回してみない？", "要不要稍微活动一下肩膀？"),
        ProactiveEventDef("eyes", "画面、見すぎてない？ちょっと目を休めようね。", "盯屏幕太久了吧？让眼睛休息一下嘛。"),
        ProactiveEventDef("sweet", "何か甘いもの、食べたくなっちゃった。", "突然有点想吃甜的了…"),
        ProactiveEventDef("music", "ねえ、今どんな音楽が好きなの？", "突然想问你，最近喜欢听什么歌？"),
        ProactiveEventDef("miss", "ふと、あなたのことを考えてた。", "突然想起你了…"),
        ProactiveEventDef("breathe", "一緒に、ひとつ深呼吸しよっか。", "一起深呼吸一下吧。"),
        ProactiveEventDef("sky_color", "今の空、どんな色？", "现在的天空是什么颜色的？"),
        ProactiveEventDef("rain_window", "窓の外、雨みたいだね。", "窗外好像下雨了？", weather = WEATHER_RAIN),
        ProactiveEventDef("snow_window", "外、雪みたいだよ。", "外面好像下雪了？", weather = WEATHER_SNOW),
        ProactiveEventDef("sunny_sky", "今日はお日さまが出てるみたい。", "外面好像出太阳了，心情也会变好吧？", weather = WEATHER_SUNNY),
    )

    fun greetingTemplates(slot: String): List<ProactiveLine> = greetings[slot] ?: greetings.getValue(SLOT_MORNING)

    /** 给模板挑一句（rngValue 由调用方注入 0..1） */
    fun pickLine(lines: List<ProactiveLine>, rngValue: Double): ProactiveLine {
        var idx = kotlin.math.floor(rngValue * lines.size).toInt()
        if (idx < 0 || idx != idx) idx = 0
        if (idx >= lines.size) idx = lines.size - 1
        return lines[idx]
    }

    fun weatherAddon(kind: String): ProactiveLine? = weatherAddons[kind]

    fun eventById(id: String): ProactiveEventDef? = events.firstOrNull { it.id == id }

    /** 从天气文案（中文结果等）归类；认不出 → unknown */
    fun weatherKindFromText(text: String?): String {
        val s = (text ?: "").lowercase()
        if (s.isEmpty()) return WEATHER_UNKNOWN
        if (Regex("雪|snow").containsMatchIn(s)) return WEATHER_SNOW
        if (Regex("雨|雷|rain|shower|drizzle").containsMatchIn(s)) return WEATHER_RAIN
        if (Regex("晴|clear|sunny").containsMatchIn(s)) return WEATHER_SUNNY
        if (Regex("云|雲|阴|陰|昙|くもり|曇|cloud|overcast").containsMatchIn(s)) return WEATHER_CLOUDY
        return WEATHER_UNKNOWN
    }

    /** 按天气与最近触发记录挑一个事件 id（先排除最近用过的；全是最近的就放开） */
    fun pickEvent(weatherKind: String, recentEvents: List<String>, rngValue: Double): String {
        val usable = events.filter { it.weather.isEmpty() || it.weather == weatherKind }
        val fresh = usable.filter { it.id !in recentEvents }
        val pool = if (fresh.isNotEmpty()) fresh else usable
        if (pool.isEmpty()) return ""
        var idx = kotlin.math.floor(rngValue * pool.size).toInt()
        if (idx < 0 || idx != idx) idx = 0
        if (idx >= pool.size) idx = pool.size - 1
        return pool[idx].id
    }

    /** 解析 LLM 返回的「日本語|||中文」；不合规返回 null（→ 调用方回落模板） */
    fun parseBiLine(raw: String?): ProactiveLine? {
        if (raw == null) return null
        val text = raw.trim()
        if (text.isEmpty()) return null
        val parts = text.split("|||")
        if (parts.size < 2) return null
        val ja = parts[0].trim()
        val zh = parts[1].trim()
        if (ja.isEmpty() || zh.isEmpty()) return null
        if (ja.length > 100 || zh.length > 140) return null
        if (Regex("[\\r\\n]").containsMatchIn(ja) || Regex("[\\r\\n]").containsMatchIn(zh)) return null
        if (!hasKana(ja)) return null
        // 端侧 G2P 会吞掉阿拉伯数字：LLM 的日语台词带数字直接判不合规，回落模板
        if (Regex("[0-9０-９]").containsMatchIn(ja)) return null
        return ProactiveLine(ja, zh)
    }

    /** LLM 提示词（只带时段与天气类别，不带用户对话/城市名/隐私） */
    fun buildPrompt(slot: String, weatherKind: String): String {
        val weatherZh = when (weatherKind) {
            WEATHER_RAIN -> "下雨"
            WEATHER_SNOW -> "下雪"
            WEATHER_SUNNY -> "晴"
            WEATHER_CLOUDY -> "多云/阴"
            else -> "未知（不要编造天气）"
        }
        return "你是角色本人。现在是" + slotLabelZh(slot) + "，天气：" + weatherZh + "。" +
            "请主动对用户说一句简短、自然、符合角色语气的关心话。" +
            "只输出一行，格式必须是：日语台词|||简体中文翻译。" +
            "不要引号、不要解释；日语必须含假名，不要出现阿拉伯数字或英文。"
    }

    /**
     * 纯决策：在给定状态上判断此刻是否应该问候。
     * 返回 '' = 可以问候；否则 'disabled' | 'busy' | 'quiet' | 'already_greeted'。
     */
    fun greetingSkipReason(
        cfg: ProactiveConfig,
        state: ProactiveState,
        nowMs: Long,
        busy: Boolean,
        zone: ZoneId = ZoneId.systemDefault(),
    ): String {
        if (!cfg.greetingEnabled) return "disabled"
        if (busy) return "busy"
        val slot = slotOfMs(nowMs, zone)
        if (isQuiet(minuteOfDay(nowMs, zone), cfg.quietStart, cfg.quietEnd)) return "quiet"
        if (alreadyGreeted(state, nowMs, slot, zone)) return "already_greeted"
        return ""
    }
}
