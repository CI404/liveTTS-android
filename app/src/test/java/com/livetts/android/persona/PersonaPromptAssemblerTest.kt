package com.livetts.android.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PersonaPromptAssembler] 单测：对应 ConversationController.systemPromptFor 的三条路径
 * （override / 卡人格 / 内置默认）：生效人格正文必须进入最终 system prompt，且 /no_think 去重/追加语义不变。
 */
class PersonaPromptAssemblerTest {

    private val formatRules = "【形式】必ず1行だけ\n"
    private val weatherLead = "外の天気は見えない。\n"
    private val defaultBody = "あなたは親切で簡潔な会話相手。"

    private fun build(persona: String?, stripNoThink: Boolean = false): String =
        PersonaPromptAssembler.buildSystem(
            effectivePersona = persona,
            stripNoThink = stripNoThink,
            formatRules = formatRules,
            weatherLead = weatherLead,
            defaultBody = defaultBody,
            noThinkToken = PersonaPrompts.NO_THINK,
            extraFewshotAction = "<action>",
            extraFewshotZhInput = "<zh_input>",
        )

    @Test
    fun overrideOrCardPersonaIsUsedVerbatimInSystemPrompt() {
        val override = "あなたはツンデレの猫娘。語尾は「にゃ」。\n/no_think"
        val prompt = build(override)
        assertTrue("生效人格正文必须进入 system", prompt.contains(override))
        assertTrue(prompt.startsWith(formatRules + weatherLead + override + "\n"))
        assertTrue(prompt.endsWith(PersonaPrompts.fewshotTurns(override) + "<action><zh_input>"))
        assertFalse("有卡/override 时不能混入内置默认正文", prompt.contains(defaultBody))
        // 已是旧卡人格/override 时带 /no_think：不重复追加
        assertEquals(1, Regex(Regex.escape(PersonaPrompts.NO_THINK)).findAll(prompt).count())
    }

    @Test
    fun personaWithoutNoThinkGetsTokenAppendedOnce() {
        val override = "あなたは元気な案内役。"
        val prompt = build(override)
        assertTrue(prompt.contains(override + "\n" + PersonaPrompts.NO_THINK + "\n"))
        assertEquals(1, Regex(Regex.escape(PersonaPrompts.NO_THINK)).findAll(prompt).count())
    }

    @Test
    fun overrideTakesPriorityThroughEffectivePersonaArgument() {
        // ConversationController.setCardPersona() 收到的就是 PersonaOverrides.resolveForController() 的 text；
        // 这里模拟「卡人格 + override」场景下最终交给 assembler 的只能是 override。
        val cardPersona = "カードの人格。"
        val override = "ユーザーが書いた人格。\n/no_think"
        val resolved = com.livetts.android.core.persona.PersonaOverrides.resolveForController(override, cardPersona)
        assertEquals(com.livetts.android.core.persona.PersonaOrigin.OVERRIDE, resolved.origin)
        val prompt = build(resolved.text)
        assertTrue(prompt.contains(override))
        assertFalse("卡人格被 override 覆盖后不能出现在 system 正文里", prompt.contains(cardPersona))
    }

    @Test
    fun stripNoThinkModesRemoveTrailingTokenFromPersonaAndDoNotAppend() {
        val override = "あなたは静かな観察者。\n/no_think"
        val prompt = build(override, stripNoThink = true)
        assertTrue(prompt.startsWith(formatRules + weatherLead + "あなたは静かな観察者。\n"))
        assertEquals("strip 模式不应出现 /no_think", 0, Regex(Regex.escape(PersonaPrompts.NO_THINK)).findAll(prompt).count())
        assertFalse(prompt.contains("あなたは静かな観察者。\n/no_think"))
    }

    @Test
    fun blankOrNullPersonaFallsBackToBuiltinNeutralDefault() {
        val prompt = build(null)
        assertTrue(prompt.startsWith(formatRules + weatherLead + defaultBody + "\n" + PersonaPrompts.NO_THINK))
        assertTrue(prompt.endsWith(PersonaPrompts.fewshotTurns(PersonaPrompts.DEFAULT_PROMPT) + "<action><zh_input>"))
        assertEquals(prompt, build("   "))
        val stripped = build(null, stripNoThink = true)
        assertFalse(stripped.contains(PersonaPrompts.NO_THINK))
    }

    @Test
    fun neutralPersonaBodyIsTheSharedTextOfDefaultAndPrefillThenOverride() {
        // 人格编辑页的默认预填 = 本地默认分支实际使用的人设正文 = DEFAULT_PROMPT 的第一行
        assertEquals("あなたは親切で簡潔な会話相手。", PersonaPrompts.NEUTRAL_PERSONA_BODY)
        assertEquals(PersonaPrompts.NEUTRAL_PERSONA_BODY, PersonaPrompts.DEFAULT_PROMPT.lineSequence().first())

        val localDefault = PersonaPromptAssembler.buildSystem(
            effectivePersona = null,
            stripNoThink = false,
            formatRules = formatRules,
            weatherLead = weatherLead,
            defaultBody = PersonaPrompts.NEUTRAL_PERSONA_BODY,
            noThinkToken = PersonaPrompts.NO_THINK,
            extraFewshotAction = "<action>",
            extraFewshotZhInput = "<zh_input>",
        )
        assertTrue("默认分支实际输出必须包含预填正文", localDefault.contains(PersonaPrompts.NEUTRAL_PERSONA_BODY))

        // 原样保存预填正文为 override（走 card/override 分支）后，该文本仍原样进入最终 system prompt
        val saved = build(PersonaPrompts.NEUTRAL_PERSONA_BODY)
        assertTrue(
            saved.startsWith(
                formatRules + weatherLead + PersonaPrompts.NEUTRAL_PERSONA_BODY + "\n" +
                    PersonaPrompts.NO_THINK + "\n",
            ),
        )
        // 且保存默认正文不会把参考模板里的格式句写进人格正文
        assertFalse(saved.contains("右は漢字、動作描写禁止"))
        assertFalse(localDefault.contains("右は漢字、動作描写禁止"))
    }
}
