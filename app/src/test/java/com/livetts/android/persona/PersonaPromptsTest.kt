package com.livetts.android.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PersonaPrompts] 的单测：把 prompt 文本**逐字节**钉死。
 *
 * 为什么值得单独写：PORT §2 要求「ChatML 逐字节对齐」，而 ChatML 在 Android 侧由 JNI
 * （`native/llama_jni.cpp` 的 `BuildSystemPart` + `BuildUserPart`）拼，persona 层只能通过
 * system/user 两个字符串**间接**影响最终 token 序列。这里用「JNI 模板的等价复刻」把
 * 最终 prompt 还原出来，与鸿蒙 `PersonaEngine.buildPrompt` 的原文比对 ——
 * 拼错一个换行、少一个 `<|im_end|>` 都会在这里挂掉。
 *
 * PORT §2.4 给出的完整形态（`␊` = `\n`）：
 * ```
 * <|im_start|>system␊{sys}<|im_end|>␊
 * <|im_start|>user␊おはよう<|im_end|>␊
 * <|im_start|>assistant␊{fewshot}<|im_end|>␊
 * <|im_start|>user␊({ctx})␊{text}/no_think<|im_end|>␊
 * <|im_start|>assistant␊<think>␊␊</think>␊␊
 * ```
 */
class PersonaPromptsTest {

    /** 用户导入卡片的 persona.txt 示例（任意角色人格；默认人格不再内置任何角色）。 */
    private val cardPersona = "あなたは元気な案内役。丁寧に答える。\n" +
        "返答は「日本語|||中国語」の1行だけ。動作描写は禁止。\n" +
        "例:「おはよう」→「おはようございます。|||早上好。」\n" +
        "/no_think"

    /** `native/llama_jni.cpp` 的 `BuildPrompt(system, user)`，逐字节复刻。 */
    private fun nativeChatMl(system: String, user: String): String =
        "<|im_start|>system\n" + system + "<|im_end|>\n" +
            "<|im_start|>user\n" + user + "<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    /** 鸿蒙 `PersonaEngine.buildPrompt(userText)` 的等价物（PORT §2.4）。 */
    private fun harmonyPrompt(system: String, context: String, userText: String): String =
        "<|im_start|>system\n" + system + "<|im_end|>\n" +
            "<|im_start|>user\nおはよう<|im_end|>\n" +
            "<|im_start|>assistant\n" + PersonaPrompts.buildFewshot(system) + "<|im_end|>\n" +
            "<|im_start|>user\n" +
            (if (context.isEmpty()) "" else "(" + context + ")\n") +
            userText + "/no_think<|im_end|>\n" +
            "<|im_start|>assistant\n<think>\n\n</think>\n\n"

    // ------------------------------------------------------- 常量原文

    @Test
    fun defaultPromptIsByteExact() {
        // 与鸿蒙 2.0.1 PersonaEngine.DEFAULT_PROMPT 逐字一致（中性默认人格，去角色化）
        val expected = "あなたは親切で簡潔な会話相手。\n" +
            "「日本語|||簡体字中国語」の1行のみ。右は漢字、動作描写禁止。\n" +
            "/no_think"
        assertEquals(expected, PersonaPrompts.DEFAULT_PROMPT)
        // 三行；第 3 行没有结尾换行（PORT §1.1）
        assertEquals(3, PersonaPrompts.DEFAULT_PROMPT.count { it == '\n' } + 1)
        assertFalse(PersonaPrompts.DEFAULT_PROMPT.endsWith("\n"))
        assertFalse(PersonaPrompts.DEFAULT_PROMPT.contains('\r'))
    }

    @Test
    fun fewshotConstantsAreByteExact() {
        assertEquals("おはよう", PersonaPrompts.FEWSHOT_USER)
        assertEquals("おはよう。|||早上好。", PersonaPrompts.FEWSHOT_NEUTRAL)
        assertEquals("/no_think", PersonaPrompts.NO_THINK)
        assertEquals("外の天気は見えない。", PersonaPrompts.WEATHER_UNKNOWN)
        assertEquals("（頭を撫でられた）", PersonaPrompts.TAP_HEAD_USER)
        assertEquals("（肩をつつかれた）", PersonaPrompts.TAP_SHOULDER_USER)
    }

    @Test
    fun defaultConstantsContainNoBuiltInRoleName() {
        // 上架版不内置任何角色：默认人格 / 唯一 few-shot / 空 BILINGUAL_RULE 都不含角色名
        for (value in listOf(
            PersonaPrompts.DEFAULT_PROMPT,
            PersonaPrompts.FEWSHOT_NEUTRAL,
            PersonaPrompts.FEWSHOT_USER,
            PersonaPrompts.BILINGUAL_RULE,
        )) {
            assertFalse(value.contains("HK416", ignoreCase = true))
            assertFalse(value.contains("少女前線"))
            assertFalse(value.contains("ツンデレ"))
        }
        // 旧的「内置角色示例」分支常量与字段已从 PersonaPrompts 删除
        val fields = PersonaPrompts::class.java.declaredFields.map { it.name }
        assertFalse(fields.any { it.contains("HK416", ignoreCase = true) })
    }

    @Test
    fun bilingualRuleIsEmpty() {
        // PORT §13 表 #3：鸿蒙侧是空字符串的死代码（当前工作副本已删除）。
        // 保留它只为「别去这里找格式约束」——它必须一直是空的。
        assertEquals("", PersonaPrompts.BILINGUAL_RULE)
    }

    // ---------------------------------------------------- few-shot 选择

    @Test
    fun builtinPersonaGetsNeutralFewshot() {
        assertEquals(PersonaPrompts.FEWSHOT_NEUTRAL, PersonaPrompts.buildFewshot(PersonaPrompts.DEFAULT_PROMPT))
    }

    @Test
    fun cardPersonaGetsNeutralFewshot() {
        assertEquals(PersonaPrompts.FEWSHOT_NEUTRAL, PersonaPrompts.buildFewshot(cardPersona))
        assertEquals(PersonaPrompts.FEWSHOT_NEUTRAL, PersonaPrompts.buildFewshot("あなたは星野愛。"))
    }

    @Test
    fun fewshotIsAlwaysNeutralForAnySystem() {
        // 对齐鸿蒙 2.0.1：buildFewshot 恒返回唯一的中性示例，不再按 system 分支。
        for (system in listOf(
            PersonaPrompts.DEFAULT_PROMPT,
            PersonaPrompts.DEFAULT_PROMPT + "\n",
            String(PersonaPrompts.DEFAULT_PROMPT.toCharArray()),
            cardPersona,
            "あなたは星野愛。",
            "",
            "/no_think",
        )) {
            assertEquals(
                "system=${system.take(12)}",
                PersonaPrompts.FEWSHOT_NEUTRAL,
                PersonaPrompts.buildFewshot(system),
            )
        }
    }

    // ------------------------------------------- 与鸿蒙 buildPrompt 对齐

    @Test
    fun systemSlotPlacementReproducesHarmonyPrompt() {
        val context = PersonaPrompts.buildContext(15, 11)
        assertEquals("今は午後のじゅうごじじゅういっぷん。外の天気は見えない。", context)
        val expected = harmonyPrompt(cardPersona, context, "今天好热")
        val actual = nativeChatMl(
            PersonaPrompts.buildSystem(cardPersona),
            PersonaPrompts.buildUser("今天好热", context),
        )
        assertEquals(expected, actual)
    }

    @Test
    fun userSlotPlacementReproducesHarmonyPrompt() {
        val context = PersonaPrompts.buildContext(15, 11)
        val expected = harmonyPrompt(cardPersona, context, "今天好热")
        val actual = nativeChatMl(
            PersonaPrompts.buildSystem(cardPersona, withFewshot = false),
            PersonaPrompts.buildUserWithFewshot("今天好热", cardPersona, context),
        )
        assertEquals(expected, actual)
    }

    @Test
    fun bothPlacementsProduceTheSamePrompt() {
        for (system in listOf(PersonaPrompts.DEFAULT_PROMPT, cardPersona)) {
            for (context in listOf("", PersonaPrompts.buildContext(0, 0), PersonaPrompts.buildContext(23, 59))) {
                val a = nativeChatMl(
                    PersonaPrompts.buildSystem(system),
                    PersonaPrompts.buildUser("おはよう", context),
                )
                val b = nativeChatMl(
                    PersonaPrompts.buildSystem(system, withFewshot = false),
                    PersonaPrompts.buildUserWithFewshot("おはよう", system, context),
                )
                assertEquals("system=${system.take(12)} context=$context", a, b)
            }
        }
    }

    @Test
    fun builtinPersonaPromptUsesNeutralFewshot() {
        val expected = harmonyPrompt(PersonaPrompts.DEFAULT_PROMPT, "", "你好呀")
        val actual = nativeChatMl(
            PersonaPrompts.buildSystem(),
            PersonaPrompts.buildUser("你好呀"),
        )
        assertEquals(expected, actual)
        assertTrue(actual.contains(PersonaPrompts.FEWSHOT_NEUTRAL))
        assertFalse(actual.contains("ツンデレ"))
        assertFalse(actual.contains("HK416", ignoreCase = true))
    }

    @Test
    fun longPressPathHasNoContextAndUsesFullWidthParens() {
        // PORT §2.4 末段：长按不注入情境，user 消息自带全角括号，最终是 `（…）/no_think`。
        val expected = harmonyPrompt(PersonaPrompts.DEFAULT_PROMPT, "", PersonaPrompts.TAP_HEAD_USER)
        val actual = nativeChatMl(
            PersonaPrompts.buildSystem(),
            PersonaPrompts.buildUser(PersonaPrompts.TAP_HEAD_USER),
        )
        assertEquals(expected, actual)
        assertTrue(actual.contains("（頭を撫でられた）/no_think"))
    }

    @Test
    fun translateTaskReproducesHarmonyBytes() {
        val ja = "ふん、遅いわよ。"
        val actual = nativeChatMl(
            ReplyParser.TRANSLATE_SYSTEM,
            ReplyParser.translateUserText(ja),
        )
        assertEquals(ReplyParser.translatePrompt(ja), actual)
    }

    // ---------------------------------------------------- buildUser 细节

    @Test
    fun userTextIsGluedToAnchor() {
        assertEquals("あ/no_think", PersonaPrompts.buildUser("あ"))
        assertEquals("(ctx)\nあ/no_think", PersonaPrompts.buildUser("あ", "ctx"))
        // 情境括号是半角，且紧贴换行；`/no_think` 前后都没有空格
        assertFalse(PersonaPrompts.buildUser("あ").contains(" /no_think"))
    }

    // ---------------------------------------------------- 情境文本

    @Test
    fun contextFollowsTimeOfDay() {
        assertEquals("今は深夜のれいじ。外の天気は見えない。", PersonaPrompts.buildContext(0, 0))
        assertEquals("今は午前のろくじさんじゅっぷん。外の天気は見えない。", PersonaPrompts.buildContext(6, 30))
        assertEquals("今は午後のじゅうにじ。外の天気は見えない。", PersonaPrompts.buildContext(12, 0))
        assertEquals("今は夜のじゅうはちじ。外の天気は見えない。", PersonaPrompts.buildContext(18, 0))
        assertEquals("今は午後のじゅうごじじゅういっぷん。外の天気は見えない。", PersonaPrompts.buildContext(15, 11))
    }

    @Test
    fun contextNeverContainsAsciiDigits() {
        // 情境会进 prompt，也会被模型学去念；日语侧不能有阿拉伯数字（G2P 会丢掉）。
        for (hour in 0..23) {
            for (minute in intArrayOf(0, 1, 4, 11, 15, 20, 30, 44, 59)) {
                val ctx = PersonaPrompts.buildContext(hour, minute)
                assertFalse("hour=$hour minute=$minute ctx=$ctx", TtsText.hasAsciiDigit(ctx))
            }
        }
    }
}
