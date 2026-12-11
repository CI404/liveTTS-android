package com.livetts.android.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [TtsText] 的单测（纯 JVM）。
 *
 * 规格依据：PORT §11（TtsText 全部常量与规则）、§5.3（30/40/80 三个数字不能混）。
 * 第二节 `crossCheck*` 与 A2 已落地的 `com.livetts.android.tts.TtsText` 逐串比对，
 * 防止两份实现走偏（A2 那份是 TtsEngine 真正用的，这份是 persona 层判断长度用的）。
 */
class TtsTextTest {

    // ------------------------------------------------------- 常量

    @Test
    fun constantsMatchSpec() {
        assertEquals(40, TtsText.MAX_CHARS)
        assertEquals(450, TtsText.GAP_MS)
        assertEquals(30, TtsText.LLM_SENTENCE_MAX)
        // 三个数字必须互不相同，否则说明有人把它们合并了（PORT §5.3）
        assertTrue(TtsText.LLM_SENTENCE_MAX < TtsText.MAX_CHARS)
    }

    // --------------------------------------------------- normalize

    @Test
    fun normalizeReplacesInvisibleCharacters() {
        // BOM / ZWSP / ZWNJ / ZWJ / 全角空格 —— 全部替换成半角空格
        assertEquals("あ い う え お", TtsText.normalize("\uFEFFあ\u200Bい\u200Cう\u200Dえ\u3000お"))
        assertEquals("あ い", TtsText.normalize("あ\u3000い"))
        assertEquals("あ い", TtsText.normalize("あ\u3000\u3000い"))
    }

    @Test
    fun normalizeCollapsesAndTrims() {
        assertEquals("あ い", TtsText.normalize("   あ    い   "))
        assertEquals("", TtsText.normalize("   \u3000\u3000  "))
        assertEquals("こんにちは。", TtsText.normalize("\u3000こんにちは。\u3000"))
    }

    @Test
    fun normalizeKeepsRealPunctuation() {
        // G2P 认得 、。！？…，这些不能动
        assertEquals("ふん、遅いわ。本当？", TtsText.normalize("ふん、遅いわ。本当？"))
    }

    // -------------------------------------------------------- split

    @Test
    fun splitOfEmptyOrPunctuationOnlyIsEmpty() {
        assertEquals(emptyList<String>(), TtsText.split(""))
        assertEquals(emptyList<String>(), TtsText.split("   "))
        assertEquals(emptyList<String>(), TtsText.split("。"))
        assertEquals(emptyList<String>(), TtsText.split("。。。"))
        assertEquals(emptyList<String>(), TtsText.split("。、。!"))
    }

    @Test
    fun splitShortTextIsOneChunk() {
        assertEquals(listOf("こんにちは。"), TtsText.split("こんにちは。"))
        // 没有句末标点时整段就是一段
        assertEquals(listOf("おはようございます"), TtsText.split("おはようございます"))
    }

    @Test
    fun splitBySentenceEnd() {
        assertEquals(
            listOf("おはよう。", "元気？", "早く準備しなさい。"),
            TtsText.split("おはよう。元気？早く準備しなさい。"),
        )
        assertEquals(listOf("あ", "い。"), TtsText.split("あ\nい。"))
    }

    @Test
    fun splitHardCutsOnlyBeyondEighty() {
        // 40 < len <= 80：不硬切（整段送模型，让它自己处理停顿）
        val fortyOne = "あ".repeat(41)
        assertEquals(listOf(fortyOne), TtsText.split(fortyOne))
        // len > 80：按 80 硬切
        assertEquals(
            listOf("あ".repeat(80), "あ".repeat(20)),
            TtsText.split("あ".repeat(100)),
        )
        // 自定义上限时硬切阈值跟着变（maxChars * 2）
        assertEquals(listOf("あ".repeat(20), "あ".repeat(5)), TtsText.split("あ".repeat(25), maxChars = 10))
    }

    @Test
    fun splitDropsPurePunctuationSegments() {
        assertEquals(listOf("おはよう。"), TtsText.split("おはよう。\n。\n"))
    }

    // --------------------------------------------------- 自检辅助

    @Test
    fun hasAsciiDigit() {
        assertTrue(TtsText.hasAsciiDigit("0時11分"))
        assertTrue(TtsText.hasAsciiDigit("3"))
        assertFalse(TtsText.hasAsciiDigit("じゅうごじ"))
        assertFalse(TtsText.hasAsciiDigit("ふん、遅いわ。"))
        assertFalse(TtsText.hasAsciiDigit(""))
    }

    // ------------------------------------- 与 A2 的 tts 包实现逐串比对

    /**
     * A2 的 `com.livetts.android.tts.TtsText` 与这里必须对同一份 TtsText.ets 一致。
     *
     * 两份实现的存在是必要的（persona 层不能依赖 `tts/`：A2 的 TtsText 同文件里带着
     * `org.json` 依赖，而 org.json 在 JVM 单测里只是抛异常的 stub）。但它们**不许走偏**。
     */
    @Test
    fun crossCheckAgainstTtsPackage() {
        val corpus = listOf(
            "",
            "   ",
            "こんにちは。",
            "おはよう。元気？早く準備しなさい。",
            "（頭を撫でられた）ふん、別に。",
            "あ".repeat(41),
            "あ".repeat(100),
            "おはよう。\n\n元気？\n",
            "\u3000\u3000ふん、\u3000遅いわ。\u3000",
            "。、。!",
        )
        for (text in corpus) {
            assertEquals(
                "normalize 不一致: [$text]",
                com.livetts.android.tts.TtsText.normalize(text),
                TtsText.normalize(text),
            )
            assertEquals(
                "split 不一致: [$text]",
                com.livetts.android.tts.TtsText.split(text),
                TtsText.split(text),
            )
        }
    }
}
