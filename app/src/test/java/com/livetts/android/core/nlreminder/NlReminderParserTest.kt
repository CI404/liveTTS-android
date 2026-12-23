package com.livetts.android.core.nlreminder

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 自然语言提醒解析器单测：中/日 50+ 例（逐条对照鸿蒙 `_tools/verify-assistant-proactive.mjs` 的 NL_CASES）
 * + 边界（跨午夜重复/过去日期/周一为一周开始/全角数字/相对时间上限/确认文案随 now 变化）。
 *
 * 固定 `now = 2026-12-15 10:00`（周二）与 `Asia/Shanghai` 时区，结果与机器时区无关。
 */
class NlReminderParserTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")
    private val now: Long = ts(2026, 12, 15, 10, 0)

    private fun ts(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, zone).toInstant().toEpochMilli()

    private fun D(mo: Int, d: Int, h: Int, mi: Int): Long = ts(2026, mo, d, h, mi)

    private fun rel(sec: Int): Long = now + sec * 1000L

    private fun parse(input: String, at: Long = now): ReminderParseResult =
        parseReminderText(input, at, zone)

    private data class Case(
        val input: String,
        val action: String,
        val repeat: String? = null,
        val at: Long? = null,
        val checkAt: Boolean = false,
        val title: String? = null,
        val hour: Int? = null,
        val minute: Int? = null,
        val relativeSec: Int? = null,
        val schedule: String? = null,
        val monthDay: Int? = null,
        val dow: List<Int>? = null,
        val shouldIntercept: Boolean? = null,
        val reason: String? = null,
    )

    private val cases: List<Case> = listOf(
        // ---- 中文：核心示例与各种组合 ----
        Case("明早7点叫我", "alarm", "none", D(12, 16, 7, 0), checkAt = true, title = "", hour = 7, minute = 0, schedule = "calendar"),
        Case("每天8点提醒我吃药", "reminder", "daily", D(12, 16, 8, 0), checkAt = true, title = "吃药", hour = 8, minute = 0, dow = listOf(1, 2, 3, 4, 5, 6, 7), schedule = "alarm"),
        Case("30分钟后提醒我", "reminder", "none", rel(1800), checkAt = true, title = "", relativeSec = 1800, schedule = "timer"),
        Case("下周二下午3点开会", "reminder", "none", D(12, 22, 15, 0), checkAt = true, title = "开会", hour = 15, minute = 0, schedule = "calendar"),
        Case("明天早上8点吃药", "reminder", "none", D(12, 16, 8, 0), checkAt = true, title = "吃药"),
        Case("每周一上午9点提醒我开会", "reminder", "weekly", D(12, 21, 9, 0), checkAt = true, title = "开会", dow = listOf(1), schedule = "alarm"),
        Case("每天晚上10点半提醒我睡觉", "reminder", "daily", hour = 22, minute = 30, title = "睡觉", schedule = "alarm"),
        Case("今天下午3点提醒我开会", "reminder", "none", D(12, 15, 15, 0), checkAt = true, title = "开会"),
        Case("后天中午12点提醒我吃饭", "reminder", "none", D(12, 17, 12, 0), checkAt = true, title = "吃饭"),
        Case("半小时后提醒我喝水", "reminder", "none", rel(1800), checkAt = true, title = "喝水", relativeSec = 1800, schedule = "timer"),
        Case("2小时后叫我", "alarm", "none", rel(7200), checkAt = true, relativeSec = 7200, schedule = "timer"),
        Case("今天下午3点开会", "reminder", "none", D(12, 15, 15, 0), checkAt = true, title = "开会"),
        Case("工作日上午9点提醒我打卡", "reminder", "weekdays", D(12, 16, 9, 0), checkAt = true, title = "打卡", dow = listOf(1, 2, 3, 4, 5), schedule = "alarm"),
        Case("每周一三五早上8点提醒我吃药", "reminder", "weekly", D(12, 16, 8, 0), checkAt = true, title = "吃药", dow = listOf(1, 3, 5)),
        Case("每周末晚上8点提醒我看电影", "reminder", "weekends", D(12, 19, 20, 0), checkAt = true, title = "看电影", dow = listOf(6, 7), schedule = "alarm"),
        Case("3天后提醒我交房租", "reminder", "none", rel(259200), checkAt = true, title = "交房租", relativeSec = 259200, schedule = "timer"),
        Case("今晚12点提醒我", "reminder", "none", D(12, 16, 0, 0), checkAt = true, hour = 0, minute = 0),
        Case("12:30提醒我", "reminder", "none", D(12, 15, 12, 30), checkAt = true, hour = 12, minute = 30),
        Case("8点提醒我", "reminder", "none", D(12, 16, 8, 0), checkAt = true, hour = 8, minute = 0),
        Case("每天8点提醒我吃药吧", "reminder", "daily", D(12, 16, 8, 0), checkAt = true, title = "吃药"),
        Case("下周五下午3点开会", "reminder", "none", D(12, 25, 15, 0), checkAt = true, title = "开会"),
        Case("这周五下午3点开会", "reminder", "none", D(12, 18, 15, 0), checkAt = true, title = "开会"),
        Case("周四早上7点叫我", "alarm", "none", D(12, 17, 7, 0), checkAt = true, title = ""),
        Case("每天早上7点提醒我吃药", "reminder", "daily", D(12, 16, 7, 0), checkAt = true, title = "吃药"),
        Case("半小时后叫我", "alarm", "none", rel(1800), checkAt = true, relativeSec = 1800, schedule = "timer"),
        // ---- 日语 ----
        Case("明日の朝7時に起こして", "alarm", "none", D(12, 16, 7, 0), checkAt = true, title = "", hour = 7, minute = 0),
        Case("30分後に知らせて", "reminder", "none", rel(1800), checkAt = true, title = "", relativeSec = 1800, schedule = "timer"),
        Case("毎日8時に薬を飲むようリマインドして", "reminder", "daily", D(12, 16, 8, 0), checkAt = true, title = "薬を飲む", dow = listOf(1, 2, 3, 4, 5, 6, 7)),
        Case("来週の火曜日の午後3時に会議", "reminder", "none", D(12, 22, 15, 0), checkAt = true, title = "会議", hour = 15),
        Case("毎週月曜日の朝9時にリマインドして", "reminder", "weekly", D(12, 21, 9, 0), checkAt = true, title = "", dow = listOf(1), schedule = "alarm"),
        Case("明日の午後3時に会議", "reminder", "none", D(12, 16, 15, 0), checkAt = true, title = "会議"),
        Case("毎晩10時に知らせて", "reminder", "daily", hour = 22, minute = 0, schedule = "alarm"),
        Case("毎月1日の朝8時にリマインドして", "reminder", "monthly", ts(2027, 1, 1, 8, 0), checkAt = true, monthDay = 1, schedule = "calendar"),
        Case("今朝7時に起こして", "none", reason = "none:past", shouldIntercept = true),
        // ---- 取消 ----
        Case("取消吃药提醒", "cancel", title = "吃药", shouldIntercept = true),
        Case("取消所有提醒", "cancel", title = "", shouldIntercept = true),
        Case("取消明天7点的闹钟", "cancel", title = "", hour = 7, minute = 0, at = D(12, 16, 7, 0), checkAt = true, shouldIntercept = true),
        Case("明日の薬のリマインドをキャンセルして", "cancel", title = "薬", shouldIntercept = true),
        // ---- 失败降级：none（无可靠时间 / 已过 / 提问 / 超过 7 天 / 无内容 / 歧义 / 日语） ----
        Case("今天早上7点提醒我吃药", "none", reason = "none:past", title = "吃药", shouldIntercept = true),
        Case("明天下午3点天气怎么样", "none", reason = "none:not-command", shouldIntercept = false),
        Case("明天下午3点可能下雨", "none", reason = "none:not-command", shouldIntercept = false),
        Case("下周二下午3点开会？", "none", reason = "none:not-command", shouldIntercept = false),
        Case("明天下午3点开会吗", "none", reason = "none:not-command", shouldIntercept = false),
        Case("提醒我吃药", "none", reason = "none:no-time", title = "吃药", shouldIntercept = true),
        Case("明天早上7点", "none", reason = "none:no-content", shouldIntercept = false),
        Case("8天后提醒我", "none", reason = "none:too-far", shouldIntercept = true),
        Case("每天早上", "none", reason = "none:no-time", shouldIntercept = false),
        Case("快一点提醒我", "none", shouldIntercept = true),
        Case("你好", "none", reason = "none:no-time", shouldIntercept = false),
        Case("今日の午前7時に起こして", "none", reason = "none:past", shouldIntercept = true),
    )

    @Test
    fun allCasesMatchHarmonyExpectations() {
        for (c in cases) {
            val r = parse(c.input)
            val errs = ArrayList<String>()
            if (r.action != c.action) errs += "action want=${c.action} got=${r.action}"
            if (c.repeat != null && r.repeat != c.repeat) errs += "repeat want=${c.repeat} got=${r.repeat}"
            if (c.checkAt && r.at != c.at) errs += "at want=${c.at} got=${r.at}"
            if (c.title != null && r.title != c.title) errs += "title want=「${c.title}」 got=「${r.title}」"
            if (c.reason != null && r.reason != c.reason) errs += "reason want=${c.reason} got=${r.reason}"
            if (c.hour != null && r.hour != c.hour) errs += "hour want=${c.hour} got=${r.hour}"
            if (c.minute != null && r.minute != c.minute) errs += "minute want=${c.minute} got=${r.minute}"
            if (c.relativeSec != null && r.relativeSec != c.relativeSec) errs += "relativeSec want=${c.relativeSec} got=${r.relativeSec}"
            if (c.schedule != null && r.schedule != c.schedule) errs += "schedule want=${c.schedule} got=${r.schedule}"
            if (c.monthDay != null && r.monthDay != c.monthDay) errs += "monthDay want=${c.monthDay} got=${r.monthDay}"
            if (c.dow != null && r.daysOfWeek != c.dow) errs += "dow want=${c.dow} got=${r.daysOfWeek}"
            if (c.shouldIntercept != null) {
                val si = nlLooksLikeReminderCommand(c.input, now, zone)
                if (si != c.shouldIntercept) errs += "shouldIntercept want=${c.shouldIntercept} got=$si"
            }
            // 通用健康断言：确认文案非空；confirmJa 不含阿拉伯数字（TTS 可读）；none 必须询问确认
            if (r.confirmText.isEmpty()) errs += "confirmText empty"
            if (r.confirmJa.isEmpty()) errs += "confirmJa empty"
            if (Regex("[0-9０-９]").containsMatchIn(r.confirmJa)) errs += "confirmJa has digits: ${r.confirmJa}"
            if (c.action == "none") {
                if (r.at != null) errs += "none should have at=null"
                if (!Regex("[？?]|请|什么时候|要设置").containsMatchIn(r.confirmText)) {
                    errs += "none confirmText does not ask for confirmation: ${r.confirmText}"
                }
            } else if (c.action == "reminder" || c.action == "alarm") {
                if (r.at == null || r.at!! <= now) errs += "successful parse must be in the future: ${r.at}"
                if (!r.confirmText.contains("提醒") && !r.confirmText.contains("叫")) {
                    errs += "confirmText should contain 提醒/叫: ${r.confirmText}"
                }
            }
            assertTrue("案例「${c.input}」失败：${errs.joinToString("；")}", errs.isEmpty())
        }
        // 成功解析（reminder/alarm）与 none 的用例数都不少于鸿蒙闸门口径
        assertTrue(cases.count { it.action == "reminder" || it.action == "alarm" } >= 20)
        assertTrue(cases.count { it.action == "none" } >= 8)
    }

    @Test
    fun confirmTextIsReadableAndMatchesExpected() {
        val alarm = parse("明早7点叫我")
        assertTrue(alarm.confirmText.contains("7:00"))
        assertTrue(alarm.confirmText.contains("起床"))
        val daily = parse("每天8点提醒我吃药")
        assertTrue(daily.confirmText.contains("每天"))
        assertTrue(daily.confirmText.contains("吃药"))
        val rel30 = parse("30分钟后提醒我")
        assertTrue(rel30.confirmText.contains("30 分钟"))
        assertTrue(rel30.confirmText.contains("10:30"))
        val none = parse("提醒我吃药")
        assertTrue(none.confirmText.contains("什么时候"))
        assertTrue(none.confirmText.contains("吃药"))
        val jaAlarm = parse("明日の朝7時に起こして")
        assertTrue(jaAlarm.confirmJa.contains("あした"))
        assertTrue(jaAlarm.confirmJa.contains("しちじ"))
    }

    @Test
    fun boundaryCases() {
        assertEquals(D(12, 21, 7, 0), parse("周一早上7点提醒我开会").at)
        assertEquals(D(12, 21, 7, 0), parse("下周一早上7点提醒我开会").at)
        assertEquals(D(12, 16, 7, 0), parse("早上7点提醒我").at)
        assertEquals(D(12, 15, 23, 0), parse("晚上11点提醒我").at)
        parse("上午12点提醒我").let {
            assertEquals(D(12, 16, 0, 0), it.at)
            assertEquals(0, it.hour)
        }
        parse("每天8点提醒我").let {
            assertEquals(D(12, 16, 8, 0), it.at)
            assertEquals("daily", it.repeat)
        }
        assertEquals(listOf(1, 3, 5), parse("每周一三五早上8点提醒我吃药").daysOfWeek)
        parse("8点提醒我").let {
            assertEquals(D(12, 16, 8, 0), it.at)
            assertEquals("reminder", it.action)
        }
        assertEquals("none", parse("   ").action)
        assertNull(parse("").at)
        parse("明早７点叫我").let {
            assertEquals("alarm", it.action)
            assertEquals(7, it.hour)
        }
        parse("3天后提醒我").let {
            assertEquals(now + 3L * 86400 * 1000, it.at)
            assertEquals(259200, it.relativeSec)
        }
        // 确认文案随 now 变化（12-15 说下周二 → 12月22日；12-20 说下周二 → 后天）
        val a = parse("下周二下午3点开会")
        val b = parse("下周二下午3点开会", ts(2026, 12, 20, 10, 0))
        assertTrue(a.confirmText.contains("12月22日"))
        assertTrue(b.confirmText.contains("后天"))
        assertFalse(a.confirmText == b.confirmText)
        // 取消指令保留时间（按 07:00 匹配要取消的提醒）
        parse("取消明天7点的闹钟").let {
            assertEquals(7, it.hour)
            assertEquals(0, it.minute)
        }
    }

    @Test
    fun moreChineseAndJapanesePhrases() {
        // 冒号 + 时段、半/一刻/三刻/分
        parse("下午3:30提醒我").let {
            assertEquals("reminder", it.action)
            assertEquals(15, it.hour)
            assertEquals(30, it.minute)
            assertEquals(D(12, 15, 15, 30), it.at)
        }
        parse("晚上10点半提醒我").let {
            assertEquals(22, it.hour)
            assertEquals(30, it.minute)
            assertEquals(D(12, 15, 22, 30), it.at)
        }
        parse("8点05分提醒我").let {
            assertEquals(8, it.hour)
            assertEquals(5, it.minute)
            assertEquals(D(12, 16, 8, 5), it.at)
        }
        parse("明晚8点提醒我开会").let {
            assertEquals("开会", it.title)
            assertEquals(D(12, 16, 20, 0), it.at)
        }
        // 相对时间边界：7 天可以 / 8 天太远
        assertEquals("reminder", parse("7天后提醒我").action)
        assertEquals("none:too-far", parse("8天后提醒我").reason)
        assertEquals("none:too-far", parse("8天后提醒我吃药").reason)
        // 「一点」歧义：没有日期/时段词 → none；有日期 → 01:00
        assertEquals("none", parse("快一点提醒我").action)
        assertEquals("none", parse("早一点叫我").action)
        parse("明天一点提醒我吃药").let {
            assertEquals("reminder", it.action)
            assertEquals(1, it.hour)
            assertEquals(D(12, 16, 1, 0), it.at)
        }
        // 每周/每月/工作日/周末的日语
        parse("毎週金曜日の夜8時に知らせて").let {
            assertEquals("weekly", it.repeat)
            assertEquals(listOf(5), it.daysOfWeek)
            assertEquals(20, it.hour)
        }
        parse("毎月31日の朝8時にリマインドして").let {
            assertEquals("monthly", it.repeat)
            assertEquals(31, it.monthDay)
            // 12-15 之后第一个 31 号是 2026-12-31（再下一次跳过 2 月 → 2027-03-31）
            assertEquals(ts(2026, 12, 31, 8, 0), it.at)
        }
        parse("毎朝7時に知らせて").let {
            assertEquals("daily", it.repeat)
            assertEquals(D(12, 16, 7, 0), it.at)
        }
        // 取消带标题 + 时间，确认文案带「（明天 07:00 的）」
        parse("取消明天7点的吃药提醒").let {
            assertEquals("cancel", it.action)
            assertEquals("吃药", it.title)
            assertTrue(it.confirmText.contains("7:00"))
        }
        // 每周五开会（无提醒词，时间+事项也算命令）
        parse("每周五下午3点开会").let {
            assertEquals("reminder", it.action)
            assertEquals("weekly", it.repeat)
            assertEquals(listOf(5), it.daysOfWeek)
            assertEquals("开会", it.title)
        }
        // 过去日期：这周五在周五晚上说 → none:past
        assertEquals("none:past", parse("这周五下午3点开会", D(12, 18, 20, 0)).reason)
        // 周三说「这周五」还有效
        assertEquals(D(12, 18, 15, 0), parse("这周五下午3点开会", D(12, 16, 10, 0)).at)
        // 日语「来週」以周一为一周开始
        assertEquals(D(12, 22, 15, 0), parse("来週の火曜日の午後3時に会議").at)
        // 无效/空输入不崩
        assertEquals("none", parse("……").action)
        assertEquals("none", parse("提醒").action)
        assertEquals("none", parse("???").action)
        assertEquals(false, nlLooksLikeReminderCommand("", now, zone))
        assertEquals(false, nlLooksLikeReminderCommand("   ", now, zone))
    }

    @Test
    fun numberParserSupportsChineseNumerals() {
        assertEquals(0, nlToNumber("零"))
        assertEquals(1, nlToNumber("一"))
        assertEquals(10, nlToNumber("十"))
        assertEquals(15, nlToNumber("十五"))
        assertEquals(23, nlToNumber("二十三"))
        assertEquals(30, nlToNumber("三十"))
        assertEquals(7, nlToNumber("7"))
        assertEquals(100, nlToNumber("百"))
        assertEquals(-1, nlToNumber(""))
        assertEquals(-1, nlToNumber("abc"))
        assertEquals(-1, nlToNumber("十百x"))
    }

    @Test
    fun repeatNextTriggerHelper() {
        val base = now // 2026-12-15 10:00 周二
        assertEquals(
            D(12, 16, 8, 0),
            nextTriggerAfter(REPEAT_DAILY, 8, 0, listOf(1, 2, 3, 4, 5, 6, 7), 0, base, zone),
        )
        assertEquals(
            D(12, 21, 9, 0),
            nextTriggerAfter(REPEAT_WEEKLY, 9, 0, listOf(1), 0, base, zone),
        )
        assertEquals(
            D(12, 16, 9, 0),
            nextTriggerAfter(REPEAT_WEEKDAYS, 9, 0, listOf(1, 2, 3, 4, 5), 0, base, zone),
        )
        // 周五 10:00 → 下周一 09:00
        assertEquals(
            D(12, 21, 9, 0),
            nextTriggerAfter(REPEAT_WEEKDAYS, 9, 0, listOf(1, 2, 3, 4, 5), 0, D(12, 18, 10, 0), zone),
        )
        // 周六 10:00 → 周日（周末）09:00；周日 10:00 之后 → 下周六 09:00
        assertEquals(
            D(12, 20, 9, 0),
            nextTriggerAfter(REPEAT_WEEKENDS, 9, 0, listOf(6, 7), 0, D(12, 19, 10, 0), zone),
        )
        assertEquals(
            D(12, 26, 9, 0),
            nextTriggerAfter(REPEAT_WEEKENDS, 9, 0, listOf(6, 7), 0, D(12, 20, 10, 0), zone),
        )
        // 每月 31 号：12-15 之后 → 2026-12-31；再下一次跳过 2 月 → 2027-03-31
        assertEquals(
            ts(2026, 12, 31, 8, 0),
            nextTriggerAfter(REPEAT_MONTHLY, 8, 0, emptyList(), 31, base, zone),
        )
        assertEquals(
            ts(2027, 3, 31, 8, 0),
            nextTriggerAfter(REPEAT_MONTHLY, 8, 0, emptyList(), 31, ts(2027, 1, 31, 8, 0), zone),
        )
        // 每月 1 号：12-15 之后 → 2027-01-01
        assertEquals(
            ts(2027, 1, 1, 8, 0),
            nextTriggerAfter(REPEAT_MONTHLY, 8, 0, emptyList(), 1, base, zone),
        )
        // 每月 15 号 10:00 之后：当月 15 号 10:00 已过 → 下月 15 号；09:59 之前 → 当天
        assertEquals(
            ts(2027, 1, 15, 10, 0),
            nextTriggerAfter(REPEAT_MONTHLY, 10, 0, emptyList(), 15, base, zone),
        )
        assertEquals(
            ts(2026, 12, 15, 11, 0),
            nextTriggerAfter(REPEAT_MONTHLY, 11, 0, emptyList(), 15, base, zone),
        )
        // 非重复/非法字段 → null
        assertNull(nextTriggerAfter(REPEAT_NONE, 8, 0, emptyList(), 0, base, zone))
        assertNull(nextTriggerAfter(REPEAT_DAILY, 24, 0, emptyList(), 0, base, zone))
        assertNull(nextTriggerAfter(REPEAT_MONTHLY, 8, 0, emptyList(), 0, base, zone))
        assertNull(nextTriggerAfter("unknown", 8, 0, emptyList(), 0, base, zone))
    }
}
