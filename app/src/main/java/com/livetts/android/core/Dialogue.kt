package com.livetts.android.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import org.json.JSONArray
import org.json.JSONObject

/**
 * Session history is private to a character and lives only in this process.
 *
 * RC04 DS-14：每轮对话同时把「最近对话」落盘到该角色的 `companion_<card>` 偏好（键 `chat`，
 * 最多 20 轮、每侧最多 120 字），供陪伴空间「最近对话」只读展示与清空（对齐鸿蒙
 * CardHistory / RecentChatPanel 语义）。只写本机偏好，不联网、不进入提示词；
 * 清空只删 `chat` 键与内存会话，不动记忆/日记/计划/提醒（见 executeRecentClear）。
 *
 * 记忆抽取（B1）也挂在这里：每轮 record 之后调用 [Companion.onTurnRecorded]，
 * 任何失败都静默吞掉，绝不打断对话。测试中未绑定 Context 时自动跳过落盘/抽取。
 */
internal class Dialogue(val cardId: String? = null) {
    data class Turn(val user: String, val jp: String, val zh: String, val at: Long = 0L)
    val turns = MutableStateFlow<List<Turn>>(emptyList())
    private val context = MutableStateFlow<List<Turn>>(emptyList())
    fun forgetContext() { context.value=emptyList() }
    /** 清空本会话的对话记录与上下文（仅内存；落盘清空见 Companion.clearRecent / executeRecentClear）。 */
    fun clear() { turns.value = emptyList(); context.value = emptyList() }
    fun record(user: String, jp: String, zh: String) {
        if (jp.isBlank() && zh.isBlank()) return
        val turn = Turn(user, jp, zh, System.currentTimeMillis())
        context.update { (it + turn).takeLast(2) }
        turns.update { (it + turn).takeLast(50) }
        // 最近对话落盘 + B1 记忆抽取：失败静默，绝不打断对话
        runCatching { com.livetts.android.core.Companion.onTurnRecorded(cardId, turn) }
    }
    fun prompt(input: String): String {
        val prior = context.value
        if (prior.isEmpty()) return input
        return prior.joinToString("\n", postfix = "\n用户：$input") {
            "用户：${it.user.take(100)}\n角色：${it.zh.ifBlank { it.jp }.take(100)}"
        }
    }
    companion object {
        private val sessions = linkedMapOf<String?, Dialogue>()
        @Synchronized fun forCard(id: String?): Dialogue = sessions.getOrPut(id) { Dialogue(id) }
        @Synchronized fun remove(id: String) { sessions.remove(id) }
        /** 清空某角色的内存会话（不创建新会话）；落盘由调用方按需清。 */
        @Synchronized fun forget(id: String?) { sessions[id]?.clear() }
        /** 清空全部角色的内存会话（含内置）。 */
        @Synchronized fun forgetAll() { sessions.values.forEach { it.clear() } }
    }
}

/**
 * 「最近对话」落盘格式：`{"schema":"livetts.chat/1","turns":[{"user","jp","zh","at"}]}`。
 * 解码失败返回空列表并标记 `ok=false`（调用方不得静默丢弃原文：append 时先隔离到 `chat_quarantine`）。
 */
internal object RecentChatCodec {
    const val SCHEMA = "livetts.chat/1"
    data class Decoded(val turns: List<Dialogue.Turn>, val ok: Boolean)
    fun encode(turns: List<Dialogue.Turn>): String {
        val arr = JSONArray()
        turns.forEach { t ->
            arr.put(JSONObject().put("user", t.user).put("jp", t.jp).put("zh", t.zh).put("at", t.at))
        }
        return JSONObject().put("schema", SCHEMA).put("turns", arr).toString()
    }
    fun decodeResult(raw: String?): Decoded {
        if (raw == null) return Decoded(emptyList(), true)
        return try {
            val o = JSONObject(raw)
            if (o.optString("schema") != SCHEMA) return Decoded(emptyList(), false)
            val a = o.getJSONArray("turns")
            val out = mutableListOf<Dialogue.Turn>()
            for (i in 0 until a.length()) {
                val x = a.optJSONObject(i) ?: continue
                val user = x.optString("user", "")
                val jp = x.optString("jp", "")
                val zh = x.optString("zh", "")
                val at = x.optLong("at", 0L)
                if (user.isEmpty() && jp.isEmpty() && zh.isEmpty()) continue
                out.add(Dialogue.Turn(clip(user), clip(jp), clip(zh), at))
            }
            Decoded(out.takeLast(Companion.RECENT_MAX_TURNS), true)
        } catch (_: Exception) { Decoded(emptyList(), false) }
    }
    fun decode(raw: String?): List<Dialogue.Turn> = decodeResult(raw).turns
    fun append(
        turns: List<Dialogue.Turn>,
        turn: Dialogue.Turn,
        maxTurns: Int = Companion.RECENT_MAX_TURNS,
        maxChars: Int = Companion.RECENT_MAX_CHARS,
    ): List<Dialogue.Turn> {
        val row = Dialogue.Turn(clip(turn.user, maxChars), clip(turn.jp, maxChars), clip(turn.zh, maxChars), turn.at)
        return (turns + row).takeLast(maxTurns)
    }
    private fun clip(s: String, max: Int = Companion.RECENT_MAX_CHARS): String =
        if (s.length <= max) s else s.substring(0, max)
}
