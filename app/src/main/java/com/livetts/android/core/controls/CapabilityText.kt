package com.livetts.android.core.controls

/**
 * 「能力总览」页的标题与状态文案（纯函数，供 UI 与单测共用）。
 *
 * 状态字符串只由真实数据源算出来（[com.livetts.android.core.LlmSession.Status]、云端配置、
 * CloudTools 配置、Proactive 配置、ReminderStore、UserControls、PrivacyConsent）——本文件不编造状态。
 * 标题常量同时是 uiautomator 验收时读取的可见文案，改动前先看 docs/CAPABILITIES_AND_PERSONA.md。
 */
object CapabilityText {

    const val TITLE_LOCAL_MODEL = "本地模型对话"
    const val TITLE_CLOUD_LLM = "云端对话"
    const val TITLE_CLOUD_TOOLS = "联网智能工具"
    const val TITLE_VOICE = "语音朗读"
    const val TITLE_VOICE_NOTICE = "首次 AI 语音提示"
    const val TITLE_TOUCH = "触摸互动"
    const val TITLE_PROACTIVE = "主动关怀"
    const val TITLE_REMINDER = "角色提醒"
    const val TITLE_MEMORY = "记忆与日记"
    const val TITLE_RESTORE = "启动时恢复上次页面"
    const val TITLE_AI_LABEL = "AI 生成内容标识"

    // ---------------- 对话与联网 ----------------

    /** [state] 传 `LlmSession.State.name`：NEW / NO_MODEL / LOADING / READY / FAILED。 */
    fun localModelStatus(state: String, modelName: String?, error: String?): String {
        val name = modelName?.trim()?.takeIf { it.isNotEmpty() }
        val err = error?.trim()?.takeIf { it.isNotEmpty() }
        return when (state) {
            "READY" -> "当前：已就绪" + (name?.let { " · $it" } ?: "")
            "LOADING" -> "当前：正在加载" + (name?.let { " · $it" } ?: "…")
            "NO_MODEL" -> "当前：未找到模型（需要 GGUF 文件）"
            "FAILED" -> "当前：加载失败" + (err?.let { " · $it" } ?: "")
            "NEW" -> "当前：尚未检查"
            else -> "当前：状态未知（$state）"
        }
    }

    fun cloudLlmStatus(
        cloudMode: Boolean,
        ready: Boolean,
        configured: Boolean,
        privacyAccepted: Boolean,
    ): String = when {
        !cloudMode -> "当前：本地模式（云端未启用）"
        ready -> "当前：云端模式 · 已就绪"
        !configured -> "当前：云端模式 · 未配置"
        !privacyAccepted -> "当前：云端模式 · 未同意云端隐私说明"
        else -> "当前：云端模式 · 未就绪"
    }

    fun cloudToolsStatus(enabled: Boolean, privacyAccepted: Boolean): String = when {
        enabled && privacyAccepted -> "当前：已开启"
        enabled && !privacyAccepted -> "当前：已关闭（需同意联网工具隐私说明）"
        else -> "当前：已关闭"
    }

    // ---------------- 语音与互动 ----------------

    fun voiceStatus(muted: Boolean): String =
        if (muted) "当前：已静音（不朗读）" else "当前：已开启（朗读）"

    fun voiceNoticeStatus(enabled: Boolean, alreadyPlayed: Boolean): String = when {
        !enabled -> "当前：已关闭（不播放，也不记为已播）"
        alreadyPlayed -> "当前：已开启 · 已经播放过"
        else -> "当前：已开启 · 尚未播放（首次朗读前会播放一次）"
    }

    fun touchStatus(enabled: Boolean): String =
        if (enabled) "当前：已开启" else "当前：已关闭（点角色无任何反应）"

    // ---------------- 关怀与记忆 ----------------

    fun proactiveStatus(greetingEnabled: Boolean, eventEnabled: Boolean): String =
        "当前：主动问候${onOff(greetingEnabled)} · 随机小事件${onOff(eventEnabled)}"

    fun reminderStatus(enabledSlots: Int, pendingOneShots: Int, loadError: Boolean): String =
        if (loadError) {
            "当前：提醒数据读取异常（显示为默认值，请到提醒页查看）"
        } else {
            "当前：已启用 $enabledSlots 个时段提醒 · 待触发的一次性提醒 $pendingOneShots 个"
        }

    // ---------------- 界面与启动 ----------------

    fun restoreStatus(enabled: Boolean): String =
        if (enabled) "当前：已开启（冷启动回到上次停留的页面）" else "当前：已关闭（总是从角色页开始）"

    private fun onOff(on: Boolean): String = if (on) "开启" else "关闭"
}
