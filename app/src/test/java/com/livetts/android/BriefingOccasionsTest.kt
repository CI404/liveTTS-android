package com.livetts.android

import com.livetts.android.core.MemoryExtraction
import com.livetts.android.space.DailyBriefing
import com.livetts.android.space.Fact
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * DS-14：今日简报 occasions（对齐鸿蒙 DailyBriefing.occasions/lines）。
 * 数据来源：当前角色事实记忆里的 birthday / date（如「用户的考试是6月5日」）。
 */
class BriefingOccasionsTest {
    private fun at(year: Int, month: Int, day: Int): Long =
        LocalDateTime.of(year, month, day, 9, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()

    private fun fact(
        text: String, kind: String, id: String,
        locked: Boolean = false, created: Long = 0L, updated: Long = created,
    ) = Fact(text, locked, "rule", id, kind, "$kind:$text", created, updated)

    @Test fun birthdayMatchesTodayAndRepeatsYearly() {
        val today = LocalDate.of(2027, 6, 1)
        val f = fact("用户生日是6月1日", "birthday", "f_bd")
        assertEquals(listOf("生日"), DailyBriefing.occasions(listOf(f), today))
        assertEquals("今天是你的生日", DailyBriefing.line(listOf(f), today))
        assertTrue(DailyBriefing.occasions(listOf(f), LocalDate.of(2027, 6, 2)).isEmpty())
        assertEquals("", DailyBriefing.line(listOf(f), LocalDate.of(2027, 6, 2)))
        // 带出生年份的生日：每年重复（2001 年 <= 今年）
        val withYear = fact("用户生日是2001年6月1日", "birthday", "f_bd2")
        assertEquals(listOf("生日"), DailyBriefing.occasions(listOf(withYear), today))
        // 未来年份不命中
        val future = fact("用户生日是2030年6月1日", "birthday", "f_bd3")
        assertTrue(DailyBriefing.occasions(listOf(future), today).isEmpty())
    }

    @Test fun chineseNumeralsAndCalendarNumber() {
        val today = LocalDate.of(2027, 12, 31)
        val f = fact("用户生日是十二月三十一日", "birthday", "f_bd")
        assertEquals(listOf("生日"), DailyBriefing.occasions(listOf(f), today))
        assertEquals(12, DailyBriefing.calendarNumber("十二"))
        assertEquals(31, DailyBriefing.calendarNumber("三十一"))
        assertEquals(10, DailyBriefing.calendarNumber("十"))
        assertEquals(20, DailyBriefing.calendarNumber("二十"))
        assertEquals(6, DailyBriefing.calendarNumber("6"))
        assertEquals(1, DailyBriefing.calendarNumber("一"))
        assertEquals(-1, DailyBriefing.calendarNumber("abc"))
        assertEquals(-1, DailyBriefing.calendarNumber("四十五"))
        assertEquals(-1, DailyBriefing.calendarNumber(""))
    }

    @Test fun anniversaryRepeatsYearlyButOneOffEventsOnlyThisYear() {
        val today = LocalDate.of(2027, 5, 20)
        val anniv = fact("用户的结婚纪念日是2020年5月20日", "date", "f_a")
        assertEquals(listOf("结婚纪念日"), DailyBriefing.occasions(listOf(anniv), today))
        val exam2026 = fact("用户的考试是2026年5月20日", "date", "f_e")
        assertTrue(DailyBriefing.occasions(listOf(exam2026), today).isEmpty())
        val exam2027 = fact("用户的考试是2027年5月20日", "date", "f_e2")
        assertEquals(listOf("考试"), DailyBriefing.occasions(listOf(exam2027), today))
        // 没写年份的一次性事件：按事实创建年份（created 2027 命中；2026 创建的不命中）
        val examNoYear = fact("用户的面试是5月20日", "date", "f_i", created = at(2027, 1, 1))
        assertEquals(listOf("面试"), DailyBriefing.occasions(listOf(examNoYear), today))
        val examOld = fact("用户的面试是5月20日", "date", "f_i2", created = at(2026, 1, 1))
        assertTrue(DailyBriefing.occasions(listOf(examOld), today).isEmpty())
        // 未来年份（即使月日相同）不命中
        val examFuture = fact("用户的考试是2030年5月20日", "date", "f_e3")
        assertTrue(DailyBriefing.occasions(listOf(examFuture), today).isEmpty())
    }

    @Test fun allOccasionLabelsAreRecognizedAndDeduped() {
        val today = LocalDate.of(2027, 3, 3)
        val labels = listOf("结婚纪念日", "纪念日", "考试", "面试", "体检", "答辩", "出差", "旅行", "搬家", "毕业", "报到", "入职", "开学")
        val facts = labels.mapIndexed { i, label ->
            fact("用户的${label}是3月3日", "date", "f_$i", created = at(2027, 1, 1))
        } + fact("用户的体检是3月3日", "date", "f_dup", created = at(2027, 1, 1))
        val occ = DailyBriefing.occasions(facts, today)
        assertEquals(labels, occ)
        assertEquals("今天是你的" + labels.joinToString("、"), DailyBriefing.line(facts, today))
    }

    @Test fun birthdayFactSelectionPrefersLockedThenNewest() {
        val today = LocalDate.of(2027, 6, 1)
        val older = fact("用户生日是6月1日", "birthday", "f_1", created = 10L, updated = 10L)
        val newer = fact("用户生日是6月1日", "birthday", "f_2", created = 20L, updated = 20L)
        val otherDay = fact("用户生日是7月1日", "birthday", "f_3", created = 30L, updated = 30L)
        // 最新（未锁定）的 birthday 事实是 7月1日 → 不命中；旧条目不再参与
        assertTrue(DailyBriefing.occasions(listOf(older, newer, otherDay), today).isEmpty())
        // 锁定优先：锁定 6月1日 → 命中
        val locked = older.copy(locked = true)
        assertEquals(listOf("生日"), DailyBriefing.occasions(listOf(older, newer, otherDay, locked), today))
        // date 类的「用户的生日是…」同样参与匹配（与鸿蒙一致：所有 kind=date 条目都会被检查）
        val dateKind = fact("用户的生日是6月1日", "date", "f_d")
        assertEquals(listOf("生日"), DailyBriefing.occasions(listOf(dateKind), today))
    }

    @Test fun invalidDatesAndNonMatchingDaysAreSkipped() {
        // 2028-02-29（闰年）：2027-02-29 不存在的纪念日应跳过（显式年份溢出检查）
        val leapDay = LocalDate.of(2028, 2, 29)
        val bad = fact("用户的纪念日是2027年2月29日", "date", "f_1")
        assertTrue(DailyBriefing.occasions(listOf(bad), leapDay).isEmpty())
        val good = fact("用户的纪念日是2020年2月29日", "date", "f_2")
        assertEquals(listOf("纪念日"), DailyBriefing.occasions(listOf(good), leapDay))
        val today = LocalDate.of(2027, 2, 28)
        val wrongDay = fact("用户的考试是2027年2月27日", "date", "f_3")
        assertTrue(DailyBriefing.occasions(listOf(wrongDay), today).isEmpty())
        val wrongMonth = fact("用户的考试是2027年3月28日", "date", "f_4")
        assertTrue(DailyBriefing.occasions(listOf(wrongMonth), today).isEmpty())
    }

    @Test fun emptyFactsAndNonOccasionFactsProduceNothing() {
        val today = LocalDate.of(2027, 1, 1)
        assertTrue(DailyBriefing.occasions(emptyList(), today).isEmpty())
        assertEquals("", DailyBriefing.line(emptyList(), today))
        val like = fact("用户喜欢猫", "like", "f_1")
        assertTrue(DailyBriefing.occasions(listOf(like), today).isEmpty())
        val relative = fact("用户的考试是下周三", "date", "f_2")
        assertTrue(DailyBriefing.occasions(listOf(relative), today).isEmpty())
        val malformed = fact("用户的考试是6月", "date", "f_3")
        assertTrue(DailyBriefing.occasions(listOf(malformed), today).isEmpty())
    }

    @Test fun ruleExtractionFeedsBriefingEndToEnd() {
        val today = LocalDate.of(2027, 6, 1)
        val now = at(2027, 1, 1)
        val facts = MemoryExtraction.ruleCandidates("我生日是6月1日。我的考试是2027年6月1日。", now)
        assertEquals(2, facts.size)
        assertEquals(listOf("生日", "考试"), DailyBriefing.occasions(facts, today))
        assertEquals("今天是你的生日、考试", DailyBriefing.line(facts, today))
        // LLM 抽取同样产出可被识别的文本（用户生日是… / 用户的…是… 由规则产生；这里验证 date 类 LLM 文本不会误报）
        val llm = MemoryExtraction.parseLlmCandidates("""[{"kind":"birthday","value":"6月1日"}]""", now)
        assertEquals(listOf("生日"), DailyBriefing.occasions(llm, today))
    }
}
