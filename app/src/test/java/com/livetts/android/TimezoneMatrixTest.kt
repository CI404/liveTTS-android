package com.livetts.android

import com.livetts.android.core.Companion as Memory
import com.livetts.android.core.TimeParser
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.reminder.ReminderSlot
import com.livetts.android.space.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.*
import java.util.TimeZone

/**
 * DS-02 · 跨时区与历史数据兼容矩阵（RC03 P1）。
 *
 * 全部断言都在 `withZone { ... }` 内显式设定默认时区（try/finally 恢复），不依赖运行机器的时区；
 * 覆盖 UTC、上海、洛杉矶、东京、伦敦、奥克兰六时区，以及 DST 切换日、闰年 2 月 29 日、跨年。
 */
class TimezoneMatrixTest {
    @get:Rule val tmp = TemporaryFolder()

    private val zones = listOf(
        "UTC", "Asia/Shanghai", "America/Los_Angeles", "Asia/Tokyo", "Europe/London", "Pacific/Auckland"
    )

    private fun withZone(zone: String, block: () -> Unit) {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            block()
        } finally { TimeZone.setDefault(old) }
    }

    private fun ctx(): FakeContext = FakeContext(tmp.newFolder())
    private fun FakeContext.prefs(name: String) = rawPrefs(name) as FakeContext.FakePrefs

    private fun bookJson(vararg rows: JSONObject) = JSONObject()
        .put("schema", "livetts.companion/1")
        .put("items", JSONArray().also { a -> rows.forEach { a.put(it) } }).toString()

    private fun itemRow(
        title: String, due: Any, kind: String = "task", id: String = "i1", done: Any = false
    ) = JSONObject().put("id", id).put("kind", kind).put("title", title).put("due", due).put("done", done)

    private fun ms(date: LocalDate): Long = date.time()

    // ---------------------------------------------------------------- 历史数据兼容（跨时区读取/往返）

    @Test fun historicalTimestampsRoundTripInEveryZone() {
        for (tz in zones) withZone(tz) {
            for (due in listOf(0L, 1L, 86_400_000L, 1_700_000_000_000L, MAX_DAY_MS - 1, MAX_DAY_MS)) {
                val rows = Book.decode(bookJson(itemRow("整理", due)))
                assertEquals("$tz $due", listOf(Item("整理", due, "task", false, "i1")), rows)
                // raw due 不被夹取/改写，重新 encode → decode 完全一致
                val encoded = Book.encode(rows)
                assertEquals("$tz $due", rows, Book.decode(encoded))
                assertEquals("$tz $due", due, Book.decode(encoded).single().due)
            }
            // 全量历史边界：UTC 编码的 due=0 在任意时区（含洛杉矶 1969-12-31）都能读、能再存
            val raw = JSONObject().put("schema", "livetts.companion/1")
                .put("items", JSONArray().put(itemRow("test", 0L, id = "t1"))).toString()
            val rows = Book.decode(raw)
            assertEquals(listOf(Item("test", 0L, "task", false, "t1")), rows)
            assertEquals(rows, Book.decode(Book.encode(rows)))
        }
    }

    @Test fun displayDateClampsButRawDueIsKept() {
        // MAX_DAY_MS=253402300799999 的本地日期：UTC/LA/伦敦是 9999-12-31；上海/东京/奥克兰是 +10000-01-01 → 夹到 1970-01-01
        val maxDay = mapOf(
            "UTC" to LocalDate.of(9999, 12, 31),
            "Asia/Shanghai" to LocalDate.of(1970, 1, 1),
            "America/Los_Angeles" to LocalDate.of(9999, 12, 31),
            "Asia/Tokyo" to LocalDate.of(1970, 1, 1),
            "Europe/London" to LocalDate.of(9999, 12, 31),
            "Pacific/Auckland" to LocalDate.of(1970, 1, 1)
        )
        for (tz in zones) withZone(tz) {
            // 0 在洛杉矶本地是 1969-12-31 → 显示夹到 1970-01-01（与 Probe.java 的历史输出一致）
            assertEquals("$tz 0", LocalDate.of(1970, 1, 1), 0L.day())
            assertEquals("$tz MAX", maxDay[tz], MAX_DAY_MS.day())
            assertTrue(MAX_DAY_MS.day().validDay())
            // 夹取只发生在显示层：raw due 原样保留，能被重新 encode 回传
            val row = Book.decode(bookJson(itemRow("历史", MAX_DAY_MS))).single()
            assertEquals(MAX_DAY_MS, row.due)
            assertEquals(MAX_DAY_MS.day(), row.due.day())
            assertEquals(listOf(row), Book.decode(Book.encode(listOf(row))))
            // dayClamped 只对合法历史时间戳 + 当前时区不可直接显示 为 true
            assertEquals(MAX_DAY_MS.dayClamped(), maxDay[tz] == LocalDate.of(1970, 1, 1))
            assertEquals(tz == "America/Los_Angeles", 0L.dayClamped())
            assertFalse((-1L).dayClamped()) // 非法值不是“被夹取的历史数据”
        }
    }

    @Test fun displayDateAlwaysValidForAnyTimestamp() {
        for (tz in zones) withZone(tz) {
            for (ms in listOf(Long.MIN_VALUE, -253402300800000L, -1L, 0L, 1L, 86_400_000L,
                MAX_DAY_MS - 1, MAX_DAY_MS, MAX_DAY_MS + 1, Long.MAX_VALUE)) {
                val d = ms.day()
                assertTrue("$tz $ms -> $d", d.validDay() && d.year in 1970..9999)
                ms.safeDay()?.let { assertTrue("$tz $ms safeDay", it.validDay()) }
            }
            assertEquals(LocalDate.of(1970, 1, 1), Long.MIN_VALUE.day())
            assertEquals(LocalDate.of(1970, 1, 1), (-1L).day())
            assertEquals(LocalDate.of(1970, 1, 1), Long.MAX_VALUE.day())
            assertFalse(LocalDate.of(1969, 12, 31).validDay())
            assertFalse(LocalDate.parse("+10000-01-01").validDay())
            assertTrue(runCatching { LocalDate.parse("2026-02-30") }.isFailure)
        }
    }

    @Test fun sameInstantFallsOnDifferentLocalDaysAcrossZones() {
        val instant = Instant.parse("2026-12-31T20:00:00Z").toEpochMilli()
        val expected = mapOf(
            "UTC" to LocalDate.of(2026, 12, 31),
            "Asia/Shanghai" to LocalDate.of(2027, 1, 1),
            "America/Los_Angeles" to LocalDate.of(2026, 12, 31),
            "Asia/Tokyo" to LocalDate.of(2027, 1, 1),
            "Europe/London" to LocalDate.of(2026, 12, 31),
            "Pacific/Auckland" to LocalDate.of(2027, 1, 1)
        )
        for (tz in zones) withZone(tz) {
            assertEquals("$tz", expected[tz], instant.day())
            // 同一份历史数据在不同时区可读、raw due 不变
            val row = Book.decode(bookJson(itemRow("跨年", instant))).single()
            assertEquals(instant, row.due)
            assertEquals(expected[tz], row.due.day())
        }
    }

    // ---------------------------------------------------------------- 新建限制 / 导入校验

    @Test fun newTasksRequireValidDisplayDateInCurrentZone() {
        val zeroAllowed = mapOf(
            "UTC" to true, "Asia/Shanghai" to true, "America/Los_Angeles" to false,
            "Asia/Tokyo" to true, "Europe/London" to true, "Pacific/Auckland" to true
        )
        for (tz in zones) withZone(tz) {
            // due=0：UTC/上海等本地是 1970-01-01 → 新建合法；洛杉矶是 1969-12-31 → 新建拒绝
            val ok0 = runCatching { Book.add(emptyList(), listOf(Item("零点", 0L))) }.isSuccess
            assertEquals("$tz due=0", zeroAllowed[tz], ok0)
            // MAX_DAY_MS：只有本地仍是 9999-12-31 的时区可新建
            val maxLocal = Instant.ofEpochMilli(MAX_DAY_MS).atZone(ZoneId.of(tz)).toLocalDate()
            val okMax = runCatching { Book.add(emptyList(), listOf(Item("末年", MAX_DAY_MS))) }.isSuccess
            assertEquals("$tz MAX local=$maxLocal", maxLocal.year <= 9999, okMax)
            // 当前时区的普通日期永远可新建，且保留为当日
            val due = LocalDate.of(2030, 6, 15).time()
            val added = Book.add(emptyList(), listOf(Item("新建", due)))
            assertEquals(due, added.single().due)
            assertEquals(LocalDate.of(2030, 6, 15), added.single().due.day())
            // 越出 epoch 范围的值永远拒绝
            for (bad in listOf(-1L, Long.MAX_VALUE, Long.MIN_VALUE, MAX_DAY_MS + 1)) {
                assertTrue("$tz $bad", runCatching { Book.add(emptyList(), listOf(Item("坏", bad))) }.isFailure)
                assertTrue("$tz $bad", runCatching { Book.decode(bookJson(itemRow("坏", bad))) }.isFailure)
            }
        }
    }

    @Test fun importValidationAcceptsHistoricalAndRejectsCorrupt() {
        for (tz in zones) withZone(tz) {
            // 合法历史时间戳：导入/加载都接受（与当前时区本地日期无关）
            for (due in listOf(0L, MAX_DAY_MS)) {
                val rows = Book.decode(bookJson(itemRow("历史", due)))
                assertEquals(1, rows.size)
                assertEquals(due, rows.single().due)
            }
            val bad = listOf(
                "{not-json",
                JSONObject().put("items", JSONArray()).toString(), // 缺 schema
                JSONObject().put("schema", "livetts.companion/2").put("items", JSONArray()).toString(),
                bookJson(itemRow("整理", -1L)),
                bookJson(itemRow("整理", MAX_DAY_MS + 1)),
                bookJson(itemRow("整理", Long.MAX_VALUE)),
                bookJson(itemRow("整理", Long.MIN_VALUE)),
                bookJson(JSONObject().put("id", "i1").put("kind", "task").put("title", "整理").put("done", false)), // 缺 due
                bookJson(itemRow("整理", "0")), // due 非数字
                bookJson(itemRow("整理", 0.5)), // due 非整数
                bookJson(itemRow("整理", 0L, done = 0)), // done 非布尔
                bookJson(itemRow("", 0L)), // 空标题
                bookJson(itemRow("x".repeat(1001), 0L)), // 标题超长
                bookJson(itemRow("整理", 0L, kind = "memo")), // 非法 kind
                bookJson(itemRow("整理", 0L, id = "bad id!")), // 非法 id
                bookJson(itemRow("整理", 0L, id = "dup"), itemRow("别的事", 1L, id = "dup")), // 重复 id
                JSONObject().put("schema", "livetts.companion/1").put("items", JSONArray().also { a ->
                    repeat(301) { i -> a.put(itemRow("x$i", 0L, id = "k$i")) }
                }).toString() // 超过 300 条
            )
            for ((i, raw) in bad.withIndex()) {
                assertTrue("$tz bad case $i should be rejected", runCatching { Book.decode(raw) }.isFailure)
            }
        }
    }

    @Test fun conflictDoesNotMergeClampedHistoryWithRealDate() {
        withZone("Asia/Shanghai") {
            // MAX 在上海本地是 +10000-01-01 → 显示 1970-01-01；真实 1970-01-01 的 due 是 0
            val history = Item("同名", MAX_DAY_MS, "task", false, "h1")
            val real = Item("同名", LocalDate.of(1970, 1, 1).time(), "task", false, "n1")
            assertEquals(0L, real.due)
            assertEquals(history.due.day(), real.due.day())
            assertNotEquals(history.due, real.due)
            // 新建同日同名，不被 10000 年的历史项误判为重复而拒绝/合并
            val rows = Book.add(listOf(history), listOf(real))
            assertEquals(listOf("n1", "h1"), rows.map { it.id })
            // 真正同一天同名（已存在 1970-01-01）仍判重复
            assertTrue(runCatching { Book.add(listOf(real), listOf(real.copy(id = "n2"))) }.isFailure)
        }
        withZone("America/Los_Angeles") {
            // due=0 在洛杉矶本地是 1969-12-31 → 显示 1970-01-01；真实 1970-01-01 的 due 是 28800000
            val history = Item("同名", 0L, "task", false, "h1")
            val real = Item("同名", LocalDate.of(1970, 1, 1).time(), "task", false, "n1")
            assertEquals(28_800_000L, real.due)
            assertEquals(LocalDate.of(1970, 1, 1), history.due.day())
            assertEquals(LocalDate.of(1970, 1, 1), real.due.day())
            val rows = Book.add(listOf(history), listOf(real))
            assertEquals(setOf("h1", "n1"), rows.map { it.id }.toSet())
            assertTrue(runCatching { Book.add(listOf(real), listOf(real.copy(id = "n2"))) }.isFailure)
        }
    }

    // ---------------------------------------------------------------- DST / 闰年 / 跨年

    @Test fun dstSwitchDaysAndLeapYearKeepDatesAndNewTasksValid() {
        val dates = listOf(
            LocalDate.of(2024, 2, 29), // 闰年
            LocalDate.of(2024, 3, 10), // 洛杉矶春令时
            LocalDate.of(2024, 3, 31), // 伦敦春令时
            LocalDate.of(2024, 9, 29), // 奥克兰春令时
            LocalDate.of(2024, 11, 3), // 洛杉矶冬令时
            LocalDate.of(2024, 10, 27), // 伦敦冬令时
            LocalDate.of(2024, 4, 7), // 奥克兰冬令时
            LocalDate.of(2026, 12, 31), // 跨年
            LocalDate.of(2027, 1, 1)
        )
        for (tz in zones) withZone(tz) {
            val zone = ZoneId.of(tz)
            val rows = dates.mapIndexed { i, d -> Item("任务$i", ms(d), "task", false, "t$i") }
            for ((i, d) in dates.withIndex()) {
                assertEquals("$tz $d", d, rows[i].due.day())
                assertEquals("$tz $d views", listOf("t$i"), Book.view(rows, Filter.DAY, d, "").map { it.id })
                assertEquals("$tz $d add", 1, Book.add(emptyList(), listOf(Item("新建$i", ms(d)))).size)
                // 本地 00:00:00.000 的 due 四舍五入回同一日期；日界前一毫秒仍是前一天
                val startOfDay = d.atStartOfDay(zone).toInstant().toEpochMilli()
                assertEquals("$tz $d start", d, startOfDay.day())
                assertEquals("$tz $d before", d.minusDays(1), (startOfDay - 1).day())
            }
            // 跨年：2026-12-31 23:59:59.999 → 2027-01-01 00:00:00.000
            val last = LocalDateTime.of(2026, 12, 31, 23, 59, 59, 999_000_000).atZone(zone).toInstant().toEpochMilli()
            assertEquals(LocalDate.of(2026, 12, 31), last.day())
            assertEquals(LocalDate.of(2027, 1, 1), (last + 1).day())
        }
        // 闰年规则本身
        assertTrue(LocalDate.of(2024, 2, 29).validDay())
        assertTrue(LocalDate.of(2000, 2, 29).validDay())
        assertTrue(runCatching { LocalDate.of(2023, 2, 29) }.isFailure)
        assertTrue(runCatching { LocalDate.of(2100, 2, 29) }.isFailure)
    }

    // ---------------------------------------------------------------- 专注计时

    @Test fun focusTimerIsAbsoluteAndSettlesOnceAcrossDstAndYearEnd() {
        for (tz in zones) withZone(tz) {
            val zone = ZoneId.of(tz)
            // 2026-12-31 23:50 本地开始 25 分钟专注 → 结束落在 2027-01-01
            val start = LocalDateTime.of(2026, 12, 31, 23, 50).atZone(zone).toInstant().toEpochMilli()
            val end = start + 25 * 60_000L
            val f = Focus(end = end)
            assertTrue(f.active)
            assertEquals(25 * 60_000L, f.left(start))
            assertEquals(24 * 60_000L, f.left(start + 60_000L))
            assertEquals(0L, f.left(end + 1))
            assertEquals(0, f.tick(end - 1).sessions)
            val done = f.tick(end)
            assertEquals(1, done.sessions)
            assertEquals(0L, done.end)
            assertFalse(done.active)
            // 结算幂等：跨年后再 tick 多次不重复计数
            assertEquals(1, done.tick(end + 3600_000L).tick(end + 7200_000L).sessions)
            // 暂停 / 继续保留剩余时长；暂停期间流逝的时间不计入
            val paused = f.toggle(start + 60_000L)
            assertEquals(0L, paused.end)
            assertEquals(24 * 60_000L, paused.remaining)
            assertTrue(paused.active)
            assertEquals(24 * 60_000L, paused.left(end + 10 * 60_000L))
            val resumed = paused.toggle(end + 10 * 60_000L)
            assertEquals(end + 10 * 60_000L + 24 * 60_000L, resumed.end)
            assertEquals(0L, resumed.remaining)
            assertEquals(24 * 60_000L, resumed.left(end + 10 * 60_000L))
        }
        withZone("America/Los_Angeles") {
            // 冬令时回拨日 2024-11-03 有 25 小时；计时按绝对毫秒，不按本地钟面
            val zone = ZoneId.of("America/Los_Angeles")
            val start = LocalDateTime.of(2024, 11, 3, 0, 30).atZone(zone).toInstant().toEpochMilli()
            val f = Focus(end = start + 25 * 3600_000L)
            assertEquals(25 * 3600_000L, f.left(start))
            assertEquals(1, f.tick(start + 25 * 3600_000L).sessions)
            // 存储层：跨重启（重新构造 store）/跨时区不丢、只结算一次
            val c = ctx()
            val store = SpaceStore(c)
            store.setFocus(Focus(end = start + 25 * 3600_000L))
            assertEquals(f, store.focus(start + 3600_000L))
            assertEquals(1, store.focus(start + 25 * 3600_000L).sessions)
            assertEquals(1, store.focus(start + 26 * 3600_000L).sessions)
            assertEquals(Focus(sessions = 1), SpaceStore(c).focus(start + 27 * 3600_000L))
        }
        withZone("America/Los_Angeles") {
            // 春令时切换日少 1 小时：01:30 开始 60 分钟仍是 3600_000 毫秒
            val zone = ZoneId.of("America/Los_Angeles")
            val start = LocalDateTime.of(2024, 3, 10, 1, 30).atZone(zone).toInstant().toEpochMilli()
            val f = Focus(end = start + 60 * 60_000L)
            assertEquals(3600_000L, f.left(start))
            assertEquals(1, f.tick(start + 3600_000L).sessions)
        }
    }

    // ---------------------------------------------------------------- 日记

    @Test fun diaryFollowsLocalDayAndPreservesFutureAndCorruptRows() {
        val c = ctx()
        val card = c.prefs("companion_c1")
        withZone("Asia/Tokyo") {
            val today = LocalDate.now()
            card.data()["journal"] = listOf(
                "$today 1  东京深夜聊天",
                today.minusDays(1).toString() + " 1  昨天的日记",
                today.minusDays(40).toString() + " 1  超过30天的旧日记",
                "1969-12-31 1  越界日记",
                "+10000-01-01 1  越界日记",
                "2026-02-30 1  不存在的日期",
                "短行",
                today.plusDays(1).toString() + " 1  时区向西后的未来日记"
            ).joinToString("\n")
            val shown = Memory.diary(c, "c1")
            assertTrue(shown.any { it.contains("东京深夜聊天") })
            assertTrue(shown.any { it.contains("昨天的日记") })
            assertFalse(shown.any { it.contains("超过30天的旧日记") })
            assertFalse(shown.any { it.contains("越界日记") })
            assertFalse(shown.any { it.contains("不存在的日期") })
            assertFalse(shown.any { it.contains("短行") })
            assertFalse(shown.any { it.contains("未来日记") }) // 未来日期不显示，但保留在存储里
        }
        withZone("America/Los_Angeles") {
            // 飞到洛杉矶：当地时间一定早于东京的“明天”。此时写日记不得丢弃未来行与损坏行。
            val todayLa = LocalDate.now()
            val before = card.data()["journal"] as String
            assertTrue(before.contains("未来日记"))
            Memory.diary(c, "c1", "到了洛杉矶继续聊")
            val stored = card.data()["journal"] as String
            assertTrue("未来日期行必须保留: $stored", stored.contains("时区向西后的未来日记"))
            assertTrue(stored.contains("1969-12-31 1  越界日记"))
            assertTrue(stored.contains("+10000-01-01 1  越界日记"))
            assertTrue(stored.contains("2026-02-30 1  不存在的日期"))
            assertTrue(stored.contains("短行"))
            assertFalse("超过 30 天的旧行按产品规则清理", stored.contains("超过30天的旧日记"))
            assertTrue(stored.contains("$todayLa "))
            val shown = Memory.diary(c, "c1")
            assertTrue(shown.any { it.contains("到了洛杉矶继续聊") })
            assertFalse(shown.any { it.contains("未来日记") }) // 未来日期仍不展示，直到当地日期追上
            assertFalse(shown.any { it.contains("越界日记") })
            assertFalse(shown.any { it.contains("不存在的日期") })
        }
        // 当地日期追上后未来行照常显示（把该行日期改成当前时区的今天即可验证显示规则）
        withZone("UTC") {
            val today = LocalDate.now()
            val stored = card.data()["journal"] as String
            val future = stored.lines().first { it.contains("未来日记") }
            val futureKey = future.take(10)
            if (futureKey > today.toString()) {
                card.data()["journal"] = stored.lines().map {
                    if (it == future) "$today 1  时区向西后的未来日记" else it
                }.joinToString("\n")
                assertTrue(Memory.diary(c, "c1").any { it.contains("未来日记") })
            }
        }
    }

    @Test fun diaryIsolatedPerCardAndEmptyWithoutData() {
        val c = ctx()
        withZone("Europe/London") {
            assertTrue(Memory.diary(c, "nobody").isEmpty())
            Memory.diary(c, "nobody", "伦敦的今天聊得很开心")
            val shown = Memory.diary(c, "nobody")
            assertEquals(1, shown.size)
            assertTrue(shown[0].startsWith(LocalDate.now().toString()))
            // 其他角色不受影响
            assertTrue(Memory.diary(c, "other").isEmpty())
        }
    }

    // ---------------------------------------------------------------- 主动提醒（TimeParser / Scheduler）

    @Test fun timeParserHonoursZoneAcrossDstAndYearEnd() {
        for (tz in zones) {
            val zone = ZoneId.of(tz)
            // 2026-12-31 23:00 本地 → “明天早上八点” = 2027-01-01 08:00 本地
            val now = LocalDateTime.of(2026, 12, 31, 23, 0).atZone(zone).toInstant().toEpochMilli()
            val p = TimeParser.parse("明天早上八点叫我", now, zone)!!
            val at = Instant.ofEpochMilli(p.triggerAtMillis).atZone(zone)
            assertEquals(tz, 2027, at.year)
            assertEquals(tz, 1, at.monthValue)
            assertEquals(tz, 1, at.dayOfMonth)
            assertEquals(tz, 8, at.hour)
            assertEquals(tz, 0, at.minute)
            assertTrue(p.labelZh.contains("明天"))
            // 相对时间与 zone 无关（纯 epoch 加法）
            assertEquals(now + 180_000L, TimeParser.parse("三分钟后提醒我", now, zone)!!.triggerAtMillis)
            // 今天已过的时刻顺延到明天（跨年）
            val past = TimeParser.parse("上午八点叫我", now, zone)!!
            val pastAt = Instant.ofEpochMilli(past.triggerAtMillis).atZone(zone)
            assertEquals(LocalDate.of(2027, 1, 1), pastAt.toLocalDate())
            assertEquals(8, pastAt.hour)
        }
        val la = ZoneId.of("America/Los_Angeles")
        // 洛杉矶春令时切换日（2024-03-10 02:00→03:00）：现在 3/9 23:00，“明天早上八点”= 3/10 08:00 PDT（UTC-7）
        val now = LocalDateTime.of(2024, 3, 9, 23, 0).atZone(la).toInstant().toEpochMilli()
        val at = Instant.ofEpochMilli(TimeParser.parse("明天早上八点叫我", now, la)!!.triggerAtMillis).atZone(la)
        assertEquals(LocalDate.of(2024, 3, 10), at.toLocalDate())
        assertEquals(8, at.hour)
        assertEquals(ZoneOffset.ofHours(-7), at.offset)
        // 不存在的本地时刻（3/10 02:30）自动顺延到 03:30，不崩溃且仍在切换日
        val q = Instant.ofEpochMilli(TimeParser.parse("明天凌晨两点半叫我", now, la)!!.triggerAtMillis).atZone(la)
        assertEquals(LocalDate.of(2024, 3, 10), q.toLocalDate())
        assertEquals(3, q.hour)
        assertEquals(30, q.minute)
        // 冬令时回拨日（2024-11-03 01:00–02:00 重复）：01:30 取第一次出现（PDT，UTC-7），已在未来
        val fallNow = LocalDateTime.of(2024, 11, 3, 0, 10).atZone(la).toInstant().toEpochMilli()
        val r = Instant.ofEpochMilli(TimeParser.parse("凌晨一点半提醒我", fallNow, la)!!.triggerAtMillis).atZone(la)
        assertEquals(LocalDate.of(2024, 11, 3), r.toLocalDate())
        assertEquals(1, r.hour)
        assertEquals(30, r.minute)
        assertEquals(ZoneOffset.ofHours(-7), r.offset)
        // 伦敦 / 奥克兰的 DST 切换日：明天 08:00 永远落在切换当天
        for ((zoneName, day) in listOf(
            "Europe/London" to LocalDate.of(2024, 3, 31),
            "Europe/London" to LocalDate.of(2024, 10, 27),
            "Pacific/Auckland" to LocalDate.of(2024, 9, 29),
            "Pacific/Auckland" to LocalDate.of(2024, 4, 7)
        )) {
            val z = ZoneId.of(zoneName)
            val n = day.minusDays(1).atTime(23, 0).atZone(z).toInstant().toEpochMilli()
            val got = Instant.ofEpochMilli(TimeParser.parse("明天早上八点叫我", n, z)!!.triggerAtMillis).atZone(z)
            assertEquals("$zoneName $day", day, got.toLocalDate())
            assertEquals("$zoneName $day", 8, got.hour)
        }
    }

    @Test fun timeParserRejectsOverflowInsteadOfWrappingOrCrashing() {
        for (tz in zones) {
            val zone = ZoneId.of(tz)
            val n = LocalDateTime.of(2026, 12, 28, 9, 0).atZone(zone).toInstant().toEpochMilli()
            // 离谱时长：返回 null（调用方如实追问“几点？”），绝不 ArithmeticException 或回绕成过去时刻
            assertNull(TimeParser.parse("999999999999999999分钟后提醒我", n, zone))
            assertNull(TimeParser.parse("999999999999999999小时后提醒我", n, zone))
            assertNull(TimeParser.parse("999999999999999999秒后提醒我", n, zone))
            // 超大小时数不得 toInt() 回绕后伪装成合法小时（2^32+8 = 4294967304 → 若回绕会变成 8 点）
            assertNull(TimeParser.parse("4294967304点叫我", n, zone))
            // 正常输入不受影响
            assertEquals(n + 10 * 60_000L, TimeParser.parse("10 分钟后提醒我", n, zone)!!.triggerAtMillis)
            val ok = Instant.ofEpochMilli(TimeParser.parse("上午十点叫我", n, zone)!!.triggerAtMillis).atZone(zone)
            assertEquals(LocalDate.of(2026, 12, 28), ok.toLocalDate())
            assertEquals(10, ok.hour)
        }
    }

    @Test fun reminderNextTriggerUsesZoneAndHandlesDst() {
        val slot = ReminderSlot(0, "morning", "早安", "", true, 7, 30, "")
        for (tz in zones) {
            val zone = ZoneId.of(tz)
            // 跨年：2026-12-31 23:59 → 下一次 2027-01-01 07:30 本地
            val now = LocalDateTime.of(2026, 12, 31, 23, 59).atZone(zone).toInstant().toEpochMilli()
            val next = Instant.ofEpochMilli(ReminderScheduler.nextTriggerAt(slot, now, zone)).atZone(zone)
            assertEquals(tz, LocalDate.of(2027, 1, 1), next.toLocalDate())
            assertEquals(tz, 7, next.hour)
            assertEquals(tz, 30, next.minute)
            // 当天 07:30 之前 → 当天 07:30
            val early = LocalDateTime.of(2026, 12, 28, 6, 0).atZone(zone).toInstant().toEpochMilli()
            val same = Instant.ofEpochMilli(ReminderScheduler.nextTriggerAt(slot, early, zone)).atZone(zone)
            assertEquals(tz, LocalDate.of(2026, 12, 28), same.toLocalDate())
            assertEquals(tz, 7, same.hour)
            // 恰好等于 now 也算已过 → 顺延到明天
            val exactly = LocalDateTime.of(2026, 12, 28, 7, 30).atZone(zone).toInstant().toEpochMilli()
            assertEquals(tz, LocalDate.of(2026, 12, 29),
                Instant.ofEpochMilli(ReminderScheduler.nextTriggerAt(slot, exactly, zone)).atZone(zone).toLocalDate())
        }
        val la = ZoneId.of("America/Los_Angeles")
        // 春令时切换日 2024-03-10：07:30 按当地钟面 = PDT（UTC-7）
        val before = LocalDateTime.of(2024, 3, 9, 23, 0).atZone(la).toInstant().toEpochMilli()
        val spring = Instant.ofEpochMilli(ReminderScheduler.nextTriggerAt(slot, before, la)).atZone(la)
        assertEquals(LocalDate.of(2024, 3, 10), spring.toLocalDate())
        assertEquals(7, spring.hour)
        assertEquals(30, spring.minute)
        assertEquals(ZoneOffset.ofHours(-7), spring.offset)
        // 冬令时回拨日 2024-11-03：07:30 = PST（UTC-8）
        val fallBefore = LocalDateTime.of(2024, 11, 2, 23, 0).atZone(la).toInstant().toEpochMilli()
        val fall = Instant.ofEpochMilli(ReminderScheduler.nextTriggerAt(slot, fallBefore, la)).atZone(la)
        assertEquals(LocalDate.of(2024, 11, 3), fall.toLocalDate())
        assertEquals(7, fall.hour)
        assertEquals(30, fall.minute)
        assertEquals(ZoneOffset.ofHours(-8), fall.offset)
        // 槽位设在 02:30 这种春令时“不存在的钟面时刻”：不崩溃，顺延到 03:30 且在未来
        val odd = ReminderSlot(1, "custom", "自定义", "", true, 2, 30, "")
        val springNow = LocalDateTime.of(2024, 3, 10, 1, 0).atZone(la).toInstant().toEpochMilli()
        val springAt = Instant.ofEpochMilli(ReminderScheduler.nextTriggerAt(odd, springNow, la)).atZone(la)
        assertTrue(springAt.toInstant().toEpochMilli() > springNow)
        assertEquals(3, springAt.hour)
        assertEquals(30, springAt.minute)
    }

    // ---------------------------------------------------------------- 损坏数据隔离 / 恢复 / 提示

    @Test fun spaceStoreQuarantinesRecoversAndNeverOverwritesInEveryZone() {
        for (tz in zones) withZone(tz) {
            val c = ctx()
            val prefs = c.prefs("space_v1")
            val history = listOf(Item("历史任务", 0L, "task", false, "h1"))
            val good = Book.encode(history)
            val corrupt = """{"schema":"livetts.companion/1","items":[{"id":"x","kind":"task","title":"坏","due":"oops","done":false}]}"""
            val store = SpaceStore(c)

            // 1) 健康：历史时间戳在任意时区可保存、读回原值，无提示
            store.save(history)
            assertEquals("$tz", history, store.items())
            assertEquals(history, Book.decode(prefs.data()["items"] as String))
            assertNull(store.damageNotice)
            assertFalse(store.needsAttention)
            assertFalse(store.itemsCorrupt)

            // 2) 损坏：items() 不崩、不覆盖原数据、隔离原文、明确提示；有可用 rollback 时临时显示回退备份
            prefs.data()["rollback"] = good
            prefs.data()["items"] = corrupt
            assertEquals(history, store.items())
            assertEquals("$tz", corrupt, prefs.data()["items"]) // 原始损坏字符串原样保留
            assertEquals(corrupt, prefs.data()["items_quarantine"]) // 隔离保存
            assertTrue((prefs.data()["items_quarantine_at"] as Long) > 0L)
            assertTrue(store.itemsCorrupt)
            val notice = store.damageNotice
            assertNotNull(notice)
            assertTrue(notice!!.contains("损坏") && notice.contains("保留") && notice.contains("恢复"))
            assertTrue(store.needsAttention)
            assertTrue(store.canRecover)

            // 3) 回退备份可解码 → recover 成功；损坏原文归档到文件后清隔离，不静默丢弃
            assertTrue(store.recover())
            assertEquals(history, store.items())
            assertEquals(good, prefs.data()["items"])
            assertNull(prefs.data()["items_quarantine"])
            assertNull(store.damageNotice)
            val archived = store.archivedQuarantine()
            assertTrue("$tz", archived.isNotEmpty())
            assertEquals(corrupt, archived.first().readText(Charsets.UTF_8))

            // 4) 隔离原文可解码时优先用隔离原文恢复
            val q = Book.encode(listOf(Item("隔离恢复", 0L, "note", false, "q1")))
            prefs.data()["items"] = corrupt
            prefs.data()["items_quarantine"] = q
            assertTrue(store.recover())
            assertEquals(listOf(Item("隔离恢复", 0L, "note", false, "q1")), store.items())
            assertEquals(listOf(Item("隔离恢复", 0L, "note", false, "q1")),
                Book.decode(prefs.data()["items"] as String))
            assertNull(prefs.data()["items_quarantine"])

            // 5) 无可用来源：recover=false 且不改 items；save 合法 rows 不崩、覆盖前先隔离损坏原文
            prefs.data()["items"] = corrupt
            prefs.data().remove("rollback")
            prefs.data().remove("items_quarantine")
            val store2 = SpaceStore(c)
            assertTrue(store2.items().isEmpty())
            assertEquals(corrupt, prefs.data()["items"])
            assertEquals(corrupt, prefs.data()["items_quarantine"])
            assertFalse(store2.canRecover)
            assertFalse(store2.recover())
            assertEquals(corrupt, prefs.data()["items"])
            val fresh = listOf(Item("新的", LocalDate.of(2026, 12, 28).time()))
            store2.save(fresh)
            assertEquals("$tz", corrupt, prefs.data()["items_quarantine"])
            assertEquals(fresh, store2.items())
            assertNotNull("隔离数据待处理 → 仍有明确提示", store2.damageNotice)

            // 6) 无法编码的 rows：抛 IllegalArgumentException 且任何键都不动（原数据零覆盖）
            val before = prefs.data().toMap()
            assertTrue(runCatching { store2.save(listOf(Item("坏", -1L))) }.isFailure)
            assertTrue(runCatching { store2.save(List(301) { Item("多$it", LocalDate.of(2026, 12, 28).time()) }) }.isFailure)
            assertEquals(before, prefs.data().toMap())

            // 7) 显式清除隔离：提示消失，当前有效数据保持
            assertTrue(store2.discardQuarantine())
            assertNull(store2.damageNotice)
            assertNull(prefs.data()["items_quarantine"])
            assertEquals(fresh, store2.items())
            assertFalse(store2.discardQuarantine()) // 没有可清除的数据时返回 false
        }
    }

    @Test fun spaceStoreSaveBackupDoesNotClobberRollbackWhenCurrentIsCorrupt() {
        for (tz in zones) withZone(tz) {
            val c = ctx()
            val prefs = c.prefs("space_v1")
            val good = Book.encode(listOf(Item("旧备份", 0L, "task", false, "b1")))
            val corrupt = "{broken-json"
            prefs.data()["rollback"] = good
            prefs.data()["items"] = corrupt
            val store = SpaceStore(c)
            val next = listOf(Item("导入的新条目", LocalDate.of(2026, 12, 28).time()))
            store.save(next, backup = true, undo = false)
            // 备份保留原来的可用回退；损坏原文进隔离；items 写入新值
            assertEquals("$tz", good, prefs.data()["rollback"])
            assertEquals(corrupt, prefs.data()["items_quarantine"])
            assertEquals(next, store.items())
            assertEquals(next, Book.decode(prefs.data()["items"] as String))
        }
    }

    @Test fun spaceStoreCorruptWithoutQuarantineHistoryNeverOverwritesOldQuarantine() {
        // 两次不同损坏：旧隔离不静默丢弃，挪到 items_quarantine_prev
        val c = ctx()
        val prefs = c.prefs("space_v1")
        val a = "{first-corrupt"
        val b = "{second-corrupt"
        prefs.data()["items"] = a
        val store = SpaceStore(c)
        assertTrue(store.items().isEmpty())
        assertEquals(a, prefs.data()["items_quarantine"])
        // 用户显式保存新数据 → items 覆盖为合法值，旧隔离仍在
        store.save(listOf(Item("恢复使用", 0L)))
        assertEquals(a, prefs.data()["items_quarantine"])
        // 再次损坏并被读取：b 隔离，a 挪到 prev
        prefs.data()["items"] = b
        assertTrue(store.items().isEmpty())
        assertEquals(b, prefs.data()["items_quarantine"])
        assertEquals(a, prefs.data()["items_quarantine_prev"])
        assertEquals(b, prefs.data()["items"])
    }
}
