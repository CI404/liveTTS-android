package com.livetts.android.core.live2d

import com.livetts.android.core.CardStore
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.text.Normalizer
import java.time.Instant

/**
 * 外置 Live2D 模型库的**纯 Kotlin** 核心（对齐鸿蒙 `Live2DLibrary.ets` 的扫描 / 匹配部分）。
 *
 * 目录（Android，库根由调用方传入，真机上是 `getExternalFilesDir(null)/live2d`，回落 `filesDir/live2d`）：
 * ```
 * live2d/
 *   <modelId>/xxx.model3.json    一个模型一个目录；入口是目录第一层按名字排序的第一个 *.model3.json
 *   <modelId>/forCard.txt        可选：内容 = 角色卡 id（显式绑定线索）
 *   models.json                  App 扫描生成的清单（可删；下次扫描重建，坏文件按无清单继续）
 *   bindings.json                打包器/用户写的绑定表（App 只读）
 * ```
 *
 * 这里不引用任何 `android.*`，JVM 单测直接传临时目录即可；日志通过 `log` 回调交给上层。
 */
object Live2DLibrary {

    const val MODELS_INDEX: String = "models.json"
    const val PACKAGER_BINDINGS: String = "bindings.json"
    const val FOR_CARD_FILE: String = "forCard.txt"
    const val MAX_JSON_BYTES: Int = 512 * 1024

    private const val MAX_SIZE_DEPTH = 16

    /** 扫描到的一个 Live2D 模型（UI / 匹配 / 绑定共用）。 */
    data class Live2DModelInfo(
        /** 目录名，也是 models.json / 绑定表里的 modelId */
        val modelId: String,
        /** 展示名：已有 models.json 的 name > model3.json 的 Name > modelId */
        val name: String,
        /** 相对模型目录的入口文件名（第一层的 *.model3.json） */
        val entry: String,
        /** model3.json 的 FileReferences.Motions 键（排序） */
        val motionGroups: List<String> = emptyList(),
        /** model3.json 的 FileReferences.Textures 数组长度 */
        val textures: Int = 0,
        /** .moc3 文件头第 5 字节（读不到 = 0） */
        val mocVersion: Int = 0,
        /** 参数集合签名 "sha1:…"（models.json 优先，否则由 cdi3 / Parameters 计算；没有参数 = null） */
        val paramSig: String? = null,
        /** 参数名（排序去重；models.json 优先） */
        val params: List<String> = emptyList(),
        /** forCard.txt 的内容（显式绑定线索；没有 = null） */
        val forCard: String? = null,
        /** user / packager（保留已有 models.json 的值） */
        val source: String = "user",
        /** 相对资源根的目录：live2d/<modelId> */
        val dir: String = "",
        /** 模型目录总大小（仅用于展示；统计失败按 0） */
        val sizeBytes: Long = 0L,
    )

    /** 被扫描跳过的一个目录（坏目录 / 空目录 / 没有入口文件等）。 */
    data class SkippedModel(val dirName: String, val reason: String)

    data class ScanResult(
        val models: List<Live2DModelInfo> = emptyList(),
        val skipped: List<SkippedModel> = emptyList(),
    )

    /** 一条卡 ↔ 模型匹配（score 0~100）。 */
    data class Live2DMatch(
        val modelId: String,
        val modelName: String,
        val score: Int,
        val basis: List<String>,
        val confidence: String,
    )

    private data class RawModelEntry(
        val name: String? = null,
        val textures: Int? = null,
        val motionGroups: List<String>? = null,
        val mocVersion: Int? = null,
        val params: List<String>? = null,
        val paramSig: String? = null,
        val source: String? = null,
    )

    private sealed interface ModelScan {
        data class Ok(val info: Live2DModelInfo) : ModelScan
        data class Skip(val reason: String) : ModelScan
    }

    // ------------------------------------------------------------------
    // 基础工具
    // ------------------------------------------------------------------

    /**
     * 匹配用的名字归一化：NFKC → 小写 → 去掉空白与常见分隔符（`_ - . / \ · ・ : ： ( ) （ ） [ ] 【 】`）。
     * 与鸿蒙 `Live2DLibrary.normalizeTag` 一致（Java 的 NFKC 对全角/半角、兼容字符归一化）。
     */
    fun normalizeTag(raw: String): String {
        val s = runCatching { Normalizer.normalize(raw.trim(), Normalizer.Form.NFKC) }
            .getOrElse { raw.trim() }
            .lowercase()
        val seps = " \t\r\n_-./\\·・:：()（）[]【】"
        val sb = StringBuilder(s.length)
        for (ch in s) if (ch !in seps) sb.append(ch)
        return sb.toString()
    }

    /** `live2d/hk416_full/hk416.model3.json` → `hk416`（去目录、去 .model3.json 后缀）。 */
    fun entryBase(entry: String): String {
        var base = entry
        val slash = base.lastIndexOf('/')
        if (slash >= 0) base = base.substring(slash + 1)
        if (base.lowercase().endsWith(".model3.json")) {
            base = base.substring(0, base.length - ".model3.json".length)
        }
        return base
    }

    /** UTF-8 文本的 SHA-1 十六进制；失败返回空串（paramSig 缺省不影响其它依据）。 */
    fun sha1Hex(text: String): String = try {
        val data = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        data.joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        ""
    }

    /** 参数集合签名：参数排序去重后以英文逗号拼接，UTF-8 后取 SHA-1。空参数返回 null。 */
    fun paramSigOf(params: List<String>): String? {
        val normalized = params.map { it.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        if (normalized.isEmpty()) return null
        val hex = sha1Hex(normalized.joinToString(","))
        return if (hex.isEmpty()) null else "sha1:$hex"
    }

    // ------------------------------------------------------------------
    // 扫描
    // ------------------------------------------------------------------

    /**
     * 扫描库根下的每个可见子目录，找出含 `*.model3.json`（第一层）的模型。
     *
     *  - 忽略以 `.` 开头的目录（隐藏目录 / `.tmp-*` 导入暂存目录）；
     *  - 名字不合法的目录、空目录、没有入口文件的目录、入口 JSON 坏掉的目录：**跳过并写进 [ScanResult.skipped]**；
     *  - 不抛异常；`root` 不存在 / 不是目录时返回空结果。
     */
    fun scan(root: File, log: (String) -> Unit = {}): ScanResult {
        val models = ArrayList<Live2DModelInfo>()
        val skipped = ArrayList<SkippedModel>()
        val canonicalRoot = runCatching { root.canonicalFile }.getOrNull()
        if (!root.isDirectory || canonicalRoot == null) return ScanResult()
        val existing = readModelsIndex(root, log)
        val dirs = runCatching {
            root.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }.orEmpty()
        }.getOrElse {
            log("模型库目录读取失败：${it.message}")
            emptyList()
        }
        for (dir in dirs) {
            val id = dir.name
            if (id.startsWith(".")) continue
            if (!VirtualLive2D.isSafeModelId(id)) {
                skipped += SkippedModel(id, "目录名不合法（只允许字母/数字/._-，1~64 字符且不能是 . 或 ..）")
                log("跳过目录 $id：目录名不合法")
                continue
            }
            val canonicalDir = runCatching { dir.canonicalFile }.getOrNull()
            if (canonicalDir == null || !canonicalDir.path.startsWith(canonicalRoot.path + File.separator)) {
                skipped += SkippedModel(id, "目录位于模型库之外（符号链接或重解析点）")
                log("跳过目录 $id：目录位于模型库之外")
                continue
            }
            when (val r = scanModel(canonicalDir, id, existing[id], log)) {
                is ModelScan.Ok -> models += r.info
                is ModelScan.Skip -> {
                    skipped += SkippedModel(id, r.reason)
                    log("跳过目录 $id：${r.reason}")
                }
            }
        }
        return ScanResult(models, skipped)
    }

    private fun scanModel(
        dir: File,
        modelId: String,
        existing: RawModelEntry?,
        log: (String) -> Unit,
    ): ModelScan {
        val children = runCatching { dir.listFiles()?.toList() }.getOrNull()
            ?: return ModelScan.Skip("无法读取目录")
        if (children.isEmpty()) return ModelScan.Skip("空目录")
        val files = children.filter { it.isFile }.sortedBy { it.name }
        val entryFile = files.firstOrNull {
            !it.name.startsWith(".") && it.name.lowercase().endsWith(".model3.json")
        } ?: return ModelScan.Skip("目录里没有 *.model3.json 入口文件")
        if (!insideCanonical(dir, entryFile)) return ModelScan.Skip("入口文件位于模型目录之外")
        val text = try {
            AtomicText.read(entryFile, MAX_JSON_BYTES.toLong())
        } catch (t: Throwable) {
            return ModelScan.Skip("入口文件读取失败：${t.message}")
        }
        val model3 = try {
            JSONObject(text)
        } catch (t: Throwable) {
            return ModelScan.Skip("model3.json 解析失败：${t.message}")
        }
        val refs = model3.optJSONObject("FileReferences")
            ?: return ModelScan.Skip("model3.json 缺少 FileReferences")
        val model3Name = (model3.opt("Name") as? String)?.trim().orEmpty()

        val refMotions = refs.optJSONObject("Motions")
        val scannedMotions = refMotions?.keys()?.asSequence()?.sorted()?.toList().orEmpty()
        val scannedTextures = refs.optJSONArray("Textures")?.length() ?: 0
        val mocName = (refs.opt("Moc") as? String)?.trim().orEmpty()

        // 参数：model3.json 的 FileReferences.Parameters（字符串或 {Id}）+ 所有 *.cdi3.json 的 Parameters[].Id
        val collected = ArrayList<String>()
        fun addParam(raw: String?) {
            val s = raw?.trim().orEmpty()
            if (s.isNotEmpty() && s !in collected) collected += s
        }
        (refs.opt("Parameters") as? JSONArray)?.let { arr ->
            for (i in 0 until arr.length()) {
                when (val item = arr.opt(i)) {
                    is String -> addParam(item)
                    is JSONObject -> addParam(item.opt("Id") as? String)
                }
            }
        }
        val cdiFiles = files.filter { it.name.lowercase().endsWith(".cdi3.json") }.sortedBy { it.name }
        for (f in cdiFiles) {
            if (!insideCanonical(dir, f)) continue
            val cdiText = runCatching { AtomicText.read(f, MAX_JSON_BYTES.toLong()) }.getOrNull() ?: continue
            val cdi = runCatching { JSONObject(cdiText) }.getOrNull() ?: continue
            val params = cdi.optJSONArray("Parameters") ?: continue
            for (i in 0 until params.length()) {
                val item = params.optJSONObject(i) ?: continue
                addParam(item.opt("Id") as? String)
            }
        }
        val scannedParams = collected.distinct().sorted()

        val name = existing?.name ?: model3Name.ifEmpty { modelId }
        val textures = existing?.textures ?: scannedTextures
        // 动作组：扫描结果优先，扫不到时回退已有清单（与鸿蒙 scanModel 一致）
        val motionGroups = scannedMotions.ifEmpty { existing?.motionGroups.orEmpty() }
        val params = existing?.params?.takeIf { it.isNotEmpty() } ?: scannedParams
        val paramSig = existing?.paramSig?.takeIf { it.isNotEmpty() } ?: paramSigOf(params)
        val mocVersion = existing?.mocVersion?.takeIf { it > 0 } ?: readMocVersion(dir, files, mocName)

        return ModelScan.Ok(
            Live2DModelInfo(
                modelId = modelId,
                name = name,
                entry = entryFile.name,
                motionGroups = motionGroups,
                textures = textures,
                mocVersion = mocVersion,
                paramSig = paramSig,
                params = params,
                forCard = readForCard(dir),
                source = existing?.source ?: "user",
                dir = "live2d/$modelId",
                sizeBytes = directorySize(dir),
            ),
        )
    }

    private fun readMocVersion(dir: File, files: List<File>, mocName: String): Int {
        var mocFile: File? = null
        val trimmed = mocName.trim()
        if (trimmed.isNotEmpty() && !trimmed.startsWith("/") && !trimmed.contains('\\')) {
            val parts = trimmed.split('/')
            if (parts.all { VirtualLive2D.isSafeRelativeSegment(it) }) {
                val candidate = runCatching {
                    File(dir, parts.joinToString(File.separator)).canonicalFile
                }.getOrNull()
                if (candidate != null && insideCanonical(dir, candidate) && candidate.isFile) {
                    mocFile = candidate
                }
            }
        }
        if (mocFile == null) {
            mocFile = files.firstOrNull {
                !it.name.startsWith(".") && it.name.lowercase().endsWith(".moc3") && insideCanonical(dir, it)
            }
        }
        val target = mocFile ?: return 0
        return try {
            FileInputStream(target).use { input ->
                val head = ByteArray(8)
                var n = 0
                while (n < head.size) {
                    val r = input.read(head, n, head.size - n)
                    if (r <= 0) break
                    n += r
                }
                val isMoc3 = n >= 5 && head[0] == 'M'.code.toByte() && head[1] == 'O'.code.toByte() &&
                    head[2] == 'C'.code.toByte() && head[3] == '3'.code.toByte()
                if (isMoc3) head[4].toInt() and 0xFF else 0
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun readForCard(dir: File): String? {
        val file = File(dir, FOR_CARD_FILE)
        if (!file.isFile || !insideCanonical(dir, file)) return null
        val raw = runCatching { AtomicText.read(file, 1024) }.getOrNull() ?: return null
        return raw.trim().lineSequence().firstOrNull()?.trim()?.takeIf { it.isNotEmpty() }
    }

    private fun insideCanonical(dir: File, candidate: File): Boolean {
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return false
        val canonicalCandidate = runCatching { candidate.canonicalFile }.getOrNull() ?: return false
        return canonicalCandidate.path.startsWith(canonicalDir.path + File.separator)
    }

    private fun directorySize(dir: File, depth: Int = 0): Long {
        if (depth > MAX_SIZE_DEPTH) return 0L
        val canonicalDir = runCatching { dir.canonicalFile }.getOrNull() ?: return 0L
        val children = runCatching { dir.listFiles() }.getOrNull() ?: return 0L
        var total = 0L
        for (c in children) {
            val canonicalChild = runCatching { c.canonicalFile }.getOrNull() ?: continue
            if (!canonicalChild.path.startsWith(canonicalDir.path + File.separator)) continue
            total += when {
                c.isFile -> c.length().coerceAtLeast(0L)
                c.isDirectory -> directorySize(c, depth + 1)
                else -> 0L
            }
        }
        return total
    }

    private fun stringArray(value: Any?): List<String>? {
        if (value !is JSONArray) return null
        val out = ArrayList<String>(value.length())
        for (i in 0 until value.length()) {
            val s = (value.opt(i) as? String)?.trim().orEmpty()
            if (s.isNotEmpty() && s !in out) out += s
        }
        return out
    }

    /** 读已有 `models.json`（永不抛）。缺失/空/坏 JSON → 空 Map 并写日志。 */
    private fun readModelsIndex(root: File, log: (String) -> Unit): Map<String, RawModelEntry> {
        val out = HashMap<String, RawModelEntry>()
        val file = File(root, MODELS_INDEX)
        if (!file.exists()) return out
        val text = try {
            AtomicText.read(file, MAX_JSON_BYTES.toLong())
        } catch (t: Throwable) {
            log("models.json 读取失败（按无清单继续）：${t.message}")
            return out
        }
        if (text.isBlank()) {
            log("models.json 为空（按无清单继续）")
            return out
        }
        val rootObj = try {
            JSONObject(text)
        } catch (t: Throwable) {
            log("models.json 解析失败（按无清单继续）：${t.message}")
            return out
        }
        val arr = rootObj.optJSONArray("models")
        if (arr == null) {
            log("models.json 缺少 models 数组（按无清单继续）")
            return out
        }
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            val id = (e.opt("modelId") as? String)?.trim().orEmpty()
            if (id.isEmpty()) continue
            out[id] = RawModelEntry(
                name = (e.opt("name") as? String)?.trim()?.takeIf { it.isNotEmpty() },
                textures = (e.opt("textures") as? Number)?.toInt()?.takeIf { it >= 0 },
                motionGroups = stringArray(e.opt("motionGroups"))?.takeIf { it.isNotEmpty() },
                mocVersion = (e.opt("mocVersion") as? Number)?.toInt()?.takeIf { it > 0 },
                params = stringArray(e.opt("params"))?.takeIf { it.isNotEmpty() },
                paramSig = (e.opt("paramSig") as? String)?.trim()?.takeIf { it.isNotEmpty() },
                source = (e.opt("source") as? String)?.trim()?.takeIf { it.isNotEmpty() },
            )
        }
        return out
    }

    /**
     * 把扫描结果写成 `<root>/models.json`（原子写入）。失败返回 false 并写日志，不抛；
     * 调用方不应因清单写失败而放弃扫描/绑定。
     *
     * 合并规则（同鸿蒙）：扫描前先读已有清单，同 modelId 的 name / params / paramSig / textures /
     * mocVersion / source 沿用已有值；motionGroups 以本次扫描为准，扫不到时回退已有值。
     */
    fun writeModelsManifest(root: File, models: List<Live2DModelInfo>, log: (String) -> Unit = {}): Boolean {
        val arr = JSONArray()
        for (m in models) {
            val e = JSONObject()
            e.put("modelId", m.modelId)
            e.put("name", m.name)
            e.put("dir", m.dir.ifEmpty { "live2d/${m.modelId}" })
            e.put("entry", m.entry)
            e.put("params", JSONArray().also { a -> m.params.forEach { a.put(it) } })
            e.put("motionGroups", JSONArray().also { a -> m.motionGroups.forEach { a.put(it) } })
            e.put("paramSig", m.paramSig ?: "")
            e.put("textures", m.textures)
            e.put("mocVersion", m.mocVersion)
            e.put("source", m.source)
            arr.put(e)
        }
        val file = JSONObject()
            .put("version", 1)
            .put("updated", Instant.now().toString())
            .put("models", arr)
        val ok = root.isDirectory && AtomicText.write(File(root, MODELS_INDEX), file.toString() + "\n")
        if (!ok) log("models.json 写入失败（不影响扫描/绑定）")
        return ok
    }

    // ------------------------------------------------------------------
    // 匹配（§4.5 优先级，与鸿蒙 matchModel 一致）
    // ------------------------------------------------------------------

    private fun confidenceRank(c: String): Int = when (c) {
        "high" -> 3
        "medium" -> 2
        else -> 1
    }

    /**
     * 单个卡 ↔ 模型匹配；没有任何依据返回 null。
     *
     * 依据与基础分（多依据可叠加：`score = min(100, 最高基础分 + (依据数-1)*5)`）：
     *  - explicit（forCard == 卡 id 或 modelId == 卡 id）：100，high
     *  - preferredModelId：96，high
     *  - paramSig 相等（忽略大小写）：100，high
     *  - name：归一化相等 90 / 互为前缀 84（high）；仅包含 68（medium）
     *  - motionGroups：卡侧动作组与模型动作组交集占比 ≥0.6 → `60 + round((ratio-0.6)*50)`（60~80）
     *  - textures：贴图数相同单独出现 → 30（low）
     * confidence：有 high 依据，或 ≥2 个依据且 score ≥80 → high；否则 score ≥50 → medium；否则 low。
     */
    fun matchModel(
        cardId: String,
        cardName: String,
        hint: Live2dHint,
        model: Live2DModelInfo,
    ): Live2DMatch? {
        val basis = ArrayList<String>()
        var best = 0
        var strong = false

        // 1) 显式：forCard.txt == 卡 id，或模型目录名 == 卡 id
        val forCard = model.forCard
        if ((!forCard.isNullOrBlank() && forCard == cardId) || model.modelId == cardId) {
            basis += "explicit"
            best = 100
            strong = true
        }
        // 2) 打包器推荐 preferredModelId
        if (hint.preferredModelId.isNotEmpty() && hint.preferredModelId == model.modelId) {
            basis += "preferredModelId"
            if (best < 96) best = 96
            strong = true
        }
        // 3) 参数指纹
        val sig = model.paramSig
        if (hint.paramSig.isNotEmpty() && !sig.isNullOrBlank() && hint.paramSig.equals(sig, ignoreCase = true)) {
            basis += "paramSig"
            best = 100
            strong = true
        }

        // 4) 名字：卡 names / id / name ↔ 模型 modelId / name / entry 基名
        val cardTokens = hint.names + listOf(cardId, cardName)
        val modelTokens = listOf(model.modelId, model.name, entryBase(model.entry))
        var nameKind = 0 // 1 相等，2 互为前缀，3 仅包含
        outer@ for (cRaw in cardTokens) {
            val c = normalizeTag(cRaw)
            if (c.isEmpty()) continue
            for (mRaw in modelTokens) {
                val m = normalizeTag(mRaw)
                if (m.isEmpty()) continue
                if (c == m) {
                    nameKind = 1
                    break@outer
                }
                val shorter = minOf(c.length, m.length)
                if (shorter >= 2 && (c.startsWith(m) || m.startsWith(c))) {
                    if (nameKind == 0 || nameKind > 2) nameKind = 2
                } else if (shorter >= 3 && (c.contains(m) || m.contains(c))) {
                    if (nameKind == 0) nameKind = 3
                }
            }
        }
        when (nameKind) {
            1 -> {
                basis += "name"
                if (best < 90) best = 90
                strong = true
            }
            2 -> {
                basis += "name"
                if (best < 84) best = 84
                strong = true
            }
            3 -> {
                basis += "name"
                if (best < 68) best = 68
            }
        }

        // 5) 动作组：交集占卡侧比例 ≥ 0.6
        if (hint.motionGroups.isNotEmpty() && model.motionGroups.isNotEmpty()) {
            val modelGroups = model.motionGroups.map { normalizeTag(it) }.filter { it.isNotEmpty() }.toSet()
            val hintGroups = hint.motionGroups.map { normalizeTag(it) }.filter { it.isNotEmpty() }
            if (hintGroups.isNotEmpty()) {
                val hit = hintGroups.count { it in modelGroups }
                val ratio = hit.toDouble() / hintGroups.size
                if (ratio >= 0.6) {
                    basis += "motionGroups"
                    val score = 60 + Math.round((ratio - 0.6) * 50.0).toInt()
                    if (best < score) best = score
                }
            }
        }

        // 6) 贴图数相同：弱佐证
        if (hint.textureCount > 0 && model.textures == hint.textureCount) {
            basis += "textures"
            if (basis.size == 1 && best < 30) best = 30
        }

        if (basis.isEmpty()) return null
        val score = (best + maxOf(0, basis.size - 1) * 5).coerceIn(0, 100)
        val confidence = when {
            strong || (basis.size >= 2 && score >= 80) -> "high"
            score >= 50 -> "medium"
            else -> "low"
        }
        return Live2DMatch(
            modelId = model.modelId,
            modelName = model.name.ifEmpty { model.modelId },
            score = score,
            basis = basis,
            confidence = confidence,
        )
    }

    fun matchCard(cardId: String, cardName: String, hint: Live2dHint, models: List<Live2DModelInfo>): List<Live2DMatch> =
        models.mapNotNull { matchModel(cardId, cardName, hint, it) }
            .sortedWith(
                compareByDescending<Live2DMatch> { it.score }
                    .thenByDescending { confidenceRank(it.confidence) }
                    .thenBy { it.modelId },
            )

    fun matchCard(card: CardStore.Card, models: List<Live2DModelInfo>): List<Live2DMatch> =
        matchCard(card.id, card.name, Live2dHint.parse(card.live2dHint), models)

    /**
     * 只取「可自动绑定」的候选：high 且 score ≥80，并且是唯一候选或比第二名高 ≥10 分。
     * 并列 / 领先不足 10 分 / medium / low 一律返回 null（不猜，留给用户选）。
     */
    fun bestAutoBind(matches: List<Live2DMatch>): Live2DMatch? {
        val top = matches.firstOrNull() ?: return null
        if (top.confidence != "high" || top.score < 80) return null
        val second = matches.getOrNull(1)
        if (second != null && second.score > top.score - 10) return null
        return top
    }

    /** 给 UI 的一行依据文案，例如「显式绑定（forCard/目录名） + 参数指纹 · 高置信」。 */
    fun basisText(basis: List<String>, confidence: String? = null): String {
        val parts = basis.map { b ->
            when (b) {
                "explicit" -> "显式绑定（forCard/目录名）"
                "preferredModelId" -> "打包器推荐"
                "paramSig" -> "参数指纹"
                "name" -> "名字"
                "motionGroups" -> "动作组"
                "textures" -> "贴图数"
                "user" -> "用户选择"
                "confirmed" -> "用户确认"
                "bindings.json" -> "打包器绑定表"
                else -> b
            }
        }
        val conf = when (confidence) {
            null, "" -> ""
            "high" -> "高置信"
            "medium" -> "中置信"
            "low" -> "低置信"
            else -> confidence
        }
        val left = parts.joinToString(" + ")
        return listOf(left, conf).filter { it.isNotEmpty() }.joinToString(" · ")
    }

    /** 当前绑定来源的展示名。 */
    fun sourceLabel(source: String): String = when (source) {
        "user" -> "用户选择"
        "packager" -> "bindings.json"
        else -> "自动匹配"
    }
}
