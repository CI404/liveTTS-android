package com.livetts.android.core

import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * "明天早上八点叫我" / "三分钟后提醒我" → **绝对触发时刻**（epoch 毫秒）。
 *
 * ---------------------------------------------------------------------------
 * 为什么单独写一个纯函数
 * ---------------------------------------------------------------------------
 * `IntentRouter` 只做**分类**（是不是 ALARM/REMINDER），它按 `PERSONA_PORT.md` §9.6
 * 逐字移植，`RouteResult` 里**不携带解析结果**（A11 的设计：判断与执行分离）。
 * 所以"几点"这一步必须由执行侧补上 —— 就是这里。
 *
 * 纯 Kotlin、无 Android 依赖：可以在 JVM 单测里钉死"现在是几点"再断言（同 [IntentRouter]
 * 的 ClockSnapshot 思路）。
 *
 * ---------------------------------------------------------------------------
 * 支持的说法（覆盖实测输入 + 常见变体）
 * ---------------------------------------------------------------------------
 * 相对时间：
 *  - `三分钟后` / `10 分钟后` / `半小时后` / `一个小时后` / `30秒后` / `两小时以后`
 * 绝对时间：
 *  - `八点` / `8点` / `二十三点` / `八点半` / `八点一刻` / `八点十分`
 *  - 时段：`早上/上午/凌晨`（AM）、`下午/晚上/今晚/傍晚`（PM）
 *  - 日期：`今天/今晚`、`明天/明早/明晚`、`后天`
 *  - 没写日期：取"下一个还没到的该时刻"（今天已过就明天）
 *
 * 解析不出来（例如只说"设个闹钟"）返回 null，调用方必须**如实问一句"几点？"**，
 * 不许假装设好（这是 lead 定的验收项）。
 */
data class ParsedTime(
    /** 触发时刻（epoch 毫秒） */
    val triggerAtMillis: Long,
    /** 给中文气泡用：`明天 08:00` */
    val labelZh: String,
    /** 给日语台词用（**全假名**：端侧 G2P 会整段丢掉阿拉伯数字） */
    val labelJa: String,
    /** 是不是"闹钟"语义（ALARM 意图时用 setAlarmClock，会在状态栏出闹钟图标） */
    val isAlarmStyle: Boolean = false,
)

object TimeParser {

    /** 日语数字/单位的假名表（只覆盖 0..59 的分钟与 0..24 的小时，够用）。 */
    private val DIGITS_JA = arrayOf(
        "ゼロ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう",
    )

    /**
     * 解析入口。
     *
     * @param text 用户原话
     * @param nowMillis 当前时间（单测可钉死）
     * @param zone 时区
     * @return null = 没有可解析的时间
     */
    fun parse(
        text: String,
        nowMillis: Long = System.currentTimeMillis(),
        zone: ZoneId = ZoneId.systemDefault(),
    ): ParsedTime? {
        val s = text.trim()
        if (s.isEmpty()) return null
        val now = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(nowMillis), zone)

        // ---- ① 相对时间：X 分钟/小时/秒后 ----
        RELATIVE_RE.find(s)?.let { m ->
            val numText = m.groupValues[1]
            val unit = m.groupValues[2]
            //
            // 「半小时后」= 30 分钟，**不是 30 小时**。
            // parseNumber("半") 返回 30（那是给「八点半」的半小时分钟数用的），
            // 直接乘单位会把 半小时 算成 30 小时 —— 这个 bug 会让用户设出一个
            // 第二天才响的闹钟，而且不会有任何报错。所以这里单独处理。
            //
            if (numText == "半") {
                val millis = when {
                    unit.contains("秒") -> 30_000L
                    unit.contains("小时") || unit.contains("時間") || unit.contains("钟头") -> 30 * 60_000L
                    else -> 30_000L
                }
                val at = addExact(nowMillis, millis) ?: return null
                val atZ = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(at), zone)
                return ParsedTime(
                    triggerAtMillis = at,
                    labelZh = "半小时后（${hhmm(atZ)}）",
                    labelJa = "はんじかんご",
                )
            }
            val amount = parseNumber(numText) ?: return null
            // 溢出的离谱时长（如「999999999999999999分钟后」）返回 null 让调用方如实问「几点？」，
            // 而不是算出一个回绕的触发时刻或抛 ArithmeticException 崩掉对话。
            val millis = mulExact(amount, when {
                unit.contains("秒") -> 1000L
                unit.contains("小时") || unit.contains("時間") || unit.contains("钟头") -> 3_600_000L
                else -> 60_000L
            }) ?: return null
            if (millis <= 0) return null
            val at = addExact(nowMillis, millis) ?: return null
            val zhUnit = when {
                unit.contains("秒") -> "秒"
                unit.contains("小时") || unit.contains("時間") || unit.contains("钟头") -> "小时"
                else -> "分钟"
            }
            val jaUnit = when {
                unit.contains("秒") -> "びょう"
                unit.contains("小时") || unit.contains("時間") || unit.contains("钟头") -> "じかん"
                else -> "ふん"
            }
            val amountJa = numberJa(amount)
            val atZ = ZonedDateTime.ofInstant(java.time.Instant.ofEpochMilli(at), zone)
            return ParsedTime(
                triggerAtMillis = at,
                labelZh = "${amount}${zhUnit}后（${hhmm(atZ)}）",
                labelJa = "${amountJa}${jaUnit}ご",
            )
        }

        // ---- ② 绝对时间：小时（+分钟），可选日期/时段 ----
        // 先看 `8:30` / `8：30` 这种冒号写法 —— HOUR_RE 只认「点/时」，不认冒号，
        // 而文档里承诺支持 `8:30`，所以这里补一条独立正则。
        val colon = COLON_RE.find(s)
        val hourMatch = if (colon == null) HOUR_RE.find(s) else null
        if (colon == null && hourMatch == null) return null
        var hour: Int
        var minute = 0
        if (colon != null) {
            hour = colon.groupValues[1].toInt()
            minute = colon.groupValues[2].toInt()
            if (hour !in 0..23 || minute !in 0..59) return null
        } else {
            // 先按 Long 校验再转 Int：避免超大数字 toInt() 回绕后伪装成合法小时（如 2^32+8 → 8 点）。
            val hourLong = parseNumber(hourMatch!!.groupValues[1]) ?: return null
            if (hourLong !in 0L..24L) return null
            hour = hourLong.toInt()
            val rest = s.substring(hourMatch.range.last + 1)
            MINUTE_RE.find(rest)?.let { m ->
                val minuteLong = parseNumber(m.groupValues[1]) ?: 0L
                minute = if (minuteLong in 0L..59L) minuteLong.toInt() else 0
            }
            if (MINUTE_RE.containsMatchIn(rest).not()) {
                when {
                    rest.startsWith("半") -> minute = 30
                    rest.startsWith("一刻") -> minute = 15
                    rest.startsWith("三刻") -> minute = 45
                }
            }
            if (minute !in 0..59) minute = 0
        }

        // 时段词：早上/上午/凌晨 → AM；下午/晚上/今晚/傍晚 → PM
        val amWord = AM_RE.find(s)?.value
        val pmWord = PM_RE.find(s)?.value
        if (pmWord != null && hour < 12) hour += 12
        if (amWord != null && hour == 12) hour = 0
        if (hour == 24) hour = 0

        // 日期词
        val dayOffset = when {
            s.contains("后天") -> 2
            s.contains("明天") || s.contains("明日") || s.contains("明早") || s.contains("明晚") -> 1
            else -> 0
        }
        var date: LocalDate = now.toLocalDate().plusDays(dayOffset.toLong())
        var time = LocalTime.of(hour, minute)
        var candidate: ZonedDateTime = ZonedDateTime.of(date, time, zone)
        // 没写日期且该时刻今天已过 → 顺延到明天（"八点叫我" 在 09:00 说 = 明早八点）
        if (dayOffset == 0 && candidate.toInstant().toEpochMilli() <= nowMillis) {
            date = date.plusDays(1)
            candidate = ZonedDateTime.of(date, time, zone)
        }

        val dayJa = when (dayOffset) {
            2 -> "あさって"
            1 -> "あした"
            else -> if (date == now.toLocalDate()) "きょう" else "あした"
        }
        val periodJa = when {
            hour in 4..10 -> "あさ"
            hour in 11..12 -> "ひる"
            hour in 13..17 -> "ごご"
            else -> "よる"
        }
        val offsetJa = if (dayOffset == 0 && date != now.toLocalDate()) {
            "あしたの" + periodJa
        } else {
            dayJa + "の" + periodJa
        }
        val hh = hhmm(candidate)
        return ParsedTime(
            triggerAtMillis = candidate.toInstant().toEpochMilli(),
            labelZh = "${dayZh(dayOffset, now, date)} $hh",
            labelJa = "$offsetJa、${jaHour(hour)}${jaMinute(minute)}に",
        )
    }

    // ------------------------------------------------------------------
    // 内部：数字 / 标签
    // ------------------------------------------------------------------

    private val CN_NUM = mapOf(
        '零' to 0, '〇' to 0, '一' to 1, '二' to 2, '两' to 2, '三' to 3, '四' to 4,
        '五' to 5, '六' to 6, '七' to 7, '八' to 8, '九' to 9,
    )

    /** 阿拉伯数字或中文数字（支持 十/十五/二十/二十三/两/半/一刻 这类）。 */
    internal fun parseNumber(raw: String): Long? {
        // 「一个小时」「两个钟头」这类量词要去掉才能解析（否则 "个" 会掉进 else 分支返回 null）
        val s = raw.trim()
            .filter { it != ' ' && it != '　' }
            .removeSuffix("个")
            .removeSuffix("個")
        if (s.isEmpty()) return null
        s.toLongOrNull()?.let { return it }
        if (s == "半") return 30
        // 中文数字
        var total = 0
        var current = 0
        var seen = false
        for (ch in s) {
            when {
                ch == '十' -> {
                    if (current == 0) current = 1
                    total += current * 10
                    current = 0
                    seen = true
                }
                ch == '百' -> {
                    if (current == 0) current = 1
                    total += current * 100
                    current = 0
                    seen = true
                }
                CN_NUM.containsKey(ch) -> {
                    current = CN_NUM.getValue(ch)
                    seen = true
                }
                else -> return null
            }
        }
        if (!seen) return null
        return (total + current).toLong()
    }

    private fun numberJa(n: Long): String = when {
        n in 0..9 -> DIGITS_JA[n.toInt()]
        n == 10L -> "じゅう"
        n < 60 -> {
            val t = (n / 10).toInt()
            val o = (n % 10).toInt()
            (if (t == 1) "じゅう" else DIGITS_JA[t] + "じゅう") +
                if (o == 0) "" else DIGITS_JA[o]
        }
        else -> n.toString()
    }

    private fun jaHour(hour: Int): String = when (hour) {
        0 -> "れいじ"
        4 -> "よじ"
        7 -> "しちじ"
        9 -> "くじ"
        else -> numberJa(hour.toLong()) + "じ"
    }

    private fun jaMinute(minute: Int): String {
        if (minute == 0) return ""
        return when (minute) {
            1 -> "いっぷん"
            6 -> "ろっぷん"
            8 -> "はっぷん"
            10 -> "じゅっぷん"
            30 -> "はん"
            else -> {
                if (minute < 10) numberJa(minute.toLong()) + if (minute == 3) "ぷん" else "ふん"
                else {
                    val t = minute / 10
                    val o = minute % 10
                    if (o == 0) numberJa(t.toLong()) + "じゅっぷん"
                    else (if (t == 1) "じゅう" else numberJa(t.toLong()) + "じゅう") +
                        if (o == 3) "さんぷん" else numberJa(o.toLong()) + "ふん"
                }
            }
        }
    }

    private fun hhmm(t: ZonedDateTime): String =
        String.format("%02d:%02d", t.hour, t.minute)

    /** 精确加法：溢出返回 null（交给调用方如实返回“无法解析”，不崩溃、不产出回绕时刻）。 */
    private fun addExact(a: Long, b: Long): Long? = try { Math.addExact(a, b) } catch (_: ArithmeticException) { null }

    /** 精确乘法：溢出返回 null。 */
    private fun mulExact(a: Long, b: Long): Long? = try { Math.multiplyExact(a, b) } catch (_: ArithmeticException) { null }

    private fun dayZh(offset: Int, now: ZonedDateTime, date: LocalDate): String = when (offset) {
        2 -> "后天"
        1 -> "明天"
        else -> if (date == now.toLocalDate()) "今天" else "明天"
    }

    // ------------------------------------------------------------------
    // 正则
    // ------------------------------------------------------------------

    /**
     * X 分钟/小时/秒 后（允许中间有空格）。
     *
     * 数字组里带上「个」是为了让「**一个**小时后」「两个钟头后」能整体匹配上 ——
     * 否则正则会停在「一」，后面紧跟的「个」不匹配单位，整条相对时间规则失效，
     * 输入会掉进绝对时间分支甚至返回 null。量词由 [parseNumber] 里的 removeSuffix 去掉。
     */
    private val RELATIVE_RE = Regex(
        "([0-9]+|[零〇一二两三四五六七八九十百半个]+)[\\s\\u3000]*" +
            "(秒钟|秒鐘|秒|分钟|分鐘|分|小时|小時|時間|钟头|钟)[\\s\\u3000]*" +
            "(后|以后|之後|之后)"
    )

    /** 小时：`八点` / `8点` / `二十三点` / `8時`。冒号写法由 [COLON_RE] 处理。 */
    private val HOUR_RE = Regex("([0-9]+|[零〇一二两三四五六七八九十]+)[\\s\\u3000]*[点时點時]")

    /** 冒号写法：`8:30` / `8：30` / `23:59`。 */
    private val COLON_RE = Regex("([0-9]{1,2})[:：]([0-9]{2})")

    /** 分钟：`三十分` / `30分` / `八点十分` 里的 `十分`。 */
    private val MINUTE_RE = Regex("([0-9]+|[零〇一二两三四五六七八九十]+)[\\s\\u3000]*分")

    private val AM_RE = Regex("凌晨|早上|早晨|上午|清晨")
    // 「明晚八点」里只有单个「晚」字，原表只有「晚上」会漏判 → 补 `晚` 与 `明晚`。
    // 安全性：这里只在已经找到「X点」之后才用，所以「晚安」这类无时刻的句子不受影响。
    private val PM_RE = Regex("下午|午后|傍晚|晚上|今晚|夜里|明晚|晚间|晚")
}
