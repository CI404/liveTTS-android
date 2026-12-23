package com.livetts.android.core.persona

import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 人格文本的来源。
 *
 *  - [DEFAULT]：没有卡内人格、也没有用户覆盖 → 走内置中性人格（ConversationController 的默认分支）；
 *  - [CARD]：当前角色卡 `persona.txt`；
 *  - [OVERRIDE]：用户在本机写的「按卡作用域」自定义人格（不改卡片文件）。
 */
enum class PersonaOrigin { DEFAULT, CARD, OVERRIDE }

/** [PersonaOverrides.resolveForController] 的结果：交给 ConversationController 的文本 + 来源。 */
data class ResolvedPersona(val text: String?, val origin: PersonaOrigin)

/**
 * 按角色卡作用域保存的「自定义人格 override」（参考鸿蒙 2.0.1 的 override 文件思路，Android 按多卡结构拆分）。
 *
 * 落盘位置：`filesDir/persona_overrides/<scope>.txt`
 *  - 有激活角色卡：`scope` = 卡片 id（CardStore 校验过的 `^[a-z0-9_-]{1,32}$`）；
 *  - 无角色卡（内置/默认）：`scope` = [DEFAULT_SCOPE]（`.default`，以点开头，不可能与合法卡片 id 冲突）。
 *
 * 为什么不写进 `filesDir/cards/<id>/`：那是 CardStore 管理的目录，导入/替换卡片可能整目录覆盖；
 * 也不放在 `persona/` 下（那里属于人格模型 gguf）。独立的 `persona_overrides/` 让切卡天然隔离，
 * 删除某张卡的 override 不会影响其他卡或默认作用域。
 *
 * 语义（纯函数 [resolveForController] / [resolvedText]）：
 *   override（trim 非空） > 卡内 persona.txt（trim 非空） > 内置中性默认
 *
 * 限制：trim 后不能为空；trim 后长度（UTF-16 码元，`String.length`）≤ [MAX_CHARS]。
 * 写盘：UTF-8 无 BOM、无结尾换行；临时文件 + fsync + 原子替换；失败返回 [SaveResult.WriteFailed]。
 * 这个 object 不依赖 android.*，可直接在 JVM 单测里跑；失败日志经 [logger] 注入。
 */
object PersonaOverrides {

    const val DIR_NAME: String = "persona_overrides"

    /** 无角色卡 / 内置作用域的保留名（合法卡片 id 不允许以点开头，不会撞名）。 */
    const val DEFAULT_SCOPE: String = ".default"

    /** 人格上限（按 Kotlin `String.length`，即 UTF-16 码元数；存储为 UTF-8 字节）。 */
    const val MAX_CHARS: Int = 4000

    /** 卡内 id 的安全字符集（与 CardStore 的 manifest id 校验一致，也是文件名白名单）。 */
    private val CARD_SCOPE_RE = Regex("^[a-z0-9_-]{1,32}$")

    /** 失败日志出口（接线方注入 android.util.Log；不注入就静默）。 */
    @Volatile
    var logger: ((String) -> Unit)? = null

    sealed interface SaveResult {
        /** 已写入；[text] 是 trim 后真正落盘并生效的文本。 */
        data class Saved(val text: String) : SaveResult

        /** trim 后超长；[length] 是 trim 后的长度。盘上内容不改变。 */
        data class TooLong(val length: Int) : SaveResult

        /** trim 后为空；不写盘。 */
        data object Empty : SaveResult

        /** scope 不安全 / 非法；不触碰磁盘。 */
        data object InvalidScope : SaveResult

        /** 写盘失败；盘上内容尽量保持原样。 */
        data class WriteFailed(val reason: String) : SaveResult
    }

    sealed interface DeleteResult {
        data object Deleted : DeleteResult
        data object Absent : DeleteResult
        data object InvalidScope : DeleteResult
        data class Failed(val reason: String) : DeleteResult
    }

    // ------------------------------------------------------------------
    // 作用域 / 路径安全
    // ------------------------------------------------------------------

    /**
     * 角色卡 id → 作用域名。空 / 非法 id 一律回落到默认作用域（绝不拼进路径）。
     * 合法卡 id 的校验同时挡住了 `..`、`/`、`\`、盘符、超长名。
     */
    fun scopeForCard(cardId: String?): String {
        val id = cardId?.trim().orEmpty()
        return if (id.isNotEmpty() && CARD_SCOPE_RE.matches(id)) id else DEFAULT_SCOPE
    }

    fun isValidScope(scope: String): Boolean =
        scope == DEFAULT_SCOPE || CARD_SCOPE_RE.matches(scope)

    /** `filesDir/persona_overrides/<scope>.txt`；非法 scope 返回 null。 */
    fun fileFor(filesDir: File, scope: String): File? {
        if (!isValidScope(scope)) return null
        val dir = File(filesDir, DIR_NAME)
        val target = File(dir, "$scope.txt")
        return try {
            // 双保险：解析后的规范路径必须仍直接位于 persona_overrides/ 下。
            if (target.canonicalFile.parentFile == dir.canonicalFile) target else null
        } catch (_: Throwable) {
            null
        }
    }

    // ------------------------------------------------------------------
    // 纯逻辑：优先级 / 展示
    // ------------------------------------------------------------------

    /**
     * 决定交给 ConversationController 的人格文本（null = 走内置默认分支）。
     * 优先级：override（trim 非空） > 卡内人格（trim 非空） > null（内置中性默认）。
     */
    fun resolveForController(override: String?, cardPersona: String?): ResolvedPersona {
        val ov = override?.trim()?.takeIf { it.isNotEmpty() }
        if (ov != null) return ResolvedPersona(ov, PersonaOrigin.OVERRIDE)
        val card = cardPersona?.trim()?.takeIf { it.isNotEmpty() }
        if (card != null) return ResolvedPersona(card, PersonaOrigin.CARD)
        return ResolvedPersona(null, PersonaOrigin.DEFAULT)
    }

    /** 实际生效的人格正文（编辑页预填 / 恢复默认后回填，必须与框内显示一致）。 */
    fun resolvedText(override: String?, cardPersona: String?, default: String): String =
        override?.trim()?.takeIf { it.isNotEmpty() }
            ?: cardPersona?.trim()?.takeIf { it.isNotEmpty() }
            ?: default

    /** 设置页 summary：「当前：自定义人格（N 字）／角色卡人格（N 字）／默认中性人格」。 */
    fun summary(override: String?, cardPersona: String?): String {
        val ov = override?.trim()?.takeIf { it.isNotEmpty() }
        val card = cardPersona?.trim()?.takeIf { it.isNotEmpty() }
        return when {
            ov != null -> "当前：自定义人格（${ov.length} 字）"
            card != null -> "当前：角色卡人格（${card.length} 字）"
            else -> "当前：默认中性人格"
        }
    }

    // ------------------------------------------------------------------
    // 读写
    // ------------------------------------------------------------------

    /**
     * 读当前作用域的自定义人格：文件不存在 / 空 / 仅空白 / 非普通文件 / 读失败 → null（回落下一优先级）。
     * 读到非空文本会 trim（与保存/生效时 trim 一致）。
     */
    fun read(filesDir: File, scope: String): String? {
        val file = fileFor(filesDir, scope) ?: return null
        return try {
            if (!file.isFile) {
                if (file.exists()) warn("[persona] override is not a regular file: ${file.name}")
                null
            } else {
                file.readText(Charsets.UTF_8).trim().takeIf { it.isNotEmpty() }
            }
        } catch (t: Throwable) {
            warn("[persona] read ${file.name} failed: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    /**
     * 保存（覆盖写）当前作用域的自定义人格。
     *
     * 顺序：trim → 空拒绝 → 超长拒绝 → 校验 scope → 建目录 → 写临时文件（UTF-8 无 BOM）→ fsync →
     * 原子替换目标文件。任何一步失败都返回 [SaveResult.WriteFailed] 且不改目标文件。
     */
    fun save(filesDir: File, scope: String, raw: String): SaveResult {
        val text = raw.trim()
        if (text.isEmpty()) return SaveResult.Empty
        if (text.length > MAX_CHARS) return SaveResult.TooLong(text.length)
        val target = fileFor(filesDir, scope) ?: return SaveResult.InvalidScope
        val dir = target.parentFile ?: return SaveResult.WriteFailed("目录无效")
        if (!dir.isDirectory && !dir.mkdirs()) {
            warn("[persona] save failed: cannot create $DIR_NAME")
            return SaveResult.WriteFailed("无法创建人格覆盖目录")
        }
        val tmp = File(dir, ".${target.name}.tmp-${System.nanoTime()}")
        return try {
            FileOutputStream(tmp, false).use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            val from = tmp.toPath()
            val to = target.toPath()
            try {
                Files.move(
                    from,
                    to,
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE,
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: Throwable) {
                // 某些文件系统不接受 ATOMIC_MOVE + REPLACE_EXISTING（例如目标被占用 / Windows 语义）；
                // 退回非原子替换；仍然失败会被外层捕获并如实返回失败。
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            }
            SaveResult.Saved(text)
        } catch (t: Throwable) {
            runCatching { tmp.delete() }
            warn("[persona] save ${target.name} failed: ${t.javaClass.simpleName}: ${t.message}")
            SaveResult.WriteFailed("${t.javaClass.simpleName}: ${t.message ?: "写入失败"}")
        }
    }

    /**
     * 删除当前作用域的自定义人格。文件本来就不存在 → [DeleteResult.Absent]（等同已恢复默认）。
     * 删除失败（例如目标不是普通文件 / 被占用）→ [DeleteResult.Failed]，调用方绝不能显示成功。
     */
    fun delete(filesDir: File, scope: String): DeleteResult {
        val target = fileFor(filesDir, scope) ?: return DeleteResult.InvalidScope
        return try {
            if (!target.exists()) return DeleteResult.Absent
            if (target.delete()) {
                DeleteResult.Deleted
            } else {
                warn("[persona] delete ${target.name} failed (file still exists)")
                DeleteResult.Failed("无法删除自定义人格文件（${target.name}）")
            }
        } catch (t: Throwable) {
            warn("[persona] delete ${target.name} failed: ${t.javaClass.simpleName}: ${t.message}")
            DeleteResult.Failed("${t.javaClass.simpleName}: ${t.message ?: "删除失败"}")
        }
    }

    private fun warn(msg: String) {
        runCatching { logger?.invoke(msg) }
    }
}
