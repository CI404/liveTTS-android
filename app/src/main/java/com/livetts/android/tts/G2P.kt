package com.livetts.android.tts

import android.content.res.AssetManager
import android.util.Log
import org.json.JSONArray

/**
 * Japanese + Chinese G2P: text -> phoneme/token string -> symbol ids.
 *
 * This is a 1:1 port of `probe\g2p.py`, which is itself a 1:1 port of the
 * shipped HarmonyOS `entry/src/main/ets/services/G2P.ets`. The method names and
 * branch order are kept identical on purpose, so the three files can be diffed
 * by eye. Behavioural reference (8 sentences from the card's durations.json):
 * 6/8 identical ignoring spaces, mean character agreement 95.7 percent.
 *
 * RC04 DS-11：中文拼音前端（`zh-pinyin-dict`）同样按鸿蒙 `G2P.ets` 的 zh 分支移植：
 *   route（[lang]）= `ja` / `zh` / `other`，由 `VoiceCapability.routeFor(g2p_type, symbols)`
 *   决定（与鸿蒙 `CardLanguage.routeFor` 同口径），**不按每句文本猜**：
 *     ja : 原有 kana/accents 路径（行为不变）；
 *     zh : `zh_dict.json`（words 最长匹配 → chars 单字 → 拼音音节 → 声母 + 韵母+声调 token）；
 *          按卡内 `symbols` 自动选 combined（`n` `i3`）/ separate（`ni` `3`）形态；
 *          数字逐字读中文数字；标点映射到卡内符号，缺符号时发 `sp`，再缺则跳过；
 *     other : 不输出 token（返回空 ids），不崩。
 *   中文词典优先卡内 `zh_dict.json`（meta `zh_dict` 字段可改路径），否则读 APK assets
 *   `vits/tts/zh_dict.json`（由 `stageExternalAssets` 从鸿蒙 rawfile/g2p/ 复制）。
 *
 * Runtime data comes from the card, never from hard-coded tables:
 *   accent_dict.json  -> { "entries": [ { "w": "指揮官", "p": "ʃI↑ki↓kaN", "g": "kanji" } ] }
 *   kana_phoneme.json -> [ { "kana": "きゃ", "guess": "kya", "phonemes": ["ky", "a"] } ]
 *   zh_dict.json      -> { "syllables": { "ni": ["n", "i"] }, "chars": { "你": "ni3" }, "words": { ... } }
 * Only `w`/`p` and `kana`/`phonemes` are used; `g`/`guess` are documentation.
 *
 * Kotlin strings are UTF-16. All characters this card can produce (kana, kanji,
 * IPA symbols, ASCII punctuation) are BMP, so char-based iteration gives the
 * same result as Python's code-point iteration. Non-BMP input (emoji) is
 * dropped by both implementations, just as two separate chars here.
 */
class G2P(
    private val symbols: List<String>,
    private val addBlank: Boolean,
) {

    private val symToId: Map<String, Int> =
        symbols.withIndex().associate { (index, symbol) -> symbol to index }

    private val kanaMap: HashMap<String, List<String>> = HashMap(128)
    private val accent: HashMap<String, String> = HashMap(256)
    private var accentKeys: List<String> = emptyList()

    /** 实际路由：`ja` / `zh` / `other`（对齐鸿蒙 `G2P.getLanguage()`）。 */
    var lang: String = "ja"
        private set

    // ------------------------------------------------------------ 中文词典

    private val zhWords: HashMap<String, String> = HashMap(65536)
    private val zhMaxByFirst: HashMap<String, Int> = HashMap(16384)
    private val zhChars: HashMap<String, String> = HashMap(32768)
    private val zhSyllables: HashMap<String, List<String>> = HashMap(1024)
    private val zhMissing: HashSet<String> = HashSet()

    /** combined = 韵母+声调 合并成一个符号（ang1）；separate = 韵母、声调数字分开；none = 不兼容。 */
    var zhMode: String = "none"
        private set

    /** 中文词典来源：`card:...` / `assets:...` / `none`。 */
    var zhDictSource: String = "none"
        private set

    val zhWordCount: Int get() = zhWords.size
    val zhCharCount: Int get() = zhChars.size
    val zhSyllableCount: Int get() = zhSyllables.size
    val zhMissingCount: Int get() = zhMissing.size

    /** 诊断计数（对齐鸿蒙 G2PStats 的 zh 字段；不参与合成）。 */
    var zhWordHits: Int = 0
        private set
    var zhCharHits: Int = 0
        private set
    var zhUnknownHan: Int = 0
        private set
    var zhMissingSyllables: Int = 0
        private set
    var zhSkippedChars: Int = 0
        private set
    var zhMissingSymbols: Int = 0
        private set

    /** Longest key in accent_dict.json (measured: 6 for this card). */
    var maxKeyLen: Int = 1
        private set

    var loaded: Boolean = false
        private set

    // ------------------------------------------------------------------ load

    /**
     * Loads both dictionaries from APK assets.
     *
     * The three overrides are hard-coded in G2P.ets `load()` and are NOT in the
     * dictionary files; they must be reproduced here or particles mispronounce.
     */
    fun load(assets: AssetManager, meta: VitsMeta) {
        val route = VoiceCapability.routeFor(meta.g2pType, meta.symbols)
        lang = route
        if (route == "zh") {
            val source = "assets:${TtsConfig.ASSET_ZH_DICT}"
            val n = loadZhDictText(Assets.readText(assets, TtsConfig.ASSET_ZH_DICT), source)
            if (n <= 0 || zhMode == "none") {
                throw TtsSetupException(
                    "zh G2P unavailable: zh_dict entries=$n zhMode=$zhMode " +
                        "(g2p_type=${meta.g2pType}, symbols=${meta.symbols.size})"
                )
            }
            loaded = true
            Log.i(
                TtsConfig.TAG,
                "G2P loaded: lang=zh dict=$source words=${zhWords.size} chars=${zhChars.size} " +
                    "syllables=${zhSyllables.size} mode=$zhMode missingSymbols=$zhMissingSymbols"
            )
            return
        }
        if (route != "ja") {
            throw TtsSetupException(
                "G2P route=$route (g2p_type=${meta.g2pType}, symbols=${meta.symbols.size}): " +
                    "no implemented front-end matches these symbols"
            )
        }
        val kanaAsset = TtsConfig.ASSET_KANA_TABLE
        val accentAsset = TtsConfig.ASSET_ACCENT_DICT
        if (meta.kanaTable.isNotEmpty() &&
            meta.kanaTable.substringAfterLast('/') != kanaAsset.substringAfterLast('/')
        ) {
            Log.w(
                TtsConfig.TAG,
                "meta.kana_table=${meta.kanaTable} but the staged asset is $kanaAsset; " +
                    "using the staged asset (single-card layout)"
            )
        }
        if (meta.accentDict.isNotEmpty() &&
            meta.accentDict.substringAfterLast('/') != accentAsset.substringAfterLast('/')
        ) {
            Log.w(
                TtsConfig.TAG,
                "meta.accent_dict=${meta.accentDict} but the staged asset is $accentAsset; " +
                    "using the staged asset (single-card layout)"
            )
        }

        loadKanaTable(Assets.readText(assets, kanaAsset))
        // 「は」alone is the topic particle -> wa; 「へ」 -> e.
        kanaMap["は"] = listOf("w", "a")
        kanaMap["へ"] = listOf("e")
        // 「ー」 must go through the long-vowel rule, not through the table.
        kanaMap.remove("ー")

        loadAccentDict(Assets.readText(assets, accentAsset))
        loaded = true
        Log.i(
            TtsConfig.TAG,
            "G2P loaded: kana=${kanaMap.size} accent=${accent.size} maxKeyLen=$maxKeyLen"
        )
    }

    internal fun loadCard(dir: java.io.File, meta: VitsMeta, assets: AssetManager? = null) {
        val route = VoiceCapability.routeFor(meta.g2pType, meta.symbols)
        lang = route
        if (route == "zh") {
            val relative = meta.zhDict.ifBlank { "tts/zh_dict.json" }
            val cardFile = java.io.File(dir, relative)
            val cardJson = if (cardFile.isFile) readCardText(dir, relative) else null
            val json = cardJson ?: assets?.let { Assets.readText(it, TtsConfig.ASSET_ZH_DICT) }
                ?: throw TtsSetupException(
                    "zh card '${meta.name}' has no '$relative' and no APK asset " +
                        "'${TtsConfig.ASSET_ZH_DICT}' was provided to G2P.loadCard"
                )
            val source = if (cardJson != null) "card:$relative" else "assets:${TtsConfig.ASSET_ZH_DICT}"
            val n = loadZhDictText(json, source)
            if (n <= 0 || zhMode == "none") {
                throw TtsSetupException(
                    "zh G2P unavailable for card '${meta.name}': zh_dict entries=$n zhMode=$zhMode " +
                        "(g2p_type=${meta.g2pType}, symbols=${meta.symbols.size})"
                )
            }
            loaded = true
            logInfo(
                "G2P loaded: lang=zh card='${meta.name}' dict=$source words=${zhWords.size} " +
                    "chars=${zhChars.size} syllables=${zhSyllables.size} mode=$zhMode " +
                    "missingSymbols=$zhMissingSymbols"
            )
            return
        }
        if (route != "ja") {
            throw TtsSetupException(
                "card '${meta.name}' g2p_type=${meta.g2pType} symbols=${meta.symbols.size}: " +
                    "no implemented G2P front-end matches (route=$route)"
            )
        }
        fun read(name: String): String = readCardText(dir, name)
        loadKanaTable(read(meta.kanaTable.ifBlank { "tts/kana_phoneme.json" }))
        loadAccentDict(read(meta.accentDict.ifBlank { "tts/accent_dict.json" }))
        loaded = true
    }

    /** JVM 单测里 android.util.Log 是桩（not mocked），日志失败不能影响 G2P 加载。 */
    private fun logInfo(message: String) {
        runCatching { Log.i(TtsConfig.TAG, message) }
    }

    private fun readCardText(dir: java.io.File, name: String): String {
        val file = java.io.File(dir, name)
        require(file.canonicalPath.startsWith(dir.canonicalPath + java.io.File.separator))
        require(file.length() in 1..(8L shl 20))
        return file.readText()
    }

    private fun loadKanaTable(json: String) {
        val rows = try {
            JSONArray(json)
        } catch (e: Exception) {
            throw TtsSetupException("kana_phoneme.json is not a JSON array: ${e.message}", e)
        }
        for (i in 0 until rows.length()) {
            val row = rows.optJSONObject(i) ?: continue
            val kana = row.optString("kana", "")
            if (kana.isEmpty()) continue
            val phonemesJson = row.optJSONArray("phonemes") ?: continue
            val phonemes = ArrayList<String>(phonemesJson.length())
            for (k in 0 until phonemesJson.length()) {
                phonemes.add(phonemesJson.getString(k))
            }
            kanaMap[kana] = phonemes
        }
    }

    private fun loadAccentDict(json: String) {
        val root = try {
            org.json.JSONObject(json)
        } catch (e: Exception) {
            throw TtsSetupException("accent_dict.json is not a JSON object: ${e.message}", e)
        }
        val entries = root.optJSONArray("entries") ?: return
        for (i in 0 until entries.length()) {
            val entry = entries.optJSONObject(i) ?: continue
            val word = entry.optString("w", "")
            val phonemes = entry.optString("p", "")
            if (word.isEmpty() || phonemes.isEmpty()) continue
            accent[word] = phonemes
        }
        accentKeys = accent.keys.sortedByDescending { it.length }
        maxKeyLen = kanaOrOne(accentKeys)
    }

    private fun kanaOrOne(keys: List<String>): Int =
        if (keys.isEmpty()) 1 else keys.maxOf { it.length }

    // ------------------------------------------------------------ zh dict

    /**
     * 载入中文词典（对齐鸿蒙 `G2P.tryLoadZhDict`）：解析失败 / 条目不足 → 清空返回 0。
     * 成功后设置 [zhMode]（combined / separate / none），供 [emitZhSyllable] 使用。
     */
    internal fun loadZhDictText(json: String, source: String = "test"): Int {
        clearZh()
        zhDictSource = source
        val root = try {
            org.json.JSONObject(json)
        } catch (e: Exception) {
            zhDictSource = "none"
            return 0
        }
        val syllables = root.optJSONObject("syllables")
        val chars = root.optJSONObject("chars")
        val words = root.optJSONObject("words")
        if (syllables == null || chars == null || words == null) {
            zhDictSource = "none"
            return 0
        }
        try {
            val sylKeys = syllables.keys()
            while (sylKeys.hasNext()) {
                val key = sylKeys.next()
                val pair = syllables.optJSONArray(key)
                if (pair != null && pair.length() >= 2) {
                    zhSyllables[key] = listOf(pair.getString(0), pair.getString(1))
                }
            }
            val charKeys = chars.keys()
            while (charKeys.hasNext()) {
                val key = charKeys.next()
                val value = chars.optString(key, "")
                if (value.isNotEmpty()) zhChars[key] = value
            }
            val wordKeys = words.keys()
            while (wordKeys.hasNext()) {
                val key = wordKeys.next()
                val value = words.optString(key, "")
                if (key.isEmpty() || value.isEmpty()) continue
                zhWords[key] = value
                val first = key[0].toString()
                val old = zhMaxByFirst[first]
                if (old == null || key.length > old) zhMaxByFirst[first] = key.length
            }
        } catch (e: Exception) {
            clearZh()
            zhDictSource = "none"
            return 0
        }
        if (zhWords.size < MIN_ZH_WORDS || zhSyllables.size < MIN_ZH_SYLLABLES) {
            clearZh()
            zhDictSource = "none"
            return 0
        }
        zhMode = detectZhMode()
        if (zhMode != "none") collectZhMissing()
        return zhWords.size + zhChars.size
    }

    private fun clearZh() {
        zhWords.clear()
        zhMaxByFirst.clear()
        zhChars.clear()
        zhSyllables.clear()
        zhMissing.clear()
        zhMode = "none"
        zhDictSource = "none"
        zhWordHits = 0
        zhCharHits = 0
        zhUnknownHan = 0
        zhMissingSyllables = 0
        zhSkippedChars = 0
        zhMissingSymbols = 0
    }

    /** 中文符号表形态：combined（韵母+声调 合并）/ separate（韵母 + 声调数字）/ none。 */
    private fun detectZhMode(): String {
        var combinedHits = 0
        var finalHits = 0
        var digitHits = 0
        for (t in 1..5) {
            if (symToId.containsKey(t.toString())) digitHits++
        }
        val finals = LinkedHashSet<String>()
        for (pair in zhSyllables.values) {
            if (pair.size >= 2) finals.add(pair[1])
        }
        for (fin in finals) {
            if (symToId.containsKey(fin)) finalHits++
            for (t in 1..5) {
                if (symToId.containsKey(fin + t.toString())) combinedHits++
            }
        }
        if (combinedHits >= 20) return "combined"
        if (digitHits >= 4 && finalHits >= 15) return "separate"
        return "none"
    }

    /** 韵母别名（对齐鸿蒙 `zhFinalAliases`）。 */
    private fun zhFinalAliases(fin: String): List<String> = when (fin) {
        "uei" -> listOf("uei", "ui")
        "uen" -> listOf("uen", "un")
        "iou" -> listOf("iou", "iu")
        "ii" -> listOf("ii", "i")
        "iii" -> listOf("iii", "i")
        "v" -> listOf("v", "\u00fc")
        "ve" -> listOf("ve", "\u00fce", "ue")
        "van" -> listOf("van", "\u00fcan", "uan")
        "vn" -> listOf("vn", "\u00fcn", "un")
        else -> listOf(fin)
    }

    /** 在 symbols 里找一个可用的韵母+声调（合并）token；找不到返回 ""。 */
    private fun zhFindToneFinal(fin: String, tone: Int): String {
        val cands = zhFinalAliases(fin)
        val ts = tone.toString()
        for (cand in cands) {
            if (symToId.containsKey(cand + ts)) return cand + ts
        }
        if (tone == 5) {
            for (cand in cands) {
                if (symToId.containsKey(cand)) return cand
            }
        }
        return ""
    }

    /** 在 symbols 里找一个可用的无调韵母 token；找不到返回 ""。 */
    private fun zhFindFinal(fin: String): String {
        for (cand in zhFinalAliases(fin)) {
            if (symToId.containsKey(cand)) return cand
        }
        return ""
    }

    /** 加载时统计：词典会用到的符号里，卡内 symbols 没有的有哪些（去重）。 */
    private fun collectZhMissing() {
        for (pair in zhSyllables.values) {
            if (pair.size < 2) continue
            val ini = pair[0]
            val fin = pair[1]
            if (!symToId.containsKey(ini)) addZhMissing(ini)
            for (t in 1..5) {
                if (zhMode == "combined") {
                    if (zhFindToneFinal(fin, t).isEmpty()) addZhMissing(fin + t.toString())
                } else {
                    if (zhFindFinal(fin).isEmpty()) addZhMissing(fin)
                    if (!symToId.containsKey(t.toString())) addZhMissing(t.toString())
                }
            }
        }
    }

    private fun addZhMissing(token: String) {
        if (zhMissing.add(token)) zhMissingSymbols = zhMissing.size
    }

    // ---------------------------------------------------- zh: text -> tokens

    /** 中文：带调拼音（如 chong2）-> 卡内 symbols 的声母/韵母/声调 token（对齐 `emitZhSyllable`）。 */
    private fun emitZhSyllable(syl: String, tokens: MutableList<String>) {
        var s = syl
        var tone = 5
        val last = if (s.isNotEmpty()) s[s.length - 1] else ' '
        if (last in '0'..'9') {
            tone = last - '0'
            s = s.substring(0, s.length - 1)
        }
        s = s.replace("\u00fc", "v")
        if (tone < 1 || tone > 5) tone = 5
        val pair = zhSyllables[s]
        if (pair == null) {
            zhMissingSyllables++
            return
        }
        val ini = pair[0]
        val fin = pair[1]
        if (symToId.containsKey(ini)) {
            tokens.add(ini)
        } else {
            addZhMissing(ini)
        }
        if (zhMode == "combined") {
            val tok = zhFindToneFinal(fin, tone)
            if (tok.isNotEmpty()) {
                tokens.add(tok)
            } else {
                addZhMissing(fin + tone.toString())
            }
        } else if (zhMode == "separate") {
            val f = zhFindFinal(fin)
            if (f.isNotEmpty()) {
                tokens.add(f)
            } else {
                addZhMissing(fin)
            }
            val ts = tone.toString()
            if (symToId.containsKey(ts)) {
                tokens.add(ts)
            } else {
                addZhMissing(ts)
            }
        }
    }

    /** 中文文本 -> token 串（最长匹配：词 -> 单字 -> 拼音音节；数字按单字读；标点转卡内符号/sp）。 */
    private fun zhToTokens(text: String): List<String> {
        val tokens = ArrayList<String>(text.length * 2)
        var i = 0
        while (i < text.length) {
            val ch = text[i]
            if (isHanChar(ch)) {
                // 1) 最长词匹配
                var hit: String? = null
                var hitN = 0
                val ml0 = zhMaxByFirst[ch.toString()] ?: 0
                val ml = minOf(ml0, text.length - i)
                var ln = ml
                while (ln >= 2) {
                    val seg = text.substring(i, i + ln)
                    val v = zhWords[seg]
                    if (v != null) {
                        hit = v
                        hitN = ln
                        break
                    }
                    ln--
                }
                if (hit != null) {
                    for (part in hit.split(' ')) {
                        if (part.isNotEmpty()) emitZhSyllable(part, tokens)
                    }
                    zhWordHits++
                    i += hitN
                    continue
                }
                // 2) 单字表
                val py = zhChars[ch.toString()]
                if (py != null) {
                    emitZhSyllable(py, tokens)
                    zhCharHits++
                    i += 1
                    continue
                }
                zhUnknownHan++
                i += 1
                continue
            }
            // 3) 数字：逐字按中文数字读（不做「十二」「二十」等数词合成，与鸿蒙一致）
            val digitPy = zhDigitReading(ch)
            if (digitPy != null) {
                emitZhSyllable(digitPy, tokens)
                i += 1
                continue
            }
            // 4) 标点：卡内有对应标点符号就发，没有就发 sp（vits_chinese 的停顿符号），再没有就跳过
            val mapped = zhPunctMap(ch)
            if (mapped.isNotEmpty()) {
                if (symToId.containsKey(mapped)) {
                    tokens.add(mapped)
                } else if (symToId.containsKey("sp")) {
                    tokens.add("sp")
                }
                i += 1
                continue
            }
            // 5) 空白 / 拉丁字母 / 其它（假名、emoji...）：不属于中文路径 → 跳过并计数
            if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r' || ch == '\u3000') {
                i += 1
                continue
            }
            zhSkippedChars++
            i += 1
        }
        return tokens
    }

    // -------------------------------------------------------------- helpers

    /** Katakana U+30A1..U+30F6 -> Hiragana (subtract 0x60). */
    private fun kataToHira(text: String): String {
        val out = StringBuilder(text.length)
        for (ch in text) {
            val code = ch.code
            out.append(if (code in 0x30A1..0x30F6) (code - 0x60).toChar() else ch)
        }
        return out.toString()
    }

    private fun isKanji(ch: Char): Boolean = ch.code in 0x4E00..0x9FFF

    /** 汉字（CJK 统一表意文字；与鸿蒙 `G2P.isHanChar` 同范围：基本区 + 扩展 A）。 */
    private fun isHanChar(ch: Char): Boolean =
        ch.code in 0x4E00..0x9FFF || ch.code in 0x3400..0x4DBF

    private fun isVowel(phoneme: String): Boolean =
        phoneme == "a" || phoneme == "i" || phoneme == "u" ||
            phoneme == "e" || phoneme == "o"

    // -------------------------------------------------- kana -> phoneme list

    private fun kanaToPhonemes(text: String): List<String> {
        val hira = kataToHira(text)
        val out = ArrayList<String>(hira.length)
        var lastSeg = ""
        var i = 0
        while (i < hira.length) {
            var matched = false
            // 2-char (yoon) first, then 1-char, exactly like G2P.ets.
            for (ln in intArrayOf(2, 1)) {
                if (i + ln > hira.length) continue
                val seg = hira.substring(i, i + ln)
                val phonemes = kanaMap[seg] ?: continue
                val isLongO = seg == "う" && out.isNotEmpty() && lastSeg.isNotEmpty() &&
                    out.last() == "o" && lastSeg.last() in O_DAN
                val isLongE = seg == "い" && out.isNotEmpty() && lastSeg.isNotEmpty() &&
                    out.last() == "e" && lastSeg.last() in E_DAN
                when {
                    isLongO -> out.add("o")
                    isLongE -> out.add("e")
                    else -> out.addAll(phonemes)
                }
                lastSeg = seg
                i += ln
                matched = true
                break
            }
            if (matched) continue

            val ch = hira[i]
            when (ch) {
                // Both branches are dead with the shipped table (it maps っ -> ["cl"]
                // and ん -> ["N"]), but G2P.ets has them and the result is identical.
                'っ' -> out.add("Q")
                'ん' -> out.add("N")
                'ー' -> {
                    for (k in out.indices.reversed()) {
                        if (isVowel(out[k])) {
                            out.add(out[k])
                            break
                        }
                    }
                }
                '、' -> out.add(",")
                '。' -> out.add(".")
                '！' -> out.add("!")
                '？' -> out.add("?")
                else -> if (ch in "-,.!?…~ ") out.add(ch.toString())
                // Anything else (small kana not in the table, digits, latin,
                // brackets, U+301C) is silently dropped, same as G2P.ets.
            }
            lastSeg = ch.toString()
            i += 1
        }
        return out
    }

    /**
     * Port of zh_ja_mixture_cleaners' Japanese substitutions.
     * ORDER MATTERS: `u -> ɯ` must stay last.
     */
    private fun phonemesToIpa(phonemes: List<String>): String {
        var s = phonemes.joinToString("")
        s = s.replace("ch", "\u02A7")
        s = s.replace("sh", "\u0283")
        s = s.replace("cl", "Q")
        s = s.replace("ts", "\u02A6")
        s = s.replace("u", "\u026F")
        return s
    }

    // ------------------------------------------------- text -> phoneme string

    /** 文本 -> phoneme 串（ja: IPA 字符流；zh: 空格分隔的符号 token 串；other: 空串）。 */
    fun toPhonemes(text: String): String = when (lang) {
        "zh" -> zhToTokens(text).joinToString(" ")
        "ja" -> jaToPhonemes(text)
        else -> ""
    }

    private fun jaToPhonemes(text: String): String {
        val out = StringBuilder(64)
        val buffer = StringBuilder(16)
        var i = 0
        while (i < text.length) {
            var hit: String? = null
            var hitLen = 0
            val maxLen = minOf(maxKeyLen, text.length - i)
            for (len in maxLen downTo 1) {
                val seg = text.substring(i, i + len)
                val value = accent[seg]
                if (value != null) {
                    hit = value
                    hitLen = len
                    break
                }
            }
            if (hit != null) {
                flushKanaBuffer(buffer, out)
                out.append(hit)
                i += hitLen
            } else {
                val ch = text[i]
                if (isKanji(ch)) {
                    // Unrecognised kanji: dropped on purpose (no on-device reading).
                    flushKanaBuffer(buffer, out)
                    i += 1
                } else {
                    buffer.append(ch)
                    i += 1
                }
            }
        }
        flushKanaBuffer(buffer, out)
        return out.toString()
    }

    private fun flushKanaBuffer(buffer: StringBuilder, out: StringBuilder) {
        if (buffer.isEmpty()) return
        out.append(phonemesToIpa(kanaToPhonemes(buffer.toString())))
        buffer.setLength(0)
    }

    // ---------------------------------------------------------- text -> ids

    fun textToIds(text: String): G2PResult {
        if (lang == "other") return G2PResult("", IntArray(0))
        if (lang == "zh") {
            val tokens = zhToTokens(text)
            val ipa = tokens.joinToString(" ")
            val raw = ArrayList<Int>(tokens.size)
            for (token in tokens) {
                val id = symToId[token]
                if (id != null) raw.add(id)
            }
            if (raw.isEmpty()) return G2PResult(ipa, IntArray(0))
            val ids = if (addBlank) {
                val withBlanks = IntArray(raw.size * 2 + 1)
                for (n in raw.indices) withBlanks[n * 2 + 1] = raw[n]
                withBlanks
            } else {
                raw.toIntArray()
            }
            return G2PResult(ipa, ids)
        }
        val ipa = toPhonemes(text)
        val raw = ArrayList<Int>(ipa.length)
        for (ch in ipa) {
            val id = symToId[ch.toString()] ?: continue
            raw.add(id)
        }
        if (raw.isEmpty()) return G2PResult(ipa, IntArray(0))
        val ids = if (addBlank) {
            val withBlanks = IntArray(raw.size * 2 + 1)
            for (n in raw.indices) withBlanks[n * 2 + 1] = raw[n]
            withBlanks
        } else {
            raw.toIntArray()
        }
        return G2PResult(ipa, ids)
    }

    /**
     * SPEC section 6.7 guard. `"   "` becomes ids [0, 51, 0] (T=3), which made the
     * reference pipeline emit 0.1 s of noise; refuse such input before inference.
     * The blank id ("_") and the space id do not count as speakable content.
     *
     * RC03 DS-05：**标点 / 语调记号也不算可读内容**，而且至少要有一个真正的音素。
     * 之前只排除 `_` 与空格：纯中文文本经日语 G2P 丢掉全部汉字后只剩 `？`，两个问号会被
     * 误判成「2 个可读音素」→ 进模型 → short-input fallback 合成约 0.17 s 噪音（"乱读"）。
     * 现在 `？` / `？？` / `……` 一律返回 false → TtsEngine 如实返回空 PCM + "没合成出声音"；
     * 而 `ん？` 这类「1 个音素 + 1 个标点」的合法语气词仍算可读（real=1, marks=1）。
     */
    fun isSpeakable(ids: IntArray): Boolean {
        val blankId = symToId["_"] ?: 0
        val spaceId = symToId[" "]
        var real = 0
        var marks = 0
        for (id in ids) {
            if (id == blankId) continue
            if (spaceId != null && id == spaceId) continue
            val symbol = symbols.getOrNull(id)
            if (symbol != null && symbol in NON_SPEECH_SYMBOLS) {
                marks += 1
                continue
            }
            real += 1
        }
        return real >= 1 && real + marks >= TtsConfig.MIN_SPEAKABLE_TOKENS
    }

    private companion object {
        /** Kana whose last char triggers the o-dan + う long-vowel merge. */
        const val O_DAN = "おこごそぞとのほぼぽもよろょ"

        /** Kana whose last char triggers the e-dan + い long-vowel merge. */
        const val E_DAN = "えけげせぜてでねへべぺめれ"

        /** 不产生语音的符号：标点与语调记号（不算"可读内容"，也不能单独构成可读输入）。 */
        val NON_SPEECH_SYMBOLS: Set<String> =
            setOf(",", ".", "!", "?", "-", "~", "…", "→", "↓", "↑", "sp")

        /** 中文词典有效条目下限（与鸿蒙 `G2P.MIN_ENTRIES` / `zhSyllables.size < 50` 一致）。 */
        const val MIN_ZH_WORDS: Int = 20
        const val MIN_ZH_SYLLABLES: Int = 50

        /** 数字逐字读中文数字（与鸿蒙 `G2P.zhDigitReading` 一致）。 */
        fun zhDigitReading(ch: Char): String? = when (ch) {
            '0' -> "ling2"
            '1' -> "yi1"
            '2' -> "er4"
            '3' -> "san1"
            '4' -> "si4"
            '5' -> "wu3"
            '6' -> "liu4"
            '7' -> "qi1"
            '8' -> "ba1"
            '9' -> "jiu3"
            else -> null
        }

        /** 中文标点 -> 卡内符号名（与鸿蒙 `G2P.zhPunctMap` 一致）；空串 = 不映射。 */
        fun zhPunctMap(ch: Char): String = when (ch) {
            '\uFF0C', '\u3001', '\uFF1B', '\uFF1A', ',' -> ","
            '\u3002', '.' -> "."
            '\uFF01', '!' -> "!"
            '\uFF1F', '?' -> "?"
            '\u2014', '\u2013', '\uFF0D', '-' -> "-"
            '\u2026' -> "\u2026"
            else -> ""
        }
    }
}

data class G2PResult(val phonemes: String, val ids: IntArray)

/**
 * Text normalisation / sentence splitting, ported from TtsText.ets.
 *
 * `split` is NOT applied by TtsEngine.say(); the PC reference synthesises one
 * whole utterance. It is exposed for the streaming layer, which needs sentence
 * chunks (SPEC sections 6.7 and 8.2). Gaps are inserted by TtsEngine only when
 * the split path is used explicitly.
 */
object TtsText {

    private const val INVISIBLE = "\uFEFF\u200B\u200C\u200D\u3000"
    private const val SENT_END = "。！？!?\n"
    private const val TRAIL_OK = "。！？!?,.、"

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

    fun split(text: String, maxChars: Int = TtsConfig.MAX_TEXT_CHARS): List<String> {
        val normalized = normalize(text)
        if (normalized.isEmpty()) return emptyList()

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

        val out = ArrayList<String>()
        val hardLimit = maxChars * 2
        for (sentence in bySentence) {
            var rest = sentence
            while (rest.length > hardLimit) {
                out.add(rest.substring(0, hardLimit))
                rest = rest.substring(hardLimit)
            }
            if (rest.isBlank()) continue
            if (rest.any { it !in TRAIL_OK }) out.add(rest)
        }
        return out
    }
}
