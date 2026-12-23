package com.livetts.android.core.nlreminder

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

/**
 * `nl_reminders.json` 的读写与容错（对齐鸿蒙 `files/nl_reminders.json` 的 `{version, records}` 结构）。
 */
class NlReminderStoreTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun record(
        id: Int,
        title: String = "吃药",
        repeat: String = REPEAT_DAILY,
        seq: Int = 3,
    ) = NlReminderRecord(
        id = id, action = ACT_REMINDER, title = title, at = 1_797_300_000_000L, repeat = repeat,
        hour = 8, minute = 0, daysOfWeek = listOf(1, 2, 3, 4, 5, 6, 7), monthDay = 0,
        createdAt = 1_797_200_000_000L, seq = seq, armAt = 0L,
    )

    @Test
    fun recordJsonRoundTrip() {
        val r = record(7).copy(repeat = REPEAT_MONTHLY, monthDay = 15, armAt = 1_797_900_000_000L, seq = -1)
        val back = NlReminderRecord.fromJson(r.toJson())
        assertEquals(r, back)
    }

    @Test
    fun recordMatchesHarmonyFieldNames() {
        val json = record(2).toJson()
        // 鸿蒙侧读的字段一字不改
        assertEquals(2, json.getInt("id"))
        assertEquals("reminder", json.getString("action"))
        assertEquals("吃药", json.getString("title"))
        assertEquals(1_797_300_000_000L, json.getLong("at"))
        assertEquals("daily", json.getString("repeat"))
        assertEquals(8, json.getInt("hour"))
        assertEquals(0, json.getInt("minute"))
        assertEquals(7, json.getJSONArray("daysOfWeek").length())
        assertTrue(json.has("createdAt"))
        // Android 扩展键
        assertEquals(3, json.getInt("seq"))
        assertTrue(json.has("monthDay"))
        assertTrue(json.has("armAt"))
    }

    @Test
    fun fromJsonRejectsBadRecords() {
        assertNull(NlReminderRecord.fromJson(JSONObject()))
        assertNull(NlReminderRecord.fromJson(JSONObject().put("id", -1)))
        assertNotNull(NlReminderRecord.fromJson(JSONObject().put("id", 1)))
        // 缺失字段用宽松默认值；daysOfWeek 里的非法值被丢弃
        val r = NlReminderRecord.fromJson(
            JSONObject().put("id", 5).put(
                "daysOfWeek",
                JSONArray().put(1).put(9).put("x").put(7),
            ),
        )!!
        assertEquals(listOf(1, 7), r.daysOfWeek)
        assertEquals("reminder", r.action)
        assertEquals("none", r.repeat)
        assertEquals(-1, r.seq)
        assertEquals(0L, r.armAt)
    }

    @Test
    fun parseSkipsBadRecordsAndBadJsonReturnsEmpty() {
        val root = JSONObject().apply {
            put("version", 1)
            put(
                "records",
                JSONArray().apply {
                    put(record(1).toJson())
                    put("not-an-object")
                    put(JSONObject().put("id", -5))
                    put(record(2).toJson())
                },
            )
        }
        val list = NlReminderStore.parse(root.toString())
        assertEquals(listOf(1, 2), list.map { it.id })
        // 坏 JSON / 空串 / 非对象 → 空列表，不抛异常
        assertTrue(NlReminderStore.parse("{bad json").isEmpty())
        assertTrue(NlReminderStore.parse("[]").isEmpty())
        assertTrue(NlReminderStore.parse("").isEmpty())
    }

    @Test
    fun fileRoundTripAndAtomicSave() {
        val dir = temp.newFolder("files")
        // 文件不存在 → 空列表、不报错
        val missing = NlReminderStore.load(dir)
        assertTrue(missing.records.isEmpty())
        assertNull(missing.error)

        val records = listOf(record(1), record(2, title = "开会", repeat = REPEAT_NONE, seq = 9))
        assertNull(NlReminderStore.save(dir, records))
        assertTrue(NlReminderStore.fileOf(dir).exists())
        assertFalse(java.io.File(dir, NlReminderStore.FILE_NAME + ".tmp").exists())

        val loaded = NlReminderStore.load(dir)
        assertEquals(records, loaded.records)
        assertNull(loaded.error)

        // 坏文件 → 空列表 + 不崩
        NlReminderStore.fileOf(dir).writeText("{broken", Charsets.UTF_8)
        val broken = NlReminderStore.load(dir)
        assertTrue(broken.records.isEmpty())
    }

    @Test
    fun parseAcceptsHarmonyRecordWithoutAndroidKeys() {
        // 鸿蒙版写的记录：没有 monthDay/seq/armAt，读进来 seq=-1、仍可按标题/时间取消
        val text = """{"version":1,"records":[{"id":42,"action":"alarm","title":"起床","at":1797300000000,
            "repeat":"none","hour":7,"minute":30,"daysOfWeek":[],"createdAt":1797200000000}]}"""
        val recs = NlReminderStore.parse(text)
        assertEquals(1, recs.size)
        val r = recs[0]
        assertEquals(42, r.id)
        assertEquals("alarm", r.action)
        assertEquals("起床", r.title)
        assertEquals("none", r.repeat)
        assertEquals(7, r.hour)
        assertEquals(30, r.minute)
        assertEquals(-1, r.seq)
        assertEquals(0, r.monthDay)
        assertEquals(0L, r.armAt)
    }
}
