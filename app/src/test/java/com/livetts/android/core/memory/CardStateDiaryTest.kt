package com.livetts.android.core.memory

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.ZoneId

/**
 * 角色状态 / 每日日记 / 最近对话 / 落盘协调器的单测。
 * 对齐 docs/ASSISTANT_MEMORY.md §2.2、§2.3、§2.4、§3.1 的口径。
 */
class CardStateDiaryTest {

    @get:Rule
    val temp = TemporaryFolder()

    /** 本地时区某天中午 12 点的时间戳（正负偏移天数；避免跨日边界与夏令时误差）。 */
    private fun noon(daysAgo: Long): Long {
        val date = LocalDate.now().minusDays(daysAgo)
        return date.atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }

    private fun dayKey(daysAgo: Long): String = LocalDate.now().minusDays(daysAgo).toString()

    // ------------------------------------------------------------------
    // 角色状态
    // ------------------------------------------------------------------

    @Test
    fun recordTalk_affinityRules_firstTalkSameDayConsecutiveAndGap() {
        val dir = temp.newFolder("files")
        val today = noon(0)
        val first = CardState.recordTalk(dir, "c", "happy", noon(2))
        assertEquals(2, first.affinity)
        assertEquals(1, first.streakDays)
        assertEquals(1, first.talkCount)
        assertEquals(noon(2), first.firstTalkAt)
        assertEquals(noon(2), first.lastTalkAt)
        assertEquals(dayKey(2), first.lastTalkDate)
        assertEquals("happy", first.mood)

        // 同一天再聊：只 +1，streak 不变
        val second = CardState.recordTalk(dir, "c", "", noon(2) + 1000)
        assertEquals(3, second.affinity)
        assertEquals(1, second.streakDays)
        assertEquals(2, second.talkCount)
        assertEquals("happy", second.mood)
        assertEquals(noon(2), second.firstTalkAt)

        // 连续第 2 天：+2
        val third = CardState.recordTalk(dir, "c", "shy", noon(1))
        assertEquals(5, third.affinity)
        assertEquals(2, third.streakDays)
        assertEquals(3, third.talkCount)
        assertEquals("shy", third.mood)

        // 连续第 3 天：+3（首次 +2，再 +1）
        val fourth = CardState.recordTalk(dir, "c", "sad", today)
        assertEquals(8, fourth.affinity)
        assertEquals(3, fourth.streakDays)
        assertEquals(4, fourth.talkCount)

        // 间断两天后：streak 重置 1，只 +2
        val afterGap = CardState.recordTalk(dir, "c", "neutral", noon(-2))
        assertEquals(10, afterGap.affinity)
        assertEquals(1, afterGap.streakDays)
        assertEquals(5, afterGap.talkCount)
        assertEquals(dayKey(-2), afterGap.lastTalkDate)

        assertEquals(afterGap, CardState.load(dir, "c"))
    }

    @Test
    fun recordTalk_streakSevenBonusOnDaySeven_andAffinityCapAt100() {
        val dir = temp.newFolder("files")
        val deltas = ArrayList<Int>()
        var prev = 0
        for (d in 6 downTo 0) {
            val s = CardState.recordTalk(dir, "week", "happy", noon(d.toLong()))
            deltas.add(s.affinity - prev)
            prev = s.affinity
        }
        // 第 1 天 +2；第 2 天 +2；第 3 天起每日首聊 +3（+2 再 +1）；第 7 天起 +4
        assertEquals(listOf(2, 2, 3, 3, 3, 3, 4), deltas)
        val week = CardState.load(dir, "week")
        assertEquals(20, week.affinity)
        assertEquals(7, week.streakDays)
        assertEquals(7, week.talkCount)
        assertEquals(dayKey(6), CardState.dateKey(week.firstTalkAt))
        assertEquals(dayKey(0), week.lastTalkDate)

        // 上限 100，不对话不扣分
        var last = CardState.empty("cap")
        for (d in 60 downTo 0) {
            last = CardState.recordTalk(dir, "cap", "happy", noon(d.toLong()))
            assertTrue(last.affinity in 0..100)
        }
        assertEquals(100, last.affinity)
        assertEquals(61, last.talkCount)
        assertEquals(100, CardState.load(dir, "cap").affinity)
    }

    @Test
    fun state_jsonRoundTripMatchesDocumentedFields() {
        val dir = temp.newFolder("files")
        val data = CardStateData(
            cardId = "hk416",
            mood = "shy",
            affinity = 13,
            lastTalkAt = 1797300000000L,
            talkCount = 6,
            firstTalkAt = 1797213600000L,
            lastTalkDate = "2026-12-15",
            streakDays = 2,
            updatedAt = 1797300000000L,
        )
        assertTrue(CardState.save(dir, "hk416", data))
        val file = File(dir, "cards/hk416/state.json")
        val root = JSONObject(file.readText(Charsets.UTF_8))
        assertEquals(1, root.getInt("version"))
        assertEquals("hk416", root.getString("cardId"))
        assertEquals("shy", root.getString("mood"))
        assertEquals(13, root.getInt("affinity"))
        assertEquals(1797300000000L, root.getLong("lastTalkAt"))
        assertEquals(6, root.getInt("talkCount"))
        assertEquals(1797213600000L, root.getLong("firstTalkAt"))
        assertEquals("2026-12-15", root.getString("lastTalkDate"))
        assertEquals(2, root.getInt("streakDays"))
        assertEquals(1797300000000L, root.getLong("updatedAt"))
        assertEquals(data, CardState.load(dir, "hk416"))
    }

    @Test
    fun state_saveClampsAffinityAndFallsBackInvalidMood() {
        val dir = temp.newFolder("files")
        CardState.save(dir, "c", CardStateData(cardId = "c", mood = "ecstatic", affinity = 999))
        val loaded = CardState.load(dir, "c")
        assertEquals("neutral", loaded.mood)
        assertEquals(100, loaded.affinity)
        CardState.save(dir, "c", CardStateData(cardId = "c", mood = "happy", affinity = -5))
        assertEquals(0, CardState.load(dir, "c").affinity)
    }

    @Test
    fun observeMood_onlyWritesWhenMoodChanges() {
        val dir = temp.newFolder("files")
        val t = noon(0)
        val first = CardState.observeMood(dir, "c", "happy", t)
        assertEquals("happy", first.mood)
        assertEquals(t, first.updatedAt)
        assertEquals(0, first.talkCount)
        assertEquals(0, first.affinity)
        // 同一 mood 不重复写盘（updatedAt 不变）
        val same = CardState.observeMood(dir, "c", "happy", t + 5000)
        assertEquals(t, same.updatedAt)
        // 非法 mood 忽略
        val invalid = CardState.observeMood(dir, "c", "furious", t + 6000)
        assertEquals("happy", invalid.mood)
        assertEquals(t, invalid.updatedAt)
        // 变化才写
        val sad = CardState.observeMood(dir, "c", "sad", t + 7000)
        assertEquals("sad", sad.mood)
        assertEquals(t + 7000, sad.updatedAt)
        // 之后的对话不改 mood 时保持
        assertEquals("sad", CardState.load(dir, "c").mood)
    }

    @Test
    fun state_labelsBoundaries_andDaysKnown() {
        assertEquals("开心", CardState.moodLabel("happy"))
        assertEquals("害羞", CardState.moodLabel("shy"))
        assertEquals("有点生气", CardState.moodLabel("angry"))
        assertEquals("有点低落", CardState.moodLabel("sad"))
        assertEquals("平静", CardState.moodLabel("neutral"))
        assertEquals("平静", CardState.moodLabel("unknown"))
        assertEquals("初识", CardState.affinityLabel(0))
        assertEquals("初识", CardState.affinityLabel(9))
        assertEquals("熟悉", CardState.affinityLabel(10))
        assertEquals("熟悉", CardState.affinityLabel(29))
        assertEquals("亲近", CardState.affinityLabel(30))
        assertEquals("信赖", CardState.affinityLabel(55))
        assertEquals("挚友", CardState.affinityLabel(80))
        assertEquals("挚友", CardState.affinityLabel(100))
        assertEquals("她最近：开心 · 亲近 34", CardState.badgeText(CardStateData(cardId = "c", mood = "happy", affinity = 34)))
        assertEquals(0, CardState.daysKnown(CardState.empty("c")))
    }

    @Test
    fun state_daysKnownCountsLocalCalendarDays() {
        val dir = temp.newFolder("files")
        val s = CardState.recordTalk(dir, "c", "happy", noon(3))
        assertEquals(4, CardState.daysKnown(s, noon(0)))
        assertEquals(1, CardState.daysKnown(s, noon(3)))
    }

    @Test
    fun moodDetector_matchesHarmonyOrderAndVocabulary() {
        assertEquals("angry", MoodDetector.moodOf("ふん、遅いわ。"))
        assertEquals("angry", MoodDetector.moodOf("ばか"))
        assertEquals("shy", MoodDetector.moodOf("えっ、なに？"))
        assertEquals("shy", MoodDetector.moodOf("恥ずかしい…！"))
        assertEquals("happy", MoodDetector.moodOf("ありがとう"))
        assertEquals("happy", MoodDetector.moodOf("やった"))
        assertEquals("sad", MoodDetector.moodOf("ごめんね"))
        assertEquals("sad", MoodDetector.moodOf("残念"))
        assertEquals("neutral", MoodDetector.moodOf("おはよう"))
        assertEquals("neutral", MoodDetector.moodOf(null))
    }

    // ------------------------------------------------------------------
    // 每日日记
    // ------------------------------------------------------------------

    @Test
    fun diary_addTurn_createsToday_updatesTalkCount_andKeepsLatestThreePoints() {
        val dir = temp.newFolder("files")
        val t = noon(0)
        val first = Diary.addTurn(dir, "c", "今天去公园散步", t)
        val today = first.days.single()
        assertEquals(dayKey(0), today.date)
        assertEquals(listOf("今天去公园散步"), today.points)
        assertEquals(1, today.talkCount)
        assertEquals(t, today.createdAt)
        assertEquals(t, today.updatedAt)

        Diary.addTurn(dir, "c", "明天要考试", t + 1000)
        Diary.addTurn(dir, "c", "晚上和朋友吃了火锅", t + 2000)
        val three = Diary.load(dir, "c").days.single().points
        assertEquals(listOf("今天去公园散步", "明天要考试", "晚上和朋友吃了火锅"), three)

        // 第 4 条：丢最旧，保留最近 3 条；talkCount 仍统计全天
        Diary.addTurn(dir, "c", "睡前听了会儿歌", t + 3000)
        val afterFourth = Diary.load(dir, "c").days.single()
        assertEquals(listOf("明天要考试", "晚上和朋友吃了火锅", "睡前听了会儿歌"), afterFourth.points)
        assertEquals(4, afterFourth.talkCount)
        assertEquals(t + 3000, afterFourth.updatedAt)
        assertEquals(t, afterFourth.createdAt)

        // 重复要点：不新增要点，但轮数 +1
        Diary.addTurn(dir, "c", "睡前听了会儿歌", t + 4000)
        val afterDup = Diary.load(dir, "c").days.single()
        assertEquals(3, afterDup.points.size)
        assertEquals(5, afterDup.talkCount)

        val file = File(dir, "cards/c/diary.json")
        val root = JSONObject(file.readText(Charsets.UTF_8))
        assertEquals(1, root.getInt("version"))
        assertEquals("c", root.getString("cardId"))
        val day = root.getJSONArray("days").getJSONObject(0)
        assertEquals(dayKey(0), day.getString("date"))
        assertEquals(5, day.getInt("talkCount"))
        assertEquals(3, day.getJSONArray("points").length())
        assertEquals(t, day.getLong("createdAt"))
        assertEquals(t + 4000, day.getLong("updatedAt"))
    }

    @Test
    fun diary_emptyTextIgnored_greetingUsesFallback_noFileWithoutTalk() {
        val dir = temp.newFolder("files")
        val t = noon(0)
        assertTrue(Diary.addTurn(dir, "c", "", t).days.isEmpty())
        assertTrue(Diary.addTurn(dir, "c", "   \n\t ", t).days.isEmpty())
        assertTrue(Diary.addTurn(dir, "c", null, t).days.isEmpty())
        assertFalse(File(dir, "cards/c/diary.json").exists())

        val greeting = Diary.addTurn(dir, "c", "你好", t)
        assertEquals(listOf(Diary.FALLBACK_POINT), greeting.days.single().points)
        Diary.addTurn(dir, "c", "晚安！", t + 1000)
        val day = Diary.load(dir, "c").days.single()
        assertEquals(listOf("随口聊了几句"), day.points)
        assertEquals(2, day.talkCount)
    }

    @Test
    fun diary_pointOf_trimsInterjectionsPunctuationAndClampsTo40() {
        assertEquals("今天好累", Diary.pointOf("今天好累！"))
        assertEquals("今天吃了火锅", Diary.pointOf("那个，今天吃了火锅！ "))
        assertEquals("", Diary.pointOf("你好"))
        assertEquals("", Diary.pointOf("晚安！"))
        assertEquals("", Diary.pointOf("嗯"))
        assertEquals("", Diary.pointOf(""))
        val long = Diary.pointOf("字".repeat(80))
        assertEquals(Diary.MAX_POINT_CHARS, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun diary_keeps14DaysOnDisk_andRecentShows7NewestFirst() {
        val dir = temp.newFolder("files")
        for (d in 15 downTo 0) {
            Diary.addTurn(dir, "c", "第${d}天聊了聊天", noon(d.toLong()))
        }
        val data = Diary.load(dir, "c")
        assertEquals(Diary.MAX_DAYS, data.days.size)
        assertEquals(dayKey(13), data.days.first().date)
        assertEquals(dayKey(0), data.days.last().date)
        assertTrue(data.days.map { it.date } == data.days.map { it.date }.sorted())

        val recent = Diary.recent(dir, "c")
        assertEquals(Diary.RECENT_DAYS, recent.size)
        assertEquals(dayKey(0), recent.first().date)
        assertEquals(dayKey(6), recent.last().date)
        assertEquals(Diary.MAX_DAYS, Diary.recent(dir, "c", 20).size)
        assertEquals(2, Diary.recent(dir, "c", 2).size)
        // 只读不建文件：另一张卡没有日记
        assertTrue(Diary.recent(dir, "other").isEmpty())
        assertFalse(File(dir, "cards/other").exists())
    }

    @Test
    fun diary_loadSanitizesPointsDuplicatesInvalidDatesAndExtraDays() {
        val dir = temp.newFolder("files")
        val cardDir = File(dir, "cards/c").apply { mkdirs() }
        val days = JSONArray()
        val longPoint = "长".repeat(80)
        days.put(
            JSONObject()
                .put("date", "2026-12-10")
                .put("points", JSONArray(listOf(longPoint, "长".repeat(39) + "…", "同一条", "同一条", "第四条", 123)))
                .put("talkCount", 9)
                .put("createdAt", 100)
                .put("updatedAt", 200),
        )
        // 重复日期只认第一条
        days.put(JSONObject().put("date", "2026-12-10").put("points", JSONArray(listOf("重复日期"))).put("talkCount", 1))
        days.put(JSONObject().put("date", "not-a-date").put("points", JSONArray(listOf("坏日期"))))
        for (i in 1..15) {
            days.put(
                JSONObject()
                    .put("date", "2026-11-${(i + 9).toString().padStart(2, '0')}")
                    .put("points", JSONArray(listOf("第${i}天")))
                    .put("talkCount", i),
            )
        }
        File(cardDir, "diary.json").writeText(
            JSONObject().put("version", 1).put("cardId", "c").put("days", days).toString(),
            Charsets.UTF_8,
        )
        val data = Diary.load(dir, "c")
        assertEquals(Diary.MAX_DAYS, data.days.size)
        // 最新 14 天里保留 2026-12-10，坏日期被丢弃
        val dec10 = data.days.first { it.date == "2026-12-10" }
        assertEquals(3, dec10.points.size)
        assertTrue(dec10.points.all { it.length <= Diary.MAX_POINT_CHARS })
        assertTrue(dec10.points.none { it == "123" })
        assertEquals(9, dec10.talkCount)
        assertTrue(data.days.none { it.date == "not-a-date" })
        assertTrue(data.days.map { it.date } == data.days.map { it.date }.sorted())
    }

    @Test
    fun diary_clearRemovesFileOnlyForThatCard() {
        val dir = temp.newFolder("files")
        Diary.addTurn(dir, "a", "今天很开心", noon(0))
        Diary.addTurn(dir, "b", "今天很累", noon(0))
        Diary.clear(dir, "a")
        assertFalse(File(dir, "cards/a/diary.json").exists())
        assertTrue(Diary.load(dir, "a").days.isEmpty())
        assertEquals(1, Diary.load(dir, "b").days.size)
    }

    // ------------------------------------------------------------------
    // 最近对话
    // ------------------------------------------------------------------

    @Test
    fun history_appendKeepsLast20Turns_clampsSides_andIgnoresEmptyUser() {
        val dir = temp.newFolder("files")
        for (i in 1..25) CardHistory.append(dir, "c", "用户$i", "助手$i", 1000L + i)
        val loaded = CardHistory.load(dir, "c")
        assertEquals(CardHistory.MAX_TURNS, loaded.turns.size)
        assertEquals("用户6", loaded.turns.first().user)
        assertEquals("用户25", loaded.turns.last().user)
        assertEquals(1025L, loaded.updatedAt)

        val before = File(dir, "cards/c/history.json").readText(Charsets.UTF_8)
        CardHistory.append(dir, "c", "   ", "助手", 9999L)
        assertEquals(before, File(dir, "cards/c/history.json").readText(Charsets.UTF_8))

        val longTurn = CardHistory.append(dir, "c", "u".repeat(300), "a".repeat(300), 2000L).turns.last()
        assertEquals(CardHistory.MAX_TURN_CHARS, longTurn.user.length)
        assertEquals(CardHistory.MAX_TURN_CHARS, longTurn.assistant.length)
        assertTrue(longTurn.user.endsWith("…"))
        assertEquals(2000L, longTurn.at)
        val root = JSONObject(File(dir, "cards/c/history.json").readText(Charsets.UTF_8))
        assertEquals("c", root.getString("cardId"))
        assertEquals(20, root.getJSONArray("turns").length())
        val first = root.getJSONArray("turns").getJSONObject(0)
        assertEquals(setOf("user", "assistant", "at"), first.keys().asSequence().toSet())
    }

    @Test
    fun history_promptBlock_lastTwoTurnsSixteenCharsEach_andMax90() {
        val data = CardHistoryData(
            cardId = "c",
            turns = listOf(
                ChatTurn("第一轮", "回一", 1),
                ChatTurn("第二轮", "回二", 2),
                ChatTurn("第三轮", "回三", 3),
            ),
        )
        val header = CardHistory.PROMPT_HEADER
        assertEquals(
            "$header\n用户：第二轮 → 她：回二\n用户：第三轮 → 她：回三",
            CardHistory.promptBlockOf(data),
        )
        assertEquals("", CardHistory.promptBlockOf(CardHistoryData(cardId = "c")))
        assertEquals("", CardHistory.promptBlockOf(null))

        // 每侧 30 字 → 截到 16 字；两轮合计 94 > 90，只保留最近一轮
        val longData = CardHistoryData(
            cardId = "c",
            turns = listOf(
                ChatTurn("a".repeat(30), "b".repeat(30), 1),
                ChatTurn("a".repeat(30), "b".repeat(30), 2),
            ),
        )
        val block = CardHistory.promptBlockOf(longData)
        val line = "用户：" + "a".repeat(15) + "… → 她：" + "b".repeat(15) + "…"
        assertEquals("$header\n$line", block)
        assertTrue(block.length <= CardHistory.MAX_PROMPT_CHARS)
        assertEquals(2, block.split("\n").size)

        // 助手为空时省略「→ 她」
        val noAssistant = CardHistoryData(cardId = "c", turns = listOf(ChatTurn("只有用户", "", 1)))
        assertEquals("$header\n用户：只有用户", CardHistory.promptBlockOf(noAssistant))
    }

    @Test
    fun history_clearKeepsMemoryAndOtherCards() {
        val dir = temp.newFolder("files")
        CardHistory.append(dir, "a", "你好", "你好呀", 1L)
        CardHistory.append(dir, "b", "第二张卡的悄悄话", "嗯", 1L)
        MemoryStore.rememberTurn(dir, "a", "我喜欢猫", 1L)
        CardHistory.clear(dir, "a")
        assertTrue(CardHistory.load(dir, "a").turns.isEmpty())
        assertEquals(1, MemoryStore.load(dir, "a").facts.size)
        assertEquals(1, CardHistory.load(dir, "b").turns.size)
    }

    // ------------------------------------------------------------------
    // 落盘协调器 / 多角色隔离
    // ------------------------------------------------------------------

    @Test
    fun recordTurn_writesHistoryMemoryDiaryStateForCompletedTurn() {
        val dir = temp.newFolder("files")
        val now = noon(0)
        val user = "我叫小林。我喜欢猫。我的考试是下周三"
        val ok = MemoryRecorder.recordTurn(dir, "hk416", user, "ふん、覚えたわ。", "哼，记住了。", now)
        assertTrue(ok)

        val memory = MemoryStore.load(dir, "hk416")
        assertEquals(setOf("name:小林", "like:猫", "date:考试:下周三"), memory.facts.map { it.key }.toSet())
        assertTrue(memory.summary.startsWith("最近聊过："))

        val diary = Diary.load(dir, "hk416").days.single()
        assertEquals(dayKey(0), diary.date)
        assertEquals(1, diary.talkCount)
        assertEquals(1, diary.points.size)
        assertEquals(user, diary.points.single())

        val state = CardState.load(dir, "hk416")
        assertEquals(1, state.talkCount)
        assertEquals(2, state.affinity)
        assertEquals("angry", state.mood)
        assertEquals(now, state.lastTalkAt)
        assertEquals(now, state.firstTalkAt)

        val history = CardHistory.load(dir, "hk416")
        assertEquals(listOf(ChatTurn(user, "哼，记住了。", now)), history.turns)
    }

    @Test
    fun recordTurn_fallsBackToJpForHistory_andHandlesInvalidInputWithoutWriting() {
        val dir = temp.newFolder("files")
        assertTrue(MemoryRecorder.recordTurn(dir, "c", "我喜欢猫", "にゃん", ""))
        assertEquals("にゃん", CardHistory.load(dir, "c").turns.single().assistant)
        assertEquals("neutral", CardState.load(dir, "c").mood)

        assertFalse(MemoryRecorder.recordTurn(dir, "c", "   ", "x", "y"))
        assertFalse(MemoryRecorder.recordTurn(dir, "../bad", "我喜欢猫", "x", "y"))
        assertEquals(1, CardHistory.load(dir, "c").turns.size)

        // 文件系统不可写时只降级、不抛异常
        val blocker = temp.newFile("not-a-directory")
        MemoryRecorder.recordTurn(blocker, "c", "我喜欢猫", "x", "y")
        assertEquals(emptyList<MemoryFact>(), MemoryStore.load(blocker, "c").facts)
    }

    @Test
    fun observeMood_doesNotCountAsTalk_orWriteMemoryDiaryHistory() {
        val dir = temp.newFolder("files")
        assertTrue(MemoryRecorder.observeMood(dir, "c", "ふん、遅いわ。", noon(0)))
        val state = CardState.load(dir, "c")
        assertEquals("angry", state.mood)
        assertEquals(0, state.talkCount)
        assertEquals(0, state.affinity)
        assertEquals(0L, state.lastTalkAt)
        assertFalse(File(dir, "cards/c/memory.json").exists())
        assertFalse(File(dir, "cards/c/diary.json").exists())
        assertFalse(File(dir, "cards/c/history.json").exists())
    }

    @Test
    fun multiRole_dataAcrossFourStoresIsIsolated_andClearKeepsDiaryAndState() {
        val dir = temp.newFolder("files")
        val now = noon(0)
        assertTrue(MemoryRecorder.recordTurn(dir, "a", "我叫小林。我喜欢猫。", "ふん", "哼", now))
        assertTrue(MemoryRecorder.recordTurn(dir, "b", "我叫阿明。我喜欢狗。", "ありがとう", "谢谢", now))

        // prompt 只含本卡的事实与最近对话
        val (memA, hisA) = MemoryPrompt.blocksOf(dir, "a")
        val (memB, hisB) = MemoryPrompt.blocksOf(dir, "b")
        assertTrue(memA.contains("小林") && memA.contains("猫"))
        assertFalse(memA.contains("阿明") || memA.contains("狗"))
        assertTrue(hisA.contains("我叫小林"))
        assertFalse(hisA.contains("阿明"))
        assertTrue(memB.contains("阿明") && memB.contains("狗"))
        assertFalse(memB.contains("小林") || memB.contains("猫"))
        assertTrue(hisB.contains("我叫阿明"))
        assertFalse(hisB.contains("小林"))

        // 状态与日记也各自独立
        assertEquals("angry", CardState.load(dir, "a").mood)
        assertEquals("happy", CardState.load(dir, "b").mood)
        assertEquals(2, CardState.load(dir, "a").affinity)
        assertEquals(2, CardState.load(dir, "b").affinity)
        assertTrue(Diary.load(dir, "a").days.single().points.first().contains("小林"))
        assertTrue(Diary.load(dir, "b").days.single().points.first().contains("阿明"))

        // UI「清空记忆」= 删 memory.json + history.json；日记与状态保留；另一张卡不受影响
        MemoryStore.clear(dir, "a")
        CardHistory.clear(dir, "a")
        assertEquals("", MemoryStore.promptBlock(dir, "a"))
        assertTrue(CardHistory.load(dir, "a").turns.isEmpty())
        assertEquals(1, Diary.load(dir, "a").days.size)
        assertEquals(2, CardState.load(dir, "a").affinity)
        assertEquals(2, MemoryStore.load(dir, "b").facts.size)
        assertEquals(1, CardHistory.load(dir, "b").turns.size)

        // 迟到的写入（回复途中已切卡）也只写回发起卡
        MemoryRecorder.recordTurn(dir, "b", "我习惯早睡", "おやすみ", "晚安", now + 1000)
        assertTrue(MemoryStore.load(dir, "b").facts.any { it.key == "habit:习惯早睡" })
        assertFalse(MemoryStore.load(dir, "a").facts.any { it.key == "habit:习惯早睡" })
        assertTrue(CardHistory.load(dir, "a").turns.isEmpty())
    }
}
