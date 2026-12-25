package com.livetts.android.tts

import android.content.res.AssetManager
import android.util.Log
import org.json.JSONArray

/** Shared dictionary G2P. Parsing and routing can run without Android. */
class G2P(
    private val symbols: List<String>,
    private val addBlank: Boolean,
) {

    private val symToId: Map<String, Int> =
        symbols.withIndex().associate { (index, symbol) -> symbol to index }

    private val kanaMap: HashMap<String, List<String>> = HashMap(128)
    private val accent: HashMap<String, String> = HashMap(256)
    private var accentKeys: List<String> = emptyList()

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
    fun load(assets: AssetManager, @Suppress("UNUSED_PARAMETER") meta: VitsMeta) {
        loadDictionaries { path -> runCatching { Assets.readText(assets, path) }.getOrNull() }
        Log.i(TtsConfig.TAG, "G2P loaded=$loaded issues=$loadIssues")
    }

    /**
     * Card voice ([CardVoice], a MindSpore Lite `.ms` voice shipped inside the
     * character card): the kana table and accent dictionary come from the card's
     * own voice directory (`meta.kanaTable` / `meta.accentDict`, relative to
     * [dir]); the ja/zh word dictionaries still come from the APK assets via
     * [readAsset]. Bilingual routing ([configureCard]) is unchanged.
     *
     * Unlike the asset path above, a missing/corrupt card dictionary is fatal:
     * the caller ([TtsEngine.create]) then throws and `ConversationController`
     * falls back to the built-in ONNX voice instead of silently producing no audio.
     */
    internal fun loadCard(dir: java.io.File, meta: VitsMeta, readAsset: (String) -> String?) {
        fun read(name: String): String {
            val file = java.io.File(dir, name)
            require(file.canonicalPath.startsWith(dir.canonicalPath + java.io.File.separator)) {
                "card voice dictionary escapes the voice directory: $name"
            }
            require(file.isFile) { "card voice dictionary missing: $name" }
            require(file.length() in 1..(8L shl 20)) { "card voice dictionary has an invalid size: $name" }
            return file.readText()
        }
        val cardKana = read(meta.kanaTable.ifBlank { "tts/kana_phoneme.json" })
        val cardAccent = read(meta.accentDict.ifBlank { "tts/accent_dict.json" })
        loadDictionaries { path ->
            when (path) {
                TtsConfig.ASSET_KANA_TABLE -> cardKana
                TtsConfig.ASSET_ACCENT_DICT -> cardAccent
                else -> readAsset(path)
            }
        }
        val cardIssues = loadIssues.filter {
            it.startsWith(TtsConfig.ASSET_KANA_TABLE + ":") || it.startsWith(TtsConfig.ASSET_ACCENT_DICT + ":")
        }
        if (cardIssues.isNotEmpty()) {
            throw TtsSetupException("card voice dictionaries are invalid: ${cardIssues.joinToString("; ")}")
        }
    }

    val loadIssues = mutableListOf<String>()
    var language: String = "ja"
        private set
    private val cardAccent = HashMap<String, String>()
    private val jaDict = HashMap<String, String>()
    private val zhWords = HashMap<String, String>()
    private val zhChars = HashMap<String, String>()
    private val zhSyllables = HashMap<String, List<String>>()
    private var jaMax = 1
    private var zhMax = 1
    private var zhMode = "none"
    val missingSymbols = linkedSetOf<String>()
    var unknownChars = 0
        private set
    var droppedPhonemes = 0
        private set

    fun loadDictionaries(read: (String) -> String?) {
        kanaMap.clear(); accent.clear(); jaDict.clear(); zhWords.clear(); zhChars.clear(); zhSyllables.clear()
        loadIssues.clear()
        fun load(path: String, parse: (String) -> Unit) {
            try { parse(read(path) ?: error("missing")) }
            catch (e: Exception) { loadIssues += "$path: ${e.message}" }
        }
        load(TtsConfig.ASSET_KANA_TABLE, ::loadKanaTable)
        load(TtsConfig.ASSET_ACCENT_DICT, ::loadAccentDict)
        load(TtsConfig.ASSET_JA_DICT) { readMap(org.json.JSONObject(it).getJSONObject("entries"), jaDict) }
        load(TtsConfig.ASSET_ZH_DICT) {
            val root = org.json.JSONObject(it)
            readMap(root.getJSONObject("words"), zhWords)
            readMap(root.getJSONObject("chars"), zhChars)
            val syllables = root.getJSONObject("syllables")
            for (key in syllables.keys()) {
                val pair = syllables.optJSONArray(key) ?: continue
                if (pair.length() == 2) zhSyllables[key] = listOf(pair.getString(0), pair.getString(1))
            }
        }
        kanaMap["は"] = listOf("w", "a"); kanaMap["へ"] = listOf("e"); kanaMap.remove("ー")
        jaMax = jaDict.keys.maxOfOrNull { it.length } ?: 1
        zhMax = zhWords.keys.maxOfOrNull { it.length } ?: 1
        val finals = zhSyllables.values.map { it[1] }.distinct()
        zhMode = when {
            finals.sumOf { f -> (1..5).count { "$f$it" in symToId } } >= 20 -> "combined"
            (1..5).count { it.toString() in symToId } >= 4 && finals.count { it in symToId } >= 15 -> "separate"
            else -> "none"
        }
        loaded = kanaMap.size > 2 || accent.isNotEmpty() || zhSyllables.isNotEmpty()
    }

    private fun readMap(root: org.json.JSONObject, target: MutableMap<String, String>) {
        for (key in root.keys()) (root.opt(key) as? String)?.takeIf { it.isNotBlank() }?.let { target[key] = it }
    }

    fun configureCard(language: String = "ja", accentJson: String? = null) {
        this.language = language
        cardAccent.clear()
        if (accentJson != null) runCatching {
            val rows = org.json.JSONObject(accentJson).getJSONArray("entries")
            for (i in 0 until rows.length()) {
                val row = rows.getJSONObject(i)
                val w = row.optString("w"); val p = row.optString("p")
                if (w.isNotEmpty() && p.isNotEmpty()) cardAccent[w] = p
            }
        }.onFailure { cardAccent.clear() }
    }

    private fun longest(map: Map<String, String>, text: String, start: Int, max: Int): Pair<String, Int>? {
        for (n in minOf(max, text.length - start) downTo 1) {
            map[text.substring(start, start + n)]?.let { return it to n }
        }
        return null
    }

    private fun readingToIpa(value: String): String {
        val reading = kataToHira(value.substringBeforeLast(',', value))
        val acc = value.substringAfterLast(',', "-1").toIntOrNull() ?: -1
        val chunks = mutableListOf<String>()
        var i = 0
        var previous = ""
        while (i < reading.length) {
            val seg = if (i + 2 <= reading.length && kanaMap.containsKey(reading.substring(i, i + 2)))
                reading.substring(i, i + 2) else reading.substring(i, i + 1)
            val prefix = phonemesToIpa(kanaToPhonemes(reading.substring(0, i + seg.length)))
            chunks += prefix.removePrefix(previous)
            previous = prefix
            i += seg.length
        }
        return buildString {
            chunks.forEachIndexed { index, ipa ->
                append(ipa)
                if (index == 0 && chunks.size >= 2 && acc >= 0 && acc != 1 && "↑" in symToId) append("↑")
                if (index + 1 == acc && acc < chunks.size && "↓" in symToId) append("↓")
            }
        }
    }

    private fun aliases(final: String): List<String> = when (final) {
        "uei" -> listOf("uei", "ui"); "uen" -> listOf("uen", "un"); "iou" -> listOf("iou", "iu")
        "ii", "iii" -> listOf(final, "i"); "v" -> listOf("v", "ü")
        "ve" -> listOf("ve", "üe", "ue"); "van" -> listOf("van", "üan", "uan")
        "vn" -> listOf("vn", "ün", "un"); else -> listOf(final)
    }

    private fun zhTokens(text: String): List<String> {
        val out = mutableListOf<String>()
        fun emit(py: String) {
            val tone = py.lastOrNull()?.digitToIntOrNull()?.takeIf { it in 1..5 } ?: 5
            val base = py.trimEnd { it.isDigit() }.replace('ü', 'v')
            val pair = zhSyllables[base]
            if (pair == null) { unknownChars++; return }
            out += pair[0]
            val candidates = aliases(pair[1])
            if (zhMode == "separate") {
                out += candidates.firstOrNull { it in symToId } ?: pair[1]
                out += tone.toString()
            } else {
                out += candidates.map { "$it$tone" }.firstOrNull { it in symToId }
                    ?: (if (tone == 5) candidates.firstOrNull { it in symToId } else null)
                    ?: "${pair[1]}$tone"
            }
        }
        var i = 0
        val digits = listOf("ling2", "yi1", "er4", "san1", "si4", "wu3", "liu4", "qi1", "ba1", "jiu3")
        while (i < text.length) {
            val hit = longest(zhWords, text, i, zhMax)
            if (hit != null) { hit.first.split(Regex("\\s+")).forEach(::emit); i += hit.second; continue }
            val ch = text[i++]
            val py = zhChars[ch.toString()] ?: if (ch in '0'..'9') digits[ch - '0'] else null
            if (py != null) { emit(py); continue }
            val punct = when (ch) {
                '，', '、', '；', '：', ',' -> ","; '。', '.' -> "."; '！', '!' -> "!"; '？', '?' -> "?"
                '—', '-' -> "-"; '…' -> "…"; else -> ""
            }
            if (punct.isNotEmpty()) { if (punct in symToId) out += punct else if ("sp" in symToId) out += "sp" }
            else if (!ch.isWhitespace()) unknownChars++
        }
        return out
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

    private fun jaToPhonemes(text: String): String {
        val out = StringBuilder(64)
        val buffer = StringBuilder(16)
        var i = 0
        while (i < text.length) {
            val match = longest(cardAccent, text, i, cardAccent.keys.maxOfOrNull { it.length } ?: 1)
                ?: longest(accent, text, i, maxKeyLen)
            val dictionary = if (match == null) longest(jaDict, text, i, jaMax) else null
            val hit = match?.first ?: dictionary?.first?.let(::readingToIpa)
            val hitLen = match?.second ?: dictionary?.second ?: 0
            if (hit != null) {
                flushKanaBuffer(buffer, out)
                out.append(hit)
                i += hitLen
            } else {
                val ch = text[i]
                if (isKanji(ch)) {
                    unknownChars++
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

    fun toPhonemes(text: String): String = if (!loaded) "" else when (language) {
        "ja" -> jaToPhonemes(text)
        "zh" -> zhTokens(text).joinToString(" ")
        else -> ""
    }

    fun textToIds(text: String): G2PResult {
        missingSymbols.clear(); unknownChars = 0; droppedPhonemes = 0
        val ipa = toPhonemes(text)
        val tokens = if (language == "zh") ipa.split(' ').filter { it.isNotEmpty() } else ipa.map { it.toString() }
        for (token in tokens) if (token !in symToId) { missingSymbols += token; droppedPhonemes++ }
        if (language !in listOf("ja", "zh") || (language == "zh" && zhMode == "none") || missingSymbols.isNotEmpty())
            return G2PResult(ipa, IntArray(0), missingSymbols.toSet(), unknownChars, "language/symbol mismatch")
        val raw = ArrayList<Int>(ipa.length)
        for (token in tokens) {
            val id = symToId[token] ?: continue
            raw.add(id)
        }
        if (raw.isEmpty()) return G2PResult(ipa, IntArray(0), unknownChars = unknownChars)
        val ids = if (addBlank) {
            val withBlanks = IntArray(raw.size * 2 + 1)
            for (n in raw.indices) withBlanks[n * 2 + 1] = raw[n]
            withBlanks
        } else {
            raw.toIntArray()
        }
        return G2PResult(ipa, ids, unknownChars = unknownChars)
    }

    /**
     * SPEC section 6.7 guard. `"   "` becomes ids [0, 51, 0] (T=3), which made the
     * reference pipeline emit 0.1 s of noise; refuse such input before inference.
     * The blank id ("_") and the space id do not count as speakable content.
     */
    fun isSpeakable(ids: IntArray): Boolean {
        val blankId = symToId["_"] ?: 0
        val spaceId = symToId[" "]
        var count = 0
        for (id in ids) {
            if (id == blankId) continue
            if (spaceId != null && id == spaceId) continue
            count += 1
        }
        return count >= TtsConfig.MIN_SPEAKABLE_TOKENS
    }

    private companion object {
        /** Kana whose last char triggers the o-dan + う long-vowel merge. */
        const val O_DAN = "おこごそぞとのほぼぽもよろょ"

        /** Kana whose last char triggers the e-dan + い long-vowel merge. */
        const val E_DAN = "えけげせぜてでねへべぺめれ"
    }
}

data class G2PResult(val phonemes: String, val ids: IntArray, val missingSymbols: Set<String> = emptySet(), val unknownChars: Int = 0, val reason: String = "")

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
