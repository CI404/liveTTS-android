package com.livetts.android.core.memory

import java.io.File

/**
 * 记忆 / 历史的注入上限与拼装原料。
 *
 * ---------------------------------------------------------------------------
 * 为什么注入 user 前缀而不是 system（与鸿蒙 2.0.1 一致）
 * ---------------------------------------------------------------------------
 * docs/ASSISTANT_MEMORY.md §4.2 明确把记忆段放在 user 消息前缀里，理由是：
 * system + few-shot 是 warm KV 快照的边界（Android 见 `LlamaNative` 的 warm block，
 * 按 system 指纹缓存）。记忆每轮都可能变，放进 system 会让每轮都重建快照、
 * 退化成全量 prefill（真机约几十秒）。放在 user 前缀则快照照常复用，只多 prefill
 * 这一小段动态文本。所以这里的「注入」产出的是 user 前缀片段，不是 system。
 *
 * ---------------------------------------------------------------------------
 * 2048 token 预算
 * ---------------------------------------------------------------------------
 * `LlamaNative.DEFAULT_N_CTX = 2048`。动态注入按「字符 + 保守 token 估算」双重封顶：
 *  - 记忆段（[MemoryStore]）：≤150 字、估算 ≤200 token、最多 6 条事实；
 *  - 最近对话（[CardHistory]）：≤90 字，只取最近 2 轮、每侧 16 字；
 *  - 两段合计（[fitBlocks]）：≤[MAX_INJECTION_CHARS] 字、估算 ≤[MAX_INJECTION_TOKENS] token，
 *    超出时先丢历史段、保记忆段。
 * 实测构造下两段合计 ≤241 字；按 [MemoryStore.estimateTokens] 的保守估算（非 ASCII 每字
 * 1 token、ASCII 词/标点逐个算）不超过 300 token，远小于 2048。system 是静态的、
 * 输出上限 48 token，剩余预算留给情境与用户输入。
 *
 * state / 日记只在记忆面板展示，不进 prompt（规范 §4 与鸿蒙 Index.syncPersonaCardContext
 * 只注入 memory + history；文档没有要求把关系值或日记喂给模型）。
 */
object MemoryPrompt {

    /**
     * 没有活动角色卡时（默认人格（无角色卡））的记忆归属目录。
     * 前导点让 `CardStore.list()` 自然跳过它，且 `.lcard` 的 id 规则 `[a-z0-9_-]` 不可能生成这个 id。
     */
    const val BUILTIN_CARD_ID: String = ".builtin"

    /** 动态注入合计字符上限：记忆段 150 + 换行 1 + 历史段 90 = 241。 */
    const val MAX_INJECTION_CHARS: Int =
        MemoryStore.MAX_PROMPT_CHARS + 1 + CardHistory.MAX_PROMPT_CHARS

    /** 动态注入合计估算 token 上限：记忆段 ≤200 + 历史段 ≤90 = 290，留 10 余量。 */
    const val MAX_INJECTION_TOKENS: Int = 300

    /**
     * 两段合计预算的兜底：各自 builder 已保证不超限，这里再按合计封顶一次。
     * 记忆优先；历史放不下就整段省略（不截半行，避免把「最近的对话」标题留下却没有内容）。
     */
    fun fitBlocks(memoryBlock: String?, historyBlock: String?): Pair<String, String> {
        val rawMem = memoryBlock?.trim().orEmpty()
        val mem = if (rawMem.length <= MemoryStore.MAX_PROMPT_CHARS &&
            MemoryStore.estimateTokens(rawMem) <= MemoryStore.MAX_PROMPT_TOKENS
        ) {
            rawMem
        } else {
            MemoryFiles.clampText(rawMem, MemoryStore.MAX_PROMPT_CHARS)
        }
        val rawHis = historyBlock?.trim().orEmpty()
        // 历史段自身也有 90 字硬上限；超限说明调用方传了未封顶的文本，整段省略。
        val his = if (rawHis.length <= CardHistory.MAX_PROMPT_CHARS) rawHis else ""
        val chars = mem.length + (if (mem.isNotEmpty()) 1 else 0) + his.length
        val tokens = MemoryStore.estimateTokens(mem) + MemoryStore.estimateTokens(his)
        val keepHistory = his.isNotEmpty() && chars <= MAX_INJECTION_CHARS && tokens <= MAX_INJECTION_TOKENS
        return mem to if (keepHistory) his else ""
    }

    fun memoryBlock(filesDir: File, cardId: String): String = MemoryStore.promptBlock(filesDir, cardId)

    fun historyBlock(filesDir: File, cardId: String): String = CardHistory.promptBlock(filesDir, cardId)

    /** 从磁盘读当前卡的两段并套用合计预算；任一段为空时返回空串。 */
    fun blocksOf(filesDir: File, cardId: String): Pair<String, String> =
        fitBlocks(memoryBlock(filesDir, cardId), historyBlock(filesDir, cardId))
}
