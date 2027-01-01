package com.livetts.android.core

import java.time.Instant
import java.time.LocalDate
import java.time.MonthDay
import java.time.ZoneId

/**
 * P2 主动关怀（对齐鸿蒙 `entry/src/main/ets/services/Proactive.ets`）——**纯决策层，无 Android 依赖**。
 *
 * 设计纪律：
 *  - 时钟 `clock`、随机 `rng`、时区 `zone`、事件源 `specialDays`、共享冷却 `sharedLastProactiveAt`
 *    全部注入 → JVM 单测可钉死"现在几点/随机数多少"；
 *  - 持久化走注入的 [Store]（Android 侧是 SharedPreferences，测试用 [MemoryStore]）；
 *  - 本文件不引用任何 android.* / Compose API。
 *
 * 与鸿蒙 Proactive.ets 的对齐项：
 *  - 时段问候：早 05:00–10:59 / 午 11:00–16:59 / 晚 17:00–22:59 / 深夜 23:00–04:59；
 *    每时段每天最多 1 次（key `YYYY-MM-DD|slot`，保留最近 8 天）；
 *  - 安静时段：默认 23:30–07:30，`[start, end)` 半开、支持跨午夜；`start == end` 视为无效（不静音）；
 *  - 随机小事件池 11 条（PP_EVENTS 逐字对齐，含 3 条天气限定）；排除最近 5 条（recentEvents）；
 *  - 频率档位：低=180 分钟/20%/每天 2 次；中=90/30%/3；高=30/50%/4（默认低）；
 *  - 首次评估只建 `lastEventAt` 基线、不立刻抛事件；跨天 `eventCount` 归零；
 *  - 模板句（4 时段 × 3 句 + 4 条天气附加句）逐字对齐鸿蒙；
 *  - 天气归类 `weatherKindFromText` 与鸿蒙同序（雪→雨→晴→阴）。
 *
 * Android 扩展（鸿蒙 Proactive.ets 没有、但本任务要求的事件）：
 *  - **节日/生日**（`maybeSpecialDay`）：公历固定节日内置 9 个 + 生日由 `specialDays` 注入
 *    （运行时从角色记忆 kind=birthday 解析，见 [parseBirthday]）；每天最多 1 次、计入事件每日上限与冷却；
 *  - **久未互动**（`maybeLongAbsence`）：`now - lastInteractionAt >= longAbsenceHours`（默认 72h）时触发一次，
 *    每天最多 1 次、计入事件每日上限与冷却；首次只建基线；
 *  - **与 B3 任务跟进共享冷却**：`sharedLastProactiveAt`（FollowUp 的 `last_proactive_at`）距今
 *    小于 `sharedCooldownMs`（默认 30 分钟）时不再主动开口（问候/特殊日/久未互动/随机事件全部让路），
 *    避免和任务跟进叠着说。
 *
 * 开关默认值按鸿蒙 Proactive.ets：greetingEnabled = true、eventEnabled = true（安静时段 23:30–07:30）。
 * 注意 Android 旧的 `Companion.greetings` 默认关（另一套"回前台问候"）；接入本模块后应只保留一条链路，
 * 否则两套问候会叠着说（见 DS-15 报告接线点）。
 */
object Proactive {

    // ---- 时段 ----
    const val SLOT_MORNING = "morning"
    const val SLOT_NOON = "noon"
    const val SLOT_EVENING = "evening"
    const val SLOT_DEEP_NIGHT = "deep_night"
    const val SLOT_EVENT = "event"

    // ---- 天气类别 ----
    const val WEATHER_UNKNOWN = "unknown"
    const val WEATHER_RAIN = "rain"
    const val WEATHER_SNOW = "snow"
    const val WEATHER_SUNNY = "sunny"
    const val WEATHER_CLOUDY = "cloudy"

    // ---- 触发来源 ----
    const val TRIGGER_COLD_START = "cold_start"
    const val TRIGGER_FOREGROUND = "foreground"
    const val TRIGGER_TIMER = "timer"

    // ---- 频率档位 ----
    const val FREQ_LOW = "low"
    const val FREQ_MEDIUM = "medium"
    const val FREQ_HIGH = "high"

    // ---- 台词来源 ----
    const val SOURCE_TEMPLATE = "template"
    const val SOURCE_WEATHER_TEMPLATE = "weather_template"
    const val SOURCE_EVENT_POOL = "event_pool"
    const val SOURCE_SPECIAL_DAY = "special_day"
    const val SOURCE_LONG_ABSENCE = "long_absence"

    // ---- 话语类型 ----
    const val KIND_GREETING = "greeting"
    const val KIND_EVENT = "event"
    const val KIND_SPECIAL_DAY = "special_day"
    const val KIND_LONG_ABSENCE = "long_absence"

    /** 状态/配置里最多保留的问候记录天数（鸿蒙 proactiveMarkGreeted 的 keepDays=8）。 */
    const val GREETED_KEEP_DAYS = 8

    /** 配置（默认值逐项对齐鸿蒙 proactiveDefaultConfig + 两个 Android 扩展字段）。 */
    data class Config(
        val greetingEnabled: Boolean = true,
        val quietStart: String = "23:30",
        val quietEnd: String = "07:30",
        val eventEnabled: Boolean = true,
        val eventIntervalMin: Int = 180,
        val eventChance: Double = 0.2,
        val eventFrequency: String = FREQ_LOW,
        val eventMaxPerDay: Int = 2,
        /** 天气感知：数据源未注入时不会查天气（仅按时间模板）；保留字段与鸿蒙配置对齐。 */
        val weatherEnabled: Boolean = true,
        /** 云端 LLM 润色：当前 Android 未接；保留字段与鸿蒙配置对齐。 */
        val llmEnabled: Boolean = true,
        val weatherTimeoutMs: Int = 1200,
        val llmTimeoutMs: Int = 2500,
        /** 久未互动阈值（小时）；0 = 关闭。 */
        val longAbsenceHours: Int = 72,
        /** 与 FollowUp 共享冷却（毫秒）；0 = 不共享。 */
        val sharedCooldownMs: Long = 30L * 60_000L,
    )

    /** 持久化状态（去重/冷却/上限的全部依据）。 */
    data class State(
        /** "YYYY-MM-DD|slot" -> 触发时刻（同一天同一时段只问候一次） */
        val greeted: Map<String, Long> = emptyMap(),
        /** 上次随机/特殊/久未互动事件的时刻（冷却起点；0 = 尚未建基线） */
        val lastEventAt: Long = 0L,
        /** eventCount 对应的本地日期 YYYY-MM-DD */
        val eventDay: String = "",
        val eventCount: Int = 0,
        /** 最近触发过的事件 id（最多 5 个，挑选时避开） */
        val recentEvents: List<String> = emptyList(),
        /** 上次用户互动时刻（久未互动计时起点；0 = 未记录） */
        val lastInteractionAt: Long = 0L,
        /** 今日已触发过特殊日事件的日期（YYYY-MM-DD；空 = 今天没有） */
        val specialDayShown: String = "",
        /** 今日已触发过久未互动事件的日期（YYYY-MM-DD；空 = 今天没有） */
        val absenceShownDay: String = "",
    )

    data class Snapshot(val config: Config = Config(), val state: State = State())

    data class Line(val ja: String, val zh: String)

    data class EventDef(val id: String, val ja: String, val zh: String, val weather: String? = null)

    /** 特殊日事件（节日/生日）；`id` 用于去重与日志，`labelZh` 给设置页/诊断。 */
    data class SpecialDay(val id: String, val labelZh: String, val line: Line)

    /** 一次"可以开口"的结果（宿主拿 textJa/textZh 上屏+朗读）。 */
    data class Utterance(
        val kind: String,
        val slot: String,
        val textJa: String,
        val textZh: String,
        val text: String,
        val lang: String,
        /** 触发原因（`cold_start:morning` / `event:water` / `special:birthday` / `long_absence`） */
        val reason: String,
        val source: String,
        val weather: String,
        val at: Long,
        val eventId: String,
    )

    /** 前台状态门（与 FollowUp.State 同一套语义：忙/朗读/录音/专注/面板/草稿/加载/切卡时不插话）。 */
    data class Input(
        val foreground: Boolean = true,
        val busy: Boolean = false,
        val speaking: Boolean = false,
        val recording: Boolean = false,
        val focus: Boolean = false,
        val panel: Boolean = false,
        val drafting: Boolean = false,
        val modelLoading: Boolean = false,
        val switchingCard: Boolean = false,
    ) {
        val canSpeak: Boolean
            get() = foreground && !busy && !speaking && !recording && !focus && !panel &&
                !drafting && !modelLoading && !switchingCard
    }

    interface Store {
        fun load(): Snapshot
        fun save(snapshot: Snapshot)
    }

    /** 测试/无持久化场景用的内存 Store。 */
    class MemoryStore(initial: Snapshot = Snapshot()) : Store {
        private var snap: Snapshot = initial
        @Synchronized override fun load(): Snapshot = snap
        @Synchronized override fun save(snapshot: Snapshot) {
            snap = snapshot
        }
    }

    // ------------------------------------------------------------------
    // 模板句（与鸿蒙 Proactive.ets 的 PP_GREETINGS / PP_WEATHER_ADDONS / PP_EVENTS 逐字对齐）
    // ------------------------------------------------------------------

    val GREETINGS: Map<String, List<Line>> = mapOf(
        SLOT_MORNING to listOf(
            Line("おはよう。今日もいい一日にしようね。", "早上好，今天也一起加油吧。"),
            Line("おはよう。ちゃんと眠れた？", "早上好，睡得好吗？"),
            Line("おはよう。朝ごはん、抜かないでね。", "早上好，别不吃早饭哦。"),
        ),
        SLOT_NOON to listOf(
            Line("お昼だね。少し休んで、ちゃんとごはん食べた？", "中午啦，休息一下，好好吃饭了吗？"),
            Line("こんにちは。午後も無理しすぎないでね。", "下午好，下午也别太勉强自己哦。"),
            Line("お昼の時間だよ。ちょっと一息つこうか。", "到午休时间啦，稍微歇一会儿吧。"),
        ),
        SLOT_EVENING to listOf(
            Line("おつかれさま。今日も一日、よくがんばったね。", "辛苦啦，今天也努力了一整天呢。"),
            Line("こんばんは。今日はどんな一日だった？", "晚上好，今天过得怎么样？"),
            Line("夕方だね。そろそろ一息ついてもいいんじゃない？", "到傍晚了，差不多可以歇一歇了吧？"),
        ),
        SLOT_DEEP_NIGHT to listOf(
            Line("こんばんは。まだ起きてるの？早く休んでね。", "晚上好，还没睡吗？早点休息哦。"),
            Line("夜更かしはダメだよ。ちゃんと休もうね。", "别熬夜啦，好好休息吧。"),
            Line("静かな夜だね。おやすみ、また明日。", "安静的夜晚呢，晚安，明天见。"),
        ),
    )

    val WEATHER_ADDONS: Map<String, Line> = mapOf(
        WEATHER_RAIN to Line("外は雨みたい。傘、忘れないでね。", "外面好像在下雨，别忘了带伞。"),
        WEATHER_SNOW to Line("雪が降ってるみたい。あたたかくしてね。", "好像在下雪，注意保暖哦。"),
        WEATHER_SUNNY to Line("今日はいいお天気みたいだね。", "今天天气好像不错呢。"),
        WEATHER_CLOUDY to Line("空はちょっと曇ってるみたい。", "外面好像有点阴天。"),
    )

    val EVENTS: List<EventDef> = listOf(
        EventDef("water", "突然だけど、ちゃんとお水飲んでる？", "突然想问你…今天有没有好好喝水？"),
        EventDef("stretch", "ねえ、ちょっと肩を回してみない？", "要不要稍微活动一下肩膀？"),
        EventDef("eyes", "画面、見すぎてない？ちょっと目を休めようね。", "盯屏幕太久了吧？让眼睛休息一下嘛。"),
        EventDef("sweet", "何か甘いもの、食べたくなっちゃった。", "突然有点想吃甜的了…"),
        EventDef("music", "ねえ、今どんな音楽が好きなの？", "突然想问你，最近喜欢听什么歌？"),
        EventDef("miss", "ふと、あなたのことを考えてた。", "突然想起你了…"),
        EventDef("breathe", "一緒に、ひとつ深呼吸しよっか。", "一起深呼吸一下吧。"),
        EventDef("sky_color", "今の空、どんな色？", "现在的天空是什么颜色的？"),
        EventDef("rain_window", "窓の外、雨みたいだね。", "窗外好像下雨了？", weather = WEATHER_RAIN),
        EventDef("snow_window", "外、雪みたいだよ。", "外面好像下雪了？", weather = WEATHER_SNOW),
        EventDef("sunny_sky", "今日はお日さまが出てるみたい。", "外面好像出太阳了，心情也会变好吧？", weather = WEATHER_SUNNY),
    )

    /** 久未互动（Android 扩展事件）：3 句模板，随机挑一句。 */
    val LONG_ABSENCE_LINES: List<Line> = listOf(
        Line("久しぶり。最近どうしてたの？ちょっと会いたかったよ。", "好久没聊啦，最近怎么样？有点想你了。"),
        Line("おかえり。しばらくぶりだね。元気にしてた？", "欢迎回来，好一阵子没见啦，还好吗？"),
        Line("やっと会えたね。話したいことがたくさんあるんだ。", "终于见到你啦，有好多话想跟你说。"),
    )

    /** 公历固定节日（农历节日/调休不在内置表里；可由宿主通过 `specialDays` 注入）。 */
    private val FESTIVALS: List<Pair<String, SpecialDay>> = listOf(
        "01-01" to SpecialDay("new_year", "元旦",
            Line("あけましておめでとう。今年もよろしくね。", "新年快乐，今年也请多关照。")),
        "02-14" to SpecialDay("valentine", "情人节",
            Line("今日はバレンタインデーだね。素敵な一日になるといいね。", "今天是情人节呢，愿你度过美好的一天。")),
        "03-08" to SpecialDay("womens_day", "妇女节",
            Line("今日は女性の日だね。いつもおつかれさま。", "今天是妇女节，辛苦啦。")),
        "05-01" to SpecialDay("labor_day", "劳动节",
            Line("今日はメーデーだね。ゆっくり休んでね。", "今天是劳动节，好好休息一下吧。")),
        "06-01" to SpecialDay("childrens_day", "儿童节",
            Line("今日は子どもの日だね。童心、忘れないでね。", "今天是儿童节，别忘了保持童心哦。")),
        "10-01" to SpecialDay("national_day", "国庆节",
            Line("今日は国慶節だね。いい休みになりますように。", "今天是国庆节，祝你假期愉快。")),
        "12-24" to SpecialDay("christmas_eve", "平安夜",
            Line("今夜はクリスマスイブだね。あったかくして過ごしてね。", "今晚是平安夜，暖暖地过吧。")),
        "12-25" to SpecialDay("christmas", "圣诞节",
            Line("メリークリスマス。今日もそばにいるよ。", "圣诞快乐，今天也在你身边。")),
        "12-31" to SpecialDay("new_years_eve", "跨年夜",
            Line("大みそかだね。今年も一年、おつかれさま。", "跨年夜啦，这一年也辛苦了。")),
    )

    /** 生日台词（生日由角色记忆注入，见 [parseBirthday]）。 */
    val BIRTHDAY_LINE: Line = Line(
        "お誕生日おめでとう。生まれてきてくれてありがとう。",
        "生日快乐！谢谢你来到这个世界上。",
    )

    // ------------------------------------------------------------------
    // 纯函数：默认值 / 时间 / 安静时段 / 去重
    // ------------------------------------------------------------------

    fun defaultConfig(): Config = Config()

    fun defaultState(): State = State()

    /** 'HH:MM' / 'H:MM' → 两位补零 'HH:MM'；非法返回 ''（与鸿蒙 proactiveNormalizeHHMM 一致）。 */
    fun normalizeHHMM(raw: String?): String {
        if (raw == null) return ""
        val m = Regex("^([0-9]{1,2}):([0-9]{2})$").matchEntire(raw.trim()) ?: return ""
        val h = m.groupValues[1].toIntOrNull() ?: return ""
        val mi = m.groupValues[2].toIntOrNull() ?: return ""
        if (h !in 0..23 || mi !in 0..59) return ""
        return pad2(h) + ":" + pad2(mi)
    }

    private fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

    /** 安静时段校验：'' = 成功；否则错误文案（start == end 视为无效：安静时段必须跨一段明确时间）。 */
    fun validateQuiet(startRaw: String, endRaw: String): String {
        val s = normalizeHHMM(startRaw)
        val e = normalizeHHMM(endRaw)
        if (s.isEmpty() || e.isEmpty()) return "时间格式应为 HH:MM（例如 23:30 / 07:30）"
        if (s == e) return "安静时段的开始和结束不能相同"
        return ""
    }

    /** 某时刻的本地分钟数 0..1439。 */
    fun minuteOfDay(ms: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val t = Instant.ofEpochMilli(ms).atZone(zone)
        return t.hour * 60 + t.minute
    }

    /** 时段：早 05:00–10:59 / 午 11:00–16:59 / 晚 17:00–22:59 / 深夜 23:00–04:59。 */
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

    /** 安静时段：[start, end) 半开区间，支持跨午夜（23:30–07:30）。格式非法/相等时返回 false（不静音）。 */
    fun isQuiet(minuteOfDay: Int, startRaw: String, endRaw: String): Boolean {
        val sStr = normalizeHHMM(startRaw)
        val eStr = normalizeHHMM(endRaw)
        if (sStr.isEmpty() || eStr.isEmpty()) return false
        val s = sStr.substring(0, 2).toInt() * 60 + sStr.substring(3, 5).toInt()
        val e = eStr.substring(0, 2).toInt() * 60 + eStr.substring(3, 5).toInt()
        if (s == e) return false
        val m = ((minuteOfDay % 1440) + 1440) % 1440
        return if (s < e) m in s until e else m >= s || m < e
    }

    /** 本地日期 key：YYYY-MM-DD。 */
    fun dateKey(ms: Long, zone: ZoneId = ZoneId.systemDefault()): String =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate().toString()

    fun localDate(ms: Long, zone: ZoneId = ZoneId.systemDefault()): LocalDate =
        Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()

    /** 去重 key：'YYYY-MM-DD|slot'（同一时段每天最多 1 次）。 */
    fun greetingKey(ms: Long, slot: String, zone: ZoneId = ZoneId.systemDefault()): String =
        dateKey(ms, zone) + "|" + slot

    fun alreadyGreeted(state: State, ms: Long, slot: String, zone: ZoneId = ZoneId.systemDefault()): Boolean =
        state.greeted.containsKey(greetingKey(ms, slot, zone))

    /** 只保留最近 keepDays 天（含今天）的问候记录，避免文件无限增长。按本地日历日切（跨 DST 也正确）。 */
    fun pruneGreeted(
        state: State,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
        keepDays: Int = GREETED_KEEP_DAYS,
    ): State {
        val days = if (keepDays < 1) 1 else keepDays
        val cutoff = localDate(nowMs, zone).minusDays((days - 1).toLong()).toString()
        val kept = LinkedHashMap<String, Long>()
        for ((k, v) in state.greeted) {
            if (k.length >= 10 && k.substring(0, 10) >= cutoff) kept[k] = v
        }
        return state.copy(greeted = kept)
    }

    /** 标记某时段今天已问候（同时清理过期记录）。 */
    fun markGreeted(state: State, ms: Long, slot: String, zone: ZoneId = ZoneId.systemDefault()): State {
        val next = LinkedHashMap(state.greeted)
        next[greetingKey(ms, slot, zone)] = ms
        return pruneGreeted(state.copy(greeted = next), ms, zone)
    }

    fun clearDayGreetings(state: State, ms: Long, zone: ZoneId = ZoneId.systemDefault()): State {
        val prefix = dateKey(ms, zone) + "|"
        return state.copy(greeted = state.greeted.filterKeys { !it.startsWith(prefix) })
    }

    fun greetedTodayCount(state: State, nowMs: Long, zone: ZoneId = ZoneId.systemDefault()): Int {
        val prefix = dateKey(nowMs, zone) + "|"
        return state.greeted.keys.count { it.startsWith(prefix) }
    }

    // ------------------------------------------------------------------
    // 纯函数：频率 / 冷却 / 上限 / 事件池
    // ------------------------------------------------------------------

    /** 把档位预设写到 Config；未知档位返回 null（不改配置）。 */
    fun withFrequency(cfg: Config, levelRaw: String): Config? = when (levelRaw.trim().lowercase()) {
        FREQ_LOW -> cfg.copy(eventFrequency = FREQ_LOW, eventIntervalMin = 180, eventChance = 0.2, eventMaxPerDay = 2)
        FREQ_MEDIUM -> cfg.copy(eventFrequency = FREQ_MEDIUM, eventIntervalMin = 90, eventChance = 0.3, eventMaxPerDay = 3)
        FREQ_HIGH -> cfg.copy(eventFrequency = FREQ_HIGH, eventIntervalMin = 30, eventChance = 0.5, eventMaxPerDay = 4)
        else -> null
    }

    fun frequencyLabel(level: String): String = when (level.trim().lowercase()) {
        FREQ_MEDIUM -> "中：至少间隔 90 分钟，约 30% 机会，每天最多 3 次"
        FREQ_HIGH -> "高：至少间隔 30 分钟，约 50% 机会，每天最多 4 次"
        else -> "低（默认）：至少间隔 180 分钟，约 20% 机会，每天最多 2 次"
    }

    /** 冷却是否已过（lastEventAt<=0 表示尚无基线 → false，由服务首次调用时写入基线）。 */
    fun eventCooldownOk(state: State, cfg: Config, nowMs: Long): Boolean {
        if (state.lastEventAt <= 0L) return false
        return nowMs - state.lastEventAt >= cfg.eventIntervalMin * 60_000L
    }

    /** 当日是否已达事件上限（跨天按 0 计）。 */
    fun eventCapReached(
        state: State,
        cfg: Config,
        nowMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        val today = dateKey(nowMs, zone)
        if (state.eventDay != today) return false
        return state.eventCount >= cfg.eventMaxPerDay
    }

    /** 本 tick 是否触发随机事件：开关 → 每日上限 → 冷却 → 概率（rngValue 由调用方注入 0..1）。 */
    fun rollEvent(
        cfg: Config,
        state: State,
        nowMs: Long,
        rngValue: Double,
        zone: ZoneId = ZoneId.systemDefault(),
    ): Boolean {
        if (!cfg.eventEnabled) return false
        if (eventCapReached(state, cfg, nowMs, zone)) return false
        if (!eventCooldownOk(state, cfg, nowMs)) return false
        if (rngValue.isNaN() || rngValue < 0.0 || rngValue >= 1.0) return false
        return rngValue < cfg.eventChance
    }

    /** 记一次事件（服务在真正产出 utterance 前调用）：跨天计数归零后 +1，写冷却与最近事件。 */
    fun consumeEvent(
        state: State,
        nowMs: Long,
        eventId: String,
        zone: ZoneId = ZoneId.systemDefault(),
    ): State {
        val today = dateKey(nowMs, zone)
        val count = if (state.eventDay != today) 1 else state.eventCount + 1
        val recent = (state.recentEvents + eventId).takeLast(5)
        return state.copy(eventDay = today, eventCount = count, lastEventAt = nowMs, recentEvents = recent)
    }

    /** 给模板挑一句（rngValue 由调用方注入 0..1）。 */
    fun pickLine(lines: List<Line>, rngValue: Double): Line {
        if (lines.isEmpty()) return Line("", "")
        var idx = if (rngValue.isNaN()) 0 else Math.floor(rngValue * lines.size).toInt()
        if (idx < 0) idx = 0
        if (idx >= lines.size) idx = lines.size - 1
        return lines[idx]
    }

    fun greetingTemplates(slot: String): List<Line> = GREETINGS[slot] ?: GREETINGS.getValue(SLOT_MORNING)

    fun weatherAddon(kind: String): Line? = WEATHER_ADDONS[kind.trim().lowercase()]

    fun eventById(id: String): EventDef? = EVENTS.firstOrNull { it.id == id }

    /** 从天气文案（中文/日文/英文）归类；认不出 → unknown（与鸿蒙同序：雪→雨→晴→阴）。 */
    fun weatherKindFromText(text: String?): String {
        val s = text?.lowercase() ?: return WEATHER_UNKNOWN
        if (s.isEmpty()) return WEATHER_UNKNOWN
        if (Regex("雪|snow").containsMatchIn(s)) return WEATHER_SNOW
        if (Regex("雨|雷|rain|shower|drizzle").containsMatchIn(s)) return WEATHER_RAIN
        if (Regex("晴|clear|sunny").containsMatchIn(s)) return WEATHER_SUNNY
        if (Regex("云|雲|阴|陰|昙|くもり|曇|cloud|overcast").containsMatchIn(s)) return WEATHER_CLOUDY
        return WEATHER_UNKNOWN
    }

    /** 归一：已知类别原样，其余（含空）→ unknown。 */
    fun normalizeWeather(kind: String?): String {
        val k = kind?.trim()?.lowercase() ?: return WEATHER_UNKNOWN
        return if (k == WEATHER_RAIN || k == WEATHER_SNOW || k == WEATHER_SUNNY || k == WEATHER_CLOUDY) k else WEATHER_UNKNOWN
    }

    /** 按天气与最近触发记录挑一个事件 id（先排除最近用过的；全是最近的就放开）。 */
    fun pickEvent(weatherKind: String, recentEvents: List<String>, rngValue: Double): String {
        val w = normalizeWeather(weatherKind)
        val usable = EVENTS.filter { it.weather == null || it.weather == w }
        val fresh = usable.filter { it.id !in recentEvents }
        val pool = if (fresh.isNotEmpty()) fresh else usable
        if (pool.isEmpty()) return ""
        var idx = if (rngValue.isNaN()) 0 else Math.floor(rngValue * pool.size).toInt()
        if (idx < 0) idx = 0
        if (idx >= pool.size) idx = pool.size - 1
        return pool[idx].id
    }

    // ------------------------------------------------------------------
    // 特殊日（节日/生日）数据源
    // ------------------------------------------------------------------

    /** 内置公历节日；宿主可包一层加上生日（运行时从角色记忆 kind=birthday 解析）。 */
    fun defaultSpecialDays(date: LocalDate): List<SpecialDay> {
        val key = pad2(date.monthValue) + "-" + pad2(date.dayOfMonth)
        return FESTIVALS.filter { it.first == key }.map { it.second }
    }

    /** 生日事件（公历月日；2 月 29 日只在闰年当天触发，平年不触发——不挪到 2/28 或 3/1）。 */
    fun birthdayDay(month: Int, day: Int): SpecialDay? {
        if (month !in 1..12 || day !in 1..31) return null
        return try {
            MonthDay.of(month, day)
            SpecialDay("birthday", "生日", BIRTHDAY_LINE)
        } catch (t: Throwable) {
            null
        }
    }

    /**
     * 从角色记忆文本里解析生日（公历月日）：支持"用户生日是3月5日"、"我的生日是1990年3月5日"、
     * "生日：12月25号" 等；"2月30日" 这类不存在的日期拒绝；解析不出返回 null。
     */
    fun parseBirthday(text: String): Pair<Int, Int>? {
        val m = Regex("(?:\\d{2,4}\\s*年\\s*)?(\\d{1,2}|[〇零一二两三四五六七八九十]{1,3})\\s*月\\s*(\\d{1,2}|[〇零一二两三四五六七八九十]{1,3})\\s*[日号]")
            .find(text) ?: return null
        val mo = calendarNumber(m.groupValues[1]) ?: return null
        val d = calendarNumber(m.groupValues[2]) ?: return null
        if (mo !in 1..12 || d !in 1..31) return null
        return try {
            MonthDay.of(mo, d)
            mo to d
        } catch (t: Throwable) {
            null
        }
    }

    internal fun calendarNumber(value: String): Int? {
        val v = value.trim()
        if (v.isEmpty()) return null
        if (v.all { it in '0'..'9' }) return v.toIntOrNull()
        val digits = mapOf(
            '〇' to 0, '零' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
            '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
        )
        if ('十' in v) {
            val parts = v.split('十')
            if (parts.size != 2) return null
            val tens = if (parts[0].isEmpty()) 1 else digits[parts[0][0]] ?: return null
            val ones = if (parts[1].isEmpty()) 0 else digits[parts[1][0]] ?: return null
            return tens * 10 + ones
        }
        var n = 0
        for (ch in v) {
            val d = digits[ch] ?: return null
            n = n * 10 + d
        }
        return n
    }

    fun normalizeLang(lang: String): String = if (lang.trim().lowercase() == "ja") "ja" else "zh"

    // ------------------------------------------------------------------
    // 引擎
    // ------------------------------------------------------------------

    class Engine(
        private val store: Store,
        private val clock: () -> Long = { System.currentTimeMillis() },
        private val rng: () -> Double = { Math.random() },
        private val zone: () -> ZoneId = { ZoneId.systemDefault() },
        private val specialDays: (LocalDate) -> List<SpecialDay> = { defaultSpecialDays(it) },
        /** 与 FollowUp 共享的上次主动发声时刻（FollowUp 的 last_proactive_at）；0 = 无。 */
        private val sharedLastProactiveAt: () -> Long = { 0L },
    ) {
        private val lock = Any()

        fun snapshot(): Snapshot = synchronized(lock) { store.load() }
        fun config(): Config = snapshot().config
        fun state(): State = snapshot().state

        private fun updateConfig(f: (Config) -> Config) {
            synchronized(lock) {
                val s = store.load()
                store.save(s.copy(config = f(s.config)))
            }
        }

        fun setGreetingEnabled(on: Boolean) = updateConfig { it.copy(greetingEnabled = on) }
        fun setEventEnabled(on: Boolean) = updateConfig { it.copy(eventEnabled = on) }
        fun setWeatherEnabled(on: Boolean) = updateConfig { it.copy(weatherEnabled = on) }
        fun setLlmEnabled(on: Boolean) = updateConfig { it.copy(llmEnabled = on) }

        /** 设置安静时段（HH:MM）。返回 '' = 成功；否则错误文案（页面原样展示）。 */
        fun setQuietHours(startRaw: String, endRaw: String): String {
            val err = validateQuiet(startRaw, endRaw)
            if (err.isNotEmpty()) return err
            updateConfig { it.copy(quietStart = normalizeHHMM(startRaw), quietEnd = normalizeHHMM(endRaw)) }
            return ""
        }

        /** 随机事件频率档位：low / medium / high；未知档位返回 false 不改配置。 */
        fun setEventFrequency(levelRaw: String): Boolean {
            synchronized(lock) {
                val s = store.load()
                val next = withFrequency(s.config, levelRaw) ?: return false
                store.save(s.copy(config = next))
                return true
            }
        }

        /** 直接改冷却/上限/概率（clamp 到鸿蒙 merge 的合法范围：5..1440 分钟 / 1..20 次 / 0..1）。 */
        fun setEventIntervalMin(minutes: Int) =
            updateConfig { it.copy(eventIntervalMin = minutes.coerceIn(5, 1440)) }

        fun setEventMaxPerDay(n: Int) = updateConfig { it.copy(eventMaxPerDay = n.coerceIn(1, 20)) }

        fun setEventChance(chance: Double) =
            updateConfig { it.copy(eventChance = if (chance.isNaN()) 0.0 else chance.coerceIn(0.0, 1.0)) }

        /** 久未互动阈值（小时）；0 = 关闭；上限 8760（一年）。 */
        fun setLongAbsenceHours(hours: Int) =
            updateConfig { it.copy(longAbsenceHours = hours.coerceIn(0, 24 * 365)) }

        /** 清掉「今天」的问候去重（方便设置页/调试重试；不影响历史其它日期）。 */
        fun clearTodayGreetings(now: Long = clock()) {
            synchronized(lock) {
                val s = store.load()
                store.save(s.copy(state = clearDayGreetings(s.state, now, zone())))
            }
        }

        fun greetedTodayCount(now: Long = clock()): Int =
            Proactive.greetedTodayCount(state(), now, zone())

        /** 记录一次用户互动（对话等）：久未互动的计时起点。 */
        fun noteInteraction(now: Long = clock()) {
            synchronized(lock) {
                val s = store.load()
                store.save(s.copy(state = s.state.copy(lastInteractionAt = now)))
            }
        }

        private fun sharedCooldownOk(cfg: Config, now: Long): Boolean {
            if (cfg.sharedCooldownMs <= 0L) return true
            val last = sharedLastProactiveAt()
            if (last <= 0L) return true
            if (now < last) return true
            return now - last >= cfg.sharedCooldownMs
        }

        /**
         * 主动问候：开关 → busy → 安静时段 → 共享冷却 → 当日该时段去重 → **先占坑落盘** → 模板（+天气附加句）。
         * 返回 null = 这次不该说（不打扰）。占坑后即使宿主展示失败也不会重复刷屏（与鸿蒙一致）。
         */
        fun greet(
            trigger: String = TRIGGER_TIMER,
            busy: Boolean = false,
            now: Long = clock(),
            weatherKind: String = WEATHER_UNKNOWN,
            lang: String = "zh",
        ): Utterance? = synchronized(lock) {
            val snap = store.load()
            val cfg = snap.config
            if (!cfg.greetingEnabled) return null
            if (busy) return null
            val z = zone()
            if (isQuiet(minuteOfDay(now, z), cfg.quietStart, cfg.quietEnd)) return null
            if (!sharedCooldownOk(cfg, now)) return null
            val slot = slotOfMs(now, z)
            if (alreadyGreeted(snap.state, now, slot, z)) return null

            // ★ 先占坑再返回：并发/异常时宁可不说话也不重复刷屏
            store.save(snap.copy(state = markGreeted(snap.state, now, slot, z)))

            val w = normalizeWeather(weatherKind)
            var line = pickLine(greetingTemplates(slot), rng())
            var source = SOURCE_TEMPLATE
            if (cfg.weatherEnabled && w != WEATHER_UNKNOWN) {
                val addon = weatherAddon(w)
                if (addon != null) {
                    line = Line(line.ja + addon.ja, line.zh + addon.zh)
                    source = SOURCE_WEATHER_TEMPLATE
                }
            }
            val l = normalizeLang(lang)
            Utterance(
                kind = KIND_GREETING, slot = slot,
                textJa = line.ja, textZh = line.zh,
                text = if (l == "ja") line.ja else line.zh,
                lang = l, reason = "$trigger:$slot", source = source,
                weather = w, at = now, eventId = "",
            )
        }

        /**
         * 节日/生日（Android 扩展）：开关 → busy → 安静时段 → 共享冷却 → 今日已说过 → 事件上限 → 挑一个。
         * 计入事件每日上限、写冷却与 recentEvents（`special:<id>`），每天最多 1 次。
         */
        fun maybeSpecialDay(
            busy: Boolean = false,
            now: Long = clock(),
            lang: String = "zh",
        ): Utterance? = synchronized(lock) {
            val snap = store.load()
            val cfg = snap.config
            if (!cfg.eventEnabled) return null
            if (busy) return null
            val z = zone()
            if (isQuiet(minuteOfDay(now, z), cfg.quietStart, cfg.quietEnd)) return null
            if (!sharedCooldownOk(cfg, now)) return null
            val today = dateKey(now, z)
            if (snap.state.specialDayShown == today) return null
            val days = try {
                specialDays(localDate(now, z))
            } catch (t: Throwable) {
                emptyList()
            }
            if (days.isEmpty()) return null
            val st = resetEventDay(snap.state, today)
            if (st.eventCount >= cfg.eventMaxPerDay) return null
            val pick = days[(rng() * days.size).toInt().coerceIn(0, days.size - 1)]
            val nextState = consumeEvent(st, now, "special:" + pick.id, z).copy(specialDayShown = today)
            store.save(snap.copy(state = nextState))
            val l = normalizeLang(lang)
            Utterance(
                kind = KIND_SPECIAL_DAY, slot = SLOT_EVENT,
                textJa = pick.line.ja, textZh = pick.line.zh,
                text = if (l == "ja") pick.line.ja else pick.line.zh,
                lang = l, reason = "special:" + pick.id, source = SOURCE_SPECIAL_DAY,
                weather = WEATHER_UNKNOWN, at = now, eventId = pick.id,
            )
        }

        /**
         * 久未互动（Android 扩展）：`now - lastInteractionAt >= longAbsenceHours` 时触发一次。
         * 首次只建基线（lastInteractionAt = now）；每天最多 1 次；计入事件每日上限与冷却。
         */
        fun maybeLongAbsence(
            busy: Boolean = false,
            now: Long = clock(),
            lang: String = "zh",
        ): Utterance? = synchronized(lock) {
            val snap = store.load()
            val cfg = snap.config
            if (!cfg.eventEnabled) return null
            if (cfg.longAbsenceHours <= 0) return null
            if (busy) return null
            val z = zone()
            if (isQuiet(minuteOfDay(now, z), cfg.quietStart, cfg.quietEnd)) return null
            if (!sharedCooldownOk(cfg, now)) return null
            // 首次：只建基线，不立刻触发
            if (snap.state.lastInteractionAt <= 0L) {
                store.save(snap.copy(state = snap.state.copy(lastInteractionAt = now)))
                return null
            }
            val gap = now - snap.state.lastInteractionAt
            if (gap < cfg.longAbsenceHours * 3_600_000L) return null
            val today = dateKey(now, z)
            if (snap.state.absenceShownDay == today) return null
            val st = resetEventDay(snap.state, today)
            if (st.eventCount >= cfg.eventMaxPerDay) return null
            val line = pickLine(LONG_ABSENCE_LINES, rng())
            val nextState = consumeEvent(st, now, "long_absence", z).copy(absenceShownDay = today)
            store.save(snap.copy(state = nextState))
            val l = normalizeLang(lang)
            Utterance(
                kind = KIND_LONG_ABSENCE, slot = SLOT_EVENT,
                textJa = line.ja, textZh = line.zh,
                text = if (l == "ja") line.ja else line.zh,
                lang = l, reason = "long_absence", source = SOURCE_LONG_ABSENCE,
                weather = WEATHER_UNKNOWN, at = now, eventId = "long_absence",
            )
        }

        /**
         * 随机小事件：开关 → busy → 安静时段 → 共享冷却 → 跨天归零 → 首次只建基线 → 冷却/上限/概率
         * → 天气（注入）→ 事件池挑一条（排除最近用过）→ 写状态 → 返回台词。
         */
        fun maybeEvent(
            busy: Boolean = false,
            now: Long = clock(),
            weatherKind: String = WEATHER_UNKNOWN,
            lang: String = "zh",
        ): Utterance? = synchronized(lock) {
            val snap = store.load()
            val cfg = snap.config
            if (!cfg.eventEnabled) return null
            if (busy) return null
            val z = zone()
            if (isQuiet(minuteOfDay(now, z), cfg.quietStart, cfg.quietEnd)) return null
            if (!sharedCooldownOk(cfg, now)) return null
            val today = dateKey(now, z)
            val st = resetEventDay(snap.state, today)
            if (st.lastEventAt <= 0L) {
                // 首次评估：只记录「从现在开始冷却」，不立刻抛事件
                store.save(snap.copy(state = st.copy(lastEventAt = now)))
                return null
            }
            if (!rollEvent(cfg, st, now, rng(), z)) return null
            val w = normalizeWeather(weatherKind)
            val id = pickEvent(w, st.recentEvents, rng())
            if (id.isEmpty()) return null
            val def = eventById(id) ?: return null
            val nextState = consumeEvent(st, now, id, z)
            store.save(snap.copy(state = nextState))
            val l = normalizeLang(lang)
            Utterance(
                kind = KIND_EVENT, slot = SLOT_EVENT,
                textJa = def.ja, textZh = def.zh,
                text = if (l == "ja") def.ja else def.zh,
                lang = l, reason = "event:$id", source = SOURCE_EVENT_POOL,
                weather = w, at = now, eventId = id,
            )
        }

        /**
         * 前台 tick（60s）：先试问候，再特殊日 → 久未互动 → 随机事件（每 tick 最多产出一条）。
         * [input] 任一"不能插话"的门为真时直接返回 null。
         */
        fun tick(
            trigger: String = TRIGGER_TIMER,
            input: Input = Input(),
            now: Long = clock(),
            weatherKind: String = WEATHER_UNKNOWN,
            lang: String = "zh",
        ): Utterance? {
            if (!input.canSpeak) return null
            greet(trigger, busy = false, now = now, weatherKind = weatherKind, lang = lang)?.let { return it }
            maybeSpecialDay(false, now, lang)?.let { return it }
            maybeLongAbsence(false, now, lang)?.let { return it }
            return maybeEvent(false, now, weatherKind, lang)
        }

        private fun resetEventDay(state: State, today: String): State =
            if (state.eventDay != today) state.copy(eventDay = today, eventCount = 0) else state
    }
}
