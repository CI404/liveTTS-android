package com.livetts.android.core.memory

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 一天的日记：按本地日期聚合的要点与当天对话轮数。 */
data class DiaryDay(
    val date: String,
    val points: List<String>,
    val talkCount: Int,
    val createdAt: Long,
    val updatedAt: Long,
)

/** 单张卡的 `diary.json`。 */
data class DiaryData(
    val version: Int = 1,
    val cardId: String,
    val days: List<DiaryDay> = emptyList(),
)

/**
 * 每日日记（`diary.json`）—— 纯本地规则，不调用额外模型。
 *
 * 口径对齐 docs/ASSISTANT_MEMORY.md §2.3 与鸿蒙 Diary.ets：
 *  - 每轮完成的真实对话写入一行 ≤40 字要点；寒暄 / 太短用中性占位「随口聊了几句」；
 *  - 同一天要点去重，最多 3 条（超出丢最旧的），talkCount 统计当天全部轮数；
 *  - 磁盘保留最近 [MAX_DAYS] = 14 天，面板只看最近 7 天；
 *  - 没有对话不写文件：load / recent 只读，addTurn 空文本直接忽略。
 *
 * 触发时机：每轮对话完成（回复播完后）由 [MemoryRecorder.recordTurn] 同步调用，
 * 所以「当天日记」在当天第一轮结束后就已生成，并随每轮更新；不需要下次启动补写。
 */
object Diary {

    const val VERSION: Int = 1
    const val FILE_NAME: String = "diary.json"

    /** 磁盘保留天数（文档 §2.3 / 鸿蒙 Diary.MAX_DAYS）；面板展示最近 7 天。 */
    const val MAX_DAYS: Int = 14
    const val MAX_POINTS: Int = 3
    const val MAX_POINT_CHARS: Int = 40
    const val FALLBACK_POINT: String = "随口聊了几句"
    const val RECENT_DAYS: Int = 7

    private val DATE_RE = Regex("^\\d{4}-\\d{2}-\\d{2}$")
    private val GREETING_RE = Regex(
        """^(你好|您好|嗨|哈喽|hello|hi|hey|在吗|在不在|早上好|上午好|中午好|下午好|晚上好|早安|晚安|谢谢|多谢|好的|好|嗯|哦|ok|okay|哈哈+|呵呵|测试|test)[呀啊哦呢吧啦！!。.~～\s]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val LEADING_INTERJECTION_RE = Regex("""^(那个|嗯+|啊+|哦+|诶+|哎+|唉+|喂)[，,、\s]*""")
    private val TRAILING_PUNCT_RE = Regex("""[。.!！?？~～，,、；;]+$""")

    fun sanitizeCardId(raw: String?): String = MemoryFiles.sanitizeCardId(raw)

    fun pathOf(filesDir: File, cardId: String): File? = MemoryFiles.fileOf(filesDir, cardId, FILE_NAME)

    fun empty(cardId: String): DiaryData =
        DiaryData(version = VERSION, cardId = MemoryFiles.sanitizeCardId(cardId))

    fun dateKey(ts: Long): String = MemoryFiles.dateKey(ts)

    fun clampText(raw: String?, max: Int): String = MemoryFiles.clampCollapsed(raw, max)

    /** 只读：缺失 / 损坏降级为空数据，不创建文件。 */
    fun load(filesDir: File, cardId: String): DiaryData = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        if (id.isEmpty()) return@synchronized empty(cardId)
        val root = MemoryFiles.parseObject(MemoryFiles.read(pathOf(filesDir, id))) ?: return@synchronized empty(id)
        val days = ArrayList<DiaryDay>()
        val arr = root.optJSONArray("days")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val raw = arr.optJSONObject(i) ?: continue
                val date = MemoryFiles.stringOrNull(raw, "date")
                if (date == null || !DATE_RE.matches(date)) continue
                val points = ArrayList<String>()
                val rawPoints = raw.optJSONArray("points")
                if (rawPoints != null) {
                    for (j in 0 until rawPoints.length()) {
                        if (points.size >= MAX_POINTS) break
                        val p = clampText(rawPoints.opt(j) as? String, MAX_POINT_CHARS)
                        if (p.isNotEmpty() && p !in points) points.add(p)
                    }
                }
                if (days.any { it.date == date }) continue
                val talkCount = MemoryFiles.longOrNull(raw, "talkCount")
                days.add(
                    DiaryDay(
                        date = date,
                        points = points,
                        talkCount = if (talkCount != null && talkCount > 0) talkCount.toInt() else 0,
                        createdAt = MemoryFiles.longOrNull(raw, "createdAt") ?: 0L,
                        updatedAt = MemoryFiles.longOrNull(raw, "updatedAt") ?: 0L,
                    ),
                )
            }
        }
        days.sortBy { it.date }
        while (days.size > MAX_DAYS) days.removeAt(0)
        DiaryData(version = VERSION, cardId = id, days = days)
    }

    fun save(filesDir: File, cardId: String, data: DiaryData): Boolean = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        val path = pathOf(filesDir, id) ?: return@synchronized false
        try {
            val root = JSONObject()
            root.put("version", VERSION)
            root.put("cardId", id)
            val arr = JSONArray()
            for (d in data.days) {
                arr.put(
                    JSONObject()
                        .put("date", d.date)
                        .put("points", JSONArray(d.points))
                        .put("talkCount", d.talkCount)
                        .put("createdAt", d.createdAt)
                        .put("updatedAt", d.updatedAt),
                )
            }
            root.put("days", arr)
            MemoryFiles.writeAtomic(path, root.toString(2) + "\n")
        } catch (e: Exception) {
            false
        }
    }

    /** 用户一句话 → 日记要点（去掉首尾语气 / 标点；纯寒暄或过短返回空串）。 */
    fun pointOf(userText: String?): String {
        if (userText == null) return ""
        var s = userText.replace('\u3000', ' ').replace(Regex("\\s+"), " ").trim()
        s = LEADING_INTERJECTION_RE.replace(s, "").trim()
        if (s.length < 2 || GREETING_RE.matches(s)) return ""
        s = TRAILING_PUNCT_RE.replace(s, "").trim()
        if (s.length < 2) return ""
        if (s.length > MAX_POINT_CHARS) s = s.substring(0, MAX_POINT_CHARS - 1) + "…"
        return s
    }

    /**
     * 追加一轮对话到当天日记。空文本不写文件；没有可记要点时用中性占位。
     * 同一天超过 3 条要点丢最旧的；超过 14 天丢最旧的一天。
     */
    fun addTurn(filesDir: File, cardId: String, userText: String?, now: Long = 0L): DiaryData =
        synchronized(MemoryFiles.lock) {
            val t = if (now > 0L) now else System.currentTimeMillis()
            val id = MemoryFiles.sanitizeCardId(cardId)
            val data = load(filesDir, id)
            if (id.isEmpty() || userText == null || userText.isBlank()) return@synchronized data
            val date = dateKey(t)
            val point = pointOf(userText)
            val usePoint = if (point.isNotEmpty()) point else FALLBACK_POINT
            val days = ArrayList(data.days)
            val existing = days.indexOfFirst { it.date == date }
            val day = if (existing >= 0) {
                days[existing]
            } else {
                DiaryDay(date = date, points = emptyList(), talkCount = 0, createdAt = t, updatedAt = t)
            }
            val points = ArrayList(day.points)
            if (usePoint !in points) {
                if (points.size >= MAX_POINTS) points.removeAt(0)
                points.add(usePoint)
            }
            val nextDay = day.copy(points = points, talkCount = day.talkCount + 1, updatedAt = t)
            if (existing >= 0) days[existing] = nextDay else days.add(nextDay)
            days.sortBy { it.date }
            while (days.size > MAX_DAYS) days.removeAt(0)
            val next = data.copy(days = days)
            save(filesDir, id, next)
            next
        }

    /** 最近 n 天日记（新的在前）；只读，不创建文件。 */
    fun recent(filesDir: File, cardId: String, n: Int = RECENT_DAYS): List<DiaryDay> {
        val data = load(filesDir, cardId)
        val limit = if (n > 0) n else RECENT_DAYS
        return data.days.asReversed().take(limit)
    }

    fun clear(filesDir: File, cardId: String) {
        synchronized(MemoryFiles.lock) {
            MemoryFiles.deleteQuietly(pathOf(filesDir, cardId))
        }
    }
}
