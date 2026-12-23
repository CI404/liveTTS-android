package com.livetts.android.core.live2d

import java.io.File
import java.net.URI

/**
 * 外置 Live2D 模型库的虚拟域：`https://livetts.live2d/<modelId>/<模型目录内的相对路径>`。
 *
 * WebView 的 `shouldInterceptRequest` 用这里的纯函数把 URL 路径段映射到
 * `<库根>/<modelId>/<相对路径>`，**不走网络**。安全校验（与卡内虚拟域 `livetts.card` 分开，互不影响）：
 *  - 至少两段：`modelId` + 相对路径；
 *  - `modelId` 必须匹配 `^[A-Za-z0-9._-]{1,64}$` 且不是 `.` / `..`；
 *  - 相对路径每一段都非空、非 `.` / `..`、不含 `/` `\` 或控制字符；
 *  - `modelId` 目录与最终目标的 canonicalPath 必须仍在库根（canonical）之内，挡住符号链接/跨根逃逸。
 *
 * 同时提供 `buildUrl` 给 [com.livetts.android.live2d.Live2DController.reloadModelFromExternal]，
 * 保证拼 URL 与解析 URL 使用同一套规则。
 */
object VirtualLive2D {

    const val HOST: String = "livetts.live2d"
    const val URL_PREFIX: String = "https://$HOST/"

    private val MODEL_ID_RE = Regex("^[A-Za-z0-9._-]{1,64}$")

    fun isSafeModelId(id: String): Boolean =
        MODEL_ID_RE.matches(id) && id != "." && id != ".."

    fun isSafeRelativeSegment(segment: String): Boolean =
        segment.isNotEmpty() && segment != "." && segment != ".." &&
            segment.none { it == '/' || it == '\\' || it == '\u0000' || it.code < 0x20 || it.code == 0x7f }

    sealed interface Resolved {
        data class Allowed(val modelId: String, val relativePath: String, val target: File) : Resolved
        data class Rejected(val reason: String) : Resolved
    }

    /**
     * 把虚拟域 URL 的 pathSegments（已由框架解码）解析成磁盘文件。
     * 纯函数：只做校验、canonical 解析与拼接，不读文件内容、不抛异常。
     */
    fun resolve(root: File, pathSegments: List<String>): Resolved {
        if (pathSegments.size < 2) return Resolved.Rejected("empty path")
        val modelId = pathSegments[0]
        if (!isSafeModelId(modelId)) return Resolved.Rejected("bad model id '$modelId'")
        val rel = pathSegments.drop(1)
        if (rel.any { !isSafeRelativeSegment(it) }) {
            return Resolved.Rejected("bad relative path $rel")
        }
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull()
            ?: return Resolved.Rejected("canonical root failed")
        val modelDir = runCatching { File(canonicalRoot, modelId).canonicalFile }.getOrNull()
            ?: return Resolved.Rejected("canonical model dir failed")
        if (!modelDir.path.startsWith(canonicalRoot.path + File.separator)) {
            return Resolved.Rejected("model dir escapes library root")
        }
        val target = runCatching {
            File(modelDir, rel.joinToString(File.separator)).canonicalFile
        }.getOrNull() ?: return Resolved.Rejected("canonical target failed")
        if (!target.path.startsWith(modelDir.path + File.separator)) {
            return Resolved.Rejected("path traversal")
        }
        return Resolved.Allowed(modelId, rel.joinToString("/"), target)
    }

    /**
     * 构造 `https://livetts.live2d/<modelId>/<entry>`；非法输入返回 null。
     * 入口必须以相对路径给出（拒绝开头的 `/`、`\`、`..`、`.`、空段），文件名中的空格/非 ASCII
     * 由 `URI` 做百分号编码（WebView 的 pathSegments 会解码回真实文件名）。
     */
    fun buildUrl(modelId: String, entry: String): String? {
        if (!isSafeModelId(modelId)) return null
        val trimmed = entry.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("\\")) return null
        if (trimmed.contains('\\')) return null
        val rel = trimmed.split('/')
        if (rel.any { !isSafeRelativeSegment(it) }) return null
        val rawPath = runCatching {
            // toASCIIString() 会把空格/非 ASCII 文件名做百分号编码（rawPath 会保留原始中文/空格）
            URI(null, null, "/$modelId/" + rel.joinToString("/"), null).toASCIIString()
        }.getOrNull() ?: return null
        return "$URL_PREFIX$modelId/" + rawPath.removePrefix("/$modelId/")
    }
}
