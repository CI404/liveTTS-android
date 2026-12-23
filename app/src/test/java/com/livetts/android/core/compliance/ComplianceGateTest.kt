package com.livetts.android.core.compliance

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 隐私闸门 / 首次引导路由 / 会话兜底 / 常驻 AI 标识文案的纯函数单测。 */
class ComplianceGateTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @After
    fun resetSession() {
        ComplianceSession.agreedInThisProcess = false
        ComplianceSession.onboardingSeenInThisProcess = false
    }

    // ------------------------------------------------------- 根路由

    @Test
    fun notAgreedAlwaysShowsGateEvenIfOnboardingWasSeen() {
        assertEquals(AppRoute.GATE, ComplianceGate.route(false, false, false, false))
        assertEquals(AppRoute.GATE, ComplianceGate.route(false, false, true, false))
        assertEquals(AppRoute.GATE, ComplianceGate.route(false, false, true, true))
        // 1.0 旧同意在磁盘上不算 v2 同意（isAgreedOnDisk 会传 false）
        assertEquals(AppRoute.GATE, ComplianceGate.route(false, false, false, true))
    }

    @Test
    fun agreedButOnboardingUnseenShowsOnboarding() {
        assertEquals(AppRoute.ONBOARDING, ComplianceGate.route(true, false, false, false))
        // 磁盘写失败但本次会话已同意 → 仍按已同意继续（不能停在闸门）
        assertEquals(AppRoute.ONBOARDING, ComplianceGate.route(false, true, false, false))
    }

    @Test
    fun agreedAndOnboardingSeenShowsMain() {
        assertEquals(AppRoute.MAIN, ComplianceGate.route(true, false, true, false))
        assertEquals(AppRoute.MAIN, ComplianceGate.route(false, true, false, true))
        assertEquals(AppRoute.MAIN, ComplianceGate.route(true, false, false, true))
        assertEquals(AppRoute.MAIN, ComplianceGate.route(true, true, true, true))
    }

    // ------------------------------------------------------- 两态

    @Test
    fun declineAndReopenTransitions() {
        assertEquals(GateStage.DECLINED, ComplianceGate.onDecline(GateStage.PROMPT))
        assertEquals(GateStage.DECLINED, ComplianceGate.onDecline(GateStage.DECLINED))
        assertEquals(GateStage.PROMPT, ComplianceGate.onReopen(GateStage.DECLINED))
        assertEquals("未同意隐私政策无法使用本应用。", ComplianceGate.DECLINED_MESSAGE)
        assertEquals("同意并继续", ComplianceGate.AGREE_LABEL)
        assertEquals("暂不同意", ComplianceGate.DECLINE_LABEL)
        assertEquals("退出应用", ComplianceGate.EXIT_LABEL)
        assertEquals("重新阅读隐私提示", ComplianceGate.REOPEN_LABEL)
    }

    @Test
    fun agreeWriteFailureStillContinuesThisSession() {
        // 与鸿蒙语义一致：写盘失败也放行本次（下次冷启动若仍没有标记会再弹）
        assertTrue(ComplianceGate.sessionContinuesAfterAgree(true))
        assertTrue(ComplianceGate.sessionContinuesAfterAgree(false))
    }

    // ------------------------------------------------------- 常驻 AI 标识

    @Test
    fun aiLabelFollowsModeAndActualReplyEngine() {
        // 本地模式：永远“本机模型输出”（不管上一次是什么）
        assertEquals(PrivacyConsent.AI_LABEL, ComplianceGate.aiLabelFor(false, null))
        assertEquals(PrivacyConsent.AI_LABEL, ComplianceGate.aiLabelFor(false, ReplyEngine.LOCAL))
        assertEquals(PrivacyConsent.AI_LABEL, ComplianceGate.aiLabelFor(false, ReplyEngine.CLOUD))
        // 联网模式：尚无回复 → 云端文案（不能等回复后才标）
        assertEquals(PrivacyConsent.AI_LABEL_CLOUD, ComplianceGate.aiLabelFor(true, null))
        // 联网模式 + 云端模型回复 → 云端文案（绝不能写“本机模型输出”）
        assertEquals(PrivacyConsent.AI_LABEL_CLOUD, ComplianceGate.aiLabelFor(true, ReplyEngine.CLOUD))
        // 联网模式 + 最近一次本机产出（回落本地 / 本地直答）→ 本机文案
        assertEquals(PrivacyConsent.AI_LABEL, ComplianceGate.aiLabelFor(true, ReplyEngine.LOCAL))
        // 回落本地后再成功 → 切回本机文案；再次云端成功后切回云端文案
        assertEquals(PrivacyConsent.AI_LABEL, ComplianceGate.aiLabelFor(true, ReplyEngine.LOCAL))
        assertEquals(PrivacyConsent.AI_LABEL_CLOUD, ComplianceGate.aiLabelFor(true, ReplyEngine.CLOUD))
    }

    // ------------------------------------------------------- 会话兜底（写盘失败）

    @Test
    fun sessionFallbackWhenDiskWritesFail() {
        val notADir = tmp.newFile("session-not-a-dir")
        // 未同意：闸门
        assertEquals(AppRoute.GATE, ComplianceSession.route(notADir))
        // 用户点同意：写盘失败（false），但本次会话放行 → 进入首次引导（首次引导尚未看过）
        assertFalse(ComplianceSession.onUserAgreed(notADir))
        assertTrue(ComplianceSession.agreedInThisProcess)
        assertEquals(AppRoute.ONBOARDING, ComplianceSession.route(notADir))
        // 看完首次引导：写盘失败，但本次会话进入主界面（不会死循环反复弹）
        assertFalse(ComplianceSession.onUserFinishedOnboarding(notADir))
        assertTrue(ComplianceSession.onboardingSeenInThisProcess)
        assertEquals(AppRoute.MAIN, ComplianceSession.route(notADir))
    }

    @Test
    fun diskMarkersAreUsedWhenAvailable() {
        val dir = tmp.newFolder("session-ok")
        assertEquals(AppRoute.GATE, ComplianceSession.route(dir))
        assertTrue(ComplianceSession.onUserAgreed(dir))
        assertTrue(PrivacyConsent.isAgreed(dir))
        assertEquals(AppRoute.ONBOARDING, ComplianceSession.route(dir))
        assertTrue(ComplianceSession.onUserFinishedOnboarding(dir))
        assertTrue(PrivacyConsent.isOnboardingSeen(dir))
        assertEquals(AppRoute.MAIN, ComplianceSession.route(dir))
        // 老用户（已有 v2 同意 + 已看过引导）直接进主界面
        ComplianceSession.agreedInThisProcess = false
        ComplianceSession.onboardingSeenInThisProcess = false
        assertEquals(AppRoute.MAIN, ComplianceSession.route(dir))
    }
}
