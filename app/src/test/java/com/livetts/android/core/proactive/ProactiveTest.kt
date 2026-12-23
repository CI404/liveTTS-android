package com.livetts.android.core.proactive

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 主动关怀单测：时段划分、安静时段（跨午夜/边界 23:30、07:30）、每日去重、8 天清理、
 * 随机事件（基线/冷却/概率/上限/档位/事件池）、模板与 LLM 行校验、配置/状态容错合并与坏 JSON 降级。
 *
 * 纯函数测试用固定时区 `Asia/Shanghai` 与显式 `nowMs`；Controller 测试用系统默认时区构造本地时间。
 */
class ProactiveTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val zone: ZoneId = ZoneId.of("Asia/Shanghai")

    private fun ts(y: Int, mo: Int, d: Int, h: Int, mi: Int, z: ZoneId = zone): Long =
        ZonedDateTime.of(y, mo, d, h, mi, 0, 0, z).toInstant().toEpochMilli()

    // ------------------------------------------------------------------
    // 时段
    // ------------------------------------------------------------------

    @Test
    fun slotBoundaries() {
        val expect = listOf(
            0 to SLOT_DEEP_NIGHT, 4 to SLOT_DEEP_NIGHT, 5 to SLOT_MORNING, 10 to SLOT_MORNING,
            11 to SLOT_NOON, 16 to SLOT_NOON, 17 to SLOT_EVENING, 22 to SLOT_EVENING, 23 to SLOT_DEEP_NIGHT,
        )
        for ((h, want) in expect) assertEquals("hour=$h", want, ProactiveRules.slotOfHour(h))
        assertEquals(SLOT_MORNING, ProactiveRules.slotOfMs(ts(2026, 12, 15, 9, 0), zone))
        assertEquals(SLOT_DEEP_NIGHT, ProactiveRules.slotOfMs(ts(2026, 12, 15, 23, 45), zone))
        assertEquals("早上", ProactiveRules.slotLabelZh(SLOT_MORNING))
        assertEquals("中午", ProactiveRules.slotLabelZh(SLOT_NOON))
        assertEquals("晚上", ProactiveRules.slotLabelZh(SLOT_EVENING))
        assertEquals("深夜", ProactiveRules.slotLabelZh(SLOT_DEEP_NIGHT))
        assertEquals("现在", ProactiveRules.slotLabelZh("event"))
    }

    // ------------------------------------------------------------------
    // 安静时段
    // ------------------------------------------------------------------

    @Test
    fun quietHoursDefaultBoundaries() {
        val expect = listOf(
            (23 * 60 + 29) to false, (23 * 60 + 30) to true, (23 * 60 + 59) to true, 0 to true,
            (3 * 60) to true, (7 * 60 + 29) to true, (7 * 60 + 30) to false, (12 * 60) to false,
            (22 * 60 + 59) to false,
        )
        for ((m, want) in expect) assertEquals("minute=$m", want, ProactiveRules.isQuiet(m, "23:30", "7:30"))
        // 同日半开区间
        assertTrue(ProactiveRules.isQuiet(13 * 60, "13:00", "14:00"))
        assertTrue(ProactiveRules.isQuiet(13 * 60 + 59, "13:00", "14:00"))
        assertFalse(ProactiveRules.isQuiet(12 * 60 + 59, "13:00", "14:00"))
        assertFalse(ProactiveRules.isQuiet(14 * 60, "13:00", "14:00"))
        // 自定义跨午夜
        assertFalse(ProactiveRules.isQuiet(10 * 60, "23:30", "7:30"))
        assertFalse(ProactiveRules.isQuiet(21 * 60, "22:00", "06:00"))
        assertTrue(ProactiveRules.isQuiet(22 * 60, "22:00", "06:00"))
        assertTrue(ProactiveRules.isQuiet(5 * 60 + 59, "22:00", "06:00"))
        assertFalse(ProactiveRules.isQuiet(6 * 60, "22:00", "06:00"))
        // 起止相同 = 未启用；非法 = 未启用
        assertFalse(ProactiveRules.isQuiet(10 * 60, "08:00", "08:00"))
        assertFalse(ProactiveRules.isQuiet(10 * 60, "99:00", "07:00"))
        assertFalse(ProactiveRules.isQuiet(10 * 60, "abc", "07:00"))
        // 归一化 / 校验
        assertEquals("07:30", ProactiveRules.normalizeHHMM("7:30"))
        assertEquals("23:30", ProactiveRules.normalizeHHMM("23:30"))
        assertEquals("", ProactiveRules.normalizeHHMM("24:00"))
        assertEquals("", ProactiveRules.normalizeHHMM("abc"))
        assertEquals("", ProactiveRules.validateQuiet("23:30", "7:30"))
        assertTrue(ProactiveRules.validateQuiet("25:00", "7:00").isNotEmpty())
        assertTrue(ProactiveRules.validateQuiet("08:00", "08:00").isNotEmpty())
    }

    // ------------------------------------------------------------------
    // 去重 / 8 天清理 / 重置
    // ------------------------------------------------------------------

    @Test
    fun dailyDedupeAndSkipReasons() {
        val cfgDefault = ProactiveRules.defaultConfig()
        assertTrue(cfgDefault.greetingEnabled)
        assertEquals("23:30", cfgDefault.quietStart)
        assertEquals("07:30", cfgDefault.quietEnd)
        assertTrue(cfgDefault.eventEnabled)
        assertTrue(cfgDefault.weatherEnabled)
        assertTrue(cfgDefault.eventIntervalMin >= 180 && cfgDefault.eventChance <= 0.25 && cfgDefault.eventMaxPerDay <= 2)

        val st = ProactiveRules.defaultState()
        val morning = ts(2026, 12, 15, 9, 0)
        assertEquals("", ProactiveRules.greetingSkipReason(cfgDefault, st, morning, false, zone))
        ProactiveRules.markGreeted(st, morning, SLOT_MORNING, zone)
        assertEquals("already_greeted", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 15, 9, 40), false, zone))
        assertEquals("", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 15, 12, 0), false, zone))
        assertEquals("", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 16, 9, 0), false, zone))
        assertEquals("quiet", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 15, 23, 45), false, zone))
        assertEquals("", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 16, 7, 30), false, zone))
        assertEquals("", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 15, 23, 29), false, zone))

        val cfgOff = cfgDefault.copy(greetingEnabled = false)
        assertEquals("disabled", ProactiveRules.greetingSkipReason(cfgOff, st, ts(2026, 12, 16, 9, 0), false, zone))
        assertEquals("busy", ProactiveRules.greetingSkipReason(cfgDefault, st, ts(2026, 12, 16, 9, 0), true, zone))
        assertTrue(st.greeted.containsKey("2026-12-15|morning"))
    }

    @Test
    fun pruneKeepsLastEightDaysAndClearToday() {
        val st = ProactiveRules.defaultState()
        st.greeted["2026-11-01|morning"] = 1
        st.greeted["2026-12-07|morning"] = 1 // 12-15 往前 8 天 = 12-08；12-07 应被清掉
        st.greeted["2026-12-08|noon"] = 2
        st.greeted["2026-12-14|noon"] = 2
        st.greeted["2026-12-15|morning"] = 3
        ProactiveRules.pruneGreeted(st, ts(2026, 12, 15, 9, 0), 8, zone)
        assertFalse(st.greeted.containsKey("2026-11-01|morning"))
        assertFalse(st.greeted.containsKey("2026-12-07|morning"))
        assertEquals(2L, st.greeted["2026-12-08|noon"])
        assertEquals(2L, st.greeted["2026-12-14|noon"])
        assertEquals(3L, st.greeted["2026-12-15|morning"])

        val st2 = ProactiveRules.defaultState()
        st2.greeted["2026-12-15|morning"] = 1
        st2.greeted["2026-12-15|evening"] = 2
        st2.greeted["2026-12-14|evening"] = 3
        ProactiveRules.clearDayGreetings(st2, ts(2026, 12, 15, 10, 0), zone)
        assertEquals(1, st2.greeted.size)
        assertEquals(3L, st2.greeted["2026-12-14|evening"])
        assertFalse(st2.greeted.containsKey("2026-12-15|morning"))
    }

    // ------------------------------------------------------------------
    // 随机事件
    // ------------------------------------------------------------------

    @Test
    fun randomEventRollCooldownCapAndFrequency() {
        val cfg = ProactiveRules.defaultConfig()
        val st = ProactiveRules.defaultState()
        val t10 = ts(2026, 12, 15, 10, 0)
        assertFalse(ProactiveRules.rollEvent(cfg, st, ts(2026, 12, 15, 13, 0), 0.01, zone))
        st.lastEventAt = t10
        st.eventDay = ProactiveRules.dateKey(t10, zone)
        assertFalse(ProactiveRules.eventCooldownOk(st, cfg, ts(2026, 12, 15, 12, 59)))
        assertTrue(ProactiveRules.eventCooldownOk(st, cfg, ts(2026, 12, 15, 13, 0)))
        assertTrue(ProactiveRules.rollEvent(cfg, st, ts(2026, 12, 15, 13, 23), 0.19, zone))
        assertFalse(ProactiveRules.rollEvent(cfg, st, ts(2026, 12, 15, 13, 23), 0.2, zone))
        assertFalse(ProactiveRules.rollEvent(cfg, st, ts(2026, 12, 15, 13, 23), 0.99, zone))
        st.eventCount = 2
        assertTrue(ProactiveRules.eventCapReached(st, cfg, ts(2026, 12, 15, 14, 0), zone))
        assertFalse(ProactiveRules.rollEvent(cfg, st, ts(2026, 12, 15, 14, 0), 0.01, zone))
        // 跨天：计数从 0 起（冷却也已满足）→ 可触发
        assertTrue(ProactiveRules.rollEvent(cfg, st, ts(2026, 12, 16, 14, 0), 0.01, zone))
        val off = cfg.copy(eventEnabled = false)
        assertFalse(ProactiveRules.rollEvent(off, st, ts(2026, 12, 16, 14, 0), 0.01, zone))
        // rng 越界不触发
        val st2 = ProactiveRules.defaultState()
        st2.lastEventAt = ts(2026, 12, 15, 10, 0)
        assertFalse(ProactiveRules.rollEvent(cfg, st2, ts(2026, 12, 15, 14, 0), 1.0, zone))
        assertFalse(ProactiveRules.rollEvent(cfg, st2, ts(2026, 12, 15, 14, 0), -0.1, zone))

        val evSt = ProactiveRules.defaultState()
        ProactiveRules.consumeEvent(evSt, ts(2026, 12, 15, 13, 0), "water", zone)
        ProactiveRules.consumeEvent(evSt, ts(2026, 12, 15, 16, 0), "stretch", zone)
        assertEquals(2, evSt.eventCount)
        assertEquals(ts(2026, 12, 15, 16, 0), evSt.lastEventAt)
        assertEquals("2026-12-15", evSt.eventDay)
        ProactiveRules.consumeEvent(evSt, ts(2026, 12, 16, 9, 0), "sweet", zone)
        assertEquals(1, evSt.eventCount)
        assertEquals("2026-12-16", evSt.eventDay)
        for (id in listOf("a", "b", "c", "d", "e", "f")) {
            ProactiveRules.consumeEvent(evSt, ts(2026, 12, 16, 10, 0), id, zone)
        }
        assertEquals(listOf("b", "c", "d", "e", "f"), evSt.recentEvents)

        val freq = ProactiveRules.defaultConfig()
        assertTrue(ProactiveRules.applyFrequency(freq, "high"))
        assertEquals(30, freq.eventIntervalMin)
        assertEquals(0.5, freq.eventChance, 0.0)
        assertEquals(4, freq.eventMaxPerDay)
        assertTrue(ProactiveRules.applyFrequency(freq, "medium"))
        assertEquals(90, freq.eventIntervalMin)
        assertEquals(0.3, freq.eventChance, 0.0)
        assertEquals(3, freq.eventMaxPerDay)
        assertTrue(ProactiveRules.applyFrequency(freq, "low"))
        assertEquals(180, freq.eventIntervalMin)
        assertEquals(0.2, freq.eventChance, 0.0)
        assertEquals(2, freq.eventMaxPerDay)
        assertFalse(ProactiveRules.applyFrequency(freq, "ultra"))
        assertEquals("low", freq.eventFrequency)
        assertTrue(ProactiveRules.frequencyLabel("low").contains("180"))
        assertTrue(ProactiveRules.frequencyLabel("medium").contains("90"))
        assertTrue(ProactiveRules.frequencyLabel("high").contains("30"))
    }

    @Test
    fun eventPoolWeatherTemplatesAndLlmLineValidation() {
        val idsUnknown = HashSet<String>()
        val idsRain = HashSet<String>()
        for (i in 0 until 100) {
            idsUnknown.add(ProactiveRules.pickEvent("unknown", emptyList(), i / 100.0))
            idsRain.add(ProactiveRules.pickEvent("rain", emptyList(), i / 100.0))
        }
        val events = ProactiveRules.events
        assertTrue(events.size >= 8)
        val kana = Regex("[\\u3041-\\u3096\\u30A1-\\u30FA]")
        val digits = Regex("[0-9０-９]")
        for (e in events) {
            assertTrue("ja missing kana: ${e.id}", kana.containsMatchIn(e.ja))
            assertTrue("zh empty: ${e.id}", e.zh.isNotEmpty())
            assertFalse("ja has digits: ${e.id}", digits.containsMatchIn(e.ja))
            assertFalse("zh has digits: ${e.id}", digits.containsMatchIn(e.zh))
        }
        assertTrue(idsRain.contains("rain_window"))
        assertFalse(idsRain.contains("snow_window"))
        assertFalse(idsRain.contains("sunny_sky"))
        assertTrue(idsUnknown.none { it in listOf("rain_window", "snow_window", "sunny_sky") })
        assertTrue(idsUnknown.size >= 5)
        // 最近事件都出现过时仍能从通用池取到
        val generic = events.filter { it.weather.isEmpty() }.map { it.id }
        assertTrue(ProactiveRules.pickEvent("unknown", generic, 0.99).isNotEmpty())
        val recentTest = listOf("water", "stretch", "eyes", "sweet", "music", "miss", "breathe")
        assertEquals("sky_color", ProactiveRules.pickEvent("unknown", recentTest, 0.0))

        for (slot in listOf(SLOT_MORNING, SLOT_NOON, SLOT_EVENING, SLOT_DEEP_NIGHT)) {
            val lines = ProactiveRules.greetingTemplates(slot)
            assertTrue(lines.size >= 2)
            for (l in lines) {
                assertTrue(kana.containsMatchIn(l.ja))
                assertTrue(l.zh.isNotEmpty())
                assertFalse(digits.containsMatchIn(l.ja))
                assertFalse(digits.containsMatchIn(l.zh))
            }
        }
        for (k in listOf("rain", "snow", "sunny", "cloudy")) {
            val l = ProactiveRules.weatherAddon(k)
            assertNotNull(l)
            assertTrue(kana.containsMatchIn(l!!.ja))
            assertTrue(l.zh.isNotEmpty())
        }
        assertTrue(ProactiveRules.pickLine(ProactiveRules.greetingTemplates(SLOT_NOON), 0.0).zh.isNotEmpty())
        assertTrue(ProactiveRules.pickLine(ProactiveRules.greetingTemplates(SLOT_NOON), 0.999).zh.isNotEmpty())
        assertTrue(ProactiveRules.pickLine(ProactiveRules.greetingTemplates(SLOT_NOON), 1.5).zh.isNotEmpty())

        assertEquals(WEATHER_RAIN, ProactiveRules.weatherKindFromText("东京：小雨，12°C"))
        assertEquals(WEATHER_SNOW, ProactiveRules.weatherKindFromText("小雪"))
        assertEquals(WEATHER_SUNNY, ProactiveRules.weatherKindFromText("晴"))
        assertEquals(WEATHER_CLOUDY, ProactiveRules.weatherKindFromText("多云转阴"))
        assertEquals(WEATHER_UNKNOWN, ProactiveRules.weatherKindFromText("不知道"))

        assertNotNull(ProactiveRules.parseBiLine("おはよう、いい天気だね。|||早安，天气真好呢。"))
        assertNull(ProactiveRules.parseBiLine("おはよう、7時だよ。|||早上好，7点了。"))
        assertNull(ProactiveRules.parseBiLine("早上好。|||早上好。"))
        assertNull(ProactiveRules.parseBiLine("没有分隔符"))
        assertNull(ProactiveRules.parseBiLine("おはよう。|||早上好。\n第二行"))
        assertNull(ProactiveRules.parseBiLine(""))
        assertNull(ProactiveRules.parseBiLine(null))

        val promptRain = ProactiveRules.buildPrompt(SLOT_MORNING, WEATHER_RAIN)
        assertTrue(promptRain.contains("早上"))
        assertTrue(promptRain.contains("下雨"))
        assertTrue(promptRain.contains("|||"))
        assertTrue(promptRain.contains("假名"))
        assertTrue(ProactiveRules.buildPrompt(SLOT_NOON, WEATHER_UNKNOWN).contains("不要编造天气"))
    }

    // ------------------------------------------------------------------
    // 配置/状态容错合并 + 文件读写
    // ------------------------------------------------------------------

    @Test
    fun mergeConfigAndStateFallBackPerField() {
        val raw = JSONObject().apply {
            put("greetingEnabled", false)
            put("quietStart", "22:00")
            put("quietEnd", "6:00")
            put("eventEnabled", false)
            put("eventIntervalMin", 1)
            put("eventChance", 7)
            put("eventFrequency", "wat")
            put("eventMaxPerDay", 999)
            put("weatherEnabled", false)
            put("llmEnabled", false)
            put("weatherTimeoutMs", 1)
            put("llmTimeoutMs", 999999)
        }
        val merged = ProactiveStore.mergeConfig(raw)
        assertFalse(merged.greetingEnabled)
        assertEquals("22:00", merged.quietStart)
        assertEquals("06:00", merged.quietEnd)
        assertFalse(merged.eventEnabled)
        assertEquals(180, merged.eventIntervalMin)
        assertEquals(0.2, merged.eventChance, 0.0)
        assertEquals("low", merged.eventFrequency)
        assertEquals(2, merged.eventMaxPerDay)
        assertEquals(1200, merged.weatherTimeoutMs)
        assertEquals(2500, merged.llmTimeoutMs)

        val defaults = ProactiveStore.mergeConfig(null)
        assertEquals("23:30", defaults.quietStart)
        assertEquals(0.2, defaults.eventChance, 0.0)

        assertEquals("23:30", ProactiveStore.mergeConfig(
            JSONObject().put("quietStart", "08:00").put("quietEnd", "08:00"),
        ).quietStart)

        val stateRaw = JSONObject().apply {
            put(
                "greeted",
                JSONObject().apply {
                    put("2026-12-15|morning", 123)
                    put("bad", 1)
                    put("2026-12-15|noon", "x")
                },
            )
            put("lastEventAt", 456)
            put("eventDay", "2026-12-15")
            put("eventCount", 1.9)
            put("recentEvents", JSONArray().apply {
                put("a"); put(5); put("b"); put("c"); put("d"); put("e"); put("f"); put("g"); put("h")
            })
        }
        val st = ProactiveStore.mergeState(stateRaw)
        assertEquals(1, st.greeted.size)
        assertEquals(123L, st.greeted["2026-12-15|morning"])
        assertEquals(456L, st.lastEventAt)
        assertEquals(1, st.eventCount)
        assertEquals(listOf("c", "d", "e", "f", "g"), st.recentEvents)

        // JSON 往返不丢配置/去重状态
        val round = ProactiveStore.parse(ProactiveStore.encode(merged, st))
        assertEquals("22:00", round.config.quietStart)
        assertFalse(round.config.eventEnabled)
        assertEquals(123L, round.state.greeted["2026-12-15|morning"])
        assertEquals(listOf("c", "d", "e", "f", "g"), round.state.recentEvents)
        assertNull(round.error)
    }

    @Test
    fun storeHandlesMissingBrokenAndBadFieldFiles() {
        val dir = temp.newFolder("files")
        // 文件不存在 → 默认值，不算错
        val missing = ProactiveStore.load(dir)
        assertNull(missing.error)
        assertTrue(missing.config.greetingEnabled)
        assertEquals("23:30", missing.config.quietStart)

        // 写/读往返 + 原子（不留 tmp）
        assertNull(ProactiveStore.save(dir, missing.config, missing.state))
        assertTrue(proactiveFile(dir).exists())
        assertFalse(File(dir, ProactiveStore.FILE_NAME + ".tmp").exists())
        assertNull(ProactiveStore.load(dir).error)

        // 坏 JSON → 默认值 + error
        proactiveFile(dir).writeText("{broken json", Charsets.UTF_8)
        val broken = ProactiveStore.load(dir)
        assertNotNull(broken.error)
        assertTrue(broken.config.greetingEnabled)
        assertEquals("23:30", broken.config.quietStart)
        assertTrue(broken.state.greeted.isEmpty())

        // 坏字段逐项回落（不是整份丢弃）
        proactiveFile(dir).writeText(
            """{"version":1,"config":{"greetingEnabled":false,"quietStart":"nope","eventChance":9,
               "eventFrequency":"high"},"state":{"greeted":{"2026-12-15|morning":5,"bad":1},
               "eventCount":-2,"recentEvents":["x",3]}}""",
            Charsets.UTF_8,
        )
        val partial = ProactiveStore.load(dir)
        assertNull(partial.error)
        assertFalse(partial.config.greetingEnabled)
        assertEquals("23:30", partial.config.quietStart)
        assertEquals(0.2, partial.config.eventChance, 0.0)
        assertEquals("high", partial.config.eventFrequency)
        assertEquals(5L, partial.state.greeted["2026-12-15|morning"])
        assertEquals(1, partial.state.greeted.size)
        assertEquals(0, partial.state.eventCount)
        assertEquals(listOf("x"), partial.state.recentEvents)
    }

    private fun proactiveFile(dir: File): File = File(dir, ProactiveStore.FILE_NAME)

    // ------------------------------------------------------------------
    // Controller：问候/事件/持久化/空闲门（系统默认时区）
    // ------------------------------------------------------------------

    private fun local(y: Int, mo: Int, d: Int, h: Int, mi: Int): Long =
        ts(y, mo, d, h, mi, ZoneId.systemDefault())

    private fun freshController(name: String): File {
        val dir = temp.newFolder(name)
        ProactiveController.init(dir)
        ProactiveController.setRandom(null)
        ProactiveController.setLlmGenerator(null)
        ProactiveController.idleCheck = null
        ProactiveController.logger = { }
        ProactiveController.stopForegroundTimer()
        return dir
    }

    @Test
    fun controllerGreetsOncePerSlotAndPersists() {
        val dir = freshController("ctrl-greet")
        val morning = local(2027, 3, 10, 9, 0)
        val u = ProactiveController.greet(TRIGGER_COLD_START, "ja", morning)
        assertNotNull(u)
        assertEquals("greeting", u!!.kind)
        assertEquals(SLOT_MORNING, u.slot)
        assertEquals("cold_start:morning", u.reason)
        assertEquals("template", u.source)
        assertEquals("ja", u.lang)
        assertEquals(u.textJa, u.text)
        assertEquals(WEATHER_UNKNOWN, u.weather)
        assertEquals("", u.eventId)
        assertTrue(u.textJa.isNotEmpty() && u.textZh.isNotEmpty())
        assertTrue(proactiveFile(dir).exists())
        assertEquals(1, ProactiveController.greetedTodayCount(morning))

        // 同一时段再触发（回前台/定时）→ 不重复
        assertNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", morning + 60_000))
        assertNull(ProactiveController.tick("ja", morning + 120_000))
        assertEquals(1, ProactiveController.greetedTodayCount(morning))

        // 换个时段（午）→ 可再问候
        val noon = local(2027, 3, 10, 12, 0)
        val noonU = ProactiveController.onForeground("zh", noon)
        assertNotNull(noonU)
        assertEquals(SLOT_NOON, noonU!!.slot)
        assertEquals("zh", noonU.lang)
        assertEquals(noonU.textZh, noonU.text)
        assertEquals("foreground:noon", noonU.reason)
        assertEquals(2, ProactiveController.greetedTodayCount(noon))

        // 重新 init（模拟进程重启）→ 去重状态从文件恢复，不重复问候
        ProactiveController.init(dir)
        assertNull(ProactiveController.onForeground("ja", noon + 60_000))
        assertEquals(2, ProactiveController.greetedTodayCount(noon))
    }

    @Test
    fun controllerRespectsSwitchQuietHoursAndIdleGate() {
        val dir = freshController("ctrl-gates")
        val evening = local(2027, 3, 10, 21, 0)
        // 安静时段内：绝不触发
        assertNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 10, 23, 45)))
        assertNull(ProactiveController.maybeEvent("ja", local(2027, 3, 10, 23, 45)))
        assertEquals(0, ProactiveController.greetedTodayCount(evening))

        // 安静边界：23:30 安静、07:30 不安静
        assertNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 10, 23, 30)))
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 11, 7, 30)))

        // 空闲门（对话/播放中/不可见）：不产出、不占坑
        val noon = local(2027, 3, 11, 12, 0)
        ProactiveController.idleCheck = { false }
        assertNull(ProactiveController.greet(TRIGGER_TIMER, "ja", noon))
        // 当天 07:30 已经问候过一次（早），空闲门不占坑 → 仍为 1
        assertEquals(1, ProactiveController.greetedTodayCount(noon))
        ProactiveController.idleCheck = { true }
        assertNotNull(ProactiveController.greet(TRIGGER_TIMER, "ja", noon))
        assertEquals(2, ProactiveController.greetedTodayCount(noon))
        ProactiveController.idleCheck = null

        // 关闭主动问候：绝不产出；重新开启后恢复
        assertTrue(ProactiveController.setGreetingEnabled(false))
        assertNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 11, 18, 0)))
        assertFalse(ProactiveController.getConfig().greetingEnabled)
        assertTrue(ProactiveController.setGreetingEnabled(true))
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 11, 18, 0)))

        // 安静时段设置：校验错误不改配置；合法立即持久化
        val err = ProactiveController.setQuietHours("25:00", "07:00")
        assertTrue(err.isNotEmpty())
        assertEquals("23:30", ProactiveController.getConfig().quietStart)
        assertEquals("", ProactiveController.setQuietHours("22:00", "6:00"))
        assertEquals("22:00", ProactiveController.getConfig().quietStart)
        assertEquals("06:00", ProactiveController.getConfig().quietEnd)
        ProactiveController.init(dir)
        assertEquals("22:00", ProactiveController.getConfig().quietStart)
        // 22:00–06:00 安静：05:59 不问候、06:00 起不安静；21:59 可问候、22:00 整起安静
        assertNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 12, 5, 59)))
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 12, 6, 0)))
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 12, 21, 59)))
        assertNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 3, 12, 22, 0)))

        // 重置今日记录
        val day = local(2027, 3, 12, 21, 59)
        assertTrue(ProactiveController.greetedTodayCount(day) > 0)
        ProactiveController.clearTodayGreetings(day)
        assertEquals(0, ProactiveController.greetedTodayCount(day))
    }

    @Test
    fun controllerEventBaselineCooldownCapAndFrequency() {
        val dir = freshController("ctrl-events")
        var clock = local(2027, 3, 10, 10, 0)
        ProactiveController.setRandom { 0.1 }
        // 首次评估只写基线，不立刻抛事件
        assertNull(ProactiveController.maybeEvent("ja", clock))
        val baseline = ProactiveStore.load(dir)
        assertEquals(clock, baseline.state.lastEventAt)
        // 179 分钟：冷却未到
        assertNull(ProactiveController.maybeEvent("ja", clock + 179 * 60_000L))
        // 180 分钟 + rng 0.1 < 0.2 → 触发
        clock += 180 * 60_000L
        val u = ProactiveController.maybeEvent("ja", clock)
        assertNotNull(u)
        assertEquals("event", u!!.kind)
        assertEquals(SLOT_EVENT, u.slot)
        assertEquals(SOURCE_EVENT_POOL, u.source)
        assertTrue(u.reason.startsWith("event:"))
        assertTrue(u.eventId.isNotEmpty())
        assertEquals("event:${u.eventId}", u.reason)
        // 事件模板：ja 含假名、无阿拉伯数字；zh 无阿拉伯数字
        assertTrue(Regex("[\\u3041-\\u3096\\u30A1-\\u30FA]").containsMatchIn(u.textJa))
        assertFalse(Regex("[0-9０-９]").containsMatchIn(u.textJa))
        assertFalse(Regex("[0-9０-９]").containsMatchIn(u.textZh))
        assertEquals(u.textJa, u.text)
        var persisted = ProactiveStore.load(dir)
        assertEquals(1, persisted.state.eventCount)
        assertEquals(1, persisted.state.recentEvents.size)
        // 冷却内不触发
        assertNull(ProactiveController.maybeEvent("ja", clock + 60 * 60_000L))
        // 当天第二次（rng 命中）→ 触发；之后到达每日上限 2
        clock += 190 * 60_000L
        assertNotNull(ProactiveController.maybeEvent("ja", clock))
        clock += 190 * 60_000L
        assertNull(ProactiveController.maybeEvent("ja", clock))
        persisted = ProactiveStore.load(dir)
        assertEquals(2, persisted.state.eventCount)
        assertEquals(2, persisted.state.recentEvents.size)
        // 跨天：上限清零、可再次触发
        clock = local(2027, 3, 11, 12, 0)
        val nextDay = ProactiveController.maybeEvent("ja", clock)
        assertNotNull(nextDay)
        persisted = ProactiveStore.load(dir)
        assertEquals(1, persisted.state.eventCount)
        assertEquals("2027-03-11", persisted.state.eventDay)

        // 最近 5 个事件都被排除：连续触发到 recentEvents 只保留 5 个
        repeat(6) { i ->
            clock += 200 * 60_000L
            ProactiveController.setRandom { 0.0 }
            ProactiveController.maybeEvent("ja", clock)
        }
        persisted = ProactiveStore.load(dir)
        assertTrue(persisted.state.recentEvents.size <= 5)

        // 频率档位写回配置并生效
        assertTrue(ProactiveController.setEventFrequency("high"))
        val cfg = ProactiveController.getConfig()
        assertEquals("high", cfg.eventFrequency)
        assertEquals(30, cfg.eventIntervalMin)
        assertEquals(0.5, cfg.eventChance, 0.0)
        assertEquals(4, cfg.eventMaxPerDay)
        assertFalse(ProactiveController.setEventFrequency("ultra"))
        assertEquals("high", ProactiveController.getConfig().eventFrequency)

        // 关闭随机事件
        assertTrue(ProactiveController.setEventEnabled(false))
        assertNull(ProactiveController.maybeEvent("ja", clock + 300 * 60_000L))

        // 安静时段内事件同样不触发
        assertTrue(ProactiveController.setEventEnabled(true))
        assertNull(ProactiveController.maybeEvent("ja", local(2027, 3, 12, 23, 45)))
    }

    @Test
    fun controllerLlmInjectionFallsBackOnBadOutput() {
        freshController("ctrl-llm")
        val t = local(2027, 4, 1, 9, 0)
        // 合法的「日本語|||中文」→ source=llm
        ProactiveController.setLlmGenerator { "おはよう、いい朝だね。|||早上好，今天天气不错呢。" }
        val good = ProactiveController.greet(TRIGGER_FOREGROUND, "ja", t)
        assertNotNull(good)
        assertEquals(SOURCE_LLM, good!!.source)
        assertEquals("おはよう、いい朝だね。", good.textJa)
        assertEquals("早上好，今天天气不错呢。", good.textZh)

        // 不合规（日语含阿拉伯数字）→ 回落模板
        val noon = local(2027, 4, 1, 12, 0)
        ProactiveController.setLlmGenerator { "おはよう、12時だよ。|||中午好。" }
        val fallback = ProactiveController.greet(TRIGGER_FOREGROUND, "ja", noon)
        assertNotNull(fallback)
        assertEquals(SOURCE_TEMPLATE, fallback!!.source)
        // 注入抛异常也不影响问候
        val evening = local(2027, 4, 1, 18, 0)
        ProactiveController.setLlmGenerator { throw IllegalStateException("boom") }
        val safe = ProactiveController.greet(TRIGGER_FOREGROUND, "ja", evening)
        assertNotNull(safe)
        assertEquals(SOURCE_TEMPLATE, safe!!.source)
        ProactiveController.setLlmGenerator(null)
    }

    @Test
    fun controllerEightDayPruneAndBadJsonFallback() {
        val dir = freshController("ctrl-prune")
        val file = proactiveFile(dir)
        file.writeText("{not json", Charsets.UTF_8)
        // init 已在 freshController 里做过（读到坏 JSON → 默认值）；重新 init 也一样不崩
        ProactiveController.init(dir)
        assertTrue(ProactiveController.getConfig().greetingEnabled)
        val today = local(2027, 5, 10, 9, 0)
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", today))
        val saved = ProactiveStore.load(dir)
        assertNull(saved.error)
        assertEquals(1, saved.state.greeted.size)
        assertTrue(saved.state.greeted.containsKey("2027-05-10|morning"))

        // 构造 9 天前的旧记录 → 下一次 markGreeted 后只保留最近 8 天
        val st = saved.state
        st.greeted["2027-05-01|morning"] = 1
        st.greeted["2027-05-02|morning"] = 1
        st.greeted["2027-05-03|morning"] = 1
        assertNull(ProactiveStore.save(dir, saved.config, st))
        ProactiveController.init(dir)
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 5, 10, 12, 0)))
        val after = ProactiveStore.load(dir).state
        assertFalse(after.greeted.containsKey("2027-05-01|morning"))
        assertFalse(after.greeted.containsKey("2027-05-02|morning"))
        assertTrue(after.greeted.containsKey("2027-05-03|morning"))
        assertTrue(after.greeted.containsKey("2027-05-10|morning"))
        assertTrue(after.greeted.containsKey("2027-05-10|noon"))

        // 文件损坏后再次触发：按默认值正常问候 + 重写文件
        file.writeText("[]", Charsets.UTF_8)
        ProactiveController.init(dir)
        assertNotNull(ProactiveController.greet(TRIGGER_FOREGROUND, "ja", local(2027, 5, 10, 18, 0)))
        assertNull(ProactiveStore.load(dir).error)
    }

    @Test
    fun timerStartsAndStops() {
        freshController("ctrl-timer")
        assertFalse(ProactiveController.isTimerRunning())
        ProactiveController.startForegroundTimer({ "ja" }, { }, intervalMs = 60000L)
        assertTrue(ProactiveController.isTimerRunning())
        // 重复 start 幂等（先停旧的）
        ProactiveController.startForegroundTimer({ "ja" }, { }, intervalMs = 60000L)
        assertTrue(ProactiveController.isTimerRunning())
        ProactiveController.stopForegroundTimer()
        assertFalse(ProactiveController.isTimerRunning())
    }
}
