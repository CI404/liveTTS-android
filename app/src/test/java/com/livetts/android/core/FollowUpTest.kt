package com.livetts.android.core

import com.livetts.android.space.Book
import com.livetts.android.space.Facts
import com.livetts.android.space.Item
import org.junit.Assert.*
import org.junit.Test

/**
 * AND-V3-008｜B3 主动跟进任务的 30 拦截场景回归（对照 joint-01 `experiment-test.cjs`
 * 的 30 个 deny 状态与 Joint-02 `Companion.ets`/`Proactive.ets` 的实际规则）。
 */
class FollowUpTest {

    private class MemStore : FollowUp.Store {
        var list = emptyList<FollowUp.Authorization>()
        var lastProactive = 0L
        val counts = mutableMapOf<String, Int>()
        override fun load() = list
        override fun save(newList: List<FollowUp.Authorization>) { list = newList }
        override fun lastProactiveAt() = lastProactive
        override fun setLastProactiveAt(at: Long) { lastProactive = at }
        override fun todayCount(day: String) = counts[day] ?: 0
        override fun setTodayCount(day: String, count: Int) { counts[day] = count }
    }

    private class Fixture(
        val store: MemStore = MemStore(),
        var now: Long = 1_700_000_000_000L,
        var minute: Int = 12 * 60,
        var day: String = "2026-01-01",
    ) {
        val dayMs: Long get() = now
        fun engine(
            cooldownMs: Long = FollowUp.DEFAULT_COOLDOWN_MS,
            maxPerDay: Int = FollowUp.MAX_PER_DAY,
            quietStart: String = FollowUp.QUIET_START,
            quietEnd: String = FollowUp.QUIET_END,
        ) = FollowUp.Engine(store, { now }, { minute },
            { java.time.Instant.ofEpochMilli(it).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString() },
            quietStart, quietEnd, cooldownMs, maxPerDay)

        val task = FollowUp.Task("t1", "记得买牛奶", dayMs - 3600_000, false, false)
        val state = FollowUp.State(activeCardId = "A")
    }

    @Test fun explicitGrantAndSingleTrigger() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.evaluate(listOf(f.task), f.state) is FollowUp.Decision.Skip)
        assertFalse("敏感待办不得授权", e.grant(f.task.copy(title = "银行卡密码"), "A"))
        assertFalse("已完成不得授权", e.grant(f.task.copy(done = true), "A"))
        assertFalse("笔记不得授权", e.grant(f.task.copy(note = true), "A"))
        assertFalse("无角色不得授权", e.grant(f.task, ""))
        assertTrue(e.grant(f.task, "A"))
        assertTrue(e.grant(f.task, "A")) // 一任务仅一条
        assertEquals(1, e.authorizations().size)
        val a = e.authorizations().single()
        assertEquals("A", a.cardId)
        assertEquals(f.task.title, a.title)
        assertEquals(f.task.due, a.due)
        assertEquals(f.now, a.grantedAt)
        assertFalse(a.dismissed)
        assertEquals(0L, a.lastTriggeredAt)

        val d = e.evaluate(listOf(f.task), f.state)
        assertTrue(d is FollowUp.Decision.Trigger)
        val triggered = d as FollowUp.Decision.Trigger
        assertTrue(triggered.text.contains(FollowUp.SOURCE) == false)
        assertTrue(triggered.text.contains("记得买牛奶"))
        assertTrue("来自任务跟进由 sayProactive 标识", FollowUp.SOURCE == "来自任务跟进")
        // RC03：消耗必须带本次 Trigger 的 grantId+taskId+cardId 凭据（按 taskId 的旧 API 恒为 false）。
        val cred = triggered.auth
        assertTrue(cred.grantId.isNotBlank())
        assertTrue(e.markShown(cred.grantId, cred.taskId, cred.cardId))
        assertTrue("同一任务同一时间只触发一次", e.evaluate(listOf(f.task), f.state) is FollowUp.Decision.Skip)
    }

    @Test fun revokeAndRevokeAll() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        e.revoke("t1")
        assertTrue(e.authorizations().isEmpty())
        assertTrue(e.evaluate(listOf(f.task), f.state) is FollowUp.Decision.Skip)
        e.grant(f.task, "A")
        e.revokeAll()
        assertTrue(e.authorizations().isEmpty())
        assertTrue(e.evaluate(listOf(f.task), f.state) is FollowUp.Decision.Skip)
    }

    @Test fun editPostponeCompleteDeleteInvalidateAuthorization() {
        val f = Fixture()
        val e = f.engine()
        val variations = listOf(
            listOf(f.task.copy(title = "记得买燕麦奶")),   // 编辑
            listOf(f.task.copy(due = f.task.due + 86_400_000)), // 延期一天
            listOf(f.task.copy(done = true)),             // 完成
            emptyList(),                                  // 删除
        )
        for (tasks in variations) {
            e.grant(f.task, "A")
            assertEquals(1, e.authorizations().size)
            e.syncWithTasks(tasks)
            assertTrue("内容/到期/完成/删除变化后旧授权必须失效", e.authorizations().isEmpty())
            assertTrue(e.evaluate(tasks, f.state) is FollowUp.Decision.Skip)
        }
        // 单独 invalidate 路径
        e.grant(f.task, "A")
        e.invalidate("t1")
        assertTrue(e.authorizations().isEmpty())
    }

    @Test fun quietHours22To07() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        for (minute in listOf(22 * 60, 23 * 60, 0, 6 * 60 + 59, 1439)) {
            f.minute = minute
            assertEquals("安静时段 minute=$minute", FollowUp.Decision.Skip("quiet"), e.evaluate(listOf(f.task), f.state))
        }
        for (minute in listOf(7 * 60, 12 * 60, 21 * 60 + 59)) {
            f.minute = minute
            f.store.setLastProactiveAt(0L)
            f.store.counts.clear()
            f.store.save(e.authorizations().map { it.copy(lastTriggeredAt = 0L, dismissed = false) })
            val fresh = f.engine()
            val d = fresh.evaluate(listOf(f.task), f.state)
            assertTrue("非安静时段 minute=$minute 应可触发", d is FollowUp.Decision.Trigger)
            val a = (d as FollowUp.Decision.Trigger).auth
            assertTrue(fresh.markShown(a.grantId, a.taskId, a.cardId))
        }
    }

    @Test fun cooldownSharedWithProactiveGreeting() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        e.onProactiveShown()
        assertEquals("主动问候后 30 分钟内不叠加跟进",
            FollowUp.Decision.Skip("cooldown"), e.evaluate(listOf(f.task), f.state))
        f.now += FollowUp.DEFAULT_COOLDOWN_MS - 1
        assertEquals(FollowUp.Decision.Skip("cooldown"), e.evaluate(listOf(f.task), f.state))
        f.now += 1
        val d = e.evaluate(listOf(f.task), f.state)
        assertTrue(d is FollowUp.Decision.Trigger)
        val a = (d as FollowUp.Decision.Trigger).auth
        assertTrue(e.markShown(a.grantId, a.taskId, a.cardId))
        // 自定义冷却（不低于 30 分钟）
        val e60 = f.engine(cooldownMs = 60 * 60_000L)
        f.now += 30 * 60_000L
        assertEquals(FollowUp.Decision.Skip("cooldown"), e60.evaluate(listOf(f.task), f.state))
    }

    @Test fun dailyCapTwoIncludingRestart() {
        val f = Fixture()
        val tasks = listOf(
            f.task,
            f.task.copy(id = "t2", title = "记得交报告"),
            f.task.copy(id = "t3", title = "记得打电话"),
        )
        val e = f.engine()
        tasks.forEach { e.grant(it, "A") }
        val d1 = e.evaluate(tasks, f.state)
        assertTrue(d1 is FollowUp.Decision.Trigger)
        val a1 = (d1 as FollowUp.Decision.Trigger).auth
        assertTrue(e.markShown(a1.grantId, a1.taskId, a1.cardId))
        f.now += FollowUp.DEFAULT_COOLDOWN_MS
        val d2 = e.evaluate(tasks, f.state)
        assertTrue(d2 is FollowUp.Decision.Trigger)
        val a2 = (d2 as FollowUp.Decision.Trigger).auth
        assertTrue(e.markShown(a2.grantId, a2.taskId, a2.cardId))
        f.now += FollowUp.DEFAULT_COOLDOWN_MS
        assertEquals("每日最多 2 次", FollowUp.Decision.Skip("daily_cap"), e.evaluate(tasks, f.state))
        // 模拟重启：新 Engine 读同一 Store，计数与 lastTriggeredAt 仍在
        val restarted = f.engine()
        assertEquals(FollowUp.Decision.Skip("daily_cap"), restarted.evaluate(tasks, f.state))
        f.day = "2026-01-02"
        f.now += 86_400_000L
        // RC03：evaluate 命中即进程内预占（in_flight），同一 now 的第二次 evaluate 会 Skip；
        // 这里保留原断言意图（跨天恢复配额、已触发任务仍不重复、轮到 t3），取本次 Trigger 结果。
        val crossDay = restarted.evaluate(tasks, f.state)
        assertTrue("跨天恢复配额，但已触发任务仍不重复", crossDay is FollowUp.Decision.Trigger)
        assertEquals("已触发的 t1/t2 不重复，应轮到 t3", "t3", (crossDay as FollowUp.Decision.Trigger).auth.taskId)
    }

    @Test fun crossCardNeverTriggers() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        assertEquals(FollowUp.Decision.Skip("card_mismatch"), e.evaluate(listOf(f.task), f.state.copy(activeCardId = "B")))
        assertEquals(FollowUp.Decision.Skip("no_card"), e.evaluate(listOf(f.task), f.state.copy(activeCardId = null)))
        // 当前卡是 B 时 A 的授权不触发；切回 A 仍可触发
        val d = e.evaluate(listOf(f.task), f.state)
        assertTrue(d is FollowUp.Decision.Trigger)
        val a = (d as FollowUp.Decision.Trigger).auth
        assertTrue(e.markShown(a.grantId, a.taskId, a.cardId))
        // 两个角色各有一条授权：只触发当前角色那条
        val t2 = f.task.copy(id = "t2", title = "喝水")
        e.grant(t2, "B")
        f.now += FollowUp.DEFAULT_COOLDOWN_MS
        val d2 = e.evaluate(listOf(f.task, t2), f.state)
        assertTrue(d2 is FollowUp.Decision.Skip) // A 的唯一授权已触发，B 的不匹配
    }

    @Test fun duplicateTriggerAndSessionGate() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        val t2 = f.task.copy(id = "t2", title = "喝水")
        e.grant(t2, "A")
        val d = e.evaluate(listOf(f.task, t2), f.state.copy(sessionId = 100L))
        assertTrue(d is FollowUp.Decision.Trigger)
        val first = d as FollowUp.Decision.Trigger
        assertTrue(e.markShown(first.auth.grantId, first.auth.taskId, first.auth.cardId))
        f.store.setLastProactiveAt(0L) // 单独测 session 去重
        val next = e.evaluate(listOf(f.task, t2), f.state.copy(sessionId = 100L))
        assertTrue("同一前台 session 不重复弹已展示的 t1，但另一条未触发任务可触发",
            next is FollowUp.Decision.Trigger && (next as FollowUp.Decision.Trigger).auth.taskId == "t2")
        val second = next as FollowUp.Decision.Trigger
        assertTrue(e.markShown(second.auth.grantId, second.auth.taskId, second.auth.cardId))
        assertTrue(e.evaluate(listOf(f.task, t2), f.state.copy(sessionId = 100L)) is FollowUp.Decision.Skip)
        f.now += FollowUp.DEFAULT_COOLDOWN_MS
        assertTrue("已触发授权跨 session 也不重复",
            e.evaluate(listOf(f.task, t2), f.state.copy(sessionId = 101L)) is FollowUp.Decision.Skip)
    }

    @Test fun thirtyBlockedStatesMirrorPrototype() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        val s = f.state
        val denied: List<Pair<String, FollowUp.State>> = listOf(
            "background" to s.copy(foreground = false),
            "no_card" to s.copy(activeCardId = null),
            "busy" to s.copy(busy = true),
            "speaking" to s.copy(speaking = true),
            "recording" to s.copy(recording = true),
            "focus" to s.copy(focus = true),
            "panel" to s.copy(panel = true),
            "card_mismatch" to s.copy(activeCardId = "B"),
        )
        for ((reason, state) in denied) {
            assertEquals(reason, FollowUp.Decision.Skip(reason), e.evaluate(listOf(f.task), state))
        }
        // 安静时段 / 冷却 / 每日上限 / 到期未至 / 内容变化 各态组合 ≥30 项拦截断言
        var blocked = denied.size
        for (minute in listOf(0, 60, 180, 300, 419, 1320, 1380, 1439)) {
            f.minute = minute
            assertTrue(e.evaluate(listOf(f.task), s) is FollowUp.Decision.Skip)
            blocked++
        }
        f.minute = 720
        for (delta in listOf(0L, 1L, 60_000L, FollowUp.DEFAULT_COOLDOWN_MS - 1)) {
            f.now = 1_700_000_000_000L + delta
            f.store.setLastProactiveAt(1_700_000_000_000L)
            assertTrue(e.evaluate(listOf(f.task), s) is FollowUp.Decision.Skip)
            blocked++
        }
        f.store.setLastProactiveAt(0L)
        f.now = 1_700_000_000_000L
        for (change in listOf(
            f.task.copy(due = f.now + 86_400_000L),
            f.task.copy(title = "改过标题"),
            f.task.copy(done = true),
            f.task.copy(note = true),
            f.task.copy(id = "other"),
        )) {
            assertTrue(e.evaluate(listOf(change), s) is FollowUp.Decision.Skip)
            blocked++
        }
        // 每日上限按 dayKey(f.now)（即当前时间戳换算的本地日期）计数
        val capDay = java.time.Instant.ofEpochMilli(1_700_000_000_000L)
            .atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
        f.store.setTodayCount(capDay, FollowUp.MAX_PER_DAY)
        assertTrue(e.evaluate(listOf(f.task), s) is FollowUp.Decision.Skip)
        blocked++
        f.store.setTodayCount(capDay, 0)
        f.minute = 1320
        for (extra in listOf(s.copy(busy = true), s.copy(focus = true), s.copy(panel = true), s.copy(recording = true))) {
            assertTrue(e.evaluate(listOf(f.task), extra) is FollowUp.Decision.Skip)
            blocked++
        }
        f.minute = 720
        f.now = 1_700_000_000_000L
        f.store.setLastProactiveAt(0L)
        assertTrue("覆盖 ≥30 个拦截状态", blocked >= 30)
        f.now = 1_700_000_000_000L
        f.store.setLastProactiveAt(0L)
        assertTrue(e.evaluate(listOf(f.task), s) is FollowUp.Decision.Trigger)
    }

    /** 授权仅存私有文件；Book.encode / Facts.encode 导出 JSON 不含任何授权字段。 */
    @Test fun authorizationsNeverLeakIntoExport() {
        val f = Fixture()
        val e = f.engine()
        e.grant(f.task, "A")
        val raw = FollowUpCodec.encode(e.authorizations())
        assertTrue(raw.contains("fake-token-free-task") == false)
        val decoded = FollowUpCodec.decode(raw)
        assertEquals(1, decoded.size)
        assertEquals("t1", decoded.single().taskId)
        assertEquals("A", decoded.single().cardId)
        assertEquals("记得买牛奶", decoded.single().title)

        val exported = Book.encode(listOf(Item("记得买牛奶", f.now))) +
            Facts.encode("A", listOf(com.livetts.android.space.Fact("记得买牛奶")))
        for (forbidden in listOf("authorization", "followup", "careCard", "grantedAt", "lastTriggeredAt", "dismissed")) {
            assertFalse("导出不得包含 $forbidden", exported.contains(forbidden, ignoreCase = true))
        }
    }

    // ---------------------------------------------------------------- RC02 DS-03
    @Test fun dayKeyMustUseProvidedTimestamp() {
        // 对照 audit Check.java：dayKey 若忽略传入时间戳（恒返回今天），
        // 「明天到期」的任务会被提前触发。生产接线已改为按时间戳换算。
        val f = Fixture()
        val tomorrow = f.now + 86_400_000L
        val eng = f.engine()
        val task = FollowUp.Task("t2", "买菜", tomorrow, false, false)
        assertTrue(eng.grant(task, "card", f.now - 1000))
        val state = FollowUp.State("card", foreground = true)
        assertTrue("明天到期任务今天不得触发", eng.evaluate(listOf(task), state, f.now) is FollowUp.Decision.Skip)
        val d = eng.evaluate(listOf(task), state.copy(sessionId = state.sessionId + 1), tomorrow + 3_600_000L)
        assertTrue("到期当天应触发，实际=" + d.toString(), d is FollowUp.Decision.Trigger)
    }
    @Test fun canOfferGatesExtendToDraftingModelLoadingSwitching() {
        val f = Fixture()
        val eng = f.engine()
        val task = FollowUp.Task("t3", "买菜", f.now - 3600_000, false, false)
        assertTrue(eng.grant(task, "card", f.now - 1000))
        val base = FollowUp.State("card", foreground = true)
        assertTrue(eng.evaluate(listOf(task), base, f.now) is FollowUp.Decision.Trigger)
        for (gate in listOf(
            base.copy(drafting = true),
            base.copy(modelLoading = true),
            base.copy(switchingCard = true),
        )) {
            val d = eng.evaluate(listOf(task), gate, f.now)
            assertTrue("门 " + gate.toString() + " 应拦截，实际=" + d.toString(), d is FollowUp.Decision.Skip)
        }
    }
    @Test fun unifiedSensitiveFilterCoversTraditionalAndEnglish() {
        for (v in listOf("密碼", "驗證碼", "API Key", "password", "银行卡")) {
            assertTrue("敏感词「" + v + "」必须拦截", FollowUp.isSensitive(v))
        }
        assertFalse(FollowUp.isSensitive("买菜做饭"))
    }
}
