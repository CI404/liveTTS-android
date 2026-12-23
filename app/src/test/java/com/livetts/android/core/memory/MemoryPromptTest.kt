package com.livetts.android.core.memory

import com.livetts.android.persona.PersonaPrompts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.time.LocalDate
import java.time.ZoneId

/**
 * prompt 注入的纯函数断言：user 前缀拼装、段顺序、空段省略、2048 上下文下的双重预算，
 * 以及「system 保持静态、动态记忆只进 user 前缀」的字节级约束。
 */
class MemoryPromptTest {

    @get:Rule
    val temp = TemporaryFolder()

    private val header = MemoryStore.PROMPT_HEADER
    private val historyHeader = CardHistory.PROMPT_HEADER

    private fun stressMemoryBlock(): String {
        val longText = "用户喜欢" + "长".repeat(56)
        val facts = (1..20).map { MemoryFact("f$it", "like", longText, "like:$it", "rule", it.toLong(), it.toLong()) }
        val summary = "最近聊过：" + (1..5).joinToString("；") { "话题".repeat(8) }
        return MemoryStore.promptBlockOf(MemoryData(cardId = "c", facts = facts, summary = summary))
    }

    private fun sampleHistoryBlock(): String = CardHistory.promptBlockOf(
        CardHistoryData(cardId = "c", turns = listOf(ChatTurn("a".repeat(30), "b".repeat(30), 1))),
    )

    // ------------------------------------------------------------------
    // 合计预算
    // ------------------------------------------------------------------

    @Test
    fun fitBlocks_keepsBuilderOutputsWithinCombinedBudget() {
        val mem = stressMemoryBlock()
        val his = sampleHistoryBlock()
        assertTrue(mem.length <= MemoryStore.MAX_PROMPT_CHARS)
        assertTrue(MemoryStore.estimateTokens(mem) <= MemoryStore.MAX_PROMPT_TOKENS)
        assertTrue(his.length <= CardHistory.MAX_PROMPT_CHARS)
        assertTrue(mem.isNotEmpty() && his.isNotEmpty())

        val (m, h) = MemoryPrompt.fitBlocks(mem, his)
        assertEquals(mem, m)
        assertEquals(his, h)
        val chars = m.length + 1 + h.length
        val tokens = MemoryStore.estimateTokens(m) + MemoryStore.estimateTokens(h)
        assertTrue("chars=$chars", chars <= MemoryPrompt.MAX_INJECTION_CHARS)
        assertTrue("tokens=$tokens", tokens <= MemoryPrompt.MAX_INJECTION_TOKENS)
        assertEquals(241, MemoryPrompt.MAX_INJECTION_CHARS)
        assertEquals(300, MemoryPrompt.MAX_INJECTION_TOKENS)
        // 合计硬上限 241 字 / 300 token，远小于 2048 上下文
        assertTrue(chars < 2048 && tokens < 2048)
    }

    @Test
    fun fitBlocks_dropsHistoryWhenCombinedCharsExceed241_memoryKept() {
        val mem = "记".repeat(150)
        val his = "历".repeat(92)
        val (m, h) = MemoryPrompt.fitBlocks(mem, his)
        assertEquals(mem, m)
        assertEquals("", h)

        // 恰好 241 字（150 + 换行 + 90）仍保留
        val (m2, h2) = MemoryPrompt.fitBlocks("记".repeat(150), "历".repeat(90))
        assertEquals(150, m2.length)
        assertEquals(90, h2.length)
        assertEquals(241, m2.length + 1 + h2.length)
    }

    @Test
    fun fitBlocks_clampsOverlongMemory_andDropsOversizedHistory() {
        val mem = "记".repeat(200)
        val (m, h) = MemoryPrompt.fitBlocks(mem, "")
        assertEquals(MemoryStore.MAX_PROMPT_CHARS, m.length)
        assertTrue(m.endsWith("…"))
        assertTrue(MemoryStore.estimateTokens(m) <= MemoryStore.MAX_PROMPT_TOKENS)
        assertEquals("", h)

        // 非法段的超长历史也要截/丢，合计仍 ≤241
        val (m2, h2) = MemoryPrompt.fitBlocks(stressMemoryBlock(), "历".repeat(300))
        assertTrue(m2.length + (if (h2.isNotEmpty()) 1 + h2.length else 0) <= MemoryPrompt.MAX_INJECTION_CHARS)
        assertTrue(MemoryStore.estimateTokens(m2) + MemoryStore.estimateTokens(h2) <= MemoryPrompt.MAX_INJECTION_TOKENS)

        // 只有历史也能单独注入；空白块被忽略
        val (m3, h3) = MemoryPrompt.fitBlocks("   ", "  $historyHeader\n用户：你好  ")
        assertEquals("", m3)
        assertEquals("$historyHeader\n用户：你好", h3)
    }

    // ------------------------------------------------------------------
    // user 前缀拼装（纯函数）
    // ------------------------------------------------------------------

    @Test
    fun buildUserPrefix_ordersContextMemoryHistory_andOmitsEmptySections() {
        val mem = "$header\n- 用户喜欢猫"
        val his = "$historyHeader\n用户：你好 → 她：你好呀"
        assertEquals("(今は午後。)\n$mem\n$his\n", PersonaPrompts.buildUserPrefix("今は午後。", mem, his))
        assertEquals("$mem\n$his\n", PersonaPrompts.buildUserPrefix("", mem, his))
        assertEquals("$his\n", PersonaPrompts.buildUserPrefix("", "", his))
        assertEquals("(今は午後。)\n", PersonaPrompts.buildUserPrefix("今は午後。", "", ""))
        assertEquals("", PersonaPrompts.buildUserPrefix())
        assertEquals("", PersonaPrompts.buildUserPrefix("", "", ""))
        // 顺序固定：情境在记忆前，记忆在历史前
        val prefix = PersonaPrompts.buildUserPrefix("ctx", mem, his)
        assertTrue(prefix.indexOf("(ctx)") < prefix.indexOf(header))
        assertTrue(prefix.indexOf(header) < prefix.indexOf(historyHeader))
    }

    @Test
    fun buildUser_exactTextWithBlocks_andUnchangedWithEmptyBlocks() {
        val mem = "$header\n- 用户喜欢猫\n- 最近聊过：我喜欢猫"
        val his = "$historyHeader\n用户：你好 → 她：你好呀"
        val expected = "(今は午後。)\n$mem\n$his\n今天好累${PersonaPrompts.NO_THINK}"
        assertEquals(expected, PersonaPrompts.buildUser("今天好累", "今は午後。", mem, his))
        assertTrue(expected.indexOf(header) < expected.indexOf(historyHeader))
        assertTrue(expected.indexOf(historyHeader) < expected.indexOf("今天好累"))
        assertTrue(expected.endsWith("今天好累/no_think"))

        // 空段省略：与旧版逐字节一致
        assertEquals("(ctx)\nあ/no_think", PersonaPrompts.buildUser("あ", "ctx"))
        assertEquals("あ/no_think", PersonaPrompts.buildUser("あ"))
        assertEquals("(ctx)\nあ/no_think", PersonaPrompts.buildUser("あ", "ctx", "", ""))
        assertFalse(PersonaPrompts.buildUser("あ", "ctx", "", "").contains(header))
        assertFalse(PersonaPrompts.buildUser("あ", "ctx", "", "").contains(historyHeader))
    }

    @Test
    fun buildUser_prefixWithOnlyMemoryStartsWithHeaderRightAfterContext() {
        val mem = "$header\n- 用户叫小林"
        val out = PersonaPrompts.buildUser("我叫小林", "今は夜。", mem, "")
        assertEquals("(今は夜。)\n$mem\n我叫小林/no_think", out)
        // /no_think 紧贴用户文本，中间没有空格
        assertFalse(out.contains(" /no_think"))
    }

    @Test
    fun buildUserWithFewshot_passesBlocksThroughAfterFewshotAndContext() {
        val mem = "$header\n- 用户喜欢猫"
        val his = "$historyHeader\n用户：你好 → 她：你好呀"
        val out = PersonaPrompts.buildUserWithFewshot("おはよう", context = "ctx", memoryBlock = mem, historyBlock = his)
        assertTrue(out.endsWith("(ctx)\n$mem\n$his\nおはよう/no_think"))
        assertTrue("few-shot 必须在动态前缀之前", out.indexOf(PersonaPrompts.FEWSHOT_USER) < out.indexOf(header))
    }

    // ------------------------------------------------------------------
    // system 不承载动态记忆（warm 快照边界）
    // ------------------------------------------------------------------

    @Test
    fun systemText_staysStaticAndContainsNoMemoryOrHistory() {
        val systemDefault = PersonaPrompts.buildSystem(PersonaPrompts.DEFAULT_PROMPT)
        val cardSystem = PersonaPrompts.buildSystem("あなたはアリス。")
        for (s in listOf(systemDefault, cardSystem)) {
            assertFalse(s.contains(header))
            assertFalse(s.contains(historyHeader))
            assertFalse(s.contains("关于用户的记忆"))
        }
        // 同一份 system + 不同记忆 → system 不变、user 变：warm 快照可复用
        val memA = "$header\n- 用户喜欢猫"
        val memB = "$header\n- 用户喜欢狗"
        val userA = PersonaPrompts.buildUser("你好", "ctx", memA, "")
        val userB = PersonaPrompts.buildUser("你好", "ctx", memB, "")
        assertNotEquals(userA, userB)
        assertEquals(systemDefault, PersonaPrompts.buildSystem(PersonaPrompts.DEFAULT_PROMPT))
        // 长按（摸头）不带记忆与历史时与旧版一致
        assertEquals(
            "（頭を撫でられた）/no_think",
            PersonaPrompts.buildUser(PersonaPrompts.TAP_HEAD_USER),
        )
    }

    // ------------------------------------------------------------------
    // 端到端：落盘 → 读回 → user 前缀
    // ------------------------------------------------------------------

    @Test
    fun endToEnd_promptFromDiskUsesOnlyCurrentCard_andStaysBounded() {
        val dir = temp.newFolder("files")
        val now = LocalDate.now().atTime(12, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        MemoryRecorder.recordTurn(dir, "hk416", "我叫小林。我喜欢猫。我习惯早睡。", "ふん、覚えたわ。", "哼，记住了。", now)
        MemoryRecorder.recordTurn(dir, "alice", "我叫爱丽丝。我喜欢兔子。", "ありがとう", "谢谢", now)

        val (memA, hisA) = MemoryPrompt.blocksOf(dir, "hk416")
        val (memB, hisB) = MemoryPrompt.blocksOf(dir, "alice")
        val userA = PersonaPrompts.buildUser("今天好累", "今は夜。", memA, hisA)
        val userB = PersonaPrompts.buildUser("今天好累", "今は夜。", memB, hisB)

        assertTrue(userA.contains(header))
        assertTrue(userA.contains("- 用户叫小林"))
        assertTrue(userA.contains("- 用户喜欢猫"))
        assertTrue(userA.contains("- 用户习惯早睡"))
        assertTrue(userA.contains("- 最近聊过："))
        assertTrue(userA.contains(historyHeader))
        assertTrue(userA.contains("用户：我叫小林。我喜欢猫。我习惯早睡。 → 她：哼，记住了。"))
        assertTrue(userA.endsWith("今天好累/no_think"))
        assertFalse(userA.contains("爱丽丝") || userA.contains("兔子"))
        assertFalse(userA.contains("user:") || userA.contains("assistant:"))

        assertTrue(userB.contains("爱丽丝") && userB.contains("兔子"))
        assertFalse(userB.contains("小林") || userB.contains("猫") || userB.contains("早睡"))

        // 只算动态前缀（不含情境行与用户文本）的预算
        for ((m, h) in listOf(memA to hisA, memB to hisB)) {
            assertTrue(m.length <= MemoryStore.MAX_PROMPT_CHARS)
            assertTrue(MemoryStore.estimateTokens(m) <= MemoryStore.MAX_PROMPT_TOKENS)
            assertTrue(h.length <= CardHistory.MAX_PROMPT_CHARS)
            val chars = m.length + (if (h.isNotEmpty()) 1 + h.length else 0)
            assertTrue(chars <= MemoryPrompt.MAX_INJECTION_CHARS)
            assertTrue(MemoryStore.estimateTokens(m) + MemoryStore.estimateTokens(h) <= MemoryPrompt.MAX_INJECTION_TOKENS)
        }
    }
}
