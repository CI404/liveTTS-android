package com.livetts.android.core

import android.content.Context
import android.util.Log
import com.livetts.android.core.live2d.Live2dHint
import com.livetts.android.core.memory.MemoryPrompt
import com.livetts.android.core.persona.PersonaOverrides
import com.livetts.android.persona.LineBank
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * 角色卡 `.lcard` 的**导入 / 列表 / 切换**（A12 Phase 1）。
 *
 * ---------------------------------------------------------------------------
 * 范围（lead 划定的 Phase 1，别扩）
 * ---------------------------------------------------------------------------
 * ✅ 导入（zip → `filesDir/cards/<manifest.id>/`，含 Zip Slip / zip bomb 防护 + 进度）
 * ✅ 列表 + 切换 UI（设置页「角色卡」）
 * ✅ 切换立即生效：台词库 [LineBank] 换掉、人格文本换掉（下次生成用新 system）、持久化
 * ✅ v1/v2 卡内 Live2D 经虚拟域加载；v3 外置库 bindings 留待后续支持。
 * ✅ 卡内 TTS：`contents.voice` / `contents.vits` 指向的 MindSpore Lite `.ms` 语音目录
 *    （[Card.cardVoiceDir] → [ConversationController.setVoice]；arm64、两阶段 22050Hz；
 *    加载/推理失败自动回退内置 ONNX 语音）
 *
 * ---------------------------------------------------------------------------
 * 协议（docs/assets/LCARD_SPEC.md §3，别自己发明）
 * ---------------------------------------------------------------------------
 * `.lcard` = 标准 zip + 根目录 `manifest.json`：
 * ```
 * { "format":"lcard", "version":1, "id":"hk416", "name":"HK416",
 *   "contents": { "live2d":{...}, "vits":{...}, "persona":"persona.txt", "lines":"lines.json" } }
 * ```
 * 校验（照抄规格 §3 的必填项）：
 *  - `format` 必须严格等于 `lcard`；
 *  - `version` 必须是 1..3（>3 = 需要更新的 App，<1 = 坏卡）；
 *  - `id` 必须匹配 `^[a-z0-9_-]{1,32}$`（**它同时是落盘目录名**，所以绝不能放过 `..`/`/`）；
 *  - `name` 非空；
 *  - `contents` 必须是对象；`contents.lines` / `contents.persona` 声明了就必须真实存在。
 *
 * 安全（规格没写，但不做就是漏洞）：
 *  - **Zip Slip**：条目名是绝对路径、含 `..` 段、或含反斜杠/盘符 → 直接拒绝整张卡；
 *  - **zip bomb**：条目数 > [MAX_ENTRIES] 或解压总量 > [MAX_TOTAL_BYTES] → 拒绝；
 *  - 解压先落到 `cards/.tmp-<id>-<ts>/`，**全部成功后才 rename** 成正式目录，
 *    中途失败不会留下半张坏卡。
 */
object CardStore {

    const val TAG = "LivettsCard"

    /** 一张已导入的卡。 */
    data class Card(
        val id: String,
        val name: String,
        val subtitle: String,
        val dir: File,
        /** 卡内台词库（`contents.lines` 指向的文件），null = 卡没声明 */
        val linesFile: File?,
        /** 卡内人格（`contents.persona` 指向的文件），null = 卡没声明 */
        val personaFile: File?,
        /**
         * 卡内 Live2D 模型入口（`contents.live2d.entry`（v1）/`contents.avatar.entry`（v2），
         * 相对卡根目录，例如 `live2d/xya.model3.json`）。null = 卡里没有形象资源。
         *
         * Phase 2：切卡时 [ConversationController] 不碰它，由 MainActivity 调
         * `Live2DController.reloadModelFromCard()`，经 WebView 的虚拟域拦截器加载。
         */
        val live2dEntry: String? = null,
        val language: String = "ja",
        val viewHint: String = "auto",
        val live2dHint: String? = null,
        val voice: String? = null,
        val voiceDir: String? = null,
        val anim: String? = null,
        val voiceNote: String = "沿用宿主声音（日语 ONNX）",
        /**
         * 多引擎场景外观类型（`pmx` / `gltf` / `glb` / `spine`），来自 `contents.anim.type`
         * 或 `contents.avatar.type`（小写）；只有声明的模型/入口文件 `model`/`entry`
         * 真实存在于卡内且路径安全时才非 null。null = 不走场景渲染（Live2D 卡 / 无外观）。
         * 卡内 Live2D 入口 [live2dEntry] 仍优先：两者同时存在时按 Live2D 卡处理。
         */
        val avatarType: String? = null,

    ) {
        val isImportedOnDisk: Boolean get() = dir.isDirectory

        /**
         * 卡内 MindSpore Lite 语音目录（含 `meta.json`、`.ms` 与 G2P 词典）；null = 用内置 ONNX。
         *
         * 只有 [voice] / [voiceDir] 声明了语音、目录是**卡内安全相对路径**（不允许 `..`、
         * 绝对路径、盘符、反斜杠，规范化后仍必须在卡目录内）且 `meta.json` 真实存在时才返回。
         * [voiceDir] 缺省按 `vits`（与 [TtsEngine] 读取 accent_dict 的默认一致）。
         * 目录存在不代表模型可用（可能是不兼容的 `.ms` 或 x86_64 设备）：加载/推理失败时
         * [ConversationController] 会回退内置 ONNX 语音。
         */
        val cardVoiceDir: File?
            get() = resolveCardVoiceDir(dir, voiceDir, voice != null)

        /**
         * 结构化的 `contents.live2dHint`（v3 匹配线索）。每次读取时解析这段很小的 JSON；
         * 坏/空 → 空 hint（present=false），不改变 [live2dHint] 原始字符串的语义。
         */
        val live2dHintParsed: Live2dHint get() = Live2dHint.parse(live2dHint)
    }

    sealed interface ImportResult {
        data class Ok(val card: Card, val entries: Int, val bytes: Long) : ImportResult
        data class Failed(val message: String) : ImportResult
    }

    /** 解压上限：真卡 113 MB / 27 条目；给 8 倍余量。 */
    private const val MAX_TOTAL_BYTES = 512L * 1024 * 1024
    private const val MAX_ENTRIES = 512

    /** `manifest.id` 的合法格式（也是目录名，绝不能含路径分隔符）。 */
    private val ID_RE = Regex("^[a-z0-9_-]{1,32}$")

    // ------------------------------------------------------------------
    // 目录 / 持久化
    // ------------------------------------------------------------------

    fun cardsDir(context: Context): File = File(context.filesDir, "cards").apply { mkdirs() }

    /** 可被 `adb push` 的导入源目录（应用自己的外部目录，FUSE 对同 uid 可见）。 */
    fun importDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "lcard-import").apply { mkdirs() }

    private fun activeFile(context: Context): File = File(cardsDir(context), "active.txt")

    /** 当前生效的卡 id（没有 = 用内置人格/台词）。 */
    fun activeId(context: Context): String? {
        val f = activeFile(context)
        if (!f.isFile) return null
        return runCatching { f.readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    fun setActiveId(context: Context, id: String?) {
        val f = activeFile(context)
        if (id == null) {
            f.delete()
        } else {
            f.writeText(id)
        }
        Log.i(TAG, "active card id -> ${id ?: "(builtin)"}")
    }

    // ------------------------------------------------------------------
    // 列表
    // ------------------------------------------------------------------

    /** 扫 `filesDir/cards/<id>/manifest.json`（**只读，不加载**）。 */
    fun list(context: Context): List<Card> {
        val root = cardsDir(context)
        val out = ArrayList<Card>()
        root.listFiles()?.forEach { dir ->
            if (!dir.isDirectory || dir.name.startsWith(".")) return@forEach
            val manifest = File(dir, "manifest.json")
            if (!manifest.isFile) return@forEach
            val parsed = runCatching { parseManifest(manifest.readText(Charsets.UTF_8)) }
            parsed.onFailure { Log.w(TAG, "listCards: bad manifest in ${dir.name}: ${it.message}") }
            val info = parsed.getOrNull() ?: return@forEach
            out += Card(
                id = info.id,
                name = info.name,
                subtitle = info.subtitle,
                language = info.language, viewHint = info.viewHint, live2dHint = info.live2dHint,
                voice = info.voice, voiceDir = info.voiceDir, anim = info.anim,
                voiceNote = voiceNoteFor(dir, info),
                avatarType = sceneAvatarType(dir, info.avatarType, info.avatarPath),
                dir = dir,
                linesFile = info.linesPath?.let { File(dir, it) }?.takeIf { it.isFile },
                live2dEntry = info.live2dPath?.let { File(dir, it) }?.takeIf { it.isFile }?.let { info.live2dPath },
                personaFile = info.personaPath?.let { File(dir, it) }?.takeIf { it.isFile },
            )
        }
        return out.sortedBy { it.name }
    }

    fun active(context: Context): Card? = activeId(context)?.let { id ->
        list(context).firstOrNull { it.id == id }
    }

    /**
     * 让当前 active 卡真正生效。
     *
     * - 台词库：[LineBank.configure] 传**卡目录**（它自己找 `<dir>/lines.json`；
     *   传 lines.json 文件路径会走"zip 条目"分支而失败）；
     * - 人格：`override（filesDir/persona_overrides/<scope>.txt，trim 非空）> 卡内 persona.txt（trim 非空）
     *   > 内置中性默认`（[PersonaOverrides]）。生效文本交给 [ConversationController.setCardPersona]，
     *   system 变了 A9 的 warm 快照会在下一次生成时重建（真机 ~33 s / 模拟器 ~10 s）；
     * - 没有 active 卡 → 台词回落到内置；人格仍可由默认作用域（`.default`）的 override 覆盖，
     *   否则就是内置中性默认。
     *
     * 切卡天然隔离：每张卡的 override 存在以卡片 id 命名的独立文件里，互不影响。
     *
     * @return 生效的卡（null = 已切回内置）
     */
    fun applyActive(context: Context): Card? {
        val filesDir = context.filesDir
        val active = active(context)
        // 角色声音随卡切换：卡内 MindSpore Lite `.ms` 语音（不兼容/缺失时回退内置 ONNX）；
        // 内置角色传 null。必须在设置台词/人格之前排队，切卡后的第一次朗读用新声音。
        ConversationController.setVoice(active?.cardVoiceDir)
        if (active == null) {
            LineBank.configure(null)
            val scope = PersonaOverrides.scopeForCard(null)
            val override = PersonaOverrides.read(filesDir, scope)
            val resolved = PersonaOverrides.resolveForController(override, null)
            ConversationController.setCardPersona(resolved.text, resolved.origin)
            // 内置人格也有自己的记忆 / 状态 / 日记（隔离在隐藏目录），不能沿用上一张卡。
            ConversationController.setMemoryCardId(MemoryPrompt.BUILTIN_CARD_ID)
            Log.i(
                TAG,
                "applyActive: builtin persona + builtin lines; " +
                    "persona=${resolved.text?.let { "${it.length} chars" } ?: "default"} " +
                    "source=${resolved.origin} scope=$scope",
            )
            return null
        }
        if (active.anim != null) Log.i(TAG, "card=${active.id}: anim parsed but ignored on Android")
        Log.i(TAG, "card=${active.id}: language=${active.language}; ${active.voiceNote}")
        LineBank.configure(active.dir.absolutePath)
        val persona = active.personaFile
            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        val scope = PersonaOverrides.scopeForCard(active.id)
        val override = PersonaOverrides.read(filesDir, scope)
        val resolved = PersonaOverrides.resolveForController(override, persona)
        ConversationController.setCardPersona(resolved.text, resolved.origin)
        // 记忆 / 状态 / 日记 / 最近对话按卡目录隔离：冷启与切卡都在这里切换归属。
        ConversationController.setMemoryCardId(active.id)
        Log.i(
            TAG,
            "applyActive: id=${active.id} name=${active.name} " +
                "lines=${active.linesFile?.name ?: "missing"} " +
                "persona=${resolved.text?.let { "${it.length} chars" } ?: "missing"} " +
                "source=${resolved.origin} override=${override?.length ?: 0} " +
                "cardPersona=${persona?.length ?: 0} scope=$scope " +
                "linesSource=${LineBank.source()}",
        )
        return active
    }

    /** 切到某张卡（先落盘 active id，再 apply）。 */
    fun switchTo(context: Context, card: Card): Card? {
        setActiveId(context, card.id)
        return applyActive(context)
    }

    /** 切回内置（鸿蒙叫法是"内置卡"）。 */
    fun switchToBuiltin(context: Context) {
        setActiveId(context, null)
        applyActive(context)
    }

    // ------------------------------------------------------------------
    // 导入
    // ------------------------------------------------------------------

    /** 扫描可导入的 `.lcard`：应用外部目录 + 公共 Download（后者在 Android 11+ 可能读不到，跳过即可）。 */
    fun scanImportSources(context: Context): List<File> {
        val dirs = listOfNotNull(
            importDir(context),
            File("/sdcard/Download"),
            context.getExternalFilesDir(null)?.let { File(it, "Download") },
        ).distinctBy { it.absolutePath }
        val out = ArrayList<File>()
        for (d in dirs) {
            val files = runCatching {
                d.listFiles()
                    ?.filter { it.isFile && it.name.endsWith(".lcard", ignoreCase = true) }
                    .orEmpty()
            }.getOrElse { emptyList() }
            if (files.isNotEmpty()) Log.i(TAG, "scan ${d.absolutePath}: ${files.map { it.name }}")
            out += files
        }
        return out.distinctBy { it.absolutePath }.sortedBy { it.name }
    }

    /**
     * 导入一个 `.lcard`。
     *
     * @param onProgress (已复制条目, 总条目)；从**工作线程**回调，调用方自己切主线程
     */
    fun import(
        context: Context,
        lcard: File,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
    ): ImportResult {
        if (!lcard.isFile) return ImportResult.Failed("找不到文件：${lcard.absolutePath}")
        val t0 = System.currentTimeMillis()
        Log.i(TAG, "import start: ${lcard.absolutePath} (${lcard.length()} B)")
        return try {
            ZipFile(lcard).use { zip ->
                val entries = zip.entries().toList()
                if (entries.size > MAX_ENTRIES) {
                    return ImportResult.Failed("卡片条目太多（${entries.size} > $MAX_ENTRIES），拒绝解压")
                }
                // ---- 1) 先算总量 + 逐条 Zip Slip 检查（**整卡拒绝**，不是跳过该条目）----
                var totalBytes = 0L
                for (e in entries) {
                    val name = e.name
                    val bad = zipSlipReason(name)
                    if (bad != null) {
                        Log.e(TAG, "import rejected: zip-slip entry '$name' ($bad)")
                        return ImportResult.Failed("卡片包含不安全的路径：$name（$bad）")
                    }
                    totalBytes += e.size.coerceAtLeast(0L)
                }
                if (totalBytes > MAX_TOTAL_BYTES) {
                    return ImportResult.Failed(
                        "卡片解压后太大（${totalBytes / (1024 * 1024)} MB > " +
                            "${MAX_TOTAL_BYTES / (1024 * 1024)} MB），拒绝解压",
                    )
                }
                // ---- 2) 读 manifest（必须在根目录）----
                val manifestEntry = zip.getEntry("manifest.json")
                    ?: return ImportResult.Failed("不是角色卡：压缩包根目录没有 manifest.json")
                val manifestText = zip.getInputStream(manifestEntry)
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val info = try {
                    parseManifest(manifestText)
                } catch (t: Throwable) {
                    return ImportResult.Failed("manifest 解析失败：${t.message}")
                }
                // ---- 3) 解压到临时目录（全部成功才改名）----
                val root = cardsDir(context)
                val finalDir = File(root, info.id)
                val tmpDir = File(root, ".tmp-${info.id}-${System.currentTimeMillis()}")
                tmpDir.deleteRecursively()
                if (!tmpDir.mkdirs()) return ImportResult.Failed("无法创建临时目录：${tmpDir.absolutePath}")
                var done = 0
                var written = 0L
                try {
                    for (e in entries) {
                        if (e.isDirectory) {
                            File(tmpDir, e.name).mkdirs()
                            continue
                        }
                        val target = File(tmpDir, e.name)
                        val parent = target.parentFile
                        if (parent != null && !parent.isDirectory && !parent.mkdirs()) {
                            throw java.io.IOException("无法创建目录：${parent.absolutePath}")
                        }
                        // 双保险：目标规范化后必须仍在 tmpDir 内
                        if (!target.canonicalPath.startsWith(tmpDir.canonicalPath + File.separator)) {
                            throw java.io.IOException("条目逃逸出目标目录：${e.name}")
                        }
                        zip.getInputStream(e).use { input ->
                            FileOutputStream(target).use { out -> copyTo(input, out) }
                        }
                        written += target.length()
                        done += 1
                        onProgress(done, entries.size)
                    }
                    // ---- 4) 校验声明过的文件真的在 ----
                    info.linesPath?.let {
                        if (!File(tmpDir, it).isFile) {
                            return ImportResult.Failed("卡片缺少台词库：$it")
                        }
                    }
                    info.personaPath?.let {
                        if (!File(tmpDir, it).isFile) {
                            return ImportResult.Failed("卡片缺少人格文件：$it")
                        }
                    }
                    // ---- 5) 原子替换 ----
                    if (finalDir.exists()) finalDir.deleteRecursively()
                    if (!tmpDir.renameTo(finalDir)) {
                        return ImportResult.Failed("无法把卡片移动到 ${finalDir.absolutePath}")
                    }
                    val card = Card(
                        id = info.id,
                        name = info.name,
                        subtitle = info.subtitle,
                        language = info.language, viewHint = info.viewHint, live2dHint = info.live2dHint,
                        voice = info.voice, voiceDir = info.voiceDir, anim = info.anim,
                        voiceNote = voiceNoteFor(finalDir, info),
                        avatarType = sceneAvatarType(finalDir, info.avatarType, info.avatarPath),
                        dir = finalDir,
                        linesFile = info.linesPath?.let { File(finalDir, it) }?.takeIf { it.isFile },
                        live2dEntry = info.live2dPath?.let { File(finalDir, it) }?.takeIf { it.isFile }?.let { info.live2dPath },
                        personaFile = info.personaPath?.let { File(finalDir, it) }?.takeIf { it.isFile },
                    )
                    Log.i(
                        TAG,
                        "import OK: id=${card.id} name=${card.name} entries=$done " +
                            "bytes=$written ms=${System.currentTimeMillis() - t0} dir=${finalDir.absolutePath}",
                    )
                    ImportResult.Ok(card, done, written)
                } finally {
                    if (tmpDir.exists()) tmpDir.deleteRecursively()
                }
            }
        } catch (t: Throwable) {
            Log.e(TAG, "import failed: ${lcard.name}", t)
            ImportResult.Failed("导入失败：${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** 从 SAF 拿到的 Uri 导入：先复制到 cache 再走 [import]。 */
    fun importUri(
        context: Context,
        open: (android.net.Uri) -> InputStream?,
        uri: android.net.Uri,
        suggestedName: String = "imported.lcard",
    ): ImportResult {
        val cache = File(context.cacheDir, "lcard-import").apply { mkdirs() }
        val tmp = File(cache, suggestedName.substringAfterLast('/').ifEmpty { "imported.lcard" })
        return try {
            open(uri)?.use { input ->
                FileOutputStream(tmp).use { out -> copyTo(input, out) }
            } ?: return ImportResult.Failed("无法读取所选文件")
            import(context, tmp)
        } catch (t: Throwable) {
            Log.e(TAG, "importUri failed", t)
            ImportResult.Failed("读取所选文件失败：${t.message}")
        } finally {
            tmp.delete()
        }
    }

    // ------------------------------------------------------------------
    // 内部
    // ------------------------------------------------------------------

    internal class ManifestInfo(
        val id: String,
        val name: String,
        val subtitle: String,
        val linesPath: String?,
        val personaPath: String?,
        val live2dPath: String?,
        val language: String,
        val viewHint: String,
        val live2dHint: String?,
        val voice: String?,
        val voiceDir: String?,
        val anim: String?,
        /** `pmx` / `gltf` / `glb` / `spine`（已小写）；其它类型或未声明 = null。 */
        val avatarType: String?,
        /** 场景外观的模型/骨架路径（相对卡根目录，`model` 优先，其次 `entry`）；不安全路径 = null。 */
        val avatarPath: String?,
    )

    /** 按规格 §3 校验 manifest；任何一条不满足都抛 [IllegalArgumentException]（消息给用户看）。 */
    internal fun parseManifest(text: String): ManifestInfo {
        val root = JSONObject(text)
        val format = root.optString("format", "")
        require(format == "lcard") { "不是角色卡（format=$format，应为 lcard）" }
        val version = root.optInt("version", 0)
        require(version >= 1) { "manifest 的 version 非法（$version）" }
        require(version <= 3) { "这张卡需要更新的 App（version=$version）" }
        val id = root.optString("id", "").trim()
        require(id.isNotEmpty()) { "manifest 缺少 id" }
        require(ID_RE.matches(id)) { "manifest 的 id 非法：$id（只允许小写字母/数字/_-）" }
        val name = root.optString("name", "").trim()
        require(name.isNotEmpty()) { "manifest 缺少 name" }
        require(!root.isNull("contents")) { "manifest 缺少 contents" }
        val contents = root.optJSONObject("contents")
            ?: throw IllegalArgumentException("manifest 缺少 contents")
        val avatar = contents.optJSONObject("avatar") ?: contents.optJSONObject("live2d")
        val voice = contents.optJSONObject("voice") ?: contents.optJSONObject("vits")
        // 多引擎场景外观：contents.anim 优先，其次 contents.avatar（与 GPT 卡格式一致）。
        val sceneAvatar = contents.optJSONObject("anim") ?: contents.optJSONObject("avatar")
        val sceneType = sceneAvatar?.optString("type")?.trim()?.lowercase()
            ?.takeIf { it in SCENE_AVATAR_TYPES }
        val scenePath = sceneAvatar
            ?.let { it.optString("model").ifBlank { it.optString("entry") } }
            ?.trim()?.takeIf { it.isNotEmpty() && zipSlipReason(it) == null }
        return ManifestInfo(
            id = id,
            name = name,
            subtitle = root.optString("subtitle", ""),
            language = if (version >= 3) root.optString("language", "ja").also {
                require(it in listOf("ja", "zh", "other")) { "manifest.language must be ja/zh/other" }
            } else "ja",
            viewHint = (avatar?.optString("viewHint") ?: root.optString("viewHint", "auto"))
                .takeIf { it in listOf("full", "bust", "auto") } ?: "auto",
            live2dHint = contents.optJSONObject("live2dHint")?.toString(),
            voice = voice?.toString(),
            voiceDir = voice?.optString("dir")?.takeIf { it.isNotEmpty() }?.also {
                require(zipSlipReason(it) == null) { "unsafe voice directory" }
            },
            anim = (contents.optJSONObject("anim") ?: avatar?.takeIf { it.optString("type") in listOf("pmx", "gltf", "image") })?.toString(),
            avatarType = sceneType,
            avatarPath = scenePath,
            linesPath = contents.optString("lines", "").ifEmpty { null },
            // v1 用 contents.live2d.entry，v2 用 contents.avatar.entry（LCARD_SPEC §3.1）
            live2dPath = contents.optJSONObject("live2d")?.optString("entry", "")?.ifEmpty { null }
                ?: contents.optJSONObject("avatar")?.takeIf { it.optString("type", "live2d") == "live2d" }?.optString("entry", "")?.ifEmpty { null },
            personaPath = contents.optString("persona", "").ifEmpty { null },
        )
    }

    /** 返回 null = 安全；否则返回人话原因。 */
    internal fun zipSlipReason(entryName: String): String? {
        if (entryName.isEmpty()) return "空条目名"
        if (entryName.startsWith("/") || entryName.startsWith("\\")) return "绝对路径"
        if (Regex("^[A-Za-z]:").containsMatchIn(entryName)) return "带盘符"
        if (entryName.contains('\\')) return "含反斜杠"
        val norm = entryName.replace('\\', '/')
        if (norm.split('/').any { it == ".." }) return "含 .. 路径段"
        return null
    }

    /**
     * 解析卡内语音目录。纯函数，供 [Card.cardVoiceDir] 与单元测试共用：
     * 语音目录必须是卡目录内的安全相对路径且含 `meta.json`，否则 null（回退内置语音）。
     */
    internal fun resolveCardVoiceDir(cardDir: File, voiceDir: String?, hasVoice: Boolean): File? {
        if (!hasVoice) return null
        val rel = voiceDir?.takeIf { it.isNotBlank() } ?: "vits"
        if (zipSlipReason(rel) != null) return null
        val root = runCatching { cardDir.canonicalFile }.getOrNull() ?: return null
        val dir = runCatching { File(root, rel).canonicalFile }.getOrNull() ?: return null
        if (dir != root && !dir.path.startsWith(root.path + File.separator)) return null
        return dir.takeIf { File(it, "meta.json").isFile }
    }

    private fun voiceNoteFor(cardDir: File, info: ManifestInfo): String =
        if (resolveCardVoiceDir(cardDir, info.voiceDir, info.voice != null) != null) {
            "卡内语音：MindSpore Lite（.ms；arm64，两阶段 22050Hz；不兼容时回退内置 ONNX 语音）"
        } else if (info.voice != null) {
            "卡内语音缺少 meta.json（或路径无效），沿用宿主声音（日语 ONNX）"
        } else {
            "沿用宿主声音（日语 ONNX）"
        }

    /** 场景外观可用的类型（scene.js：pmx 走 pmx.html，其余走 scene.html 的 glTF/Spine 适配器）。 */
    private val SCENE_AVATAR_TYPES = setOf("pmx", "gltf", "glb", "spine")

    /**
     * 只有类型受支持且声明的模型/入口文件真实存在于卡内时才启用场景渲染：
     * 文件缺失时退回普通处理（不重建 WebView，避免 scene 页对缺失文件报错白屏）。
     */
    internal fun sceneAvatarType(cardDir: File, avatarType: String?, avatarPath: String?): String? {
        val type = avatarType?.takeIf { it in SCENE_AVATAR_TYPES } ?: return null
        val path = avatarPath ?: return null
        if (zipSlipReason(path) != null) return null
        val root = runCatching { cardDir.canonicalFile }.getOrNull() ?: return null
        val target = runCatching { File(root, path).canonicalFile }.getOrNull() ?: return null
        if (!target.path.startsWith(root.path + File.separator)) return null
        return type.takeIf { target.isFile }
    }

    private fun copyTo(input: InputStream, out: FileOutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
    }
}
