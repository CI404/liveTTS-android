package com.livetts.android.tts

import java.io.File

/**
 * RC03 DS-05：**本机 Android TTS 实际能合成哪些语种**的纯逻辑（无 Android 依赖，JVM 单测可驱动）。
 *
 * 背景（为什么需要它）：
 *  - Android 版只移植了日语 kana G2P（`g2p_type = "ja-kana-dict"`）：`G2P` 用
 *    `accent_dict.json`（日语词 → 音素）+ `kana_phoneme.json`（假名 → 音素）把文本转成音素，
 *    **不在词典里的汉字被直接丢弃**（`G2P.toPhonemes` 的 `isKanji` 分支）。
 *    中文句子送进来 → 音素为空 → `G2P.textToIds` 返回空 ids → `TtsEngine` 产出空 PCM → 无声。
 *  - 卡内中文声线（`g2p_type = "zh-pinyin-dict"`，如 `zh_voice_test`）也没有移植：
 *    `G2P.loadCard` 要读 `tts/kana_phoneme.json` / `tts/accent_dict.json`，中文卡不提供
 *    （卡内 README 写明是占位）；`CardVoice.build` 还要求 `.ms` 模型 > 1 MB 且带 `MSL2` 魔数，
 *    占位模型（1024 B 全零）会失败 → `Voice.fallback()` 回退到内置 HK416 日语声线。
 *  - 所以：**在当前构建里，中文文本不可能真实出声**；能出声的只有内置 HK416 日语声线。
 *
 * 用途：B3 角色主动跟进 / 任何"按语种选朗读文本"的调用方，用 [supportsLanguage] 判断
 * 「这张卡的声线能不能真的读这种语言」，不能读就改读日语台词（气泡仍显示中文），
 * 绝不把读不出的文本送进合成链（那只会得到"文本对了但无声"）。
 *
 * 维护：以后移植了中文 G2P / 中文 VITS 模型，把 `"zh-pinyin-dict"` 加进
 * [IMPLEMENTED_G2P] 并在 `G2P` 里实现对应前端即可，本文件与调用方不用改。
 */
object VoiceCapability {

    /** 内置 HK416 声线 / 日语卡的 G2P 类型（`meta.json.g2p_type`）。 */
    const val G2P_JA_KANA: String = "ja-kana-dict"

    /** 中文拼音前端（卡内 `meta.json.g2p_type`；Android 尚未移植）。 */
    const val G2P_ZH_PINYIN: String = "zh-pinyin-dict"

    /** 内置声线（`voiceDir == null`）的 G2P 类型。 */
    const val BUILTIN_G2P: String = G2P_JA_KANA

    /** 本机 Android 已实现的 G2P 前端。中文专用音素（zh-pinyin-dict）尚未移植。 */
    val IMPLEMENTED_G2P: Set<String> = setOf(G2P_JA_KANA)

    /**
     * 声线目录的 G2P 类型：`voiceDir == null`（内置声线）→ [BUILTIN_G2P]；
     * 卡内声线读 `<voiceDir>/meta.json` 的 `g2p_type`；缺失/坏文件/空字段 → null。
     */
    fun g2pType(voiceDir: File?): String? {
        if (voiceDir == null) return BUILTIN_G2P
        val meta = runCatching {
            VitsMeta.fromJson(File(voiceDir, "meta.json").readText(Charsets.UTF_8))
        }.getOrNull() ?: return null
        return meta.g2pType.trim().ifEmpty { null }
    }

    /**
     * 这张卡的声线能不能**真的合成** [language]。
     *
     * @param voiceDir `CardStore.Card.voice`（含 `meta.json` 的卡内声线目录）；null = 内置声线
     * @param language `manifest.json` 的 `language`（`zh` / `ja` / null=内置按日语）
     *
     * 规则：
     *  - `ja` / null：true —— 内置 HK416 日语声线始终可用；卡内声线不兼容时
     *    `Voice.fallback()` 会自动回退到它（`ensureLocked` 的 catch 分支）。
     *  - `zh`：只有「卡内声线声明 zh-pinyin-dict」**且**该前端在本机已实现时才 true。
     *    当前构建 [IMPLEMENTED_G2P] 不含它 → 恒 false（这是诚实结论，不是保守猜测）。
     *  - 其它语种：false。
     */
    fun supportsLanguage(voiceDir: File?, language: String?): Boolean = when (language?.trim()?.lowercase()) {
        "zh" -> {
            val g2p = g2pType(voiceDir)
            g2p == G2P_ZH_PINYIN && g2p in IMPLEMENTED_G2P
        }
        "ja", null, "" -> true
        else -> false
    }

    /**
     * 卡内声线本身是否被本机 TTS 支持（false = 会回退内置日语声线）。
     * 内置声线（null）恒 true。
     */
    fun cardVoiceUsable(voiceDir: File?): Boolean {
        if (voiceDir == null) return true
        val g2p = g2pType(voiceDir) ?: return false
        return g2p in IMPLEMENTED_G2P
    }
}
