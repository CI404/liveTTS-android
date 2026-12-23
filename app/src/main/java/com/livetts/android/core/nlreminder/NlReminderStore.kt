package com.livetts.android.core.nlreminder

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/**
 * 一条由自然语言提醒创建的记录（`filesDir/nl_reminders.json`）。
 *
 * 为什么自己记一份：Android 的 AlarmManager 只能按 PendingIntent 身份取消，没有「按标题/时间查」。
 * 用户说「取消吃药提醒」「取消明天7点的闹钟」时，只能靠创建时留下的索引找到 pending seq / 再排闹钟。
 * **只索引 NL 服务创建的提醒**，绝不碰三个固定槽位（requestCode 1000+id）和旧的一次性提醒。
 *
 * 字段与鸿蒙 `NLReminder.ets` 的 `NlReminderRecord` 对齐：id / action / title / at / repeat / hour /
 * minute / daysOfWeek / createdAt；Android 追加 `monthDay`（每月重复）、`seq`（当前对应的
 * `reminders.json` pending 序号，-1 = 暂未排 pending）、`armAt`（长周期重复的「再排」闹钟时刻，0 = 无）。
 */
data class NlReminderRecord(
    val id: Int,
    val action: String,
    val title: String,
    /** 下一次触发时刻（epoch ms）；重复规则会随每次触发更新 */
    val at: Long,
    val repeat: String,
    val hour: Int,
    val minute: Int,
    val daysOfWeek: List<Int>,
    val monthDay: Int = 0,
    val createdAt: Long = 0L,
    /** 当前对应的 `PendingOneShot.seq`；-1 = 无 pending（长周期重复只挂了再排闹钟） */
    val seq: Int = -1,
    /** 长周期重复（下一次 > 7 天）的再排闹钟时刻；0 = 无 */
    val armAt: Long = 0L,
) {
    fun isRepeating(): Boolean = repeat != REPEAT_NONE

    fun toJson(): JSONObject = JSONObject().apply {
        put("id", id)
        put("action", action)
        put("title", title)
        put("at", at)
        put("repeat", repeat)
        put("hour", hour)
        put("minute", minute)
        put("daysOfWeek", JSONArray().apply { daysOfWeek.forEach { put(it) } })
        put("createdAt", createdAt)
        // ---- Android 扩展键（鸿蒙只读已知字段，未知键忽略）----
        put("monthDay", monthDay)
        put("seq", seq)
        put("armAt", armAt)
    }

    companion object {
        /** 坏条目返回 null（不打死整张表）。字段沿用鸿蒙的宽松默认口径。 */
        fun fromJson(o: JSONObject): NlReminderRecord? {
            val id = o.optInt("id", -1)
            if (id < 0) return null
            val days = ArrayList<Int>()
            val arr = o.optJSONArray("daysOfWeek")
            if (arr != null) {
                for (k in 0 until arr.length()) {
                    val d = arr.optInt(k, -1)
                    if (d in 1..7) days.add(d)
                }
            }
            return NlReminderRecord(
                id = id,
                action = o.optString("action", ACT_REMINDER),
                title = o.optString("title", ""),
                at = o.optLong("at", 0L),
                repeat = o.optString("repeat", REPEAT_NONE),
                hour = o.optInt("hour", -1),
                minute = o.optInt("minute", -1),
                daysOfWeek = days,
                monthDay = o.optInt("monthDay", 0),
                createdAt = o.optLong("createdAt", 0L),
                seq = o.optInt("seq", -1),
                armAt = o.optLong("armAt", 0L),
            )
        }
    }
}

/**
 * `files/nl_reminders.json` 的读写（`{ version: 1, records: [...] }`）。
 *
 * 约定：
 *  - 文件坏了/缺失 → 空列表（顶多丢「取消」索引），不崩、不覆盖用户文件；
 *  - 写：先写 `.tmp` 再 rename（原子），失败返回人话错误；调用方只在成功时追加记录；
 *  - 与鸿蒙同名同结构，鸿蒙记录读进来也能用（缺 seq 视为 -1，取消按标题/时间仍能匹配）。
 */
object NlReminderStore {
    const val FILE_NAME: String = "nl_reminders.json"

    fun fileOf(filesDir: File): File = File(filesDir, FILE_NAME)

    data class LoadResult(val records: List<NlReminderRecord>, val error: String?)

    fun load(filesDir: File): LoadResult {
        val f = fileOf(filesDir)
        if (!f.exists()) return LoadResult(emptyList(), null)
        return try {
            val text = f.readText(Charsets.UTF_8)
            LoadResult(parse(text), null)
        } catch (t: Throwable) {
            LoadResult(emptyList(), "读 $FILE_NAME 失败：${t.message}")
        }
    }

    /** 解析整份 JSON；坏 JSON / 非对象返回空列表（不抛异常）。 */
    fun parse(text: String): List<NlReminderRecord> {
        val root = try {
            JSONObject(text.removePrefix("\uFEFF").trim())
        } catch (t: Throwable) {
            return emptyList()
        }
        val arr = root.optJSONArray("records") ?: return emptyList()
        val out = ArrayList<NlReminderRecord>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            NlReminderRecord.fromJson(o)?.let { out.add(it) }
        }
        return out
    }

    fun encode(records: List<NlReminderRecord>): String {
        val root = JSONObject()
        root.put("version", 1)
        root.put("records", JSONArray().apply { records.forEach { put(it.toJson()) } })
        return root.toString()
    }

    /** 原子写；返回 null = 成功，否则人话错误。 */
    fun save(filesDir: File, records: List<NlReminderRecord>): String? {
        val target = fileOf(filesDir)
        val tmp = File(target.parentFile, FILE_NAME + ".tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                out.write(encode(records).toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return "写 $FILE_NAME 失败：无法替换旧文件"
            }
            null
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            "写 $FILE_NAME 失败：${t.message}"
        }
    }
}
