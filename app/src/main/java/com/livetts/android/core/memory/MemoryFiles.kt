package com.livetts.android.core.memory

import org.json.JSONObject
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/**
 * 记忆 / 状态 / 日记 / 最近对话四个小文件共用的落盘工具。
 *
 * 布局与鸿蒙 2.0.1 一致：`<filesDir>/cards/<cardId>/{memory,state,diary,history}.json`。
 * Android 的 `CardStore` 本来就把导入卡放在 `filesDir/cards/<id>/`，所以这里不需要
 * 额外迁移；没有活动卡（默认人格（无角色卡））时使用 [MemoryPrompt.BUILTIN_CARD_ID] 这个隐藏目录。
 *
 * 约定（与 docs/ASSISTANT_MEMORY.md §2 对齐）：
 *  - 写：先写 `*.json.tmp` 再 rename；个别文件系统 rename 覆盖失败时退回 unlink + rename。
 *  - 读：缺失 / 非法 JSON / IO 异常一律返回 null 或空数据，绝不抛给对话链路。
 *  - 并发：四个 Store 的读改写都在同一把进程级锁里做（文件只有几 KB，毫秒级），
 *    避免「读 → 改 → 写」被另一轮对话或 UI 删除操作覆盖。
 */
internal object MemoryFiles {

    const val VERSION: Int = 1

    /** 四个 Store 共用的进程级锁（可重入：同一线程里嵌套调用不会自锁）。 */
    val lock: Any = Any()

    private const val MAX_CARD_ID_CHARS = 80
    private val WHITESPACE = Regex("\\s+")
    private val DATE_RE = Regex("^\\d{4}-\\d{2}-\\d{2}$")

    /**
     * 卡片 id 只允许作为单级目录名：拒绝空、`/`、`\`、`..`、`.`（与鸿蒙 sanitizeCardId 一致）。
     * 注意 `.builtin` 这类前导点 id 是合法的：CardStore.list 会跳过 `.` 开头的目录，
     * 所以内置卡的记忆目录不会出现在角色卡列表里。
     */
    fun sanitizeCardId(raw: String?): String {
        val id = raw?.trim() ?: return ""
        if (id.isEmpty() || id.length > MAX_CARD_ID_CHARS) return ""
        if (id.contains('/') || id.contains('\\') || id.contains("..") || id == ".") return ""
        return id
    }

    fun fileOf(filesDir: File, cardId: String, fileName: String): File? {
        val id = sanitizeCardId(cardId)
        if (id.isEmpty()) return null
        return File(File(File(filesDir, "cards"), id), fileName)
    }

    fun read(path: File?): String? {
        if (path == null) return null
        return try {
            if (path.isFile) path.readText(Charsets.UTF_8) else null
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 临时文件 → rename 覆盖；失败退回 unlink + rename。
     * 返回 false 时不留半截正式文件（tmp 尽力清理），调用方不需要（也无法）处理异常。
     */
    fun writeAtomic(path: File, text: String): Boolean {
        val tmp = File(path.path + ".tmp")
        return try {
            val dir = path.parentFile
            if (dir != null && !dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) return false
            tmp.writeText(text, Charsets.UTF_8)
            if (tmp.renameTo(path)) return true
            // 少数文件系统 rename 覆盖已有文件会失败：先删旧文件再 rename。
            if (path.exists()) path.delete()
            if (tmp.renameTo(path)) true else {
                tmp.delete()
                false
            }
        } catch (e: Exception) {
            try {
                if (tmp.exists()) tmp.delete()
            } catch (ignored: Exception) {
                // 清理失败也不影响调用方：正式文件仍是上一版或不存在。
            }
            false
        }
    }

    fun deleteQuietly(path: File?) {
        if (path == null) return
        try {
            if (path.exists()) path.delete()
        } catch (e: Exception) {
            // 删不掉也不抛：下次写入或删卡时处理。
        }
    }

    /** 解析顶层 JSON 对象；空串 / 非法 JSON / 非对象（数组、标量）一律 null。 */
    fun parseObject(text: String?): JSONObject? {
        if (text.isNullOrEmpty()) return null
        return try {
            JSONObject(text.removePrefix("\uFEFF"))
        } catch (e: Exception) {
            null
        }
    }

    fun isValidDate(date: String?): Boolean = date != null && DATE_RE.matches(date)

    /** 本地日期键 YYYY-MM-DD（按设备时区，和用户感知的「今天」一致）。 */
    fun dateKey(ts: Long): String =
        Instant.ofEpochMilli(ts).atZone(ZoneId.systemDefault()).toLocalDate().toString()

    fun todayKey(now: Long = 0L): String =
        dateKey(if (now > 0L) now else System.currentTimeMillis())

    /** to - from 的自然日差；日期非法返回 0（与鸿蒙 CardState.dayDiff 一致）。 */
    fun dayDiff(from: String?, to: String?): Int {
        val a = parseDay(from) ?: return 0
        val b = parseDay(to) ?: return 0
        return ChronoUnit.DAYS.between(a, b).toInt()
    }

    private fun parseDay(date: String?): LocalDate? {
        if (!isValidDate(date)) return null
        return try {
            LocalDate.parse(date)
        } catch (e: Exception) {
            null
        }
    }

    /**
     * 夹到 [0, max] 字符（超长用省略号，省略号计入上限）。
     * 与鸿蒙 MemoryStore.clampText 一致：只 trim 首尾，不压缩中间空白。
     */
    fun clampText(raw: String?, max: Int): String {
        val s = raw?.trim() ?: return ""
        return cut(s, max)
    }

    /** 与 CardHistory/Diary 的 clampText 一致：先把连续空白压成一个空格再 trim。 */
    fun clampCollapsed(raw: String?, max: Int): String {
        val s = raw?.replace(WHITESPACE, " ")?.trim() ?: return ""
        return cut(s, max)
    }

    private fun cut(s: String, max: Int): String {
        if (max <= 0 || s.isEmpty()) return ""
        if (s.length <= max) return s
        if (max == 1) return "…"
        return s.substring(0, max - 1) + "…"
    }

    /** JSON 里的数值字段：只有真正的有限数字才算，缺失 / 字符串 / NaN 一律 null。 */
    fun longOrNull(obj: JSONObject, key: String): Long? {
        val v = obj.opt(key) ?: return null
        if (v !is Number) return null
        val d = v.toDouble()
        if (!d.isFinite()) return null
        return d.toLong()
    }

    fun stringOrNull(obj: JSONObject, key: String): String? = obj.opt(key) as? String
}
