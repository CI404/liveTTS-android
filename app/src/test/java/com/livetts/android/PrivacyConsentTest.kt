package com.livetts.android

import com.livetts.android.core.CloudChat
import com.livetts.android.core.SpeechInput
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * DS-13 纯 JVM 回归：隐私同意（版本化）/ 首启状态 / 撤回降级 / 运行方式持久化与状态机。
 *
 * 使用 [FakeContext]（内存 SharedPreferences + 临时 filesDir），不依赖 Android 运行时、不联网、
 * 不触碰 Keystore（CloudChat 只在 `enabled=false` 的空状态下被读取；enableLocal 用注入替身）。
 */
class PrivacyConsentTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var ctx: FakeContext

    @Before fun setUp() {
        CloudChat.resetStateForTests()
        dir = tmp.newFolder("files")
        ctx = FakeContext(dir)
    }

    @After fun tearDown() {
        CloudChat.resetStateForTests()
    }

    // ---------------- 版本化同意 ----------------

    @Test fun policyVersionAlignedWithHarmony() {
        assertEquals("3", PrivacyConsent.POLICY_VERSION)
        assertEquals("privacy_agreed.txt", PrivacyConsent.AGREED_FILE)
        assertEquals("onboarding_seen.txt", PrivacyConsent.ONBOARDING_FILE)
        assertEquals("inference_mode.txt", ModeSettings.MODE_FILE)
    }

    @Test fun consentDefaultsToNotAgreedAndFailsClosed() {
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertEquals("", PrivacyConsent.agreedVersion(ctx))
        assertFalse(PrivacyConsent.needsReconsent(ctx))

        // 空内容 / 垃圾内容都视为未同意（读失败/损坏朝更合规的方向失败）
        File(dir, PrivacyConsent.AGREED_FILE).writeText("")
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertFalse(PrivacyConsent.needsReconsent(ctx))

        File(dir, PrivacyConsent.AGREED_FILE).writeText("garbage\n")
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertTrue(PrivacyConsent.needsReconsent(ctx)) // 有旧内容但不是当前版本 → 需要重新确认
    }

    @Test fun agreePersistsCurrentVersion() {
        assertTrue(PrivacyConsent.agree(ctx))
        assertTrue(PrivacyConsent.isAgreed(ctx))
        assertEquals("3", PrivacyConsent.agreedVersion(ctx))
        assertEquals("3", File(dir, PrivacyConsent.AGREED_FILE).readText().trim())
        assertFalse(PrivacyConsent.needsReconsent(ctx))
        // 「重启」：同一目录的新 Context 仍读到已同意
        assertTrue(PrivacyConsent.isAgreed(FakeContext(dir)))
    }

    @Test fun oldPolicyVersionRequiresReconsent() {
        File(dir, PrivacyConsent.AGREED_FILE).writeText("2")
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertTrue(PrivacyConsent.needsReconsent(ctx))
        assertEquals("2", PrivacyConsent.agreedVersion(ctx))

        // 重新同意后升级为当前版本
        assertTrue(PrivacyConsent.agree(ctx))
        assertTrue(PrivacyConsent.isAgreed(ctx))
        assertFalse(PrivacyConsent.needsReconsent(ctx))
    }

    @Test fun declineRemovesStaleConsentButKeepsOnboarding() {
        PrivacyConsent.markOnboardingDone(ctx)
        File(dir, PrivacyConsent.AGREED_FILE).writeText("2")
        assertTrue(PrivacyConsent.needsReconsent(ctx))

        assertTrue(PrivacyConsent.decline(ctx))
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertFalse(PrivacyConsent.needsReconsent(ctx)) // 拒绝后不再反复强制弹出
        assertTrue("暂不同意不影响已完成引导", PrivacyConsent.isOnboardingDone(ctx))
    }

    @Test fun onboardingSeenPersistsAcrossContexts() {
        assertFalse(PrivacyConsent.isOnboardingDone(ctx))
        assertTrue(PrivacyConsent.markOnboardingDone(ctx))
        assertTrue(PrivacyConsent.isOnboardingDone(ctx))
        assertTrue(PrivacyConsent.isOnboardingDone(FakeContext(dir)))
        // 空文件不算完成
        File(dir, PrivacyConsent.ONBOARDING_FILE).writeText("  \n")
        assertFalse(PrivacyConsent.isOnboardingDone(ctx))
    }

    // ---------------- 撤回降级 ----------------

    @Test fun withdrawClearsConsentDegradesCloudAndOnlineAsr() {
        PrivacyConsent.markOnboardingDone(ctx)
        PrivacyConsent.agree(ctx)
        ModeSettings.writeChoice(ctx, ModeSettings.MODE_CLOUD)
        // 直接写 SpeechInput 的偏好键（其 setter 末尾调用 android.util.Log，纯 JVM 下是未实现的桩）
        ctx.rawPrefs("livetts_asr").edit()
            .putBoolean("asr.offlineOnly", false)
            .putBoolean("asr.allowOnline", true)
            .apply()
        assertFalse(SpeechInput.offlineOnly(ctx))
        assertTrue(SpeechInput.allowOnline(ctx))
        CloudChat.resetStateForTests() // CloudChat.enabled == false（无云端会话）

        val r = PrivacyConsent.withdraw(ctx)
        assertTrue(r.consentCleared)
        assertTrue(r.cloudDisabled)
        assertTrue(r.onlineAsrDisabled)

        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertEquals("", PrivacyConsent.agreedVersion(ctx))
        assertFalse(PrivacyConsent.needsReconsent(ctx))
        assertTrue("撤回同意不影响已完成引导", PrivacyConsent.isOnboardingDone(ctx))
        assertEquals(ModeSettings.MODE_LOCAL, ModeSettings.savedChoice(ctx))
        assertTrue("在线语音识别强制仅离线", SpeechInput.offlineOnly(ctx))
        assertFalse("清除在线识别授权", SpeechInput.allowOnline(ctx))
        assertFalse(CloudChat.enabled)
    }

    @Test fun withdrawWhenNeverAgreedIsSafe() {
        val r = PrivacyConsent.withdraw(ctx)
        assertTrue(r.consentCleared)
        assertTrue(r.cloudDisabled)
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertTrue(SpeechInput.offlineOnly(ctx))
    }

    @Test fun resetForDebugClearsConsentOnboardingAndModeOnly() {
        PrivacyConsent.agree(ctx)
        PrivacyConsent.markOnboardingDone(ctx)
        ModeSettings.writeChoice(ctx, ModeSettings.MODE_CLOUD)
        val keep = File(dir, "cards").apply { mkdirs() }
        File(keep, "keep.txt").writeText("user-data")

        PrivacyConsent.resetForDebug(ctx)
        assertFalse(PrivacyConsent.isAgreed(ctx))
        assertFalse(PrivacyConsent.isOnboardingDone(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))
        assertTrue("调试重置不删除用户数据", File(keep, "keep.txt").isFile)
    }

    // ---------------- 运行方式持久化 / 状态机 ----------------

    @Test fun modeChoiceDefaultsToLocalAndPersists() {
        assertEquals(ModeSettings.MODE_LOCAL, ModeSettings.savedChoice(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))

        assertTrue(ModeSettings.writeChoice(ctx, ModeSettings.MODE_CLOUD))
        assertEquals(ModeSettings.MODE_CLOUD, ModeSettings.savedChoice(ctx))
        assertTrue(ModeSettings.hasChoice(ctx))
        assertEquals("cloud", File(dir, ModeSettings.MODE_FILE).readText().trim())
        assertEquals(ModeSettings.MODE_CLOUD, ModeSettings.savedChoice(FakeContext(dir)))

        assertTrue(ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL))
        assertEquals(ModeSettings.MODE_LOCAL, ModeSettings.savedChoice(ctx))
    }

    @Test fun invalidModeChoiceFallsBackToLocal() {
        assertFalse(ModeSettings.writeChoice(ctx, "hybrid"))
        assertEquals(ModeSettings.MODE_LOCAL, ModeSettings.savedChoice(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))

        File(dir, ModeSettings.MODE_FILE).writeText("CLOUD\n") // 大小写归一
        assertEquals(ModeSettings.MODE_CLOUD, ModeSettings.savedChoice(ctx))
        assertTrue(ModeSettings.hasChoice(ctx))

        File(dir, ModeSettings.MODE_FILE).writeText("??")
        assertEquals(ModeSettings.MODE_LOCAL, ModeSettings.savedChoice(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))

        assertTrue(ModeSettings.clearChoice(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))
    }

    @Test fun deriveModeFromCloudChatFlags() {
        assertEquals(ModeSettings.Mode.LOCAL, ModeSettings.deriveMode(enabled = false, saved = false))
        assertEquals(ModeSettings.Mode.LOCAL, ModeSettings.deriveMode(enabled = false, saved = true))
        assertEquals(ModeSettings.Mode.CLOUD_SAVED, ModeSettings.deriveMode(enabled = true, saved = true))
        assertEquals(ModeSettings.Mode.CLOUD_ONCE, ModeSettings.deriveMode(enabled = true, saved = false))
        assertTrue(ModeSettings.modeLabel(ModeSettings.Mode.CLOUD_ONCE).contains("仅本次"))
        assertTrue(ModeSettings.modeLabel(ModeSettings.Mode.LOCAL).contains("本地"))
        assertTrue(ModeSettings.modeDescription(ModeSettings.Mode.LOCAL).isNotEmpty())
        assertTrue(ModeSettings.modeDescription(ModeSettings.Mode.CLOUD_SAVED).isNotEmpty())
        assertTrue(ModeSettings.modeDescription(ModeSettings.Mode.CLOUD_ONCE).contains("不写盘"))
    }

    @Test fun cloudEnablePlanHonoursPrivacyGate() {
        // 未同意：无论是否已有配置 / 是否已启用，都先拦在隐私门
        assertEquals(ModeSettings.CloudEnablePlan.NEEDS_CONSENT, ModeSettings.planCloudEnable(false, false, emptyList()))
        assertEquals(ModeSettings.CloudEnablePlan.NEEDS_CONSENT, ModeSettings.planCloudEnable(false, false, listOf("p1")))
        assertEquals(ModeSettings.CloudEnablePlan.NEEDS_CONSENT, ModeSettings.planCloudEnable(false, true, listOf("p1")))

        // 已同意
        assertEquals(ModeSettings.CloudEnablePlan.ALREADY_ON, ModeSettings.planCloudEnable(true, true, emptyList()))
        assertEquals(ModeSettings.CloudEnablePlan.NEEDS_CONFIG, ModeSettings.planCloudEnable(true, false, emptyList()))
        assertEquals(ModeSettings.CloudEnablePlan.ACTIVATE, ModeSettings.planCloudEnable(true, false, listOf("p1")))
    }

    @Test fun enableCloudBlocksWithoutConsentOrConfig() {
        // 未同意 → NEEDS_CONSENT（不触碰 CloudChat）
        assertEquals(ModeSettings.ApplyResult.NEEDS_CONSENT, ModeSettings.enableCloud(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))
        assertFalse(CloudChat.enabled)

        // 已同意但没有已保存配置 → NEEDS_CONFIG（不落盘 cloud）
        PrivacyConsent.agree(ctx)
        assertEquals(ModeSettings.ApplyResult.NEEDS_CONFIG, ModeSettings.enableCloud(ctx))
        assertFalse(ModeSettings.hasChoice(ctx))
        assertFalse(CloudChat.enabled)
    }

    @Test fun enableLocalWritesChoiceAndMapsBusy() {
        // 注入替身：不触碰 Android Keystore（FakeContext 没有 noBackupFilesDir）
        var called = false
        val ok = ModeSettings.enableLocal(ctx) { called = true }
        assertEquals(ModeSettings.ApplyResult.OK, ok)
        assertTrue(called)
        assertEquals(ModeSettings.MODE_LOCAL, ModeSettings.savedChoice(ctx))

        // 正在回复/播放时 CloudChat.useLocal 抛 IllegalStateException → BUSY
        val busy = ModeSettings.enableLocal(ctx) { throw IllegalStateException("当前正在回复或播放，请稍后再切换配置") }
        assertEquals(ModeSettings.ApplyResult.BUSY, busy)

        // 其它异常 → FAILED（不崩溃）
        assertEquals(
            ModeSettings.ApplyResult.FAILED,
            ModeSettings.enableLocal(ctx) { throw RuntimeException("keystore unavailable") },
        )
    }

    @Test fun statusReadsConsentAndPreferredChoice() {
        val s0 = ModeSettings.status(ctx)
        assertEquals(ModeSettings.Mode.LOCAL, s0.mode)
        assertFalse(s0.consent)
        assertEquals(ModeSettings.MODE_LOCAL, s0.preferred)
        assertEquals(0, s0.savedProfiles)

        PrivacyConsent.agree(ctx)
        ModeSettings.writeChoice(ctx, ModeSettings.MODE_CLOUD)
        val s1 = ModeSettings.status(ctx)
        assertTrue(s1.consent)
        assertEquals(ModeSettings.MODE_CLOUD, s1.preferred)
        assertEquals("仅选择未启用 → 实际仍是本地", ModeSettings.Mode.LOCAL, s1.mode)
        val summary = ModeSettings.summary(ctx)
        assertTrue(summary.contains("尚未启用"))
        assertTrue(summary.contains("本地模式"))
    }

    @Test fun modeAndConsentFilesLiveInFilesDir() {
        PrivacyConsent.agree(ctx)
        PrivacyConsent.markOnboardingDone(ctx)
        ModeSettings.writeChoice(ctx, ModeSettings.MODE_LOCAL)
        assertEquals("3", File(dir, "privacy_agreed.txt").readText().trim())
        assertEquals("1", File(dir, "onboarding_seen.txt").readText().trim())
        assertEquals("local", File(dir, "inference_mode.txt").readText().trim())
    }
}
