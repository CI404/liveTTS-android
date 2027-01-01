package com.livetts.android.tts

import java.io.File

/**
 * RC03 DS-05 / RC04 DS-11：**本机 Android TTS 实际能合成哪些语种**的纯逻辑（无 Android 依赖，JVM 单测可驱动）。
 *
 * 背景（为什么需要它）：
 *  - RC03 时 Android 只移植了日语 kana G2P（`g2p_type = "ja-kana-dict"`）：`G2P` 用
 *    `accent_dict.json`（日语词 → 音素）+ `kana_phoneme.json`（假名 → 音素）把文本转成音素，
 *    不在词典里的汉字被直接丢弃。中文句子送进来 → 音素为空 → 无声。
 *  - RC04 DS-11 起 `G2P` 增加了中文拼音前端（`g2p_type = "zh-pinyin-dict"`）：
 *    `zh_dict.json`（词/单字 → 带调拼音，音节 → [声母, 韵母]）→ 按卡内 `symbols` 输出
 *    「声母 + 韵母+声调」合并 token（如 `n` `i3`）或「韵母 + 声调数字」分开 token；
 *    词典随 APK assets（`vits/tts/zh_dict.json`）打包，卡内 `tts/zh_dict.json` 可选覆盖。
 *  - 但中文**要真出声**还需要卡内 `.ms` 模型能跑：`CardVoice` 走 MindSpore Lite，
 *    只随 APK 打包 `arm64-v8a`（`app/libs/mindspore-lite-2.6.0.aar` 只有 arm64-v8a /
 *    armeabi-v7a 原生库，abiFilters 是 arm64-v8a + x86_64）。x86_64 模拟器上没有
 *    MindSpore 原生库 → `CardVoice.open()` 失败 → `Voice.fallback()` 回退内置 HK416
 *    日语 ONNX 声线 → 中文仍读不出来。占位卡 `zh_voice_test_v3` 的 `.ms` 是 1024 B
 *    全零文件，同样不可用。
 *  - 所以：**中文能合成 = 真实 `.ms` 模型（>1 MB 且带 MSL2 魔数）+ zh G2P 已实现 +
 *    symbols 是拼音声调形态 + 本机 ABI 带 MindSpore 原生库**。任一不满足都返回 false，
 *    调用方（B3 主动跟进等）继续退回日语台词，保证真实出声。
 *
 * 用途：B3 角色主动跟进 / 任何"按语种选朗读文本"的调用方，用 [supportsLanguage] 判断
 * 「这张卡的声线能不能真的读这种语言」，不能读就改读日语台词（气泡仍显示中文），
 * 绝不把读不出的文本送进合成链（那只会得到"文本对了但无声"）。
 */
object VoiceCapability {

    /** 内置 HK416 声线 / 日语卡的 G2P 类型（`meta.json.g2p_type`）。 */
    const val G2P_JA_KANA: String = "ja-kana-dict"

    /** 中文拼音前端（卡内 `meta.json.g2p_type`；RC04 DS-11 已移植）。 */
    const val G2P_ZH_PINYIN: String = "zh-pinyin-dict"

    /** 内置声线（`voiceDir == null`）的 G2P 类型。 */
    const val BUILTIN_G2P: String = G2P_JA_KANA

    /** 本机 Android 已实现的 G2P 前端：日语 kana + 中文拼音词典。 */
    val IMPLEMENTED_G2P: Set<String> = setOf(G2P_JA_KANA, G2P_ZH_PINYIN, "zh-pinyin")

    /** `CardVoice.build` 要求真实 `.ms` 模型 > 1 MB；占位模型（1024 B 全零）远小于此。 */
    const val MIN_MS_MODEL_BYTES: Long = 1024L * 1024L

    // ------------------------------------------------------------ G2P 类型

    /** 中文拼音型 G2P 类型（与鸿蒙 `g2pFallbackLanguage` 同口径：zh* / 含 pinyin）。 */
    fun isZhG2p(g2pType: String?): Boolean {
        val t = g2pType?.trim()?.lowercase() ?: return false
        if (t.isEmpty()) return false
        return t.startsWith("zh") || t.contains("pinyin")
    }

    /** 本机是否实现了该 G2P 前端。zh* / 含 pinyin 的类型都路由到同一套 zh 词典前端。 */
    fun isImplementedG2p(g2pType: String?): Boolean {
        val t = g2pType?.trim()?.lowercase() ?: return false
        if (t in IMPLEMENTED_G2P) return true
        return isZhG2p(t)
    }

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

    // -------------------------------------------- 符号表形态 / 语言路由（对齐鸿蒙 CardLanguage.ets）

    private val ZH_TONE_SYMBOL_RE: Regex = Regex("^[A-Za-z\\u00fc\\u00dc]+[1-5]$")

    /** 日语 Open JTalk 特有音素字符（出现任一字符即判 ja）。 */
    private const val JA_UNIQUE_PHONEMES: String = "\u0283\u02a7\u02a6\u026f\u0279\u0259\u0265\u207c\u02b0"

    /** 日语 Open JTalk 记号（整 token 匹配）。 */
    private val JA_OPENJTALK_TOKENS: Set<String> =
        setOf("cl", "pau", "sil", "N", "Q", "A", "E", "I", "O", "U")

    private fun isKanaCode(c: Int): Boolean =
        (c in 0x3040..0x309F) || (c in 0x30A0..0x30FF) ||
            (c in 0x31F0..0x31FF) || (c in 0xFF66..0xFF9F)

    /** 近似 Python `str.isalpha()` 的「含字母」判定（分母用，与鸿蒙 CardLanguage.isLetterCode 同范围）。 */
    private fun isLetterCode(c: Int): Boolean =
        (c in 0x41..0x5A) || (c in 0x61..0x7A) ||
            c == 0xAA || c == 0xB5 || c == 0xBA ||
            (c in 0xC0..0xD6) || (c in 0xD8..0xF6) || (c in 0xF8..0x2FF) ||
            (c in 0x370..0x3FF) || (c in 0x400..0x52F) ||
            (c in 0x3040..0x30FF) || (c in 0x3400..0x4DBF) ||
            (c in 0x4E00..0x9FFF) || (c in 0xAC00..0xD7AF) ||
            (c in 0xF900..0xFAFF) || (c in 0x20000..0x2FA1F)

    private fun hasAlpha(s: String): Boolean {
        for (ch in s) if (isLetterCode(ch.code)) return true
        return false
    }

    /** 语音符号表形态（只保留判定用字段）。 */
    data class SymbolShape(val toneCount: Int, val letterish: Int, val jaMarkers: Int)

    fun shapeOf(symbols: List<String>): SymbolShape {
        var toneCount = 0
        var letterish = 0
        var jaMarkers = 0
        for (item in symbols) {
            if (item.trim().let { ZH_TONE_SYMBOL_RE.matches(it) }) toneCount++
            if (hasAlpha(item)) letterish++
            var ja = item in JA_OPENJTALK_TOKENS
            if (!ja) {
                for (ch in item) {
                    if (JA_UNIQUE_PHONEMES.indexOf(ch) >= 0 || isKanaCode(ch.code)) {
                        ja = true
                        break
                    }
                }
            }
            if (ja) jaMarkers++
        }
        return SymbolShape(toneCount, letterish, jaMarkers)
    }

    /** 中文拼音型符号表？（先 zh 条件：声调 symbol ≥3，或 ≥1 且占含字母 symbol ≥15%） */
    fun hasPinyinSymbols(symbols: List<String>): Boolean {
        val sh = shapeOf(symbols)
        if (sh.toneCount >= 3) return true
        return sh.toneCount >= 1 && sh.letterish > 0 &&
            sh.toneCount.toDouble() / sh.letterish >= 0.15
    }

    /** 日语 Open JTalk 型符号表？（特有音素字符 / Open JTalk 记号 / 假名任一出现） */
    fun hasKanaIpaSymbols(symbols: List<String>): Boolean = shapeOf(symbols).jaMarkers > 0

    /** `g2p_type` 兜底（仅在 symbols 非空但认不出时用）。 */
    fun g2pFallbackLanguage(g2pType: String?): String {
        val text = g2pType?.trim()?.lowercase() ?: return "other"
        if (text.isEmpty()) return "other"
        if (text.startsWith("zh") || text.contains("pinyin")) return "zh"
        if (text.startsWith("ja") || text.contains("kana") || text.contains("jtalk") ||
            text.contains("open jtalk") || text.contains("open_jtalk") || text.contains("open-jtalk")
        ) return "ja"
        return "other"
    }

    /** 语音语言（symbols 权威；非空 symbols 先 zh 后 ja，都认不出才用 g2p_type 兜底）。 */
    fun voiceLanguage(symbols: List<String>, g2pType: String?): String {
        if (symbols.isEmpty()) return "other"
        if (hasPinyinSymbols(symbols)) return "zh"
        if (hasKanaIpaSymbols(symbols)) return "ja"
        return g2pFallbackLanguage(g2pType)
    }

    /**
     * G2P 路由（与鸿蒙 `CardLanguage.routeFor` 同口径；Android 侧没有 manifest.language 入参，
     * 以语音语言为准）：
     *   zh → 需要拼音声调符号；ja → 不能是拼音符号表且要有日语 Open JTalk 记号；否则 other。
     */
    fun routeFor(g2pType: String?, symbols: List<String>): String {
        val prefer = voiceLanguage(symbols, g2pType)
        if (prefer == "zh") return if (hasPinyinSymbols(symbols)) "zh" else "other"
        if (prefer == "ja") {
            if (hasPinyinSymbols(symbols)) return "other"
            return if (hasKanaIpaSymbols(symbols)) "ja" else "other"
        }
        return "other"
    }

    // ---------------------------------------------------- 真机 zh 声线可用性

    /**
     * 本机 ABI 是否带 MindSpore Lite 原生库。AAR 只含 arm64-v8a / armeabi-v7a，
     * APK 的 abiFilters 是 arm64-v8a + x86_64 → 只有 arm64 真机可跑卡内 `.ms`；
     * x86_64 模拟器上 `CardVoice.open()` 会失败并回退内置日语 ONNX 声线。
     * 读 `os.arch`（纯 JVM 可用）：Android arm64 上是 `aarch64`，桌面 JVM 上是 `amd64`。
     */
    fun nativeMsRuntimeAvailable(): Boolean {
        val arch = System.getProperty("os.arch")?.trim()?.lowercase() ?: return false
        return arch == "aarch64" || arch == "arm64"
    }

    /** 卡内 `.ms` 模型是否真实可用（路径在 voiceDir 内、>1 MB、偏移 4 起是 MSL2 魔数）。 */
    fun hasRealMsModel(voiceDir: File, name: String?): Boolean {
        val relative = name?.trim().orEmpty()
        if (relative.isEmpty()) return false
        val file = File(voiceDir, relative)
        return runCatching {
            if (!file.canonicalPath.startsWith(voiceDir.canonicalPath + File.separator)) return false
            if (!file.isFile || file.length() <= MIN_MS_MODEL_BYTES) return false
            file.inputStream().use { input ->
                val header = ByteArray(8)
                input.read(header) == 8 && String(header, 4, 4, Charsets.US_ASCII) == "MSL2"
            }
        }.getOrDefault(false)
    }

    /**
     * 这张卡的声线能不能**真的用中文合成**。
     *
     * 条件（全部满足才 true）：
     *  1. 卡内有 `meta.json`，`g2p_type` 是已实现的 zh 前端；
     *  2. 本机 ABI 带 MindSpore 原生库（[nativeMsAvailable]，默认 [nativeMsRuntimeAvailable]）；
     *  3. symbols 是拼音声调形态（[hasPinyinSymbols]）——否则 zh G2P 路由为 other；
     *  4. 两段流水线 + 22050/256（与 [TtsEngine.create] 的硬约束一致）；
     *  5. `model_text2dur` / `model_mel2wav` 两个 `.ms` 都真实存在且 >1 MB、带 MSL2 魔数。
     *
     * 占位卡 `zh_voice_test_v3`（1024 B 全零模型）→ false；模拟器（x86_64）→ false；
     * 真机 arm64 + `furina_zh_v3`（28 MB / 92 MB 真实 `.ms`）→ true。
     */
    fun zhVoiceUsable(
        voiceDir: File?,
        nativeMsAvailable: Boolean = nativeMsRuntimeAvailable(),
    ): Boolean {
        if (voiceDir == null) return false
        if (!nativeMsAvailable) return false
        val meta = runCatching {
            VitsMeta.fromJson(File(voiceDir, "meta.json").readText(Charsets.UTF_8))
        }.getOrNull() ?: return false
        if (!isZhG2p(meta.g2pType) || !isImplementedG2p(meta.g2pType)) return false
        if (!hasPinyinSymbols(meta.symbols)) return false
        val pipelineOk = runCatching { meta.pipeline == Pipeline.TWO_STAGE }.getOrDefault(false)
        if (!pipelineOk) return false
        if (meta.sampleRate != TtsConfig.SAMPLE_RATE || meta.hopLength != TtsConfig.HOP_LENGTH) return false
        if (!hasRealMsModel(voiceDir, meta.modelText2Dur)) return false
        if (!hasRealMsModel(voiceDir, meta.modelMel2Wav)) return false
        return true
    }

    /**
     * 这张卡的声线能不能**真的合成** [language]。
     *
     * @param voiceDir `CardStore.Card.voice`（含 `meta.json` 的卡内声线目录）；null = 内置声线
     * @param language `manifest.json` 的 `language`（`zh` / `ja` / null=内置按日语）
     * @param nativeMsAvailable 仅测试注入：本机 ABI 是否带 MindSpore 原生库
     *
     * 规则：
     *  - `ja` / null：true —— 内置 HK416 日语声线始终可用；卡内声线不兼容时
     *    `Voice.fallback()` 会自动回退到它。
     *  - `zh`：只有 [zhVoiceUsable] 为 true（真实 `.ms` + zh G2P + 拼音符号表 + arm64 真机）才 true；
     *    否则 false → 调用方退回日语台词。
     *  - 其它语种：false。
     */
    fun supportsLanguage(
        voiceDir: File?,
        language: String?,
        nativeMsAvailable: Boolean = nativeMsRuntimeAvailable(),
    ): Boolean = when (language?.trim()?.lowercase()) {
        "zh" -> zhVoiceUsable(voiceDir, nativeMsAvailable)
        "ja", null, "" -> true
        else -> false
    }

    /**
     * 卡内声线本身是否被本机 TTS 支持（false = 会回退内置日语声线）。
     * 内置声线（null）恒 true。zh 卡额外要求真实 `.ms` 模型 + arm64 原生库（见 [zhVoiceUsable]）。
     */
    fun cardVoiceUsable(
        voiceDir: File?,
        nativeMsAvailable: Boolean = nativeMsRuntimeAvailable(),
    ): Boolean {
        if (voiceDir == null) return true
        val g2p = g2pType(voiceDir) ?: return false
        if (isZhG2p(g2p)) return zhVoiceUsable(voiceDir, nativeMsAvailable)
        return isImplementedG2p(g2p)
    }
}
