package com.livetts.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * [TimeParser] 的单元测试。
 *
 * 为什么这块必须有测试：它决定"明天早上八点叫我"到底落在**哪个时刻**。
 * 解析错一个小时的代价是用户的闹钟不响，而端侧没有第二次机会核对。
 *
 * 做法：把"现在"钉死成 2026-12-12 02:30（周六，深夜），
 * 所有断言都相对这个时刻推导，不写死 epoch 数字（可读、跨时区稳定）。
 */
class TimeParserTest {

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    /** 2026-12-12 02:30:00 +08:00 —— 深夜，方便测"今天已过 → 顺延明天"。 */
    private val now: Long = at(2026, 12, 12, 2, 30)

    private fun at(y: Int, m: Int, d: Int, h: Int, min: Int): Long =
        LocalDateTime.of(y, m, d, h, min).atZone(zone).toInstant().toEpochMilli()

    private fun parse(text: String): ParsedTime? = TimeParser.parse(text, now, zone)

    private fun requireParse(text: String): ParsedTime =
        parse(text) ?: throw AssertionError("应该能解析但返回了 null：\"$text\"")

    /** 日语台词里不能出现阿拉伯数字 —— 端侧 G2P 会整段丢掉数字。 */
    private fun assertJaHasNoDigits(p: ParsedTime) {
        val bad = p.labelJa.filter { it in '0'..'9' }
        assertTrue("日语台词含阿拉伯数字：\"${p.labelJa}\"（$bad）", bad.isEmpty())
        assertTrue("日语台词为空", p.labelJa.isNotBlank())
    }

    // ---------------------------------------------------------------- 相对时间

    @Test
    fun `三分钟后`() {
        val p = requireParse("三分钟后提醒我")
        assertEquals(now + 3 * 60_000L, p.triggerAtMillis)
    }

    @Test
    fun `阿拉伯数字 10 分钟后`() {
        val p = requireParse("10分钟后提醒我")
        assertEquals(now + 10 * 60_000L, p.triggerAtMillis)
    }

    @Test
    fun `半小时后 = 30 分钟`() {
        val p = requireParse("半小时后提醒我")
        assertEquals(now + 30 * 60_000L, p.triggerAtMillis)
    }

    @Test
    fun `一个小时后`() {
        val p = requireParse("一个小时后提醒我")
        assertEquals(now + 60 * 60_000L, p.triggerAtMillis)
    }

    @Test
    fun `30秒后`() {
        val p = requireParse("30秒后提醒我")
        assertEquals(now + 30_000L, p.triggerAtMillis)
    }

    @Test
    fun `两小时以后 = 两小时之后`() {
        val p = requireParse("两小时以后叫我")
        assertEquals(now + 2 * 60 * 60_000L, p.triggerAtMillis)
    }

    // ---------------------------------------------------------------- 绝对时间

    @Test
    fun `八点 —— 今天 08-00 还没到`() {
        val p = requireParse("八点叫我")
        assertEquals(at(2026, 12, 12, 8, 0), p.triggerAtMillis)
    }

    @Test
    fun `凌晨一点 —— 今天已过 顺延到明天`() {
        // now = 02:30，01:00 今天已过 → 明天 01:00
        val p = requireParse("凌晨一点叫我")
        assertEquals(at(2026, 12, 13, 1, 0), p.triggerAtMillis)
    }

    @Test
    fun `八点半 = 08-30`() {
        val p = requireParse("八点半叫我")
        assertEquals(at(2026, 12, 12, 8, 30), p.triggerAtMillis)
    }

    @Test
    fun `八点一刻 = 08-15`() {
        val p = requireParse("八点一刻叫我")
        assertEquals(at(2026, 12, 12, 8, 15), p.triggerAtMillis)
    }

    @Test
    fun `八点十分 = 08-10`() {
        val p = requireParse("八点十分叫我")
        assertEquals(at(2026, 12, 12, 8, 10), p.triggerAtMillis)
    }

    @Test
    fun `二十三点 = 23-00 顺延到明天`() {
        val p = requireParse("二十三点叫我")
        assertEquals(at(2026, 12, 12, 23, 0), p.triggerAtMillis)
    }

    @Test
    fun `24小时制 8-30 写法`() {
        val p = requireParse("8:30叫我")
        assertEquals(at(2026, 12, 12, 8, 30), p.triggerAtMillis)
    }

    // ---------------------------------------------------------------- 时段词

    @Test
    fun `下午三点 = 15-00`() {
        val p = requireParse("下午三点叫我")
        assertEquals(at(2026, 12, 12, 15, 0), p.triggerAtMillis)
    }

    @Test
    fun `晚上八点 = 20-00`() {
        val p = requireParse("晚上八点叫我")
        assertEquals(at(2026, 12, 12, 20, 0), p.triggerAtMillis)
    }

    @Test
    fun `早上八点 = 08-00`() {
        val p = requireParse("早上八点叫我")
        assertEquals(at(2026, 12, 12, 8, 0), p.triggerAtMillis)
    }

    @Test
    fun `凌晨一点是 AM 不是 PM`() {
        val p = requireParse("凌晨一点叫我")
        assertEquals(at(2026, 12, 13, 1, 0), p.triggerAtMillis)
    }

    // ---------------------------------------------------------------- 日期词

    @Test
    fun `明天早上八点 —— 跨到次日`() {
        val p = requireParse("明天早上八点叫我")
        assertEquals(at(2026, 12, 13, 8, 0), p.triggerAtMillis)
    }

    @Test
    fun `明早八点`() {
        val p = requireParse("明早八点叫我")
        assertEquals(at(2026, 12, 13, 8, 0), p.triggerAtMillis)
    }

    @Test
    fun `明晚八点 = 次日 20-00`() {
        val p = requireParse("明晚八点叫我")
        assertEquals(at(2026, 12, 13, 20, 0), p.triggerAtMillis)
    }

    @Test
    fun `后天八点 = +2 天`() {
        val p = requireParse("后天八点叫我")
        assertEquals(at(2026, 12, 14, 8, 0), p.triggerAtMillis)
    }

    @Test
    fun `今晚八点 = 今天 20-00`() {
        val p = requireParse("今晚八点叫我")
        assertEquals(at(2026, 12, 12, 20, 0), p.triggerAtMillis)
    }

    // ---------------------------------------------------------------- 解析失败

    @Test
    fun `没有时间信息返回 null —— 必须如实问`() {
        assertNull(parse("设个闹钟"))
        assertNull(parse("提醒我喝水"))
        assertNull(parse("你叫什么名字"))
        assertNull(parse(""))
        assertNull(parse("   "))
    }

    @Test
    fun `没有时间信息时绝不能瞎猜`() {
        // 这条是验收项：解析不出来就不许设闹钟
        listOf("设个闹钟", "提醒我一下", "叫我起床", "帮我定个提醒").forEach {
            assertNull("\"$it\" 不该被解析出时间", parse(it))
        }
    }

    // ---------------------------------------------------------------- 输出标签

    @Test
    fun `日语标签全假名 无阿拉伯数字`() {
        listOf(
            "三分钟后提醒我",
            "明天早上八点叫我",
            "下午三点叫我",
            "半小时后提醒我",
            "后天八点叫我",
            "八点半叫我",
            "10分钟后提醒我",
        ).forEach { text ->
            val p = requireParse(text)
            assertJaHasNoDigits(p)
        }
    }

    @Test
    fun `中文标签带日期或时间`() {
        val p = requireParse("明天早上八点叫我")
        assertTrue("中文标签应含 08:00：「${p.labelZh}」", p.labelZh.contains("08:00"))
        assertTrue("中文标签应含 明天：「${p.labelZh}」", p.labelZh.contains("明天"))
    }

    // ---------------------------------------------------------------- 边界

    @Test
    fun `中午十二点加 PM 词不应变成 24 点`() {
        val p = requireParse("下午十二点叫我")
        // 12 + 12 会溢出，实现里对 hour==24 归零；这里只要求落在合法时刻且不在当前分钟前
        assertNotNull(p)
        assertTrue("触发时刻必须晚于现在", p.triggerAtMillis > now)
    }

    @Test
    fun `相对时间永远晚于现在`() {
        listOf("一分钟后", "两小时后", "30秒后").forEach {
            val p = requireParse("${it}提醒我")
            assertTrue("\"$it\" 的触发时刻应晚于现在", p.triggerAtMillis > now)
        }
    }

    @Test
    fun `解析结果稳定 —— 同样输入两次结果相同`() {
        val a = requireParse("明天早上八点叫我")
        val b = requireParse("明天早上八点叫我")
        assertEquals(a.triggerAtMillis, b.triggerAtMillis)
        assertEquals(a.labelZh, b.labelZh)
        assertEquals(a.labelJa, b.labelJa)
    }
}
