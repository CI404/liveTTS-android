package com.livetts.android.core.cloud

import org.json.JSONArray
import org.json.JSONObject

/**
 * SSE 解析（对齐 CLOUD_LLM.md §4）。
 *
 * - 按空行切事件，兼容 `\r\n` / `\r` / `\n`（跨 chunk 的 `\r\n` 不会被误切成两个事件）；
 * - 多行 `data:` 以 `\n` 拼接；`:` 注释/心跳行忽略；`event:` 字段记录；
 * - `[DONE]`、`event: error`、`{"error":{...}}`、`delta.content`、`delta.tool_calls` 增量；
 * - 非 JSON 心跳数据忽略，不打断流；非流式整包 JSON 由 [parseNonStreamCompletion] 兜底。
 */
data class SseEvent(val event: String, val data: String)

data class CloudToolCallDelta(
    val index: Int? = null,
    val id: String? = null,
    val type: String? = null,
    val name: String? = null,
    val arguments: String? = null,
)

/** 合并后的工具调用（流式增量累积结果）。 */
data class CloudToolCall(
    var id: String = "",
    var type: String = "function",
    var name: String = "",
    var arguments: String = "",
)

data class CloudSseDelta(
    val done: Boolean = false,
    val content: String = "",
    val error: String = "",
    val toolCalls: List<CloudToolCallDelta> = emptyList(),
)

/** 非流式整包 JSON 的提取结果（content / tool_calls / error）。 */
data class NonStreamCompletion(
    val content: String = "",
    val toolCalls: List<CloudToolCallDelta> = emptyList(),
    val error: String = "",
)

class CloudSseParser {
    private val buf = StringBuilder()

    /** 喂入一个已解码的文本 chunk，返回本次能完整切出来的事件。 */
    fun feed(chunk: String): List<SseEvent> {
        buf.append(chunk)
        // 末尾孤立的 '\r' 可能是被 chunk 切开的 CRLF：先保留，等下一块再判定。
        var pendingCr = false
        if (buf.isNotEmpty() && buf[buf.length - 1] == '\r') {
            pendingCr = true
            buf.setLength(buf.length - 1)
        }
        val normalized = buf.toString().replace("\r\n", "\n").replace('\r', '\n')
        buf.setLength(0)
        buf.append(normalized)
        if (pendingCr) buf.append('\r')

        val out = ArrayList<SseEvent>()
        while (true) {
            val idx = buf.indexOf("\n\n")
            if (idx < 0) break
            val block = buf.substring(0, idx)
            buf.delete(0, idx + 2)
            parseBlock(block)?.let { out.add(it) }
        }
        return out
    }

    /** 流结束时调用：处理最后没有以空行结尾的事件。 */
    fun flush(): List<SseEvent> {
        if (buf.isEmpty()) return emptyList()
        val rest = buf.toString().replace("\r\n", "\n").replace('\r', '\n')
        buf.setLength(0)
        if (rest.trim().isEmpty()) return emptyList()
        return listOfNotNull(parseBlock(rest))
    }

    private fun parseBlock(block: String): SseEvent? {
        var event = "message"
        val data = ArrayList<String>()
        for (line in block.split('\n')) {
            if (line.isEmpty() || line.startsWith(":")) continue
            when {
                line.startsWith("event:") -> event = line.substring(6).trim()
                line.startsWith("data:") -> {
                    var d = line.substring(5)
                    if (d.startsWith(" ")) d = d.substring(1)
                    data.add(d)
                }
                line == "data" -> data.add("")
            }
        }
        if (data.isEmpty()) return null
        return SseEvent(event, data.joinToString("\n"))
    }
}

/** 单个 SSE 事件 → { done, content, error, toolCalls }。 */
fun parseSseData(ev: SseEvent): CloudSseDelta {
    val data = ev.data.trim()
    if (data == "[DONE]") return CloudSseDelta(done = true)
    if (ev.event == "error") {
        return CloudSseDelta(error = data.ifEmpty { "error-event" })
    }
    val chunk = try {
        JSONObject(data)
    } catch (_: Throwable) {
        return CloudSseDelta()
    }
    extractJsonError(chunk)?.let { return CloudSseDelta(error = it) }
    val choices = chunk.optJSONArray("choices") ?: return CloudSseDelta()
    if (choices.length() == 0) return CloudSseDelta()
    val choice = choices.optJSONObject(0) ?: return CloudSseDelta()
    var content = ""
    val calls = ArrayList<CloudToolCallDelta>()
    choice.optJSONObject("delta")?.let { d ->
        content = d.optString("content", "")
        val dt = d.optJSONArray("tool_calls")
        if (dt != null) {
            for (i in 0 until dt.length()) {
                toToolCallDelta(dt.optJSONObject(i), null)?.let { calls.add(it) }
            }
        }
    }
    choice.optJSONObject("message")?.let { m ->
        if (content.isEmpty()) content = m.optString("content", "")
        if (calls.isEmpty()) {
            val mt = m.optJSONArray("tool_calls")
            if (mt != null) {
                for (i in 0 until mt.length()) {
                    toToolCallDelta(mt.optJSONObject(i), i)?.let { calls.add(it) }
                }
            }
        }
    }
    return CloudSseDelta(content = content, toolCalls = calls)
}

private fun extractJsonError(obj: JSONObject): String? {
    if (!obj.has("error") || obj.isNull("error")) return null
    val e = obj.opt("error")
    return when (e) {
        is JSONObject -> e.optString("message", "").ifEmpty { "api-error" }
        is String -> e.ifEmpty { "api-error" }
        else -> "api-error"
    }
}

private fun toToolCallDelta(item: JSONObject?, fallbackIndex: Int?): CloudToolCallDelta? {
    if (item == null) return null
    val fn = item.optJSONObject("function")
    val id = item.optString("id", "").ifEmpty { null }
    val type = item.optString("type", "").ifEmpty { null }
    val name = fn?.optString("name", "")?.ifEmpty { null }
    val argsRaw = when {
        fn == null -> null
        fn.has("arguments") && !fn.isNull("arguments") -> when (val a = fn.opt("arguments")) {
            is String -> a
            is JSONObject -> a.toString()
            else -> null
        }
        else -> null
    }
    val idx = if (item.has("index") && !item.isNull("index")) item.optInt("index", fallbackIndex ?: 0) else fallbackIndex
    return CloudToolCallDelta(index = idx, id = id, type = type, name = name, arguments = argsRaw)
}

/** 兼容：端点忽略 stream:true 返回整包 JSON 时，取 choices[0].message.content。 */
fun extractNonStreamContent(raw: String): String = parseNonStreamCompletion(raw)?.content ?: ""

/** 兼容：非流式 JSON 里的 choices[0].message.tool_calls（转成带 index 的 delta）。 */
fun extractNonStreamToolCalls(raw: String): List<CloudToolCallDelta> =
    parseNonStreamCompletion(raw)?.toolCalls ?: emptyList()

/** 解析非流式整包 JSON；不是 JSON 对象返回 null。 */
fun parseNonStreamCompletion(raw: String): NonStreamCompletion? {
    val obj = try {
        JSONObject(raw.trim())
    } catch (_: Throwable) {
        return null
    }
    extractJsonError(obj)?.let { return NonStreamCompletion(error = it) }
    val choices = obj.optJSONArray("choices") ?: return NonStreamCompletion()
    if (choices.length() == 0) return NonStreamCompletion()
    val choice = choices.optJSONObject(0) ?: return NonStreamCompletion()
    val msg = choice.optJSONObject("message")
    val content = msg?.optString("content", "") ?: ""
    val calls = ArrayList<CloudToolCallDelta>()
    val tc = msg?.optJSONArray("tool_calls")
    if (tc != null) {
        for (i in 0 until tc.length()) {
            toToolCallDelta(tc.optJSONObject(i), i)?.let { calls.add(it) }
        }
    }
    return NonStreamCompletion(content = content, toolCalls = calls)
}

/**
 * 合并流式 tool_calls 增量：按 index 累积 arguments，name/id/type 取非空值。
 * 越界 index 收敛到 32；缺失/负数 index 默认追加到末尾。
 */
fun mergeToolCallDelta(acc: MutableList<CloudToolCall>, d: CloudToolCallDelta) {
    var idx = if (d.index != null && d.index >= 0) d.index else acc.size
    if (idx > 32) idx = 32
    while (acc.size <= idx) acc.add(CloudToolCall())
    val target = acc[idx]
    if (!d.id.isNullOrEmpty()) target.id = d.id
    if (!d.type.isNullOrEmpty()) target.type = d.type
    if (!d.name.isNullOrEmpty()) target.name = d.name
    if (!d.arguments.isNullOrEmpty()) target.arguments += d.arguments
}

/** 判断一段上游文本是不是非流式整包 JSON（首个非空白字符是 `{` 或 `[`）。 */
fun looksLikeNonStreamJson(text: String): Boolean {
    val t = text.trimStart('\uFEFF', ' ', '\t', '\r', '\n')
    return t.startsWith("{") || t.startsWith("[")
}

/** 把非流式 message.tool_calls 的 delta 列表合并成最终工具调用列表。 */
internal fun mergeToolCallDeltas(deltas: List<CloudToolCallDelta>): List<CloudToolCall> {
    val out = ArrayList<CloudToolCall>()
    for (d in deltas) mergeToolCallDelta(out, d)
    return out
}

/** 把 JSONArray 形式的 choices[0].message.tool_calls 转成 delta 列表（供测试/兼容用）。 */
internal fun toolCallDeltasFromArray(arr: JSONArray?): List<CloudToolCallDelta> {
    if (arr == null) return emptyList()
    val out = ArrayList<CloudToolCallDelta>()
    for (i in 0 until arr.length()) {
        toToolCallDelta(arr.optJSONObject(i), i)?.let { out.add(it) }
    }
    return out
}
