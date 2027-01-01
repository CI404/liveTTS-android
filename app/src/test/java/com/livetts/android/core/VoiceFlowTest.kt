package com.livetts.android.core

import com.livetts.android.FakeContext
import com.livetts.android.live2d.Live2DRenderSettings
import com.livetts.android.tts.AudioOut
import com.livetts.android.tts.G2P
import com.livetts.android.tts.TtsConfig
import com.livetts.android.tts.TtsText
import com.livetts.android.tts.VitsMeta
import com.livetts.android.tts.VoiceCapability
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Locale

/**
 * RC03 DS-05 语音与角色表现回归（纯 JVM，不依赖 Android 运行时）。
 *
 * 覆盖：
 *  - B3 朗读文本选择：`TurnMood.speechTextForVoice` + `VoiceCapability`（本机 Android TTS 只
 *    移植了日语 kana G2P；zh 卡读不出中文 → 必须退回日语台词才能"真实出声"）；
 *  - `G2P` 用真实 HK416 符号表 + 最小词典复现「日语可读 / 纯中文只剩标点 → 不得合成噪音」；
 *  - `G2P.isSpeakable` 的标点守卫（"？？" 不算可读，`ん？` 这类语气词仍算）；
 *  - `AudioOut.cancel()`：未开播 / 取消后播放立即返回 0（切卡 / 打断用的协作式取消）；
 *  - `SpeechInput` 错误文案（弱网 / 连接中断 / 权限拒绝 / 离线语言包）、候选 tag、偏好读写；
 *  - 帧率设置保留 30/45/60/90/120/无上限（0）；
 *  - B2 情绪时序的正确调用顺序：整轮朗读结束才 onAudioEnd，final 晚于第一段仍可渐入。
 */
class VoiceFlowTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // 内置 HK416 的 symbols（assets-link/vits/meta.json，52 项，顺序一致）。
    private val hk416Symbols = listOf(
        "_", ",", ".", "!", "?", "-", "~", "…",
        "A", "E", "I", "N", "O", "Q", "U",
        "a", "b", "d", "e", "f", "g", "h", "i", "j", "k", "l", "m", "n", "o", "p",
        "r", "s", "t", "u", "v", "w", "y", "z",
        "ʃ", "ʧ", "ʦ", "ɯ", "ɹ", "ə", "ɥ", "⁼", "ʰ", "`", "→", "↓", "↑", " ",
    )

    private val kanaJson = """
        [
          {"kana":"こ","phonemes":["k","o"]},
          {"kana":"ん","phonemes":["N"]},
          {"kana":"に","phonemes":["n","i"]},
          {"kana":"ち","phonemes":["ch","i"]},
          {"kana":"は","phonemes":["h","a"]},
          {"kana":"や","phonemes":["y","a"]},
          {"kana":"っ","phonemes":["cl"]},
          {"kana":"て","phonemes":["t","e"]},
          {"kana":"み","phonemes":["m","i"]},
          {"kana":"る","phonemes":["r","u"]}
        ]
    """.trimIndent()

    private val accentJson = """
        {"entries":[{"w":"覚えてる","p":"oboeteru"}]}
    """.trimIndent()

    private fun metaJson(g2p: String) = """
        {
          "engine":"vits-mobile/v1",
          "name":"test",
          "sample_rate":22050,
          "hop_length":256,
          "add_blank":true,
          "n_speakers":1,
          "symbols":["_",",",".","!","?","-","~","…","A","E","I","N","O","Q","U",
            "a","b","d","e","f","g","h","i","j","k","l","m","n","o","p","r","s","t","u",
            "v","w","y","z","ʃ","ʧ","ʦ","ɯ","ɹ","ə","ɥ","⁼","ʰ","`","→","↓","↑"," "],
          "g2p_type":"$g2p",
          "accent_dict":"tts/accent_dict.json",
          "kana_table":"tts/kana_phoneme.json",
          "model_text2dur":"text2dur.ms",
          "model_mel2wav":"mel2wav.ms",
          "duration_mode":"builtin"
        }
    """.trimIndent()

    private fun vitsMeta(g2p: String) = VitsMeta(
        name = "test",
        sampleRate = TtsConfig.SAMPLE_RATE,
        hopLength = TtsConfig.HOP_LENGTH,
        addBlank = true,
        nSpeakers = 1,
        symbols = hk416Symbols,
        g2pType = g2p,
        accentDict = "tts/accent_dict.json",
        kanaTable = "tts/kana_phoneme.json",
        modelText2Dur = "text2dur.ms",
        modelMel2Wav = "mel2wav.ms",
        modelEncp = null,
        modelDp = null,
        durationMode = "builtin",
    )

    private fun voiceDir(g2p: String, withDicts: Boolean = true): File {
        val dir = tmp.newFolder()
        File(dir, "meta.json").writeText(metaJson(g2p), Charsets.UTF_8)
        if (withDicts) {
            val tts = File(dir, "tts").apply { mkdirs() }
            File(tts, "kana_phoneme.json").writeText(kanaJson, Charsets.UTF_8)
            File(tts, "accent_dict.json").writeText(accentJson, Charsets.UTF_8)
        }
        return dir
    }

    private fun g2pFor(dir: File): G2P {
        val g2p = G2P(hk416Symbols, true)
        g2p.loadCard(dir, vitsMeta("ja-kana-dict"))
        return g2p
    }

    private fun isSpeechSymbol(id: Int): Boolean {
        val s = hk416Symbols.getOrNull(id) ?: return false
        return s != "_" && s != " " && s !in setOf(",", ".", "!", "?", "-", "~", "…", "→", "↓", "↑")
    }

    // ------------------------------------------------------------------ B3

    @Test fun speechTextForVoiceFallsBackToJapaneseWhenChineseVoiceUnavailable() {
        val zh = "「喝水」还记得吗？要不要现在处理一下？"
        val ja = "「喝水」、覚えてる？今やってみる？"
        // 旧函数语义保持兼容（V3AuditFixTest.speechTextFollowsCardLanguage 依赖它）
        assertEquals(zh, TurnMood.speechTextFor("zh", zh, ja))
        assertEquals(ja, TurnMood.speechTextFor("ja", zh, ja))
        // 本机中文声线不可用 → zh 卡也读日语台词，才能真实出声
        assertEquals(ja, TurnMood.speechTextForVoice("zh", zh, ja, zhVoiceUsable = false))
        assertEquals(ja, TurnMood.speechTextForVoice("ZH", zh, ja, zhVoiceUsable = false))
        // 中文声线可用（未来移植后）→ 读中文
        assertEquals(zh, TurnMood.speechTextForVoice("zh", zh, ja, zhVoiceUsable = true))
        // 内置 / ja 卡 → 日语台词
        assertEquals(ja, TurnMood.speechTextForVoice("ja", zh, ja, zhVoiceUsable = false))
        assertEquals(ja, TurnMood.speechTextForVoice(null, zh, ja, zhVoiceUsable = false))
        // 没有日语台词又读不了中文 → 空串（跳过朗读；绝不把读不出的中文送进合成链）
        assertEquals("", TurnMood.speechTextForVoice("zh", zh, "", zhVoiceUsable = false))
        assertEquals("", TurnMood.speechTextForVoice("ja", zh, "", zhVoiceUsable = true))
        // 中文为空 → 退回日语；中文声线可用且中文非空 → 中文
        assertEquals(ja, TurnMood.speechTextForVoice("zh", "  ", ja, zhVoiceUsable = true))
        assertEquals(zh, TurnMood.speechTextForVoice("zh", zh, "", zhVoiceUsable = true))
    }

    @Test fun voiceCapabilityMatchesAndroidTtsPort() {
        // 内置声线：日语可读；中文不可读（只移植了日语 kana G2P）
        assertEquals(VoiceCapability.G2P_JA_KANA, VoiceCapability.g2pType(null))
        assertTrue(VoiceCapability.supportsLanguage(null, "ja"))
        assertTrue(VoiceCapability.supportsLanguage(null, null))
        assertFalse(VoiceCapability.supportsLanguage(null, "zh"))
        assertTrue(VoiceCapability.cardVoiceUsable(null))

        // 日语卡：卡内声线可用；zh 不可读
        val jaCard = voiceDir(VoiceCapability.G2P_JA_KANA)
        assertEquals(VoiceCapability.G2P_JA_KANA, VoiceCapability.g2pType(jaCard))
        assertTrue(VoiceCapability.cardVoiceUsable(jaCard))
        assertTrue(VoiceCapability.supportsLanguage(jaCard, "ja"))
        assertFalse(VoiceCapability.supportsLanguage(jaCard, "zh"))

        // zh 卡（zh_voice_test 形态：g2p_type=zh-pinyin-dict、没有 tts 词典、占位模型）
        val zhCard = voiceDir(VoiceCapability.G2P_ZH_PINYIN, withDicts = false)
        assertEquals(VoiceCapability.G2P_ZH_PINYIN, VoiceCapability.g2pType(zhCard))
        assertFalse("zh-pinyin-dict 未移植 → 卡内声线不可用", VoiceCapability.cardVoiceUsable(zhCard))
        assertFalse("本机读不出中文 → zh 卡也不能选中文朗读", VoiceCapability.supportsLanguage(zhCard, "zh"))
        assertTrue("卡内声线不可用会回退内置 HK416 日语声线", VoiceCapability.supportsLanguage(zhCard, "ja"))

        // 缺 meta.json / 坏 JSON：不可用，但日语仍有内置回退
        val missing = tmp.newFolder()
        assertNull(VoiceCapability.g2pType(missing))
        assertFalse(VoiceCapability.cardVoiceUsable(missing))
        assertFalse(VoiceCapability.supportsLanguage(missing, "zh"))
        assertTrue(VoiceCapability.supportsLanguage(missing, "ja"))
        val broken = tmp.newFolder()
        File(broken, "meta.json").writeText("{not json", Charsets.UTF_8)
        assertNull(VoiceCapability.g2pType(broken))
        assertFalse(VoiceCapability.cardVoiceUsable(broken))
    }

    @Test fun japaneseFollowUpSpeaksButChineseTextHasNoSpeakablePhonemes() {
        val dir = voiceDir(VoiceCapability.G2P_JA_KANA)
        val g2p = g2pFor(dir)

        // 日语跟进台词：假名 + 词典词 → 可读
        val ja = g2p.textToIds("「任务」、覚えてる？今やってみる？")
        assertTrue("日语台词应可读，实际 phonemes='${ja.phonemes}'", g2p.isSpeakable(ja.ids))
        assertTrue("词典词应命中：${ja.phonemes}", ja.phonemes.contains("oboeteru"))
        assertTrue("促音应转成 Q：${ja.phonemes}", ja.phonemes.contains("Q"))
        assertTrue(ja.ids.size >= 10)

        // 纯中文跟进文本（RC02/RC03 现状 zh = "「标题」还记得吗？要不要现在处理一下？"）：
        // 汉字全部不在日语词典 → 被 G2P 丢弃，只剩两个问号
        val zh = g2p.textToIds("「任务」还记得吗？要不要现在处理一下？")
        assertEquals("纯中文只应剩标点音素：'${zh.phonemes}'", "??", zh.phonemes)
        assertEquals("除标点外不得有任何可读音素", 0, zh.ids.count { isSpeechSymbol(it) })
        assertFalse(
            "只剩标点不得判为可读（否则会进模型合成约 0.17s 噪音）",
            g2p.isSpeakable(zh.ids),
        )

        // 只有标点的输入同样不可读；合法语气词「ん？」仍可读（1 音素 + 1 标点）
        assertFalse(g2p.isSpeakable(g2p.textToIds("？").ids))
        assertFalse(g2p.isSpeakable(g2p.textToIds("？？").ids))
        assertFalse(g2p.isSpeakable(g2p.textToIds("   ").ids))
        assertTrue("ん？ 是产品内置长按语气词，必须仍可合成", g2p.isSpeakable(g2p.textToIds("ん？").ids))
        assertTrue(g2p.isSpeakable(g2p.textToIds("こんにちは？").ids))
    }

    @Test fun longFollowUpTextSplitsIntoSegments() {
        val longZh = "「每天晚上八点记得吃药并且早点休息不要再熬夜了记得多喝温水」还记得吗？要不要现在处理一下？"
        assertTrue("长标题跟进文本应超过单段阈值", longZh.length > TtsConfig.MAX_TEXT_CHARS)
        val segments = TtsText.split(longZh)
        assertTrue("应切成多段，实际 ${segments.size}: $segments", segments.size >= 2)
        assertEquals(longZh, segments.joinToString(""))
        assertTrue(segments.all { it.length <= TtsConfig.MAX_TEXT_CHARS * 2 })
        // 短文本（≤40 字）Voice.speak 整段合成，不走 TtsText.split（即使里面有多个句子）
        val shortJa = "「喝水」、覚えてる？今やってみる？"
        assertTrue(shortJa.length <= TtsConfig.MAX_TEXT_CHARS)
    }

    // ------------------------------------------------------------------ AudioOut

    @Test fun audioOutCancelSkipsPlaybackAndConvertsPcm16() {
        val out = AudioOut()
        // 取消后：不触碰 AudioTrack，直接返回 0（JVM 上若走 ensureTrack 会因 android 桩抛错）
        out.cancel()
        assertEquals(0L, out.playBlockingPcm16(shortArrayOf(1, 2, 3)))
        assertEquals(0L, out.playBlocking(floatArrayOf(0.1f, -0.1f)))
        // 空 PCM 永远返回 0
        val fresh = AudioOut()
        assertEquals(0L, fresh.playBlocking(FloatArray(0)))
        fresh.cancel()
        // PCM 浮点 → 16bit：clip 到 ±1，round(x*32767)
        val pcm = fresh.toPcm16(floatArrayOf(0f, 1f, -1f, 2f, -2f, 0.5f))
        assertArrayEquals(shortArrayOf(0, 32767, -32767, 32767, -32767, 16384), pcm)
    }

    // ------------------------------------------------------------------ SpeechInput

    @Test fun speechInputErrorMessagesCoverWeakNetworkAndPermission() {
        // 错误码常量与 Android SpeechRecognizer 一致（编译期常量，不加载 Android 类）
        val permission = 9
        val noMatch = 7
        val network = 2
        val networkTimeout = 1
        val serverDisconnected = 11
        val tooMany = 10
        val langNotSupported = 12
        val langUnavailable = 13

        assertEquals("需要麦克风权限", SpeechInput.humanError(permission))
        assertEquals("没听清，再说一次？", SpeechInput.humanError(noMatch))
        assertTrue(SpeechInput.humanErrorFor("cloud", network).contains("在线识别需要网络"))
        assertTrue(SpeechInput.humanErrorFor("cloud", networkTimeout).contains("在线识别需要网络"))
        assertTrue(SpeechInput.humanErrorFor("cloud", serverDisconnected).contains("连接中断"))
        assertTrue(SpeechInput.humanErrorFor("cloud", serverDisconnected).contains("检查网络"))
        assertTrue(SpeechInput.humanErrorFor("cloud", tooMany).contains("频繁"))
        assertTrue(SpeechInput.humanErrorFor("cloud", langNotSupported).contains("在线识别不支持该语言"))
        assertTrue(SpeechInput.humanErrorFor("cloud", langUnavailable).contains("在线识别不支持该语言"))
        // 端侧路径不能提示"联网"（离线承诺），语言包问题要如实说
        assertTrue(SpeechInput.humanErrorFor("onDevice", langUnavailable).contains("离线语音包"))
        assertEquals("端侧识别不可用", SpeechInput.humanError(network))
        assertTrue(SpeechInput.humanError(serverDisconnected).contains("连接中断"))
        assertTrue(SpeechInput.humanError(tooMany).contains("频繁"))
    }

    @Test fun speechInputCandidateTagsAndPreferencesRoundTrip() {
        // 候选 tag：中文先 cmn-Hans-CN，再 zh-CN / cmn-Hant-TW；日语 ja-JP / ja
        assertEquals(
            listOf("cmn-Hans-CN", "zh-CN", "cmn-Hant-TW"),
            SpeechInput.buildCandidateTags(Locale.SIMPLIFIED_CHINESE),
        )
        assertEquals(listOf("ja-JP", "ja"), SpeechInput.buildCandidateTags(Locale.JAPANESE))

        val ctx = FakeContext(tmp.newFolder("ctx"))
        // 纯 JVM 下 android.util.Log 是桩（not mocked）：setter 先写盘再打日志，这里吞掉日志异常
        fun quiet(block: () -> Unit) {
            try {
                block()
            } catch (e: RuntimeException) {
                if (!e.message.orEmpty().contains("not mocked")) throw e
            }
        }
        // 默认：中文、离线优先（不联网）、未同意在线、未标记不可用
        assertEquals("zh", SpeechInput.languageMode(ctx))
        assertEquals(Locale.SIMPLIFIED_CHINESE, SpeechInput.preferredLocale(ctx))
        assertFalse(SpeechInput.offlineOnly(ctx))
        assertFalse(SpeechInput.allowOnline(ctx))
        assertFalse(SpeechInput.markedUnusable(ctx))

        quiet { SpeechInput.setLanguageMode(ctx, "ja") }
        assertEquals("ja", SpeechInput.languageMode(ctx))
        assertEquals(Locale.JAPANESE, SpeechInput.preferredLocale(ctx))
        quiet { SpeechInput.setLanguageMode(ctx, "auto") }
        // 还没探测过 → 中文优先
        assertEquals(Locale.SIMPLIFIED_CHINESE, SpeechInput.preferredLocale(ctx))

        quiet { SpeechInput.setAllowOnline(ctx, true) }
        assertTrue(SpeechInput.allowOnline(ctx))
        quiet { SpeechInput.setOfflineOnly(ctx, true) }
        assertTrue(SpeechInput.offlineOnly(ctx))

        quiet { SpeechInput.markUnusable(ctx) }
        assertTrue(SpeechInput.markedUnusable(ctx))
        quiet { SpeechInput.clearUnusable(ctx) }
        assertFalse(SpeechInput.markedUnusable(ctx))
    }

    // ------------------------------------------------------------------ B2 时序

    private class FakeScheduler {
        var now = 0L
        private val queue = mutableListOf<Pair<Long, Runnable>>()
        fun schedule(task: Runnable, delay: Long) { queue += (now + delay) to task }
        fun cancel(task: Runnable) { queue.removeAll { it.second === task } }
        fun advance(ms: Long) {
            val target = now + ms
            while (true) {
                val next = queue.filter { it.first <= target }.minByOrNull { it.first } ?: break
                queue.remove(next)
                now = next.first
                next.second.run()
            }
            now = target
        }
        fun pending(): Int = queue.size
    }

    /**
     * 正确的调用顺序（ConversationController.Voice 必须这样调）：
     * onAudio 只在真正开始播放前；onAudioEnd 只在**整轮**朗读结束（submit/sayProactive 的
     * finally → turnMood.finishTurn）时；中间段/中间句结束不调 onAudioEnd。
     *
     * 这样 LLM 的 final 情绪即使晚于第一段音频结束才到，也能在下一段音频播放时正常渐入，
     * 不会像旧实现那样被当作"迟到情绪"丢弃或提前 600ms 恢复 neutral。
     */
    @Test fun moodStaysAlignedWhenFinalArrivesAfterFirstSegmentAndEndIsTurnScoped() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        val motions = mutableListOf<String>()
        val c = TurnMoodController(
            { s.now }, s::schedule, s::cancel, emitted::add, motions::add, initialEnabled = true,
        )
        val token = c.beginTurn()
        // 第一段开始播（onAudio），播完（不调 onAudioEnd）
        c.onAudio(token)
        s.advance(1_500)
        assertTrue("final 未到不得切表情", emitted.isEmpty())
        // LLM 整轮结束 → final 情绪到达（晚于第一段音频结束）
        c.onFinalMood(token, "happy", "TapBody")
        s.advance(TurnMood.FADE_IN_MS + 20)
        assertEquals(listOf("happy"), emitted)
        assertEquals(listOf("TapBody"), motions)
        // 第二段开始播：仍是同一轮，不得提前恢复 neutral
        c.onAudio(token)
        s.advance(2_000)
        assertEquals("后段仍在播时不得恢复 neutral", listOf("happy"), emitted)
        // 整轮朗读真正结束（turnMood.finishTurn → onAudioEnd）→ 600ms 后恢复 neutral
        c.onAudioEnd(token)
        s.advance(TurnMood.FADE_OUT_MS - 1)
        assertEquals(listOf("happy"), emitted)
        s.advance(1)
        assertEquals(listOf("happy", "neutral"), emitted)
        assertEquals(0, s.pending())
    }

    @Test fun moodTurnEndedWithNoAudioNeverAppliesAndCleansUp() {
        val s = FakeScheduler()
        val emitted = mutableListOf<String>()
        val c = TurnMoodController({ s.now }, s::schedule, s::cancel, emitted::add, initialEnabled = true)
        val token = c.beginTurn()
        c.onFinalMood(token, "sad")
        c.finishTurn(token) // TTS 失败 / 静音兜底：整轮结束但从未出声
        s.advance(10_000)
        assertTrue("没有音频不得切表情", emitted.isEmpty())
        assertEquals(0, s.pending())
    }

    // ------------------------------------------------------------------ 帧率

    /**
     * RC04 修复：生成回复期间不再强制降到 20fps，默认始终跟随「动画流畅度」设置
     * （包括无上限）。只有用户显式选择“生成期间暂停动画”才会 PAUSED；
     * 说话期间 speaking 优先恢复 IDLE，保证口型/动作继续动。
     */
    @Test fun renderModeNeverCapsFpsDuringGenerationByDefault() {
        fun mode(
            pausedByUi: Boolean = false,
            speaking: Boolean = false,
            generating: Boolean = false,
            renderPauseEnabled: Boolean = true,
            keepAnimating: Boolean = true,
        ) = renderModeFor(pausedByUi, speaking, generating, renderPauseEnabled, keepAnimating)

        // 生成开始、还没出声：跟随设置（IDLE），不额外限制帧率
        assertEquals(RenderMode.IDLE, mode(generating = true))
        // 首句真正开播（speaking=true）：仍跟随设置（IDLE）
        assertEquals(RenderMode.IDLE, mode(speaking = true, generating = true))
        // 一句播完但仍在 decode：仍跟随设置（IDLE），不回 20fps
        assertEquals(RenderMode.IDLE, mode(speaking = false, generating = true))
        // 整轮结束：IDLE
        assertEquals(RenderMode.IDLE, mode())
        // 仅说话（greet / sayProactive / 语气词，未生成）：IDLE
        assertEquals(RenderMode.IDLE, mode(speaking = true))
        // 只有显式选择“生成期间暂停动画”才暂停；调试开关仍可关闭暂停
        assertEquals(RenderMode.PAUSED, mode(generating = true, keepAnimating = false))
        assertEquals(RenderMode.IDLE, mode(generating = true, keepAnimating = false, speaking = true))
        assertEquals(RenderMode.IDLE, mode(generating = true, keepAnimating = false, renderPauseEnabled = false))
        assertEquals(RenderMode.IDLE, mode(generating = true, renderPauseEnabled = false))
        // 非角色页 / 后台：永远暂停（即使正在说话/生成）
        assertEquals(RenderMode.PAUSED, mode(pausedByUi = true, speaking = true, generating = true))
    }

    @Test fun fpsChoicesPreserveAllModesIncludingUnlimited() {
        assertEquals(
            listOf(30, 45, 60, 90, 120, Live2DRenderSettings.UNLIMITED),
            Live2DRenderSettings.CHOICES.map { it.first },
        )
        assertEquals(0, Live2DRenderSettings.UNLIMITED)
        assertEquals(0, Live2DRenderSettings.normalize(0))
        assertEquals(0, Live2DRenderSettings.normalize(-1))
        assertEquals(15, Live2DRenderSettings.normalize(1))
        assertEquals(30, Live2DRenderSettings.normalize(30))
        assertEquals(45, Live2DRenderSettings.normalize(45))
        assertEquals(60, Live2DRenderSettings.normalize(60))
        assertEquals(90, Live2DRenderSettings.normalize(90))
        assertEquals(120, Live2DRenderSettings.normalize(120))
        assertEquals(240, Live2DRenderSettings.normalize(999))

        val ctx = FakeContext(tmp.newFolder("fps"))
        Live2DRenderSettings.set(ctx, 90)
        assertEquals(90, Live2DRenderSettings.fps)
        Live2DRenderSettings.set(ctx, Live2DRenderSettings.UNLIMITED)
        assertEquals(0, Live2DRenderSettings.fps)
        assertEquals(0, Live2DRenderSettings.load(ctx))
        Live2DRenderSettings.set(ctx, 120)
        assertEquals(120, Live2DRenderSettings.load(ctx))
        // 重新读盘保留 120
        assertEquals(120, Live2DRenderSettings.fps)
    }
}
