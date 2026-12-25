package com.livetts.android.persona

import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipFile
import kotlin.random.Random

/**
 * 台词库里的一条台词。
 *
 * 对应 `lines.json` 里的 `{"key":…, "text":…, "zh":…}`。`text` 是日语（送 TTS），
 * `zh` 是中文（上气泡）。两者都已由卡作者写成假名/汉字混排，**不再假名化**。
 */
data class PersonaLine(val key: String, val text: String, val zh: String)

/**
 * 角色卡台词库：给「轻点角色 = 说一句话」用。
 *
 * 规格来源：docs/assets/LCARD_SPEC.md（下称 LCARD）§9 决策 6/7 与
 * `docs/reminder/SPEC.md` §4（台词来源优先级）。
 *
 * ---------------------------------------------------------------------------
 * 为什么要"懒加载"，为什么不能整包读
 * ---------------------------------------------------------------------------
 * 角色卡是 **113 MB 的 ZIP**（`hk416_full.lcard` 118,028,125 B，里面 92 MB 是
 * `vits/mel2wav.ms`、28 MB 是 `vits/text2dur.ms`、还有 5 MB 的 Live2D 贴图）。
 * 台词文件 `lines.json` 只有 **8,776 B**（压缩后 1,100 B）。所以：
 *
 *  - **懒加载**：`configure()`（切卡时调）只记路径，第一次真正要台词时才读。
 *    启动路径上一行 IO 都不做。
 *  - **只读一个条目**：`ZipFile` 打开时只读中央目录（几 KB），取完 `lines.json`
 *    立刻关闭，**不解压**其它条目。实测耗时可忽略（单测里对真卡有断言）。
 *
 * ---------------------------------------------------------------------------
 * 卡片不存在 / 读不出来时的兜底
 * ---------------------------------------------------------------------------
 * 一律回落到 [DEFAULT_LINES]（9 条内置台词，键覆盖头部与身体两套契约），
 * 并记一条日志说明原因。台词永远是"有得说"的状态 —— 轻点没反应比说错更糟。
 *
 * ---------------------------------------------------------------------------
 * 与提醒模块的关系（别搞混）
 * ---------------------------------------------------------------------------
 * `docs/reminder/SPEC.md` §4 的台词优先级是「先问角色（LLM 现生成）→ 拿不到用槽位内置
 * 默认台词」，而**铁律 3「台词在设置时定稿」**的意思是响铃那一刻不跑任何生成
 * （系统后台响铃时 App 代码不运行）。所以：
 *  - 提醒的兜底台词在提醒模块自己的槽位里（`reminder/Slot.kt`），不在这个类；
 *  - 这里的台词是**用户主动轻点**时才播的，可以随时读；
 *  - 提醒的「生成一句」走 `ReminderConfig.sayProvider` 回调，绝不在这里 new LLM。
 */
object LineBank {

    /**
     * 轻点头部的 key 契约（LCARD §9 决策 7，来自 `Index.ets:27-28`）。
     *
     * 鸿蒙的做法是「逐个 key 找第一个命中，全不命中退 `lines[0]`」。这里改成
     * **在命中的几个 key 里随机**（任务要求"随机一条台词"），语义更接近"角色随机说话"。
     * 需要鸿蒙那种"第一个命中"的行为请直接用 [byKey]。
     */
    private val HEAD_KEYS = listOf("tap_head", "hello", "wait", "good")

    /** 轻点身体的 key 契约（同 LCARD §9 决策 7）。 */
    private val BODY_KEYS = listOf("tap_body", "ready", "thanks", "bye")

    /**
     * 内置兜底台词（9 条，卡不存在时用）。
     *
     * 约束（照 PERSONA_PORT §9.3 的硬要求）：**日语侧不含阿拉伯数字**，因为端侧 G2P
     * 会把数字整段丢掉；也不含 emoji。中文侧可以更口语。
     */
    val DEFAULT_LINES: List<PersonaLine> = listOf(
        PersonaLine("hello", "こんにちは。", "你好。"),
        PersonaLine("tap_head", "な、なに？", "什、什么？"),
        PersonaLine("tap_body", "くすぐったい…", "好痒…"),
        PersonaLine("wait", "少し待ってて。", "等一下。"),
        PersonaLine("good", "お疲れさま。", "辛苦了。"),
        PersonaLine("bye", "またね。", "再见。"),
        PersonaLine("thanks", "ありがとう。", "谢谢。"),
        PersonaLine("ready", "準備できてるわよ。", "准备好了哦。"),
        PersonaLine("hmm", "ふん、別に。", "哼，没什么。"),
    )

    /** 日志出口（接线方注入 `android.util.Log`；不注入就静默，保持本类可在 JVM 单测里跑）。 */
    @Volatile
    var logger: ((String) -> Unit)? = null

    private val lock = Any()

    /** 当前卡的路径（ZIP 或已解包的目录）。null = 用内置。 */
    @Volatile
    private var cardPath: String? = null

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var lines: List<PersonaLine> = emptyList()

    @Volatile
    private var sourceLabel: String = "builtin"

    /** 上一句念过的文本，用来避免「连点两次说同一句」。 */
    @Volatile
    private var lastText: String? = null

    /**
     * 切卡时调用：登记台词库位置，**不做 IO**。
     *
     * @param path 角色卡 ZIP 的绝对路径，或已解包的卡片目录（内含 `lines.json`）。
     *   null/空串 = 用内置台词。
     */
    fun configure(path: String?) {
        val next = path?.takeIf { it.isNotBlank() }
        synchronized(lock) {
            if (next == cardPath && loaded) {
                return
            }
            cardPath = next
            loaded = false
            lines = emptyList()
            sourceLabel = if (next == null) "builtin" else "card:$next (not loaded yet)"
        }
    }

    /**
     * [configure] 的 File 版本（少一次字符串转换，接线时更顺手）。
     *
     * 名字不叫 `configure` 重载：`configure(null)` 会因为 `String?` / `File?` 两个重载
     * 产生重载歧义（编译期就报错），接线时最容易踩。
     */
    fun configureCard(card: File?) {
        configure(card?.absolutePath)
    }

    /** 当前的台词列表（第一次访问时才真读卡）。 */
    fun current(): List<PersonaLine> = ensureLoaded()

    /** 诊断用：当前台词从哪来（日志/自检里显示这个）。 */
    fun source(): String {
        ensureLoaded()
        return sourceLabel
    }

    /**
     * 随机一条台词（「轻点角色 = 说话」用）。
     *
     * 连点两次不会重复同一句（池子大于 1 时）：撞上上一句就顺延一条，
     * 比"重摇几次"更便宜，也不会出现概率性重句。
     */
    fun random(random: Random = Random.Default): PersonaLine {
        val pool = ensureLoaded()
        if (pool.size <= 1) {
            val only = pool[0]
            lastText = only.text
            return only
        }
        val index = random.nextInt(pool.size)
        var pick = pool[index]
        if (pick.text == lastText) {
            pick = pool[(index + 1) % pool.size]
        }
        lastText = pick.text
        return pick
    }

    /** 轻点头部要说的话。 */
    fun tapHead(random: Random = Random.Default): PersonaLine = pickFromKeys(HEAD_KEYS, random)

    /** 轻点身体要说的话。 */
    fun tapBody(random: Random = Random.Default): PersonaLine = pickFromKeys(BODY_KEYS, random)

    /** 按 key 精确取（鸿蒙 `pickLine` 的"第一个命中"语义）。 */
    fun byKey(key: String): PersonaLine? = ensureLoaded().firstOrNull { it.key == key }

    /** 丢掉已加载的内容（切卡/换人格/测试用）。 */
    fun clear() {
        synchronized(lock) {
            lines = emptyList()
            loaded = false
            lastText = null
            sourceLabel = if (cardPath == null) "builtin" else "card:$cardPath (not loaded yet)"
        }
    }

    private fun pickFromKeys(keys: List<String>, random: Random): PersonaLine {
        val pool = ensureLoaded()
        val candidates = keys.mapNotNull { key -> pool.firstOrNull { it.key == key } }
        if (candidates.isEmpty()) {
            return random(random)
        }
        val pick = candidates[random.nextInt(candidates.size)]
        lastText = pick.text
        return pick
    }

    private fun ensureLoaded(): List<PersonaLine> {
        if (loaded) {
            return lines
        }
        synchronized(lock) {
            if (loaded) {
                return lines
            }
            val path = cardPath
            if (path == null) {
                lines = DEFAULT_LINES
                sourceLabel = "builtin (${DEFAULT_LINES.size} lines)"
                loaded = true
                return lines
            }
            val parsed = runCatching { readCardLines(File(path)) }
            val list = parsed.getOrNull()
            if (parsed.isFailure) {
                logger?.invoke("[lines] read failed: $path -> ${parsed.exceptionOrNull()}")
            }
            if (list.isNullOrEmpty()) {
                lines = DEFAULT_LINES
                sourceLabel = "builtin (card had no usable lines.json: $path)"
                logger?.invoke("[lines] fallback to builtin: $sourceLabel")
            } else {
                lines = list
                sourceLabel = "card:$path (${list.size} lines)"
                logger?.invoke("[lines] loaded ${list.size} lines from $path")
            }
            loaded = true
            return lines
        }
    }

    /**
     * 从卡片读台词：目录读 `<dir>/lines.json`；ZIP 只取 `lines.json` 一个条目。
     *
     * 卡片有两种形态（LCARD §8）：导入后解包成 `cards/<id>/` 目录，或用户直接选 .lcard。
     * 两种都要能读 —— 否则"换了个入口台词就没了"。
     */
    private fun readCardLines(file: File): List<PersonaLine> {
        val json = when {
            file.isDirectory -> {
                val f = File(file, "lines.json")
                if (f.isFile) f.readText(StandardCharsets.UTF_8) else return emptyList()
            }
            file.isFile && file.extension.equals("json", true) -> file.readText(StandardCharsets.UTF_8)
            file.isFile -> readZipEntry(file, ENTRY_LINES) ?: return emptyList()
            else -> return emptyList()
        }
        return parseLinesJson(json)
    }

    /** 只解压一个条目（`ZipFile` 打开时只读中央目录，不会碰 113 MB 的模型文件）。 */
    private fun readZipEntry(file: File, name: String): String? {
        ZipFile(file).use { zip ->
            val entry = zip.getEntry(name) ?: return null
            return zip.getInputStream(entry).bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
        }
    }

    /**
     * `lines.json` 的最小解析器。
     *
     * 为什么自己写：本类要能在 **JVM 单测**里跑，而 `org.json` 在单测里只是抛异常的
     * stub；为一句台词引一个 JSON 库也不划算。这里只需要 `lines[].{key,text,zh}`
     * 三个字符串字段，同一条目里的 `ids` / `w_ceil`（预合成音素 id 与帧长，
     * LCARD §9 决策 6 说明 Android 侧不复用）直接跳过，不建列表，省内存。
     *
     * 容错：找不到 `lines` 数组 / 条目缺 `text` → 跳过；不抛异常（台词库坏了也要能说话）。
     */
    internal fun parseLinesJson(json: String): List<PersonaLine> {
        val out = ArrayList<PersonaLine>()
        val keyAt = json.indexOf("\"lines\"")
        if (keyAt < 0) {
            return out
        }
        var i = json.indexOf('[', keyAt)
        if (i < 0) {
            return out
        }
        i++
        while (i < json.length) {
            when (json[i]) {
                ']' -> return out
                '{' -> {
                    val (fields, next) = readJsonObject(json, i)
                    i = next
                    val text = fields["text"].orEmpty()
                    if (text.isNotEmpty()) {
                        out.add(
                            PersonaLine(
                                key = fields["key"].orEmpty(),
                                text = text,
                                zh = fields["zh"].orEmpty(),
                            ),
                        )
                    }
                }
                '"' -> i = readJsonString(json, i).second
                else -> i++
            }
        }
        return out
    }

    /** 读一个 JSON 对象，只保留字符串字段（数组/对象/数字/字面量全部跳过）。 */
    private fun readJsonObject(s: String, start: Int): Pair<Map<String, String>, Int> {
        val fields = LinkedHashMap<String, String>()
        var i = start + 1
        while (i < s.length) {
            when (s[i]) {
                '}' -> return fields to (i + 1)
                '"' -> {
                    val (key, afterKey) = readJsonString(s, i)
                    var j = skipWhitespace(s, afterKey)
                    if (j < s.length && s[j] == ':') {
                        j = skipWhitespace(s, j + 1)
                        if (j < s.length && s[j] == '"') {
                            val (value, afterValue) = readJsonString(s, j)
                            fields[key] = value
                            i = afterValue
                        } else {
                            i = skipJsonValue(s, j)
                        }
                    } else {
                        i = afterKey
                    }
                }
                else -> i++
            }
        }
        return fields to i
    }

    /** 读一个 JSON 字符串字面量（`start` 指向开引号），返回解码后的内容与后一个位置。 */
    private fun readJsonString(s: String, start: Int): Pair<String, Int> {
        val sb = StringBuilder()
        var i = start + 1
        while (i < s.length) {
            val c = s[i]
            when {
                c == '"' -> return sb.toString() to (i + 1)
                c == '\\' && i + 1 < s.length -> {
                    i++
                    when (val e = s[i]) {
                        'n' -> sb.append('\n')
                        't' -> sb.append('\t')
                        'r' -> sb.append('\r')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'u' -> {
                            if (i + 4 < s.length) {
                                val hex = s.substring(i + 1, i + 5)
                                val code = hex.toIntOrNull(16)
                                if (code != null) {
                                    sb.append(code.toChar())
                                    i += 4
                                }
                            }
                        }
                        else -> sb.append(e) // \" \\ \/
                    }
                    i++
                }
                else -> {
                    sb.append(c)
                    i++
                }
            }
        }
        return sb.toString() to i
    }

    /** 跳过一个值（字符串/数组/对象/数字/true/false/null），返回其后的位置。 */
    private fun skipJsonValue(s: String, start: Int): Int {
        if (start >= s.length) {
            return start
        }
        when (s[start]) {
            '"' -> return readJsonString(s, start).second
            '[' -> {
                var depth = 0
                var i = start
                while (i < s.length) {
                    when (s[i]) {
                        '"' -> {
                            i = readJsonString(s, i).second
                            continue
                        }
                        '[' -> depth++
                        ']' -> {
                            depth--
                            if (depth == 0) {
                                return i + 1
                            }
                        }
                    }
                    i++
                }
                return i
            }
            '{' -> return readJsonObject(s, start).second
            else -> {
                var i = start
                while (i < s.length && s[i] != ',' && s[i] != '}' && s[i] != ']') {
                    i++
                }
                return i
            }
        }
    }

    private fun skipWhitespace(s: String, start: Int): Int {
        var i = start
        while (i < s.length && s[i].isWhitespace()) {
            i++
        }
        return i
    }

    /** 卡片里的台词文件名（LCARD §9：根目录那一份，`vits/lines.json` 是历史重复件）。 */
    private const val ENTRY_LINES = "lines.json"
}
