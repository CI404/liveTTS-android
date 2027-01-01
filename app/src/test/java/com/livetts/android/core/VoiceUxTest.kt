package com.livetts.android.core

import com.livetts.android.FakeContext
import com.livetts.android.tts.G2P
import com.livetts.android.tts.VitsMeta
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * RC04 DS-18 纯 JVM 回归：
 *  - AI 生成内容标识：常驻文案 / 气泡短标签 / 首次语音提示文案与语种选择；
 *  - 首次朗读提示状态：`ai_voice_notice.txt` 只成功播出后落盘、只播一次、开关默认开、
 *    读/写失败朝「更合规」方向失败（对齐鸿蒙 PrivacyConsent.ets）；
 *  - 气泡 AI 标签注入 JS：幂等（不重复建）、可读样式、安全降级；
 *  - 连续语音打断后重新监听：`VoiceRearm` 的续听/停止/等待/超时/错误阻断判定（对齐鸿蒙 VoiceInputController）；
 *  - 回归护栏：禁止 `LaunchedEffect(draft)` 类写法（RC02 release D8 VerifyError 教训）。
 */
class VoiceUxTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun ctx(): Pair<FakeContext, File> {
        val dir = tmp.newFolder("files")
        return FakeContext(dir) to dir
    }

    // ---------------------------------------------------------------- 文案

    @Test fun aiLabelContainsRequiredWordsAndDisclaimer() {
        val label = AiDisclosure.aiLabel()
        assertEquals(AiDisclosure.AI_LABEL, label)
        assertTrue("常驻标识必须含「AI」", label.contains("AI"))
        assertTrue("常驻标识必须含「生成」", label.contains("生成"))
        assertTrue("必须注明仅供参考", label.contains("仅供参考"))
        assertTrue("应说明由人工智能模型生成", label.contains("人工智能模型生成"))
        // 与鸿蒙 cloud 版文案逐字一致（Android 默认本地、可选云端，用通用表述）
        assertEquals("AI 生成 · 内容由人工智能模型生成，仅供参考", label)
        assertEquals("AI 生成", AiDisclosure.AI_BUBBLE_TAG)
        assertTrue("气泡短标签也必须同时含 AI 与 生成", AiDisclosure.AI_BUBBLE_TAG.contains("AI") && AiDisclosure.AI_BUBBLE_TAG.contains("生成"))
    }

    @Test fun firstVoiceNoticeTextAlignedWithHarmony() {
        assertEquals("以下内容由人工智能生成", AiDisclosure.AI_VOICE_TEXT)
        assertEquals(
            "これからながれるないようは、エーアイがせいせいしたものです。",
            AiDisclosure.AI_VOICE_SPOKEN_JA,
        )
    }

    @Test fun voiceSpokenPicksChineseOnlyForZhVoice() {
        assertEquals(AiDisclosure.AI_VOICE_TEXT, AiDisclosure.voiceSpoken(zhVoiceUsable = true))
        assertEquals(AiDisclosure.AI_VOICE_SPOKEN_JA, AiDisclosure.voiceSpoken(zhVoiceUsable = false))
    }

    @Test fun japaneseNoticeSentenceIsAllKanaNoKanji() {
        val s = AiDisclosure.AI_VOICE_SPOKEN_JA
        assertTrue("含「エーアイ」(AI)", s.contains("エーアイ"))
        assertTrue("含「せいせい」(生成)", s.contains("せいせい"))
        for (ch in s) {
            val ok = ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF' || ch == '、' || ch == '。'
            assertTrue("日语提示句不应含汉字/ASCII（内置日语 G2P 会丢弃汉字）：'$ch'", ok)
        }
    }

    @Test fun japaneseNoticeSentenceIsSpeakableByRealBuiltinG2p() {
        val dir = vitsDir()
        val meta = VitsMeta.fromJson(File(dir, "meta.json").readText(Charsets.UTF_8))
        val g2p = G2P(meta.symbols, meta.addBlank)
        g2p.loadCard(dir, meta)
        val ja = g2p.textToIds(AiDisclosure.AI_VOICE_SPOKEN_JA)
        assertTrue("假名提示句必须能转出音素", ja.ids.isNotEmpty())
        assertTrue("假名提示句必须可读（>=2 个真实音素）", g2p.isSpeakable(ja.ids))
        // 反证：同一内置日语声线读中文原句会丢掉全部汉字 → 不可读，所以日语声线必须用假名句
        val zh = g2p.textToIds(AiDisclosure.AI_VOICE_TEXT)
        assertFalse("内置日语 G2P 读不了中文原句（这正是要假名同义句的原因）", g2p.isSpeakable(zh.ids))
    }

    // ---------------------------------------------------------- 首次提示状态

    @Test fun voiceNoticeDefaultsToEnabledAndNotDone() {
        val (c, _) = ctx()
        assertFalse("全新安装：未播过", AiDisclosure.voiceNoticeDone(c))
        assertTrue("全新安装：开关默认开（合规要求）", AiDisclosure.isVoiceNoticeEnabled(c))
        assertTrue(AiDisclosure.shouldPlayVoiceNotice(done = false, enabled = true))
    }

    @Test fun voiceNoticePlaysOnceAndPersistsAcrossContexts() {
        val (c, dir) = ctx()
        assertTrue(AiDisclosure.markVoiceNoticeDone(c))
        assertEquals("1", File(dir, AiDisclosure.VOICE_NOTICE_FILE).readText(Charsets.UTF_8))
        assertTrue(AiDisclosure.voiceNoticeDone(c))
        assertFalse("已播过不再播", AiDisclosure.shouldPlayVoiceNotice(AiDisclosure.voiceNoticeDone(c), true))
        // 进程重启（新的 Context，同一 filesDir）：仍然只播一次
        val restarted = FakeContext(dir)
        assertTrue(AiDisclosure.voiceNoticeDone(restarted))
        assertFalse(AiDisclosure.shouldPlayVoiceNotice(AiDisclosure.voiceNoticeDone(restarted), true))
    }

    @Test fun voiceNoticeSwitchOffSkipsAndDoesNotMarkDone() {
        val (c, dir) = ctx()
        assertTrue(AiDisclosure.setVoiceNoticeEnabled(c, false))
        assertEquals("off", File(dir, AiDisclosure.VOICE_NOTICE_SWITCH).readText(Charsets.UTF_8))
        assertFalse(AiDisclosure.isVoiceNoticeEnabled(c))
        assertFalse("关掉后不播", AiDisclosure.shouldPlayVoiceNotice(done = false, enabled = false))
        assertFalse("关掉时不写「已播过」标记", AiDisclosure.voiceNoticeDone(c))
        // 重新打开：仍然会播一次
        assertTrue(AiDisclosure.setVoiceNoticeEnabled(c, true))
        assertEquals("on", File(dir, AiDisclosure.VOICE_NOTICE_SWITCH).readText(Charsets.UTF_8))
        assertTrue(AiDisclosure.isVoiceNoticeEnabled(c))
        assertTrue(AiDisclosure.shouldPlayVoiceNotice(AiDisclosure.voiceNoticeDone(c), AiDisclosure.isVoiceNoticeEnabled(c)))
        // 播过之后即使再开关也不会再播
        assertTrue(AiDisclosure.markVoiceNoticeDone(c))
        assertFalse(AiDisclosure.shouldPlayVoiceNotice(AiDisclosure.voiceNoticeDone(c), true))
    }

    @Test fun voiceNoticeSwitchOnlyExplicitOffDisables() {
        val (c, dir) = ctx()
        val f = File(dir, AiDisclosure.VOICE_NOTICE_SWITCH)
        f.writeText("OFF\n", Charsets.UTF_8)
        assertFalse("明确 off（大小写/空白无关）才关", AiDisclosure.isVoiceNoticeEnabled(c))
        for (v in listOf("", "on", "garbage", "true", "1")) {
            f.writeText(v, Charsets.UTF_8)
            assertTrue("除 off 外一律默认开：'$v'", AiDisclosure.isVoiceNoticeEnabled(c))
        }
        f.delete()
        assertTrue("文件缺失 = 开", AiDisclosure.isVoiceNoticeEnabled(c))
    }

    @Test fun voiceNoticeReadFailureFailsCompliant() {
        val (c, dir) = ctx()
        // 让标记文件变成目录 → 读取失败：done=false（宁可再播），enabled=true（默认开）
        File(dir, AiDisclosure.VOICE_NOTICE_FILE).mkdirs()
        File(dir, AiDisclosure.VOICE_NOTICE_SWITCH).mkdirs()
        assertFalse(AiDisclosure.voiceNoticeDone(c))
        assertTrue(AiDisclosure.isVoiceNoticeEnabled(c))
        assertTrue(AiDisclosure.shouldPlayVoiceNotice(AiDisclosure.voiceNoticeDone(c), AiDisclosure.isVoiceNoticeEnabled(c)))
    }

    @Test fun voiceNoticeWriteFailureReturnsFalse() {
        val (c, dir) = ctx()
        File(dir, AiDisclosure.VOICE_NOTICE_FILE).mkdirs()
        File(dir, AiDisclosure.VOICE_NOTICE_SWITCH).mkdirs()
        assertFalse(AiDisclosure.markVoiceNoticeDone(c))
        assertFalse(AiDisclosure.setVoiceNoticeEnabled(c, false))
    }

    @Test fun voiceNoticeCorruptDoneValueIsNotDone() {
        val (c, dir) = ctx()
        val f = File(dir, AiDisclosure.VOICE_NOTICE_FILE)
        for (v in listOf("", "0", "true", "2", "x")) {
            f.writeText(v, Charsets.UTF_8)
            assertFalse("只有 '1' 才算已播过：'$v'", AiDisclosure.voiceNoticeDone(c))
        }
        f.writeText(" 1 \n", Charsets.UTF_8)
        assertTrue(AiDisclosure.voiceNoticeDone(c))
    }

    // ------------------------------------------------------- 气泡 AI 标签 JS

    @Test fun bubbleTagJsIsIdempotentReadableAndSafe() {
        val js = AiDisclosure.bubbleTagJs()
        assertTrue("应写入 AI 生成 文案", js.contains("AI 生成"))
        assertTrue("标签 class 为 bubble-ai", js.contains(".bubble-ai"))
        assertTrue("挂在 #bubble-text 下", js.contains("getElementById('bubble-text')"))
        assertTrue("应先查已有标签再创建（幂等，避免 PMX 重复）", js.indexOf("querySelector('.bubble-ai')") in 0 until js.indexOf("createElement('div')"))
        assertTrue("已有标签时只统一样式并返回 exists", js.contains("return 'exists'"))
        assertTrue("新建后返回 ai-label:added", js.contains("ai-label:added"))
        assertTrue("可读样式：opacity .85 而非 .45", js.contains("opacity:.85"))
        assertTrue("字号 11px（不小于原 10px）", js.contains("font-size:11px"))
        assertTrue("异常安全：try/catch 返回 err:", js.contains("catch(e){return 'err:'+e;}"))
        assertTrue("空气泡安全降级", js.contains("return 'no-bubble'"))
    }

    // ------------------------------------------------------- 连续语音重新监听

    @Test fun replyRearmRequiresContinuousForegroundBlankDraftNotListeningNotBlocked() {
        assertEquals(VoiceRearm.Action.REARM, VoiceRearm.afterReply(true, true, true, false, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterReply(false, true, true, false, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterReply(true, false, true, false, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterReply(true, true, false, false, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterReply(true, true, true, true, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterReply(true, true, true, false, true))
    }

    @Test fun userInterruptRearmsOnlyWhenContinuousForegroundNotListeningNotBlocked() {
        assertEquals(VoiceRearm.Action.REARM, VoiceRearm.afterUserInterrupt(true, true, false, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterUserInterrupt(false, true, false, false))
        assertEquals(VoiceRearm.Action.STOP, VoiceRearm.afterUserInterrupt(true, false, false, false))
        assertEquals("听写中打断/手动停止：结束连续对话不续听", VoiceRearm.Action.STOP, VoiceRearm.afterUserInterrupt(true, true, true, false))
        assertEquals("权限拒绝/识别错误：不自动重试", VoiceRearm.Action.STOP, VoiceRearm.afterUserInterrupt(true, true, false, true))
    }

    @Test fun rearmWaitsWithinLimitAndStopsOnLeave() {
        assertTrue(VoiceRearm.shouldKeepWaiting(true, true, 0))
        assertTrue(VoiceRearm.shouldKeepWaiting(true, true, VoiceRearm.WAIT_LIMIT_MS - 1))
        assertFalse("到上限停止等待", VoiceRearm.shouldKeepWaiting(true, true, VoiceRearm.WAIT_LIMIT_MS))
        assertFalse(VoiceRearm.shouldKeepWaiting(true, true, VoiceRearm.WAIT_LIMIT_MS + 1))
        assertFalse(VoiceRearm.shouldKeepWaiting(false, true, 0))
        assertFalse(VoiceRearm.shouldKeepWaiting(true, false, 0))
    }

    @Test fun canStartListeningRejectsBusyDraftListeningAndErrors() {
        assertTrue(VoiceRearm.canStartListening(true, true, true, false, false, false))
        assertFalse("音频/生成还没释放", VoiceRearm.canStartListening(true, true, true, false, true, false))
        assertFalse("草稿非空", VoiceRearm.canStartListening(true, true, false, false, false, false))
        assertFalse("已在听写", VoiceRearm.canStartListening(true, true, true, true, false, false))
        assertFalse("权限/识别错误", VoiceRearm.canStartListening(true, true, true, false, false, true))
        assertFalse(VoiceRearm.canStartListening(false, true, true, false, false, false))
        assertFalse(VoiceRearm.canStartListening(true, false, true, false, false, false))
    }

    @Test fun stopOnLeaveCoversPageBackgroundAndContinuousOff() {
        assertFalse(VoiceRearm.shouldStopOnLeave(true, true))
        assertTrue(VoiceRearm.shouldStopOnLeave(false, true))
        assertTrue(VoiceRearm.shouldStopOnLeave(true, false))
        assertTrue(VoiceRearm.shouldStopOnLeave(false, false))
    }

    @Test fun timingConstantsAlignedWithHarmonyAndSafeForEcho() {
        assertTrue("续听前静置延迟至少 250ms（鸿蒙 REARM_DELAY_MS）", VoiceRearm.SETTLE_DELAY_MS >= 250L)
        assertTrue("静置延迟不宜过长（<=2s）", VoiceRearm.SETTLE_DELAY_MS <= 2_000L)
        assertEquals("等待上限对齐鸿蒙 300000", 300_000L, VoiceRearm.WAIT_LIMIT_MS)
        assertEquals("单轮录音上限对齐鸿蒙 60s", 60_000L, VoiceRearm.LISTEN_LIMIT_MS)
        assertEquals("复查间隔对齐鸿蒙 600ms", 600L, VoiceRearm.POLL_MS)
    }

    // --------------------------------------------------------------- 护栏

    @Test fun noLaunchedEffectDraftPatternInVoiceUi() {
        val bad = Regex("LaunchedEffect\\s*\\(\\s*draft\\s*\\)")
        for (rel in listOf("CharacterOverlay.kt", "chat/ChatScreen.kt")) {
            val src = mainSrc(rel).readText(Charsets.UTF_8)
            assertFalse("$rel 不得出现 LaunchedEffect(draft)（RC02 release D8 VerifyError 教训）", bad.containsMatchIn(src))
        }
    }

    @Test fun voiceUiWiringGuards() {
        val overlay = mainSrc("CharacterOverlay.kt").readText(Charsets.UTF_8)
        assertTrue("角色页应常驻 AI 标识", overlay.contains("AiDisclosure.AI_LABEL"))
        assertTrue("角色页停止朗读应走 stopReading()", overlay.contains("stopReading()"))
        assertTrue("角色页应使用 VoiceRearm 判定", overlay.contains("VoiceRearm.afterUserInterrupt"))
        assertTrue("切卡应停止续听（轮询 voiceSessionId）", overlay.contains("ConversationController.voiceSessionId()"))
        val chat = mainSrc("chat/ChatScreen.kt").readText(Charsets.UTF_8)
        assertTrue("对话页应常驻 AI 标识", chat.contains("AiDisclosure.AI_LABEL"))
        assertTrue("对话页气泡应带 AI 生成 标注", chat.contains("AiDisclosure.AI_BUBBLE_TAG"))
        val controller = mainSrc("core/ConversationController.kt").readText(Charsets.UTF_8)
        assertTrue("TTS 首次朗读前应播提示", controller.contains("playVoiceNoticeOnce"))
        assertTrue("角色页气泡应注入 AI 标签", controller.contains("AiDisclosure.bubbleTagJs()"))
        assertTrue("切卡应自增 voiceSession", controller.contains("voiceSession.incrementAndGet()"))
    }

    // ------------------------------------------------------------- 路径工具

    private fun mainSrc(rel: String): File {
        val cwd = File("").absoluteFile
        val candidates = listOf(
            File(cwd, "src/main/java/com/livetts/android/$rel"),
            File(cwd, "app/src/main/java/com/livetts/android/$rel"),
        )
        candidates.firstOrNull { it.isFile }?.let { return it }
        var dir: File? = cwd
        while (dir != null) {
            val a = File(dir, "app/src/main/java/com/livetts/android/$rel")
            if (a.isFile) return a
            val b = File(dir, "src/main/java/com/livetts/android/$rel")
            if (b.isFile) return b
            dir = dir.parentFile
        }
        error("main source not found: $rel from ${cwd.absolutePath}")
    }

    private fun vitsDir(): File {
        val cwd = File("").absoluteFile
        fun ok(d: File) = File(d, "meta.json").isFile && File(d, "tts/kana_phoneme.json").isFile
        val candidates = listOf(
            File(cwd, "assets-link/vits"),
            File(cwd, "../assets-link/vits"),
            File(cwd, "build/stagedAssets/vits"),
        )
        candidates.firstOrNull { ok(it) }?.let { return it }
        var dir: File? = cwd
        while (dir != null) {
            for (rel in listOf("assets-link/vits", "app/build/stagedAssets/vits")) {
                val d = File(dir, rel)
                if (ok(d)) return d
            }
            dir = dir.parentFile
        }
        error("vits assets not found from ${cwd.absolutePath}")
    }
}
