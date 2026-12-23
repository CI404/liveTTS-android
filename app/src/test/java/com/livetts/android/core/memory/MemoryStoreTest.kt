package com.livetts.android.core.memory

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 存储层 / 规则抽取 / 摘要 / 注入段 / 可选 LLM 钩子的单测。
 * 对齐 docs/ASSISTANT_MEMORY.md §2.1、§3、§4.1 与 §5 的隔离要求。
 */
class MemoryStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private var counter = 0L
    private fun nextNow(): Long = 1_800_000_000_000L + (++counter) * 1000L

    private fun factsOf(text: String): List<MemoryFact> = MemoryStore.extractCandidates(text, "rule", nextNow())

    private fun fact(kind: String, payload: String, text: String, at: Long = 100L, id: String = "f_$kind:${payload}"): MemoryFact =
        MemoryFact(id, kind, text, "$kind:$payload", "rule", at, at)

    // ------------------------------------------------------------------
    // 存储往返 / 损坏降级 / 路径穿越
    // ------------------------------------------------------------------

    @Test
    fun rememberTurn_writesDocumentedJsonUnderCardDir() {
        val dir = temp.newFolder("files")
        val now = 1_797_300_000_000L
        val data = MemoryStore.rememberTurn(dir, "hk416", "我叫小林。我喜欢猫。", now)

        val file = File(dir, "cards/hk416/memory.json")
        assertTrue("应写到 filesDir/cards/<id>/memory.json", file.isFile)
        val root = JSONObject(file.readText(Charsets.UTF_8))
        assertEquals(1, root.getInt("version"))
        assertEquals("hk416", root.getString("cardId"))
        assertEquals(now, root.getLong("updatedAt"))
        val facts = root.getJSONArray("facts")
        assertEquals(2, facts.length())
        val f = facts.getJSONObject(0)
        assertEquals("f_", f.getString("id").take(2))
        assertEquals("name", f.getString("kind"))
        assertEquals("用户叫小林", f.getString("text"))
        assertEquals("name:小林", f.getString("key"))
        assertEquals("rule", f.getString("source"))
        assertEquals(now, f.getLong("createdAt"))
        assertEquals(now, f.getLong("updatedAt"))
        val summary = root.getString("summary")
        assertTrue(summary.startsWith(MemoryStore.SUMMARY_PREFIX))

        assertEquals(data, MemoryStore.load(dir, "hk416"))
        assertTrue(File(dir, "cards/hk416/memory.json.tmp").let { !it.exists() })
    }

    @Test
    fun missingFile_degradesToEmpty_andDoesNotCreateAnything() {
        val dir = temp.newFolder("files")
        val data = MemoryStore.load(dir, "nobody")
        assertEquals(MemoryData(cardId = "nobody"), data)
        assertEquals("", MemoryStore.promptBlock(dir, "nobody"))
        assertEquals("", CardHistory.promptBlock(dir, "nobody"))
        assertEquals(emptyList<DiaryDay>(), Diary.recent(dir, "nobody"))
        assertEquals(CardStateData(cardId = "nobody"), CardState.load(dir, "nobody"))
        assertFalse("只读不应建文件", File(dir, "cards/nobody/memory.json").exists())
        assertFalse(File(dir, "cards/nobody").exists())
    }

    @Test
    fun corruptJson_degradesToEmpty_forAllFourStores() {
        val dir = temp.newFolder("files")
        val cardDir = File(dir, "cards/bad").apply { mkdirs() }
        for (name in listOf("memory.json", "state.json", "diary.json", "history.json")) {
            File(cardDir, name).writeText("{ this is not json ]", Charsets.UTF_8)
        }
        assertEquals(emptyList<MemoryFact>(), MemoryStore.load(dir, "bad").facts)
        assertEquals("", MemoryStore.load(dir, "bad").summary)
        assertEquals(CardStateData(cardId = "bad"), CardState.load(dir, "bad"))
        assertEquals(emptyList<DiaryDay>(), Diary.load(dir, "bad").days)
        assertEquals(emptyList<ChatTurn>(), CardHistory.load(dir, "bad").turns)
        // 再写一次应覆盖成合法 JSON
        MemoryStore.rememberTurn(dir, "bad", "我喜欢猫", 1000L)
        assertEquals("用户喜欢猫", MemoryStore.load(dir, "bad").facts.single().text)
    }

    @Test
    fun wrongFieldTypes_areIgnoredInsteadOfThrowing() {
        val dir = temp.newFolder("files")
        val cardDir = File(dir, "cards/odd").apply { mkdirs() }
        File(cardDir, "memory.json").writeText(
            """{"version":"x","facts":[null,{"text":""},{"text":"用户喜欢猫","kind":"weird","createdAt":"y","updatedAt":12.5},
               "nope",{"text":"用户叫小林","kind":"name"}],"summary":123,"updatedAt":"bad"}""",
            Charsets.UTF_8,
        )
        val mem = MemoryStore.load(dir, "odd")
        assertEquals(2, mem.facts.size)
        assertEquals("other", mem.facts[0].kind)
        assertEquals(0L, mem.facts[0].createdAt)
        assertEquals(12L, mem.facts[0].updatedAt)
        assertEquals("name", mem.facts[1].kind)
        assertEquals("", mem.summary)
        assertEquals(0L, mem.updatedAt)

        File(cardDir, "state.json").writeText(
            """{"mood":"ecstatic","affinity":999,"talkCount":-3,"streakDays":2.9,"lastTalkDate":"nope"}""",
            Charsets.UTF_8,
        )
        val st = CardState.load(dir, "odd")
        assertEquals("neutral", st.mood)
        assertEquals(100, st.affinity)
        assertEquals(0, st.talkCount)
        assertEquals(2, st.streakDays)
        assertEquals("", st.lastTalkDate)
    }

    @Test
    fun limitsFromDocument_areEnforcedOnLoad() {
        val dir = temp.newFolder("files")
        val cardDir = File(dir, "cards/limits").apply { mkdirs() }
        val longText = "用户喜欢" + "长".repeat(100)
        val facts = (1..45).joinToString(",") { i ->
            """{"id":"f$i","kind":"like","text":"$longText","key":"like:$i","source":"rule","createdAt":$i,"updatedAt":$i}"""
        }
        File(cardDir, "memory.json").writeText(
            """{"version":1,"cardId":"limits","facts":[$facts],"summary":"最近聊过：${"话".repeat(200)}","updatedAt":1}""",
            Charsets.UTF_8,
        )
        val mem = MemoryStore.load(dir, "limits")
        assertEquals(40, mem.facts.size)
        assertTrue(mem.facts.all { it.text.length <= MemoryStore.MAX_FACT_CHARS })
        assertTrue(mem.summary.length <= MemoryStore.MAX_SUMMARY_CHARS)
        assertTrue(mem.summary.startsWith("最近聊过："))
        val block = MemoryStore.promptBlock(dir, "limits")
        assertTrue(block.length <= MemoryStore.MAX_PROMPT_CHARS)
        assertTrue(MemoryStore.estimateTokens(block) <= MemoryStore.MAX_PROMPT_TOKENS)
    }

    @Test
    fun pathTraversalIds_areRejected() {
        val dir = temp.newFolder("files")
        for (bad in listOf("", "  ", ".", "..", "a/b", "a\\b", "../x", "x..y", "a".repeat(81))) {
            assertNull(MemoryStore.pathOf(dir, bad))
            assertEquals("", MemoryStore.sanitizeCardId(bad))
            MemoryStore.rememberTurn(dir, bad, "我喜欢猫", 1L)
            assertEquals(emptyList<MemoryFact>(), MemoryStore.load(dir, bad).facts)
            assertFalse(MemoryStore.save(dir, bad, MemoryData(cardId = bad)))
            assertEquals(CardStateData(cardId = ""), CardState.recordTalk(dir, bad, "happy", 1L))
            assertEquals(0, Diary.addTurn(dir, bad, "我喜欢猫", 1L).days.size)
        }
        assertFalse(File(dir, "cards").exists())
    }

    // ------------------------------------------------------------------
    // 规则抽取：覆盖每一种 kind
    // ------------------------------------------------------------------

    @Test
    fun nameRules_coverChineseEnglishCallMeAndWoShi() {
        assertEquals(listOf("用户叫小林"), factsOf("我叫小林").map { it.text })
        assertEquals(listOf("用户叫阿明"), factsOf("我的名字是阿明").map { it.text })
        assertEquals(listOf("用户叫小明"), factsOf("你可以叫我小明").map { it.text })
        assertEquals(listOf("用户叫Alex"), factsOf("my name is Alex").map { it.text })
        assertEquals(listOf("用户叫Alex"), factsOf("call me Alex").map { it.text })
        assertEquals(listOf("用户叫小明"), factsOf("我是小明").map { it.text })
        val f = factsOf("我叫小林").single()
        assertEquals("name", f.kind)
        assertEquals("name:小林", f.key)
        assertTrue(f.id.startsWith("f_"))
        assertEquals("rule", f.source)
    }

    @Test
    fun woShiRule_rejectsRolesAndDescriptions() {
        assertTrue(factsOf("我是学生").isEmpty())
        assertTrue(factsOf("我是程序员").isEmpty())
        assertTrue(factsOf("我是真的喜欢你").isEmpty())
        assertTrue(factsOf("我是北京人").isEmpty())
        assertTrue(factsOf("我是来玩的").isEmpty())
        // 正常名字仍然要识别
        assertEquals(listOf("用户叫阿明"), factsOf("我是阿明").map { it.text })
    }

    @Test
    fun likeRules_coverChineseAndEnglish() {
        assertEquals(listOf("用户喜欢猫"), factsOf("我喜欢猫").map { it.text })
        val hotpot = factsOf("我最喜欢吃火锅").single()
        assertEquals("like", hotpot.kind)
        assertEquals("用户喜欢火锅", hotpot.text)
        assertEquals("like:火锅", hotpot.key)
        assertEquals(listOf("用户喜欢苹果"), factsOf("我爱吃苹果").map { it.text })
        assertEquals(listOf("用户喜欢甜点"), factsOf("我还喜欢吃甜点").map { it.text })
        val cats = factsOf("i like cats").single()
        assertEquals("like", cats.kind)
        assertEquals("用户喜欢cats", cats.text)
        assertEquals("like:cats", cats.key)
        assertEquals(listOf("用户喜欢coffee"), factsOf("I really love coffee").map { it.text })
    }

    @Test
    fun dislikeRules_coverChineseAndEnglish_andBeatLikeRule() {
        val rain = factsOf("我讨厌下雨").single()
        assertEquals("dislike", rain.kind)
        assertEquals("用户不喜欢下雨", rain.text)
        assertEquals("dislike:下雨", rain.key)
        val cilantro = factsOf("我不喜欢吃香菜").single()
        assertEquals("dislike", cilantro.kind)
        assertEquals("用户不喜欢香菜", cilantro.text)
        assertEquals("dislike:香菜", cilantro.key)
        val en = factsOf("i do not like rain").single()
        assertEquals("dislike", en.kind)
        assertEquals("用户不喜欢rain", en.text)
        assertTrue(factsOf("i don't like rain").single().key == "dislike:rain")
    }

    @Test
    fun birthdayRules_normalizeDates() {
        val may = factsOf("我的生日是5月1日").single()
        assertEquals("birthday", may.kind)
        assertEquals("用户生日是5月1日", may.text)
        assertEquals("birthday:5月1日", may.key)
        val full = factsOf("我的生日是2001-05-01").single()
        assertEquals("birthday", full.kind)
        assertEquals("用户生日是2001年5月1日", full.text)
        assertEquals("birthday:2001年5月1日", full.key)
        assertEquals("6月18日", MemoryStore.extractDateToken("我的生日是6月18号"))
        assertEquals("", MemoryStore.extractDateToken("今天天气不错"))
        assertEquals("", MemoryStore.extractDateToken("我买了5-1-1的东西"))
    }

    @Test
    fun dateRules_coverImportantDaysAndRelativeDates() {
        val anniv = factsOf("我的结婚纪念日是5月20日").single()
        assertEquals("date", anniv.kind)
        assertEquals("用户的结婚纪念日是5月20日", anniv.text)
        assertEquals("date:结婚纪念日:5月20日", anniv.key)
        val exam = factsOf("我的考试是下周三").single()
        assertEquals("date", exam.kind)
        assertEquals("用户的考试是下周三", exam.text)
        assertEquals("date:考试:下周三", exam.key)
        val interview = factsOf("我的面试在2001年5月1日").single()
        assertEquals("date", interview.kind)
        assertEquals("用户的面试是2001年5月1日", interview.text)
    }

    @Test
    fun habitRules_coverHabitualPreferences() {
        val sleep = factsOf("我习惯早睡").single()
        assertEquals("habit", sleep.kind)
        assertEquals("用户习惯早睡", sleep.text)
        assertEquals("habit:习惯早睡", sleep.key)
        val night = factsOf("我经常熬夜").single()
        assertEquals("habit", night.kind)
        assertEquals("用户经常熬夜", night.text)
        assertEquals("habit:经常熬夜", night.key)
        assertEquals(listOf("用户偏爱猫"), factsOf("我偏爱猫").map { it.text })
    }

    @Test
    fun multipleFactsInOneSentence_areAllExtracted() {
        val facts = factsOf("我叫小林，我喜欢猫，我的生日是5月1日，我习惯早睡")
        assertEquals(
            listOf("name:小林", "birthday:5月1日", "like:猫", "habit:习惯早睡"),
            facts.map { it.key },
        )
    }

    @Test
    fun noiseGreetingsQuestionsAndSensitiveInfo_areFiltered() {
        for (noise in listOf("你好", "晚安！", "谢谢", "我喜欢你", "我喜欢什么", "我喜欢猫吗", "我讨厌你", "嗯嗯", "")) {
            assertTrue("不应抽出事实：$noise -> ${factsOf(noise)}", factsOf(noise).isEmpty())
        }
        assertTrue(factsOf("我喜欢银行卡").isEmpty())
        assertTrue(factsOf("我习惯把密码记在本子上").isEmpty())
        assertTrue(factsOf("我的手机号是13800000000").isEmpty())
        assertTrue(factsOf("我的身份证号是1234567890").isEmpty())
        assertTrue(factsOf("我的验证码是1234").isEmpty())
        // 敏感词只在对应事实里过滤，不能误伤同句里正常的事实
        assertEquals(listOf("like:猫"), factsOf("我喜欢猫，我的密码是123456").map { it.key })
    }

    @Test
    fun extraction_clampsPayloadAndOnlyReadsFirst400Chars() {
        val long = factsOf("我喜欢" + "蛋".repeat(40)).single()
        assertEquals(24, long.key.removePrefix("like:").length)
        assertTrue(long.text.length <= MemoryStore.MAX_FACT_CHARS)
        // 超过 400 字的后半句不处理（防止超长输入拖慢落盘线程）
        val input = "啊".repeat(401) + "。我喜欢猫"
        assertTrue(factsOf(input).isEmpty())
        val within = "嗯。我喜欢猫" + "。".repeat(10)
        assertEquals(listOf("like:猫"), factsOf(within).map { it.key })
    }

    // ------------------------------------------------------------------
    // 去重 / 淘汰 / 滚动摘要
    // ------------------------------------------------------------------

    @Test
    fun mergeFacts_sameKeyUpdatesTextKeepsIdAndCreatedAt_andMovesToEnd() {
        val existing = listOf(
            fact("like", "猫", "用户喜欢猫", at = 100, id = "f_fixed"),
            fact("name", "小林", "用户叫小林", at = 100, id = "f_name"),
        )
        val candidate = MemoryFact("f_other", "like", "用户喜欢猫咪", "like:猫", "llm", 999, 999)
        val merged = MemoryStore.mergeFacts(existing, listOf(candidate), 500)
        assertEquals(2, merged.size)
        assertEquals("f_name", merged[0].id)
        assertEquals("f_fixed", merged[1].id)
        assertEquals("用户喜欢猫咪", merged[1].text)
        assertEquals("llm", merged[1].source)
        assertEquals(100L, merged[1].createdAt)
        assertEquals(500L, merged[1].updatedAt)
        assertEquals("like:猫", merged[1].key)
    }

    @Test
    fun mergeFacts_keepsAtMost40_andEvictsOldestUpdatedAt() {
        var all = emptyList<MemoryFact>()
        for (i in 0 until 40) {
            all = MemoryStore.mergeFacts(
                all,
                listOf(MemoryFact("f_$i", "like", "用户喜欢物品$i", "like:物品$i", "rule", 1, 1)),
                100L + i,
            )
        }
        assertEquals(40, all.size)
        val older = all.first { it.key == "like:物品0" }
        // 更新一条旧事实：它变成最新，不应再被淘汰
        all = MemoryStore.mergeFacts(all, listOf(older.copy(updatedAt = 0)), 1000L)
        assertEquals(40, all.size)
        assertEquals(all.last().key, "like:物品0")
        assertEquals(1000L, all.last().updatedAt)
        assertTrue(all.any { it.key == "like:物品1" })
        // 再加一条新的：淘汰剩余里最旧的（物品1；物品0 刚更新过，不再是最旧）
        all = MemoryStore.mergeFacts(
            all,
            listOf(MemoryFact("f_new", "like", "用户喜欢物品99", "like:物品99", "rule", 1, 1)),
            2000L,
        )
        assertEquals(40, all.size)
        assertTrue(all.none { it.key == "like:物品1" })
        assertTrue(all.any { it.key == "like:物品2" })
        assertTrue(all.any { it.key == "like:物品99" })
        assertEquals(40, all.map { it.key }.toSet().size)
    }

    @Test
    fun mergeFacts_clampsFactTextTo60Chars() {
        val long = "用户喜欢" + "很".repeat(100)
        val merged = MemoryStore.mergeFacts(emptyList(), listOf(fact("like", "长", long)), 10L)
        assertEquals(60, merged.single().text.length)
        assertTrue(merged.single().text.endsWith("…"))
    }

    @Test
    fun applyCandidates_persistsEvictionAndDedupAcrossTurns() {
        val dir = temp.newFolder("files")
        var now = 5000L
        for (i in 0 until 45) {
            val cand = MemoryStore.extractCandidates("我喜欢物品$i", "rule", now)
            MemoryStore.applyCandidates(dir, "c", cand, now)
            now += 1000
        }
        val mem = MemoryStore.load(dir, "c")
        assertEquals(40, mem.facts.size)
        assertTrue(mem.facts.none { it.key == "like:物品0" })
        assertTrue(mem.facts.none { it.key == "like:物品4" })
        assertTrue(mem.facts.any { it.key == "like:物品44" })
        // 同 key 再次出现：不增条数、id 不变、updatedAt 刷新
        val before = mem.facts.first { it.key == "like:物品44" }
        MemoryStore.rememberTurn(dir, "c", "我喜欢物品44", now + 1000)
        val after = MemoryStore.load(dir, "c").facts.first { it.key == "like:物品44" }
        assertEquals(40, MemoryStore.load(dir, "c").facts.size)
        assertEquals(before.id, after.id)
        assertEquals(before.createdAt, after.createdAt)
        assertEquals(now + 1000, after.updatedAt)
    }

    @Test
    fun nextSummary_keepsThreeRecentTopics_dedupes_andStaysWithin100Chars() {
        assertEquals("", MemoryStore.nextSummary("", "你好"))
        assertEquals("最近聊过：我喜欢猫", MemoryStore.nextSummary("", "我喜欢猫"))
        var s = ""
        for (topic in listOf("话题一", "话题二", "话题三", "话题四")) s = MemoryStore.nextSummary(s, topic)
        assertEquals("最近聊过：话题二；话题三；话题四", s)
        // 重复话题移到末尾（最新）
        s = MemoryStore.nextSummary(s, "话题二")
        assertEquals("最近聊过：话题三；话题四；话题二", s)
        // 话题自身重复不会重复出现
        s = MemoryStore.nextSummary(s, "话题二")
        assertEquals("最近聊过：话题三；话题四；话题二", s)
        // 超长旧摘要 → 整串仍 ≤100，前缀开头，话题数 ≤3
        val longPrev = "最近聊过：" + (1..5).joinToString("；") { "长".repeat(40) }
        val next = MemoryStore.nextSummary(longPrev, "新话题")
        assertTrue(next.length <= MemoryStore.MAX_SUMMARY_CHARS)
        assertTrue(next.startsWith("最近聊过："))
        assertTrue(next.split("；").size <= 3)
        assertTrue(next.endsWith("新话题"))
        // 单个话题超长 → 话题先截到 18 字（带省略号），整串仍 ≤100
        val huge = MemoryStore.nextSummary("", "字".repeat(300))
        assertTrue(huge.length <= MemoryStore.MAX_SUMMARY_CHARS)
        assertTrue(huge.startsWith("最近聊过："))
        assertTrue(huge.endsWith("…"))
        assertEquals("最近聊过：" + "字".repeat(17) + "…", huge)
    }

    @Test
    fun rememberTurn_doesNotWriteWhenNothingChanged() {
        val dir = temp.newFolder("files")
        MemoryStore.rememberTurn(dir, "quiet", "你好", 1000L)
        MemoryStore.rememberTurn(dir, "quiet", "谢谢", 2000L)
        assertFalse("没有新事实且话题不变时不应写文件", File(dir, "cards/quiet/memory.json").exists())
        MemoryStore.rememberTurn(dir, "quiet", "我喜欢猫", 3000L)
        val file = File(dir, "cards/quiet/memory.json")
        val firstWrite = file.readText(Charsets.UTF_8)
        MemoryStore.rememberTurn(dir, "quiet", "谢谢", 4000L)
        assertEquals("问候不改变文件内容", firstWrite, file.readText(Charsets.UTF_8))
    }

    @Test
    fun removeFact_andClear_onlyTouchTheRequestedCard() {
        val dir = temp.newFolder("files")
        MemoryStore.rememberTurn(dir, "a", "我叫小林。我喜欢猫。我讨厌下雨。", 1000L)
        MemoryStore.rememberTurn(dir, "b", "我叫阿明。我喜欢狗。", 1000L)
        val a = MemoryStore.load(dir, "a")
        val target = a.facts.first { it.key == "like:猫" }
        val afterRemove = MemoryStore.removeFact(dir, "a", target.id, 2000L)
        assertEquals(2, afterRemove.facts.size)
        assertTrue(afterRemove.facts.none { it.id == target.id })
        assertEquals(2000L, afterRemove.updatedAt)
        // 下一轮从磁盘重读 promptBlock：被删的事实不再注入
        assertFalse(MemoryStore.promptBlock(dir, "a").contains("用户喜欢猫"))
        assertTrue(MemoryStore.promptBlock(dir, "a").contains("用户叫小林"))
        // 不存在的 id 不写文件
        val again = MemoryStore.removeFact(dir, "a", "f_missing", 3000L)
        assertEquals(afterRemove, again)
        // 另一张卡不受影响
        assertEquals(2, MemoryStore.load(dir, "b").facts.size)
        // clear 只删 memory.json
        MemoryStore.clear(dir, "a")
        assertFalse(File(dir, "cards/a/memory.json").exists())
        assertEquals(emptyList<MemoryFact>(), MemoryStore.load(dir, "a").facts)
        assertEquals(2, MemoryStore.load(dir, "b").facts.size)
    }

    // ------------------------------------------------------------------
    // prompt 注入段
    // ------------------------------------------------------------------

    @Test
    fun promptBlock_emptyMemoryReturnsEmptyString() {
        assertEquals("", MemoryStore.promptBlockOf(null))
        assertEquals("", MemoryStore.promptBlockOf(MemoryData(cardId = "c")))
        assertEquals("", MemoryStore.promptBlockOf(MemoryData(cardId = "c", facts = listOf(fact("like", "猫", "")))))
    }

    @Test
    fun promptBlock_documentedFormatNewestFirstWithSummaryLast() {
        val data = MemoryData(
            cardId = "c",
            facts = listOf(
                fact("like", "猫", "用户喜欢猫", at = 500),
                fact("name", "小林", "用户叫小林", at = 300),
                fact("birthday", "5月1日", "用户生日是5月1日", at = 400),
            ),
            summary = "最近聊过：我叫小林；我喜欢猫",
            updatedAt = 500,
        )
        val expected = "关于用户的记忆：\n- 用户喜欢猫\n- 用户生日是5月1日\n- 用户叫小林\n- 最近聊过：我叫小林；我喜欢猫"
        assertEquals(expected, MemoryStore.promptBlockOf(data))
        assertTrue(expected.length <= MemoryStore.MAX_PROMPT_CHARS)
        assertTrue(MemoryStore.estimateTokens(expected) <= MemoryStore.MAX_PROMPT_TOKENS)
    }

    @Test
    fun promptBlock_atMostSixFacts() {
        val facts = (1..7).map { fact("like", "物品$it", "用户喜欢$it", at = it.toLong()) }
        val block = MemoryStore.promptBlockOf(MemoryData(cardId = "c", facts = facts, summary = "最近聊过：x"))
        val lines = block.split("\n")
        assertEquals(MemoryStore.PROMPT_HEADER, lines[0])
        assertEquals(6, lines.count { it.startsWith("- 用户喜欢") })
        assertTrue(lines.none { it == "- 用户喜欢1" })
        assertEquals("- 最近聊过：x", lines.last())
        assertEquals(listOf("7", "6", "5", "4", "3", "2"), lines.drop(1).take(6).map { it.takeLast(1) })
    }

    @Test
    fun promptBlock_stressStaysWithin150CharsAnd200Tokens() {
        val longText = "用户喜欢" + "长".repeat(56)
        val facts = (1..20).map { MemoryFact("f$it", "like", longText, "like:$it", "rule", it.toLong(), it.toLong()) }
        val summary = "最近聊过：" + (1..5).joinToString("；") { "话题".repeat(8) }
        val block = MemoryStore.promptBlockOf(MemoryData(cardId = "c", facts = facts, summary = summary))
        assertTrue(block.startsWith("关于用户的记忆："))
        assertTrue("段长 ${block.length}", block.length <= MemoryStore.MAX_PROMPT_CHARS)
        assertTrue("估算 token ${MemoryStore.estimateTokens(block)}", MemoryStore.estimateTokens(block) <= MemoryStore.MAX_PROMPT_TOKENS)
        // 60 字长事实：一行 63 字（含 "- " 与换行），只有前两行放得下
        val factLines = block.split("\n").count { it.startsWith("- ") }
        assertEquals(2, factLines)
        assertTrue(block.lines().all { it.length <= 60 + 2 })
    }

    @Test
    fun promptBlock_skipsOverlongLineButStillFitsLaterSummaryIfPossible() {
        val longFact = fact("like", "长", "用户喜欢" + "长".repeat(58), at = 10)
        val shortFact = fact("name", "小林", "用户叫小林", at = 9)
        val data = MemoryData(
            cardId = "c",
            facts = listOf(longFact, shortFact),
            summary = "最近聊过：短",
        )
        // header 8 + "\n" + 62 = 71；+ "\n- 用户叫小林" = 80；+ "\n- 最近聊过：短" = 90 -> 都在 150 内
        val block = MemoryStore.promptBlockOf(data)
        assertTrue(block.contains("- 用户叫小林"))
        assertTrue(block.endsWith("- 最近聊过：短"))
        assertTrue(block.length <= MemoryStore.MAX_PROMPT_CHARS)
    }

    @Test
    fun promptBlock_neverEmitsBareHeaderWhenNothingFits() {
        val data = MemoryData(cardId = "c", facts = listOf(fact("like", "猫", "用户喜欢猫")))
        // 伪造一个远超上限的摘要（load/save 会截断；这里直接测纯函数兜底）
        val block = MemoryStore.promptBlockOf(data.copy(summary = "最近聊过：" + "超".repeat(300)))
        assertTrue(block.isEmpty() || block != MemoryStore.PROMPT_HEADER)
        assertTrue(block.length <= MemoryStore.MAX_PROMPT_CHARS)
    }

    @Test
    fun estimateTokens_matchesConservativeRules() {
        assertEquals(0, MemoryStore.estimateTokens(""))
        assertEquals(0, MemoryStore.estimateTokens(null))
        assertEquals(5, MemoryStore.estimateTokens("用户喜欢猫"))
        assertEquals(3, MemoryStore.estimateTokens("i like cats"))
        assertEquals(2, MemoryStore.estimateTokens("a b"))
        assertEquals(3, MemoryStore.estimateTokens("a, b"))
        assertEquals(2, MemoryStore.estimateTokens("你好"))
        assertEquals(2, MemoryStore.estimateTokens("你好  \n"))
    }

    // ------------------------------------------------------------------
    // 可选 LLM 钩子
    // ------------------------------------------------------------------

    @Test
    fun extractWithLlm_withoutInvoke_isPureRules() {
        val out = MemoryStore.extractWithLlm("我喜欢猫", null, 100L)
        assertEquals(listOf("like:猫"), out.map { it.key })
        assertEquals("rule", out.single().source)
        assertTrue(MemoryStore.llmPrompt("我喜欢猫").contains("我喜欢猫"))
    }

    @Test
    fun extractWithLlm_mergesLlmFacts_ruleWinsOnSameKey() {
        val raw = """[{"kind":"like","value":"猫"},{"kind":"like","value":"狗"},{"kind":"unknown","value":"x"}]"""
        val out = MemoryStore.extractWithLlm("我喜欢猫", { raw }, 100L)
        assertEquals(listOf("like:猫", "like:狗"), out.map { it.key })
        assertEquals("rule", out.first { it.key == "like:猫" }.source)
        assertEquals("llm", out.first { it.key == "like:狗" }.source)
        assertEquals("用户喜欢狗", out.first { it.key == "like:狗" }.text)
    }

    @Test
    fun extractWithLlm_invokeFailureKeepsRuleFacts() {
        val out = MemoryStore.extractWithLlm("我叫小林", { throw IllegalStateException("boom") }, 100L)
        assertEquals(listOf("name:小林"), out.map { it.key })
        val garbage = MemoryStore.extractWithLlm("我叫小林", { "not a json at all" }, 100L)
        assertEquals(listOf("name:小林"), garbage.map { it.key })
    }

    @Test
    fun parseLlmCandidates_handlesFencesKindAliasesSensitiveDataAndLineFallback() {
        val fenced = "```json\n[{\"kind\":\"birthday\",\"value\":\"5月1日\"},{\"kind\":\"preference\",\"value\":\"猫\"}," +
            "{\"kind\":\"like\",\"value\":\"密码\"},{\"kind\":\"other\",\"value\":\"x\"}]\n```"
        val parsed = MemoryStore.parseLlmCandidates(fenced, 100L)
        assertEquals(listOf("birthday:5月1日", "like:猫"), parsed.map { it.key })
        assertEquals("用户生日是5月1日", parsed[0].text)

        val byLine = MemoryStore.parseLlmCandidates("like: 狗\nhabit：早睡\nname: 用户叫阿明\nunknown: x", 100L)
        assertEquals(listOf("like:狗", "habit:早睡", "name:阿明"), byLine.map { it.key })
        assertEquals("用户习惯：早睡", byLine[1].text)
        assertEquals("用户叫阿明", byLine[2].text)

        assertTrue(MemoryStore.parseLlmCandidates("", 1L).isEmpty())
        assertTrue(MemoryStore.parseLlmCandidates("[broken", 1L).isEmpty())
    }

    // ------------------------------------------------------------------
    // 多角色隔离 / 并发
    // ------------------------------------------------------------------

    @Test
    fun multiCardIsolation_andLateWriteBackGoToOriginatingCard() {
        val dir = temp.newFolder("files")
        MemoryStore.rememberTurn(dir, "cardA", "我叫小林。我喜欢猫。", 1000L)
        MemoryStore.rememberTurn(dir, "cardB", "我叫阿明。我喜欢狗。", 1000L)
        val promptA = MemoryStore.promptBlock(dir, "cardA")
        val promptB = MemoryStore.promptBlock(dir, "cardB")
        assertTrue(promptA.contains("小林") && promptA.contains("猫"))
        assertFalse(promptA.contains("阿明") || promptA.contains("狗"))
        assertTrue(promptB.contains("阿明") && promptB.contains("狗"))
        assertFalse(promptB.contains("小林") || promptB.contains("猫"))
        assertNotEquals(promptA, promptB)

        // 模拟「回复途中切到 cardB，迟到的落盘仍写回发起卡 cardA」
        MemoryStore.rememberTurn(dir, "cardA", "我习惯早睡", 2000L)
        assertTrue(MemoryStore.promptBlock(dir, "cardA").contains("习惯早睡"))
        assertFalse(MemoryStore.promptBlock(dir, "cardB").contains("习惯早睡"))
        // 清空 A 不影响 B
        MemoryStore.clear(dir, "cardA")
        CardHistory.clear(dir, "cardA")
        assertEquals("", MemoryStore.promptBlock(dir, "cardA"))
        assertEquals(2, MemoryStore.load(dir, "cardB").facts.size)
    }

    @Test
    fun concurrentRememberTurn_neverLosesAValidJsonFile() {
        val dir = temp.newFolder("files")
        val threads = 8
        val perThread = 12
        val pool = Executors.newFixedThreadPool(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val failure = AtomicReference<Throwable?>(null)
        for (t in 0 until threads) {
            pool.execute {
                try {
                    start.await()
                    for (i in 0 until perThread) {
                        MemoryStore.rememberTurn(dir, "shared", "我喜欢物品${t}_$i", 1000L + t * 100 + i)
                        if (i % 4 == 0) MemoryStore.removeFact(dir, "shared", "f_missing_$i", 2000L)
                    }
                } catch (e: Throwable) {
                    failure.compareAndSet(null, e)
                } finally {
                    done.countDown()
                }
            }
        }
        start.countDown()
        assertTrue("并发写入超时", done.await(30, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertNull(failure.get())
        assertTrue(File(dir, "cards/shared/memory.json").isFile)
        assertFalse(File(dir, "cards/shared/memory.json.tmp").exists())
        val loaded = MemoryStore.load(dir, "shared")
        assertTrue(loaded.facts.isNotEmpty())
        assertTrue(loaded.facts.size <= MemoryStore.MAX_FACTS)
        assertEquals(loaded.facts.size, loaded.facts.map { it.key }.toSet().size)
        // 磁盘内容是合法 JSON 且条数一致
        val root = JSONObject(File(dir, "cards/shared/memory.json").readText(Charsets.UTF_8))
        assertEquals(loaded.facts.size, root.getJSONArray("facts").length())
        assertNotNull(MemoryStore.promptBlock(dir, "shared"))
    }
}
