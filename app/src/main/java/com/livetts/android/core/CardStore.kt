package com.livetts.android.core

import android.content.Context
import android.util.Log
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
 * ❌ Live2D 模型跟着换（卡里的 `live2d/` 是另一套资源，现在是烘焙进 model_data.js 的，属 Phase 2）
 * ❌ 卡内 TTS（卡里是 MindSpore `.ms`，我们用 ONNX，见 docs/assets/LCARD_SPEC.md §8）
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
        val avatarType: String? = null,
        val voice: File? = null,
        /** 角色语言（`manifest.json` 根级 `language`，`zh`/`ja`）；缺省按日语声线处理。 */
        val language: String? = null,
    ) {
        val isImportedOnDisk: Boolean get() = dir.isDirectory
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
    fun list(context: Context, only: String? = null): List<Card> {
        val root = cardsDir(context)
        val out = ArrayList<Card>()
        (if (only == null) root.listFiles() else arrayOf(File(root, only)))?.forEach { dir ->
            if (!dir.isDirectory || dir.name.startsWith(".")) return@forEach
            val manifest = File(dir, "manifest.json")
            if (!manifest.isFile) return@forEach
            val parsed = runCatching { parseManifest(manifest.readText(Charsets.UTF_8)) }
            parsed.onFailure { Log.w(TAG, "listCards: bad manifest in ${dir.name}: ${it.message}") }
            val info = parsed.getOrNull() ?: return@forEach
            if (info.id != dir.name) return@forEach
            val binding = File(dir, ".bound/entry.txt")
            val bound = if (binding.isFile) runCatching { binding.readText() }.getOrNull()
                ?.takeIf { zipSlipReason(it) == null && File(dir, ".bound/$it").isFile } else null
            out += Card(
                id = info.id,
                name = info.name,
                subtitle = info.subtitle,
                dir = dir,
                voice = info.voicePath?.let { File(dir, it) }?.takeIf { File(it, "meta.json").isFile },
                avatarType = info.avatarType?.takeIf { info.avatarPath != null && File(dir, info.avatarPath).isFile },
                language = info.language,
                linesFile = info.linesPath?.let { File(dir, it) }?.takeIf { it.isFile },
                live2dEntry = bound?.let { ".bound/$it" } ?: info.live2dPath?.let { File(dir, it) }?.takeIf { it.isFile }?.let { info.live2dPath },
                personaFile = info.personaPath?.let { File(dir, it) }?.takeIf { it.isFile },
            )
        }
        return out.sortedBy { it.name }
    }

    fun active(context: Context): Card? = activeId(context)?.let { id ->
        if (!ID_RE.matches(id)) return@let null
        list(context, id).firstOrNull { it.id == id }
    }

    /**
     * 让当前 active 卡真正生效。
     *
     * - 台词库：[LineBank.configure] 传**卡目录**（它自己找 `<dir>/lines.json`；
     *   传 lines.json 文件路径会走"zip 条目"分支而失败）；
     * - 人格：[ConversationController.setCardPersona] 读 `persona.txt`，system 变了
     *   A9 的 warm 快照会在下一次生成时重建（真机 ~33 s / 模拟器 ~10 s）；
     * - 没有 active 卡 → 全部回落到内置（[LineBank.configure] null + persona null）。
     *
     * @return 生效的卡（null = 已切回内置）
     */
    fun applyActive(context: Context): Card? {
        val active = active(context)
        ConversationController.setVoice(active?.voice)
        if (active == null) {
            LineBank.configure(null)
            ConversationController.setCardPersona(null)
            Log.i(TAG, "applyActive: builtin persona + builtin lines")
            return null
        }
        LineBank.configure(active.linesFile?.absolutePath ?: active.dir.absolutePath)
        val persona = active.personaFile
            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
        ConversationController.setCardPersona(persona)
        Log.i(
            TAG,
            "applyActive: id=${active.id} name=${active.name} " +
                "lines=${active.linesFile?.name ?: "missing"} " +
                "persona=${if (persona == null) "missing" else "${persona.length} chars"} " +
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
    @Synchronized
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
                require(manifestEntry.size in 1..(2L shl 20)) { "清单大小无效" }
                val manifestText = zip.getInputStream(manifestEntry)
                    .bufferedReader(Charsets.UTF_8).use { it.readText() }
                val info = try {
                    parseManifest(manifestText)
                } catch (t: Throwable) {
                    return ImportResult.Failed("manifest 解析失败：${t.message}")
                }
                // ---- 3) 解压到临时目录（全部成功才改名）----
                val root = cardsDir(context)
                if (entries.any { it.name.split('/').contains(".bound") } ||
                    (JSONObject(manifestText).optInt("version") == 3 && entries.any { it.name.endsWith(".model3.json", true) || it.name.endsWith(".moc3", true) }))
                    return ImportResult.Failed("请将 Live2D 模型单独打包绑定")
                if (info.id == activeId(context)) return ImportResult.Failed("请先切换到内置角色，再更新当前卡片")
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
                    if (info.avatarType != null) require(info.avatarPath != null && File(tmpDir, info.avatarPath).isFile) { "卡片缺少外观模型" }
                    info.live2dPath?.let { require(File(tmpDir, it).isFile) { "卡片缺少外观入口" } }
                    // ---- 5) 原子替换 ----
                    LocalImports.replaceDirectory(tmpDir, finalDir)
                    val card = Card(
                        id = info.id,
                        name = info.name,
                        subtitle = info.subtitle,
                        dir = finalDir,
                        linesFile = info.linesPath?.let { File(finalDir, it) }?.takeIf { it.isFile },
                        live2dEntry = info.live2dPath?.let { File(finalDir, it) }?.takeIf { it.isFile }?.let { info.live2dPath },
                        personaFile = info.personaPath?.let { File(finalDir, it) }?.takeIf { it.isFile },
                        avatarType = info.avatarType?.takeIf { info.avatarPath != null && File(finalDir, info.avatarPath).isFile },
                        voice = info.voicePath?.let { File(finalDir, it) }?.takeIf { File(it, "meta.json").isFile },
                        language = info.language,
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
        val tmp = runCatching { File.createTempFile("card-", ".lcard", cache) }.getOrElse { return ImportResult.Failed("无法创建缓存文件") }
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
        val avatarType: String?,
        val avatarPath: String?,
        val language: String?,
        val voicePath: String?,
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
        val avatar = contents.optJSONObject("avatar")
        if (version == 3) {
            require(!contents.has("live2d") && !avatar?.optString("type").equals("live2d", true) &&
                !contents.optJSONObject("anim")?.optString("type").equals("live2d", true)) {
                "v3 卡请单独绑定 Live2D 模型"
            }
        }
        fun path(value: String?): String? = value?.takeIf { it.isNotBlank() }?.also {
            require(zipSlipReason(it) == null) { "卡内路径无效" }
        }
        val anim = contents.optJSONObject("anim") ?: avatar
        val type = anim?.optString("type")?.lowercase()?.takeIf { it in listOf("pmx", "gltf", "glb", "spine") }
        val voice = contents.optJSONObject("voice") ?: contents.optJSONObject("vits")
        return ManifestInfo(
            avatarType = type,
            avatarPath = path(anim?.optString("model")?.ifBlank { anim.optString("entry") }),
            voicePath = path(voice?.optString("dir", "vits")),
            language = root.optString("language", "").ifBlank { null }?.lowercase()
                ?.takeIf { it == "zh" || it == "ja" },
            id = id,
            name = name,
            subtitle = root.optString("subtitle", ""),
            linesPath = path(contents.optString("lines", "")),
            // v1 用 contents.live2d.entry，v2 用 contents.avatar.entry（LCARD_SPEC §3.1）
            live2dPath = if (version == 3) null else path(contents.optJSONObject("live2d")?.optString("entry"))
                ?: path(avatar?.takeIf { it.optString("type", "live2d").equals("live2d", true) }?.optString("entry")),
            personaPath = path(contents.optString("persona", "")),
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

    private fun copyTo(input: InputStream, out: FileOutputStream) {
        val buf = ByteArray(64 * 1024)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
    }
}
