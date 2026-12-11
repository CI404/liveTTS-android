package com.livetts.android.persona

/**
 * 送 TTS 之前的文本清洗与切分。
 *
 * 规格：docs/assets/PERSONA_PORT.md（下称 PORT）§11（TtsText 全部常量与规则）、§5.3
 * （30 / 40 / 80 三个数字不能混）。只读参考：`entry/src/main/ets/services/TtsText.ets`。
 *
 * ---------------------------------------------------------------------------
 * 与 A2（`tts/` 包）的分工 —— 这里是 persona 层的一份，别混用
 * ---------------------------------------------------------------------------
 * A2 已经在 `tts/G2P.kt` 末尾落了一个 `com.livetts.android.tts.TtsText`
 * （`normalize` + `split`），`TtsEngine.saySentences()` 内部还自己做了
 * 「切句 + 段间插 GAP_MS 静音 + 拼接」。所以：
 *
 *  - persona 层需要的是**在叫 TTS 之前**判断「这句话多长、要不要分几段」；
 *    按 A2 的注释，`TtsEngine.say()` 本身**不切句**，切句是调用方的责任。
 *  - `concatWithGap` / `normalizePeak` 不在这里再实现一份：那是音频拼接层的事，
 *    A2 的 `TtsEngine.saySentences()` 已经做了（再写一份就是死代码 + 双份维护）。
 *    本文件只保留 persona 真正会用到的 `normalize` / `split` 与常量。
 *  - 两份 `split` 的规则与常量必须保持一致（同一份 TtsText.ets），
 *    `TtsTextTest.crossCheckAgainstTtsPackage` 会在单测里逐串比对，防走偏。
 *
 * ---------------------------------------------------------------------------
 * G2P 对文本的期望（A2 实测，决定了这里的清洗规则）
 * ---------------------------------------------------------------------------
 *  - **阿拉伯数字会被整段丢掉**（G2P 表里没有数字，落到 else 分支静默丢弃）。
 *    所以送进来的日语文本绝不能含数字 —— 这一条由 [IntentRouter] 的假名化保证，
 *    本文件只提供 [hasAsciiDigit] 给调用方自检。
 *  - 拉丁字母、括号、U+301C 同样会被丢掉，所以 [normalize] 之后仍不该有它们
 *    （全角空格 U+3000 换成半角空格是必须的：G2P 只认半角空格）。
 *  - `、。！？` 有映射，`…` 也有映射，可以保留。
 */
object TtsText {

    /**
     * 单段最大字符数：≤40 整段合成，让模型自己处理停顿（最自然）。
     *
     * 实测 32 字整段仍然正常，40 是安全线。**不要**和 [ReplyParser] 的 LLM 切句上限
     * 30 字混为一谈（PORT §5.3）：30 是"送合成的一句有多长"，40 是"TTS 一段有多长"。
     */
    const val MAX_CHARS: Int = 40

    /** 段间静音：接近模型自己在「。」处的停顿（约 0.5 s）。 */
    const val GAP_MS: Int = 450

    /**
     * LLM 台词切句上限（PORT §5.2）。真正生效的地方是 [ReplyParser.firstSentence]
     * 的 `{1,30}` 正则，这里只放常量做**对照说明**，避免有人拿 40 去套切句。
     */
    const val LLM_SENTENCE_MAX: Int = 30

    /** 切句标点（PORT §11，逐字）。注意含换行。 */
    private const val SENT_END: String = "。！？!?\n"

    /** 纯标点段判定用的字符集（PORT §11，逐字：`。！？!?,、`）。 */
    private const val TRAIL_OK: String = "。！？!?,、"

    /**
     * 不可见字符：BOM、零宽空格、ZWNJ、ZWJ、**全角空格**。
     *
     * PORT §11 明确要求一致：这些字符会污染 prompt 与 G2P（全角空格在下游是"看不见的
     * 非法字符"）。各替换成半角空格，再把连续空格压成一个。
     */
    private const val INVISIBLE: String = "\uFEFF\u200B\u200C\u200D\u3000"

    /**
     * 基础清洗：去不可见字符、压缩连续空格、两端 trim。
     *
     * `trim()` 用 Kotlin 的默认实现（`Char.isWhitespace`），它含 U+3000 ——
     * 全角空格已在上一步换成半角，所以两种语义在这里等价。
     */
    fun normalize(text: String): String {
        var s = text
        for (ch in INVISIBLE) {
            s = s.replace(ch, ' ')
        }
        while (s.contains("  ")) {
            s = s.replace("  ", " ")
        }
        return s.trim()
    }

    /**
     * 按句末标点切分；只对超长段硬切；丢弃纯标点段（PORT §11，逐字移植）。
     *
     * @param text 原始文本（内部会先 [normalize]）。
     * @param maxChars 单段上限；硬切阈值是 `maxChars * 2`（即 80），与鸿蒙一致。
     * @return 可直接逐段送 `TtsEngine.say()` 的文本列表（空 = 没有可念的内容）。
     */
    fun split(text: String, maxChars: Int = MAX_CHARS): List<String> {
        val normalized = normalize(text)
        if (normalized.isEmpty()) {
            return emptyList()
        }

        // ① 按句末标点切（标点跟着前一句走）
        val bySentence = ArrayList<String>()
        val buffer = StringBuilder()
        for (ch in normalized) {
            buffer.append(ch)
            if (ch in SENT_END && buffer.toString().trim().isNotEmpty()) {
                bySentence.add(buffer.toString().trim())
                buffer.setLength(0)
            }
        }
        if (buffer.toString().trim().isNotEmpty()) {
            bySentence.add(buffer.toString().trim())
        }

        // ② 只把「明显超长」的段再拆开；纯标点段不要
        val out = ArrayList<String>()
        val hardLimit = maxChars * 2
        for (sentence in bySentence) {
            var rest = sentence
            while (rest.length > hardLimit) {
                out.add(rest.substring(0, hardLimit))
                rest = rest.substring(hardLimit)
            }
            if (rest.isBlank()) {
                continue
            }
            var hasContent = false
            for (ch in rest) {
                if (TRAIL_OK.indexOf(ch) < 0) {
                    hasContent = true
                    break
                }
            }
            if (hasContent) {
                out.add(rest)
            }
        }
        return out
    }

    /**
     * 文本里有没有阿拉伯数字（**G2P 会把它们整段丢掉**）。
     *
     * 只给自检/单测用：日语侧文案由 [IntentRouter] 的 `jaNum`/`jaMinute`/`jaHour`
     * 假名化保证，中文侧允许数字（中文不送日语 G2P）。
     */
    fun hasAsciiDigit(text: String): Boolean = text.any { it in '0'..'9' }
}
