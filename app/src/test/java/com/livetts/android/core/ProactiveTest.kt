package com.livetts.android.core

import com.livetts.android.ProactiveCodec
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * P2 主动关怀（core/Proactive.kt）纯决策层测试：事件选择 / 安静时段 / 冷却 / 每日上限 / 去重 /
 * 重启恢复 / 默认开关 / 配置持久化（ProactiveCodec 的 JSON 往返与坏数据回落）/ 共享冷却 /
 * 节日生日 / 久未互动。
 *
 * 时钟、随机、时区、特殊日数据源、共享冷却全部注入；不依赖测试 JVM 默认时区与真实时间。
 */
class ProactiveTest {

    private val sh = ZoneId.of("Asia/Shanghai")
    private val la = ZoneId.of("America/Los_Angeles")

    private fun ms(z: ZoneId, y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        LocalDateTime.of(y, mo, d, h, mi).atZone(z).toInstant().toEpochMilli()

    private class Rng(vararg values: Double) {
        private val q = values.toMutableList()
        fun next(): Double = if (q.isEmpty()) 0.0 else q.removeAt(0)
    }

    private fun engine(
        store: Proactive.Store,
        clock: () -> Long,
        rng: () -> Double = { 0.0 },
        zone: ZoneId = sh,
        specialDays: (LocalDate) -> List<Proactive.SpecialDay> = { Proactive.defaultSpecialDays(it) },
        sharedLast: () -> Long = { 0L },
    ): Proactive.Engine = Proactive.Engine(
        store = store,
        clock = clock,
        rng = rng,
        zone = { zone },
        specialDays = specialDays,
        sharedLastProactiveAt = sharedLast,
    )

    // ------------------------------------------------------------------ 默认值 / 时间工具

    @Test
    fun defaultConfigMatchesHarmony() {
        val c = Proactive.defaultConfig()
        assertTrue(c.greetingEnabled) // 鸿蒙 proactiveDefaultConfig: greetingEnabled = true
        assertTrue(c.eventEnabled)
        assertEquals("23:30", c.quietStart)
        assertEquals("07:30", c.quietEnd)
        assertEquals(180, c.eventIntervalMin)
        assertEquals(0.2, c.eventChance, 0.0)
        assertEquals(Proactive.FREQ_LOW, c.eventFrequency)
        assertEquals(2, c.eventMaxPerDay)
        assertTrue(c.weatherEnabled)
        assertTrue(c.llmEnabled)
        assertEquals(1200, c.weatherTimeoutMs)
        assertEquals(2500, c.llmTimeoutMs)
        // Android 扩展字段默认值
        assertEquals(72, c.longAbsenceHours)
        assertEquals(30L * 60_000L, c.sharedCooldownMs)
        assertEquals(Proactive.Config(), c)
        assertEquals(Proactive.State(), Proactive.defaultState())
    }

    @Test
    fun slotBoundaries() {
        assertEquals(Proactive.SLOT_DEEP_NIGHT, Proactive.slotOfHour(0))
        assertEquals(Proactive.SLOT_DEEP_NIGHT, Proactive.slotOfHour(4))
        assertEquals(Proactive.SLOT_MORNING, Proactive.slotOfHour(5))
        assertEquals(Proactive.SLOT_MORNING, Proactive.slotOfHour(10))
        assertEquals(Proactive.SLOT_NOON, Proactive.slotOfHour(11))
        assertEquals(Proactive.SLOT_NOON, Proactive.slotOfHour(16))
        assertEquals(Proactive.SLOT_EVENING, Proactive.slotOfHour(17))
        assertEquals(Proactive.SLOT_EVENING, Proactive.slotOfHour(22))
        assertEquals(Proactive.SLOT_DEEP_NIGHT, Proactive.slotOfHour(23))
        assertEquals("早上", Proactive.slotLabelZh(Proactive.SLOT_MORNING))
        assertEquals("中午", Proactive.slotLabelZh(Proactive.SLOT_NOON))
        assertEquals("晚上", Proactive.slotLabelZh(Proactive.SLOT_EVENING))
        assertEquals("深夜", Proactive.slotLabelZh(Proactive.SLOT_DEEP_NIGHT))
        assertEquals("现在", Proactive.slotLabelZh("event"))
        // 按注入时区取时段（同一 epoch 在上海=早上 08:00、在洛杉矶=前一天 16:00 午时段）
        val t = ms(sh, 2027, 1, 1, 8, 0)
        assertEquals(Proactive.SLOT_MORNING, Proactive.slotOfMs(t, sh))
        assertEquals(Proactive.SLOT_NOON, Proactive.slotOfMs(t, la))
        assertEquals("2027-01-01", Proactive.dateKey(t, sh))
        assertEquals("2026-12-31", Proactive.dateKey(t, la))
    }

    @Test
    fun hhmmNormalizeAndValidate() {
        assertEquals("07:30", Proactive.normalizeHHMM("7:30"))
        assertEquals("23:30", Proactive.normalizeHHMM(" 23:30 "))
        assertEquals("", Proactive.normalizeHHMM("24:00"))
        assertEquals("", Proactive.normalizeHHMM("23:60"))
        assertEquals("", Proactive.normalizeHHMM("abc"))
        assertEquals("", Proactive.normalizeHHMM(null))
        assertEquals("", Proactive.validateQuiet("23:30", "7:30"))
        assertTrue(Proactive.validateQuiet("23:30", "23:30").isNotEmpty())
        assertTrue(Proactive.validateQuiet("25:00", "07:30").isNotEmpty())
        assertTrue(Proactive.validateQuiet("bad", "07:30").isNotEmpty())
    }

    @Test
    fun quietHoursHalfOpenAndCrossMidnight() {
        // 默认 23:30–07:30：[start, end)
        assertFalse(Proactive.isQuiet(23 * 60 + 29, "23:30", "07:30"))
        assertTrue(Proactive.isQuiet(23 * 60 + 30, "23:30", "07:30"))
        assertTrue(Proactive.isQuiet(0, "23:30", "07:30"))
        assertTrue(Proactive.isQuiet(7 * 60 + 29, "23:30", "07:30"))
        assertFalse(Proactive.isQuiet(7 * 60 + 30, "23:30", "07:30"))
        assertFalse(Proactive.isQuiet(12 * 60, "23:30", "07:30"))
        // 非跨午夜 12:00–14:00
        assertTrue(Proactive.isQuiet(12 * 60, "12:00", "14:00"))
        assertTrue(Proactive.isQuiet(13 * 60 + 59, "12:00", "14:00"))
        assertFalse(Proactive.isQuiet(14 * 60, "12:00", "14:00"))
        assertFalse(Proactive.isQuiet(11 * 60 + 59, "12:00", "14:00"))
        // 相等/非法 → 不静音
        assertFalse(Proactive.isQuiet(0, "07:30", "07:30"))
        assertFalse(Proactive.isQuiet(0, "bad", "07:30"))
        // 负数/越界分钟归一
        assertTrue(Proactive.isQuiet(-30, "23:30", "07:30")) // -30 → 23:30
        assertTrue(Proactive.isQuiet(1440 + 60, "23:30", "07:30")) // 25:00 → 01:00
    }

    // ------------------------------------------------------------------ 问候

    @Test
    fun greetMorningOncePerSlotPerDay() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 8, 0)
        val e = engine(store, { now }, { 0.0 })
        val u = e.greet(Proactive.TRIGGER_COLD_START, now = now)!!
        assertEquals(Proactive.KIND_GREETING, u.kind)
        assertEquals(Proactive.SLOT_MORNING, u.slot)
        assertEquals("早上好，今天也一起加油吧。", u.textZh)
        assertEquals("おはよう。今日もいい一日にしようね。", u.textJa)
        assertEquals("早上好，今天也一起加油吧。", u.text)
        assertEquals("zh", u.lang)
        assertEquals("cold_start:morning", u.reason)
        assertEquals(Proactive.SOURCE_TEMPLATE, u.source)
        assertEquals(now, u.at)
        assertEquals(1, e.greetedTodayCount(now))
        assertTrue(Proactive.alreadyGreeted(e.state(), now, Proactive.SLOT_MORNING, sh))
        // 同一时段再调 → null
        assertNull(e.greet(now = now))
        // 同一天下一时段 → 可问候
        now = ms(sh, 2027, 1, 1, 12, 0)
        val noon = e.greet(now = now)!!
        assertEquals(Proactive.SLOT_NOON, noon.slot)
        assertEquals("中午啦，休息一下，好好吃饭了吗？", noon.textZh)
        now = ms(sh, 2027, 1, 1, 18, 0)
        assertEquals(Proactive.SLOT_EVENING, e.greet(now = now)!!.slot)
        // 23:30 已进入安静时段 → null
        assertNull(e.greet(now = ms(sh, 2027, 1, 1, 23, 30)))
        // 23:00 是深夜时段、安静时段外 → 可问候
        now = ms(sh, 2027, 1, 1, 23, 0)
        assertEquals(Proactive.SLOT_DEEP_NIGHT, e.greet(now = now)!!.slot)
        assertEquals(4, e.greetedTodayCount(now))
        // 次日同一时段 → 又可问候
        now = ms(sh, 2027, 1, 2, 8, 0)
        assertEquals(Proactive.SLOT_MORNING, e.greet(now = now)!!.slot)
        assertEquals(1, e.greetedTodayCount(now))
        // 日语角色：text 取日语
        now = ms(sh, 2027, 1, 3, 8, 0)
        val ja2 = e.greet(now = now, lang = "ja")!!
        assertEquals("ja", ja2.lang)
        assertEquals(ja2.textJa, ja2.text)
    }

    @Test
    fun greetGatesDisabledBusyQuiet() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 8, 0)
        val e = engine(store, { now }, { 0.0 })
        // busy 不占坑
        assertNull(e.greet(busy = true, now = now))
        assertFalse(Proactive.alreadyGreeted(e.state(), now, Proactive.SLOT_MORNING, sh))
        // 安静时段不占坑
        assertNull(e.greet(now = ms(sh, 2027, 1, 1, 23, 45)))
        assertTrue(e.state().greeted.isEmpty())
        // 开关关闭
        e.setGreetingEnabled(false)
        assertNull(e.greet(now = now))
        assertTrue(e.state().greeted.isEmpty())
        // 打开后可问候
        e.setGreetingEnabled(true)
        assertNotNull(e.greet(now = now))
    }

    @Test
    fun greetWeatherAddon() {
        val now = ms(sh, 2027, 1, 1, 8, 0)
        val e = engine(Proactive.MemoryStore(), { now }, { 0.0 })
        val u = e.greet(now = now, weatherKind = Proactive.WEATHER_RAIN)!!
        assertEquals(Proactive.SOURCE_WEATHER_TEMPLATE, u.source)
        assertTrue(u.textZh.contains("别忘了带伞"))
        assertTrue(u.textZh.startsWith("早上好，今天也一起加油吧。"))
        assertTrue(u.textJa.contains("傘、忘れないでね"))
        assertEquals(Proactive.WEATHER_RAIN, u.weather)
        // 关闭天气感知 → 纯模板
        e.clearTodayGreetings(now)
        e.setWeatherEnabled(false)
        val u2 = e.greet(now = now, weatherKind = Proactive.WEATHER_RAIN)!!
        assertEquals(Proactive.SOURCE_TEMPLATE, u2.source)
        assertFalse(u2.textZh.contains("别忘了带伞"))
        // 未知天气 → 纯模板
        e.clearTodayGreetings(now)
        e.setWeatherEnabled(true)
        val u3 = e.greet(now = now, weatherKind = "unknown")!!
        assertEquals(Proactive.SOURCE_TEMPLATE, u3.source)
    }

    @Test
    fun greetPrunesOldRecordsAfter8Days() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 8, 0)
        val e = engine(store, { now }, { 0.0 })
        for (d in 0 until 10) {
            now = ms(sh, 2027, 1, 1, 8, 0) + d * 86_400_000L
            assertNotNull(e.greet(now = now))
        }
        val keys = e.state().greeted.keys
        // 最近 8 天（1/3..1/10），1/1、1/2 被清理
        assertEquals(8, keys.size)
        assertTrue(keys.none { it.startsWith("2027-01-01|") || it.startsWith("2027-01-02|") })
        assertTrue(keys.any { it.startsWith("2027-01-10|") })
        // 清今日只清今天
        e.clearTodayGreetings(now)
        assertFalse(e.state().greeted.keys.any { it.startsWith("2027-01-10|") })
        assertEquals(7, e.state().greeted.size)
        assertEquals(0, e.greetedTodayCount(now))
    }

    @Test
    fun clearTodayGreetingsAllowsReGreet() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 8, 0)
        val e = engine(store, { now }, { 0.0 })
        assertNotNull(e.greet(now = now))
        assertNull(e.greet(now = now))
        e.clearTodayGreetings(now)
        assertEquals(0, e.greetedTodayCount(now))
        assertNotNull(e.greet(now = now))
    }

    // ------------------------------------------------------------------ 随机事件

    @Test
    fun eventFirstEvaluationOnlySetsBaseline() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 10, 0)
        val e = engine(store, { now }, { 0.0 })
        assertNull(e.maybeEvent(now = now))
        assertEquals(now, e.state().lastEventAt)
        assertEquals(0, e.state().eventCount)
        // 新引擎（进程重启）仍记得基线：冷却未到（60 分钟 < 180 分钟）→ null
        val e2 = engine(store, { now + 60 * 60_000L }, { 0.0 })
        assertNull(e2.maybeEvent(now = now + 60 * 60_000L))
        assertEquals(now, e2.state().lastEventAt)
    }

    @Test
    fun eventCooldownChanceAndPoolExclusion() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 10, 0)
        engine(store, { now }, { 0.0 }).maybeEvent(now = now) // 基线
        // 冷却刚好 180 分钟；rng(0.1 < 0.2) 过概率；rng(0.0) 挑第一个 → water
        now += 180 * 60_000L
        val u = engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now)!!
        assertEquals(Proactive.KIND_EVENT, u.kind)
        assertEquals("water", u.eventId)
        assertEquals("突然想问你…今天有没有好好喝水？", u.textZh)
        assertEquals(Proactive.SOURCE_EVENT_POOL, u.source)
        assertEquals("event:water", u.reason)
        assertEquals(now, u.at)
        assertEquals(1, engine(store, { now }, { 0.0 }).state().eventCount)
        assertEquals(listOf("water"), engine(store, { now }, { 0.0 }).state().recentEvents)
        // 概率没过（0.5 >= 0.2）→ null，不消耗
        now += 181 * 60_000L
        assertNull(engine(store, { now }, { Rng(0.5, 0.0).next() }).maybeEvent(now = now))
        assertEquals(1, engine(store, { now }, { 0.0 }).state().eventCount)
        // 概率过了 → 排除最近用过的 water，挑 stretch
        val u2 = engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now)!!
        assertEquals("stretch", u2.eventId)
        val st = engine(store, { now }, { 0.0 }).state()
        assertEquals(2, st.eventCount)
        assertEquals(listOf("water", "stretch"), st.recentEvents)
    }

    @Test
    fun eventDailyCapAndCrossDayReset() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 9, 0)
        engine(store, { now }, { 0.0 }).maybeEvent(now = now) // 基线 09:00
        // 第 1 次
        now += 180 * 60_000L
        assertNotNull(engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now))
        // 第 2 次
        now += 180 * 60_000L
        assertNotNull(engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now))
        assertEquals(2, engine(store, { now }, { 0.0 }).state().eventCount)
        // 第 3 次：每日上限 2 已达（冷却已过、概率 0 也不行）
        now += 180 * 60_000L
        assertNull(engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now))
        assertEquals(2, engine(store, { now }, { 0.0 }).state().eventCount)
        // 跨天：次日 09:00 → 计数归零，可再触发
        now = ms(sh, 2027, 1, 2, 9, 0)
        val u = engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now)!!
        assertEquals(Proactive.KIND_EVENT, u.kind)
        val st = engine(store, { now }, { 0.0 }).state()
        assertEquals("2027-01-02", st.eventDay)
        assertEquals(1, st.eventCount)
    }

    @Test
    fun eventGatesDisabledQuietBusy() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 12, 0)
        // 基线
        engine(store, { now }, { 0.0 }).maybeEvent(now = now)
        val later = now + 200 * 60_000L
        // 开关关闭
        val off = engine(store, { later }, { 0.0 })
        off.setEventEnabled(false)
        assertNull(off.maybeEvent(now = later))
        // busy
        assertNull(off.maybeEvent(busy = true, now = later))
        off.setEventEnabled(true)
        // 安静时段（23:45）
        assertNull(off.maybeEvent(now = ms(sh, 2027, 1, 1, 23, 45)))
        // 正常 → 可触发（rng 0.0）
        assertNotNull(engine(store, { later }, { Rng(0.0, 0.0).next() }).maybeEvent(now = later))
    }

    @Test
    fun eventTextJaAndLang() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 10, 0)
        engine(store, { now }, { 0.0 }).maybeEvent(now = now)
        now += 180 * 60_000L
        val u = engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now, lang = "ja")!!
        assertEquals("ja", u.lang)
        assertEquals(u.textJa, u.text)
        assertEquals("突然だけど、ちゃんとお水飲んでる？", u.textJa)
    }

    // ------------------------------------------------------------------ 频率 / 冷却 / 上限 / 事件池

    @Test
    fun frequencyPresets() {
        val low = Proactive.withFrequency(Proactive.Config(), "LOW")!!
        assertEquals(180, low.eventIntervalMin)
        assertEquals(0.2, low.eventChance, 0.0)
        assertEquals(2, low.eventMaxPerDay)
        val med = Proactive.withFrequency(Proactive.Config(), "medium")!!
        assertEquals(90, med.eventIntervalMin)
        assertEquals(0.3, med.eventChance, 0.0)
        assertEquals(3, med.eventMaxPerDay)
        assertEquals(Proactive.FREQ_MEDIUM, med.eventFrequency)
        val high = Proactive.withFrequency(Proactive.Config(), "high")!!
        assertEquals(30, high.eventIntervalMin)
        assertEquals(0.5, high.eventChance, 0.0)
        assertEquals(4, high.eventMaxPerDay)
        assertEquals(Proactive.FREQ_HIGH, high.eventFrequency)
        assertNull(Proactive.withFrequency(Proactive.Config(), "ultra"))
        assertTrue(Proactive.frequencyLabel("low").startsWith("低（默认）"))
        assertTrue(Proactive.frequencyLabel("medium").contains("90 分钟"))
        assertTrue(Proactive.frequencyLabel("high").contains("每天最多 4 次"))
    }

    @Test
    fun rollEventGates() {
        val now = ms(sh, 2027, 1, 1, 10, 0)
        val cfg = Proactive.Config()
        val fresh = Proactive.State()
        assertFalse(Proactive.rollEvent(cfg, fresh, now, 0.0, sh)) // 无基线
        val base = fresh.copy(lastEventAt = now - 180 * 60_000L)
        assertTrue(Proactive.rollEvent(cfg, base, now, 0.0, sh))
        assertTrue(Proactive.rollEvent(cfg, base, now, 0.199, sh))
        assertFalse(Proactive.rollEvent(cfg, base, now, 0.2, sh))
        assertFalse(Proactive.rollEvent(cfg, base, now, 0.9, sh))
        assertFalse(Proactive.rollEvent(cfg, base, now, Double.NaN, sh))
        assertFalse(Proactive.rollEvent(cfg, base, now, -0.1, sh))
        assertFalse(Proactive.rollEvent(cfg, base, now, 1.0, sh))
        assertFalse(Proactive.rollEvent(cfg.copy(eventEnabled = false), base, now, 0.0, sh))
        // 冷却未到
        assertFalse(Proactive.rollEvent(cfg, base.copy(lastEventAt = now - 179 * 60_000L), now, 0.0, sh))
        // 上限已达（同一天）
        val capped = base.copy(eventDay = "2027-01-01", eventCount = 2)
        assertFalse(Proactive.rollEvent(cfg, capped, now, 0.0, sh))
        // 跨天：上限不沿用
        assertTrue(Proactive.rollEvent(cfg, capped.copy(eventDay = "2026-12-31"), now, 0.0, sh))
        // 自定义上限/概率（setter clamp 之后）
        assertTrue(Proactive.rollEvent(cfg.copy(eventMaxPerDay = 4, eventChance = 0.5), capped.copy(eventCount = 3), now, 0.49, sh))
        assertFalse(Proactive.rollEvent(cfg.copy(eventMaxPerDay = 4, eventChance = 0.5), capped.copy(eventCount = 3), now, 0.5, sh))
    }

    @Test
    fun eventPoolMatchesHarmony() {
        assertEquals(11, Proactive.EVENTS.size)
        assertEquals(
            listOf("water", "stretch", "eyes", "sweet", "music", "miss", "breathe", "sky_color", "rain_window", "snow_window", "sunny_sky"),
            Proactive.EVENTS.map { it.id },
        )
        assertEquals(3, Proactive.EVENTS.count { it.weather != null })
        assertEquals("突然想问你…今天有没有好好喝水？", Proactive.eventById("water")!!.zh)
        assertNull(Proactive.eventById("nope"))
        // 4 时段 × 3 句
        assertEquals(4, Proactive.GREETINGS.size)
        assertTrue(Proactive.GREETINGS.values.all { it.size == 3 })
        assertEquals("早上好，今天也一起加油吧。", Proactive.greetingTemplates(Proactive.SLOT_MORNING)[0].zh)
        assertEquals("晚上好，还没睡吗？早点休息哦。", Proactive.greetingTemplates(Proactive.SLOT_DEEP_NIGHT)[0].zh)
        assertEquals("外面好像在下雨，别忘了带伞。", Proactive.weatherAddon("rain")!!.zh)
        assertNull(Proactive.weatherAddon("fog"))
        assertEquals(3, Proactive.LONG_ABSENCE_LINES.size)
    }

    @Test
    fun pickEventWeatherAndRecentExclusion() {
        // 雨天池 = 8 条无天气事件 + rain_window（共 9 条）；rng=0.0 仍先落到 water，0.99 落到 rain_window
        assertEquals("water", Proactive.pickEvent(Proactive.WEATHER_RAIN, emptyList(), 0.0))
        assertEquals("rain_window", Proactive.pickEvent(Proactive.WEATHER_RAIN, emptyList(), 0.99))
        assertEquals("snow_window", Proactive.pickEvent(Proactive.WEATHER_SNOW, emptyList(), 0.99))
        assertEquals("sunny_sky", Proactive.pickEvent(Proactive.WEATHER_SUNNY, emptyList(), 0.99))
        assertEquals("water", Proactive.pickEvent(Proactive.WEATHER_UNKNOWN, emptyList(), 0.0))
        assertEquals("stretch", Proactive.pickEvent(Proactive.WEATHER_UNKNOWN, listOf("water"), 0.0))
        // 最近事件覆盖整个无天气池 → fresh 为空 → 放开整个可用池
        val all = Proactive.EVENTS.filter { it.weather == null }.map { it.id }
        assertEquals("water", Proactive.pickEvent(Proactive.WEATHER_UNKNOWN, all, 0.0))
        // 只排除最近 5 条：water..music 在最近里 → 第一个新鲜的是 miss
        assertEquals("miss", Proactive.pickEvent(Proactive.WEATHER_UNKNOWN, all.take(5), 0.0))
        // 阴天：池里只有无天气事件（没有 cloudy 限定事件）
        assertEquals("water", Proactive.pickEvent(Proactive.WEATHER_CLOUDY, emptyList(), 0.0))
        // rng 越界/NaN 不崩
        assertEquals("water", Proactive.pickEvent(Proactive.WEATHER_UNKNOWN, emptyList(), Double.NaN))
        assertEquals("sky_color", Proactive.pickEvent(Proactive.WEATHER_UNKNOWN, emptyList(), 5.0))
    }

    @Test
    fun weatherKindFromTextMatchesHarmony() {
        assertEquals(Proactive.WEATHER_SNOW, Proactive.weatherKindFromText("明天有雪"))
        assertEquals(Proactive.WEATHER_SNOW, Proactive.weatherKindFromText("Snow showers"))
        assertEquals(Proactive.WEATHER_RAIN, Proactive.weatherKindFromText("雷阵雨"))
        assertEquals(Proactive.WEATHER_RAIN, Proactive.weatherKindFromText("drizzle"))
        assertEquals(Proactive.WEATHER_SUNNY, Proactive.weatherKindFromText("晴"))
        assertEquals(Proactive.WEATHER_SUNNY, Proactive.weatherKindFromText("sunny"))
        assertEquals(Proactive.WEATHER_CLOUDY, Proactive.weatherKindFromText("多云"))
        assertEquals(Proactive.WEATHER_CLOUDY, Proactive.weatherKindFromText("くもり"))
        assertEquals(Proactive.WEATHER_CLOUDY, Proactive.weatherKindFromText("overcast"))
        assertEquals(Proactive.WEATHER_UNKNOWN, Proactive.weatherKindFromText(""))
        assertEquals(Proactive.WEATHER_UNKNOWN, Proactive.weatherKindFromText(null))
        assertEquals(Proactive.WEATHER_UNKNOWN, Proactive.weatherKindFromText("foggy"))
        // 雪在雨之前判定
        assertEquals(Proactive.WEATHER_SNOW, Proactive.weatherKindFromText("雨夹雪"))
        assertEquals(Proactive.WEATHER_UNKNOWN, Proactive.normalizeWeather("fog"))
        assertEquals(Proactive.WEATHER_RAIN, Proactive.normalizeWeather(" RAIN "))
    }

    @Test
    fun consumeEventUpdatesState() {
        val now = ms(sh, 2027, 1, 1, 10, 0)
        var st = Proactive.State()
        st = Proactive.consumeEvent(st, now, "a", sh)
        assertEquals("2027-01-01", st.eventDay)
        assertEquals(1, st.eventCount)
        assertEquals(now, st.lastEventAt)
        assertEquals(listOf("a"), st.recentEvents)
        st = Proactive.consumeEvent(st, now + 1000, "b", sh)
        assertEquals(2, st.eventCount)
        assertEquals(listOf("a", "b"), st.recentEvents)
        // 最近事件最多 5 个（超出丢最旧）
        for (id in listOf("c", "d", "e", "f")) st = Proactive.consumeEvent(st, now + 2000, id, sh)
        assertEquals(listOf("b", "c", "d", "e", "f"), st.recentEvents)
        // 跨天计数归零后 +1
        val nextDay = ms(sh, 2027, 1, 2, 9, 0)
        st = Proactive.consumeEvent(st, nextDay, "g", sh)
        assertEquals("2027-01-02", st.eventDay)
        assertEquals(1, st.eventCount)
        assertEquals(listOf("c", "d", "e", "f", "g"), st.recentEvents)
    }

    // ------------------------------------------------------------------ 特殊日（节日/生日）

    @Test
    fun specialDayFiresOncePerDayAndCountsTowardCap() {
        val store = Proactive.MemoryStore()
        val date = LocalDate.of(2027, 12, 25)
        val now = ms(sh, 2027, 12, 25, 10, 0)
        val e = engine(store, { now }, { 0.0 }, specialDays = { d ->
            if (d == date) listOf(Proactive.SpecialDay("birthday", "生日", Proactive.BIRTHDAY_LINE)) else emptyList()
        })
        val u = e.maybeSpecialDay(now = now)!!
        assertEquals(Proactive.KIND_SPECIAL_DAY, u.kind)
        assertEquals("birthday", u.eventId)
        assertEquals("special:birthday", u.reason)
        assertEquals(Proactive.BIRTHDAY_LINE.zh, u.textZh)
        assertEquals(Proactive.BIRTHDAY_LINE.ja, u.textJa)
        assertEquals(Proactive.SOURCE_SPECIAL_DAY, u.source)
        assertEquals(Proactive.SLOT_EVENT, u.slot)
        assertEquals("2027-12-25", e.state().specialDayShown)
        assertEquals(1, e.state().eventCount)
        assertEquals(now, e.state().lastEventAt)
        // 当天第二次 → null
        assertNull(e.maybeSpecialDay(now = now))
        // 次日（provider 仍给生日）→ 可以再来一次（每天最多一次）
        val nextDay = ms(sh, 2027, 12, 26, 10, 0)
        assertNotNull(engine(store, { nextDay }, { 0.0 }, specialDays = { listOf(Proactive.SpecialDay("birthday", "生日", Proactive.BIRTHDAY_LINE)) }).maybeSpecialDay(now = nextDay))
        // 没有特殊日的日期 → null
        val other = ms(sh, 2027, 7, 15, 10, 0)
        assertNull(engine(Proactive.MemoryStore(), { other }, { 0.0 }).maybeSpecialDay(now = other))
    }

    @Test
    fun specialDayRespectsEventSwitchQuietCapAndSharedCooldown() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 10, 0) // 元旦（内置节日）
        assertNotNull(engine(store, { now }, { 0.0 }).maybeSpecialDay(now = now))
        // eventEnabled=false → null
        store.save(Proactive.Snapshot(Proactive.Config(eventEnabled = false), Proactive.State()))
        assertNull(engine(store, { now }, { 0.0 }).maybeSpecialDay(now = now))
        // 安静时段 → null
        store.save(Proactive.Snapshot(Proactive.Config(), Proactive.State()))
        val quiet = ms(sh, 2027, 1, 1, 23, 40)
        assertNull(engine(store, { quiet }, { 0.0 }).maybeSpecialDay(now = quiet))
        // 共享冷却内 → null
        assertNull(engine(store, { now }, { 0.0 }, sharedLast = { now - 5 * 60_000L }).maybeSpecialDay(now = now))
        // 共享冷却已过 → 可以
        assertNotNull(engine(store, { now }, { 0.0 }, sharedLast = { now - 31 * 60_000L }).maybeSpecialDay(now = now))
        // busy → null
        assertNull(engine(Proactive.MemoryStore(), { now }, { 0.0 }).maybeSpecialDay(busy = true, now = now))
        // 事件每日上限已满 → null
        val capped = Proactive.Snapshot(
            Proactive.Config(eventMaxPerDay = 1),
            Proactive.State(eventDay = "2027-01-01", eventCount = 1, lastEventAt = now - 300 * 60_000L),
        )
        val st = Proactive.MemoryStore(capped)
        assertNull(engine(st, { now }, { 0.0 }).maybeSpecialDay(now = now))
        // 跨天（eventDay 是昨天）→ 上限不沿用
        st.save(Proactive.Snapshot(Proactive.Config(eventMaxPerDay = 1), Proactive.State(eventDay = "2026-12-31", eventCount = 1, lastEventAt = now - 300 * 60_000L)))
        assertNotNull(engine(st, { now }, { 0.0 }).maybeSpecialDay(now = now))
    }

    @Test
    fun defaultSpecialDaysFixedFestivals() {
        fun ids(m: Int, d: Int) = Proactive.defaultSpecialDays(LocalDate.of(2027, m, d)).map { it.id }
        assertEquals(listOf("new_year"), ids(1, 1))
        assertEquals(listOf("valentine"), ids(2, 14))
        assertEquals(listOf("womens_day"), ids(3, 8))
        assertEquals(listOf("labor_day"), ids(5, 1))
        assertEquals(listOf("childrens_day"), ids(6, 1))
        assertEquals(listOf("national_day"), ids(10, 1))
        assertEquals(listOf("christmas_eve"), ids(12, 24))
        assertEquals(listOf("christmas"), ids(12, 25))
        assertEquals(listOf("new_years_eve"), ids(12, 31))
        assertTrue(ids(7, 15).isEmpty())
        assertTrue(ids(2, 15).isEmpty())
    }

    @Test
    fun parseBirthdayAndBirthdayDay() {
        assertEquals(3 to 5, Proactive.parseBirthday("用户生日是3月5日"))
        assertEquals(12 to 25, Proactive.parseBirthday("我的生日是1990年12月25日"))
        assertEquals(2 to 29, Proactive.parseBirthday("生日：2月29号"))
        assertEquals(10 to 1, Proactive.parseBirthday("用户生日是十月一日"))
        assertEquals(11 to 30, Proactive.parseBirthday("用户的生日是11月30日"))
        assertNull(Proactive.parseBirthday("用户生日是2月30日"))
        assertNull(Proactive.parseBirthday("用户生日是13月1日"))
        assertNull(Proactive.parseBirthday("没有日期"))
        assertEquals("birthday", Proactive.birthdayDay(2, 29)!!.id)
        assertEquals("生日", Proactive.birthdayDay(2, 29)!!.labelZh)
        assertNull(Proactive.birthdayDay(2, 30))
        assertNull(Proactive.birthdayDay(0, 1))
        assertNull(Proactive.birthdayDay(1, 0))
    }

    // ------------------------------------------------------------------ 久未互动

    @Test
    fun longAbsenceBaselineAndThreshold() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 10, 0)
        // 首次：只建基线
        assertNull(engine(store, { now }, { 0.0 }).maybeLongAbsence(now = now))
        assertEquals(now, engine(store, { now }, { 0.0 }).state().lastInteractionAt)
        // 71 小时 → null
        now += 71 * 3_600_000L
        assertNull(engine(store, { now }, { 0.0 }).maybeLongAbsence(now = now))
        // 72 小时 → 触发
        now += 3_600_000L
        val u = engine(store, { now }, { 0.0 }).maybeLongAbsence(now = now)!!
        assertEquals(Proactive.KIND_LONG_ABSENCE, u.kind)
        assertEquals("long_absence", u.eventId)
        assertEquals(Proactive.SOURCE_LONG_ABSENCE, u.source)
        assertEquals("好久没聊啦，最近怎么样？有点想你了。", u.textZh)
        assertEquals(Proactive.SLOT_EVENT, u.slot)
        assertEquals("2027-01-04", engine(store, { now }, { 0.0 }).state().absenceShownDay)
        assertEquals(1, engine(store, { now }, { 0.0 }).state().eventCount)
        // 当天再次 → null
        assertNull(engine(store, { now }, { 0.0 }).maybeLongAbsence(now = now))
        // 互动后计时重置：1 小时后不触发
        engine(store, { now }, { 0.0 }).noteInteraction(now)
        assertEquals(now, engine(store, { now }, { 0.0 }).state().lastInteractionAt)
        assertNull(engine(store, { now + 3_600_000L }, { 0.0 }).maybeLongAbsence(now = now + 3_600_000L))
    }

    @Test
    fun longAbsenceDisabledWhenZeroOrEventOff() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 10, 0)
        val e = engine(store, { now }, { 0.0 })
        e.setLongAbsenceHours(0)
        assertNull(e.maybeLongAbsence(now = now))
        assertEquals(0L, e.state().lastInteractionAt)
        e.setLongAbsenceHours(72)
        e.setEventEnabled(false)
        assertNull(e.maybeLongAbsence(now = now))
        assertEquals(0L, e.state().lastInteractionAt) // 被开关挡住时不建基线
        // 安静时段不建基线
        e.setEventEnabled(true)
        val quiet = ms(sh, 2027, 1, 1, 23, 40)
        assertNull(engine(store, { quiet }, { 0.0 }).maybeLongAbsence(now = quiet))
        assertEquals(0L, engine(store, { quiet }, { 0.0 }).state().lastInteractionAt)
        // busy 不建基线
        assertNull(engine(store, { now }, { 0.0 }).maybeLongAbsence(busy = true, now = now))
        assertEquals(0L, engine(store, { now }, { 0.0 }).state().lastInteractionAt)
    }

    @Test
    fun longAbsenceDailyCapAndSharedCooldown() {
        val now = ms(sh, 2027, 1, 4, 10, 0)
        val base = Proactive.State(lastInteractionAt = now - 100 * 3_600_000L)
        // 共享冷却内 → null
        val s1 = Proactive.MemoryStore(Proactive.Snapshot(Proactive.Config(), base))
        assertNull(engine(s1, { now }, { 0.0 }, sharedLast = { now - 60_000L }).maybeLongAbsence(now = now))
        // 事件上限已满 → null
        val s2 = Proactive.MemoryStore(Proactive.Snapshot(
            Proactive.Config(eventMaxPerDay = 2),
            base.copy(eventDay = "2027-01-04", eventCount = 2),
        ))
        assertNull(engine(s2, { now }, { 0.0 }).maybeLongAbsence(now = now))
        // 正常 → 触发
        val s3 = Proactive.MemoryStore(Proactive.Snapshot(Proactive.Config(), base))
        val u = engine(s3, { now }, { 0.0 }).maybeLongAbsence(now = now)!!
        assertEquals(Proactive.KIND_LONG_ABSENCE, u.kind)
        // 日语 lang
        val s4 = Proactive.MemoryStore(Proactive.Snapshot(Proactive.Config(), base))
        val ja = engine(s4, { now }, { 0.0 }).maybeLongAbsence(now = now, lang = "ja")!!
        assertEquals(ja.textJa, ja.text)
        assertEquals("ja", ja.lang)
    }

    // ------------------------------------------------------------------ tick 顺序与门

    @Test
    fun tickGateBlocksWhenNotAvailable() {
        val now = ms(sh, 2027, 1, 1, 8, 0)
        val e = engine(Proactive.MemoryStore(), { now }, { 0.0 })
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(foreground = false), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(busy = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(speaking = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(recording = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(focus = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(panel = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(drafting = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(modelLoading = true), now))
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(switchingCard = true), now))
        assertTrue(e.state().greeted.isEmpty()) // 被门挡住不占坑
        assertTrue(Proactive.Input().canSpeak)
        assertFalse(Proactive.Input(foreground = false).canSpeak)
        val u = e.tick(Proactive.TRIGGER_FOREGROUND, Proactive.Input(), now)!!
        assertEquals(Proactive.KIND_GREETING, u.kind)
        assertEquals("foreground:morning", u.reason)
    }

    @Test
    fun tickOrderGreetingThenSpecialThenAbsenceThenEvent() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 8, 0) // 元旦，早上时段
        val e = engine(store, { now }, { Rng(0.0, 0.1, 0.0, 0.0).next() })
        // 1) 问候优先
        val g = e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(), now)!!
        assertEquals(Proactive.KIND_GREETING, g.kind)
        // 2) 同一时段再 tick：问候被去重 → 特殊日（元旦）优先于随机事件
        val s = e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(), now)!!
        assertEquals(Proactive.KIND_SPECIAL_DAY, s.kind)
        assertEquals("new_year", s.eventId)
        // 3) 同一天再 tick：特殊日已说过；久未互动首次只建基线；随机事件冷却未到 → null
        assertNull(e.tick(Proactive.TRIGGER_TIMER, Proactive.Input(), now))
        assertEquals(now, e.state().lastInteractionAt)
        // 4) 180 分钟后（11:00 → 午时段）：先午问候，再 tick 才轮到随机事件
        now += 180 * 60_000L
        val noon = engine(store, { now }, { 0.0 }).tick(Proactive.TRIGGER_TIMER, Proactive.Input(), now)!!
        assertEquals(Proactive.SLOT_NOON, noon.slot)
        assertEquals(Proactive.KIND_GREETING, noon.kind)
        val ev = engine(store, { now }, { Rng(0.1, 0.0).next() }).tick(Proactive.TRIGGER_TIMER, Proactive.Input(), now)!!
        assertEquals(Proactive.KIND_EVENT, ev.kind)
        assertEquals("water", ev.eventId)
    }

    // ------------------------------------------------------------------ 共享冷却

    @Test
    fun sharedCooldownBlocksAllKinds() {
        val now = ms(sh, 2027, 1, 1, 10, 0)
        val store = Proactive.MemoryStore()
        // 10 分钟前刚有主动发声（FollowUp last_proactive_at）→ 全部让路
        val recent = engine(store, { now }, { 0.0 }, sharedLast = { now - 10 * 60_000L })
        assertNull(recent.greet(now = now))
        assertNull(recent.maybeSpecialDay(now = now))
        assertNull(recent.maybeLongAbsence(now = now))
        assertNull(recent.maybeEvent(now = now))
        assertNull(recent.tick(Proactive.TRIGGER_TIMER, Proactive.Input(), now))
        assertTrue(store.load().state.greeted.isEmpty())
        assertEquals(0L, store.load().state.lastInteractionAt)
        // 31 分钟前 → 放行（问候 + 特殊日都能触发）
        val ok = engine(store, { now }, { 0.0 }, sharedLast = { now - 31 * 60_000L })
        assertNotNull(ok.greet(now = now))
        assertNotNull(ok.maybeSpecialDay(now = now))
        // 恰好 30 分钟 → 放行（>= cooldown）
        val s2 = Proactive.MemoryStore()
        assertNotNull(engine(s2, { now }, { 0.0 }, sharedLast = { now - 30 * 60_000L }).greet(now = now))
        // 共享冷却关掉（sharedCooldownMs = 0）→ 放行
        val s3 = Proactive.MemoryStore(Proactive.Snapshot(Proactive.Config(sharedCooldownMs = 0L), Proactive.State()))
        assertNotNull(engine(s3, { now }, { 0.0 }, sharedLast = { now - 1_000L }).maybeSpecialDay(now = now))
        // 共享时刻为 0（无记录）→ 放行
        assertNotNull(engine(Proactive.MemoryStore(), { now }, { 0.0 }, sharedLast = { 0L }).greet(now = now))
    }

    // ------------------------------------------------------------------ 配置持久化 / 重启恢复 / Codec

    @Test
    fun configSettersPersistThroughStore() {
        val store = Proactive.MemoryStore()
        val now = ms(sh, 2027, 1, 1, 10, 0)
        val e = engine(store, { now }, { 0.0 })
        e.setGreetingEnabled(false)
        e.setEventEnabled(false)
        assertEquals("", e.setQuietHours("22:30", "06:45"))
        assertTrue(e.setEventFrequency("medium"))
        e.setLongAbsenceHours(48)
        e.setWeatherEnabled(false)
        e.setLlmEnabled(false)
        // 新引擎从同一 store 读回（模拟重启）
        val e2 = engine(store, { now }, { 0.0 })
        val c = e2.config()
        assertFalse(c.greetingEnabled)
        assertFalse(c.eventEnabled)
        assertEquals("22:30", c.quietStart)
        assertEquals("06:45", c.quietEnd)
        assertEquals(Proactive.FREQ_MEDIUM, c.eventFrequency)
        assertEquals(90, c.eventIntervalMin)
        assertEquals(0.3, c.eventChance, 0.0)
        assertEquals(3, c.eventMaxPerDay)
        assertEquals(48, c.longAbsenceHours)
        assertFalse(c.weatherEnabled)
        assertFalse(c.llmEnabled)
        // 非法安静时段不改配置
        assertTrue(e2.setQuietHours("25:00", "06:00").isNotEmpty())
        assertTrue(e2.setQuietHours("10:00", "10:00").isNotEmpty())
        assertEquals("22:30", e2.config().quietStart)
        assertEquals("06:45", e2.config().quietEnd)
        // 未知档位不改配置
        assertFalse(e2.setEventFrequency("ultra"))
        assertEquals(Proactive.FREQ_MEDIUM, e2.config().eventFrequency)
        // 直接 setter clamp
        e2.setEventIntervalMin(1); assertEquals(5, e2.config().eventIntervalMin)
        e2.setEventIntervalMin(99999); assertEquals(1440, e2.config().eventIntervalMin)
        e2.setEventMaxPerDay(0); assertEquals(1, e2.config().eventMaxPerDay)
        e2.setEventMaxPerDay(99); assertEquals(20, e2.config().eventMaxPerDay)
        e2.setEventChance(2.5); assertEquals(1.0, e2.config().eventChance, 0.0)
        e2.setEventChance(Double.NaN); assertEquals(0.0, e2.config().eventChance, 0.0)
        e2.setLongAbsenceHours(-5); assertEquals(0, e2.config().longAbsenceHours)
        e2.setLongAbsenceHours(99999); assertEquals(8760, e2.config().longAbsenceHours)
    }

    @Test
    fun stateSurvivesRestart() {
        val store = Proactive.MemoryStore()
        var now = ms(sh, 2027, 1, 1, 8, 0)
        val e1 = engine(store, { now }, { 0.0 })
        assertNotNull(e1.greet(now = now))
        // 新引擎同一 store：同一时段已占坑 → null（重启不重复问候）
        assertNull(engine(store, { now }, { 0.0 }).greet(now = now))
        // 清今日问候后可再问候
        engine(store, { now }, { 0.0 }).clearTodayGreetings(now)
        assertEquals(0, engine(store, { now }, { 0.0 }).greetedTodayCount(now))
        assertNotNull(engine(store, { now }, { 0.0 }).greet(now = now))
        // 事件冷却/计数/最近事件跨引擎保持
        now = ms(sh, 2027, 1, 1, 10, 0)
        engine(store, { now }, { 0.0 }).maybeEvent(now = now) // 基线
        now += 180 * 60_000L
        assertNotNull(engine(store, { now }, { Rng(0.1, 0.0).next() }).maybeEvent(now = now))
        val st = engine(store, { now }, { 0.0 }).state()
        assertEquals(1, st.eventCount)
        assertEquals(listOf("water"), st.recentEvents)
        assertEquals(now, st.lastEventAt)
    }

    @Test
    fun codecConfigRoundTripAndTolerance() {
        val c = Proactive.Config(
            greetingEnabled = false, quietStart = "22:30", quietEnd = "06:45",
            eventEnabled = false, eventIntervalMin = 45, eventChance = 0.35, eventFrequency = "high",
            eventMaxPerDay = 5, weatherEnabled = false, llmEnabled = false, longAbsenceHours = 24,
            sharedCooldownMs = 0L,
        )
        assertEquals(c, ProactiveCodec.decodeConfig(ProactiveCodec.encodeConfig(c)))
        // 坏 JSON → 默认值
        assertEquals(Proactive.Config(), ProactiveCodec.decodeConfig("{not json"))
        assertEquals(Proactive.Config(), ProactiveCodec.decodeConfig(null))
        assertEquals(Proactive.Config(), ProactiveCodec.decodeConfig(""))
        // 坏字段逐项回落 / clamp
        val raw = JSONObject().put("greetingEnabled", "not-a-bool").put("quietStart", "25:99")
            .put("eventIntervalMin", 99999).put("eventChance", "NaN").put("eventFrequency", "ultra")
            .put("eventMaxPerDay", -3).put("longAbsenceHours", 999999).put("sharedCooldownMs", -5).toString()
        val d = ProactiveCodec.decodeConfig(raw)
        assertTrue(d.greetingEnabled) // 非布尔 → 默认
        assertEquals("23:30", d.quietStart) // 非法 → 默认
        assertEquals("07:30", d.quietEnd)
        assertEquals(1440, d.eventIntervalMin)
        assertEquals(0.2, d.eventChance, 0.0)
        assertEquals(Proactive.FREQ_LOW, d.eventFrequency)
        assertEquals(1, d.eventMaxPerDay)
        assertEquals(8760, d.longAbsenceHours)
        assertEquals(0L, d.sharedCooldownMs)
        // 安静时段相等 → 整对回落默认
        val eq = ProactiveCodec.decodeConfig(JSONObject().put("quietStart", "10:00").put("quietEnd", "10:00").toString())
        assertEquals("23:30", eq.quietStart)
        assertEquals("07:30", eq.quietEnd)
    }

    @Test
    fun codecStateRoundTripAndTolerance() {
        val s = Proactive.State(
            greeted = mapOf("2027-01-01|morning" to 1_800_000_000_000L, "2027-01-01|noon" to 1_800_000_100_000L),
            lastEventAt = 1_800_000_000_000L, eventDay = "2027-01-01", eventCount = 2,
            recentEvents = listOf("water", "stretch"), lastInteractionAt = 1_799_000_000_000L,
            specialDayShown = "2027-01-01", absenceShownDay = "2027-01-02",
        )
        assertEquals(s, ProactiveCodec.decodeState(ProactiveCodec.encodeState(s)))
        assertEquals(Proactive.State(), ProactiveCodec.decodeState("garbage"))
        assertEquals(Proactive.State(), ProactiveCodec.decodeState(null))
        val raw = JSONObject()
            .put("greeted", JSONObject().put("short", 1L).put("2027-01-01|morning", 5L).put("2027-01-01|noon", -1L))
            .put("lastEventAt", -5L).put("eventCount", -2)
            .put("recentEvents", JSONArray().put("a").put("").put("b").put("c").put("d").put("e").put("f"))
            .toString()
        val d = ProactiveCodec.decodeState(raw)
        assertEquals(mapOf("2027-01-01|morning" to 5L), d.greeted)
        assertEquals(0L, d.lastEventAt)
        assertEquals(0, d.eventCount)
        assertEquals(listOf("b", "c", "d", "e", "f"), d.recentEvents)
    }

    // ------------------------------------------------------------------ 其它纯函数

    @Test
    fun pruneGreetedUsesLocalCalendarDay() {
        // 2024-11-03 洛杉矶是 25 小时日（冬令时回拨）；按本地日历日切，而不是按 24h 毫秒
        val now = ms(la, 2024, 11, 4, 8, 0)
        val st = Proactive.State(greeted = mapOf(
            "2024-11-03|morning" to ms(la, 2024, 11, 3, 8, 0),
            "2024-11-04|morning" to now,
            "bad" to 1L,
        ))
        val pruned = Proactive.pruneGreeted(st, now, la, keepDays = 2)
        assertTrue(pruned.greeted.containsKey("2024-11-03|morning"))
        assertTrue(pruned.greeted.containsKey("2024-11-04|morning"))
        assertFalse(pruned.greeted.containsKey("bad"))
        val pruned1 = Proactive.pruneGreeted(st, now, la, keepDays = 1)
        assertFalse(pruned1.greeted.containsKey("2024-11-03|morning"))
        assertTrue(pruned1.greeted.containsKey("2024-11-04|morning"))
    }

    @Test
    fun pickLineAndNormalizeLang() {
        val lines = listOf(Proactive.Line("a", "A"), Proactive.Line("b", "B"), Proactive.Line("c", "C"))
        assertEquals("a", Proactive.pickLine(lines, 0.0).ja)
        assertEquals("b", Proactive.pickLine(lines, 0.34).ja)
        assertEquals("c", Proactive.pickLine(lines, 0.99).ja)
        assertEquals("a", Proactive.pickLine(lines, Double.NaN).ja)
        assertEquals("a", Proactive.pickLine(lines, -1.0).ja)
        assertEquals("c", Proactive.pickLine(lines, 5.0).ja)
        assertEquals("", Proactive.pickLine(emptyList(), 0.0).ja)
        assertEquals("ja", Proactive.normalizeLang("JA"))
        assertEquals("ja", Proactive.normalizeLang(" ja "))
        assertEquals("zh", Proactive.normalizeLang("en"))
        assertEquals("zh", Proactive.normalizeLang(""))
    }

    @Test
    fun greetingKeyAndAlreadyGreeted() {
        val now = ms(sh, 2027, 1, 1, 8, 0)
        val st = Proactive.State()
        assertEquals("2027-01-01|morning", Proactive.greetingKey(now, Proactive.SLOT_MORNING, sh))
        assertFalse(Proactive.alreadyGreeted(st, now, Proactive.SLOT_MORNING, sh))
        val marked = Proactive.markGreeted(st, now, Proactive.SLOT_MORNING, sh)
        assertTrue(Proactive.alreadyGreeted(marked, now, Proactive.SLOT_MORNING, sh))
        // 不同时段互不影响
        assertFalse(Proactive.alreadyGreeted(marked, now, Proactive.SLOT_NOON, sh))
        // 同一天同一时段（不同分钟）已问候
        assertTrue(Proactive.alreadyGreeted(marked, now + 60_000L, Proactive.SLOT_MORNING, sh))
        // 跨时区：同一时刻在洛杉矶是前一天
        assertFalse(Proactive.alreadyGreeted(marked, now, Proactive.SLOT_MORNING, la))
        assertEquals(1, Proactive.greetedTodayCount(marked, now, sh))
        assertEquals(0, Proactive.greetedTodayCount(marked, now, la))
    }
}
