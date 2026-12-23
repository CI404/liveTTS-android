package com.livetts.android.core.live2d

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * 小型文本文件（models.json / 绑定表）的读写工具：纯 Kotlin + java.io/java.nio，JVM 可测。
 *
 * 写入：先写同目录临时文件 → fsync → 原子替换（不支持原子移动时退回普通替换）→ 回读校验。
 * 任何一步失败都返回 false 并清理临时文件；不会把「写了一半」的文件留给调用方。
 */
internal object AtomicText {

    fun read(file: File, maxBytes: Long): String {
        if (!file.isFile) throw IOException("not a regular file: ${file.name}")
        if (file.length() > maxBytes) throw IOException("file too large: ${file.length()} > $maxBytes")
        val bytes = file.readBytes()
        if (bytes.size > maxBytes) throw IOException("file too large: ${bytes.size} > $maxBytes")
        val text = bytes.toString(Charsets.UTF_8)
        return text.removePrefix("\uFEFF")
    }

    fun write(target: File, text: String): Boolean {
        val parent = target.parentFile ?: return false
        if (!parent.isDirectory) return false
        // 目标位置被目录/特殊文件占着：明确失败，不尝试删除用户数据
        if (target.exists() && !target.isFile) return false
        val bytes = text.toByteArray(Charsets.UTF_8)
        val tmp = File(
            parent,
            ".${target.name}.tmp-${System.nanoTime()}-${System.identityHashCode(Thread.currentThread())}",
        )
        return try {
            FileOutputStream(tmp, false).use { out ->
                out.write(bytes)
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
                // 个别文件系统不支持 ATOMIC_MOVE（或带 REPLACE 的原子移动）时退回普通替换。
                // 若这里也失败，外层 catch 会返回 false 并清掉临时文件。
                Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
            }
            if (!target.isFile) {
                runCatching { tmp.delete() }
                return false
            }
            // 小文件回读校验，避免「报告成功但盘上是旧/坏内容」
            if (!target.readBytes().contentEquals(bytes)) {
                runCatching { tmp.delete() }
                return false
            }
            true
        } catch (_: Throwable) {
            runCatching { tmp.delete() }
            false
        }
    }
}
