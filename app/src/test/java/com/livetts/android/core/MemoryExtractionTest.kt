package com.livetts.android.core

import com.livetts.android.FakeContext
import com.livetts.android.core.Companion as Memory
import com.livetts.android.space.Fact
import com.livetts.android.space.Facts
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * DS-14 / B1：记忆抽取纯函数 + 写入现有 Facts 校验/去重/上限/损坏保护 + Dialogue.record 钩子。
 * 全部用假生成器 / FakeContext 驱动，不联网、不读取真实 API Key。
 */
class MemoryExtractionTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun ctx(): FakeContext = FakeContext(tmp.newFolder())
    private fun FakeContext.prefs(name: String) = rawPrefs(name) as FakeContext.FakePrefs

    @Before fun setUp() { MemoryExtractor.generator = null }
    @After fun tearDown() { MemoryExtractor.generator = null }

    // ------------------------------------------------------------ llmPrompt / 解析

    @Test fun llmPromptCarriesHarmonyInstructionsAndClampsInput() {
        val p = MemoryExtraction.llmPrompt("我".repeat(500))
        assertTrue(p.contains("你是记忆抽取器"))
        assertTrue(p.contains("只输出一个 JSON 数组"))
        assertTrue(p.contains("\"kind\":\"...\",\"value\":\"...\""))
        assertTrue(p.contains("name") && p.contains("like") && p.contains("dislike"))
        assertTrue(p.contains("birthday") && p.contains("date") && p.contains("habit"))
        assertTrue(p.contains("不要抽取密码"))
        assertTrue(p.endsWith("用户：" + "我".repeat(MemoryExtraction.MAX_INPUT_CHARS)))
        assertEquals(MemoryExtraction.MAX_INPUT_CHARS, p.substringAfter("用户：").length)
    }

    @Test fun parseJsonCandidatesNormalizesKindsPrefixesAndSource() {
        val raw = "```json\n[" +
            "{\"kind\":\"preference\",\"value\":\"猫\"}," +
            "{\"kind\":\"name\",\"value\":\"用户叫小明\"}," +
            "{\"kind\":\"habit\",\"value\":\"早睡\"}," +
            "{\"kind\":\"dislike\",\"value\":\"香菜\"}," +
            "{\"kind\":\"birthday\",\"value\":\"6月1日\"}," +
            "{\"kind\":\"date\",\"value\":\"考试 6月5日\"}," +
            "{\"kind\":\"unknown\",\"value\":\"x\"}," +
            "{\"kind\":\"like\",\"text\":\"茶\"}" +
            "]\n```"
        val out = MemoryExtraction.parseLlmCandidates(raw, 1000L)
        assertEquals(
            listOf(
                "用户喜欢猫", "用户叫小明", "用户习惯：早睡", "用户不喜欢香菜",
                "用户生日是6月1日", "用户提到：考试 6月5日", "用户喜欢茶",
            ),
            out.map { it.text },
        )
        assertTrue(out.all { it.source == "llm" && it.created == 1000L && it.updated == 1000L && !it.locked })
        assertEquals("like:猫", out[0].key); assertEquals("like", out[0].kind)
        assertEquals("f_" + MemoryExtraction.hashKey("like:猫"), out[0].id)
        assertEquals("name:小明", out[1].key)
        assertEquals("habit:早睡", out[2].key)
        assertEquals("birthday:6月1日", out[4].key)
        // 候选全部满足现有 Facts 行级校验
        for (f in out) assertTrue(Facts.valid(f.text) && f.id.matches(Regex("f_[a-zA-Z0-9_-]{1,48}")))
    }

    @Test fun parseLineFallbackAndGarbage() {
        val raw = "好的，结果如下：\n- like: 猫\n- dislike：香菜\nname: 小明\nnoise line\n"
        assertEquals(listOf("用户喜欢猫", "用户不喜欢香菜", "用户叫小明"), MemoryExtraction.parseLlmCandidates(raw, 5L).map { it.text })
        assertTrue(MemoryExtraction.parseLlmCandidates("[]", 1L).isEmpty())
        assertTrue(MemoryExtraction.parseLlmCandidates("not json at all", 1L).isEmpty())
        assertTrue(MemoryExtraction.parseLlmCandidates("", 1L).isEmpty())
        assertTrue(MemoryExtraction.parseLlmCandidates(null, 1L).isEmpty())
        assertTrue(MemoryExtraction.parseLlmCandidates("""{"kind":"like","value":"猫"}""", 1L).isEmpty())
    }

    @Test fun sensitiveNoiseAndBareValuesAreFiltered() {
        val raw = "[" +
            "{\"kind\":\"like\",\"value\":\"密码是123456\"}," +
            "{\"kind\":\"like\",\"value\":\"什么\"}," +
            "{\"kind\":\"like\",\"value\":\"13800001111\"}," +
            "{\"kind\":\"name\",\"value\":\"你\"}," +
            "{\"kind\":\"like\",\"value\":\"我的手机号是13800001111\"}," +
            "{\"kind\":\"like\",\"value\":\"猫\"}" +
            "]"
        assertEquals(listOf("用户喜欢猫"), MemoryExtraction.parseLlmCandidates(raw, 1L).map { it.text })
        // 行解析同样过滤敏感/噪声
        assertEquals(
            listOf("用户喜欢猫"),
            MemoryExtraction.parseLlmCandidates("like: 密码\nlike: 猫\nlike: 什么", 1L).map { it.text },
        )
    }

    @Test fun parseCapsAtTwelveAndDedupesByKey() {
        val items = (1..20).joinToString(",") { "{\"kind\":\"like\",\"value\":\"物$it\"}" }
        val out = MemoryExtraction.parseLlmCandidates("[$items]", 1L)
        assertEquals(MemoryExtraction.MAX_CANDIDATES, out.size)
        assertEquals(12, out.map { it.key }.distinct().size)
        val dup = """[{"kind":"like","value":"猫"},{"kind":"preference","value":"猫"},{"kind":"like","value":"猫"}]"""
        assertEquals(1, MemoryExtraction.parseLlmCandidates(dup, 1L).size)
    }

    // ------------------------------------------------------------ 规则抽取

    @Test fun ruleCandidatesCoverSixKinds() {
        val out = MemoryExtraction.ruleCandidates(
            "我叫小明。我喜欢猫和狗。我不喜欢吃香菜。我生日是6月1日。我的考试是6月5日。我习惯早睡。", 1000L,
        )
        val byKind = out.groupBy { it.kind }
        assertEquals("用户叫小明", byKind["name"]!!.single().text)
        assertEquals(listOf("用户喜欢猫和狗"), byKind["like"]!!.map { it.text })
        assertEquals(listOf("用户不喜欢香菜"), byKind["dislike"]!!.map { it.text })
        assertEquals("用户生日是6月1日", byKind["birthday"]!!.single().text)
        assertEquals("用户的考试是6月5日", byKind["date"]!!.single().text)
        assertEquals("用户习惯早睡", byKind["habit"]!!.single().text)
        assertTrue(out.all { it.source == "rule" && it.created == 1000L && !it.locked })
        assertEquals("like:猫和狗", byKind["like"]!!.single().key)
        assertEquals("date:考试:6月5日", byKind["date"]!!.single().key)
        // 「不喜欢」不会被同时抽成「喜欢」
        assertTrue(MemoryExtraction.ruleCandidates("我不喜欢吃香菜", 1L).none { it.kind == "like" })
        // 没有事实的寒暄/疑问 → 空
        assertTrue(MemoryExtraction.ruleCandidates("你好呀，今天天气怎么样？", 1L).isEmpty())
        assertTrue(MemoryExtraction.ruleCandidates("   ", 1L).isEmpty())
    }

    @Test fun ruleCandidatesEnglishAndDateForms() {
        assertEquals(listOf("用户叫Tom"), MemoryExtraction.ruleCandidates("my name is Tom", 1L).map { it.text })
        assertEquals(listOf("用户喜欢coffee"), MemoryExtraction.ruleCandidates("I like coffee", 1L).map { it.text })
        assertEquals(listOf("用户不喜欢tea"), MemoryExtraction.ruleCandidates("I don't like tea", 1L).map { it.text })
        assertEquals("用户生日是2001年5月1日", MemoryExtraction.ruleCandidates("我的生日是2001年5月1日", 1L).single().text)
        assertEquals("用户生日是六月一日", MemoryExtraction.ruleCandidates("我生日是六月一日", 1L).single().text)
        assertEquals("用户生日是6月1日", MemoryExtraction.ruleCandidates("记住，生日是6月1日", 1L).single().text)
        assertEquals("用户的结婚纪念日是5月20日", MemoryExtraction.ruleCandidates("我的结婚纪念日是5月20日", 1L).single().text)
        assertEquals("用户的面试是下周三", MemoryExtraction.ruleCandidates("我的面试是下周三", 1L).single().text)
        assertEquals("用户喜欢猫", MemoryExtraction.ruleCandidates("我喜欢猫，我的密码是123456", 1L).single().text)
    }

    @Test fun sensitiveInputProducesNoCandidates() {
        assertTrue(MemoryExtraction.ruleCandidates("我的密码是123456", 1L).isEmpty())
        assertTrue(MemoryExtraction.ruleCandidates("我的手机号是13800001111", 1L).isEmpty())
        assertTrue(MemoryExtraction.ruleCandidates("我的银行卡号是6222021234567890", 1L).isEmpty())
        for (f in MemoryExtraction.ruleCandidates("我喜欢猫，我的密码是123456", 1L)) assertFalse(Facts.privateText(f.text))
    }

    // ------------------------------------------------------------ 规则 + LLM 合并 / 降级 / 隐私

    @Test fun extractMergesRuleAndLlmWithDedupeAndFallback() {
        val calls = mutableListOf<String>()
        val gen = { prompt: String ->
            calls.add(prompt)
            """[{"kind":"like","value":"猫"},{"kind":"like","value":"咖啡"}]"""
        }
        val out = MemoryExtraction.extract("我喜欢猫", gen, 1000L)
        assertEquals(listOf("用户喜欢猫", "用户喜欢咖啡"), out.map { it.text })
        assertEquals(1, calls.size)
        assertTrue(calls[0].startsWith("你是记忆抽取器"))
        assertTrue(calls[0].endsWith("用户：我喜欢猫"))
        assertEquals("rule", out[0].source)
        assertEquals("llm", out[1].source)
        // LLM 抛异常 → 仅规则结果，不抛出
        assertEquals(listOf("用户喜欢猫"), MemoryExtraction.extract("我喜欢猫", { _: String -> throw IllegalStateException("boom") }, 1000L).map { it.text })
        // LLM 乱答/空 → 仅规则结果
        assertEquals(listOf("用户喜欢猫"), MemoryExtraction.extract("我喜欢猫", { _: String -> "抱歉，我不会" }, 1000L).map { it.text })
        assertEquals(listOf("用户喜欢猫"), MemoryExtraction.extract("我喜欢猫", { _: String -> "" }, 1000L).map { it.text })
        // 没有生成器 → 仅规则
        assertEquals(listOf("用户喜欢猫"), MemoryExtraction.extract("我喜欢猫", null, 1000L).map { it.text })
        // 没有规则命中 + LLM 命中 → 只有 LLM 结果
        assertEquals(listOf("用户喜欢咖啡"), MemoryExtraction.extract("嗯", { _: String -> """[{"kind":"like","value":"咖啡"}]""" }, 1000L).map { it.text })
    }

    @Test fun sensitiveInputNeverCallsGenerator() {
        var called = 0
        val gen = { _: String -> called++; """[{"kind":"like","value":"猫"}]""" }
        val out = MemoryExtraction.extract("我的密码是123456，我喜欢猫", gen, 1L)
        assertEquals(0, called)
        assertEquals(listOf("用户喜欢猫"), out.map { it.text })
        assertTrue(out.none { Facts.privateText(it.text) })
    }

    // ------------------------------------------------------------ 写入现有 Facts 校验/去重/上限/损坏保护

    @Test fun applyExtractedWritesFactsAndMemoryAndDedupes() {
        val c = ctx()
        val t0 = 1000L
        val cands = MemoryExtraction.parseLlmCandidates("""[{"kind":"like","value":"猫"},{"kind":"name","value":"小明"}]""", t0)
        assertEquals(2, Memory.applyExtracted(c, "c1", cands, t0))
        val rows = Memory.facts(c, "c1")
        assertEquals(listOf("用户喜欢猫", "用户叫小明"), rows.map { it.text })
        assertTrue(rows.all { it.source == "llm" && it.created == t0 && !it.locked })
        assertEquals("like:猫", rows[0].key)
        assertEquals("用户喜欢猫\n用户叫小明", Memory.memory(c, "c1"))
        // 再跑一次：按 text/key 去重，不新增
        assertEquals(0, Memory.applyExtracted(c, "c1", cands, t0 + 1))
        assertEquals(2, Memory.facts(c, "c1").size)
        // 导出/回读仍通过 Facts 校验（外部短键 like:猫 被保留）
        val raw = Facts.encode("c1", Memory.facts(c, "c1"))
        val back = Facts.decode("c1", raw, true)
        assertEquals(rows.map { it.text }, back.map { it.text })
        assertEquals("like:猫", back[0].key)
        // 其它数据不受影响
        Memory.diary(c, "c1", "今天一起喝茶聊天")
        assertEquals(1, Memory.diary(c, "c1").size)
        // 手动保存完整记忆文本（CompanionPanel 的保存方式）不会与自动抽取的条目重复
        Memory.save(c, "c1", Memory.memory(c, "c1"))
        assertEquals(2, Memory.facts(c, "c1").size)
    }

    @Test fun applyExtractedValidatesEachCandidateAndSkipsBadOnes() {
        val c = ctx()
        val t0 = 1000L
        val cands = listOf(
            Fact("用户喜欢茶", false, "llm", "f_ok1", "like", "like:茶", t0, t0),
            Fact("我的密码是123456", false, "llm", "f_bad1", "other", "other:我的密码是123456", t0, t0),
            Fact("用户喜欢猫", false, "llm", "f_bad2", "like", "other:猫", t0, t0), // key 前缀与 kind 不一致
            Fact("x", false, "llm", "f_bad3", "unknownKind", "unknownKind:x", t0, t0), // 非法 kind
            Fact("用户喜欢狗", false, "llm", "bad id", "like", "like:狗", t0, t0), // 非法 id
            Fact("用户喜欢" + "很长".repeat(40), false, "llm", "f_bad4", "like", "like:长", t0, t0), // 超 60 字
        )
        assertEquals(1, Memory.applyExtracted(c, "c1", cands, t0))
        val rows = Memory.facts(c, "c1")
        assertEquals(listOf("用户喜欢茶"), rows.map { it.text })
        assertFalse(c.prefs("companion_c1").data().containsKey("facts_quarantine"))
    }

    @Test fun applyExtractedCapsAtFortyWithoutEvictingExisting() {
        val c = ctx()
        val existing = (1..39).map { Fact("已有记忆$it", it == 1, "manual", "f_e$it", "other") }
        Memory.update(c, "c1", existing)
        val cands = MemoryExtraction.ruleCandidates("我喜欢猫。我喜欢狗。我喜欢茶。我喜欢咖啡。我喜欢书。", 1L)
        assertEquals(5, cands.size)
        assertEquals(1, Memory.applyExtracted(c, "c1", cands, 2000L))
        val rows = Memory.facts(c, "c1")
        assertEquals(40, rows.size)
        assertEquals(existing.map { it.text }, rows.take(39).map { it.text })
        assertTrue(rows.first().locked)
        assertEquals("用户喜欢猫", rows.last().text)
        // 已满：再抽到新事实也不新增、不淘汰旧条目
        assertEquals(0, Memory.applyExtracted(c, "c1", MemoryExtraction.ruleCandidates("我喜欢花", 1L), 3000L))
        assertEquals(existing.map { it.text }, Memory.facts(c, "c1").take(39).map { it.text })
        assertEquals(40, Memory.facts(c, "c1").size)
    }

    @Test fun applyExtractedNeverOverwritesCorruptFacts() {
        val c = ctx()
        c.prefs("companion_c1").data()["facts"] = "{not-json"
        val cands = MemoryExtraction.ruleCandidates("我喜欢猫", 1L)
        assertEquals(0, Memory.applyExtracted(c, "c1", cands, 2L))
        assertEquals("{not-json", c.prefs("companion_c1").data()["facts"])
        assertTrue(Memory.facts(c, "c1").isEmpty())
        assertNotNull(Memory.lastFactsError)
        assertFalse(c.prefs("companion_c1").data().containsKey("facts_quarantine"))
    }

    @Test fun applyExtractedWorksOnBuiltinAndMigratesLegacyMemoryLines() {
        val c = ctx()
        // 旧数据：只有 memory 文本（无 facts JSON）→ 派生后与候选合并，原行不丢
        Memory.save(c, null, "旧的手动记忆\n喜欢茶")
        assertEquals(2, Memory.facts(c, null).size)
        val added = Memory.applyExtracted(c, null, MemoryExtraction.ruleCandidates("我生日是6月1日", 1L), 5000L)
        assertEquals(1, added)
        val rows = Memory.facts(c, null)
        assertEquals(listOf("旧的手动记忆", "喜欢茶", "用户生日是6月1日"), rows.map { it.text })
        assertEquals("birthday", rows.last().kind)
        assertEquals("旧的手动记忆\n喜欢茶\n用户生日是6月1日", Memory.memory(c, null))
    }

    // ------------------------------------------------------------ 运行时入口 / Dialogue.record 钩子

    @Test fun processTurnRuleOnlyWritesMemoryAndKeepsOtherData() {
        val c = ctx()
        Memory.diary(c, "c1", "昨天一起喝茶")
        Memory.update(c, "c1", listOf(Fact("已有记忆", true, "manual", "f_lock", "other")))
        val before = c.prefs("companion_c1").data().toMap()
        val added = MemoryExtractor.processTurn(c, "c1", "我喜欢猫，我生日是6月1日", null, 5000L)
        assertEquals(2, added)
        val rows = Memory.facts(c, "c1")
        assertTrue(rows.any { it.text == "用户喜欢猫" && it.source == "rule" && !it.locked })
        assertTrue(rows.any { it.text == "用户生日是6月1日" && it.kind == "birthday" && it.source == "rule" })
        assertTrue(rows.any { it.text == "已有记忆" && it.locked })
        assertEquals(before["journal"], c.prefs("companion_c1").data()["journal"])
        // 没有事实的输入不写盘
        val snapshot = c.prefs("companion_c1").data().toMap()
        assertEquals(0, MemoryExtractor.processTurn(c, "c1", "今天天气怎么样", null, 6000L))
        assertEquals(snapshot, c.prefs("companion_c1").data())
    }

    @Test fun processTurnWithFakeGeneratorUsesLlmAndFallsBack() {
        val c = ctx()
        var seenPrompt = ""
        val added = MemoryExtractor.processTurn(c, "c2", "随便聊聊", { p ->
            seenPrompt = p
            """[{"kind":"like","value":"猫"}]"""
        }, 100L)
        assertEquals(1, added)
        assertTrue(seenPrompt.endsWith("用户：随便聊聊"))
        assertEquals("llm", Memory.facts(c, "c2").single().source)
        // 生成器抛异常：不崩、不写、不产生规则外内容
        val c2 = ctx()
        assertEquals(0, MemoryExtractor.processTurn(c2, "c2", "随便聊聊", { _: String -> throw RuntimeException("boom") }, 100L))
        assertTrue(Memory.facts(c2, "c2").isEmpty())
        // 生成器超时/返回垃圾：静默降级
        assertEquals(0, MemoryExtractor.processTurn(c2, "c2", "随便聊聊", { _: String -> "嗯嗯" }, 100L))
        assertTrue(Memory.facts(c2, "c2").isEmpty())
    }

    @Test fun dialogueRecordPersistsRecentChatAndExtractsMemory() {
        val c = ctx()
        val id = "c_hook"
        Memory.diary(c, id, "你好") // 生产里 Companion.diary/local 在 Dialogue.record 之前调用，绑定应用 Context
        val d = Dialogue.forCard(id)
        d.record("我喜欢猫", "ねこが好き", "我喜欢猫")
        assertEquals(1, d.turns.value.size)
        assertEquals(listOf("用户喜欢猫"), Memory.facts(c, id).map { it.text })
        val chat = Memory.recentChat(c, id)
        assertEquals(1, chat.size)
        assertEquals("我喜欢猫", chat[0].user)
        assertEquals("我喜欢猫", chat[0].zh)
        assertEquals("ねこが好き", chat[0].jp)
        assertTrue(chat[0].at > 0)
        // 「记住：」由 Companion.local 显式保存，不重复抽取
        Memory.diary(c, "c_hook2", "记住：我喜欢狗")
        Dialogue.forCard("c_hook2").record("记住：我喜欢狗", "", "已保存")
        assertTrue(Memory.facts(c, "c_hook2").isEmpty())
        // 规则没命中但对话仍落盘
        assertEquals(1, Memory.recentChat(c, "c_hook2").size)
        // 空回复不记录、不抽取
        val d3 = Dialogue.forCard("c_hook3")
        d3.record("我喜欢茶", "", "")
        assertTrue(d3.turns.value.isEmpty())
        assertTrue(Memory.recentChat(c, "c_hook3").isEmpty())
        assertTrue(Memory.facts(c, "c_hook3").isEmpty())
    }
}
