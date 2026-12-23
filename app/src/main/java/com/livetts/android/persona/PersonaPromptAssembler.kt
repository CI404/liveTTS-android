package com.livetts.android.persona

/**
 * 把「当前生效人格」组装进本地 LLM system prompt 的纯函数（从 ConversationController.systemPromptFor 抽出，
 * 供 JVM 单测直接断言 override / 卡人格 / 默认三条路径的最终文本）。
 *
 * 这里只负责「人设正文在 system 里的位置 + `/no_think` 去重」；格式规则、天气固定行、few-shot
 * 仍由调用方传入，逐字节保持原有顺序：
 *
 *   有生效人格（override 或卡内人格，[effectivePersona] 非空）：
 *     formatRules + weatherLead + 人格正文（按模式处理 /no_think） + "\n" + fewshotTurns + extraFewshot...
 *   没有（内置中性默认）：
 *     formatRules + weatherLead + defaultBody + noThinkSuffix + fewshotTurns(DEFAULT_PROMPT) + extraFewshot...
 *
 * 这与改造前 `ConversationController.systemPromptFor` 的分支逐字节一致；default 分支里
 * `fewshotTurns` 的参数不参与输出（[PersonaPrompts.buildFewshot] 恒返回中性示例），保留它只为对齐。
 */
object PersonaPromptAssembler {

    /**
     * @param effectivePersona 当前生效人格（override > 卡内 persona.txt）；null/空白 = 内置中性默认
     * @param stripNoThink true 对应 NoThinkMode.SYSTEM_ONLY / NONE（system 末尾不保留 `/no_think`，并去掉人格尾部已有的）
     * @param noThinkToken 通常为 [PersonaPrompts.NO_THINK]
     */
    fun buildSystem(
        effectivePersona: String?,
        stripNoThink: Boolean,
        formatRules: String,
        weatherLead: String,
        defaultBody: String,
        noThinkToken: String,
        extraFewshotAction: String,
        extraFewshotZhInput: String,
    ): String {
        val persona = effectivePersona?.trim()?.takeIf { it.isNotEmpty() }
        val noThink = if (stripNoThink) "" else "\n$noThinkToken"
        return if (persona != null) {
            val body = if (stripNoThink) persona.removeSuffix(noThinkToken).trimEnd() else persona
            val withNoThink = if (body.contains(noThinkToken)) body else body + noThink
            formatRules + weatherLead + withNoThink + "\n" +
                PersonaPrompts.fewshotTurns(persona) + extraFewshotAction + extraFewshotZhInput
        } else {
            formatRules + weatherLead + defaultBody + noThink +
                PersonaPrompts.fewshotTurns(PersonaPrompts.DEFAULT_PROMPT) + extraFewshotAction + extraFewshotZhInput
        }
    }
}
