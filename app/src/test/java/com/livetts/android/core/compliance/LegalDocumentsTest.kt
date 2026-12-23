package com.livetts.android.core.compliance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Android 版法律文本与实现事实 / 鸿蒙差异的口径单测。 */
class LegalDocumentsTest {

    private fun allText(doc: LegalDocument): String =
        doc.title + "\n" + doc.sections.joinToString("\n") { it.title + "\n" + it.body }

    @Test
    fun documentsAreCompleteAndVersioned() {
        for (doc in listOf(LegalDocuments.privacy, LegalDocuments.agreement, LegalDocuments.aiNotice)) {
            assertEquals("v2.0", doc.version)
            assertEquals(LegalDocuments.EFFECTIVE_DATE, doc.updated)
            val minSections = if (doc === LegalDocuments.aiNotice) 3 else 8
            assertTrue("${doc.title} 必须有正文", doc.sections.size >= minSections)
            for (s in doc.sections) {
                assertTrue("空小节标题", s.title.isNotBlank())
                assertTrue("空小节正文: ${s.title}", s.body.isNotBlank())
            }
        }
        // 隐私政策版本 v2.0 对应 POLICY_VERSION "2"
        assertEquals("2", PrivacyConsent.POLICY_VERSION)
        assertEquals("2.0", LegalDocuments.VERSION_NAME)
        assertTrue(allText(LegalDocuments.privacy).contains("v2.0"))
        assertEquals("LiveTTS 隐私政策", LegalDocuments.privacy.title)
        assertEquals("LiveTTS 用户协议", LegalDocuments.agreement.title)
        assertEquals("AI 生成内容说明", LegalDocuments.aiNotice.title)
    }

    @Test
    fun privacyPolicyMatchesAndroidPermissionFacts() {
        val p = allText(LegalDocuments.privacy)
        // Android 清单里真实声明的权限都要如实说明
        for (perm in listOf(
            "INTERNET",
            "ACCESS_NETWORK_STATE",
            "RECORD_AUDIO",
            "POST_NOTIFICATIONS",
            "USE_EXACT_ALARM",
            "RECEIVE_BOOT_COMPLETED",
        )) {
            assertTrue("隐私政策缺少权限说明: $perm", p.contains(perm))
        }
        // 不能再照抄鸿蒙「没有网络权限 / 技术上无法联网」这类对 Android 不成立的句子
        for (bad in listOf(
            "没有网络权限",
            "无法联网",
            "技术上无法联网",
            "不含 `ohos.permission.INTERNET`",
            "ohos.permission",
            "module.json5",
        )) {
            assertFalse("隐私政策残留不实表述: $bad", p.contains(bad))
        }
        // 数据落盘位置 / 可选联网 / 第三方组件 / 删除方式都写到
        for (fact in listOf(
            "privacy_agreed.txt",
            "ai_voice_notice.txt",
            "ai_voice_notice_enabled.txt",
            "onboarding_seen.txt",
            "inference_mode.txt",
            "llm_cloud.json",
            "Android Keystore",
            "AES-256-GCM",
            "llama.cpp",
            "ONNX Runtime",
            "PixiJS",
            "liveTTS-android/issues",
            "com.livetts.android",
            "allowBackup=false",
        )) {
            assertTrue("隐私政策缺少 Android 事实: $fact", p.contains(fact))
        }
        // 可选联网必须说明“用户主动配置并同意后才发送 / 可随时切回本地”
        assertTrue(p.contains("云端对话"))
        assertTrue(p.contains("联网智能") || p.contains("联网工具"))
        assertTrue(p.contains("切回本地模式"))
        assertTrue(p.contains("撤销"))
    }

    @Test
    fun agreementAdaptedForAndroidWithOptionalCloud() {
        val a = allText(LegalDocuments.agreement)
        assertTrue(a.contains("第三方服务与联网功能"))
        assertTrue(a.contains("第三方端点"))
        assertTrue(a.contains("不运营中转服务器"))
        assertTrue(a.contains("切回本地模式"))
        assertTrue(a.contains("AI 生成"))
        assertTrue(a.contains("移除或篡改应用内的 AI 生成内容标识"))
        assertTrue(a.contains("liveTTS-android/issues"))
        assertFalse(a.contains("ohos.permission"))
    }

    @Test
    fun aiNoticeCoversLabelsVoiceNoticeAndLimits() {
        val n = allText(LegalDocuments.aiNotice)
        assertTrue(n.contains(PrivacyConsent.AI_LABEL))
        assertTrue(n.contains(PrivacyConsent.AI_LABEL_CLOUD))
        assertTrue(n.contains(PrivacyConsent.AI_VOICE_TEXT))
        assertTrue(n.contains("これからながれるないようは、エーアイがせいせいしたものです。"))
        assertTrue(n.contains("默认开启"))
        assertTrue(n.contains("不提供 AI 生成内容的导出、分享或下载入口"))
        assertTrue(n.contains("不构成医疗、法律、金融等任何专业建议"))
        // 关于页摘要同样含 AI 标识与语音提示
        val summary = LegalDocuments.aiNoticeSummary()
        assertTrue(summary.contains("AI 生成"))
        assertTrue(summary.contains(PrivacyConsent.AI_VOICE_TEXT))
        assertTrue(summary.contains("首次朗读前"))
    }
}
