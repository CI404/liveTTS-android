package com.livetts.android.core

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Collections
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * RC03 DS-01｜P1 任务跟进授权生命周期回归（扩展 RC02 audit `Check.java` 的场景）。
 *
 * 覆盖：
 *  - 旧授权回调不消耗新授权（A→B 跨角色 / 同角色撤销重授权），旧回调也不释放新预占；
 *  - 每次 grant 生成唯一不可复用的 grantId；
 *  - 重复回调幂等（todayCount 只 +1）；并发 markShown 只成功一次；
 *  - 并发 evaluate 同授权只触发一次（进程级 in-flight 预占，跨 Engine 实例）；
 *  - 展示失败/未上屏不消耗、释放预占后可重试；展示并消耗后重启不重复；
 *  - 切卡/后台不消耗且释放预占（授权保留），被打断仍算展示；
 *  - 导入/回退（revokeAll 语义）同 id 同内容也不继承授权；
 *  - 多 Engine 读写同一 Store 一致；v1 文件迁移稳定（不复活已触发授权）。
 */
class FollowUpAuthTest {

    private class SharedStore : FollowUp.Store {
        @Volatile var list: List<FollowUp.Authorization> = emptyList()
        @Volatile var lastProactive: Long = 0L
        val counts = java.util.concurrent.ConcurrentHashMap<String, Int>()
        override fun load() = list
        override fun save(newList: List<FollowUp.Authorization>) { list = newList }
        override fun lastProactiveAt() = lastProactive
        override fun setLastProactiveAt(at: Long) { lastProactive = at }
        override fun todayCount(day: String) = counts[day] ?: 0
        override fun setTodayCount(day: String, count: Int) { counts[day] = count }
    }

    private class Fixture(
        val store: SharedStore = SharedStore(),
        var now: Long = 1_700_000_000_000L,
        var minute: Int = 12 * 60,
    ) {
        fun engine() = FollowUp.Engine(
            store, { now }, { minute }, ::dayKeyOf,
            FollowUp.QUIET_START, FollowUp.QUIET_END, FollowUp.DEFAULT_COOLDOWN_MS, FollowUp.MAX_PER_DAY,
        )
        val task = FollowUp.Task("t1", "记得买牛奶", now - 3600_000, false, false)
        val state = FollowUp.State(activeCardId = "A")
    }

    /** 进程级预占不持久化；每个用例前后清空，保证用例隔离（等价于一次干净进程）。 */
    @Before fun clearProcessState() { FollowUpRuntime.pending.clear() }
    @After fun clearProcessStateAfter() { FollowUpRuntime.pending.clear() }

    private fun trigger(
        engine: FollowUp.Engine,
        tasks: List<FollowUp.Task>,
        state: FollowUp.State,
        now: Long,
    ): FollowUp.Authorization {
        val d = engine.evaluate(tasks, state, now)
        assertTrue("应触发，实际=$d", d is FollowUp.Decision.Trigger)
        return (d as FollowUp.Decision.Trigger).auth
    }

    // ------------------------------------------------------------------ 1. 旧回调不消耗新授权
    @Test fun oldCallbackAfterRegrantToOtherCardDoesNotConsumeNewAuthorization() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 10_000))
        // A 获得授权并触发提醒，但朗读尚未结束（此时未 markShown、lastTriggeredAt 仍为 0）。
        val old = trigger(e, listOf(f.task), f.state, f.now)
        assertEquals("A", old.cardId)
        // 撤销并重新授权给 B（同 taskId，新 Authorization）。
        e.revoke("t1")
        assertTrue(e.grant(f.task, "B", f.now + 1))
        val grantedB = e.authorizations().single()
        assertEquals("B", grantedB.cardId)
        assertNotEquals("重新授权必须生成新的 grantId", old.grantId, grantedB.grantId)

        // A 的迟到回调（旧 grantId+旧 taskId+旧 cardId）不得消耗 B，也不得释放 B 的预占。
        assertFalse(e.markShown(old.grantId, old.taskId, old.cardId, f.now + 2))
        // 旧 taskId-only API 恒为 false（保留给旧代码编译，不再消耗）。
        @Suppress("DEPRECATION")
        assertFalse(e.markShown(old.taskId, f.now + 2))
        // 用旧 grantId 伪装新角色 cardId 也无效（三元组必须全部匹配当前授权）。
        assertFalse(e.markShown(old.grantId, old.taskId, "B", f.now + 2))

        val after = e.authorizations().single()
        assertFalse("new B authorization consumed by A callback=false", after.dismissed)
        assertEquals(0L, after.lastTriggeredAt)
        assertEquals("B", after.cardId)
        assertEquals("旧回调不得污染每日计数", 0, f.store.todayCount(dayKeyOf(f.now + 2)))
        assertEquals("旧回调不得写共享冷却", 0L, f.store.lastProactiveAt())

        // B 仍可正常触发，且只能用新凭据消耗。
        val b = trigger(e, listOf(f.task), f.state.copy(activeCardId = "B"), f.now + 3)
        assertEquals(grantedB.grantId, b.grantId)
        assertTrue(e.markShown(b.grantId, b.taskId, b.cardId, f.now + 4))
        assertEquals(1, f.store.todayCount(dayKeyOf(f.now + 4)))
        assertTrue(e.authorizations().single().dismissed)
    }

    @Test fun revokeAndRegrantSameCardInvalidatesOldCallback() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 10_000))
        val old = trigger(e, listOf(f.task), f.state, f.now)
        e.revoke("t1")
        assertTrue(e.grant(f.task, "A", f.now + 1))
        val fresh = e.authorizations().single()
        assertNotEquals(old.grantId, fresh.grantId)

        assertFalse(e.markShown(old.grantId, old.taskId, old.cardId, f.now + 2))
        assertFalse(e.authorizations().single().dismissed)

        val a = trigger(e, listOf(f.task), f.state, f.now + 3)
        assertEquals(fresh.grantId, a.grantId)
        assertTrue(e.markShown(a.grantId, a.taskId, a.cardId, f.now + 4))
        // 旧回调仍然无效；新回调重复调用幂等 false。
        assertFalse(e.markShown(old.grantId, old.taskId, old.cardId, f.now + 5))
        assertFalse(e.markShown(a.grantId, a.taskId, a.cardId, f.now + 6))
        assertTrue(e.authorizations().single().dismissed)
        assertEquals(f.now + 4, e.authorizations().single().lastTriggeredAt)
        assertEquals(1, f.store.todayCount(dayKeyOf(f.now + 6)))
    }

    @Test fun staleCallbackCannotReleaseOrCorruptNewGrantReservation() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 10_000))
        val old = trigger(e, listOf(f.task), f.state, f.now)
        e.revoke("t1")
        assertTrue(e.grant(f.task, "B", f.now + 1))
        val b = trigger(e, listOf(f.task), f.state.copy(activeCardId = "B"), f.now + 2)
        assertNotEquals(old.grantId, b.grantId)

        // 旧凭据不得消耗、不得释放新授权预占（即使 cardId 伪装成 B）。
        assertFalse(e.markShown(old.grantId, old.taskId, old.cardId, f.now + 3))
        assertFalse(e.markShown(old.grantId, old.taskId, "B", f.now + 3))
        assertFalse(e.releasePending(old.grantId, old.taskId, old.cardId))
        assertEquals(
            "新授权的预占必须完好",
            FollowUp.Decision.Skip("in_flight"),
            e.evaluate(listOf(f.task), f.state.copy(activeCardId = "B"), f.now + 4),
        )
        assertFalse(e.authorizations().single().dismissed)

        assertTrue(e.markShown(b.grantId, b.taskId, b.cardId, f.now + 5))
        assertTrue(e.authorizations().single().dismissed)
    }

    // ------------------------------------------------------------------ 2. grantId 唯一
    @Test fun everyGrantGetsUniqueNonReusableGrantId() {
        val f = Fixture()
        val e = f.engine()
        val ids = linkedSetOf<String>()
        repeat(6) { i ->
            assertTrue(e.grant(f.task, if (i % 2 == 0) "A" else "B", f.now + i))
            val a = e.authorizations().single()
            assertTrue(a.grantId.isNotBlank())
            UUID.fromString(a.grantId) // 合法 UUID 格式
            assertEquals("一任务仅一条授权", 1, e.authorizations().count { it.taskId == f.task.id })
            ids += a.grantId
        }
        assertEquals("重复授权不得复用 grantId", 6, ids.size)
        val last = e.authorizations().single()
        assertNotEquals(ids.first(), last.grantId)
        // 旧凭据无法消耗最后一次授权。
        assertFalse(e.markShown(ids.first(), f.task.id, "A", f.now + 10))
        assertFalse(e.authorizations().single().dismissed)
        // 不同任务各自唯一。
        assertTrue(e.grant(f.task.copy(id = "t2", title = "喝水"), "A", f.now + 11))
        val all = e.authorizations().map { it.grantId }
        assertEquals(2, all.toSet().size)
        assertTrue(all.all { it.isNotBlank() })
    }

    // ------------------------------------------------------------------ 3. 幂等 / 并发
    @Test fun duplicateCallbackIsIdempotent() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val a = trigger(e, listOf(f.task), f.state, f.now)
        assertTrue(e.markShown(a.grantId, a.taskId, a.cardId, f.now + 1))
        val day = dayKeyOf(f.now + 1)
        assertEquals(1, f.store.todayCount(day))
        assertEquals(f.now + 1, f.store.lastProactiveAt())
        for (k in 2..5) {
            assertFalse("重复回调必须返回 false", e.markShown(a.grantId, a.taskId, a.cardId, f.now + k.toLong()))
        }
        assertEquals("重复回调 todayCount 只 +1", 1, f.store.todayCount(day))
        assertEquals("重复回调不得刷新冷却", f.now + 1, f.store.lastProactiveAt())
        val saved = e.authorizations().single()
        assertTrue(saved.dismissed)
        assertEquals(f.now + 1, saved.lastTriggeredAt)
    }

    @Test fun concurrentMarkShownOnlyOneSucceedsAndCountsOnce() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val a = trigger(e, listOf(f.task), f.state, f.now)

        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val success = AtomicInteger()
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        try {
            repeat(threads) {
                pool.execute {
                    val engine = f.engine()
                    ready.countDown()
                    try {
                        start.await()
                        if (engine.markShown(a.grantId, a.taskId, a.cardId, f.now + 10)) success.incrementAndGet()
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue("线程未就绪", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue("线程未完成", done.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertTrue("并发异常: $failures", failures.isEmpty())
        assertEquals("并发 markShown 只能成功一次", 1, success.get())
        assertEquals("todayCount 只 +1", 1, f.store.todayCount(dayKeyOf(f.now + 10)))
        assertTrue(e.authorizations().single().dismissed)
    }

    @Test fun concurrentEvaluateOfSameAuthorizationTriggersOnce() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))

        val threads = 8
        val pool = Executors.newFixedThreadPool(threads)
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val done = CountDownLatch(threads)
        val triggers = AtomicInteger()
        val winner = AtomicReference<FollowUp.Authorization?>()
        val skips = Collections.synchronizedList(mutableListOf<String>())
        val failures = Collections.synchronizedList(mutableListOf<Throwable>())
        try {
            repeat(threads) {
                pool.execute {
                    val engine = f.engine()
                    ready.countDown()
                    try {
                        start.await()
                        when (val d = engine.evaluate(listOf(f.task), f.state, f.now)) {
                            is FollowUp.Decision.Trigger -> {
                                triggers.incrementAndGet()
                                winner.set(d.auth)
                            }
                            is FollowUp.Decision.Skip -> skips += d.reason
                        }
                    } catch (t: Throwable) {
                        failures += t
                    } finally {
                        done.countDown()
                    }
                }
            }
            assertTrue("线程未就绪", ready.await(5, TimeUnit.SECONDS))
            start.countDown()
            assertTrue("线程未完成", done.await(10, TimeUnit.SECONDS))
        } finally {
            pool.shutdownNow()
        }
        assertTrue("并发异常: $failures", failures.isEmpty())
        assertEquals("同一授权并发 evaluate 只能 Trigger 一次", 1, triggers.get())
        assertEquals("其余必须因 in_flight 跳过", threads - 1, skips.count { it == "in_flight" })
        val a = winner.get()
        assertNotNull(a)
        // 同一 Store 上另一个 Engine 仍看到预占。
        assertEquals(
            FollowUp.Decision.Skip("in_flight"),
            f.engine().evaluate(listOf(f.task), f.state, f.now + 1),
        )
        // 只有用 winner 的凭据才能消耗。
        assertTrue(e.markShown(a!!.grantId, a.taskId, a.cardId, f.now + 2))
        assertEquals(1, f.store.todayCount(dayKeyOf(f.now + 2)))
        assertEquals(f.now + 2, f.store.lastProactiveAt())
    }

    // ------------------------------------------------------------------ 4. 展示失败 / 重试 / 重启
    @Test fun failedDeliveryDoesNotConsumeAndCanRetry() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val a = trigger(e, listOf(f.task), f.state, f.now)

        // 气泡未上屏（sink 缺失等）：调用方释放预占；错误凭据不得释放别人的预占。
        assertFalse(e.releasePending(a.grantId, a.taskId, "B"))
        assertFalse(e.releasePending("bogus", a.taskId, a.cardId))
        assertFalse(e.releasePending("", a.taskId, a.cardId))
        assertEquals(
            "释放之前预占仍在",
            FollowUp.Decision.Skip("in_flight"),
            e.evaluate(listOf(f.task), f.state, f.now + 1),
        )
        assertTrue(e.releasePending(a.grantId, a.taskId, a.cardId))
        assertFalse("重复释放返回 false", e.releasePending(a.grantId, a.taskId, a.cardId))

        val untouched = e.authorizations().single()
        assertFalse("未展示不得消耗", untouched.dismissed)
        assertEquals(0L, untouched.lastTriggeredAt)
        assertEquals(0, f.store.todayCount(dayKeyOf(f.now)))
        assertEquals(0L, f.store.lastProactiveAt())

        // 可重试：同一授权（同一 grantId）再次触发。
        val again = trigger(e, listOf(f.task), f.state, f.now + 2)
        assertEquals(a.grantId, again.grantId)

        // 凭据不完整/错误绝不能消耗，也不能释放预占。
        assertFalse(e.markShown(a.grantId, a.taskId, "B", f.now + 3))
        assertFalse(e.markShown(a.grantId, "other", a.cardId, f.now + 3))
        assertFalse(e.markShown("other", a.taskId, a.cardId, f.now + 3))
        assertFalse(e.markShown("", a.taskId, a.cardId, f.now + 3))
        assertFalse(e.markShown(a.taskId, f.now + 3)) // 旧 taskId-only API
        assertFalse(e.authorizations().single().dismissed)
        assertEquals(
            "错误回调不得释放预占",
            FollowUp.Decision.Skip("in_flight"),
            e.evaluate(listOf(f.task), f.state, f.now + 4),
        )
        // 正确凭据才消耗。
        assertTrue(e.markShown(a.grantId, a.taskId, a.cardId, f.now + 5))
        assertTrue(e.authorizations().single().dismissed)
        assertEquals(f.now + 5, e.authorizations().single().lastTriggeredAt)
    }

    @Test fun consumedAuthorizationDoesNotRetriggerAcrossRestart() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val a = trigger(e, listOf(f.task), f.state, f.now)

        // 未展示、进程被杀：lastTriggeredAt 未落盘；进程内预占随进程消失 -> 重启后可再次触发。
        FollowUpRuntime.pending.clear()
        val restartedBeforeDelivery = f.engine()
        val retry = trigger(restartedBeforeDelivery, listOf(f.task), f.state, f.now + 1)
        assertEquals(a.grantId, retry.grantId)
        assertEquals("未展示前授权保持有效", 0, f.store.todayCount(dayKeyOf(f.now + 1)))

        // 真正展示并消耗，落盘为 v2。
        assertTrue(restartedBeforeDelivery.markShown(retry.grantId, retry.taskId, retry.cardId, f.now + 2))
        val persisted = FollowUpCodec.encode(restartedBeforeDelivery.authorizations())
        assertTrue("v2 必须写出 grantId", persisted.contains("\"grantId\":\"" + retry.grantId + "\""))
        assertTrue("v2 版本号", persisted.contains("\"version\":2"))

        // 模拟重启：清掉进程内预占，从落盘的 JSON 重新读出（新 Store / 新 Engine）。
        FollowUpRuntime.pending.clear()
        val store2 = SharedStore()
        store2.list = FollowUpCodec.decode(persisted)
        val restarted = FollowUp.Engine(
            store2, { f.now + 100_000L }, { f.minute }, ::dayKeyOf,
            FollowUp.QUIET_START, FollowUp.QUIET_END, FollowUp.DEFAULT_COOLDOWN_MS, FollowUp.MAX_PER_DAY,
        )
        assertEquals(
            "已展示消耗的授权重启后不得重复触发",
            FollowUp.Decision.Skip("no_eligible_task"),
            restarted.evaluate(listOf(f.task), f.state, f.now + 100_000L),
        )
        val reloaded = restarted.authorizations().single()
        assertTrue(reloaded.dismissed)
        assertEquals(f.now + 2, reloaded.lastTriggeredAt)
        assertEquals(retry.grantId, reloaded.grantId)
    }

    @Test fun releasedReservationBlocksLateCallbackConsumption() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val a = trigger(e, listOf(f.task), f.state, f.now)
        // 投递被取消/展示失败：释放预占（授权保留）。
        assertTrue(e.releasePending(a.grantId, a.taskId, a.cardId))
        // 迟到的"展示成功"回调（凭据完全正确）也不得消耗已无活跃预占的授权。
        assertFalse(e.markShown(a.grantId, a.taskId, a.cardId, f.now + 1))
        assertFalse(e.markShown(a.grantId, a.taskId, a.cardId, f.state, f.now + 2))
        val cur = e.authorizations().single()
        assertFalse("无活跃预占的迟到回调不得消耗", cur.dismissed)
        assertEquals(0L, cur.lastTriggeredAt)
        assertEquals(0, f.store.todayCount(dayKeyOf(f.now + 2)))
        assertEquals(0L, f.store.lastProactiveAt())
        // 重新触发（重新预占）后才可消耗；grantId 仍是同一个。
        val again = trigger(e, listOf(f.task), f.state, f.now + 3)
        assertEquals(a.grantId, again.grantId)
        assertTrue(e.markShown(again.grantId, again.taskId, again.cardId, f.now + 4))
        assertTrue(e.authorizations().single().dismissed)
        assertEquals(1, f.store.todayCount(dayKeyOf(f.now + 4)))
    }

    // ------------------------------------------------------------------ 5. 切卡 / 后台 / 打断
    @Test fun switchingCardOrGoingBackgroundKeepsAuthorizationAndReleasesReservation() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))

        // 切卡：evaluate 之后、回调之前切到 B -> state 重载拒绝消耗并释放预占。
        val a = trigger(e, listOf(f.task), f.state, f.now)
        assertFalse(e.markShown(a.grantId, a.taskId, a.cardId, FollowUp.State(activeCardId = "B"), f.now + 1))
        var cur = e.authorizations().single()
        assertFalse("切卡不得消耗", cur.dismissed)
        assertEquals(0L, cur.lastTriggeredAt)
        assertEquals(0, f.store.todayCount(dayKeyOf(f.now + 1)))
        // 预占已释放：切回 A 可再次触发（同一 grantId，授权未被破坏）。
        val a2 = trigger(e, listOf(f.task), f.state, f.now + 2)
        assertEquals(a.grantId, a2.grantId)

        // 后台：回调时 foreground=false -> 不消耗、释放预占。
        assertFalse(
            e.markShown(a2.grantId, a2.taskId, a2.cardId, f.state.copy(foreground = false), f.now + 3),
        )
        cur = e.authorizations().single()
        assertFalse("后台不得消耗", cur.dismissed)
        assertEquals(0L, cur.lastTriggeredAt)
        assertEquals(0, f.store.todayCount(dayKeyOf(f.now + 3)))

        // 回到前台：同一授权再次触发；被用户打断（朗读提前结束）但仍在当前角色前台 -> 算展示。
        val a3 = trigger(e, listOf(f.task), f.state, f.now + 4)
        assertEquals(a.grantId, a3.grantId)
        assertTrue(e.markShown(a3.grantId, a3.taskId, a3.cardId, f.state, f.now + 5))
        cur = e.authorizations().single()
        assertTrue(cur.dismissed)
        assertEquals(f.now + 5, cur.lastTriggeredAt)
        assertEquals(1, f.store.todayCount(dayKeyOf(f.now + 5)))
    }

    // ------------------------------------------------------------------ 6. 导入 / 回退
    @Test fun replacedBookDoesNotInheritAuthorizationEvenWithIdenticalTask() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val old = trigger(e, listOf(f.task), f.state, f.now)

        // Plans 普通保存（同内容）：syncWithTasks 保留授权（既有行为，仅变化的任务失效）。
        e.syncWithTasks(listOf(f.task))
        assertEquals(1, e.authorizations().size)
        assertEquals(old.grantId, e.authorizations().single().grantId)

        // 导入/回退整本替换：FollowUpCoordinator.onBookReplaced 的底层入口 = revokeAll。
        e.revokeAll()
        assertTrue("整本替换后不得继承任何授权", e.authorizations().isEmpty())
        assertEquals(0, f.store.todayCount(dayKeyOf(f.now)))

        // 同 id、同标题、同 due 重新授权：全新 grantId；旧回调不得命中。
        assertTrue(e.grant(f.task, "A", f.now + 1))
        val fresh = e.authorizations().single()
        assertNotEquals(old.grantId, fresh.grantId)
        assertFalse(e.markShown(old.grantId, old.taskId, old.cardId, f.now + 2))
        assertFalse(e.authorizations().single().dismissed)

        // 新授权可正常触发并消耗。
        val a = trigger(e, listOf(f.task), f.state, f.now + 3)
        assertEquals(fresh.grantId, a.grantId)
        assertTrue(e.markShown(a.grantId, a.taskId, a.cardId, f.now + 4))
    }

    // ------------------------------------------------------------------ 7. 多 Engine 一致性
    @Test fun multipleEngineInstancesShareAuthorizationState() {
        val f = Fixture()
        val e1 = f.engine()
        val e2 = f.engine()
        assertTrue(e1.grant(f.task, "A", f.now - 1000))
        assertEquals("另一个 Engine 立即读到同一 Store 的授权", 1, e2.authorizations().size)

        val a1 = trigger(e1, listOf(f.task), f.state, f.now)
        // e2 看到 e1 的进程级预占，不得重复触发。
        assertEquals(
            FollowUp.Decision.Skip("in_flight"),
            e2.evaluate(listOf(f.task), f.state, f.now),
        )
        // e2 用 e1 拿到的凭据成功消耗（同一 Store、同一授权、成功只一次）。
        assertTrue(e2.markShown(a1.grantId, a1.taskId, a1.cardId, f.now + 1))
        assertFalse(e2.markShown(a1.grantId, a1.taskId, a1.cardId, f.now + 1))
        assertTrue(e1.authorizations().single().dismissed)

        // 冷却期过后，e1 也不再触发已消耗授权。
        val later = f.now + 1 + FollowUp.DEFAULT_COOLDOWN_MS
        assertEquals(
            FollowUp.Decision.Skip("no_eligible_task"),
            e1.evaluate(listOf(f.task), f.state, later),
        )
        // e2 revoke 后 e1 立即看不到。
        assertTrue(e1.grant(f.task.copy(id = "t2", title = "喝水"), "A", later + 1))
        assertEquals("t1 的已消耗记录仍在，t2 新增一条", 2, e1.authorizations().size)
        e2.revoke("t2")
        assertTrue(e1.authorizations().none { it.taskId == "t2" })
    }

    // ------------------------------------------------------------------ 8. v1 迁移
    @Test fun v1FileMigratesWithStableGrantIds() {
        val f = Fixture()
        val raw = "{\"version\":1,\"authorizations\":[{\"taskId\":\"t1\",\"cardId\":\"A\"," +
            "\"title\":\"记得买牛奶\",\"due\":${f.now - 3600_000},\"grantedAt\":${f.now - 10_000}," +
            "\"dismissed\":false,\"lastTriggeredAt\":0}]}"
        val a = FollowUpCodec.decode(raw).single()
        val b = FollowUpCodec.decode(raw).single()
        assertTrue("v1 记录必须派生出非空 grantId", a.grantId.isNotBlank())
        assertTrue("v1 派生 id 带 v1- 前缀", a.grantId.startsWith("v1-"))
        assertEquals("同一 v1 文件多次 load 必须得到同一 grantId（不得每次变新）", a.grantId, b.grantId)
        assertEquals("旧字段一条不丢", "t1", a.taskId)
        assertEquals("A", a.cardId)
        assertEquals("记得买牛奶", a.title)
        assertEquals(f.now - 3600_000, a.due)
        assertEquals(f.now - 10_000, a.grantedAt)

        // v1 未触发授权：能用派生 grantId 触发并消耗，消耗后以 v2 把 id 落盘。
        val store = SharedStore()
        store.list = listOf(a)
        val e = FollowUp.Engine(
            store, { f.now }, { f.minute }, ::dayKeyOf,
            FollowUp.QUIET_START, FollowUp.QUIET_END, FollowUp.DEFAULT_COOLDOWN_MS, FollowUp.MAX_PER_DAY,
        )
        val auth = trigger(e, listOf(f.task), f.state, f.now)
        assertEquals(a.grantId, auth.grantId)
        assertFalse(e.markShown("v1-wrong", auth.taskId, auth.cardId, f.now + 1))
        assertTrue(e.markShown(auth.grantId, auth.taskId, auth.cardId, f.now + 2))
        val saved = FollowUpCodec.encode(e.authorizations())
        assertTrue("下次保存以 v2 落盘", saved.contains("\"version\":2"))
        assertTrue("派生 grantId 落盘", saved.contains(auth.grantId))
        val reloaded = FollowUpCodec.decode(saved).single()
        assertEquals(auth.grantId, reloaded.grantId)
        assertTrue(reloaded.dismissed)
        assertEquals(f.now + 2, reloaded.lastTriggeredAt)

        // v1 已触发授权（dismissed / lastTriggeredAt>0）：迁移后 grantId 稳定且不会复活。
        val triggeredRaw = raw
            .replace("\"dismissed\":false", "\"dismissed\":true")
            .replace("\"lastTriggeredAt\":0", "\"lastTriggeredAt\":${f.now - 5000}")
        val t1 = FollowUpCodec.decode(triggeredRaw).single()
        val t2 = FollowUpCodec.decode(triggeredRaw).single()
        assertEquals(t1.grantId, t2.grantId)
        assertTrue(t1.dismissed)
        val store2 = SharedStore()
        store2.list = listOf(t1)
        val e2 = FollowUp.Engine(
            store2, { f.now }, { f.minute }, ::dayKeyOf,
            FollowUp.QUIET_START, FollowUp.QUIET_END, FollowUp.DEFAULT_COOLDOWN_MS, FollowUp.MAX_PER_DAY,
        )
        assertTrue(
            "已触发的 v1 授权不得因迁移复活",
            e2.evaluate(listOf(f.task), f.state, f.now) is FollowUp.Decision.Skip,
        )
    }

    // ------------------------------------------------------------------ 9. 日语台词（B3 朗读无声修复）
    @Test fun japaneseProactiveLineIsNonEmptyAndCarriesTaskTitle() {
        val f = Fixture()
        val e = f.engine()
        assertTrue(e.grant(f.task, "A", f.now - 1000))
        val a = trigger(e, listOf(f.task), f.state, f.now)
        val jp = FollowUp.jaLine(a)
        assertTrue("日语台词不能为空（sayProactive 的 ja 声线读 jp，空则跳过朗读）", jp.isNotBlank())
        assertTrue("日语台词应包含任务标题", jp.contains(a.title))
        assertTrue("应含日语假名（供日语声线合成）", jp.any { it in '\u3040'..'\u30FF' })
        assertEquals("纯函数、确定性", jp, FollowUp.jaLine(a))
        assertTrue("模板应保持自然日语问句", jp.contains("覚えてる") && jp.contains("やってみる"))
        // 中文标题也按同一模板嵌入（不依赖角色/语言，纯函数）。
        val jp2 = FollowUp.jaLine(a.copy(title = "买菜"))
        assertTrue(jp2.isNotBlank() && jp2.contains("买菜"))
        assertTrue(jp2.any { it in '\u3040'..'\u30FF' })
    }
}

private fun dayKeyOf(t: Long): String =
    java.time.Instant.ofEpochMilli(t).atZone(java.time.ZoneId.systemDefault()).toLocalDate().toString()
