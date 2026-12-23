package com.livetts.android.core.memory

import java.util.concurrent.CopyOnWriteArrayList

/**
 * 「某张卡的记忆 / 状态 / 日记刚落盘」的进程内通知。
 *
 * 对话落盘在后台线程（convo / LlmSession 轮询线程），Compose 状态只能在主线程写，
 * 所以这里只负责线程安全地转告「哪张卡变了」，由监听方（记忆面板）自己 post 回主线程刷新。
 * 只通知当前仍展示的卡（由调用方比对 cardId），旧卡数据照常写盘但不影响新卡 UI。
 */
object MemoryEvents {

    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()

    fun addListener(listener: (String) -> Unit): () -> Unit {
        listeners.add(listener)
        return { listeners.remove(listener) }
    }

    fun notifyChanged(cardId: String) {
        for (listener in listeners) {
            runCatching { listener(cardId) }
        }
    }
}
