package com.livetts.android.core.controls

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [CapabilityText] 单测：能力总览的标题常量（uiautomator 验收文案）与各状态文案的每种真实分支。
 */
class CapabilityTextTest {

    @Test
    fun titlesAreTheExactUserFacingCopy() {
        assertEquals("本地模型对话", CapabilityText.TITLE_LOCAL_MODEL)
        assertEquals("云端对话", CapabilityText.TITLE_CLOUD_LLM)
        assertEquals("联网智能工具", CapabilityText.TITLE_CLOUD_TOOLS)
        assertEquals("语音朗读", CapabilityText.TITLE_VOICE)
        assertEquals("首次 AI 语音提示", CapabilityText.TITLE_VOICE_NOTICE)
        assertEquals("触摸互动", CapabilityText.TITLE_TOUCH)
        assertEquals("主动关怀", CapabilityText.TITLE_PROACTIVE)
        assertEquals("角色提醒", CapabilityText.TITLE_REMINDER)
        assertEquals("记忆与日记", CapabilityText.TITLE_MEMORY)
        assertEquals("启动时恢复上次页面", CapabilityText.TITLE_RESTORE)
        assertEquals("AI 生成内容标识", CapabilityText.TITLE_AI_LABEL)
    }

    @Test
    fun localModelStatusCoversEveryLlmSessionState() {
        assertEquals("当前：尚未检查", CapabilityText.localModelStatus("NEW", null, null))
        assertTrue(CapabilityText.localModelStatus("NO_MODEL", null, null).contains("未找到模型"))
        assertTrue(CapabilityText.localModelStatus("NO_MODEL", null, null).contains("GGUF"))
        assertTrue(CapabilityText.localModelStatus("LOADING", "qwen2b.gguf", null).contains("正在加载"))
        assertTrue(CapabilityText.localModelStatus("LOADING", "qwen2b.gguf", null).contains("qwen2b.gguf"))
        assertTrue(CapabilityText.localModelStatus("LOADING", null, null).contains("正在加载"))
        assertEquals("当前：已就绪 · qwen2b.gguf", CapabilityText.localModelStatus("READY", "qwen2b.gguf", null))
        assertEquals("当前：已就绪", CapabilityText.localModelStatus("READY", null, null))
        assertTrue(CapabilityText.localModelStatus("FAILED", "x", "文件头不对").contains("加载失败"))
        assertTrue(CapabilityText.localModelStatus("FAILED", "x", "文件头不对").contains("文件头不对"))
        assertEquals("当前：状态未知（WEIRD）", CapabilityText.localModelStatus("WEIRD", null, null))
    }

    @Test
    fun cloudLlmStatusDistinguishesLocalCloudReadyUnconfiguredAndNoPrivacy() {
        assertEquals(
            "当前：本地模式（云端未启用）",
            CapabilityText.cloudLlmStatus(cloudMode = false, ready = false, configured = false, privacyAccepted = false),
        )
        // 本地模式下即使云端配置完整也不显示为云端就绪
        assertEquals(
            "当前：本地模式（云端未启用）",
            CapabilityText.cloudLlmStatus(cloudMode = false, ready = true, configured = true, privacyAccepted = true),
        )
        assertEquals(
            "当前：云端模式 · 已就绪",
            CapabilityText.cloudLlmStatus(cloudMode = true, ready = true, configured = true, privacyAccepted = true),
        )
        assertEquals(
            "当前：云端模式 · 未配置",
            CapabilityText.cloudLlmStatus(cloudMode = true, ready = false, configured = false, privacyAccepted = true),
        )
        assertEquals(
            "当前：云端模式 · 未同意云端隐私说明",
            CapabilityText.cloudLlmStatus(cloudMode = true, ready = false, configured = true, privacyAccepted = false),
        )
        assertEquals(
            "当前：云端模式 · 未就绪",
            CapabilityText.cloudLlmStatus(cloudMode = true, ready = false, configured = true, privacyAccepted = true),
        )
    }

    @Test
    fun cloudToolsStatusReflectsRealConfig() {
        assertEquals("当前：已开启", CapabilityText.cloudToolsStatus(enabled = true, privacyAccepted = true))
        assertEquals("当前：已关闭", CapabilityText.cloudToolsStatus(enabled = false, privacyAccepted = false))
        assertEquals("当前：已关闭", CapabilityText.cloudToolsStatus(enabled = false, privacyAccepted = true))
        assertEquals(
            "当前：已关闭（需同意联网工具隐私说明）",
            CapabilityText.cloudToolsStatus(enabled = true, privacyAccepted = false),
        )
    }

    @Test
    fun voiceAndVoiceNoticeStatusReflectRealSwitches() {
        assertEquals("当前：已开启（朗读）", CapabilityText.voiceStatus(muted = false))
        assertEquals("当前：已静音（不朗读）", CapabilityText.voiceStatus(muted = true))

        assertEquals(
            "当前：已开启 · 尚未播放（首次朗读前会播放一次）",
            CapabilityText.voiceNoticeStatus(enabled = true, alreadyPlayed = false),
        )
        assertEquals(
            "当前：已开启 · 已经播放过",
            CapabilityText.voiceNoticeStatus(enabled = true, alreadyPlayed = true),
        )
        assertEquals(
            "当前：已关闭（不播放，也不记为已播）",
            CapabilityText.voiceNoticeStatus(enabled = false, alreadyPlayed = false),
        )
        assertEquals(
            "当前：已关闭（不播放，也不记为已播）",
            CapabilityText.voiceNoticeStatus(enabled = false, alreadyPlayed = true),
        )
    }

    @Test
    fun touchStatusReflectsRealSwitch() {
        assertEquals("当前：已开启", CapabilityText.touchStatus(true))
        assertEquals("当前：已关闭（点角色无任何反应）", CapabilityText.touchStatus(false))
    }

    @Test
    fun proactiveAndReminderStatusComeFromRealCountsAndFlags() {
        assertEquals("当前：主动问候开启 · 随机小事件开启", CapabilityText.proactiveStatus(true, true))
        assertEquals("当前：主动问候关闭 · 随机小事件开启", CapabilityText.proactiveStatus(false, true))
        assertEquals("当前：主动问候开启 · 随机小事件关闭", CapabilityText.proactiveStatus(true, false))
        assertEquals("当前：主动问候关闭 · 随机小事件关闭", CapabilityText.proactiveStatus(false, false))

        assertEquals(
            "当前：已启用 2 个时段提醒 · 待触发的一次性提醒 1 个",
            CapabilityText.reminderStatus(enabledSlots = 2, pendingOneShots = 1, loadError = false),
        )
        assertEquals(
            "当前：已启用 0 个时段提醒 · 待触发的一次性提醒 0 个",
            CapabilityText.reminderStatus(enabledSlots = 0, pendingOneShots = 0, loadError = false),
        )
        assertTrue(CapabilityText.reminderStatus(0, 0, loadError = true).contains("读取异常"))
    }

    @Test
    fun restoreStatusReflectsRealSwitch() {
        assertEquals("当前：已开启（冷启动回到上次停留的页面）", CapabilityText.restoreStatus(true))
        assertEquals("当前：已关闭（总是从角色页开始）", CapabilityText.restoreStatus(false))
    }
}
