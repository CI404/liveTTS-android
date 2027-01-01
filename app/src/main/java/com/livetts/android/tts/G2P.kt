package com.livetts.android.tts

import android.content.res.AssetManager
import android.util.Log
import org.json.JSONArray

/**
 * Japanese G2P for the HK416 card: text -> IPA-ish phoneme string -> symbol ids.
 *
 * This is a 1:1 port of `probe\g2p.py`, which is itself a 1:1 port of the
 * shipped HarmonyOS `entry/src/main/ets/services/G2P.ets`. The method names and
 * branch order are kept identical on purpose, so the three files can be diffed
 * by eye. Behavioural reference (8 sentences from the card's durations.json):
 * 6/8 identical ignoring spaces, mean character agreement 95.7 percent.
 *
 * Runtime data comes from the card, never from hard-coded tables:
 *   accent_dict.json  -> { "entries": [ { "w": "指揮官", "p": "ʃI↑ki↓kaN", "g": "kanji" } ] }
 *   kana_phoneme.json -> [ { "kana": "きゃ", "guess": "kya", "phonemes": ["ky", "a"] } ]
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

    internal fun loadCard(dir: java.io.File, meta: VitsMeta) {
        fun read(name: String): String {
            val file = java.io.File(dir, name)
            require(file.canonicalPath.startsWith(dir.canonicalPath + java.io.File.separator))
            require(file.length() in 1..(8L shl 20))
            return file.readText()
        }
        loadKanaTable(read(meta.kanaTable.ifBlank { "tts/kana_phoneme.json" }))
        loadAccentDict(read(meta.accentDict.ifBlank { "tts/accent_dict.json" }))
        loaded = true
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

    fun toPhonemes(text: String): String {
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
            setOf(",", ".", "!", "?", "-", "~", "…", "→", "↓", "↑")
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
