package com.livetts.android.tts

import com.livetts.android.core.TurnMood
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipFile

/**
 * RC04 DS-11：中文 G2P + 卡内 zh 声线判定回归（纯 JVM）。
 *
 * 覆盖：
 *  - `zh_dict.json` 加载（词/单字/音节表条目数与模式检测；与鸿蒙 rawfile 同文件）；
 *  - `VoiceCapability.routeFor` / `voiceLanguage` / `hasPinyinSymbols` 与鸿蒙 `CardLanguage.ets` 同口径；
 *  - zh 文本 → token 串 / ids 与**独立 Python 移植的鸿蒙 G2P.ets zh 分支**逐字对照
 *    （样本见 [SAMPLES]；期望值由 `zh_ref.py` 生成，包含 B3 主动跟进的真实中文台词）；
 *  - 词优先于单字、数字逐字读、标点映射、拉丁/假名跳过、纯标点/纯假名不可读；
 *  - separate 模式（韵母 + 声调数字分开）与 combined 模式；
 *  - `VoiceCapability.zhVoiceUsable` / `supportsLanguage(…, "zh")`：占位 `.ms` / 缺模型 /
 *    错魔数 / 非拼音符号表 / x86_64 模拟器 → false；真实 `.ms` + arm64 真机 → true；
 *  - `TurnMood.speechTextForVoice` 与声线能力的联动：真机真实 zh 卡读中文，模拟器/占位卡退回日语；
 *  - 真实 zh 卡 `furina_zh_v3.lcard`（若存在于本机只读路径）的 meta / `.ms` 头校验。
 *
 * 未覆盖（需真机）：MindSpore Lite 实际加载 `.ms` 推理出声（AAR 只有 arm64 原生库）。
 */
class ZhTtsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val hk416Symbols = listOf(
        "_", ",", ".", "!", "?", "-", "~", "…",
        "A", "E", "I", "N", "O", "Q", "U",
        "a", "b", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o", "p",
        "r", "s", "t", "u", "v", "w", "y", "z",
        "ʃ", "ʧ", "ʦ", "ɯ", "ɹ", "ə", "ɥ", "⁼", "ʰ", "`", "→", "↓", "↑", " ",
    )

    /** furina_zh_v3 `vits/meta.json` 的 221 个符号（顺序一致）。 */
    private val furinaBase = listOf(
        "_", ",", ".", "!", "?", "-", "~", "…", " ", "^",
        "b", "c", "ch", "d", "f", "g", "h", "j", "k", "l", "m", "n", "p", "q", "r",
        "s", "sh", "t", "x", "z", "zh",
    )
    private val furinaFinals = listOf(
        "a", "ai", "an", "ang", "ao", "e", "ei", "en", "eng", "er", "i", "ia", "ian",
        "iang", "iao", "ie", "ii", "iii", "in", "ing", "iong", "iou", "o", "ong", "ou",
        "u", "ua", "uai", "uan", "uang", "uei", "uen", "ueng", "uo", "v", "van", "ve", "vn",
    )
    private val furinaSymbols: List<String> =
        furinaBase + furinaFinals.flatMap { fin -> (1..5).map { fin + it.toString() } }

    // ------------------------------------------------------------------ helpers

    private fun zhDictJson(): String {
        val stream = javaClass.getResourceAsStream("/zh_dict.json")
            ?: error("test resource /zh_dict.json is missing (copy of Harmony rawfile/g2p/zh_dict.json)")
        return stream.use { it.readBytes().toString(Charsets.UTF_8) }
    }

    private fun metaJson(
        symbols: List<String>,
        g2p: String,
        text2dur: String = "text2dur.ms",
        mel2wav: String = "mel2wav.ms",
        zhDict: String = "",
    ): String {
        val meta = JSONObject()
            .put("engine", "vits-mobile/v1")
            .put("name", "zh-test")
            .put("sample_rate", 22050)
            .put("hop_length", 256)
            .put("add_blank", true)
            .put("n_speakers", 1)
            .put("symbols", JSONArray(symbols))
            .put("g2p_type", g2p)
            .put("model_text2dur", text2dur)
            .put("model_mel2wav", mel2wav)
            .put("duration_mode", "builtin")
        if (zhDict.isNotEmpty()) meta.put("zh_dict", zhDict)
        return meta.toString(2)
    }

    private fun writeMs(file: File, size: Int = 1024 * 1024 + 16, magic: String = "MSL2") {
        val bytes = ByteArray(size)
        if (magic.isNotEmpty()) {
            val m = magic.toByteArray(Charsets.US_ASCII)
            for (i in m.indices) bytes[4 + i] = m[i]
        }
        file.writeBytes(bytes)
    }

    private fun writeZhCard(
        dir: File,
        symbols: List<String> = furinaSymbols,
        g2p: String = VoiceCapability.G2P_ZH_PINYIN,
        withDict: Boolean = true,
        realModels: Boolean = true,
        zhDictField: String = "",
        text2dur: String = "text2dur.ms",
        mel2wav: String = "mel2wav.ms",
    ): File {
        File(dir, "meta.json").writeText(
            metaJson(symbols, g2p, text2dur, mel2wav, zhDictField), Charsets.UTF_8
        )
        if (withDict) {
            val rel = zhDictField.ifBlank { "tts/zh_dict.json" }
            val dictFile = File(dir, rel)
            dictFile.parentFile?.mkdirs()
            dictFile.writeText(zhDictJson(), Charsets.UTF_8)
        }
        if (realModels) {
            File(dir, text2dur).apply { parentFile?.mkdirs() }.let { writeMs(it) }
            File(dir, mel2wav).apply { parentFile?.mkdirs() }.let { writeMs(it) }
        } else {
            File(dir, text2dur).writeBytes(ByteArray(1024))
            File(dir, mel2wav).writeBytes(ByteArray(1024))
        }
        return dir
    }

    private fun zhG2P(dir: File, symbols: List<String> = furinaSymbols): G2P {
        val meta = VitsMeta.fromJson(File(dir, "meta.json").readText(Charsets.UTF_8))
        val g2p = G2P(symbols, meta.addBlank)
        g2p.loadCard(dir, meta)
        return g2p
    }

    /** 期望值由独立 Python 移植（鸿蒙 G2P.ets zh 分支 + furina symbols）生成，见报告 DS-11。 */
    private data class Sample(val text: String, val phonemes: String, val ids: IntArray, val speakable: Boolean)

    private val SAMPLES: List<Sample> = listOf(
        Sample("你好", "n i3 h ao3", intArrayOf(0, 21, 0, 83, 0, 16, 0, 53, 0), true),
        Sample("中国", "zh ong1 g uo2", intArrayOf(0, 30, 0, 146, 0, 15, 0, 197, 0), true),
        Sample("我们", "^ uo3 m en5", intArrayOf(0, 9, 0, 198, 0, 20, 0, 70, 0), true),
        Sample(
            "「任务」还记得吗？要不要现在处理一下？",
            "r en4 ^ u4 h ai2 j i4 d e5 m a5 ? ^ iao4 b u2 ^ iao4 x ian4 z ai4 ch u3 l i3 ^ i1 x ia4 ?",
            intArrayOf(
                0, 24, 0, 69, 0, 9, 0, 159, 0, 16, 0, 37, 0, 17, 0, 84, 0, 13, 0, 60, 0, 20, 0, 35,
                0, 4, 0, 9, 0, 104, 0, 10, 0, 157, 0, 9, 0, 104, 0, 28, 0, 94, 0, 29, 0, 39, 0, 12,
                0, 158, 0, 19, 0, 83, 0, 9, 0, 81, 0, 28, 0, 89, 0, 4, 0,
            ),
            true,
        ),
        Sample("123", "^ i1 ^ er4 s an1", intArrayOf(0, 9, 0, 81, 0, 9, 0, 79, 0, 25, 0, 41, 0), true),
        Sample(
            "每天早上八点记得吃药",
            "m ei3 t ian1 z ao3 sh ang4 b a1 d ian3 j i4 d e5 ch iii1 ^ iao4",
            intArrayOf(
                0, 20, 0, 63, 0, 27, 0, 91, 0, 29, 0, 53, 0, 26, 0, 49, 0, 10, 0, 31, 0, 13, 0, 93,
                0, 17, 0, 84, 0, 13, 0, 60, 0, 12, 0, 116, 0, 9, 0, 104, 0,
            ),
            true,
        ),
        Sample("Hello 世界！", "sh iii4 j ie4 !", intArrayOf(0, 26, 0, 119, 0, 17, 0, 109, 0, 3, 0), true),
        Sample("……", "… …", intArrayOf(0, 7, 0, 7, 0), false),
        Sample("すごい", "", IntArray(0), false),
        Sample("安全", "^ an1 q van2", intArrayOf(0, 9, 0, 41, 0, 23, 0, 207, 0), true),
        Sample("绿色", "l v4 s e4", intArrayOf(0, 19, 0, 204, 0, 25, 0, 59, 0), true),
        Sample("月亮", "^ ve4 l iang4", intArrayOf(0, 9, 0, 214, 0, 19, 0, 99, 0), true),
        Sample(
            "这是一个测试。",
            "zh e4 sh iii4 ^ i2 g e4 c e4 sh iii4 .",
            intArrayOf(
                0, 30, 0, 59, 0, 26, 0, 119, 0, 9, 0, 82, 0, 15, 0, 59, 0, 11, 0, 59, 0, 26, 0, 119,
                0, 2, 0,
            ),
            true,
        ),
        Sample("嗯？", "^ en2 ?", intArrayOf(0, 9, 0, 67, 0, 4, 0), true),
    )

    // ------------------------------------------------------------ zh_dict / route

    @Test
    fun zhDictLoadsAndMatchesHarmonyRawfile() {
        val json = zhDictJson()
        // 测试资源是鸿蒙 rawfile 的逐字节拷贝（本机存在时校验，缺源树则跳过该断言）。
        val raw = File("E:/liveTTS/entry/src/main/resources/rawfile/g2p/zh_dict.json")
        if (raw.isFile) {
            assertEquals("test resource zh_dict.json drifted from Harmony rawfile", raw.readText(Charsets.UTF_8), json)
        }

        val dir = writeZhCard(tmp.newFolder("zh-dict"))
        val g2p = zhG2P(dir)
        assertTrue("zh route must load", g2p.loaded)
        assertEquals("zh", g2p.lang)
        assertEquals("combined", g2p.zhMode)
        assertEquals(45966, g2p.zhWordCount)
        assertEquals(20901, g2p.zhCharCount)
        assertEquals(414, g2p.zhSyllableCount)
        assertEquals(0, g2p.zhMissingCount)
        assertEquals(0, g2p.zhMissingSymbols)
        assertEquals("card:tts/zh_dict.json", g2p.zhDictSource)
        assertEquals(TtsConfig.ASSET_ZH_DICT, "vits/tts/zh_dict.json")
    }

    @Test
    fun routeFollowsSymbolsAndG2pTypeLikeHarmony() {
        // symbols 权威：先 zh 后 ja，都认不出才用 g2p_type 兜底
        assertEquals("zh", VoiceCapability.routeFor("zh-pinyin-dict", furinaSymbols))
        assertEquals("zh", VoiceCapability.routeFor("zh-pinyin", furinaSymbols))
        assertEquals("zh", VoiceCapability.routeFor("", furinaSymbols))
        assertEquals("ja", VoiceCapability.routeFor("ja-kana-dict", hk416Symbols))
        // zh 卡声明但 symbols 是日语 → 以 symbols 为准（ja）
        assertEquals("ja", VoiceCapability.routeFor("zh-pinyin-dict", hk416Symbols))
        // ja 卡声明但 symbols 是拼音 → 以 symbols 为准（zh；鸿蒙 detectVoiceLanguage 先 zh 后 ja）
        assertEquals("zh", VoiceCapability.routeFor("ja-kana-dict", furinaSymbols))
        // 只有「韵母 + 声调数字」分开形态（没有 a1 这类合并声调符号）→ 不是拼音型符号表 → other
        // （与鸿蒙 hasPinyinSymbols 口径一致；separate 分支本身仍按 emitZhSyllable 移植）
        assertEquals(
            "other",
            VoiceCapability.routeFor("zh-pinyin-dict", furinaBase + furinaFinals + listOf("1", "2", "3", "4", "5")),
        )
        // symbols 认不出 → g2p_type 兜底为 zh，但没有拼音声调符号 → other
        assertEquals("other", VoiceCapability.routeFor("zh-pinyin-dict", listOf("a", "b", "c")))
        assertEquals("other", VoiceCapability.routeFor("espeak", listOf("a", "b", "c")))
        assertEquals("other", VoiceCapability.routeFor("ja-kana-dict", emptyList()))

        assertTrue(VoiceCapability.hasPinyinSymbols(furinaSymbols))
        assertFalse(VoiceCapability.hasPinyinSymbols(hk416Symbols))
        assertTrue(VoiceCapability.hasKanaIpaSymbols(hk416Symbols))
        assertFalse(VoiceCapability.hasKanaIpaSymbols(furinaSymbols))
        assertEquals("zh", VoiceCapability.voiceLanguage(furinaSymbols, ""))
        assertEquals("ja", VoiceCapability.voiceLanguage(hk416Symbols, ""))
        assertEquals("zh", VoiceCapability.g2pFallbackLanguage("zh-pinyin-dict"))
        assertEquals("ja", VoiceCapability.g2pFallbackLanguage("ja-kana-dict"))
        assertEquals("other", VoiceCapability.g2pFallbackLanguage("espeak"))
        assertTrue(VoiceCapability.isZhG2p("zh-pinyin-dict"))
        assertTrue(VoiceCapability.isImplementedG2p("zh-pinyin-dict"))
        assertTrue(VoiceCapability.isImplementedG2p("ja-kana-dict"))
        assertFalse(VoiceCapability.isImplementedG2p("espeak"))
        assertTrue(VoiceCapability.G2P_ZH_PINYIN in VoiceCapability.IMPLEMENTED_G2P)
    }

    // ------------------------------------------------------------ zh G2P 对照

    @Test
    fun zhG2PMatchesHarmonyReferenceForAllSamples() {
        val dir = writeZhCard(tmp.newFolder("zh-samples"))
        val g2p = zhG2P(dir)
        for (sample in SAMPLES) {
            val r = g2p.textToIds(sample.text)
            assertEquals("phonemes for '${sample.text}'", sample.phonemes, r.phonemes)
            assertArrayEquals("ids for '${sample.text}'", sample.ids, r.ids)
            assertEquals(
                "speakable for '${sample.text}' (phonemes='${r.phonemes}')",
                sample.speakable,
                g2p.isSpeakable(r.ids),
            )
            assertEquals("toPhonemes for '${sample.text}'", sample.phonemes, g2p.toPhonemes(sample.text))
        }
    }

    @Test
    fun zhG2PWordBeatsCharAndTracksStats() {
        val dir = writeZhCard(tmp.newFolder("zh-stats"))
        val g2p = zhG2P(dir)
        // 词优先：「中国」命中 words → 1 次词命中、0 次字命中
        val word = g2p.textToIds("中国")
        assertEquals("zh ong1 g uo2", word.phonemes)
        assertEquals(1, g2p.zhWordHits)
        assertEquals(0, g2p.zhCharHits)
        // 单字表：「你」「好」单独出现（不成词）→ 字命中
        assertEquals("n i3", g2p.textToIds("你").phonemes)
        assertEquals("h ao3", g2p.textToIds("好").phonemes)
        assertEquals(1, g2p.zhWordHits)
        assertEquals(2, g2p.zhCharHits)
        // 未收录汉字（扩展 A 区 U+3400，在 isHanChar 范围内但 chars 表没有）→ 跳过并计数
        val unknown = g2p.textToIds("\u3400")
        assertEquals("", unknown.phonemes)
        assertEquals(0, unknown.ids.size)
        assertEquals(1, g2p.zhUnknownHan)
        g2p.textToIds("Helloすごい🙂")
        // ArkTS charAt / Kotlin Char 都按 UTF-16 码元迭代：🙂 占 2 个 char → 跳过计数 +2
        assertEquals(5 + 3 + 2, g2p.zhSkippedChars)
        // B3 跟进真实台词（独立 Python 参考实现：word=6 char=3 skipped=2），可读
        val b3 = g2p.textToIds("「任务」还记得吗？要不要现在处理一下？")
        assertEquals(1 + 6, g2p.zhWordHits)
        assertEquals(2 + 3, g2p.zhCharHits)
        assertEquals(10 + 2, g2p.zhSkippedChars)
        assertTrue(g2p.isSpeakable(b3.ids))
    }

    @Test
    fun zhG2PSeparateModeUsesFinalPlusToneDigit() {
        // 3 个合并声调符号让 hasPinyinSymbols 成立（≥3）；combinedHits=3 < 20、数字 5 个、无调韵母 38 个
        // → detectZhMode = separate。
        val separateSymbols =
            furinaBase + furinaFinals + listOf("1", "2", "3", "4", "5") + listOf("a1", "a2", "a3")
        val dir = writeZhCard(tmp.newFolder("zh-separate"), symbols = separateSymbols)
        val g2p = zhG2P(dir, separateSymbols)
        assertEquals("separate", g2p.zhMode)
        val r = g2p.textToIds("你好")
        assertEquals("n i 3 h ao 3", r.phonemes)
        assertTrue(g2p.isSpeakable(r.ids))
        assertEquals(
            "n i 3 h ao 3",
            g2p.textToIds("你好").phonemes,
        )
        // 「嗯？」的轻声（5）也要带出声调数字
        assertEquals("^ en 2 ?", g2p.textToIds("嗯？").phonemes)
    }

    @Test
    fun zhG2PAddBlankFalseAndPunctuationGuards() {
        val dir = writeZhCard(tmp.newFolder("zh-noblank"))
        val meta = VitsMeta.fromJson(File(dir, "meta.json").readText(Charsets.UTF_8))
        val g2p = G2P(furinaSymbols, addBlank = false)
        g2p.loadCard(dir, meta)
        assertArrayEquals(intArrayOf(21, 83, 16, 53), g2p.textToIds("你好").ids)

        val blanked = zhG2P(dir)
        // 纯标点 / 纯空白 / 纯拉丁 / 纯假名 → 不可读（不得合成噪音）
        assertFalse(blanked.isSpeakable(blanked.textToIds("？").ids))
        assertFalse(blanked.isSpeakable(blanked.textToIds("？？").ids))
        assertFalse(blanked.isSpeakable(blanked.textToIds("……").ids))
        assertFalse(blanked.isSpeakable(blanked.textToIds("   ").ids))
        assertFalse(blanked.isSpeakable(blanked.textToIds("Hello").ids))
        assertFalse(blanked.isSpeakable(blanked.textToIds("すごい").ids))
        // 单字 + 标点 / 语气词仍可读
        assertTrue(blanked.isSpeakable(blanked.textToIds("好？").ids))
        assertTrue(blanked.isSpeakable(blanked.textToIds("嗯？").ids))
        assertTrue(blanked.isSpeakable(blanked.textToIds("你好").ids))
    }

    @Test
    fun zhG2PLoadsFromCustomCardPathAndFailsLoudlyWhenMissingOrUnusable() {
        // 卡内自定义路径（meta.zh_dict）
        val custom = writeZhCard(tmp.newFolder("zh-custom"), zhDictField = "custom/zh.json")
        val g2p = zhG2P(custom)
        assertEquals("card:custom/zh.json", g2p.zhDictSource)
        assertEquals("n i3 h ao3", g2p.textToIds("你好").phonemes)

        // 卡内无词典且没有 APK assets（JVM 传 null）→ TtsSetupException（Voice.fallback 会接住）
        val missing = tmp.newFolder("zh-missing")
        File(missing, "meta.json").writeText(
            metaJson(furinaSymbols, VoiceCapability.G2P_ZH_PINYIN), Charsets.UTF_8
        )
        val meta = VitsMeta.fromJson(File(missing, "meta.json").readText(Charsets.UTF_8))
        val ex = runCatching { G2P(furinaSymbols, true).loadCard(missing, meta) }.exceptionOrNull()
        assertTrue("expected TtsSetupException, got $ex", ex is TtsSetupException)

        // 词典条目不足（<20 词 / <50 音节）→ 返回 0
        val tiny = G2P(furinaSymbols, true)
        assertEquals(
            0,
            tiny.loadZhDictText(
                """{"words":{"你好":"ni3 hao3"},"chars":{"你":"ni3"},"syllables":{"ni":["n","i"]}}"""
            ),
        )
        assertEquals("none", tiny.zhMode)
        assertEquals("none", tiny.zhDictSource)

        // 坏 JSON → 返回 0，不崩
        assertEquals(0, G2P(furinaSymbols, true).loadZhDictText("{not json"))
        // 符号表不兼容 zh（无拼音声调）→ loadCard 抛 TtsSetupException
        val badDir = tmp.newFolder("zh-badsym")
        File(badDir, "meta.json").writeText(
            metaJson(listOf("a", "b", "c"), VoiceCapability.G2P_ZH_PINYIN), Charsets.UTF_8
        )
        val badMeta = VitsMeta.fromJson(File(badDir, "meta.json").readText(Charsets.UTF_8))
        val ex2 = runCatching { G2P(listOf("a", "b", "c"), true).loadCard(badDir, badMeta) }.exceptionOrNull()
        assertTrue("expected TtsSetupException, got $ex2", ex2 is TtsSetupException)
    }

    // ---------------------------------------------------- VoiceCapability / 声线

    @Test
    fun zhVoiceUsableRequiresRealMsModelsPinyinSymbolsAndArm64() {
        // 真实 zh 卡（>1 MB + MSL2）：arm64 真机可用，x86_64 模拟器不可用
        val real = writeZhCard(tmp.newFolder("zh-real"))
        assertTrue(VoiceCapability.zhVoiceUsable(real, nativeMsAvailable = true))
        assertTrue(VoiceCapability.supportsLanguage(real, "zh", nativeMsAvailable = true))
        assertTrue(VoiceCapability.cardVoiceUsable(real, nativeMsAvailable = true))
        assertTrue(VoiceCapability.supportsLanguage(real, "ja", nativeMsAvailable = true))
        assertFalse("x86_64 模拟器无 MindSpore 原生库 → 不能读中文", VoiceCapability.zhVoiceUsable(real, nativeMsAvailable = false))
        assertFalse(VoiceCapability.supportsLanguage(real, "zh", nativeMsAvailable = false))
        assertFalse(VoiceCapability.cardVoiceUsable(real, nativeMsAvailable = false))
        // 默认参数走本机 ABI（JVM 单测机为 amd64 → false；真机 arm64 → true）
        assertEquals(VoiceCapability.nativeMsRuntimeAvailable(), VoiceCapability.zhVoiceUsable(real))

        // 占位卡 zh_voice_test（1024 B 全零）→ 任何情况都不可用
        val placeholder = writeZhCard(tmp.newFolder("zh-placeholder"), realModels = false)
        assertFalse(VoiceCapability.zhVoiceUsable(placeholder, nativeMsAvailable = true))
        assertFalse(VoiceCapability.supportsLanguage(placeholder, "zh", nativeMsAvailable = true))
        assertFalse(VoiceCapability.cardVoiceUsable(placeholder, nativeMsAvailable = true))
        assertTrue("占位卡仍可回退内置日语声线", VoiceCapability.supportsLanguage(placeholder, "ja", true))

        // 缺 mel2wav.ms
        val missingModel = writeZhCard(tmp.newFolder("zh-missing-mel"), mel2wav = "other.ms")
        File(missingModel, "other.ms").delete()
        assertFalse(VoiceCapability.zhVoiceUsable(missingModel, nativeMsAvailable = true))
        // 文件 >1 MB 但无 MSL2 魔数（全零）
        val badMagic = writeZhCard(tmp.newFolder("zh-bad-magic"), realModels = false)
        writeMs(File(badMagic, "text2dur.ms"), magic = "")
        writeMs(File(badMagic, "mel2wav.ms"), magic = "")
        assertFalse(VoiceCapability.zhVoiceUsable(badMagic, nativeMsAvailable = true))
        // 模型名越界（路径穿越）
        val traversal = writeZhCard(tmp.newFolder("zh-traversal"), text2dur = "../escape.ms")
        writeMs(File(traversal.parentFile, "escape.ms"))
        assertFalse(VoiceCapability.hasRealMsModel(traversal, "../escape.ms"))
        assertFalse(VoiceCapability.zhVoiceUsable(traversal, nativeMsAvailable = true))
        // zh g2p 但符号表是日语（无拼音声调）
        val wrongSymbols = writeZhCard(tmp.newFolder("zh-wrong-symbols"), symbols = hk416Symbols)
        assertFalse(VoiceCapability.zhVoiceUsable(wrongSymbols, nativeMsAvailable = true))
        // 非 zh g2p 卡（ja 卡）不能读中文
        val ja = writeZhCard(
            tmp.newFolder("ja-real"), symbols = hk416Symbols, g2p = VoiceCapability.G2P_JA_KANA,
            withDict = false,
        )
        assertFalse(VoiceCapability.supportsLanguage(ja, "zh", nativeMsAvailable = true))
        assertTrue(VoiceCapability.supportsLanguage(ja, "ja", nativeMsAvailable = true))
        // 内置声线 / 缺 meta
        assertFalse(VoiceCapability.supportsLanguage(null, "zh", nativeMsAvailable = true))
        val empty = tmp.newFolder("empty")
        assertFalse(VoiceCapability.supportsLanguage(empty, "zh", nativeMsAvailable = true))
        assertFalse(VoiceCapability.cardVoiceUsable(empty, nativeMsAvailable = true))
        assertTrue(VoiceCapability.supportsLanguage(empty, "ja", nativeMsAvailable = true))
    }

    @Test
    fun turnMoodReadsChineseOnlyWhenZhVoiceReallyUsable() {
        val zh = "「喝水」还记得吗？要不要现在处理一下？"
        val jp = "「喝水」、覚えてる？今やってみる？"
        val real = writeZhCard(tmp.newFolder("zh-turn"))
        val placeholder = writeZhCard(tmp.newFolder("zh-turn-placeholder"), realModels = false)

        // 真机 arm64 + 真实 zh 声线 → 读中文
        val realUsable = VoiceCapability.supportsLanguage(real, "zh", nativeMsAvailable = true)
        assertTrue(realUsable)
        assertEquals(zh, TurnMood.speechTextForVoice("zh", zh, jp, realUsable))
        // 且这段中文确实能被 zh G2P 读出来（不是只有标点）
        val g2p = zhG2P(real)
        val r = g2p.textToIds(zh)
        assertTrue("zh follow-up must be speakable: '${r.phonemes}'", g2p.isSpeakable(r.ids))
        assertTrue(r.phonemes.startsWith("h e1 sh uei3"))

        // 模拟器 / 占位卡 / 无 meta → 回退日语台词（现有行为）
        for (usable in listOf(
            VoiceCapability.supportsLanguage(real, "zh", nativeMsAvailable = false),
            VoiceCapability.supportsLanguage(placeholder, "zh", nativeMsAvailable = true),
            VoiceCapability.supportsLanguage(null, "zh", nativeMsAvailable = true),
            VoiceCapability.supportsLanguage(tmp.newFolder("zh-turn-empty"), "zh", nativeMsAvailable = true),
        )) {
            assertFalse(usable)
            assertEquals(jp, TurnMood.speechTextForVoice("zh", zh, jp, usable))
        }
        // ja 卡 / 内置声线语义不变
        assertEquals(jp, TurnMood.speechTextForVoice("ja", zh, jp, true))
        assertEquals(jp, TurnMood.speechTextForVoice(null, zh, jp, true))
        assertEquals("", TurnMood.speechTextForVoice("zh", zh, "", false))
        assertEquals(zh, TurnMood.speechTextForVoice("zh", zh, "", true))
        assertEquals(jp, TurnMood.speechTextForVoice("zh", "  ", jp, true))
    }

    @Test
    fun furinaRealZhCardMetaAndModelsAreUsableOnArm64() {
        val card = File("E:/liveTTS/_cards/furina_zh_v3.lcard")
        assumeTrue("furina_zh_v3.lcard not present on this machine (read-only reference)", card.isFile)
        ZipFile(card).use { zip ->
            val metaEntry = zip.getEntry("vits/meta.json")
            assumeTrue(metaEntry != null)
            val meta = VitsMeta.fromJson(
                zip.getInputStream(metaEntry!!).use { it.readBytes().toString(Charsets.UTF_8) }
            )
            assertEquals("zh-pinyin-dict", meta.g2pType)
            assertEquals(221, meta.symbols.size)
            assertEquals(furinaSymbols, meta.symbols)
            assertTrue(VoiceCapability.hasPinyinSymbols(meta.symbols))
            assertEquals("zh", VoiceCapability.routeFor(meta.g2pType, meta.symbols))
            assertEquals("text2dur.ms", meta.modelText2Dur)
            assertEquals("mel2wav.ms", meta.modelMel2Wav)
            assertEquals(22050, meta.sampleRate)
            assertEquals(256, meta.hopLength)
            assertEquals("builtin", meta.durationMode)
            for (name in listOf("vits/text2dur.ms", "vits/mel2wav.ms")) {
                val entry = zip.getEntry(name) ?: error("missing $name in furina_zh_v3.lcard")
                assertTrue("$name should be a real model (>1 MB), size=${entry.size}", entry.size > VoiceCapability.MIN_MS_MODEL_BYTES)
                val head = zip.getInputStream(entry).use { input -> input.readNBytes(8) }
                assertEquals(8, head.size)
                assertEquals("MSL2", String(head, 4, 4, Charsets.US_ASCII))
            }
        }
    }
}
