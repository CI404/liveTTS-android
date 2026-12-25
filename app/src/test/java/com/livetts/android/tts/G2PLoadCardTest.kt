package com.livetts.android.tts

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * G2P.loadCard：卡内语音的假名表/重音词典来自卡语音目录，ja/zh 词库仍来自内置资产。
 * 词典缺失/损坏/越界必须抛错，让上层回退内置 ONNX 语音而不是静默无声。
 */
class G2PLoadCardTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val symbols = listOf("_", "t", "e", "N", "k", "i", "o", "ɯ", "w", "a", "↑", "↓", ",", ".", " ")
    private val assetKana = """[{"kana":"て","phonemes":["z"]}]"""
    private val cardKana = """[{"kana":"て","phonemes":["t","e"]},{"kana":"ん","phonemes":["N"]},{"kana":"き","phonemes":["k","i"]},{"kana":"う","phonemes":["u"]},{"kana":"こ","phonemes":["k","o"]}]"""
    private val assetAccent = """{"entries":[{"w":"天気","p":"te↓Nki"}]}"""
    private val cardAccent = """{"entries":[{"w":"特別","p":"ki"}]}"""
    private val assetJa = """{"v":1,"entries":{"天気":"てんき,1"}}"""

    private fun readAsset(path: String): String? = when (path) {
        TtsConfig.ASSET_KANA_TABLE -> assetKana
        TtsConfig.ASSET_ACCENT_DICT -> assetAccent
        TtsConfig.ASSET_JA_DICT -> assetJa
        TtsConfig.ASSET_ZH_DICT -> """{"words":{},"chars":{},"syllables":{}}"""
        else -> null
    }

    private fun meta(kanaTable: String = "tts/kana_phoneme.json", accentDict: String = "tts/accent_dict.json") =
        VitsMeta(
            name = "card", sampleRate = 22050, hopLength = 256, addBlank = true, nSpeakers = 1,
            symbols = symbols, g2pType = "ja-kana-dict", accentDict = accentDict, kanaTable = kanaTable,
            modelText2Dur = "text2dur.ms", modelMel2Wav = "mel2wav.ms", modelEncp = null, modelDp = null,
            durationMode = "builtin",
        )

    private fun cardDir(kana: String? = cardKana, accent: String? = cardAccent): File {
        val dir = tmp.newFolder("card")
        val tts = File(dir, "tts").apply { mkdirs() }
        if (kana != null) File(tts, "kana_phoneme.json").writeText(kana)
        if (accent != null) File(tts, "accent_dict.json").writeText(accent)
        return dir
    }

    private fun g2p() = G2P(symbols, addBlank = false)

    @Test fun cardDictionariesWinOverAssetDictionaries() {
        val dir = cardDir()
        val g = g2p()
        g.loadCard(dir, meta(), ::readAsset)
        assertTrue(g.loaded)
        assertTrue(g.loadIssues.isEmpty())
        // 假名表来自卡：て → t e（资产里的 z 没被用）。
        assertEquals("teNki", g.toPhonemes("てんき"))
        // 重音词典来自卡：特別 → ki。
        assertEquals("ki", g.toPhonemes("特別"))
    }

    @Test fun assetWordDictionaryStillUsedForReadings() {
        val dir = cardDir()
        val g = g2p()
        g.loadCard(dir, meta(), ::readAsset)
        // ja_dict（资产）→ 天気 读作 てんき,1 → か行/は行用卡内假名表拼 IPA，アクセント ↓ 来自资产重音表。
        assertEquals("te↓Nki", g.toPhonemes("天気"))
        // configureCard 仍可按卡语言/强调词典覆盖（保持主库双语路由）。
        g.configureCard("ja", """{"entries":[{"w":"特別","p":"te"}]}""")
        assertEquals("te", g.toPhonemes("特別"))
    }

    @Test fun defaultDictionaryNamesWhenMetaIsBlank() {
        val dir = cardDir()
        val g = g2p()
        g.loadCard(dir, meta(kanaTable = "", accentDict = ""), ::readAsset)
        assertEquals("ki", g.toPhonemes("特別"))
        assertEquals("teNki", g.toPhonemes("てんき"))
    }

    @Test fun missingCardDictionaryThrows() {
        val dir = cardDir(kana = null)
        try {
            g2p().loadCard(dir, meta(), ::readAsset)
            fail("missing kana table should throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("missing"))
        }
    }

    @Test fun corruptCardDictionaryThrows() {
        val dir = cardDir(kana = "{not json")
        try {
            g2p().loadCard(dir, meta(), ::readAsset)
            fail("corrupt kana table should throw")
        } catch (e: TtsSetupException) {
            assertTrue(e.message.orEmpty().contains("invalid"))
        }
    }

    @Test fun dictionaryPathEscapingVoiceDirectoryThrows() {
        val dir = cardDir()
        val outside = File(tmp.root, "outside-kana.json").apply { writeText(cardKana) }
        try {
            g2p().loadCard(dir, meta(kanaTable = "../outside-kana.json"), ::readAsset)
            fail("escaping kana path should throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message.orEmpty().contains("escapes"))
        }
        assertTrue(outside.isFile)
    }
}
