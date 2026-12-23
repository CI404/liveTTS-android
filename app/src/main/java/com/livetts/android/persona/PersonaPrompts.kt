package com.livetts.android.persona

/**
 * 人格层的 prompt 文本：system / few-shot / 每轮 user / 情境。
 *
 * 规格：docs/assets/PERSONA_PORT.md（下称 PORT）§1（system prompt）、§2（few-shot 与
 * ChatML）、§10（情境注入）。只读参考：`entry/src/main/ets/services/PersonaEngine.ets`
 * 的 `DEFAULT_PROMPT:143-145`、`FEWSHOT_*:152/176/177`、`buildFewshot:185-189`、
 * `buildPrompt:318-338`。
 *
 * ---------------------------------------------------------------------------
 * 为什么这个文件里没有 ChatML 拼装（这是最容易搞错的一处）
 * ---------------------------------------------------------------------------
 * Android 侧 ChatML 由 JNI 拼（`native/llama_jni.cpp` 的 `BuildSystemPart` /
 * `BuildUserPart` / `BuildPrompt`），它只接受 system + user 两段：
 *
 * ```
 * <|im_start|>system\n{system}<|im_end|>\n
 * <|im_start|>user\n{user}<|im_end|>\n
 * <|im_start|>assistant\n<think>\n\n</think>\n\n
 * ```
 *
 * 鸿蒙侧是五段（PORT §2.4）：system、few-shot 的 user、few-shot 的 assistant、
 * 本轮 user、assistant 引导。少一段模型就会掉出训练分布（实测复读示例、或语气退化）。
 *
 * 所以 **few-shot 那一轮必须塞进 system 或 user 的字符串内容里**（JNI 只做拼接，
 * 且 tokenize 用的是 `add_special=true, parse_special=true`，字符串里的
 * `<|im_end|>` / `<|im_start|>` 会被当成真正的控制 token，不会被当成普通文本）。
 *
 * 两条路都能拼出与鸿蒙 `buildPrompt` **逐字节相同**的 prompt（PersonaPromptsTest 里有断言）：
 *
 * | 放法 | API | 是否进 A9 的 warm 快照 |
 * |---|---|---|
 * | 进 system 槽（**默认，推荐**） | [buildSystem] + [buildUser] | **进**（快照缓存的就是 `BuildSystemPart(system)`） |
 * | 进 user 槽（备选） | [buildSystem]`(withFewshot=false)` + [buildUserWithFewshot] | 不进，每轮重新 prefill 那 ~30 token |
 *
 * 为什么默认选 system 槽：PORT §2.5 / `PersonaEngine.buildWarmPrefix:97-104` 的快照
 * 本来就把「system + few-shot 三段」一起缓存。A9 的快照边界是 `BuildSystemPart`，
 * 把 few-shot 放 system 槽之后它自动落在快照里，第二轮起不再重算；放 user 槽则每轮
 * 多 prefill 约 30 token（真机 ~80 ms/token，约 +2.4 s/轮）。
 *
 * ⚠ PORT §2.4 第 1 条「few-shot 不能塞进 system」说的是**把示例当人设正文写进 system**
 * （小模型会把示例当成要复读的内容）。这里 system 槽里放的是**完整的 ChatML 多轮结构**，
 * 产出的 token 序列与鸿蒙完全一致，模型无法区分二者，所以不违反那条约束。
 *
 * ---------------------------------------------------------------------------
 * 已知偏差（详见 docs/persona/A11-NOTES.md）
 * ---------------------------------------------------------------------------
 * 1. `FEWSHOT_HK416` 里的「遅」用 U+9045（正字）。PORT §2.1 记录鸿蒙侧原文是错字
 *    「遄」U+9044，但 2026-12-12 复核工作副本
 *    （`PersonaEngine.ets:177`，U+3075 U+3093 U+3001 **U+9045** U+3044 U+308F）
 *    已经是正确的「遅」——鸿蒙侧自己修好了。这里同样是 U+9045，
 *    与 PORT 的「用正字」要求一致，也与当前鸿蒙源码一致。
 * 2. `BILINGUAL_RULE` 在 PORT 里是**空字符串的死代码**（§13 表 #3）。2026-12-12 复核当前
 *    鸿蒙工作副本，这个常量已被整段删除（`grep BILINGUAL_RULE` 全仓 0 命中）。
 *    这里保留成 `""` 只为「别去这个常量里找格式约束」：格式约束在 [DEFAULT_PROMPT]
 *    与卡内 `persona.txt` 里。**它必须一直是空的。**
 */
object PersonaPrompts {

    /** ChatML 起止 token（JNI 侧负责它们的位置，这里只在 few-shot 片段里原样出现）。 */
    private const val IM_START = "<|im_start|>"
    private const val IM_END = "<|im_end|>"

    /**
     * 输入结束的格式锚点（PORT §2.4 第 3、5 条）。
     *
     * 它同时出现在 system prompt 末尾和 user 消息末尾，**两处都要**，且 user 侧紧贴
     * 用户文本、中间没有空格（`userText + '/no_think'`）。
     *
     * 注意它不是「关掉 thinking 的开关」：Qwen3.5 取消了 `/no_think` 软开关，真正关掉
     * thinking 的是 JNI 拼进去的空 think 块。删掉 `/no_think` 输出会崩成 `||| !`。
     */
    const val NO_THINK: String = "/no_think"

    /**
     * 内置默认人格（PORT §1.1，逐字）。三行，**第 3 行没有结尾换行**。
     *
     * 长度是实测调出来的：prefill 的时间与 prompt 长度成正比（约 17~39 ms/token），
     * 这段每多 10 token 就多 170~390 ms。
     */
    const val DEFAULT_PROMPT: String = "あなたはHK416。ツンデレ。\n" +
        "「日本語|||簡体字中国語」の1行のみ。右は漢字、動作描写禁止。\n" +
        "/no_think"

    /**
     * few-shot 的用户侧（PORT §2.1，逐字）。
     *
     * 只放一轮：实测 3 条 few-shot 会让小模型输出空内容（`ja="|||"`）或只剩标点。
     */
    const val FEWSHOT_USER: String = "おはよう"

    /**
     * 卡片人格用的中性示例（PORT §2.1，逐字）：只展示双语格式，不带角色语气。
     *
     * 为什么必须中性：切到「元气偶像」卡却给傲娇示例时，人格与示例冲突，
     * 模型会**直接复读示例**（实测 output 就是原文 `ふん、遅いわ。`）。
     */
    const val FEWSHOT_NEUTRAL: String = "おはよう。|||早上好。"

    /**
     * 内置默认人格（HK416）用的傲娇示例（PORT §2.1，逐字）。
     *
     * 字面复核（2026-12-12，逐码点）：
     * U+3075 U+3093 U+3001 **U+9045** U+3044 U+308F U+3002 U+007C U+007C U+007C
     * U+54FC U+FF0C U+6162 U+6B7B U+4E86 U+3002
     *
     * 「遅」= U+9045（正字）。鸿蒙旧版是错字「遄」U+9044，当前工作副本已修正，
     * 这里与修正后的源码一致，**不是笔误**。
     */
    const val FEWSHOT_HK416: String = "ふん、遅いわ。|||哼，慢死了。"

    /**
     * 双语输出要求（PORT §13 表 #3 记录的历史常量）。
     *
     * 鸿蒙侧原文是空字符串且全代码无引用（死代码），当前工作副本已删除。
     * 这里保留空值只为对照旧日志/旧文档，**不要往里写任何文本**：
     * 真格式约束在 [DEFAULT_PROMPT] 与卡内 `persona.txt`。
     */
    const val BILINGUAL_RULE: String = ""

    /**
     * 固定日语句：模型不知道天气，如实说看不见（PORT §10.2）。
     *
     * 不查、不承诺、也不让模型编 —— 只要情境里不说这句，用户一句「今天好热」
     * 模型就会自己编一个天气接下去。
     */
    const val WEATHER_UNKNOWN: String = "外の天気は見えない。"

    /**
     * 长按（摸头）的 user 消息（PORT §2.4 末段，逐字）。
     *
     * 注意括号是**全角** `（）`，与 [buildUser] 里情境行的**半角** `()` 不同；
     * 长按路径**不注入情境**（省 ~8 token）。
     */
    const val TAP_HEAD_USER: String = "（頭を撫でられた）"

    /** 长按（戳肩）的 user 消息（PORT §2.4 末段，逐字）。同样全角括号。 */
    const val TAP_SHOULDER_USER: String = "（肩をつつかれた）"

    /**
     * 按人格选 few-shot 的 assistant 回复（PORT §2.2，逐字移植
     * `PersonaEngine.buildFewshot:185-189`）。
     *
     * 判据是**字符串全等**（不是「包含 HK416」）：只要卡里带了 `persona.txt`（哪怕内容
     * 就是 DEFAULT_PROMPT 的复制），判据也会走中性分支 —— 这是鸿蒙侧的原行为，
     * 移植时不要"顺手"改成宽松匹配（会影响模型语气，且与旧日志对不上）。
     */
    fun buildFewshot(system: String): String =
        if (system == DEFAULT_PROMPT) FEWSHOT_HK416 else FEWSHOT_NEUTRAL

    /**
     * few-shot 那两轮、接在 system 文本末尾的 ChatML 片段。
     *
     * 返回（`{fewshot}` = [buildFewshot] 的结果）：
     * ```
     * <|im_end|>\n<|im_start|>user\nおはよう<|im_end|>\n<|im_start|>assistant\n{fewshot}
     * ```
     * 它后面还要跟 JNI 自动补的 `<|im_end|>\n<|im_start|>user\n`，合起来才是一条完整的
     * few-shot 问答。单独暴露出来是为了**字节对齐可测**（见 PersonaPromptsTest），
     * 不要绕过 [buildSystem] 直接拼。
     */
    fun fewshotTurns(system: String): String = buildString {
        append(IM_END).append('\n')
        append(IM_START).append("user\n")
        append(FEWSHOT_USER)
        append(IM_END).append('\n')
        append(IM_START).append("assistant\n")
        append(buildFewshot(system))
    }

    /**
     * 交给 `LlamaNative.generate(system, user)` 的 **system** 文本。
     *
     * @param system 人格（[DEFAULT_PROMPT] 或卡内 `persona.txt` 全文）。
     * @param withFewshot 是否把 few-shot 两轮接在 system 末尾。默认 `true`：
     *   这样它落在 A9 的 warm 快照里（快照边界是 `BuildSystemPart(system)`），
     *   第二轮起 few-shot 不再重新 prefill。设成 `false` 时必须改用
     *   [buildUserWithFewshot]，否则模型看到的 prompt 少一轮示例（语气会退化，
     *   实测退化成 `え？`）。
     *
     * 拼出来的 system 文本里含 ChatML 控制 token，这是**有意**的：
     * `parse_special=true` 会把它们当成真 token，产出的序列与鸿蒙一致。
     */
    fun buildSystem(system: String = DEFAULT_PROMPT, withFewshot: Boolean = true): String =
        if (withFewshot) system + fewshotTurns(system) else system

    /**
     * 本轮 user 消息里、紧贴用户输入之前的动态前缀（对齐鸿蒙
     * `PersonaEngine.buildUserPrefix(context, memoryBlock, historyBlock)`）。
     *
     * 顺序固定：情境 → 关于用户的记忆 → 最近的对话；空段整段省略，全空返回空串
     * （此时 [buildUser] 与旧版逐字节一致）。每段各占一行并以 `\n` 结尾，所以：
     *
     * ```
     * (今は午後。)\n关于用户的记忆：\n- 用户喜欢猫\n最近的对话（仅作参考）：\n用户：你好 → 她：你好呀\n
     * ```
     *
     * 为什么这些动态内容全部放 user 而不放 system：system + few-shot 是 Android
     * warm KV 快照的边界（`LlamaNative` 按 system 指纹缓存），放进 system 会让每轮
     * 都重建快照；放 user 前缀则只多 prefill 这一小段。记忆段 ≤150 字、历史段 ≤90 字，
     * 合计估算 ≤300 token（见 `MemoryPrompt`），不会挤爆 2048 上下文。
     */
    fun buildUserPrefix(context: String = "", memoryBlock: String = "", historyBlock: String = ""): String =
        buildString {
            if (context.isNotEmpty()) {
                append('(').append(context).append(')').append('\n')
            }
            if (memoryBlock.isNotEmpty()) {
                append(memoryBlock).append('\n')
            }
            if (historyBlock.isNotEmpty()) {
                append(historyBlock).append('\n')
            }
        }

    /**
     * 交给 `LlamaNative.generate(system, user)` 的 **user** 文本（JNI 默认路径）。
     *
     * 结构（PORT §2.4 + ASSISTANT_MEMORY §4.2）：`(情境)\n` + 记忆段 + 最近对话段 +
     * 用户文本 + `/no_think`
     *  - 情境（时间/天气）跟着本轮输入走，**不进 system**：system 恒定才能被快照复用，
     *    每轮往 system 里塞时间等于每轮全量重算。
     *  - 括号是**半角** `()`，`context` 自身以 `。` 结尾，所以是 `(今は…見えない。)\n`。
     *  - [memoryBlock] / [historyBlock] 来自 `MemoryStore` / `CardHistory`，空串不注入；
     *    没有记忆和历史时输出与旧版逐字节相同。
     *  - `/no_think` **紧贴**用户文本，中间没有空格。
     */
    fun buildUser(
        userText: String,
        context: String = "",
        memoryBlock: String = "",
        historyBlock: String = "",
    ): String = buildString {
        append(buildUserPrefix(context, memoryBlock, historyBlock))
        append(userText)
        append(NO_THINK)
    }

    /**
     * 备选路径：把 few-shot 放进 **user** 槽时用的 user 文本。
     *
     * 只在 [buildSystem] 传 `withFewshot = false` 时配套使用。与默认路径产出的 ChatML
     * **逐字节相同**（PersonaPromptsTest 断言的正是这一点），区别只是 few-shot 不在
     * warm 快照里 —— 每轮多 prefill 约 30 token。留给接线方在「A9 快照边界变了」
     * 或「确认 system 槽放控制 token 有副作用」时切换，不要两条路同时用。
     */
    fun buildUserWithFewshot(
        userText: String,
        system: String = DEFAULT_PROMPT,
        context: String = "",
        memoryBlock: String = "",
        historyBlock: String = "",
    ): String = buildString {
        append(FEWSHOT_USER)
        append(IM_END).append('\n')
        append(IM_START).append("assistant\n")
        append(buildFewshot(system))
        append(IM_END).append('\n')
        append(IM_START).append("user\n")
        append(buildUser(userText, context, memoryBlock, historyBlock))
    }

    /**
     * 每轮情境（PORT §10.1，逐字移植 `Index.updatePersonaContext`）。
     *
     * 例：15:11 → `今は午後のじゅうごじじゅういっぷん。外の天気は見えない。`
     * 再交给 [buildUser] 后是 `(今は…見えない。)\n{用户输入}`。
     *
     * **日语侧一律假名，绝不含阿拉伯数字**：端侧 G2P 会把数字整段丢掉
     * （实测 `0時11分。` -> 只剩 `.`），症状是"文字对但话说不全"。
     *
     * 偏差：`minute == 0` 时**不念分钟词**（见 [IntentRouter.minutesJa] 的说明）。
     */
    fun buildContext(hour: Int, minute: Int): String {
        val part = when {
            hour < 6 -> "深夜"
            hour < 12 -> "午前"
            hour < 18 -> "午後"
            else -> "夜"
        }
        return "今は${part}の${jaHour(hour)}${IntentRouter.minutesJa(minute)}。" + WEATHER_UNKNOWN
    }
}
