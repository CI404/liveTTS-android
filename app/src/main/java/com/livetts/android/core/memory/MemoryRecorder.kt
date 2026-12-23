package com.livetts.android.core.memory

import java.io.File

/**
 * 一轮对话完成后的统一落盘入口：最近对话 → 记忆抽取/摘要 → 当天日记 → 角色状态。
 *
 * 只在正常完成的一轮对话后调用（回复已生成并播完）；意图 / 技能直答、没有模型的
 * 降级回复、长按摸头戳肩都不调用（与鸿蒙 §3.1 一致）。
 * 每个 Store 自己吞掉 IO / JSON 异常并降级，这里再兜一层：落盘失败绝不影响对话。
 * 小文件 I/O（毫秒级）在对话线程 / 轮询线程里同步做，不占主线程。
 */
object MemoryRecorder {

    /** 记录一轮完成的对话；返回是否至少走完了四步（失败只影响数据，不抛异常）。 */
    fun recordTurn(
        filesDir: File,
        cardId: String,
        userText: String?,
        replyJp: String?,
        replyZh: String?,
        now: Long = 0L,
    ): Boolean {
        if (userText.isNullOrBlank() || MemoryFiles.sanitizeCardId(cardId).isEmpty()) return false
        return try {
            val t = if (now > 0L) now else System.currentTimeMillis()
            val assistant = replyZh?.takeIf { it.isNotBlank() } ?: replyJp.orEmpty()
            CardHistory.append(filesDir, cardId, userText, assistant, t)
            MemoryStore.rememberTurn(filesDir, cardId, userText, t)
            Diary.addTurn(filesDir, cardId, userText, t)
            CardState.recordTalk(filesDir, cardId, MoodDetector.moodOf(replyJp), t)
            true
        } catch (t: Throwable) {
            false
        }
    }

    /** 非对话互动（轻点 / 长按）只更新「最近心情」，不计对话轮数、不写记忆与日记。 */
    fun observeMood(filesDir: File, cardId: String, lineText: String?, now: Long = 0L): Boolean = try {
        CardState.observeMood(filesDir, cardId, MoodDetector.moodOf(lineText), now)
        true
    } catch (t: Throwable) {
        false
    }
}
