package com.livetts.android.reminder

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * P2 提醒重复类型（none/daily/weekly/weekdays/weekends/monthly）：
 *  - 自然语言解析（对齐鸿蒙 NLReminder.ets 的重复词：每天/每周X/工作日/周末/每月X号/日文毎週…）；
 *  - 下一次触发纯函数：普通日、月末、2 月、闰年、夏令时（春令时不存在时刻 / 冬令时重复时刻）、
 *    工作日/周末、跨年、时区变化；
 *  - 提醒页改重复类型（retarget）与 pending JSON 兼容（老文件无 repeat 字段 = 一次性）。
 *
 * 所有断言显式传 [ZoneId]，不依赖测试 JVM 默认时区。
 */
class ReminderRepeatTest {

    private val sh = ZoneId.of("Asia/Shanghai")
    private val la = ZoneId.of("America/Los_Angeles")
    private val london = ZoneId.of("Europe/London")
    private val tokyo = ZoneId.of("Asia/Tokyo")
    private val utc = ZoneId.of("UTC")
    private val auckland = ZoneId.of("Pacific/Auckland")

    private fun ms(zone: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        LocalDateTime.of(y, mo, d, h, mi).atZone(zone).toInstant().toEpochMilli()

    // ------------------------------------------------------------------ 解析

    @Test
    fun parseDailyZh() {
        for (s in listOf("每天八点提醒我", "每日八点", "天天早上八点", "每天 8:00 叫我", "每天下午三点提醒我")) {
            val p = ReminderRepeat.parse(s)
            assertNotNull(s, p)
            assertEquals(s, ReminderRepeat.DAILY, p!!.repeat)
            assertEquals(s, listOf(1, 2, 3, 4, 5, 6, 7), p.daysOfWeek)
            assertEquals(s, 0, p.monthDay)
        }
    }

    @Test
    fun parseDailyPeriodHints() {
        assertEquals("早上", ReminderRepeat.parse("每早八点提醒我")!!.periodHint)
        assertEquals("晚上", ReminderRepeat.parse("每晚十点提醒我")!!.periodHint)
        assertEquals("早上", ReminderRepeat.parse("毎朝八時に")!!.periodHint)
        assertEquals("晚上", ReminderRepeat.parse("毎晩十時に")!!.periodHint)
        assertEquals("傍晚", ReminderRepeat.parse("毎夕五時に")!!.periodHint)
        assertEquals(ReminderRepeat.DAILY, ReminderRepeat.parse("毎日八時")!!.repeat)
    }

    @Test
    fun parseWeeklyZh() {
        val p = ReminderRepeat.parse("每周一早上八点提醒我")!!
        assertEquals(ReminderRepeat.WEEKLY, p.repeat)
        assertEquals(listOf(1), p.daysOfWeek)
        assertEquals("每周一", p.matched)
        assertEquals(listOf(1, 3, 5), ReminderRepeat.parse("每周一三五八点")!!.daysOfWeek)
        assertEquals(listOf(7), ReminderRepeat.parse("每星期天八点")!!.daysOfWeek)
        assertEquals(listOf(2, 4), ReminderRepeat.parse("每礼拜二四早上七点")!!.daysOfWeek)
        assertEquals(listOf(6, 7), ReminderRepeat.parse("每周6日八点")!!.daysOfWeek)
        // 去重 + 升序
        assertEquals(listOf(1, 5), ReminderRepeat.parse("每周五一八点")!!.daysOfWeek)
    }

    @Test
    fun parseWeeklyJa() {
        assertEquals(listOf(1), ReminderRepeat.parse("毎週月曜日 八時")!!.daysOfWeek)
        assertEquals(ReminderRepeat.WEEKLY, ReminderRepeat.parse("毎週金曜 八時")!!.repeat)
        assertEquals(listOf(1, 2, 3, 4, 5), ReminderRepeat.parse("毎週平日 八時")!!.daysOfWeek)
        assertEquals(ReminderRepeat.WEEKDAYS, ReminderRepeat.parse("毎平日 八時")!!.repeat)
        assertEquals(listOf(6, 7), ReminderRepeat.parse("毎週末 八時")!!.daysOfWeek)
        assertEquals(ReminderRepeat.WEEKENDS, ReminderRepeat.parse("毎週末 八時")!!.repeat)
        assertEquals(listOf(7), ReminderRepeat.parse("毎週日曜 八時")!!.daysOfWeek)
    }

    @Test
    fun parseWeekdaysWeekendsZh() {
        assertEquals(ReminderRepeat.WEEKDAYS, ReminderRepeat.parse("每个工作日早上九点")!!.repeat)
        assertEquals(ReminderRepeat.WEEKDAYS, ReminderRepeat.parse("工作日八点")!!.repeat)
        assertEquals(ReminderRepeat.WEEKENDS, ReminderRepeat.parse("每个周末早上十点")!!.repeat)
        // "周末" 不带"每"不是重复（与鸿蒙一致）
        assertNull(ReminderRepeat.parse("周末早上十点提醒我"))
    }

    @Test
    fun parseMonthlyZhAndJa() {
        val p = ReminderRepeat.parse("每月15号早上九点")!!
        assertEquals(ReminderRepeat.MONTHLY, p.repeat)
        assertEquals(15, p.monthDay)
        assertEquals(31, ReminderRepeat.parse("每月三十一号八点")!!.monthDay)
        assertEquals(1, ReminderRepeat.parse("每月1日八点")!!.monthDay)
        assertEquals(20, ReminderRepeat.parse("每个月二十号八点")!!.monthDay)
        assertEquals(5, ReminderRepeat.parse("毎月五日 八時")!!.monthDay)
        assertEquals(12, ReminderRepeat.parse("毎月12日 八時")!!.monthDay)
        // 非法日期不认（32号/0号）
        assertNull(ReminderRepeat.parse("每月32号八点"))
        assertNull(ReminderRepeat.parse("每月0号八点"))
    }

    @Test
    fun parseOneShotHasNoRepeat() {
        assertNull(ReminderRepeat.parse("明天早上八点叫我"))
        assertNull(ReminderRepeat.parse("十分钟后提醒我喝水"))
        assertNull(ReminderRepeat.parse(""))
        assertNull(ReminderRepeat.parse("每周八点提醒我")) // 没写星期 → 不认（与鸿蒙一致）
    }

    @Test
    fun stripRepeatRemovesMatchedPhrase() {
        val p = ReminderRepeat.parse("每周一早上八点提醒我")
        assertEquals("早上八点提醒我", ReminderRepeat.stripRepeat("每周一早上八点提醒我", p))
        assertEquals("每天早上八点提醒我", ReminderRepeat.stripRepeat("每天早上八点提醒我", null))
    }

    @Test
    fun cnNumbers() {
        assertEquals(1, ReminderRepeat.cnNumber("一"))
        assertEquals(10, ReminderRepeat.cnNumber("十"))
        assertEquals(15, ReminderRepeat.cnNumber("十五"))
        assertEquals(20, ReminderRepeat.cnNumber("二十"))
        assertEquals(23, ReminderRepeat.cnNumber("二十三"))
        assertEquals(31, ReminderRepeat.cnNumber("三十一"))
        assertEquals(7, ReminderRepeat.cnNumber("7"))
        assertEquals(29, ReminderRepeat.cnNumber("二十九"))
        assertNull(ReminderRepeat.cnNumber("十十"))
        assertNull(ReminderRepeat.cnNumber("abc"))
    }

    @Test
    fun labelsZhAndJa() {
        assertEquals("仅一次", ReminderRepeat.labelZh(ReminderRepeat.NONE))
        assertEquals("每天", ReminderRepeat.labelZh("daily"))
        assertEquals("每周一、三", ReminderRepeat.labelZh("weekly", listOf(1, 3)))
        assertEquals("工作日（周一至周五）", ReminderRepeat.labelZh("weekdays"))
        assertEquals("周末（周六、周日）", ReminderRepeat.labelZh("weekends"))
        assertEquals("每月 15 日", ReminderRepeat.labelZh("monthly", emptyList(), 15))
        assertEquals(ReminderRepeat.NONE, ReminderRepeat.normalize("bogus"))
        assertEquals(ReminderRepeat.NONE, ReminderRepeat.normalize(null))
        assertEquals(ReminderRepeat.DAILY, ReminderRepeat.normalize(" DAILY "))
        assertEquals("まいにち", ReminderRepeat.labelJa("daily"))
        assertEquals("へいじつ", ReminderRepeat.labelJa("weekdays"))
        assertEquals("しゅうまつ", ReminderRepeat.labelJa("weekends"))
        assertEquals("まいしゅう げつようび", ReminderRepeat.labelJa("weekly", listOf(1)))
        assertEquals("まいつき にじゅうにち", ReminderRepeat.labelJa("monthly", emptyList(), 20))
        assertEquals("", ReminderRepeat.labelJa("none"))
    }

    // ------------------------------------------------------------------ 下一次触发：基础

    @Test
    fun dailyNextNormalDay() {
        val now = ms(sh, 2027, 1, 1, 7, 0)
        assertEquals(ms(sh, 2027, 1, 1, 8, 0), ReminderRepeat.nextAt("daily", 8, 0, afterMillis = now, zone = sh))
        // 正好到点 → 明天（严格晚于 now，不会设完立刻响）
        val at8 = ms(sh, 2027, 1, 1, 8, 0)
        assertEquals(ms(sh, 2027, 1, 2, 8, 0), ReminderRepeat.nextAt("daily", 8, 0, afterMillis = at8, zone = sh))
        // 已过 → 明天
        val at9 = ms(sh, 2027, 1, 1, 9, 0)
        assertEquals(ms(sh, 2027, 1, 2, 8, 0), ReminderRepeat.nextAt("daily", 8, 0, afterMillis = at9, zone = sh))
        // none 返回 null；非法钟面返回 null
        assertNull(ReminderRepeat.nextAt("none", 8, 0, afterMillis = now, zone = sh))
        assertNull(ReminderRepeat.nextAt("daily", 24, 0, afterMillis = now, zone = sh))
        assertNull(ReminderRepeat.nextAt("daily", 8, 60, afterMillis = now, zone = sh))
    }

    @Test
    fun dailyCrossYearAndEveryZone() {
        for (z in listOf(sh, utc, tokyo, la, london, auckland)) {
            val now = ms(z, 2026, 12, 31, 23, 0)
            assertEquals(z.id, ms(z, 2027, 1, 1, 7, 30), ReminderRepeat.nextAt("daily", 7, 30, afterMillis = now, zone = z))
        }
        val now = ms(sh, 2026, 12, 31, 23, 59)
        assertEquals(ms(sh, 2027, 1, 1, 23, 30), ReminderRepeat.nextAt("daily", 23, 30, afterMillis = now, zone = sh))
        // 0:00 的每天提醒
        assertEquals(ms(sh, 2027, 1, 2, 0, 0), ReminderRepeat.nextAt("daily", 0, 0, afterMillis = ms(sh, 2027, 1, 1, 0, 0), zone = sh))
    }

    @Test
    fun weeklyNext() {
        // 2027-01-01 是周五
        val fri = ms(sh, 2027, 1, 1, 7, 0)
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(1), afterMillis = fri, zone = sh))
        assertEquals(ms(sh, 2027, 1, 2, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(6), afterMillis = fri, zone = sh))
        // 今天就是周一但时间已过 → 下周一
        val monAfter = ms(sh, 2027, 1, 4, 9, 0)
        assertEquals(ms(sh, 2027, 1, 11, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(1), afterMillis = monAfter, zone = sh))
        // 今天就是周一且时间未到 → 今天
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(1), afterMillis = ms(sh, 2027, 1, 4, 7, 0), zone = sh))
        // 多选：周一/三/五；周四 → 周五；周五 09:00 → 下周一
        assertEquals(ms(sh, 2027, 1, 8, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(1, 3, 5), afterMillis = ms(sh, 2027, 1, 7, 12, 0), zone = sh))
        assertEquals(ms(sh, 2027, 1, 11, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(1, 3, 5), afterMillis = ms(sh, 2027, 1, 8, 9, 0), zone = sh))
        // 没有星期 → null（不崩）
        assertNull(ReminderRepeat.nextAt("weekly", 8, 0, emptyList(), afterMillis = fri, zone = sh))
        // 乱序/0(周日)/越界去重
        assertEquals(ms(sh, 2027, 1, 3, 8, 0), ReminderRepeat.nextAt("weekly", 8, 0, listOf(7, 0, 9, 7), afterMillis = fri, zone = sh))
    }

    @Test
    fun weekdaysAndWeekendsNext() {
        // 周五 09:00（08:00 已过）→ 下周一 08:00
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), ReminderRepeat.nextAt("weekdays", 8, 0, afterMillis = ms(sh, 2027, 1, 1, 9, 0), zone = sh))
        // 周六 → 周一
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), ReminderRepeat.nextAt("weekdays", 8, 0, afterMillis = ms(sh, 2027, 1, 2, 12, 0), zone = sh))
        // 周五 07:00 → 当天 08:00
        assertEquals(ms(sh, 2027, 1, 1, 8, 0), ReminderRepeat.nextAt("weekdays", 8, 0, afterMillis = ms(sh, 2027, 1, 1, 7, 0), zone = sh))
        // 周末：周日 09:00（08:00 已过）→ 下周六
        assertEquals(ms(sh, 2027, 1, 9, 8, 0), ReminderRepeat.nextAt("weekends", 8, 0, afterMillis = ms(sh, 2027, 1, 3, 9, 0), zone = sh))
        // 周一 → 周六
        assertEquals(ms(sh, 2027, 1, 9, 8, 0), ReminderRepeat.nextAt("weekends", 8, 0, afterMillis = ms(sh, 2027, 1, 4, 7, 0), zone = sh))
        // 周日 07:00 → 当天 08:00
        assertEquals(ms(sh, 2027, 1, 3, 8, 0), ReminderRepeat.nextAt("weekends", 8, 0, afterMillis = ms(sh, 2027, 1, 3, 7, 0), zone = sh))
    }

    // ------------------------------------------------------------------ 月末 / 2 月 / 闰年 / 跨年

    @Test
    fun monthlyNormalAndMonthEnd() {
        val jan20 = ms(sh, 2027, 1, 20, 9, 0)
        assertEquals(ms(sh, 2027, 2, 15, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 15, afterMillis = jan20, zone = sh))
        // 每月 31 日：1/31 09:00（08:00 已过）→ 3/31（2 月没有 31 日，跳过）
        assertEquals(ms(sh, 2027, 3, 31, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 31, afterMillis = ms(sh, 2027, 1, 31, 9, 0), zone = sh))
        // 2 月 1 日 → 3/31
        assertEquals(ms(sh, 2027, 3, 31, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 31, afterMillis = ms(sh, 2027, 2, 1, 0, 0), zone = sh))
        // 每月 30 日：1/31 → 3/30（2 月跳过）
        assertEquals(ms(sh, 2027, 3, 30, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 30, afterMillis = ms(sh, 2027, 1, 31, 9, 0), zone = sh))
        // 12 月 31 日之后 → 次年 1 月 31 日（跨年）
        assertEquals(ms(sh, 2028, 1, 31, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 31, afterMillis = ms(sh, 2027, 12, 31, 9, 0), zone = sh))
        // 每月 15 日当天 07:00 → 当天 08:00；08:00 整 → 下月 15 日
        assertEquals(ms(sh, 2027, 1, 15, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 15, afterMillis = ms(sh, 2027, 1, 15, 7, 0), zone = sh))
        assertEquals(ms(sh, 2027, 2, 15, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 15, afterMillis = ms(sh, 2027, 1, 15, 8, 0), zone = sh))
        // 非法 monthDay → null
        assertNull(ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 0, afterMillis = jan20, zone = sh))
        assertNull(ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 32, afterMillis = jan20, zone = sh))
    }

    @Test
    fun monthlyFebruary29AndLeapYear() {
        // 2027 非闰年：每月 29 日 → 3/29（2 月没有 29 日，跳过）
        assertEquals(ms(sh, 2027, 3, 29, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 29, afterMillis = ms(sh, 2027, 2, 1, 0, 0), zone = sh))
        // 2028 闰年：2/29 存在
        assertEquals(ms(sh, 2028, 2, 29, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 29, afterMillis = ms(sh, 2028, 1, 31, 9, 0), zone = sh))
        // 闰年 2/29 08:00 整 → 3/29
        assertEquals(ms(sh, 2028, 3, 29, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 29, afterMillis = ms(sh, 2028, 2, 29, 8, 0), zone = sh))
        // 2028-02-28 23:00 → 2/29 08:00
        assertEquals(ms(sh, 2028, 2, 29, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 29, afterMillis = ms(sh, 2028, 2, 28, 23, 0), zone = sh))
        // 2028 闰年 2/1 → 2/29
        assertEquals(ms(sh, 2028, 2, 29, 8, 0), ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 29, afterMillis = ms(sh, 2028, 2, 1, 0, 0), zone = sh))
    }

    // ------------------------------------------------------------------ 夏令时

    @Test
    fun dstSpringForwardLosAngeles() {
        // 2024-03-10 02:30 不存在（02:00→03:00）→ java.time 顺延到 03:30 PDT，不崩
        val before = ms(la, 2024, 3, 9, 12, 0)
        val next = ReminderRepeat.nextAt("daily", 2, 30, afterMillis = before, zone = la)!!
        assertEquals(ms(la, 2024, 3, 10, 3, 30), next)
        val z = Instant.ofEpochMilli(next).atZone(la)
        assertEquals(3, z.hour)
        assertEquals(30, z.minute)
        assertEquals("-07:00", z.offset.id)
        // 次日恢复 02:30（PDT）
        val after = ReminderRepeat.nextAt("daily", 2, 30, afterMillis = next, zone = la)!!
        assertEquals(ms(la, 2024, 3, 11, 2, 30), after)
        assertEquals(2, Instant.ofEpochMilli(after).atZone(la).hour)
        // 每天 07:30 在春令时当天仍是 07:30 PDT
        assertEquals(ms(la, 2024, 3, 10, 7, 30), ReminderRepeat.nextAt("daily", 7, 30, afterMillis = ms(la, 2024, 3, 9, 12, 0), zone = la))
        assertEquals("-07:00", Instant.ofEpochMilli(ms(la, 2024, 3, 10, 7, 30)).atZone(la).offset.id)
    }

    @Test
    fun dstFallBackLosAngeles() {
        // 2024-11-03 01:30 出现两次：取较早偏移（PDT, -07:00），且只响一次；下一次是 11-04 01:30 PST
        val before = ms(la, 2024, 11, 2, 12, 0)
        val next = ReminderRepeat.nextAt("daily", 1, 30, afterMillis = before, zone = la)!!
        val z = Instant.ofEpochMilli(next).atZone(la)
        assertEquals(2024, z.year)
        assertEquals(11, z.monthValue)
        assertEquals(3, z.dayOfMonth)
        assertEquals(1, z.hour)
        assertEquals(30, z.minute)
        assertEquals("-07:00", z.offset.id)
        val after = ReminderRepeat.nextAt("daily", 1, 30, afterMillis = next, zone = la)!!
        val z2 = Instant.ofEpochMilli(after).atZone(la)
        assertEquals(4, z2.dayOfMonth)
        assertEquals(1, z2.hour)
        assertEquals(30, z2.minute)
        assertEquals("-08:00", z2.offset.id)
        // 冬令时当天 07:30 是 PST(-08:00)
        val morning = ReminderRepeat.nextAt("daily", 7, 30, afterMillis = ms(la, 2024, 11, 2, 12, 0), zone = la)!!
        assertEquals("-08:00", Instant.ofEpochMilli(morning).atZone(la).offset.id)
    }

    @Test
    fun dstLondonAndAuckland() {
        // 伦敦 2024-03-31 01:30 不存在 → 02:30 BST (+01:00)
        val next = ReminderRepeat.nextAt("daily", 1, 30, afterMillis = ms(london, 2024, 3, 30, 12, 0), zone = london)!!
        val z = Instant.ofEpochMilli(next).atZone(london)
        assertEquals(31, z.dayOfMonth)
        assertEquals(2, z.hour)
        assertEquals(30, z.minute)
        assertEquals("+01:00", z.offset.id)
        // 伦敦 2024-10-27 01:30 重复 → 取较早偏移 BST (+01:00)，只响一次
        val fall = ReminderRepeat.nextAt("daily", 1, 30, afterMillis = ms(london, 2024, 10, 26, 12, 0), zone = london)!!
        val zf = Instant.ofEpochMilli(fall).atZone(london)
        assertEquals(27, zf.dayOfMonth)
        assertEquals(1, zf.hour)
        assertEquals("+01:00", zf.offset.id)
        val fallNext = ReminderRepeat.nextAt("daily", 1, 30, afterMillis = fall, zone = london)!!
        assertEquals(28, Instant.ofEpochMilli(fallNext).atZone(london).dayOfMonth)
        // 奥克兰 2024-09-29 02:30 不存在（02:00→03:00）→ 03:30 NZDT (+13:00)
        val ak = ZoneId.of("Pacific/Auckland")
        val nextAk = ReminderRepeat.nextAt("daily", 2, 30, afterMillis = ms(ak, 2024, 9, 28, 12, 0), zone = ak)!!
        val zk = Instant.ofEpochMilli(nextAk).atZone(ak)
        assertEquals(29, zk.dayOfMonth)
        assertEquals(3, zk.hour)
        assertEquals(30, zk.minute)
        assertEquals("+13:00", zk.offset.id)
    }

    // ------------------------------------------------------------------ 时区变化 / 兼容 / 极值

    @Test
    fun timezoneChangeKeepsLocalClockForRepeat() {
        // 上海设定的每天 08:00（at = 2027-01-02 08:00 上海）
        val entry = PendingOneShot(
            seq = 1, at = ms(sh, 2027, 1, 2, 8, 0), title = "t", text = "x",
            repeat = ReminderRepeat.DAILY, hour = 8, minute = 0,
        )
        // 飞到洛杉矶：仍按当地 08:00 响（不是上海 08:00 = 洛杉矶前一天 16:00）
        val nowLa = ms(la, 2027, 1, 1, 0, 0)
        assertEquals(ms(la, 2027, 1, 1, 8, 0), ReminderRepeat.nextTriggerAt(entry, nowLa, la))
        // 一次性提醒保持绝对时刻（与旧行为一致）
        val one = PendingOneShot(seq = 2, at = ms(sh, 2027, 1, 2, 8, 0), title = "t", text = "x")
        assertEquals(one.at, ReminderRepeat.nextTriggerAt(one, nowLa, la))
    }

    @Test
    fun legacyEntryWithoutHourDerivesFromAt() {
        val entry = PendingOneShot(
            seq = 1, at = ms(sh, 2027, 1, 2, 8, 0), title = "t", text = "x",
            repeat = ReminderRepeat.DAILY,
        )
        assertEquals(8, ReminderRepeat.effectiveHour(entry, sh))
        assertEquals(0, ReminderRepeat.effectiveMinute(entry, sh))
        val next = ReminderRepeat.nextTriggerAt(entry, ms(sh, 2027, 1, 2, 7, 0), sh)!!
        assertEquals(ms(sh, 2027, 1, 2, 8, 0), next)
        // 下一次（8:00 整之后）→ 次日
        assertEquals(ms(sh, 2027, 1, 3, 8, 0), ReminderRepeat.nextTriggerAt(entry, next, sh))
    }

    @Test
    fun oneShotNextTriggerUsesFixedAt() {
        val at = ms(sh, 2027, 1, 2, 8, 0)
        val e = PendingOneShot(seq = 1, at = at, title = "t", text = "x")
        assertEquals(at, ReminderRepeat.nextTriggerAt(e, at - 1, sh))
        assertNull(ReminderRepeat.nextTriggerAt(e, at, sh))
        assertNull(ReminderRepeat.nextTriggerAt(e, at + 1, sh))
        assertFalse(e.expired(at - 1))
        assertTrue(e.expired(at))
        assertTrue(e.expired(at + 1))
    }

    @Test
    fun repeatingEntryNeverExpired() {
        val e = PendingOneShot(1, 1_000L, "t", "x", repeat = ReminderRepeat.DAILY, hour = 8, minute = 0)
        assertFalse(e.expired(2_000L))
        assertFalse(e.expired(Long.MAX_VALUE))
        assertTrue(e.isRepeating)
        assertEquals(ReminderRepeat.DAILY, e.repeatType)
        assertEquals("每天", e.repeatLabelZh())
    }

    @Test
    fun extremeTimestampsDoNotCrash() {
        assertNull(ReminderRepeat.nextAt("daily", 8, 0, afterMillis = Long.MAX_VALUE, zone = sh))
        assertNull(ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 31, afterMillis = Long.MAX_VALUE, zone = sh))
        // Long.MIN_VALUE 不崩（返回值可为 null 或合法值）
        ReminderRepeat.nextAt("daily", 8, 0, afterMillis = Long.MIN_VALUE, zone = sh)
        ReminderRepeat.nextAt("weekly", 8, 0, listOf(1), afterMillis = Long.MIN_VALUE, zone = sh)
        ReminderRepeat.nextAt("monthly", 8, 0, monthDay = 31, afterMillis = Long.MIN_VALUE, zone = sh)
    }

    // ------------------------------------------------------------------ 提醒页改重复类型

    @Test
    fun retargetDailyToNoneKeepsNextAt() {
        val now = ms(sh, 2027, 1, 1, 7, 0)
        val daily = PendingOneShot(
            1, ms(sh, 2027, 1, 1, 8, 0), "t", "x",
            repeat = ReminderRepeat.DAILY, hour = 8, minute = 0,
        )
        val one = ReminderRepeat.retarget(daily, ReminderRepeat.NONE, now, sh)!!
        assertEquals(ReminderRepeat.NONE, one.repeat)
        assertEquals(ms(sh, 2027, 1, 1, 8, 0), one.at)
        assertFalse(one.isRepeating)
        assertTrue(one.daysOfWeek.isEmpty())
        assertEquals(0, one.monthDay)
        assertEquals(-1, one.hour)
        assertTrue(one.expired(ms(sh, 2027, 1, 1, 9, 0)))
    }

    @Test
    fun retargetDailyToWeeklyDefaultsToWeekdayOfNextAt() {
        val now = ms(sh, 2027, 1, 1, 7, 0) // 周五
        val daily = PendingOneShot(
            1, ms(sh, 2027, 1, 1, 8, 0), "t", "x",
            repeat = ReminderRepeat.DAILY, hour = 8, minute = 0,
        )
        val w = ReminderRepeat.retarget(daily, ReminderRepeat.WEEKLY, now, sh)!!
        assertEquals(ReminderRepeat.WEEKLY, w.repeat)
        assertEquals(listOf(5), w.daysOfWeek)
        assertEquals(ms(sh, 2027, 1, 1, 8, 0), w.at)
        // 周五 09:00（今天 08:00 已过）→ 当前下一次触发是明天（周六）08:00 → 默认"每周六"
        val w2 = ReminderRepeat.retarget(daily, ReminderRepeat.WEEKLY, ms(sh, 2027, 1, 1, 9, 0), sh)!!
        assertEquals(listOf(6), w2.daysOfWeek)
        assertEquals(ms(sh, 2027, 1, 2, 8, 0), w2.at)
    }

    @Test
    fun retargetWeeklyKeepsDaysAndMonthlyDefaultsToDayOfMonth() {
        val now = ms(sh, 2027, 1, 1, 7, 0)
        val weekly = PendingOneShot(
            1, ms(sh, 2027, 1, 4, 8, 0), "t", "x",
            repeat = ReminderRepeat.WEEKLY, daysOfWeek = listOf(1, 3), hour = 8, minute = 0,
        )
        // weekly → weekly：保留原来的星期
        val again = ReminderRepeat.retarget(weekly, ReminderRepeat.WEEKLY, now, sh)!!
        assertEquals(listOf(1, 3), again.daysOfWeek)
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), again.at)
        // weekly → monthly：默认取当前触发日（1/4）的 4 号
        val m = ReminderRepeat.retarget(weekly, ReminderRepeat.MONTHLY, now, sh)!!
        assertEquals(4, m.monthDay)
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), m.at)
        // monthly → monthly：保留原日期
        val m2 = ReminderRepeat.retarget(m, ReminderRepeat.MONTHLY, now, sh)!!
        assertEquals(4, m2.monthDay)
        // → weekdays：now = 周五 07:00，今天 08:00 还没到 → 下一次 = 1/1 周五 08:00
        val wd = ReminderRepeat.retarget(weekly, ReminderRepeat.WEEKDAYS, now, sh)!!
        assertEquals(ReminderRepeat.WEEKDAYS, wd.repeat)
        assertEquals(ms(sh, 2027, 1, 1, 8, 0), wd.at)
        assertTrue(wd.daysOfWeek.isEmpty())
        assertEquals(0, wd.monthDay)
    }

    @Test
    fun retargetExpiredOneShotCanReviveAsDaily() {
        val past = PendingOneShot(5, ms(sh, 2027, 1, 1, 8, 0), "t", "x", hour = 8, minute = 0)
        val now = ms(sh, 2027, 1, 3, 9, 0)
        // 过期的一次性不能改成"仅一次"
        assertNull(ReminderRepeat.retarget(past, ReminderRepeat.NONE, now, sh))
        // 但可以改成每天（按原钟面 08:00 从 now 起算下一次）
        val d = ReminderRepeat.retarget(past, ReminderRepeat.DAILY, now, sh)!!
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), d.at)
        assertEquals(ReminderRepeat.DAILY, d.repeat)
        // 过期的"每天"也能重排（at 已过 → 从 now 起算）
        val overdue = PendingOneShot(
            6, ms(sh, 2027, 1, 1, 8, 0), "t", "x",
            repeat = ReminderRepeat.DAILY, hour = 8, minute = 0,
        )
        val again = ReminderRepeat.retarget(overdue, ReminderRepeat.DAILY, now, sh)!!
        assertEquals(ms(sh, 2027, 1, 4, 8, 0), again.at)
    }

    // ------------------------------------------------------------------ JSON 兼容

    @Test
    fun pendingJsonRoundTripWithRepeat() {
        val e = PendingOneShot(
            seq = 9, at = 1_800_000_000_000L, title = "角色提醒", text = "该喝水了",
            repeat = ReminderRepeat.WEEKLY, daysOfWeek = listOf(1, 3, 5), monthDay = 0,
            hour = 8, minute = 30, asAlarmClock = true,
        )
        val back = PendingOneShot.fromJson(e.toJson())
        assertEquals(e, back)
        assertTrue(back!!.isRepeating)
        assertEquals("每周一、三、五", back.repeatLabelZh())
        // 一次性带 asAlarmClock 也保持
        val one = PendingOneShot(1, 2_000L, "t", "x", asAlarmClock = true)
        assertEquals(one, PendingOneShot.fromJson(one.toJson()))
    }

    @Test
    fun pendingLegacyJsonWithoutRepeatFieldsReadsAsOneShot() {
        val old = JSONObject().put("seq", 3).put("at", 1_800_000_000_000L).put("title", "t").put("text", "x")
        val e = PendingOneShot.fromJson(old)!!
        assertEquals(ReminderRepeat.NONE, e.repeat)
        assertFalse(e.isRepeating)
        assertTrue(e.daysOfWeek.isEmpty())
        assertEquals(0, e.monthDay)
        assertEquals(-1, e.hour)
        assertEquals(-1, e.minute)
        assertFalse(e.asAlarmClock)
        // 老文件原有字段一个字都不变
        assertEquals(3, e.seq)
        assertEquals(1_800_000_000_000L, e.at)
        assertEquals("t", e.title)
        assertEquals("x", e.text)
    }

    @Test
    fun pendingBadRepeatValuesFallBackSafely() {
        fun raw(repeat: String, extra: (JSONObject) -> Unit = {}): PendingOneShot? {
            val o = JSONObject().put("seq", 1).put("at", 1_800_000_000_000L).put("repeat", repeat)
            extra(o)
            return PendingOneShot.fromJson(o)
        }
        // 未知类型 → 一次性（不丢提醒）
        assertEquals(ReminderRepeat.NONE, raw("bogus")!!.repeat)
        // weekly 没选星期 / monthly 没有合法日期 → 退回一次性
        assertEquals(ReminderRepeat.NONE, raw("weekly")!!.repeat)
        assertEquals(ReminderRepeat.NONE, raw("monthly")!!.repeat)
        assertEquals(ReminderRepeat.NONE, raw("monthly") { it.put("monthDay", 40) }!!.repeat)
        // 星期过滤越界、0→7、去重升序
        val w = raw("weekly") { it.put("daysOfWeek", JSONArray().put(1).put(9).put(0).put(1)) }!!
        assertEquals(ReminderRepeat.WEEKLY, w.repeat)
        assertEquals(listOf(1, 7), w.daysOfWeek)
        val m = raw("monthly") { it.put("monthDay", 31) }!!
        assertEquals(ReminderRepeat.MONTHLY, m.repeat)
        assertEquals(31, m.monthDay)
        // 非法钟面 → -1（由 at 推导）
        val clamped = raw("daily") { it.put("hour", 99).put("minute", -5) }!!
        assertEquals(-1, clamped.hour)
        assertEquals(-1, clamped.minute)
        // 缺 seq/at 仍拒绝（原有规则）
        assertNull(PendingOneShot.fromJson(JSONObject().put("seq", 1)))
        assertNull(PendingOneShot.fromJson(JSONObject().put("at", 10L)))
    }
}
