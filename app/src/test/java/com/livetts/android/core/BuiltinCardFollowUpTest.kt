package com.livetts.android.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * RC03 集成实测补的回归：全新安装（内置 HK416，`CardStore.activeId()==null`）也能授权任务跟进。
 * 授权绑定稳定角色 id `.builtin`，与 MainActivity 每轮传入的 `FollowUp.State.activeCardId` 一致。
 */
class BuiltinCardFollowUpTest {
    private class MemStore : FollowUp.Store {
        var rows: List<FollowUp.Authorization> = emptyList()
        var last = 0L
        var counts = mutableMapOf<String, Int>()
        override fun load() = rows
        override fun save(list: List<FollowUp.Authorization>) { rows = list }
        override fun lastProactiveAt() = last
        override fun setLastProactiveAt(at: Long) { last = at }
        override fun todayCount(day: String) = counts[day] ?: 0
        override fun setTodayCount(day: String, count: Int) { counts[day] = count }
    }

    @Test fun builtinCardKeyIsStableAndFollowUpCanBeGrantedAndShown() {
        assertEquals(".builtin", FollowUp.cardKey(null))
        assertEquals("card_a", FollowUp.cardKey("card_a"))
        val store = MemStore()
        val now = 1_700_000_000_000L
        val engine = FollowUp.Engine(store, { now }, { 720 }, { "2026-01-01" })
        val key = FollowUp.cardKey(null)
        val task = FollowUp.Task("t1", "买菜", now - 1000, false, false)
        assertTrue(engine.grant(task, key, now - 5000))
        assertEquals(".builtin", store.rows.single().cardId)
        val state = FollowUp.State(activeCardId = key)
        val decision = engine.evaluate(listOf(task), state, now)
        assertTrue(decision is FollowUp.Decision.Trigger)
        val auth = (decision as FollowUp.Decision.Trigger).auth
        // 交付时刻复核用同一个 key → 能消耗；重复回调幂等返回 false，todayCount 不重复 +1
        assertTrue(engine.markShown(auth.grantId, auth.taskId, auth.cardId, state, now))
        assertEquals(false, engine.markShown(auth.grantId, auth.taskId, auth.cardId, state, now))
        assertTrue(store.rows.single().dismissed)
        assertEquals(1, store.todayCount("2026-01-01"))

        // 状态不符（旧调用方未映射内置角色，activeCardId=null）：拒绝且释放预占、授权保留
        val task2 = FollowUp.Task("t2", "买水", now - 1000, false, false)
        assertTrue(engine.grant(task2, key, now - 5000))
        val later = now + FollowUp.DEFAULT_COOLDOWN_MS + 1_000
        val d2 = engine.evaluate(listOf(task2), state, later) as FollowUp.Decision.Trigger
        assertEquals(false, engine.markShown(d2.auth.grantId, d2.auth.taskId, d2.auth.cardId,
            FollowUp.State(activeCardId = null), later))
        assertEquals(false, store.rows.first { it.taskId == "t2" }.dismissed)
    }
}
