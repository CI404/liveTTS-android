package com.livetts.android.tts

import org.junit.Assert.*
import org.junit.Test

class G2PTest {
    private val kana = """[{"kana":"て","phonemes":["t","e"]},{"kana":"ん","phonemes":["N"]},{"kana":"き","phonemes":["k","i"]},{"kana":"こ","phonemes":["k","o"]},{"kana":"う","phonemes":["u"]},{"kana":"え","phonemes":["e"]},{"kana":"い","phonemes":["i"]}]"""
    private val ja = """{"v":1,"entries":{"天気":"てんき,1","天空":"てんき,0","天":"てん,2","高校":"こうこう,0"}}"""
    private val accent = """{"entries":[{"w":"特別","p":"ki"}]}"""
    private val zh = """{"syllables":{"chong":["ch","ong"],"qing":["q","ing"],"zhong":["zh","ong"],"ni":["n","i"],"hao":["h","ao"],"gui":["g","uei"]},"chars":{"重":"zhong4","你":"ni3","好":"hao3","贵":"gui4"},"words":{"重庆":"chong2 qing4"}}"""
    private val jaSymbols = listOf("_", "t", "e", "N", "k", "i", "o", "ɯ", "w", "a", "↑", "↓", ",", ".", " ")
    private val zhSymbols = listOf("_", "ch", "q", "zh", "n", "h", "g", "sp", "ui4") +
        listOf("ong", "ing", "i", "ao", "uei").flatMap { f -> (1..5).map { "$f$it" } }
    private fun make(symbols: List<String> = jaSymbols, blank: Boolean = false): G2P = G2P(symbols, blank).apply {
        loadDictionaries { path -> when (path) {
            TtsConfig.ASSET_KANA_TABLE -> kana
            TtsConfig.ASSET_ACCENT_DICT -> accent
            TtsConfig.ASSET_JA_DICT -> ja
            TtsConfig.ASSET_ZH_DICT -> zh
            else -> null
        } }
    }
    @Test fun dictionariesLoad() { val g = make(); assertTrue(g.loaded); assertTrue(g.loadIssues.isEmpty()) }
    @Test fun jaReadingAccentAndLongestMatch() {
        val g = make()
        assertEquals("te↓Nki", g.toPhonemes("天気"))
        assertEquals("te↑Nki", g.toPhonemes("天空"))
        assertEquals("ko↑okoo", g.toPhonemes("高校"))
    }
    @Test fun cardAccentWinsAndCanBeCleared() {
        val g = make()
        g.configureCard("ja", """{"entries":[{"w":"天気","p":"ki"}]}""")
        assertEquals("kiki", g.toPhonemes("天気特別"))
        g.configureCard()
        assertEquals("te↓Nki", g.toPhonemes("天気"))
    }
    @Test fun badCardAccentFallsBack() { val g = make(); g.configureCard("ja", "bad"); assertEquals("ki", g.toPhonemes("特別")) }
    @Test fun kanaRulesRemain() { assertEquals("kooee", make().toPhonemes("こうえい")) }
    @Test fun missingAndBrokenDictionariesAreSafe() {
        val g = G2P(jaSymbols, false); g.loadDictionaries { "broken" }
        assertEquals(4, g.loadIssues.size); assertTrue(g.textToIds("天気").ids.isEmpty())
        g.loadDictionaries { null }; assertEquals(4, g.loadIssues.size)
    }
    @Test fun zhWordsOverrideSingleCharacter() {
        val g = make(zhSymbols); g.configureCard("zh")
        assertEquals("ch ong2 q ing4 zh ong4", g.toPhonemes("重庆重"))
        assertTrue(g.textToIds("重庆").ids.isNotEmpty())
    }
    @Test fun zhCharactersPunctuationAndUnknowns() {
        val g = make(zhSymbols); g.configureCard("zh")
        assertEquals("n i3 h ao3 sp", g.toPhonemes("你好！"))
        assertTrue(g.textToIds("xyz🙂").ids.isEmpty()); assertTrue(g.unknownChars > 0)
    }
    @Test fun zhOnJapaneseHostIsSilentWithMissingSymbols() {
        val g = make(); g.configureCard("zh")
        val r = g.textToIds("你好")
        assertTrue(r.ids.isEmpty()); assertTrue(r.missingSymbols.contains("i3")); assertEquals(setOf("n", "i3", "h", "ao3"), r.missingSymbols); assertEquals(4, g.droppedPhonemes)
    }
    @Test fun missingSymbolsNeverProducePartialSpeech() {
        val g = make(zhSymbols.filter { it != "ong2" }); g.configureCard("zh")
        assertTrue(g.textToIds("重庆").ids.isEmpty()); assertTrue(g.missingSymbols.contains("ong2"))
    }
    @Test fun addBlankAndOtherRoute() {
        val g = make(blank = true); assertArrayEquals(intArrayOf(0,3,0,4,0), g.textToIds("んき").ids.take(5).toIntArray())
        g.configureCard("other"); assertTrue(g.textToIds("天気").ids.isEmpty())
    }
    @Test fun missingPitchSymbolsDoNotDropReading() {
        val g = make(jaSymbols.filter { it !in listOf("↑", "↓") })
        assertEquals("teNki", g.toPhonemes("天気")); assertTrue(g.textToIds("天気").ids.isNotEmpty())
    }
    @Test fun separateToneSymbolsAndFinalAliases() {
        val finals = listOf("ong", "ing", "i", "ao", "uei", "a", "o", "e", "u", "v", "ai", "ei", "ou", "an", "en")
        val syllables = org.json.JSONObject()
        finals.forEach { syllables.put(it, org.json.JSONArray(listOf("n", it))) }
        syllables.put("ni", org.json.JSONArray(listOf("n", "i")))
        val root = org.json.JSONObject().put("syllables", syllables)
            .put("words", org.json.JSONObject()).put("chars", org.json.JSONObject().put("你", "ni3"))
        val g = G2P(listOf("_", "n") + finals + (1..5).map { it.toString() }, false)
        g.loadDictionaries { if (it == TtsConfig.ASSET_ZH_DICT) root.toString() else null }
        g.configureCard("zh")
        assertEquals("n i 3", g.toPhonemes("你")); assertEquals(3, g.textToIds("你").ids.size)
        val aliases = make(zhSymbols.filter { it != "uei4" }); aliases.configureCard("zh")
        assertEquals("g ui4", aliases.toPhonemes("贵")); assertEquals(2, aliases.textToIds("贵").ids.size)
    }
}
