package com.livetts.android.reminder

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 一次性提醒（`pending`）的解析与过滤。
 *
 * 背景：语音设的"明天早上八点叫我"以前只排进 AlarmManager 不记账 ——
 * 提醒页看不到、也没法取消（真机上一条 09:00 的一次性闹钟挂了一整天）。
 * 这组测试锁住：**旧文件（没有 pending 字段）能读**、**坏条目被跳过**、**过期判定**。
 */
class ReminderStorePendingTest {

    private fun entry(seq: Int, at: Long, text: String = "该起床了") =
        PendingOneShot(seq = seq, at = at, title = "角色提醒", text = text)

    @Test
    fun pendingJsonRoundTrip() {
        val e = entry(7, 1797037200000L, "该起床了")
        val back = PendingOneShot.fromJson(e.toJson())
        assertEquals(e, back)
    }

    @Test
    fun parsePendingAcceptsArray() {
        val root = JSONObject().apply {
            put(
                "pending",
                JSONArray().apply {
                    put(entry(3, 1_000L).toJson())
                    put(entry(5, 2_000L).toJson())
                },
            )
        }
        val list = ReminderStore.parsePending(root)
        assertEquals(2, list.size)
        // 按时间排序（列表按时间展示）
        assertEquals(3, list[0].seq)
        assertEquals(5, list[1].seq)
    }

    @Test
    fun parsePendingMissingFieldIsEmpty() {
        // 老文件：完全没有 pending 字段 → 空列表，不报错
        val root = JSONObject().put("morning", JSONObject().put("hour", 7))
        assertTrue(ReminderStore.parsePending(root).isEmpty())
    }

    @Test
    fun parsePendingSkipsBadEntries() {
        val root = JSONObject().apply {
            put(
                "pending",
                JSONArray().apply {
                    put(JSONObject().put("seq", 1).put("at", 5_000L)) // 正常
                    put(JSONObject().put("seq", -1).put("at", 5_000L)) // seq 非法
                    put(JSONObject().put("seq", 2)) // 缺 at
                    put("not-an-object") // 类型不对
                },
            )
        }
        val list = ReminderStore.parsePending(root)
        assertEquals(1, list.size)
        assertEquals(1, list[0].seq)
    }

    @Test
    fun expiredUsesPlanTime() {
        val now = 1_000_000L
        assertTrue(entry(1, now - 1).expired(now))
        assertFalse(entry(2, now + 60_000).expired(now))
        assertTrue(entry(3, now).expired(now)) // 正好到点也算过期（已错过）
    }

    @Test
    fun fromJsonRejectsMissingAt() {
        assertNull(PendingOneShot.fromJson(JSONObject().put("seq", 1)))
        assertNull(PendingOneShot.fromJson(JSONObject().put("at", 10L)))
    }
}
