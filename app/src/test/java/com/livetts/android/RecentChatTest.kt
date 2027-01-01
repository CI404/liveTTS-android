package com.livetts.android

import com.livetts.android.core.Companion as Memory
import com.livetts.android.core.Dialogue
import com.livetts.android.core.RecentChatCodec
import com.livetts.android.space.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

/**
 * DS-14：最近对话只读/清空（对齐鸿蒙 RecentChatPanel / CardHistory 语义）。
 * 清空只删 `companion_<card>.chat` 键与该角色内存会话，记忆/日记/人设覆盖/计划/提醒一律保留。
 */
class RecentChatTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun ctx(): FakeContext = FakeContext(tmp.newFolder())
    private fun FakeContext.prefs(name: String) = rawPrefs(name) as FakeContext.FakePrefs

    private fun card(c: FakeContext, id: String) {
        val dir = File(c.filesDir, "cards/$id").apply { mkdirs() }
        File(dir, "manifest.json").writeText(
            """{"format":"lcard","version":1,"id":"$id","name":"Card $id","contents":{"live2d":{"entry":"a"}}}"""
        )
    }

    // ------------------------------------------------------------ 确认流程与文案

    @Test fun clearFlowCopyDistinguishesCurrentAndAll() {
        assertEquals("清空当前角色的最近对话？", RecentClearFlow.title(RecentClearStep.CURRENT))
        assertEquals("清空全部角色的最近对话？", RecentClearFlow.title(RecentClearStep.ALL_FIRST))
        assertEquals("再次确认：清空全部角色的最近对话？", RecentClearFlow.title(RecentClearStep.ALL_SECOND))
        assertEquals("", RecentClearFlow.title(RecentClearStep.NONE))
        val cur = RecentClearFlow.body(RecentClearStep.CURRENT, "小明")
        assertTrue(cur.contains("「小明」"))
        assertTrue(cur.contains("最近对话"))
        assertFalse(cur.contains("危险操作"))
        for (step in listOf(RecentClearStep.ALL_FIRST, RecentClearStep.ALL_SECOND)) {
            val body = RecentClearFlow.body(step, "小明")
            assertTrue(body.contains("危险操作"))
            assertTrue(body.contains("所有角色"))
            assertTrue(body.contains("不可撤销"))
            assertFalse(body.contains("「小明」"))
        }
        // 每个确认步骤都写明保留哪些数据
        for (step in RecentClearStep.values()) {
            if (step == RecentClearStep.NONE) { assertEquals("", RecentClearFlow.body(step, "小明")); continue }
            val b = RecentClearFlow.body(step, "小明")
            assertTrue(b, b.contains("事实") && b.contains("记忆") && b.contains("日记") && b.contains("角色状态") && b.contains("计划") && b.contains("提醒"))
        }
        assertFalse(RecentClearFlow.confirmed(RecentClearStep.NONE))
        assertTrue(RecentClearFlow.confirmed(RecentClearStep.CURRENT))
        assertFalse(RecentClearFlow.confirmed(RecentClearStep.ALL_FIRST))
        assertTrue(RecentClearFlow.confirmed(RecentClearStep.ALL_SECOND))
    }

    @Test fun clearAllRequiresIndependentSecondConfirmation() {
        var step = RecentClearFlow.request(RecentClearStep.NONE, true)
        assertEquals(RecentClearStep.ALL_FIRST, step)
        assertFalse(RecentClearFlow.confirmed(step))
        // 中途取消：回到 NONE 后需要从头再来两次
        step = RecentClearStep.NONE
        step = RecentClearFlow.request(step, true)
        assertEquals(RecentClearStep.ALL_FIRST, step)
        step = RecentClearFlow.request(step, true)
        assertEquals(RecentClearStep.ALL_SECOND, step)
        assertTrue(RecentClearFlow.confirmed(step))
        // 当前角色始终一次确认
        assertEquals(RecentClearStep.CURRENT, RecentClearFlow.request(RecentClearStep.NONE, false))
        assertTrue(RecentClearFlow.confirmed(RecentClearFlow.request(RecentClearStep.NONE, false)))
    }

    // ------------------------------------------------------------ 落盘 / 上限 / 截断 / 编码

    @Test fun recordPersistsRecentChatPerCardCappedAt20() {
        val c = ctx()
        Memory.diary(c, "cap1", "你好")
        val d = Dialogue.forCard("cap1")
        repeat(25) { d.record("问题$it", "jp$it", "回答$it") }
        assertEquals(25, d.turns.value.size)
        val rows = Memory.recentChat(c, "cap1")
        assertEquals(Memory.RECENT_MAX_TURNS, rows.size)
        assertEquals("问题5", rows.first().user)
        assertEquals("回答24", rows.last().zh)
        assertTrue(rows.all { it.at > 0L })
        // 角色隔离：另一角色读不到
        assertTrue(Memory.recentChat(c, "cap2").isEmpty())
        // 内置角色（id=null）使用 .builtin 键，与卡角色互不干扰
        Memory.diary(c, null, "内置你好")
        Dialogue.forCard(null).record("内置问题", "jp", "内置回答")
        assertEquals(1, Memory.recentChat(c, null).size)
        assertEquals("内置问题", Memory.recentChat(c, null)[0].user)
        assertTrue(c.prefs("companion_.builtin").data().containsKey("chat"))
        assertEquals(20, Memory.recentChat(c, "cap1").size)
    }

    @Test fun recentChatTruncatesEachSideTo120Chars() {
        val c = ctx()
        Memory.diary(c, "tr1", "hi")
        Dialogue.forCard("tr1").record("u".repeat(300), "j".repeat(300), "z".repeat(300))
        val row = Memory.recentChat(c, "tr1").single()
        assertEquals(Memory.RECENT_MAX_CHARS, row.user.length)
        assertEquals(Memory.RECENT_MAX_CHARS, row.zh.length)
        assertEquals(Memory.RECENT_MAX_CHARS, row.jp.length)
        // 内存会话仍保留完整 50 轮原文（既有行为不变）
        assertEquals(300, Dialogue.forCard("tr1").turns.value.single().user.length)
    }

    @Test fun codecRoundTripAndRejectsForeignOrCorruptData() {
        val turns = listOf(Dialogue.Turn("u1", "jp1", "zh1", 100L), Dialogue.Turn("u2", "", "zh2", 200L))
        val raw = RecentChatCodec.encode(turns)
        assertEquals(turns, RecentChatCodec.decode(raw))
        assertTrue(RecentChatCodec.decodeResult(raw).ok)
        assertEquals(emptyList<Dialogue.Turn>(), RecentChatCodec.decode("""{"schema":"other","turns":[]}"""))
        assertFalse(RecentChatCodec.decodeResult("""{"schema":"other","turns":[]}""").ok)
        assertFalse(RecentChatCodec.decodeResult("{bad").ok)
        assertTrue(RecentChatCodec.decodeResult(null).ok)
        assertEquals(emptyList<Dialogue.Turn>(), RecentChatCodec.decode("{bad"))
        // append 只保留最近 maxTurns 条
        val capped = RecentChatCodec.append(turns, Dialogue.Turn("u3", "jp3", "zh3", 300L), maxTurns = 2, maxChars = 120)
        assertEquals(listOf("u2", "u3"), capped.map { it.user })
        // 空轮不进入落盘
        assertEquals(turns, RecentChatCodec.decode(RecentChatCodec.encode(turns + Dialogue.Turn("", "", "", 0L))))
    }

    @Test fun corruptChatIsQuarantinedNotSilentlyDropped() {
        val c = ctx()
        c.prefs("companion_bad1").data()["chat"] = "{broken"
        assertTrue(Memory.recentChat(c, "bad1").isEmpty())
        Memory.diary(c, "bad1", "你好")
        Dialogue.forCard("bad1").record("新问题", "jp", "新回答")
        assertEquals("{broken", c.prefs("companion_bad1").data()["chat_quarantine"])
        val rows = Memory.recentChat(c, "bad1")
        assertEquals(1, rows.size)
        assertEquals("新问题", rows[0].user)
    }

    @Test fun timeLabelFormatsAndHandlesInvalid() {
        val z = ZoneId.of("Asia/Shanghai")
        val at = LocalDateTime.of(2027, 1, 1, 15, 4).atZone(z).toInstant().toEpochMilli()
        assertEquals("2027/1/1  15:04", RecentChatFormat.timeLabel(at, z))
        assertEquals("", RecentChatFormat.timeLabel(0L, z))
        assertEquals("", RecentChatFormat.timeLabel(-5L, z))
    }

    // ------------------------------------------------------------ 清空当前角色：只删对话

    @Test fun clearCurrentOnlyRemovesChatAndKeepsEverythingElse() {
        val c = ctx()
        card(c, "cur1"); card(c, "cur2")
        val fact = Fact("喜欢茶", true, "manual", "f_1", "like")
        Memory.update(c, "cur1", listOf(fact))
        Memory.diary(c, "cur1", "今天一起喝茶聊天")
        Memory.enable(c, "cur1", true)
        Memory.savePersonaOverride(c, "cur1", "自定义人设")
        val store = SpaceStore(c)
        val items = listOf(Item("整理书桌", LocalDate.of(2026, 12, 28).time()))
        store.save(items)
        c.prefs("companion_cur1").data()["reminder"] = "明天九点"
        Memory.diary(c, "cur1", "你好")
        Dialogue.forCard("cur1").record("今天天气不错", "いい天気", "今天天气不错")
        Dialogue.forCard("cur2").record("另一个角色", "jp", "回答")
        Memory.diary(c, "cur2", "cur2 日记")
        assertTrue(Memory.recentChat(c, "cur1").isNotEmpty())
        assertTrue(Memory.recentChat(c, "cur2").isNotEmpty())

        val before = c.prefs("companion_cur1").data().toMap()
        executeRecentClear(c, "cur1", false)
        val after = c.prefs("companion_cur1").data()

        // 只少了 chat 键，其它键（facts/memory/journal/greet/persona_override/reminder…）原样保留
        assertFalse(after.containsKey("chat"))
        assertEquals(before.filterKeys { it != "chat" }, after.toMap())
        assertEquals(listOf(fact), Memory.facts(c, "cur1"))
        assertEquals("喜欢茶", Memory.memory(c, "cur1"))
        assertTrue(Memory.diary(c, "cur1").isNotEmpty())
        assertTrue(Memory.greetings(c, "cur1"))
        assertEquals("自定义人设", Memory.personaOverride(c, "cur1"))
        assertEquals("明天九点", after["reminder"])
        assertEquals(items, store.items())
        // 内存会话 turns/context 清空，之后不再引用旧内容接话
        assertTrue(Dialogue.forCard("cur1").turns.value.isEmpty())
        assertEquals("next", Dialogue.forCard("cur1").prompt("next"))
        assertTrue(Memory.recentChat(c, "cur1").isEmpty())
        // 其它角色完全不受影响
        assertTrue(Memory.recentChat(c, "cur2").isNotEmpty())
        assertTrue(Dialogue.forCard("cur2").turns.value.isNotEmpty())
        assertEquals("另一个角色", Dialogue.forCard("cur2").turns.value.single().user)
        assertTrue(Memory.diary(c, "cur2").isNotEmpty())
    }

    @Test fun clearAllRemovesEveryCardsChatButKeepsOtherData() {
        val c = ctx()
        card(c, "all1"); card(c, "all2")
        Memory.update(c, "all1", listOf(Fact("喜欢茶", true, "manual", "f_1", "like")))
        Memory.update(c, "all2", listOf(Fact("喜欢咖啡", true, "manual", "f_2", "like")))
        Memory.diary(c, "all1", "all1 日记")
        Memory.diary(c, "all2", "all2 日记")
        Memory.savePersonaOverride(c, "all1", "人设A")
        Memory.enable(c, "all2", true)
        val store = SpaceStore(c)
        val items = listOf(Item("任务", LocalDate.of(2026, 12, 28).time()))
        store.save(items)
        Memory.diary(c, null, "内置角色")
        Dialogue.forCard(null).record("内置问题", "jp", "内置回答")
        Dialogue.forCard("all1").record("问题1", "jp1", "回答1")
        Dialogue.forCard("all2").record("问题2", "jp2", "回答2")
        val builtinBefore = c.prefs("companion_.builtin").data().toMap()
        val c1Before = c.prefs("companion_all1").data().toMap()
        val c2Before = c.prefs("companion_all2").data().toMap()

        executeRecentClear(c, null, true)

        assertTrue(Memory.recentChat(c, null).isEmpty())
        assertTrue(Memory.recentChat(c, "all1").isEmpty())
        assertTrue(Memory.recentChat(c, "all2").isEmpty())
        assertTrue(Dialogue.forCard(null).turns.value.isEmpty())
        assertTrue(Dialogue.forCard("all1").turns.value.isEmpty())
        assertTrue(Dialogue.forCard("all2").turns.value.isEmpty())
        assertEquals(builtinBefore.filterKeys { it != "chat" }, c.prefs("companion_.builtin").data().toMap())
        assertEquals(c1Before.filterKeys { it != "chat" }, c.prefs("companion_all1").data().toMap())
        assertEquals(c2Before.filterKeys { it != "chat" }, c.prefs("companion_all2").data().toMap())
        assertEquals(listOf("喜欢茶"), Memory.facts(c, "all1").map { it.text })
        assertEquals(listOf("喜欢咖啡"), Memory.facts(c, "all2").map { it.text })
        assertTrue(Memory.diary(c, "all1").isNotEmpty())
        assertTrue(Memory.diary(c, "all2").isNotEmpty())
        assertTrue(Memory.diary(c, null).isNotEmpty())
        assertEquals("人设A", Memory.personaOverride(c, "all1"))
        assertTrue(Memory.greetings(c, "all2"))
        assertEquals(items, store.items())
    }

    @Test fun clearCurrentOnBuiltinOnlyTouchesBuiltinChat() {
        val c = ctx()
        card(c, "bi1")
        Memory.diary(c, "bi1", "你好")
        Dialogue.forCard("bi1").record("问题", "jp", "回答")
        Memory.diary(c, null, "内置你好")
        Dialogue.forCard(null).record("内置问题", "jp", "内置回答")
        executeRecentClear(c, null, false)
        assertTrue(Memory.recentChat(c, null).isEmpty())
        assertTrue(Memory.recentChat(c, "bi1").isNotEmpty())
        assertTrue(Memory.diary(c, null).isNotEmpty())
        assertEquals("问题", Dialogue.forCard("bi1").turns.value.single().user)
    }
}
