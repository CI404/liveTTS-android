package com.livetts.android.core.memory

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** 最近对话里的一轮（user / assistant 都是纯文本）。 */
data class ChatTurn(val user: String, val assistant: String, val at: Long)

/** 单张卡的 `history.json`。 */
data class CardHistoryData(
    val version: Int = 1,
    val cardId: String,
    val turns: List<ChatTurn> = emptyList(),
    val updatedAt: Long = 0L,
)

/**
 * 按角色卡隔离的最近对话（对齐 docs/ASSISTANT_MEMORY.md §2.4 与鸿蒙 CardHistory.ets）。
 *
 * 为什么只留最近 2 轮、每侧 16 字：Android 端侧上下文只有 2048 token，历史只用于
 * 「接得上话」；整段注入 ≤90 字（≈90 token），不把长历史塞进每轮 prefill。
 * 清空记忆时一并删除，避免已删除的信息还留在历史里。
 */
object CardHistory {

    const val VERSION: Int = 1
    const val FILE_NAME: String = "history.json"

    /** 磁盘上保留的最近对话轮数。 */
    const val MAX_TURNS: Int = 20

    /** 单轮每侧最大字符数（落盘时裁剪）。 */
    const val MAX_TURN_CHARS: Int = 120

    /** 注入 prompt 时取最近几轮。 */
    const val PROMPT_TURNS: Int = 2

    /** 注入 prompt 时每侧最大字符数。 */
    const val PROMPT_TURN_CHARS: Int = 16

    /** 注入段字符数上限（含标题与换行）。 */
    const val MAX_PROMPT_CHARS: Int = 90

    const val PROMPT_HEADER: String = "最近的对话（仅作参考）："

    fun sanitizeCardId(raw: String?): String = MemoryFiles.sanitizeCardId(raw)

    fun pathOf(filesDir: File, cardId: String): File? = MemoryFiles.fileOf(filesDir, cardId, FILE_NAME)

    fun empty(cardId: String): CardHistoryData =
        CardHistoryData(version = VERSION, cardId = MemoryFiles.sanitizeCardId(cardId))

    fun clampText(raw: String?, max: Int): String = MemoryFiles.clampCollapsed(raw, max)

    /** 只读：缺失 / 损坏降级为空，不创建文件。 */
    fun load(filesDir: File, cardId: String): CardHistoryData = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        if (id.isEmpty()) return@synchronized empty(cardId)
        val root = MemoryFiles.parseObject(MemoryFiles.read(pathOf(filesDir, id))) ?: return@synchronized empty(id)
        val turns = ArrayList<ChatTurn>()
        val arr = root.optJSONArray("turns")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val raw = arr.optJSONObject(i) ?: continue
                val user = MemoryFiles.clampCollapsed(MemoryFiles.stringOrNull(raw, "user"), MAX_TURN_CHARS)
                if (user.isEmpty()) continue
                val assistant = MemoryFiles.clampCollapsed(MemoryFiles.stringOrNull(raw, "assistant"), MAX_TURN_CHARS)
                turns.add(ChatTurn(user, assistant, MemoryFiles.longOrNull(raw, "at") ?: 0L))
            }
            while (turns.size > MAX_TURNS) turns.removeAt(0)
        }
        CardHistoryData(
            version = VERSION,
            cardId = id,
            turns = turns,
            updatedAt = MemoryFiles.longOrNull(root, "updatedAt") ?: 0L,
        )
    }

    fun save(filesDir: File, cardId: String, data: CardHistoryData): Boolean = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        val path = pathOf(filesDir, id) ?: return@synchronized false
        try {
            val root = JSONObject()
            root.put("version", VERSION)
            root.put("cardId", id)
            val arr = JSONArray()
            for (t in data.turns) {
                arr.put(
                    JSONObject()
                        .put("user", t.user)
                        .put("assistant", t.assistant)
                        .put("at", t.at),
                )
            }
            root.put("turns", arr)
            root.put("updatedAt", data.updatedAt)
            MemoryFiles.writeAtomic(path, root.toString(2) + "\n")
        } catch (e: Exception) {
            false
        }
    }

    /** 追加一轮对话（user 为空则忽略）；只保留最近 [MAX_TURNS] 轮。 */
    fun append(
        filesDir: File,
        cardId: String,
        userText: String?,
        assistantText: String?,
        now: Long = 0L,
    ): CardHistoryData = synchronized(MemoryFiles.lock) {
        val t = if (now > 0L) now else System.currentTimeMillis()
        val data = load(filesDir, cardId)
        val user = clampText(userText, MAX_TURN_CHARS)
        if (user.isEmpty()) return@synchronized data
        val turns = ArrayList(data.turns)
        turns.add(ChatTurn(user, clampText(assistantText, MAX_TURN_CHARS), t))
        while (turns.size > MAX_TURNS) turns.removeAt(0)
        val next = data.copy(turns = turns, updatedAt = t)
        save(filesDir, cardId, next)
        next
    }

    /** 由历史数据生成短注入段；没有历史返回空串。整段 ≤ [MAX_PROMPT_CHARS]。 */
    fun promptBlockOf(data: CardHistoryData?): String {
        if (data == null || data.turns.isEmpty()) return ""
        val header = PROMPT_HEADER
        val start = maxOf(0, data.turns.size - PROMPT_TURNS)
        // 从最近一轮往前加（最新优先），最后按时间正序输出。
        val picked = ArrayList<String>()
        var used = header.length
        for (i in data.turns.indices.reversed()) {
            if (i < start) break
            val turn = data.turns[i]
            val u = clampText(turn.user, PROMPT_TURN_CHARS)
            if (u.isEmpty()) continue
            val a = clampText(turn.assistant, PROMPT_TURN_CHARS)
            val line = "用户：" + u + if (a.isNotEmpty()) " → 她：$a" else ""
            if (used + 1 + line.length > MAX_PROMPT_CHARS) break
            picked.add(line)
            used += 1 + line.length
        }
        if (picked.isEmpty()) return ""
        picked.reverse()
        return header + "\n" + picked.joinToString("\n")
    }

    fun promptBlock(filesDir: File, cardId: String): String = promptBlockOf(load(filesDir, cardId))

    /** 用户清空记忆时一并清空最近对话。 */
    fun clear(filesDir: File, cardId: String) {
        synchronized(MemoryFiles.lock) {
            MemoryFiles.deleteQuietly(pathOf(filesDir, cardId))
        }
    }
}
