package com.livetts.android.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [ReplyParser] 的单测（纯 JVM，不需要设备）。
 *
 * 规格依据：PORT §3（解析规则表）、§4（stripTags）、§5（firstSentence 30 字）、
 * §6.3（早停）、§7（translate 元话语过滤）、§8（isJaSafe 不得启用）。
 *
 * 用例覆盖任务要求的六类：正常 / 无分隔符 / 只有日语 / 流式中途 / 空串 / 多余换行 /
 * 中文含 `|||`，外加模板 token 污染、30 字上限、动作括号、引号、停止词。
 */
class ReplyParserTest {

    // ---------------------------------------------------------------- 正常

    @Test
    fun normalBilingualIsSplit() {
        val r = ReplyParser.parse("ふん、遅いわよ。|||哼，好慢啊。")
        assertEquals("ふん、遅いわよ。", r.jp)
        assertEquals("哼，好慢啊。", r.zh)
        assertFalse(r.done)
        assertFalse(r.isEmpty)
    }

    @Test
    fun doneFlagIsPassedThrough() {
        val r = ReplyParser.parse("おはよう。|||早上好。", done = true)
        assertTrue(r.done)
        assertEquals("おはよう。", r.jp)
        assertEquals("早上好。", r.zh)
    }

    // ------------------------------------------------------- 没有分隔符

    @Test
    fun noSeparatorMeansJapaneseOnly() {
        val r = ReplyParser.parse("おはよう。")
        assertEquals("おはよう。", r.jp)
        assertEquals("", r.zh)
    }

    // --------------------------------------------------------- 只有日语

    @Test
    fun multipleJapaneseSentencesKeepOnlyFirst() {
        // 模型偶尔只吐日语不吐中文；气泡与声音都只保留第一句（TTS 只念第一句）。
        val r = ReplyParser.parse("おはよう。元気だった？")
        assertEquals("おはよう。", r.jp)
        assertEquals("", r.zh)
    }

    @Test
    fun japaneseSideIsTruncatedToFirstSentence() {
        val r = ReplyParser.parse("ふん。そんなことより、早く準備しなさい。|||哼。比起这个，快点准备。")
        assertEquals("ふん。", r.jp)
        assertEquals("哼。", r.zh)
    }

    // --------------------------------------------------------- 流式中途

    @Test
    fun streamingHalfSentenceHasNoTranslationYet() {
        val r = ReplyParser.parse("ふん、遅いわ。|||哼，慢死")
        assertEquals("ふん、遅いわ。", r.jp)
        assertEquals("哼，慢死", r.zh)
        assertFalse(r.done)
    }

    @Test
    fun streamingBeforeAnyPunctuationReturnsRawTail() {
        val r = ReplyParser.parse("ふん、遅")
        assertEquals("ふん、遅", r.jp)
        assertEquals("", r.zh)
    }

    @Test
    fun streamingWithOnlyTwoPipesIsNotASeparatorYet() {
        // 「||」还没吐完第三个竖线：不能当分隔符，整段当日语；首句截断会把竖线丢掉。
        val r = ReplyParser.parse("ふん、遅いわ。||")
        assertEquals("ふん、遅いわ。", r.jp)
        assertEquals("", r.zh)
    }

    @Test
    fun firstSentenceIsStableWhileStreamingGrows() {
        val a = ReplyParser.parse("ふん、遅いわ。")
        val b = ReplyParser.parse("ふん、遅いわ。|||哼")
        val c = ReplyParser.parse("ふん、遅いわ。|||哼，慢死了。", done = true)
        assertEquals(a.jp, b.jp)
        assertEquals(b.jp, c.jp)
        assertEquals("", a.zh)
        assertEquals("哼", b.zh)
        assertEquals("哼，慢死了。", c.zh)
    }

    // ------------------------------------------------------------- 空串

    @Test
    fun emptyInputGivesEmptyReply() {
        val r = ReplyParser.parse("")
        assertEquals("", r.jp)
        assertEquals("", r.zh)
        assertTrue(r.isEmpty)
    }

    @Test
    fun whitespaceOnlyInputGivesEmptyReply() {
        assertTrue(ReplyParser.parse("   ").isEmpty)
        assertTrue(ReplyParser.parse("\n\n \r\n").isEmpty)
        // 纯不可见字符（BOM / ZWSP）：ReplyParser 保持鸿蒙行为（它不剥这类字符，
        // 剥离是 TtsText.normalize 的职责）——两步合起来才应该是空。
        val invisible = "\uFEFF\u200B"
        assertEquals("", TtsText.normalize(ReplyParser.parse(invisible).jp))
    }

    // --------------------------------------------------------- 多余换行

    @Test
    fun extraNewlinesAroundSeparatorAreCollapsed() {
        val r = ReplyParser.parse("おはよう。\n\n|||\n你好。")
        assertEquals("おはよう。", r.jp)
        assertEquals("你好。", r.zh)
    }

    @Test
    fun newlinesInsideSentenceAreCollapsed() {
        val r = ReplyParser.parse("おは\nよう。|||早\n上好。")
        assertEquals("おは よう。", r.jp)
        assertEquals("早 上好。", r.zh)
    }

    // ----------------------------------------------------- 中文含 |||

    @Test
    fun separatorInsideChineseSideIsRemoved() {
        // 模型多吐了一个分隔符：右侧再出现「|||」时不能原样进气泡（鸿蒙会显示 `中|||文`）。
        val r = ReplyParser.parse("へ。|||中|||文")
        assertEquals("へ。", r.jp)
        assertEquals("中文", r.zh)
    }

    @Test
    fun separatorAtPositionZeroIsNotASeparatorButPipesAreDropped() {
        // PORT §3.1 规则 2：idx == 0 落到「整段当日语」。竖线本身不该被念出来。
        assertEquals("你好", ReplyParser.parse("|||你好").jp)
        // parseReply 保持鸿蒙原行为（旧日志对账要用），所以它原样留着竖线：
        assertEquals("|||你好", ReplyParser.parseReply("|||你好", full = false).ja)
    }

    // ------------------------------------------------- 假装翻译 / 元话语

    @Test
    fun kanaOnChineseSideMeansNoTranslation() {
        val r = ReplyParser.parse("こんにちは。|||今日はどうでしたか？")
        assertEquals("こんにちは。", r.jp)
        assertEquals("", r.zh)
    }

    @Test
    fun hasKanaOnlyLooksAtKanaBlocks() {
        assertTrue(ReplyParser.hasKana("ふん"))
        assertTrue(ReplyParser.hasKana("ツンデレ"))
        assertTrue(ReplyParser.hasKana("ー")) // U+30FC 在片假名区
        assertFalse(ReplyParser.hasKana("哼，慢死了。"))
        assertFalse(ReplyParser.hasKana("指揮官"))
    }

    @Test
    fun looksLikeMetaBlocksModelNarration() {
        assertTrue(ReplyParser.looksLikeMeta("好的，用户让我把日语翻译成简体中文"))
        assertTrue(ReplyParser.looksLikeMeta("以下是译文"))
        assertTrue(ReplyParser.looksLikeMeta("Okay, the user wants me to translate"))
        assertTrue(ReplyParser.looksLikeMeta("here you go"))
        assertFalse(ReplyParser.looksLikeMeta("哼，慢死了。"))
    }

    @Test
    fun cleanupTranslationDropsMetaAndJapanese() {
        assertEquals("早上了。", ReplyParser.cleanupTranslation("  早上了。 "))
        assertEquals("", ReplyParser.cleanupTranslation("好的，用户让我翻译"))
        assertEquals("", ReplyParser.cleanupTranslation("おはよう。"))
        assertEquals("", ReplyParser.cleanupTranslation(""))
    }

    @Test
    fun translatePromptIsByteStable() {
        val ja = "ふん、遅いわよ。"
        val expected = "<|im_start|>system\n" + ReplyParser.TRANSLATE_SYSTEM + "<|im_end|>\n" +
            "<|im_start|>user\n" + ReplyParser.translateUserText(ja) + "<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"
        assertEquals(expected, ReplyParser.translatePrompt(ja))
    }

    // ------------------------------------------------------- 模板 token

    @Test
    fun unpairedModelResidueIsStripped() {
        val r = ReplyParser.parse("</tool_call> <think>おはよう。</think>|||你好。")
        assertEquals("おはよう。", r.jp)
        assertEquals("你好。", r.zh)
    }

    @Test
    fun pipeWrappedTokensAreStripped() {
        val r = ReplyParser.parse("<|im_end|>ふん。|||哼。")
        assertEquals("ふん。", r.jp)
        assertEquals("哼。", r.zh)
    }

    @Test
    fun stopMarkersTruncateTheRest() {
        val r = ReplyParser.parse("おはよう。USER: いや")
        assertEquals("おはよう。", r.jp)
        assertEquals("", r.zh)
    }

    // ------------------------------------------------ 30 字 / 括号 / 引号

    @Test
    fun firstSentenceCapsAtThirtyChars() {
        val long = "あ".repeat(40)
        val got = ReplyParser.firstSentence(long)
        assertEquals(30, got.length)
        assertEquals(long.substring(0, 30), got)
    }

    @Test
    fun firstSentenceKeepsTheSentenceEnd() {
        assertEquals("はい。", ReplyParser.firstSentence("はい。いいえ。"))
        assertEquals("本当？", ReplyParser.firstSentence("本当？違う。"))
    }

    @Test
    fun leadingActionParenthesesAreRemoved() {
        assertEquals("ふん、別に。", ReplyParser.firstSentence("（頭を撫でられた）ふん、別に。"))
        assertEquals("ふん、別に。", ReplyParser.firstSentence("(head pat) ふん、別に。"))
    }

    @Test
    fun inlineActionParenthesesBecomeSpace() {
        assertEquals("ふん、 別に。", ReplyParser.firstSentence("ふん、（照れる）別に。"))
    }

    @Test
    fun quotesAreStripped() {
        assertEquals("おはよう。", ReplyParser.firstSentence("「おはよう。」"))
        assertEquals("おはよう。", ReplyParser.firstSentence("\"おはよう。\""))
        val r = ReplyParser.parse("「おはよう。」|||「你好。」")
        assertEquals("おはよう。", r.jp)
        assertEquals("你好。", r.zh)
    }

    @Test
    fun fullWidthSpaceIsTreatedAsCollapsibleWhitespace() {
        // firstSentence 的 `\s{2,}` 在 JS 里含 U+3000，Kotlin 必须显式写 `[\s\u3000]{2,}`。
        assertEquals("あ い。", ReplyParser.firstSentence("あ\u3000\u3000い。"))
    }

    @Test
    fun realModelTrailingBracketResidueIsDropped() {
        // 2026-12-12 模拟器（qwen3.5-2b-q4km）实测原始输出，见
        // docs/persona/evidence/a11-chat-logcat-emulator.txt：
        //   raw=<<<ふん、遅いわよ。|||哼，好慢啊。(>>>
        // 模型在句末多吐了一个左括号。按首句截断后两侧都干净
        // （App 自己的 splitBilingual 会把它留在中文里，见同一目录的截图）。
        val r = ReplyParser.parse("ふん、遅いわよ。|||哼，好慢啊。(")
        assertEquals("ふん、遅いわよ。", r.jp)
        assertEquals("哼，好慢啊。", r.zh)
        // 日语侧出现同样的残留也一样处理
        assertEquals("ふん、遅いわよ。", ReplyParser.parse("ふん、遅いわよ。(").jp)
    }

    // ------------------------------------------------- parseReply(full)

    @Test
    fun parseReplyFullKeepsAllSentences() {
        val raw = "おはよう。元気？|||早上好。你好吗？"
        val full = ReplyParser.parseReply(raw, full = true)
        assertEquals("おはよう。元気？", full.ja)
        assertEquals("早上好。你好吗？", full.zh)

        val short = ReplyParser.parseReply(raw, full = false)
        assertEquals("おはよう。", short.ja)
        assertEquals("早上好。", short.zh)
    }

    @Test
    fun cleanupIsParseReplyJapanese() {
        assertEquals("ふん。", ReplyParser.cleanup("ふん。|||哼。"))
    }

    // ------------------------------------------------------------ 早停

    @Test
    fun shouldStopBilingualNeedsSeparatorAndSentenceEnd() {
        assertFalse(ReplyParser.shouldStopBilingual("ふん、遅いわ。"))
        assertFalse(ReplyParser.shouldStopBilingual("|||你好。")) // 分隔符在 0 位不算
        assertFalse(ReplyParser.shouldStopBilingual("ふん、遅いわ。|||哼，慢死了"))
        assertTrue(ReplyParser.shouldStopBilingual("ふん、遅いわ。|||哼，慢死了。"))
        assertTrue(ReplyParser.shouldStopBilingual("ふん。|||hi!"))
    }

    @Test
    fun isSentenceCompleteOnlyAfterSentenceEnd() {
        assertFalse(ReplyParser.isSentenceComplete(""))
        assertFalse(ReplyParser.isSentenceComplete("ふん、遅"))
        assertTrue(ReplyParser.isSentenceComplete("ふん、遅いわ。"))
        assertTrue(ReplyParser.isSentenceComplete("本当？"))
        assertTrue(ReplyParser.isSentenceComplete("No!"))
    }

    // ----------------------------------------------------------- isJaSafe

    @Test
    fun isJaSafeIsKeptButKnownToMisjudgeNormalJapanese() {
        // PORT §8：这个函数**不许接到链路上**。这两条断言就是"为什么不能用"的证据 ——
        // 任何带日语顿号「、」或引号「」的正常台词都会被判成中文。
        assertTrue(ReplyParser.isJaSafe("おはよう"))
        assertTrue(ReplyParser.isJaSafe("指揮官"))
        assertFalse(ReplyParser.isJaSafe("おはよう、指揮官。"))
        assertFalse(ReplyParser.isJaSafe("「おはよう」"))
        assertFalse(ReplyParser.isJaSafe("哼，慢死了。"))
        assertFalse(ReplyParser.isJaSafe(""))
    }
}
