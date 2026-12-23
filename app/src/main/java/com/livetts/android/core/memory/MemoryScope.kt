package com.livetts.android.core.memory

import android.content.Context
import com.livetts.android.core.CardStore

/**
 * 「当前角色卡」与记忆存储的对应关系（UI / 对话页共用）。
 *
 * 有活动卡 → 用它的 id（记忆文件就在 `filesDir/cards/<id>/` 卡目录里）；
 * 没有活动卡（默认人格（无角色卡））→ 用 [MemoryPrompt.BUILTIN_CARD_ID] 隐藏目录。
 * 对话层另有 ConversationController 自己持有的 cardId：一轮开始时捕获，回复途中
 * 切卡也只写回发起时那张卡。
 */
object MemoryScope {

    fun cardId(context: Context): String {
        val active = MemoryFiles.sanitizeCardId(CardStore.activeId(context))
        return active.ifEmpty { MemoryPrompt.BUILTIN_CARD_ID }
    }

    fun cardName(context: Context): String {
        val id = cardId(context)
        if (id == MemoryPrompt.BUILTIN_CARD_ID) return "默认（无角色卡）"
        return CardStore.list(context).firstOrNull { it.id == id }?.name ?: id
    }
}
