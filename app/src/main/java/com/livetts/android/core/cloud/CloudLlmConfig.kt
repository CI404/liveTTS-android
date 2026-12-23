package com.livetts.android.core.cloud

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToLong

/**
 * 云端对话配置（对齐 CLOUD_LLM.md §2.1）。
 *
 * 只落盘到 `filesDir/llm_cloud.json`，**不包含 API Key**；Key 只走 [CloudKeyStore]。
 * 坏 JSON / 非法字段逐项回落默认值，不抛异常。
 */
data class CloudLlmConfig(
    val version: Int = 1,
    val baseUrl: String = CLOUD_LLM_DEFAULT_BASE_URL,
    val model: String = "",
    val timeoutMs: Long = CLOUD_LLM_DEFAULT_TIMEOUT_MS,
    val fallbackLocal: Boolean = true,
    val privacyAccepted: Boolean = false,
    val toolMode: String = CLOUD_LLM_DEFAULT_TOOL_MODE,
    val systemPromptOverride: String = "",
) {
    fun toJson(): String = JSONObject().apply {
        put("version", version)
        put("baseUrl", baseUrl)
        put("model", model)
        put("timeoutMs", timeoutMs)
        put("fallbackLocal", fallbackLocal)
        put("privacyAccepted", privacyAccepted)
        put("toolMode", toolMode)
        put("systemPromptOverride", systemPromptOverride)
    }.toString()

    companion object {
        fun default(): CloudLlmConfig = CloudLlmConfig()

        /** 解析配置文件文本：任何异常/坏字段都回落默认值，绝不抛出。 */
        fun parse(text: String): CloudLlmConfig {
            val conf = default()
            if (text.isBlank()) return conf
            val raw = try {
                JSONObject(text)
            } catch (_: Throwable) {
                return conf
            }
            val base = normalizeBaseUrl(raw.opt("baseUrl") as? String ?: "")
            val model = (raw.opt("model") as? String ?: "").trim()
            val timeout = when (val t = raw.opt("timeoutMs")) {
                is Number -> clampCloudTimeout(t.toDouble())
                else -> conf.timeoutMs
            }
            val fallback = raw.opt("fallbackLocal") as? Boolean ?: conf.fallbackLocal
            val privacy = raw.opt("privacyAccepted") == true
            val mode = normalizeToolMode(raw.opt("toolMode") as? String ?: "")
            val overrideRaw = raw.opt("systemPromptOverride") as? String ?: ""
            val overrideText = overrideRaw.trim()
            val override = if (overrideText.isNotEmpty() && overrideText.length <= CLOUD_LLM_MAX_OVERRIDE_LEN) {
                overrideText
            } else {
                ""
            }
            return conf.copy(
                baseUrl = if (base.isNotEmpty()) base else conf.baseUrl,
                model = if (validateCloudModel(model).isEmpty()) model else conf.model,
                timeoutMs = timeout,
                fallbackLocal = fallback,
                privacyAccepted = privacy,
                toolMode = mode,
                systemPromptOverride = override,
            )
        }
    }
}

const val CLOUD_LLM_FILE_NAME: String = "llm_cloud.json"
const val CLOUD_LLM_DEFAULT_BASE_URL: String = "https://api.openai.com/v1"
const val CLOUD_LLM_DEFAULT_TIMEOUT_MS: Long = 30_000L
const val CLOUD_LLM_MIN_TIMEOUT_MS: Long = 5_000L
const val CLOUD_LLM_MAX_TIMEOUT_MS: Long = 120_000L
const val CLOUD_LLM_MAX_KEY_LEN: Int = 4096
const val CLOUD_LLM_MAX_MODEL_LEN: Int = 128
const val CLOUD_LLM_MAX_BASE_URL_LEN: Int = 512
const val CLOUD_LLM_MAX_OVERRIDE_LEN: Int = 8000
const val CLOUD_LLM_DEFAULT_TOOL_MODE: String = "auto"
const val CLOUD_LLM_FALLBACK_NOTICE: String = "云端失败，已切本地"
const val CLOUD_LLM_MAX_TOOL_ROUNDS: Int = 2
const val CLOUD_LLM_MAX_CALLS_PER_ROUND: Int = 6

private val BASE_URL_RE = Regex(
    "^https://[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?" +
        "(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]*[A-Za-z0-9])?)*" +
        "(?::[0-9]{1,5})?(?:/[A-Za-z0-9._~-]+)*$",
)
private val MODEL_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._:/@+-]{0,127}$")
private val API_KEY_RE = Regex("^[\\x21-\\x7E]+$")

/**
 * 规范化 Base URL：只接受 https、无账号/查询串/片段/`..`，去尾部斜杠，≤512 字符。
 * 返回空串表示非法。
 */
fun normalizeBaseUrl(raw: String): String {
    var t = raw.trim()
    if (t.isEmpty() || t.length > CLOUD_LLM_MAX_BASE_URL_LEN) return ""
    while (t.endsWith("/")) t = t.dropLast(1)
    if (!BASE_URL_RE.matches(t)) return ""
    if (t.contains("..")) return ""
    return t
}

/** {baseUrl}/chat/completions（baseUrl 已是完整端点时不重复拼）。非法 baseUrl 返回 ""。 */
fun buildChatCompletionsUrl(baseUrl: String): String {
    val n = normalizeBaseUrl(baseUrl)
    if (n.isEmpty()) return ""
    val suffix = "/chat/completions"
    return if (n.endsWith(suffix)) n else n + suffix
}

/** 模型名校验：空 / 超长 / 非法字符返回错误文案，合法返回 ""。 */
fun validateCloudModel(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return "请填写模型名（Model），例如 gpt-4o-mini"
    if (t.length > CLOUD_LLM_MAX_MODEL_LEN) return "模型名最多 $CLOUD_LLM_MAX_MODEL_LEN 个字符"
    if (!MODEL_RE.matches(t)) return "模型名只能包含字母、数字与 . _ : / @ + -"
    return ""
}

/** API Key 校验：只允许可见 ASCII（禁止空格/换行/控制字符，避免请求头注入）；合法返回 ""。 */
fun validateCloudApiKey(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return "请填写 API Key"
    if (t.length > CLOUD_LLM_MAX_KEY_LEN) return "API Key 过长（最多 $CLOUD_LLM_MAX_KEY_LEN 个字符）"
    if (!API_KEY_RE.matches(t)) return "API Key 含非法字符（不能有空格或换行）"
    return ""
}

/** 超时收敛到 5–120 秒；NaN / 无穷用默认 30 秒。 */
fun clampCloudTimeout(ms: Double): Long {
    if (ms.isNaN() || ms.isInfinite()) return CLOUD_LLM_DEFAULT_TIMEOUT_MS
    val n = ms.roundToLong()
    if (n < CLOUD_LLM_MIN_TIMEOUT_MS) return CLOUD_LLM_MIN_TIMEOUT_MS
    if (n > CLOUD_LLM_MAX_TIMEOUT_MS) return CLOUD_LLM_MAX_TIMEOUT_MS
    return n
}

/** 工具调用模式：auto / prompt / off；非法值回落 auto。 */
fun normalizeToolMode(raw: String?): String {
    val t = (raw ?: "").trim().lowercase()
    return if (t == "auto" || t == "prompt" || t == "off") t else CLOUD_LLM_DEFAULT_TOOL_MODE
}

/** 过滤日志里的敏感文本：去换行、截断 120 字，并把 Key 原文替换为 ***。 */
fun sanitizeCloudError(raw: String, apiKey: String = ""): String {
    var s = raw.replace(Regex("[\\r\\n\\t]+"), " ").replace(Regex("\\s+"), " ").trim()
    if (apiKey.isNotEmpty()) s = s.replace(apiKey, "***")
    if (s.length > 120) s = s.substring(0, 120) + "…"
    return s
}

/** 从校验过的 Base URL 里取 host（仅用于 diag 元数据，不含路径/查询串）。 */
fun cloudHostOf(baseUrl: String): String = try {
    java.net.URI(baseUrl).host ?: ""
} catch (_: Throwable) {
    ""
}

/** `.tmp` + fsync + 原子替换 的写入；失败返回 false，尽量不破坏原文件。 */
internal fun writeAtomicText(target: File, text: String): Boolean {
    val dir = target.parentFile ?: return false
    if (!dir.exists() && !dir.mkdirs()) return false
    val tmp = File(dir, target.name + ".tmp")
    return try {
        FileOutputStream(tmp).use { out ->
            out.write(text.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        val from = tmp.toPath()
        val to = target.toPath()
        try {
            // POSIX rename：替换是原子的；优先 ATOMIC_MOVE（Android 26+ 可用 java.nio.file）。
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING)
        }
        true
    } catch (_: Throwable) {
        tmp.delete()
        false
    }
}

/** `filesDir/llm_cloud.json` 读写（原子写；坏 JSON 降级默认）。 */
class CloudLlmConfigStore(private val file: File) {
    fun load(): CloudLlmConfig {
        val text = try {
            if (file.isFile && file.length() > 0) file.readText(Charsets.UTF_8) else ""
        } catch (_: Throwable) {
            ""
        }
        return CloudLlmConfig.parse(text)
    }

    fun save(config: CloudLlmConfig): Boolean = writeAtomicText(file, config.toJson() + "\n")
}
