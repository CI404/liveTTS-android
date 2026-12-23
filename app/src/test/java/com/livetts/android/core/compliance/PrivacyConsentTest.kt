package com.livetts.android.core.compliance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [PrivacyConsent] 的落盘约定单测：
 * 文件名 / 内容 / 版本全等 / 空文件 / 坏文件 / 写失败 / 开关默认开 / 语音提示语言。
 */
class PrivacyConsentTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ------------------------------------------------------- 常量原文

    @Test
    fun constantsAreByteExactWithHarmony() {
        assertEquals("2", PrivacyConsent.POLICY_VERSION)
        assertEquals("privacy_agreed.txt", PrivacyConsent.AGREED_FILE)
        assertEquals("ai_voice_notice.txt", PrivacyConsent.VOICE_NOTICE_FILE)
        assertEquals("ai_voice_notice_enabled.txt", PrivacyConsent.VOICE_NOTICE_SWITCH)
        assertEquals("onboarding_seen.txt", PrivacyConsent.ONBOARDING_SEEN_FILE)
        assertEquals("AI 生成 · 内容由本机模型输出，仅供参考", PrivacyConsent.AI_LABEL)
        assertEquals("AI 生成 · 内容由人工智能模型生成，仅供参考", PrivacyConsent.AI_LABEL_CLOUD)
        assertEquals("以下内容由人工智能生成", PrivacyConsent.AI_VOICE_TEXT)
        assertEquals(
            "これからながれるないようは、エーアイがせいせいしたものです。",
            PrivacyConsent.AI_VOICE_SPOKEN,
        )
        // 两条常驻标识必须不同，且都同时含「AI」与「生成」
        assertTrue(PrivacyConsent.AI_LABEL != PrivacyConsent.AI_LABEL_CLOUD)
        for (label in listOf(PrivacyConsent.AI_LABEL, PrivacyConsent.AI_LABEL_CLOUD)) {
            assertTrue(label.contains("AI"))
            assertTrue(label.contains("生成"))
        }
    }

    @Test
    fun voiceSpokenLanguageFollowsCardLang() {
        // zh → 中文原句；ja / 空 / 未知 → 日语假名同义句
        assertEquals(PrivacyConsent.AI_VOICE_TEXT, PrivacyConsent.voiceSpokenFor("zh"))
        assertEquals(PrivacyConsent.AI_VOICE_SPOKEN, PrivacyConsent.voiceSpokenFor("ja"))
        assertEquals(PrivacyConsent.AI_VOICE_SPOKEN, PrivacyConsent.voiceSpokenFor(""))
        assertEquals(PrivacyConsent.AI_VOICE_SPOKEN, PrivacyConsent.voiceSpokenFor("other"))
        assertEquals(PrivacyConsent.AI_VOICE_SPOKEN, PrivacyConsent.voiceSpokenFor("ZH"))
        // 假名句里同时有 AI 与「生成」的读音
        assertTrue(PrivacyConsent.AI_VOICE_SPOKEN.contains("エーアイ"))
        assertTrue(PrivacyConsent.AI_VOICE_SPOKEN.contains("せいせい"))
    }

    // ------------------------------------------------------- 隐私同意

    @Test
    fun missingOrEmptyOrBadFileIsNotAgreed() {
        val dir = tmp.newFolder("consent")
        assertFalse("文件不存在 → 未同意", PrivacyConsent.isAgreed(dir))

        val f = File(dir, PrivacyConsent.AGREED_FILE)
        f.writeText("")
        assertFalse("空文件 → 未同意", PrivacyConsent.isAgreed(dir))

        f.writeText("1")
        assertFalse("旧版同意 1 不能沿用", PrivacyConsent.isAgreed(dir))
        f.writeText("3")
        assertFalse("未来/其他版本 → 未同意", PrivacyConsent.isAgreed(dir))
        f.writeText("2.0")
        assertFalse("必须与 POLICY_VERSION 全等", PrivacyConsent.isAgreed(dir))
        f.writeBytes(byteArrayOf(0x32, 0x00, 0xFF.toByte()))
        assertFalse("坏字节文件 → 未同意（fail-closed）", PrivacyConsent.isAgreed(dir))

        // 同名目录：不是普通文件 → 未同意
        f.delete()
        assertTrue(f.mkdir())
        assertFalse(PrivacyConsent.isAgreed(dir))
    }

    @Test
    fun agreedOnlyWhenVersionMatchesAfterTrim() {
        val dir = tmp.newFolder("consent2")
        val f = File(dir, PrivacyConsent.AGREED_FILE)
        f.writeText("2")
        assertTrue(PrivacyConsent.isAgreed(dir))
        f.writeText("2\n")
        assertTrue("与鸿蒙一致：trim 后全等即可", PrivacyConsent.isAgreed(dir))
        f.writeText(" 2 ")
        assertTrue(PrivacyConsent.isAgreed(dir))
    }

    @Test
    fun agreeWritesExactVersionBytesWithoutNewlineAndOverwritesOld() {
        val dir = tmp.newFolder("consent3")
        val f = File(dir, PrivacyConsent.AGREED_FILE)
        f.writeText("1")
        assertTrue(PrivacyConsent.agree(dir))
        assertEquals("2", f.readText(Charsets.UTF_8))
        assertEquals(1L, f.length())
        assertTrue(PrivacyConsent.isAgreed(dir))
    }

    @Test
    fun agreeWriteFailureReturnsFalseAndFailsClosed() {
        // filesDir 实际是一个普通文件：无法在其下创建标记 → 写失败
        val notADir = tmp.newFile("not-a-dir")
        assertFalse(PrivacyConsent.agree(notADir))
        assertFalse("读盘异常 → 未同意", PrivacyConsent.isAgreed(notADir))

        // 不存在的目录不自动创建（与鸿蒙 openSync 不建目录一致）
        val missing = File(tmp.root, "does/not/exist")
        assertFalse(PrivacyConsent.agree(missing))
        assertFalse(PrivacyConsent.isAgreed(missing))
    }

    // ------------------------------------------------------- 首次 AI 语音提示

    @Test
    fun voiceNoticeDoneOnlyWhenContentIsOne() {
        val dir = tmp.newFolder("notice")
        val f = File(dir, PrivacyConsent.VOICE_NOTICE_FILE)
        assertFalse(PrivacyConsent.voiceNoticeDone(dir))
        f.writeText("")
        assertFalse(PrivacyConsent.voiceNoticeDone(dir))
        f.writeText("0")
        assertFalse(PrivacyConsent.voiceNoticeDone(dir))
        f.writeText("true")
        assertFalse(PrivacyConsent.voiceNoticeDone(dir))
        f.writeText("1")
        assertTrue(PrivacyConsent.voiceNoticeDone(dir))
        f.writeText(" 1\n")
        assertTrue(PrivacyConsent.voiceNoticeDone(dir))
        // 目录 / 坏目录 → 未播（宁可重复提示）
        f.delete()
        assertTrue(f.mkdir())
        assertFalse(PrivacyConsent.voiceNoticeDone(dir))
    }

    @Test
    fun markVoiceNoticeDoneWritesExactOneAndReportsFailure() {
        val dir = tmp.newFolder("notice2")
        assertTrue(PrivacyConsent.markVoiceNoticeDone(dir))
        val f = File(dir, PrivacyConsent.VOICE_NOTICE_FILE)
        assertEquals("1", f.readText(Charsets.UTF_8))
        assertEquals(1L, f.length())
        assertTrue(PrivacyConsent.voiceNoticeDone(dir))

        val notADir = tmp.newFile("notice-not-a-dir")
        assertFalse(PrivacyConsent.markVoiceNoticeDone(notADir))
        assertFalse(PrivacyConsent.voiceNoticeDone(notADir))
    }

    @Test
    fun voiceNoticeSwitchDefaultsToOnAndOnlyExplicitOffDisables() {
        val dir = tmp.newFolder("switch")
        val f = File(dir, PrivacyConsent.VOICE_NOTICE_SWITCH)
        assertTrue("文件不存在 = 开", PrivacyConsent.isVoiceNoticeEnabled(dir))
        f.writeText("")
        assertTrue("空文件 = 开", PrivacyConsent.isVoiceNoticeEnabled(dir))
        f.writeText("on")
        assertTrue(PrivacyConsent.isVoiceNoticeEnabled(dir))
        f.writeText("garbage")
        assertTrue("非法内容 = 开（fail-open 朝更合规方向）", PrivacyConsent.isVoiceNoticeEnabled(dir))
        f.writeText("off")
        assertFalse(PrivacyConsent.isVoiceNoticeEnabled(dir))
        f.writeText("OFF\n")
        assertFalse("大小写 / 空白容忍", PrivacyConsent.isVoiceNoticeEnabled(dir))
        // 读盘异常（这里是目录而不是文件）→ 开
        f.delete()
        assertTrue(f.mkdir())
        assertTrue(PrivacyConsent.isVoiceNoticeEnabled(dir))
        // filesDir 是普通文件 → 开
        assertTrue(PrivacyConsent.isVoiceNoticeEnabled(tmp.newFile("switch-not-a-dir")))
    }

    @Test
    fun setVoiceNoticeSwitchWritesExactTokensAndReportsFailure() {
        val dir = tmp.newFolder("switch2")
        val f = File(dir, PrivacyConsent.VOICE_NOTICE_SWITCH)
        assertTrue(PrivacyConsent.setVoiceNoticeEnabled(dir, false))
        assertEquals("off", f.readText(Charsets.UTF_8))
        assertEquals(3L, f.length())
        assertFalse(PrivacyConsent.isVoiceNoticeEnabled(dir))
        assertTrue(PrivacyConsent.setVoiceNoticeEnabled(dir, true))
        assertEquals("on", f.readText(Charsets.UTF_8))
        assertEquals(2L, f.length())
        assertTrue(PrivacyConsent.isVoiceNoticeEnabled(dir))

        val notADir = tmp.newFile("switch-write-fails")
        assertFalse(PrivacyConsent.setVoiceNoticeEnabled(notADir, false))
        assertTrue("写失败不改变默认开", PrivacyConsent.isVoiceNoticeEnabled(notADir))
    }

    @Test
    fun voiceNoticeDecisionMatrix() {
        // 已同意 + 未播过 + 开 → 播；任一不满足 → 不播
        assertTrue(PrivacyConsent.shouldPlayVoiceNotice(agreed = true, noticeDone = false, enabled = true))
        assertFalse(PrivacyConsent.shouldPlayVoiceNotice(agreed = false, noticeDone = false, enabled = true))
        assertFalse(PrivacyConsent.shouldPlayVoiceNotice(agreed = true, noticeDone = true, enabled = true))
        assertFalse(PrivacyConsent.shouldPlayVoiceNotice(agreed = true, noticeDone = false, enabled = false))
        assertFalse(PrivacyConsent.shouldPlayVoiceNotice(agreed = false, noticeDone = true, enabled = false))
    }

    @Test
    fun disabledNoticeLeavesMarkerAbsentSoReEnablingPlaysOnceLater() {
        val dir = tmp.newFolder("switch3")
        assertTrue(PrivacyConsent.setVoiceNoticeEnabled(dir, false))
        // 关闭期间：不播、不写标记
        assertFalse(PrivacyConsent.shouldPlayVoiceNotice(true, PrivacyConsent.voiceNoticeDone(dir), PrivacyConsent.isVoiceNoticeEnabled(dir)))
        assertFalse(PrivacyConsent.voiceNoticeDone(dir))
        // 重新打开：仍未播过 → 下次朗读前补播一次
        assertTrue(PrivacyConsent.setVoiceNoticeEnabled(dir, true))
        assertTrue(PrivacyConsent.shouldPlayVoiceNotice(true, PrivacyConsent.voiceNoticeDone(dir), PrivacyConsent.isVoiceNoticeEnabled(dir)))
        // 真的播完后写标记 → 不再播
        assertTrue(PrivacyConsent.markVoiceNoticeDone(dir))
        assertFalse(PrivacyConsent.shouldPlayVoiceNotice(true, PrivacyConsent.voiceNoticeDone(dir), PrivacyConsent.isVoiceNoticeEnabled(dir)))
    }

    // ------------------------------------------------------- 首次引导标记

    @Test
    fun onboardingSeenIsExistenceOnlyAndReportsWriteFailure() {
        val dir = tmp.newFolder("onboarding")
        assertFalse(PrivacyConsent.isOnboardingSeen(dir))
        assertTrue(PrivacyConsent.markOnboardingSeen(dir))
        assertTrue(PrivacyConsent.isOnboardingSeen(dir))
        // 写成后内容为 "1"，可供排查；已存在时再调用不覆盖、仍返回成功
        assertEquals("1", File(dir, PrivacyConsent.ONBOARDING_SEEN_FILE).readText(Charsets.UTF_8))
        assertTrue(PrivacyConsent.markOnboardingSeen(dir))
        // 只判断文件存在（和鸿蒙 Index.seenOnboarding 一致）
        File(dir, PrivacyConsent.ONBOARDING_SEEN_FILE).writeText("")
        assertTrue(PrivacyConsent.isOnboardingSeen(dir))

        val notADir = tmp.newFile("onboarding-not-a-dir")
        assertFalse(PrivacyConsent.isOnboardingSeen(notADir))
        assertFalse(PrivacyConsent.markOnboardingSeen(notADir))
    }
}
