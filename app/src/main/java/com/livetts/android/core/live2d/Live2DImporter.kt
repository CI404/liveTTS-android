package com.livetts.android.core.live2d

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream

/** 目录树读取抽象：SAF 的 `DocumentFile` 与单测里的内存 fake 都实现它；导入核心不依赖 Android。 */
interface ImportTreeReader {
    /** 用户所选文件夹的显示名（作为「整个文件夹就是一个模型」时的 modelId 来源）。 */
    val treeName: String

    /** [relativeDir] 为空串表示所选文件夹根；返回直接子项（名字应为单段文件名）。 */
    fun children(relativeDir: String): List<ImportChild>

    /** 以只读流打开相对文件；不存在/读不到返回 null。 */
    fun open(relativePath: String): InputStream?
}

data class ImportChild(val name: String, val isDirectory: Boolean, val size: Long = 0L)

/** 导入限制（默认值见 [ImportLimits]；单测可调小以覆盖超限分支）。 */
data class ImportLimits(
    /** 单个模型最多文件数 */
    val maxFilesPerModel: Int = 4096,
    /** 单个模型最多字节数（默认 1 GiB） */
    val maxBytesPerModel: Long = 1024L * 1024L * 1024L,
    /** 相对所选模型根的最大目录深度（根下第一层文件深度 1） */
    val maxDepth: Int = 12,
    /** 一次最多导入几个模型（所选文件夹包含多个模型子目录时） */
    val maxModels: Int = 16,
)

data class ImportFile(val relativePath: String, val size: Long)

/** 计划导入的一个模型；[error] 非空表示该模型不会导入（原因给用户看）。 */
data class ImportModelPlan(
    val modelId: String,
    val sourceDir: String,
    val files: List<ImportFile>,
    val totalBytes: Long,
    val error: String? = null,
)

data class ImportPlan(
    val models: List<ImportModelPlan> = emptyList(),
    /** 全局错误（如「这个文件夹里没有 .model3.json 模型」）；有模型可导入时也可能带子目录读取失败说明 */
    val errors: List<String> = emptyList(),
)

data class ImportedModel(val modelId: String, val files: Int, val bytes: Long)

data class ImportOutcome(
    val imported: List<ImportedModel> = emptyList(),
    /** 单个模型失败原因（含目录名/说明） */
    val failed: List<String> = emptyList(),
    /** 全局错误 / 未发现模型等 */
    val errors: List<String> = emptyList(),
) {
    val ok: Boolean get() = imported.isNotEmpty() && failed.isEmpty() && errors.isEmpty()
}

/**
 * SAF 文件夹导入的核心（纯 Kotlin，可 JVM 单测）。
 *
 * 行为（与鸿蒙直接放 Download 不同：Android 通过系统目录选择器授权读取后**复制**进 App 专属外部目录）：
 *  1. 用户选一个文件夹：
 *     - 所选文件夹第一层直接有 `*.model3.json` → 把整个文件夹当作**一个模型**导入（modelId 来自文件夹名清洗）；
 *     - 否则只看第一层子目录：其中直接含 `*.model3.json` 的每个子目录各作为一个模型导入；
 *     - 都没有 → 明确报错「这个文件夹里没有 .model3.json 模型」。
 *  2. modelId = 目录名只保留 `[A-Za-z0-9._-]`，去开头 `.`，最长 64；为空/非法时回退 `model_<sha1 前 8 位>`。
 *     同一次导入里清洗后重名 → 后一个报错。
 *  3. 每个模型的全部文件先复制到库根下的隐藏暂存目录 `.tmp-import-<modelId>-<ts>-<i>/`，
 *     全部成功、校验第一层有 `*.model3.json` 后才 rename 成 `<modelId>/`；任何失败都清理暂存目录，不留半个模型。
 *  4. 目标 `<modelId>/` 已存在 → **不覆盖**，该模型失败并提示先删除/重命名（其他模型仍继续导入）。
 *  5. 安全：拒绝不安全文件名（`.`/`..`/含 `/` `\`/控制字符）；限制单模型文件数、总字节数、目录深度、
 *     单次模型数；实际写入字节数超过上限立即中止并清理。
 */
object Live2DImporter {

    fun sanitizeModelId(raw: String, salt: String = raw): String {
        val filtered = raw.filter { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '_' || it == '-' }
            .trimStart('.')
            .take(64)
        if (filtered.isNotEmpty() && filtered != "." && filtered != ".." && VirtualLive2D.isSafeModelId(filtered)) {
            return filtered
        }
        val seed = if (salt.isBlank()) raw else salt
        val hash = Live2DLibrary.sha1Hex("$raw|$seed").take(8).ifEmpty { "00000000" }
        return "model_$hash"
    }

    /** 只做计划（读目录树、统计大小），不写盘。 */
    fun plan(reader: ImportTreeReader, limits: ImportLimits = ImportLimits()): ImportPlan {
        val errors = ArrayList<String>()
        val rootChildren = try {
            reader.children("")
        } catch (t: Throwable) {
            return ImportPlan(errors = listOf("无法读取所选文件夹：${t.message ?: t.javaClass.simpleName}"))
        }
        val rootHasModel3 = rootChildren.any { !it.isDirectory && isModel3Name(it.name) }
        data class Candidate(val sourceDir: String, val rawName: String)
        val candidates = ArrayList<Candidate>()
        if (rootHasModel3) {
            candidates += Candidate("", reader.treeName.ifBlank { "model" })
        } else {
            val childDirs = rootChildren.filter { it.isDirectory && !it.name.startsWith(".") }.sortedBy { it.name }
            for (child in childDirs) {
                if (!VirtualLive2D.isSafeRelativeSegment(child.name)) {
                    errors += "子目录名不安全，已跳过：${child.name}"
                    continue
                }
                val kids = try {
                    reader.children(child.name)
                } catch (t: Throwable) {
                    errors += "无法读取子目录 ${child.name}：${t.message ?: t.javaClass.simpleName}"
                    continue
                }
                if (kids.any { !it.isDirectory && isModel3Name(it.name) }) {
                    candidates += Candidate(child.name, child.name)
                }
            }
            if (candidates.isEmpty()) {
                errors += "这个文件夹里没有 .model3.json 模型"
                return ImportPlan(errors = errors)
            }
        }
        if (candidates.isEmpty()) {
            errors += "这个文件夹里没有 .model3.json 模型"
            return ImportPlan(errors = errors)
        }

        val plans = ArrayList<ImportModelPlan>()
        val usedIds = HashSet<String>()
        for ((index, cand) in candidates.withIndex()) {
            val modelId = sanitizeModelId(cand.rawName, salt = reader.treeName)
            if (index >= limits.maxModels) {
                plans += ImportModelPlan(
                    modelId = modelId,
                    sourceDir = cand.sourceDir,
                    files = emptyList(),
                    totalBytes = 0L,
                    error = "一次最多导入 ${limits.maxModels} 个模型，超出部分已跳过（请分次导入）",
                )
                continue
            }
            val modelErrors = ArrayList<String>()
            if (!usedIds.add(modelId)) {
                modelErrors += "模型目录名重复（$modelId），本次导入已跳过；请重命名后单独导入"
            }
            val files = ArrayList<ImportFile>()
            var totalBytes = 0L
            var fileLimitHit = false
            var sizeLimitHit = false
            var depthLimitHit = false
            var readError: String? = null

            fun collect(sourceDir: String, innerDir: String, depth: Int) {
                if (fileLimitHit || sizeLimitHit || depthLimitHit || readError != null) return
                // 所选根目录本身 sourceDir="" 且 innerDir="" → ""；根内子目录 "" + "motions" → "motions"；
                // 子目录模型 "A" + "textures" → "A/textures"（不能出现前导 "/"）
                val readDir = listOf(sourceDir, innerDir).filter { it.isNotEmpty() }.joinToString("/")
                val kids = try {
                    reader.children(readDir)
                } catch (t: Throwable) {
                    readError = "读取目录失败（$readDir）：${t.message ?: t.javaClass.simpleName}"
                    return
                }
                for (child in kids.sortedBy { it.name }) {
                    if (fileLimitHit || sizeLimitHit || depthLimitHit || readError != null) return
                    if (!VirtualLive2D.isSafeRelativeSegment(child.name)) {
                        readError = "包含不安全的文件名：${child.name}"
                        return
                    }
                    val rel = if (innerDir.isEmpty()) child.name else "$innerDir/${child.name}"
                    if (child.isDirectory) {
                        if (depth + 1 > limits.maxDepth) {
                            depthLimitHit = true
                            return
                        }
                        collect(sourceDir, rel, depth + 1)
                    } else {
                        if (files.size + 1 > limits.maxFilesPerModel) {
                            fileLimitHit = true
                            return
                        }
                        val size = child.size.coerceAtLeast(0L)
                        totalBytes += size
                        files += ImportFile(rel, size)
                        if (totalBytes > limits.maxBytesPerModel) {
                            sizeLimitHit = true
                            return
                        }
                    }
                }
            }
            collect(cand.sourceDir, "", 1)
            if (fileLimitHit) modelErrors += "文件数超过上限（${limits.maxFilesPerModel}）"
            if (sizeLimitHit) modelErrors += "大小超过上限（${formatMb(limits.maxBytesPerModel)}）"
            if (depthLimitHit) modelErrors += "目录层级超过上限（${limits.maxDepth}）"
            readError?.let { modelErrors += it }
            // 收集完还必须确认「模型根」第一层有 model3 入口（防止 sourceDir 选错/空目录）
            // 对 rootHasModel3 或子目录候选，files 里必然有一条顶层 *.model3.json；这里再兜底校验一次。
            if (files.none { !it.relativePath.contains('/') && isModel3Name(it.relativePath) }) {
                if (modelErrors.isEmpty()) modelErrors += "所选内容里没有第一层的 *.model3.json 入口文件"
            }
            plans += ImportModelPlan(
                modelId = modelId,
                sourceDir = cand.sourceDir,
                files = files,
                totalBytes = totalBytes,
                error = modelErrors.joinToString("；").ifEmpty { null },
            )
        }
        return ImportPlan(plans, errors)
    }

    /**
     * 计划 + 复制导入。[root] 为模型库根（`…/live2d`）。永不抛异常；失败原因在 [ImportOutcome] 里。
     * [onProgress] 从调用线程回调：已复制文件数 / 计划文件总数 / 当前模型目录标签。
     */
    fun import(
        reader: ImportTreeReader,
        root: File,
        nowMs: Long = System.currentTimeMillis(),
        limits: ImportLimits = ImportLimits(),
        onProgress: (done: Int, total: Int, label: String) -> Unit = { _, _, _ -> },
    ): ImportOutcome {
        val plan = plan(reader, limits)
        val failed = ArrayList<String>()
        val errors = ArrayList(plan.errors)
        if (plan.models.isEmpty()) return ImportOutcome(errors = errors)
        val rootReady = runCatching { root.mkdirs(); root.isDirectory }.getOrDefault(false)
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull()
        if (!rootReady || canonicalRoot == null) {
            errors += "无法创建模型库目录：${root.path}"
            return ImportOutcome(errors = errors)
        }
        val working = plan.models.filter { it.error == null }
        val totalFiles = working.sumOf { it.files.size }
        var doneFiles = 0
        val imported = ArrayList<ImportedModel>()
        for ((index, model) in plan.models.withIndex()) {
            val label = model.sourceDir.ifEmpty { reader.treeName.ifBlank { model.modelId } }
            if (model.error != null) {
                failed += "$label：${model.error}"
                continue
            }
            val finalDir = File(root, model.modelId)
            if (!VirtualLive2D.isSafeModelId(model.modelId) ||
                !finalDir.canonicalPath.startsWith(canonicalRoot.path + File.separator) ||
                finalDir.canonicalFile.parentFile?.path != canonicalRoot.path
            ) {
                failed += "$label：模型目录名不合法（${model.modelId}）"
                continue
            }
            if (finalDir.exists()) {
                failed += "$label：模型目录 ${model.modelId} 已存在，未覆盖（请先删除或重命名后重试）"
                // 该模型不会复制文件；仍把它计入进度分母的话进度永远到不了 100%，这里跳过文件进度
                doneFiles += model.files.size
                onProgress(doneFiles, totalFiles, label)
                continue
            }
            val tmp = File(root, ".tmp-import-${model.modelId}-$nowMs-$index")
            var bytesWritten = 0L
            var filesCopied = 0
            try {
                if (tmp.exists()) tmp.deleteRecursively()
                if (!tmp.mkdirs()) throw IOException("无法创建临时目录")
                val canonicalTmp = tmp.canonicalFile
                if (!canonicalTmp.path.startsWith(canonicalRoot.path + File.separator)) {
                    throw IOException("临时目录位于模型库之外")
                }
                onProgress(doneFiles, totalFiles, label)
                for (f in model.files) {
                    val segs = f.relativePath.split('/')
                    if (segs.isEmpty() || segs.any { !VirtualLive2D.isSafeRelativeSegment(it) }) {
                        throw IOException("不安全的相对路径：${f.relativePath}")
                    }
                    val target = File(canonicalTmp, segs.joinToString(File.separator))
                    val canonicalTarget = target.canonicalFile
                    if (!canonicalTarget.path.startsWith(canonicalTmp.path + File.separator)) {
                        throw IOException("路径穿越：${f.relativePath}")
                    }
                    val parent = target.parentFile
                    if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                        throw IOException("无法创建目录：${parent.name}")
                    }
                    val sourcePath = if (model.sourceDir.isEmpty()) f.relativePath else "${model.sourceDir}/${f.relativePath}"
                    val input = reader.open(sourcePath) ?: throw IOException("无法读取文件：${f.relativePath}")
                    input.use { ins ->
                        FileOutputStream(target, false).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                if (bytesWritten + n > limits.maxBytesPerModel) {
                                    throw IOException("实际大小超过上限（${formatMb(limits.maxBytesPerModel)}）")
                                }
                                out.write(buf, 0, n)
                                bytesWritten += n
                            }
                        }
                    }
                    filesCopied += 1
                    doneFiles += 1
                    onProgress(doneFiles, totalFiles, label)
                }
                val hasEntry = try {
                    tmp.listFiles()?.any { it.isFile && isModel3Name(it.name) } == true
                } catch (_: Throwable) {
                    false
                }
                if (!hasEntry) throw IOException("复制后没有第一层的 *.model3.json 入口文件")
                if (finalDir.exists()) {
                    throw IOException("模型目录 ${model.modelId} 已存在，未覆盖（请先删除或重命名后重试）")
                }
                if (!tmp.renameTo(finalDir)) {
                    throw IOException("无法把临时目录移动为 ${model.modelId}")
                }
                imported += ImportedModel(model.modelId, filesCopied, bytesWritten)
            } catch (t: Throwable) {
                runCatching { if (tmp.exists()) tmp.deleteRecursively() }
                failed += "$label：${t.message ?: t.javaClass.simpleName}"
            } finally {
                runCatching { if (tmp.exists()) tmp.deleteRecursively() }
            }
        }
        return ImportOutcome(imported, failed, errors)
    }

    private fun isModel3Name(name: String): Boolean =
        !name.startsWith(".") && name.lowercase().endsWith(".model3.json")

    private fun formatMb(bytes: Long): String {
        val mb = 1024L * 1024L
        return if (bytes >= mb) "${bytes / mb} MB" else "$bytes 字节"
    }
}
