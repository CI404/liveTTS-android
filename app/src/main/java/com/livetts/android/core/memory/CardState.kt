package com.livetts.android.core.memory

import org.json.JSONObject
import java.io.File

/**
 * 角色状态（`state.json`）：心情 / 关系值 / 对话计数 / 连续天数。
 *
 * 字段与规则对齐 docs/ASSISTANT_MEMORY.md §2.2 与鸿蒙 CardState.ets：
 *  - mood：neutral | happy | shy | angry | sad，来源是回复台词经 [MoodDetector] 得到的结果；
 *  - affinity 0..100：每次完成对话 +1；自然日首次对话 +2；连续第 3 天起每日首聊再 +1，
 *    连续第 7 天起再 +1；间断后 streak 重置为 1；未对话不扣分；
 *  - lastTalkDate / streakDays 按设备本地时区自然日计算。
 */
data class CardStateData(
    val version: Int = 1,
    val cardId: String,
    val mood: String = CardState.MOOD_NEUTRAL,
    val affinity: Int = 0,
    val lastTalkAt: Long = 0L,
    val talkCount: Int = 0,
    val firstTalkAt: Long = 0L,
    val lastTalkDate: String = "",
    val streakDays: Int = 0,
    val updatedAt: Long = 0L,
)

object CardState {

    const val VERSION: Int = 1
    const val FILE_NAME: String = "state.json"
    const val MOOD_NEUTRAL: String = "neutral"
    val MOODS: List<String> = listOf("neutral", "happy", "shy", "angry", "sad")
    const val AFFINITY_MIN: Int = 0
    const val AFFINITY_MAX: Int = 100

    fun sanitizeCardId(raw: String?): String = MemoryFiles.sanitizeCardId(raw)

    fun pathOf(filesDir: File, cardId: String): File? = MemoryFiles.fileOf(filesDir, cardId, FILE_NAME)

    fun empty(cardId: String): CardStateData =
        CardStateData(version = VERSION, cardId = MemoryFiles.sanitizeCardId(cardId))

    fun dateKey(ts: Long): String = MemoryFiles.dateKey(ts)

    fun dayDiff(from: String, to: String): Int = MemoryFiles.dayDiff(from, to)

    fun load(filesDir: File, cardId: String): CardStateData = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        if (id.isEmpty()) return@synchronized empty(cardId)
        val root = MemoryFiles.parseObject(MemoryFiles.read(pathOf(filesDir, id))) ?: return@synchronized empty(id)
        val out = empty(id)
        val mood = MemoryFiles.stringOrNull(root, "mood")
        val affinity = MemoryFiles.longOrNull(root, "affinity")
        val lastTalkAt = MemoryFiles.longOrNull(root, "lastTalkAt")
        val talkCount = MemoryFiles.longOrNull(root, "talkCount")
        val firstTalkAt = MemoryFiles.longOrNull(root, "firstTalkAt")
        val rawDate = MemoryFiles.stringOrNull(root, "lastTalkDate")
        val streak = MemoryFiles.longOrNull(root, "streakDays")
        val updatedAt = MemoryFiles.longOrNull(root, "updatedAt")
        var parsed = out
        if (mood != null && mood in MOODS) parsed = parsed.copy(mood = mood)
        if (affinity != null) {
            parsed = parsed.copy(affinity = affinity.coerceIn(AFFINITY_MIN.toLong(), AFFINITY_MAX.toLong()).toInt())
        }
        if (lastTalkAt != null && lastTalkAt > 0) parsed = parsed.copy(lastTalkAt = lastTalkAt)
        if (talkCount != null && talkCount > 0) parsed = parsed.copy(talkCount = talkCount.toInt())
        if (firstTalkAt != null && firstTalkAt > 0) parsed = parsed.copy(firstTalkAt = firstTalkAt)
        parsed = if (MemoryFiles.isValidDate(rawDate)) {
            parsed.copy(lastTalkDate = rawDate!!)
        } else if (parsed.lastTalkAt > 0) {
            parsed.copy(lastTalkDate = dateKey(parsed.lastTalkAt))
        } else {
            parsed
        }
        if (streak != null && streak > 0) parsed = parsed.copy(streakDays = streak.toInt())
        if (updatedAt != null && updatedAt > 0) parsed = parsed.copy(updatedAt = updatedAt)
        parsed
    }

    fun save(filesDir: File, cardId: String, data: CardStateData): Boolean = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        val path = pathOf(filesDir, id) ?: return@synchronized false
        try {
            val root = JSONObject()
            root.put("version", VERSION)
            root.put("cardId", id)
            root.put("mood", if (data.mood in MOODS) data.mood else MOOD_NEUTRAL)
            root.put("affinity", data.affinity.coerceIn(AFFINITY_MIN, AFFINITY_MAX))
            root.put("lastTalkAt", data.lastTalkAt)
            root.put("talkCount", data.talkCount)
            root.put("firstTalkAt", data.firstTalkAt)
            root.put("lastTalkDate", data.lastTalkDate)
            root.put("streakDays", data.streakDays)
            root.put("updatedAt", data.updatedAt)
            MemoryFiles.writeAtomic(path, root.toString(2) + "\n")
        } catch (e: Exception) {
            false
        }
    }

    /**
     * 记录一次完成的对话：talkCount + 1、更新 lastTalkAt、按规则增加 affinity。
     * mood 可选（回复台词经 [MoodDetector] 得到的情绪；空串 / 非法值保持原心情）。
     */
    fun recordTalk(filesDir: File, cardId: String, mood: String = "", now: Long = 0L): CardStateData =
        synchronized(MemoryFiles.lock) {
            val t = if (now > 0L) now else System.currentTimeMillis()
            val id = MemoryFiles.sanitizeCardId(cardId)
            if (id.isEmpty()) return@synchronized empty(cardId)
            val loaded = load(filesDir, id)
            val today = dateKey(t)
            var streakDays = loaded.streakDays
            var delta: Int
            when {
                loaded.lastTalkDate.isEmpty() -> {
                    streakDays = 1
                    delta = 2
                }
                loaded.lastTalkDate == today -> {
                    delta = 1
                    if (streakDays < 1) streakDays = 1
                }
                else -> {
                    val gap = dayDiff(loaded.lastTalkDate, today)
                    streakDays = if (gap == 1) streakDays + 1 else 1
                    // 新的一天：+2；连续 3 天再 +1；连续 7 天再 +1。
                    delta = 2 + (if (streakDays >= 3) 1 else 0) + (if (streakDays >= 7) 1 else 0)
                }
            }
            val next = loaded.copy(
                mood = if (mood.isNotEmpty() && mood in MOODS) mood else loaded.mood,
                affinity = (loaded.affinity + delta).coerceIn(AFFINITY_MIN, AFFINITY_MAX),
                lastTalkAt = t,
                talkCount = loaded.talkCount + 1,
                firstTalkAt = if (loaded.firstTalkAt <= 0) t else loaded.firstTalkAt,
                lastTalkDate = today,
                streakDays = streakDays,
                updatedAt = t,
            )
            save(filesDir, id, next)
            next
        }

    /**
     * 记录一次台词的最近心情（摸头 / 戳肩这类非对话互动也走这里）。
     * 只在值变化或还没落过盘时写文件，避免每句台词都做一次无谓的 I/O。
     */
    fun observeMood(filesDir: File, cardId: String, mood: String, now: Long = 0L): CardStateData =
        synchronized(MemoryFiles.lock) {
            val t = if (now > 0L) now else System.currentTimeMillis()
            val id = MemoryFiles.sanitizeCardId(cardId)
            if (id.isEmpty() || mood.isEmpty() || mood !in MOODS) return@synchronized load(filesDir, id)
            val loaded = load(filesDir, id)
            if (loaded.updatedAt > 0 && loaded.mood == mood) return@synchronized loaded
            val next = loaded.copy(mood = mood, updatedAt = t)
            save(filesDir, id, next)
            next
        }

    fun moodLabel(mood: String?): String = when (mood) {
        "happy" -> "开心"
        "shy" -> "害羞"
        "angry" -> "有点生气"
        "sad" -> "有点低落"
        else -> "平静"
    }

    fun affinityLabel(affinity: Int): String = when {
        affinity >= 80 -> "挚友"
        affinity >= 55 -> "信赖"
        affinity >= 30 -> "亲近"
        affinity >= 10 -> "熟悉"
        else -> "初识"
    }

    /** 面板里的一行：「她最近：开心 · 亲近 34」。 */
    fun badgeText(state: CardStateData): String =
        "她最近：" + moodLabel(state.mood) + " · " + affinityLabel(state.affinity) + " " + state.affinity

    /** 认识天数（按自然日；没有对话记录返回 0）。 */
    fun daysKnown(state: CardStateData, now: Long = 0L): Int {
        if (state.firstTalkAt <= 0) return 0
        val t = if (now > 0L) now else System.currentTimeMillis()
        val diff = dayDiff(dateKey(state.firstTalkAt), dateKey(t))
        return if (diff >= 0) diff + 1 else 1
    }

    fun clear(filesDir: File, cardId: String) {
        synchronized(MemoryFiles.lock) {
            MemoryFiles.deleteQuietly(pathOf(filesDir, cardId))
        }
    }
}

/**
 * 台词情绪规则（移植自鸿蒙 VitsHost.moodOf：和 Live2D 表情同一套取值）：
 * 按 angry → shy → happy → sad 顺序命中，未命中为 neutral。
 */
object MoodDetector {
    private val ANGRY = Regex("ふん|なによ|ばか|うるさい|遅い")
    private val SHY = Regex("えっ|なっ|てれ|はずかし|…！")
    private val HAPPY = Regex("ありがとう|うれしい|よかった|やった")
    private val SAD = Regex("ごめん|すまない|残念|つらい")

    fun moodOf(text: String?): String {
        val s = text.orEmpty()
        return when {
            ANGRY.containsMatchIn(s) -> "angry"
            SHY.containsMatchIn(s) -> "shy"
            HAPPY.containsMatchIn(s) -> "happy"
            SAD.containsMatchIn(s) -> "sad"
            else -> CardState.MOOD_NEUTRAL
        }
    }
}
