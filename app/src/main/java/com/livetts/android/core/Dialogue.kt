package com.livetts.android.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

/** Session history is private to a character and lives only in this process. */
internal class Dialogue {
    data class Turn(val user: String, val jp: String, val zh: String)
    val turns = MutableStateFlow<List<Turn>>(emptyList())
    fun record(user: String, jp: String, zh: String) {
        if (jp.isBlank() && zh.isBlank()) return
        turns.update { (it + Turn(user, jp, zh)).takeLast(50) }
    }
    fun prompt(input: String): String {
        val prior = turns.value.takeLast(2)
        if (prior.isEmpty()) return input
        return prior.joinToString("\n", postfix = "\n用户：$input") {
            "用户：${it.user.take(100)}\n角色：${it.zh.ifBlank { it.jp }.take(100)}"
        }
    }
    companion object {
        private val sessions = linkedMapOf<String?, Dialogue>()
        @Synchronized fun forCard(id: String?): Dialogue = sessions.getOrPut(id) { Dialogue() }
        @Synchronized fun remove(id: String) { sessions.remove(id) }
    }
}
