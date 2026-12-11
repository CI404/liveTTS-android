package com.livetts.android.persona

/**
 * 双语回复 `日本語|||中国語` 的解析器。
 *
 * 规格：docs/assets/PERSONA_PORT.md（下称 PORT）§3（parseReply）、§4（stripTags）、
 * §5（firstSentence / 30 字）、§6.3（早停）、§7（translate 的元话语过滤）、§8（isJaSafe）。
 * 只读参考：`PersonaEngine.ets` 的 `stripTags:743-758`、`firstSentence:760-778`、
 * `parseReply:716-733`、`hasKana:692-694`、`looksLikeMeta:665-675`、`isJaSafe:360-375`。
 *
 * 纯 Kotlin，无 Android 依赖 —— 所以能在 JVM 单测里跑，也能在真机上脱离 UI 直接验。
 */
object ReplyParser {

    /** 双语分隔符。`|||` 在 **非 0 位置** 才算分隔符（PORT §3.1 规则表 #2）。 */
    const val SEPARATOR: String = "|||"

    // ---- stripTags 的四条正则（PORT §4，逐条照抄）----

    /**
     * ① `<|im_end|>` / `<|im_start|>` 这类用竖线包起来的模板 token。
     *
     * 为什么不等成对块匹配：Qwen3 实测会吐**不配对**的残留
     * （`</tool_call> <think>` 台词），成对匹配会漏。台词里不可能出现尖括号。
     */
    private val TAG_INLINE = Regex("<\\|[^|]{0,40}\\|>")

    /** ② `<think>` / `</think>` / `<tool_call>` 这类普通 XML 风标签。 */
    private val TAG_XML = Regex("</?[A-Za-z_][^>]{0,60}>")

    /** ③ 全角竖线版：`<｜end_of_thinking｜>`。 */
    private val TAG_FULLWIDTH = Regex("</?｜[^｜]{0,60}｜>")

    /**
     * ④ 半对不配对的残留（只有一个 `<` 或 `>`，或尖括号里嵌了别的）。
     *
     * `[^<>\s]` 在 JS 里因为 `\s` 含全角空格 U+3000，所以 U+3000 也算"空白"。
     * Kotlin 的 `\s` 不含 U+3000 → 必须显式写成 `[^<>\s\u3000]`，
     * 否则「<think>　」这种带全角空格的残留会匹配不上（PORT §12.2 的移植陷阱 1）。
     */
    private val TAG_LOOSE = Regex("[<>]{1,2}[A-Za-z_/｜][^<>\\s\\u3000]{0,40}[<>]{1,2}")

    /** ⑤ 换行压成空格。 */
    private val NEWLINES = Regex("[\\r\\n]+")

    /**
     * ⑥ 截断标记：遇到就砍掉后面全部（必须保留，否则旧日志可复现性丢失）。
     *
     * 「指挥」是历史遗留 —— 它是中文，正常日语台词不会出现；作用是模型开始用中文
     * 元话语讲话时截断。
     */
    private val STOPS: List<String> = listOf("USER:", "User:", "指挥")

    // ---- firstSentence 的五步（PORT §5.1，顺序不能换）----

    /** ① 去首部引号。`\s` 补 U+3000。 */
    private val LEAD_QUOTE = Regex("^[\"「『\\s\\u3000]+")

    /** ① 去尾部引号。 */
    private val TRAIL_QUOTE = Regex("[\"」』\\s\\u3000]+$")

    /** ② 剥**开头**的（动作描述）。小模型爱写这个，念出来会很怪。 */
    private val LEAD_ACTION = Regex("^[（(][^）)]{0,60}[）)][\\s\\u3000]*")

    /** ③ 去**句中**括号内容（中文/英文动作描写）。 */
    private val INLINE_ACTION = Regex("[（(][^）)]{0,80}[）)]")

    /** ④ 压缩连续空白。JS 的 `\s{2,}` 含 U+3000，这里显式补上。 */
    private val MULTI_SPACE = Regex("[\\s\\u3000]{2,}")

    /**
     * ⑤ 上限 30 字（不是 60！PORT §5.2）。`{1,30}` + 可选的句末标点。
     *
     * 30 的依据：单句越长，声码器 predict 越久；切成 30 字内能把单次合成的最坏耗时
     * 砍一半以上。**不要**把它和 `TtsText.MAX_CHARS = 40` 混为一谈（PORT §5.3）。
     */
    private val FIRST_30 = Regex("^[^。！？!?]{1,30}[。！？!?]?")

    /** 假名区（平假名 + 片假名）。判「模型假装翻译」用。 */
    private val KANA = Regex("[\\u3040-\\u309F\\u30A0-\\u30FF]")

    /** 中文元话语特征（PORT §7，`looksLikeMeta`）。 */
    private val META_ZH = Regex("用户(让|要|说|希望)|翻译成|只输出|译文|以下是|好的，|当然可以")

    /** 英文以字母开头 = 译文不该长这样。 */
    private val META_EN_LEAD = Regex("^[A-Za-z]")

    /** 英文思考词。`i` 选项在 Kotlin 是 [RegexOption.IGNORE_CASE]。 */
    private val META_EN_ANY =
        Regex("the user|translate|Okay|Sure|I need|Japanese", RegexOption.IGNORE_CASE)

    /** 分隔符残留（解析后半段里又出现的 `|||`/`||`）。 */
    private val PIPE_RUN = Regex("\\|{2,}")

    /**
     * `isJaSafe` 的简体字黑名单（PORT §8，逐字照抄，含源文件里重复的「呐」）。
     *
     * ⚠ 这份黑名单本身就有误杀（早/会/能/要/有/不/好/在/中/文/与/是/因 都是日语常用字，
     * 所以没进表），而标点集里的 `、`「」（）会把**正常日语**全拒掉。
     * **`isJaSafe` 保持不被调用**（PORT §8）：谁想"顺手"接上，先重做黑名单与标点集。
     */
    private const val CN_CHARS: String =
        "这那你我他她它们了么吗嘛啥吧哈哼嘿唉哦奢呀哇喔呐呐呐呐呐你们我们哪哦得赶咋俺您操奶副蠢样翻译提醒闹钟睡觉起床喝吃跑走看说道听"

    /** `isJaSafe` 的中文标点集（同样含 `、`「」，所以会误杀正常日语）。 */
    private val CN_PUNCT = Regex("[，、；：「」（）]")

    /**
     * 解析结果。
     *
     * @property jp 送 TTS 的日语（**已截到第一句**，不含分隔符）。
     * @property zh 上气泡的中文（同样截到第一句；空 = 没有可信译文，调用方可用
     *   [translatePrompt] 再补一次）。
     * @property done 生成是否已结束（流式轮询时由调用方传入）。
     */
    data class ParsedReply(val jp: String, val zh: String, val done: Boolean) {
        /** 两边都空 = 这一轮没有可说的内容。 */
        val isEmpty: Boolean get() = jp.isEmpty() && zh.isEmpty()
    }

    /** 与鸿蒙 `PersonaReply` 对应的完整解析结果（`full=true` 时保留多句）。 */
    data class PersonaReply(val ja: String, val zh: String)

    /**
     * 流式解析入口：从**任意长度的半成品输出**里解析出「要念的一句 + 要显示的一句」。
     *
     * 设计要点（与鸿蒙 `parseReply` 的差别，见 PORT §3.1 与 A11-NOTES 偏差清单）：
     *  - **日语只取第一句**：TTS 只会念第一句，后面那些句子念不到，留着也不影响输出字节。
     *  - **中文也只取第一句**：这样气泡与声音严格对齐（鸿蒙的「声音三句、气泡一句」
     *    故障是反过来发生的，修法就是把两边钉在同一套切句上）。
     *  - 分隔符残留（`|||` 出现在首位、或右侧又出现 `|||`）一律清掉：
     *    鸿蒙会把整段 `|||你好` 当日语念，G2P 会把竖线读成噪音。
     *
     * @param partial 目前拿到的全部输出（可以半句、可以没吐完）。
     * @param done 生成是否结束。**只做透传**：解析本身对半成品也成立，
     *   结束与否由调用方决定要不要收尾。
     */
    fun parse(partial: String, done: Boolean = false): ParsedReply {
        val r = parseReply(partial, full = false)
        return ParsedReply(cleanSeparators(r.ja), cleanSeparators(r.zh), done)
    }

    /**
     * 原样移植的 `parseReply(raw, full)`（PORT §3.1）。旧日志对账、以及需要完整多句的
     * 场景（例如历史记录气泡）用它。
     *
     * 规则表：
     * | # | 条件 | ja | zh |
     * |---|---|---|---|
     * | 1 | `|||` 在 idx > 0 且左侧非空 | `s[0,idx)` | `s[idx+3,)`，**含假名则为空** |
     * | 2 | `|||` 在 idx == 0 | 落到规则 3 | `""` |
     * | 3 | 没有 `|||` | 整段 | `""` |
     * | 4 | 左侧 trim 后为空 | 落到规则 3 | `""` |
     *
     * `full = true` 保留完整多句（气泡要和声音对齐时用）；`false`（缺省）只取第一句。
     */
    fun parseReply(raw: String, full: Boolean = false): PersonaReply {
        val s = stripTags(raw)
        val idx = s.indexOf(SEPARATOR)
        if (idx > 0) {
            val jaRaw = stripTags(s.substring(0, idx)).trim()
            val zhRawAll = stripTags(s.substring(idx + SEPARATOR.length)).trim()
            val ja = if (full) jaRaw else firstSentence(jaRaw)
            val zhCandidate = if (full) zhRawAll else firstSentence(zhRawAll)
            if (ja.isNotEmpty()) {
                // 右侧若仍是假名，说明模型没真翻译 —— 别把日语当中文显示
                val zh = if (zhCandidate.isNotEmpty() && !hasKana(zhCandidate)) zhCandidate else ""
                return PersonaReply(ja, zh)
            }
        }
        return PersonaReply(if (full) s.trim() else firstSentence(s), "")
    }

    /** 兼容旧调用：只要日语文本（`cleanup(raw)` = `parseReply(raw).ja`）。 */
    fun cleanup(raw: String): String = parseReply(raw, full = false).ja

    /**
     * 剥掉所有模板/特殊 token（PORT §4，四条正则 + 截断 + 压换行，顺序照抄）。
     *
     * 台词里不可能出现尖括号，所以按「尖括号包起来的东西」一刀切是安全的。
     */
    fun stripTags(raw: String): String {
        var s = raw
        s = TAG_INLINE.replace(s, " ")
        s = TAG_XML.replace(s, " ")
        s = TAG_FULLWIDTH.replace(s, " ")
        s = TAG_LOOSE.replace(s, " ")
        s = NEWLINES.replace(s, " ").trim()
        for (stop in STOPS) {
            val i = s.indexOf(stop)
            if (i > 0) {
                s = s.substring(0, i)
            }
        }
        return s.trim()
    }

    /**
     * 只留第一句，并去掉引号与动作描述（PORT §5.1，五步顺序不能换）。
     *
     * 顺序理由：先剥括号再截断，否则 `（动作）台词` 会把括号算进 30 字里。
     */
    fun firstSentence(s: String): String {
        var t = LEAD_QUOTE.replace(s, "")
        t = TRAIL_QUOTE.replace(t, "")
        // 剥离开头的（动作描述）/ (action)
        t = LEAD_ACTION.replace(t, "")
        // 整句里夹着的动作描述
        t = INLINE_ACTION.replace(t, " ")
        t = MULTI_SPACE.replace(t, " ").trim()
        val m = FIRST_30.find(t)
        if (m != null && m.value.isNotEmpty()) {
            t = m.value
        }
        return t.trim()
    }

    /**
     * 字符串里有没有假名（PORT §3.1 `hasKana`）。
     *
     * 只判平假名/片假名区，不判汉字（日语里全是汉字）。用途：识别「模型假装翻译」——
     * 1.7B 有时会把 `|||` 右侧也写成日语，气泡主行就会显示成日语；这种「翻译」不如没有。
     */
    fun hasKana(s: String): Boolean = KANA.containsMatchIn(s)

    /**
     * 这段「中文」是不是模型在复述任务说明（PORT §7 `looksLikeMeta`，逐字）。
     *
     * 挡住实测两种泄漏：4B 说「好的，用户让我把日语翻译成简体中文…」；
     * 以及直接用英文思考「Okay, the user wants me to translate…」。
     */
    fun looksLikeMeta(s: String): Boolean {
        if (META_ZH.containsMatchIn(s)) {
            return true
        }
        if (META_EN_LEAD.containsMatchIn(s)) {
            return true
        }
        return META_EN_ANY.containsMatchIn(s)
    }

    /**
     * 早停判据（PORT §6.3 `ShouldStopBilingual`）：`|||` 之后已出现句末标点即可停。
     *
     * 与 C++ 版按 UTF-8 字节扫等价，但 Kotlin 的 String 是 UTF-16，直接判字符更直观。
     * 停掉的字节正好是解析器本来就不要的字节，**输出零变化**。
     */
    fun shouldStopBilingual(out: String): Boolean {
        val sep = out.indexOf(SEPARATOR)
        if (sep <= 0) {
            return false
        }
        val tail = out.substring(sep + SEPARATOR.length)
        return tail.any { it == '。' || it == '！' || it == '？' || it == '!' || it == '?' }
    }

    /**
     * 一句话是否已经"念得完"（给接线方决定要不要把 [ParsedReply.jp] 送 TTS）。
     *
     * 判据：非空，且最后一个字符是句末标点。流式中途的半句（`ふん、遅`）不算完，
     * 生成结束时（`done = true`）即使没有标点也要念 —— 那是模型的收尾句。
     *
     * 只认 `。！？!?`：与 [shouldStopBilingual] 和 [firstSentence] 的标点集保持一致，
     * 不额外把 `…` 之类算进来（第一句被 30 字硬截断时没有标点，那正是"还没完"）。
     */
    fun isSentenceComplete(jp: String): Boolean {
        if (jp.isEmpty()) {
            return false
        }
        val last = jp[jp.length - 1]
        return last == '。' || last == '！' || last == '？' || last == '!' || last == '?'
    }

    /**
     * 中文缺失时的兜底翻译任务（PORT §7，逐字移植 `PersonaEngine.translate` 的 system）。
     *
     * 为什么单独一次生成：模型同时「扮演角色 + 输出双语」时经常只吐日语；
     * 拆成纯翻译任务后成功率高得多。**不要**把这一步合并进主生成。
     *
     * prompt 必须极严：用「訳: 」这种紧凑格式，不给它写解释的空间。
     * 输出侧还要再过一遍 [firstSentence] / [hasKana] / [looksLikeMeta]
     * （见 [cleanupTranslation]）。
     */
    const val TRANSLATE_SYSTEM: String = "翻訳機。日本語を簡体字中国語へ。訳文のみ、他の文字は禁止。"

    /**
     * 翻译任务的 user 文本（配 [TRANSLATE_SYSTEM] 用）。
     *
     * 注意末尾**没有** `/no_think`：鸿蒙的翻译调用也不带它，靠的是 JNI 拼好的空 think 块。
     */
    fun translateUserText(ja: String): String = "訳: " + ja

    /**
     * 与鸿蒙逐字节一致的**完整**翻译 prompt（含 ChatML 结构）。
     *
     * ⚠ 不要拿它当 `LlamaNative.generate` 的 user 参数：JNI 会自己再包一层
     * `<|im_start|>user\n…<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n`，
     * 那样会套娃。实际调用请用 [TRANSLATE_SYSTEM] + [translateUserText]（拼出来与这个
     * 字符串逐字节相同，PersonaPromptsTest 里有断言）。留在这里是为了旧日志对账与对比。
     */
    fun translatePrompt(ja: String): String =
        "<|im_start|>system\n" + TRANSLATE_SYSTEM + "<|im_end|>\n" +
            "<|im_start|>user\n" + translateUserText(ja) + "<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    /**
     * 把翻译模型的输出收成一句可信中文（PORT §7，三条过滤照抄）。
     *
     * @return 空串 = 这次没拿到可信译文（模型在复述指令 / 没翻译 / 输出为空）。
     */
    fun cleanupTranslation(raw: String): String {
        val s = firstSentence(stripTags(raw))
        if (s.isEmpty() || hasKana(s)) {
            return ""
        }
        if (looksLikeMeta(s)) {
            return ""
        }
        return s
    }

    /**
     * 能否安全送给日语 VITS（PORT §8）。
     *
     * **保持不被调用。** 当前实现会把任何带「、」或「」的正常日语台词判成中文
     * （标点集里含 U+3001 与 U+300C/U+300D），实测能误杀整个日语台词。
     * 留着它是为了让下一个人看到"为什么不能用"，而不是重新踩一遍。
     * 替代防线是合成超时（见 TTS 侧），不是这里。
     */
    fun isJaSafe(text: String): Boolean {
        if (text.isEmpty()) {
            return false
        }
        for (ch in text) {
            if (CN_CHARS.indexOf(ch) >= 0) {
                return false
            }
        }
        if (CN_PUNCT.containsMatchIn(text)) {
            return false
        }
        return true
    }

    /**
     * 清掉解析结果里的分隔符残留（**这是相对鸿蒙的偏差**，只作用于 [parse]）。
     *
     * 鸿蒙 `parseReply` 在 `|||` 位于第 0 位时落到「整段当日语」，于是 `|||你好`
     * 会被原样送去合成；右侧再出现 `|||` 时也会原样进气泡。两条都不该出现：
     *  - 竖线送进 G2P 是噪音；
     *  - 气泡里显示 `中|||文` 是明显 bug。
     * 所以这里把 2 个以上的连续竖线整段删掉，并去掉首尾残留的单竖线。
     * [parseReply] 保持鸿蒙原行为不动（旧日志对账要用）。
     */
    private fun cleanSeparators(s: String): String {
        if (s.indexOf('|') < 0) {
            return s
        }
        return PIPE_RUN.replace(s, "").trim().trim('|').trim()
    }
}
