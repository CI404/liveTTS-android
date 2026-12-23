package com.livetts.android.core.cloud

import android.content.Context
import java.io.File

/** 对话流回调（由 ConversationController 实现：首句即 TTS、收尾气泡/记忆）。 */
interface CloudChatHandlers {
    fun onSentence(sentence: String)
    fun onDone(ja: String, zh: String)
    fun onError(message: String)

    /** 工具调用等阶段的轻量状态文案（如「正在查询工具…」）。 */
    fun onStatus(text: String) {}

    /** 失败且即将回落本地时提示（CLOUD_LLM_FALLBACK_NOTICE）。 */
    fun onFallback(notice: String) {}
}

/** 工具执行结果（与鸿蒙 CloudToolChatResult 同口径）。 */
data class CloudToolChatResult(
    val tool: String,
    val ok: Boolean,
    val zh: String,
    val ja: String,
    val summary: String = "",
    val source: String = "",
    val sourceKind: String = "",
    val providerId: String = "",
    val error: String = "",
    val latencyMs: Long = 0,
    val llmMessages: List<CloudLlmToolMessage> = emptyList(),
)

data class CloudToolLlmContext(
    val tool: String,
    val messages: List<CloudLlmToolMessage>,
    val result: CloudToolChatResult,
)

/** CloudLlmEngine 依赖的工具运行时（生产环境是 CloudTools，测试可注入 fake）。 */
interface CloudToolRuntime {
    /** 联网工具当前是否可用（联网模式 + 隐私同意 + 总开关）。 */
    val enabled: Boolean

    fun isToolEnabled(toolId: String): Boolean

    /** 自动模式下随请求发送 tools 的已启用工具名（顺序无关）。 */
    fun enabledToolNames(): Set<String>

    /** 执行一次 OpenAI tool_call；门控不通过/未知工具返回 null。 */
    fun executeToolCall(toolId: String, argsJson: String): CloudToolChatResult?

    /** 提示词注入模式：对用户文本分类并执行命中的工具，返回 system/tool 事实消息。 */
    fun prepareLlmContext(text: String): CloudToolLlmContext?
}

/** 未接入工具时的空实现（单测/未初始化）。 */
object DisabledCloudTools : CloudToolRuntime {
    override val enabled: Boolean = false
    override fun isToolEnabled(toolId: String): Boolean = false
    override fun enabledToolNames(): Set<String> = emptySet()
    override fun executeToolCall(toolId: String, argsJson: String): CloudToolChatResult? = null
    override fun prepareLlmContext(text: String): CloudToolLlmContext? = null
}

/**
 * 推理方式（对齐 InferenceMode.ets 的用户模式部分；Android 只有一个安装包，没有 flavor 拆分）：
 * 持久化在 `filesDir/inference_mode.txt`，内容 `local` 或 `cloud`，默认/非法 → local。
 * 云端与联网工具都要求当前模式为 cloud；切回 local 后立即不再发任何云端/工具请求。
 */
object InferenceMode {
    const val LOCAL: String = "local"
    const val CLOUD: String = "cloud"
    const val FILE_NAME: String = "inference_mode.txt"

    fun fileOf(filesDir: File): File = File(filesDir, FILE_NAME)

    fun read(filesDir: File): String {
        val text = try {
            val f = fileOf(filesDir)
            if (f.isFile) f.readText(Charsets.UTF_8).trim().lowercase() else ""
        } catch (_: Throwable) {
            ""
        }
        return if (text == CLOUD) CLOUD else LOCAL
    }

    fun write(filesDir: File, mode: String): Boolean {
        val v = if (mode == CLOUD) CLOUD else LOCAL
        return writeAtomicText(fileOf(filesDir), v + "\n")
    }

    fun current(context: Context): String = read(context.filesDir)

    fun isCloud(context: Context): Boolean = current(context) == CLOUD

    fun set(context: Context, mode: String): Boolean = write(context.filesDir, mode)
}
