package com.livetts.android.core

import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import org.json.JSONObject

internal object LocalImports {
    /** Copy into the destination volume. Never replace an existing or mapped GGUF. */
    @Synchronized
    fun model(root: File, name: String, input: InputStream, progress: (Long) -> Unit): File {
        root.mkdirs()
        val base = name.substringAfterLast('/').substringAfterLast('\\').substringBeforeLast('.')
            .filter { it.isLetterOrDigit() || it in " _.-" }.trim('.', ' ').take(68).ifBlank { "model" }
        val temp = File.createTempFile("gguf-", ".part", root)
        try {
            val header = java.io.DataInputStream(input)
            require(header.readInt() == 0x47475546) { "文件头无效，请选择 GGUF 模型" }
            temp.outputStream().use { out ->
                out.write("GGUF".toByteArray())
                val buffer = ByteArray(1024 * 1024)
                var total = 4L
                var next = 16L shl 20
                while (true) {
                    val n = header.read(buffer)
                    if (n < 0) break
                    out.write(buffer, 0, n)
                    total += n
                    if (total >= next) { progress(total); next = total + (16L shl 20) }
                }
                require(total >= 1024 * 1024) { "模型太小，请检查文件是否完整" }
                out.fd.sync()
            }
            var target = File(root, "$base.gguf")
            var index = 1
            while (target.exists()) target = File(root, "$base-${index++}.gguf")
            check(temp.renameTo(target)) { "模型保存失败" }
            return target
        } finally { temp.delete() }
    }

    @Synchronized
    fun replaceDirectory(temp: File, target: File) {
        val backup = File(target.parentFile, ".previous-" + target.name)
        if (backup.exists() && !target.exists()) check(backup.renameTo(target))
        if (backup.exists()) check(backup.deleteRecursively())
        if (target.exists()) check(target.renameTo(backup)) { "无法备份原文件" }
        val binding = File(backup, ".bound")
        if (!temp.renameTo(target)) {
            if (backup.exists()) check(backup.renameTo(target)) { "原文件已保留在 $backup" }
            error("写入失败，已保留原文件")
        }
        if (binding.isDirectory && !binding.renameTo(File(target, ".bound"))) {
            check(target.renameTo(temp) && backup.renameTo(target)) { "原文件保留在 $backup" }
            error("保留外观失败，已恢复旧卡")
        }
        backup.deleteRecursively()
    }

    fun bind(card: File, input: InputStream) {
        val temp = java.nio.file.Files.createTempDirectory(card.toPath(), ".avatar-").toFile()
        try {
            var bytes = 0L
            var count = 0
            val buf = ByteArray(65536)
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    require(++count <= 4096 && CardStore.zipSlipReason(entry.name) == null) { "模型包目录无效" }
                    if (entry.isDirectory) continue
                    val file = File(temp, entry.name)
                    require(file.canonicalPath.startsWith(temp.canonicalPath + File.separator))
                    file.parentFile?.mkdirs()
                    file.outputStream().use { out ->
                        while (true) {
                            val n = zip.read(buf)
                            if (n < 0) break
                            bytes += n
                            require(bytes <= 512L shl 20) { "模型解压后超过 512 MB" }
                            out.write(buf, 0, n)
                        }
                    }
                }
            }
            val model = temp.walk().singleOrNull { it.isFile && it.name.endsWith(".model3.json") }
                ?: error("请选择仅含一个 .model3.json 的 Live2D ZIP")
            require(model.length() < 4L shl 20)
            val refs = JSONObject(model.readText()).getJSONObject("FileReferences")
            fun asset(path: String) {
                val f = File(model.parentFile, path)
                require(f.canonicalPath.startsWith(temp.canonicalPath + File.separator) && f.isFile) { "缺少资源 $path" }
            }
            asset(refs.getString("Moc"))
            val textures = refs.getJSONArray("Textures")
            require(textures.length() > 0)
            repeat(textures.length()) { asset(textures.getString(it)) }
            File(temp, "entry.txt").writeText(model.relativeTo(temp).invariantSeparatorsPath)
            replaceDirectory(temp, File(card, ".bound"))
        } finally { temp.deleteRecursively() }
    }
}
