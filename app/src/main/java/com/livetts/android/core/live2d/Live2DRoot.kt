package com.livetts.android.core.live2d

import java.io.File

/**
 * 外置 Live2D 模型库根目录的选择规则（纯 Kotlin，JVM 单测可覆盖）。
 *
 * 首选 App 专属外部目录 `<getExternalFilesDir(null)>/live2d`（用户可经 USB/文件管理放入，
 * 也与 `lcard-import/`、本地模型同在 App 专属目录下）。
 *
 * 为什么不能只判断 `getExternalFilesDir(null) != null`：
 *  某些设备 / 模拟器上该函数会返回一个路径，但 App 实际**读不了也写不了**（实测一个 AVD：
 *  `LivettsLlm: scan .../Android/data/.../files/models: isDir=true canRead=false`，
 *  `mkdirs()` 失败、`models.json` 写入失败）。这时库根必须回落到 App 私有目录
 *  `filesDir/live2d`（只能走 SAF 导入或 debug 的 `run-as` 放置），否则模型库功能整个不可用。
 *
 * 判断依据不是挂载状态，而是**实际可读写**：`mkdirs` 成功后再写一个探针文件、读回、删除。
 * 这样只读挂载、FUSE 拒绝、目录名被同名文件占用等情形都会自然回落到私有目录。
 */
object Live2DRoot {

    const val DIR_NAME: String = "live2d"

    /**
     * `dir` 是否存在且真的可读写（写探针 → 读回 → 删除）。
     *
     * 任何异常都按「不可用」处理（回落私有目录比功能整个不可用好）；探针文件名带纳秒与线程 id
     * 避免并发冲突，成功/失败都会尝试删除，不留下垃圾文件。
     */
    fun isUsableDir(dir: File): Boolean {
        try {
            if (!dir.isDirectory) {
                val made = runCatching { dir.mkdirs() }.getOrDefault(false)
                if (!made && !dir.isDirectory) return false
            }
            if (!dir.isDirectory) return false
            val probe = File(dir, ".probe-${System.nanoTime()}-${Thread.currentThread().id}")
            try {
                probe.writeText("ok")
                return probe.readText() == "ok"
            } finally {
                runCatching { probe.delete() }
            }
        } catch (t: Throwable) {
            return false
        }
    }

    /**
     * 选库根。
     *
     * @param externalBase `context.getExternalFilesDir(null)`（可能为 null）
     * @param privateFilesDir `context.filesDir`
     * @return (选中的目录, 是否外部目录)。外部目录不可读写 → 私有 `filesDir/live2d`（无论私有目录
     *   是否建成功都返回它，调用方据 `isDirectory` 记错误）。
     */
    fun choose(externalBase: File?, privateFilesDir: File): Pair<File, Boolean> {
        if (externalBase != null) {
            val ext = File(externalBase, DIR_NAME)
            if (isUsableDir(ext)) return ext to true
        }
        val priv = File(privateFilesDir, DIR_NAME)
        isUsableDir(priv)
        return priv to false
    }
}
