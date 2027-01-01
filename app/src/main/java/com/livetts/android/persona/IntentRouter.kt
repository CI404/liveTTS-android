package com.livetts.android.persona

import com.livetts.android.core.CloudChat
import com.livetts.android.core.CloudTools
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.random.Random

/**
 * 意图：把「用户明显想查什么」从对话里识别出来，直接由代码回答。
 *
 * 设计原则（PORT §9）：**能力靠代码，人格靠模板**。命中意图就用预置的几种傲娇说法
 * （随机挑一个），**不进 LLM**。
 *
 * 为什么要它：小模型生成能力有限，但只要不让它"想办法"、只让它"说话"就很稳；
 * 更重要的是**问时间不需要等几秒** —— 这类确定性问答应该是 0 延迟。
 * 一旦漏判落到 LLM，模型**并不知道真实时间/电量**，只能瞎编。
 */
enum class Intent(val id: String) {
    TIME("time"),
    DATE("date"),
    WEATHER("weather"),

    // ---- 以下四个是「确定性助手技能」：识别在这里，执行在 AssistantExt / A4 提醒模块 ----
    /** 查电量 */
    BATTERY("battery"),
    /** 打开应用 */
    OPEN_APP("open_app"),
    /** 设提醒 */
    REMINDER("reminder"),
    /** 设闹钟 */
    ALARM("alarm"),

    /** 没命中，交给 LLM */
    NONE("none"),
}

/**
 * 路由结果。
 *
 * @property intent 命中的意图；[Intent.NONE] 表示"交给 LLM"。
 * @property ja 现成的日语台词（[Intent.NONE] 时为空串）。
 * @property zh 现成的中文译文（[Intent.NONE] 时为空串）。
 */
data class RouteResult(val intent: Intent, val ja: String, val zh: String) {
    /** 是否命中（命中就必须跳过 LLM，PORT §9.2 优先级是硬要求）。 */
    val hit: Boolean get() = intent != Intent.NONE

    companion object {
        /** 没命中：调用方应当去跑 LLM。 */
        val MISS: RouteResult = RouteResult(Intent.NONE, "", "")
    }
}

/**
 * 路由用的时钟快照。
 *
 * 单独抽出来是为了**可测**：`route()` 读 `now` 之后所有分支都是纯函数，
 * 单测可以钉死一个时间点（鸿蒙侧直接 `new Date()`，测试只能靠运气）。
 *
 * @property dayOfWeek 0=日曜日, 1=月曜日 … 6=土曜日 —— 与 JS `Date.getDay()` 一致
 *   （Java 的 `DayOfWeek.value` 是 1=MONDAY … 7=SUNDAY，所以取了 `% 7`）。
 */
data class ClockSnapshot(
    val hour: Int,
    val minute: Int,
    val month: Int,
    val dayOfMonth: Int,
    val dayOfWeek: Int,
) {
    companion object {
        /** 当前时刻。 */
        fun now(zone: ZoneId = ZoneId.systemDefault()): ClockSnapshot = of(ZonedDateTime.now(zone))

        /** 指定时刻（单测用）。 */
        fun of(z: ZonedDateTime): ClockSnapshot = ClockSnapshot(
            hour = z.hour,
            minute = z.minute,
            month = z.monthValue,
            dayOfMonth = z.dayOfMonth,
            dayOfWeek = z.dayOfWeek.value % 7,
        )

        /** 指定时刻（单测用，只关心时分）。 */
        fun at(hour: Int, minute: Int): ClockSnapshot = ClockSnapshot(hour, minute, 1, 1, 4)

        /** 指定时刻（单测用，连日期一起）。 */
        fun at(hour: Int, minute: Int, month: Int, dayOfMonth: Int, dayOfWeek: Int): ClockSnapshot =
            ClockSnapshot(hour, minute, month, dayOfMonth, dayOfWeek)
    }
}

private val JA_DIGITS: Array<String> =
    arrayOf("ゼロ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう")

/**
 * 数字 → 日语假名（PORT §9.8，逐字移植 `IntentRouter.ets:51-63`），覆盖 0..99。
 *
 * ⚠ 必须转：端侧 G2P 会**整个丢掉阿拉伯数字**（实测 `0時11分。` -> 只剩 `.`），
 * 症状是"文字对但话说不全"。所以**所有送 TTS 的日语文本都不能含数字**。
 *
 * 偏差：超出 0..99 时返回阿拉伯数字本身（鸿蒙会产出 `undefined…`）。
 * 这里宁可读错也不砸异常 —— TTS 路径上抛异常等于这一轮没声音。
 */
fun jaNum(n: Int): String {
    if (n < 0 || n > 99) {
        return n.toString()
    }
    if (n < 10) {
        return JA_DIGITS[n]
    }
    val o = n % 10
    if (n < 20) {
        return "じゅう" + if (o == 0) "" else JA_DIGITS[o]
    }
    val t = n / 10
    return JA_DIGITS[t] + "じゅう" + if (o == 0) "" else JA_DIGITS[o]
}

/** 分钟的特殊读音（いっぷん/ろっぷん/はっぷん/じゅっぷん 这些不规则）。 */
private val MINUTE_SPECIAL: Map<Int, String> =
    mapOf(1 to "いっぷん", 6 to "ろっぷん", 8 to "はっぷん", 10 to "じゅっぷん")

/**
 * 分钟的日语读法（PORT §9.8，逐字移植 `IntentRouter.ets:66-89`），覆盖 0..59。
 *
 * 进位规则（照抄，别"优化"）：
 *  - 个位：`3` 是 `さんぷん`，其余 `ふん`（所以 4 分是 `よんふん` ——鸿蒙就是这么写的）；
 *  - 整十：`にじゅっぷん` / `さんじゅっぷん` / `よんじゅっぷん` / `ごじゅっぷん`；
 *  - 11~19：十位读**单独的** `じゅう`，不能拼成 `いちじゅうごふん`。
 *
 * ⚠ 已知瑕疵：`jaMinute(0)` 返回 `ゼロふん`（走 `n < 10` 分支）。日语正常说法是
 * 只说「じゅうにじ」。**不要改这里**（TIME 正则的其它调用点行为会一起变），
 * 调用处用 [IntentRouter.minutesJa] 跳过 0 分的分钟词。
 *
 * 偏差：超出 0..59 时返回阿拉伯数字（同上，不抛异常）。
 */
fun jaMinute(n: Int): String {
    if (n < 0 || n > 59) {
        return n.toString()
    }
    MINUTE_SPECIAL[n]?.let { return it }
    if (n < 10) {
        return jaNum(n) + if (n == 3) "ぷん" else "ふん"
    }
    val t = n / 10
    val o = n % 10
    if (o == 0) {
        return jaNum(t) + "じゅっぷん"
    }
    // 10-19 的十位读作单独的「じゅう」，不能拼成「いちじゅう」
    if (t == 1) {
        return "じゅう" + jaMinute(o)
    }
    return jaNum(t) + "じゅう" + jaMinute(o)
}

/**
 * 小时的日语读法（PORT §9.8，逐字移植 `IntentRouter.ets:92-106`）。
 *
 * `0時=れいじ`、`4時=よじ`、`7時=しちじ`、`9時=くじ`，其余 `jaNum(n) + じ`。
 */
fun jaHour(n: Int): String = when (n) {
    0 -> "れいじ"
    4 -> "よじ"
    7 -> "しちじ"
    9 -> "くじ"
    else -> jaNum(n) + "じ"
}

/** 补零到两位（鸿蒙 `pad2`）。中文文案允许阿拉伯数字，所以这里照抄不改。 */
fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

/**
 * 意图路由（PORT §9，逐字移植 `IntentRouter.ets:108-254`）。
 *
 * ## 移植最隐蔽的一类偏差：空白字符
 *
 * JS 的 `\s` **包含全角空格 U+3000**，Java/Kotlin 的 `\s` **不含**。所以凡是原正则里
 * 用 `\s` / `\S` 的地方，这里都显式写成 `[\s\u3000]` / `[^\s\u3000]`：
 *
 * | 正则 | 若照抄 Java 的 `\s` 会怎样 |
 * |---|---|
 * | `OPEN_APP_RE` 的 `\s*` | 「打开　微信」（全角空格）漏判 → 落到 LLM |
 * | `OPEN_APP_RE` 的 `\S{1,10}` | Java 的 `\S` **反而**包含 U+3000（因为 `\s` 不含它），语义与 JS 相反 |
 * | `hasTimeWord` 的 `\s*` | 「八　点叫我」漏判 → 落到 LLM（ASR 会吐全角空格） |
 *
 * 单测 `IntentRouterTest` 里专门钉了全角空格 case（A3 点出的坑）。
 * 注意别改成给 `Regex` 加 `UNICODE_CHARACTER_CLASS`：Kotlin 的 [RegexOption] 没有这个
 * 选项，得绕到 `java.util.regex.Pattern.compile`，那会让这层多一份不可测的构造。
 */
object IntentRouter {

    /** 日志出口（接线方注入 `android.util.Log`；单测里不用注入，避免 android 依赖）。 */
    @Volatile
    var logger: ((String) -> Unit)? = null

    /** 四条确定性技能命中的占位台词（PORT §9.7，逐字）。真正的台词在执行侧。 */
    const val PLACEHOLDER_JA: String = "ちょっとまってね。"
    const val PLACEHOLDER_ZH: String = "稍等。"

    private val WEEKDAY_JA: Array<String> =
        arrayOf("日曜日", "月曜日", "火曜日", "水曜日", "木曜日", "金曜日", "土曜日")
    private val WEEKDAY_ZH: Array<String> =
        arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")

    // ---- route() 的三条（PORT §9.3-§9.5）----

    /**
     * TIME（`IntentRouter.ets:127`，逐字）。
     *
     * 正则要松：用户会说「现在的时间怎么样」「几点了」「今何時」等各种变体，
     * 一旦漏掉就会落到 LLM —— 而 LLM 并不知道真实时间，只能瞎编。
     */
    private val TIME_RE = Regex(
        "几点|几时|什么时[间候]|时[间刻].*(样|多少|几)|现在.*时[间刻]|当[前刻].*时[间刻]|時[刻間]|何時|なんじ|いまなんじ",
    )

    /** DATE（`IntentRouter.ets:145`，逐字）。 */
    private val DATE_RE = Regex("几号|什么日期|星期几|周几|今日は何日|何曜日|日期")

    /**
     * WEATHER（`IntentRouter.ets:159`，逐字）。
     *
     * 天气能力已整体移除（PORT §10.2），但意图必须保留：用户问天气时直接回
     * 「看不见外面」比让 LLM 瞎编更诚实。
     */
    private val WEATHER_RE = Regex("天气|天気|气温|氣溫|下雨|下雪|冷不冷|热不热|多少度|何度|雨(吗|が|は)|雪(吗|が|は)")

    // ---- classify() 的五条（PORT §9.6，逐字 + 全角空白修正）----

    /** BATTERY（`IntentRouter.ets:208`）：只认这几个明确说法。 */
    private val BATTERY_RE = Regex("电量|電量|电池|電池|バッテリー|多少电|几格电|还有多少电")

    /**
     * OPEN_APP（`IntentRouter.ets:215`）：必须是「（帮我）打开/启动 + 名字」的短命令句。
     *
     * 为什么不列应用名白名单：由执行侧判断「这个名字我认不认识」，
     * 这样加应用只改一个地方。`^…$` 锚定 + 10 字上限是为了不误吞「打开心结」这种长句。
     *
     * 空白处理见类注释（`[\\s\\u3000]` / `[^\\s\\u3000]`）。
     */
    private val OPEN_APP_RE = Regex(
        "^(帮我|给我|你|麻烦|请)?[\\s\\u3000]*(打开|开启|启动|起動|开一下)[\\s\\u3000]*[^\\s\\u3000]{1,10}$",
    )

    /**
     * ALARM 关键词（`IntentRouter.ets:220`）：词最明确，**放在提醒前面先抢**。
     */
    private val ALARM_WORD_RE = Regex("闹钟|闹铃|アラーム|目覚まし|めざまし|叫我起床|叫我起来")

    /**
     * 「定/设/安排 + 钟点」也算闹钟（`IntentRouter.ets:228-231`）。
     *
     * 为什么补这一条：语音识别经常把「闹钟 / 闹铃」吃掉 ——
     * 实测「帮我定一个明天9点的闹铃」→ ASR 只给「定一个明天九点的」，没有关键词就掉进
     * LLM 变成闲聊。必须同时出现「N点/N时」，否则「订明天机票」会被误判成闹钟。
     */
    private val SET_VERB_RE = Regex("[定订設置设置安排设]")

    /** 同上：显式钟点（同样要处理全角空格：`九　点`）。 */
    private val HOUR_WORD_RE = Regex("[0-9〇零一二三四五六七八九十]+[\\s\\u3000]*[点时點時]")

    /**
     * 「叫我 / 起こして」（`IntentRouter.ets:235`）。
     *
     * 单独一个「叫我」太宽（"你叫我什么"），必须同时出现明确时间才算叫醒。
     */
    private val WAKE_CALL_RE = Regex("叫我|起こして|おこして")

    /** REMINDER（`IntentRouter.ets:240`）：必须有「提醒/别忘/知らせて」这类明确词。 */
    private val REMINDER_RE = Regex("提醒|别忘了|知らせて|しらせて|リマインド")

    // ---- hasTimeWord 的三条（PORT §9.6，逐字 + 全角空白修正）----

    /** `半\s*(小时|小時|時間|时间)` */
    private val HALF_HOUR_RE = Regex("半[\\s\\u3000]*(小时|小時|時間|时间)")

    /** `[0-9〇零…]\s*[点时點時]` */
    private val HOUR_TIME_WORD_RE = Regex("[0-9〇零一二三四五六七八九十][\\s\\u3000]*[点时點時]")

    /** `[0-9〇零…]\s*(秒钟|秒鐘|秒|分钟|分鐘|分|小时|小時|时间|時間)` */
    private val DURATION_WORD_RE =
        Regex("[0-9〇零一二三四五六七八九十][\\s\\u3000]*(秒钟|秒鐘|秒|分钟|分鐘|分|小时|小時|时间|時間)")

    /**
     * 分钟词的显示策略：**0 分不念**（PORT §9.8 已知瑕疵 1 建议的偏离）。
     *
     * 鸿蒙会把「12:00」念成「じゅうにじ**ゼロふん**」—— 日语正常说法只说「じゅうにじ」。
     * [jaMinute] 本身保持逐字不变（其它调用点行为不能变），只在文案拼装处跳过 0。
     */
    fun minutesJa(minute: Int): String = if (minute == 0) "" else jaMinute(minute)

    /**
     * 路由。命中就返回现成台词（0 延迟），没命中返回 [Intent.NONE] 交给 LLM。
     *
     * 优先级是硬要求：助手技能**故意放在最后**，不能抢 TIME/DATE/WEATHER 的既有说法。
     *
     * @param text 用户输入。
     * @param clock 时钟（默认取当前时刻；单测传固定值）。
     * @param random 变体选择用的随机源（默认 `Random.Default`；单测传定种子）。
     * @param weatherViaCloud 在线且联网工具已开启并同意隐私时，天气意图交给云端 LLM 的工具循环
     *   （CloudChat 在 `generate()` 内带 tools 调用 weather 工具）；否则保留原来的诚实占位。
     */
    fun route(
        text: String,
        clock: ClockSnapshot = ClockSnapshot.now(),
        random: Random = Random.Default,
        weatherViaCloud: Boolean = CloudTools.isEnabled() && CloudChat.enabled,
    ): RouteResult {
        val t = text.trim()
        if (t.isEmpty()) {
            return RouteResult.MISS
        }
        logger?.invoke("[intent] input=\"$t\" len=${t.length}")

        // ---- 时间 ----
        if (TIME_RE.containsMatchIn(t)) {
            val partJa = when {
                clock.hour < 6 -> "深夜"
                clock.hour < 12 -> "午前"
                clock.hour < 18 -> "午後"
                else -> "夜"
            }
            val partZh = when {
                clock.hour < 6 -> "凌晨"
                clock.hour < 12 -> "上午"
                clock.hour < 18 -> "下午"
                else -> "晚上"
            }
            // ⚠ 一律用假名：端侧 G2P 会丢掉阿拉伯数字（实测「0時11分。」-> 只剩「。」）。
            // 中文侧可以用阿拉伯数字，日语侧绝对不能。
            val hhJa = jaHour(clock.hour)
            val mmJa = minutesJa(clock.minute)
            val hh = clock.hour
            val mm = pad2(clock.minute)
            val variants = listOf(
                "今は${partJa}の${hhJa}${mmJa}よ。" to "现在是${partZh}${hh}点${mm}分。",
                "今は${hhJa}${mmJa}よ。そんなこと聞いてどうするの？" to "现在是${hh}点${mm}分。问这个干嘛？",
                "今${hhJa}${mmJa}。時間くらい自分で見なさいよ。" to "现在${hh}点${mm}分。时间自己看啊。",
            )
            val v = variants[random.nextInt(variants.size)]
            logger?.invoke("[intent] -> TIME")
            return RouteResult(Intent.TIME, v.first, v.second)
        }

        // ---- 日期 / 星期 ----
        if (DATE_RE.containsMatchIn(t)) {
            val wd = clock.dayOfWeek.coerceIn(0, 6)
            val dateJa =
                "${jaNum(clock.month)}がつ${jaNum(clock.dayOfMonth)}にち、${WEEKDAY_JA[wd]}"
            val dateZh = "${clock.month}月${clock.dayOfMonth}日，${WEEKDAY_ZH[wd]}"
            val variants = listOf(
                "今日は${dateJa}よ。" to "今天是${dateZh}。",
                "${dateJa}。忘れたの？" to "${dateZh}。忘了？",
            )
            val v = variants[random.nextInt(variants.size)]
            logger?.invoke("[intent] -> DATE")
            return RouteResult(Intent.DATE, v.first, v.second)
        }

        // ---- 天气 ----
        if (WEATHER_RE.containsMatchIn(t)) {
            // DS-12：在线（云端已启用）且联网工具已开启 + 已同意隐私 → 不抢答，交给云端 LLM 的
            // OpenAI tools 工具循环（weather 工具，结果标明来源）；本函数同步、不触网、不阻塞。
            if (weatherViaCloud) {
                logger?.invoke("[intent] -> WEATHER (cloud tools)")
                return RouteResult.MISS
            }
            // 纯单机（无 INTERNET、无定位权限），天气能力已整体移除。
            // 必须**明确说看不见**：不能落回「正在查」（假承诺），
            // 也不能交给 LLM（模型只会编一个温度出来）。
            logger?.invoke("[intent] -> WEATHER")
            return RouteResult(
                Intent.WEATHER,
                "外の様子は見えないのよ。窓の外、自分で見てきなさい。",
                "我看不见外面呢。你自己去窗边看一眼吧。",
            )
        }

        // ---- 确定性助手技能（电量 / 打开应用 / 提醒 / 闹钟）----
        // 优先级**故意放在最后**：不能抢 TIME/DATE/WEATHER 的既有说法。
        //
        // 这里只做**分类**。执行（读电量、启动 Activity、排闹钟）都是异步系统调用，
        // route() 是同步的、没法 await，所以只返回一句「稍等」的占位台词。
        // 调用方拿到 intent 后应去 await 执行侧，用它的结果替换这句占位。
        val skill = classify(t)
        if (skill != Intent.NONE) {
            logger?.invoke("[intent] -> ${skill.id} (placeholder)")
            return RouteResult(skill, PLACEHOLDER_JA, PLACEHOLDER_ZH)
        }

        logger?.invoke("[intent] -> NONE (llm)")
        return RouteResult.MISS
    }

    /**
     * 确定性助手技能的**分类器**（只管识别，不管执行）。
     *
     * 为什么单独抽出来：
     *  1. [route] 是同步的，执行要 await 系统 API，所以「判断」和「干活」必须分开；
     *  2. 执行侧也调用这个方法 —— 一处判断，两边不会打架。
     *
     * 正则一律往窄了写：**宁可漏判落到 LLM，也不要误判**。
     *
     * 顺序（照抄 `IntentRouter.ets:201-245`）：
     * 电量 → 打开应用 → 闹钟关键词 → 「定+钟点」→ 「叫我+时间词」→ 提醒。
     */
    fun classify(text: String): Intent {
        val t = text.trim()
        if (t.isEmpty()) {
            return Intent.NONE
        }

        // ---- 电量：只认这几个明确说法 ----
        if (BATTERY_RE.containsMatchIn(t)) {
            return Intent.BATTERY
        }

        // ---- 打开应用：必须是「（帮我）打开/启动 + 名字」的短命令句 ----
        if (OPEN_APP_RE.containsMatchIn(t)) {
            return Intent.OPEN_APP
        }

        // ---- 闹钟：词最明确，放在提醒前面先抢 ----
        if (ALARM_WORD_RE.containsMatchIn(t)) {
            return Intent.ALARM
        }
        // 语音识别吃掉「闹钟/闹铃」时的兜底：动词 + 点钟
        if (SET_VERB_RE.containsMatchIn(t) && HOUR_WORD_RE.containsMatchIn(t)) {
            return Intent.ALARM
        }

        // 「明天早上八点叫我」这种：单独一个「叫我」太宽，必须同时出现明确时间
        if (WAKE_CALL_RE.containsMatchIn(t) && hasTimeWord(t)) {
            return Intent.ALARM
        }

        // ---- 提醒：必须有「提醒/别忘/知らせて」这类明确词 ----
        if (REMINDER_RE.containsMatchIn(t)) {
            return Intent.REMINDER
        }

        return Intent.NONE
    }

    /**
     * 一句话里有没有明确的时间量词（给 [classify] 做窄判定用，PORT §9.6）。
     *
     * 鸿蒙侧是 `private`；这里开放出来是为了让单测能直接钉这三条正则
     * （包括全角空格 case），执行侧想复用也不必抄一份。
     */
    fun hasTimeWord(t: String): Boolean =
        HALF_HOUR_RE.containsMatchIn(t) ||
            HOUR_TIME_WORD_RE.containsMatchIn(t) ||
            DURATION_WORD_RE.containsMatchIn(t)
}
