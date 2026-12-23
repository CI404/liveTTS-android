package com.livetts.android.core.cloud

import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import org.json.JSONArray
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/** 设置页只读视图（对齐 CLOUD_LLM.md §2.3 view()）。 */
data class CloudLlmView(
    val baseUrl: String,
    val model: String,
    val timeoutMs: Long,
    val fallbackLocal: Boolean,
    val privacyAccepted: Boolean,
    val hasApiKey: Boolean,
    val keyStorage: String,
    val ready: Boolean,
    val configured: Boolean,
    val cloudAllowed: Boolean,
    val mode: String,
    val toolMode: String,
    val systemPromptOverride: String,
    val systemPromptPreview: String,
)

data class CloudTestResult(val ok: Boolean, val message: String)

/**
 * 云端 LLM 引擎（对齐 CLOUD_LLM.md）。
 *
 * - 门控：[canMakeRequest] 在每次真正发请求前检查「已初始化 + 配置有效 + 隐私同意 +（按需）联网模式」；
 *   [privacyAccepted] 为 false 时绝不构造请求、绝不触碰传输层。
 * - 协议：OpenAI 兼容 `POST {baseUrl}/chat/completions`，SSE 流式（含非流式整包 JSON 兜底）。
 * - 工具：auto（tools → tool_calls → 执行 → role:tool 回传 → 最多 2 轮，再强制最终回答；首轮不支持 tools 时降级提示词注入一次）、
 *   prompt（先注入工具结果，不带 tools）、off（不发送 tools、不注入工具）。
 * - 回落：本类只给出 [CloudCallResult]；是否回落本地由调用方按 [decideFallback] 决定（本地链路由 ConversationController 提供）。
 * - 依赖全部可注入：单测使用 fake 传输/工具/时钟，不发真实网络请求。
 */
class CloudLlmEngine(
    private val configStore: CloudLlmConfigStore,
    private val keyStore: CloudKeyStore,
    private val transport: CloudHttpTransport,
    private val toolRuntime: CloudToolRuntime = DisabledCloudTools,
    private val cloudModeActive: () -> Boolean = { true },
    private val personaProvider: () -> String = { PersonaPrompts.DEFAULT_PROMPT },
    private val diag: (String) -> Unit = {},
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    companion object {
        const val CONNECT_TIMEOUT_MS: Int = 10_000
        const val TEST_CONNECT_TIMEOUT_MS: Long = 15_000L

        private val scheduler: ScheduledExecutorService =
            Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "livetts-cloud-watchdog").apply { isDaemon = true }
            }
    }

    private val lock = Any()
    private val inFlight = AtomicBoolean(false)
    private val roundSeq = AtomicInteger(0)

    @Volatile
    private var config: CloudLlmConfig = CloudLlmConfig()

    /** API Key 只在内存里（load 自 Keystore 密文），绝不落配置文件/日志。 */
    @Volatile
    private var apiKey: String = ""

    @Volatile
    private var loaded: Boolean = false

    @Volatile
    private var userStopped: Boolean = false

    /** 最近一次成功回答的耗时摘要（只含元数据）。 */
    @Volatile
    var lastPerf: String = ""
        private set

    // ------------------------------------------------------------------
    // 配置 / 密钥 / 门控
    // ------------------------------------------------------------------

    /** 读配置 + 解密 Key；不联网。可重复调用（重新加载）。 */
    fun init() {
        synchronized(lock) {
            config = configStore.load()
            apiKey = keyStore.load() ?: ""
            loaded = true
        }
        val c = config
        diag(
            "cloudllm: init host=${cloudHostOf(c.baseUrl)} model=${c.model.ifEmpty { "-" }} timeout=${c.timeoutMs} " +
                "fallback=${c.fallbackLocal} toolMode=${c.toolMode} privacy=${c.privacyAccepted} " +
                "key=${if (apiKey.isNotEmpty()) "set" else "empty"}",
        )
    }

    fun isLoaded(): Boolean = loaded

    fun currentConfig(): CloudLlmConfig = config

    fun hasApiKey(): Boolean = apiKey.isNotEmpty()

    fun hasStoredKey(): Boolean = keyStore.hasStoredKey()

    fun cloudAllowed(): Boolean = cloudModeActive()

    fun configured(): Boolean {
        val c = config
        return normalizeBaseUrl(c.baseUrl).isNotEmpty() &&
            validateCloudModel(c.model).isEmpty() &&
            apiKey.isNotEmpty()
    }

    /**
     * 请求前门控：已初始化、配置完整（baseUrl + model + Key）、已同意隐私说明，
     * 需要时还要求当前为联网模式。
     */
    fun canMakeRequest(requireCloudMode: Boolean): Boolean {
        if (!loaded) return false
        if (!configured()) return false
        if (!config.privacyAccepted) return false
        if (requireCloudMode && !cloudModeActive()) return false
        return true
    }

    fun ready(): Boolean = canMakeRequest(true)

    /**
     * 保存配置（设置页）。返回 "" 成功；否则是给用户看的错误/提示文案。
     * 端点变化会把 privacyAccepted 重置为 false（发送目的地变了，必须重新确认）。
     * [systemPromptOverride] 传 null 保持原值。
     */
    fun saveConfig(
        baseUrlRaw: String,
        modelRaw: String,
        timeoutMs: Long,
        fallbackLocal: Boolean,
        toolModeRaw: String,
        systemPromptOverride: String? = null,
    ): String {
        if (!loaded) init()
        val base = normalizeBaseUrl(baseUrlRaw)
        if (base.isEmpty()) {
            diag("cloudllm: config save rejected reason=baseUrl")
            return "Base URL 必须是 https:// 开头的合法地址（不能带账号、查询串或片段）"
        }
        val model = modelRaw.trim()
        val modelErr = validateCloudModel(model)
        if (modelErr.isNotEmpty()) {
            diag("cloudllm: config save rejected reason=model")
            return modelErr
        }
        val timeout = clampCloudTimeout(timeoutMs.toDouble())
        val mode = normalizeToolMode(toolModeRaw)
        val override: String
        if (systemPromptOverride == null) {
            override = config.systemPromptOverride
        } else {
            val o = systemPromptOverride.trim()
            if (o.length > CLOUD_LLM_MAX_OVERRIDE_LEN) {
                diag("cloudllm: config save rejected reason=override")
                return "环境说明最多 $CLOUD_LLM_MAX_OVERRIDE_LEN 个字符"
            }
            override = o
        }
        synchronized(lock) {
            val changed = base != config.baseUrl
            val next = config.copy(
                baseUrl = base,
                model = model,
                timeoutMs = timeout,
                fallbackLocal = fallbackLocal,
                toolMode = mode,
                systemPromptOverride = override,
                privacyAccepted = if (changed) false else config.privacyAccepted,
            )
            config = next
            val saved = configStore.save(next)
            diag(
                "cloudllm: config saved host=${cloudHostOf(base)} model=$model timeoutMs=$timeout " +
                    "fallback=$fallbackLocal toolMode=$mode privacy=${next.privacyAccepted} persisted=$saved",
            )
            return if (saved) "" else "已保存，但写入文件失败（重启后会丢失）"
        }
    }

    /** 校验 + 用 Keystore 加密保存 Key；空串 = 清除。返回 "" 或错误文案（不含 Key）。 */
    fun setApiKey(raw: String): String {
        if (!loaded) init()
        val t = raw.trim()
        if (t.isEmpty()) {
            synchronized(lock) {
                apiKey = ""
                keyStore.clear()
            }
            diag("cloudllm: key cleared")
            return ""
        }
        val err = validateCloudApiKey(t)
        if (err.isNotEmpty()) {
            diag("cloudllm: key rejected")
            return err
        }
        if (!keyStore.save(t)) {
            diag("cloudllm: key save failed store=keystore")
            return "无法安全保存 API Key（系统安全存储不可用），未保存"
        }
        synchronized(lock) { apiKey = t }
        diag("cloudllm: key updated store=keystore")
        return ""
    }

    /** 记录用户已阅读并同意隐私说明（只改隐私位并落盘，不碰 Key）。 */
    fun acceptPrivacy(): Boolean {
        if (!loaded) init()
        synchronized(lock) {
            val next = config.copy(privacyAccepted = true)
            config = next
            val saved = configStore.save(next)
            diag("cloudllm: privacy accepted persisted=$saved")
            return saved
        }
    }

    /** 撤销隐私同意（关闭云端发送；不删除 Key/配置）。 */
    fun revokePrivacy(): Boolean {
        if (!loaded) init()
        synchronized(lock) {
            val next = config.copy(privacyAccepted = false)
            config = next
            val saved = configStore.save(next)
            diag("cloudllm: privacy revoked persisted=$saved")
            return saved
        }
    }

    fun keyStorageNote(): String = if (hasApiKey()) {
        "已使用 Android Keystore（AES-256-GCM）加密保存"
    } else {
        "尚未保存 API Key"
    }

    fun privacyMessage(): String = privacyMessageFor(config.baseUrl, config.model.ifEmpty { "未配置" })

    fun privacyMessageFor(baseUrlRaw: String, modelRaw: String): String {
        val base = normalizeBaseUrl(baseUrlRaw).ifEmpty { baseUrlRaw.trim() }
        val model = modelRaw.trim().ifEmpty { "未配置" }
        return "对话会发送给端点 $base（模型：$model）。发送内容包括人格设定、时间情境、你的消息，" +
            "以及你开启「联网智能」时的工具查询结果。API Key 只保存在本机，不会写入日志。" +
            "第三方端点的可用性与隐私政策由其运营方负责。"
    }

    fun currentPersonaPrompt(): String =
        personaProvider().trim().ifEmpty { PersonaPrompts.DEFAULT_PROMPT }

    /** 实际会发送的完整 system prompt（按当前 toolMode）。 */
    fun previewSystemPrompt(): String = previewSystemPromptFor(config.toolMode)

    /** 按草稿工具模式生成完整 system prompt 预览（环境说明/格式/工具/安全段始终完整）。 */
    fun previewSystemPromptFor(toolModeRaw: String?): String = buildCloudSystemPrompt(
        personaPrompt = currentPersonaPrompt(),
        toolMode = normalizeToolMode(toolModeRaw),
        toolsAvailable = toolRuntime.enabled && toolRuntime.enabledToolNames().isNotEmpty(),
        override = config.systemPromptOverride,
    )

    fun view(): CloudLlmView {
        val c = config
        return CloudLlmView(
            baseUrl = c.baseUrl,
            model = c.model,
            timeoutMs = c.timeoutMs,
            fallbackLocal = c.fallbackLocal,
            privacyAccepted = c.privacyAccepted,
            hasApiKey = hasApiKey(),
            keyStorage = if (hasApiKey()) "keystore" else "none",
            ready = ready(),
            configured = configured(),
            cloudAllowed = cloudAllowed(),
            mode = if (cloudModeActive()) InferenceMode.CLOUD else InferenceMode.LOCAL,
            toolMode = c.toolMode,
            systemPromptOverride = c.systemPromptOverride,
            systemPromptPreview = previewSystemPrompt(),
        )
    }

    // ------------------------------------------------------------------
    // 取消 / 并发
    // ------------------------------------------------------------------

    /** 用户取消当前云端请求（不触发本地回落）；也会让新的 chat 调用可以抢占旧请求。 */
    fun stop() {
        userStopped = true
        roundSeq.incrementAndGet()
        (transport as? CancellableCloudTransport)?.cancelActive()
    }

    private fun enter(): Boolean {
        if (!inFlight.compareAndSet(false, true)) return false
        userStopped = false
        return true
    }

    private fun exit() {
        inFlight.set(false)
    }

    private fun waitIdle(timeoutMs: Long): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (inFlight.get()) {
            if (System.nanoTime() >= deadline) return false
            try {
                Thread.sleep(15)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return true
    }

    // ------------------------------------------------------------------
    // 对话入口
    // ------------------------------------------------------------------

    /**
     * 流式云端对话（阻塞直到本轮结束）：成功时 via [CloudChatHandlers.onSentence] 逐句回调（首句即 TTS）、
     * 最后 [CloudChatHandlers.onDone]；失败返回 [CloudCallResult]，由调用方决定回落本地/报错。
     */
    fun chatStream(userText: String, context: String, handlers: CloudChatHandlers): CloudCallResult {
        if (!loaded) init()
        if (!canMakeRequest(true)) {
            return CloudCallResult(
                ok = false,
                kind = "gate-closed",
                userMessage = "云端对话未就绪（请检查 API Key、隐私确认与联网模式）",
            )
        }
        if (!enter()) {
            // 新请求取消上一条：中止旧请求并等待其退出。
            stop()
            if (!waitIdle(1500L) || !enter()) {
                return CloudCallResult(ok = false, kind = "busy", userMessage = "上一条还在生成")
            }
        }
        val t0 = nowMs()
        try {
            return executeChat(userText, context, handlers, t0)
        } catch (_: Throwable) {
            diag("cloudllm: fail kind=exception ms=${nowMs() - t0}")
            return CloudCallResult(ok = false, kind = "protocol", userMessage = "云端响应解析失败", ms = nowMs() - t0)
        } finally {
            exit()
        }
    }

    private fun executeChat(
        userText: String,
        context: String,
        handlers: CloudChatHandlers,
        t0: Long,
    ): CloudCallResult {
        val conf = config
        val mode = normalizeToolMode(conf.toolMode)
        val toolsOn = toolRuntime.enabled && toolRuntime.enabledToolNames().isNotEmpty()
        return when {
            mode == "auto" && toolsOn -> {
                val auto = runAutoAttempt(userText, context, handlers, t0)
                if (auto.result.ok) {
                    auto.result
                } else if (auto.degrade && toolsOn) {
                    diag("cloudllm: tools-degrade kind=${auto.result.kind} status=${auto.result.status}")
                    runSingleAttempt(userText, context, handlers, t0, "prompt", toolsAllowed = true)
                } else {
                    auto.result
                }
            }
            else -> runSingleAttempt(
                userText = userText,
                context = context,
                handlers = handlers,
                t0 = t0,
                mode = mode,
                toolsAllowed = mode == "prompt" && toolsOn,
            )
        }
    }

    private data class AutoAttempt(val result: CloudCallResult, val degrade: Boolean)

    /** 单次尝试（不带 tools；prompt 模式下先执行/注入工具上下文）。 */
    private fun runSingleAttempt(
        userText: String,
        context: String,
        handlers: CloudChatHandlers,
        t0: Long,
        mode: String,
        toolsAllowed: Boolean,
    ): CloudCallResult {
        var toolId = ""
        var toolMessages: List<CloudLlmToolMessage>? = null
        if (mode == "prompt" && toolsAllowed) {
            try {
                val ctx = toolRuntime.prepareLlmContext(userText)
                if (ctx != null) {
                    toolMessages = ctx.messages
                    toolId = ctx.tool
                }
            } catch (_: Throwable) {
                diag("cloudllm: tool context failed")
            }
        }
        if (userStopped) return aborted(t0, mode, 0)
        val sys = buildCloudSystemPrompt(currentPersonaPrompt(), mode, toolsAllowed, config.systemPromptOverride)
        val messages = buildCloudMessages(sys, context, toolMessages, userText)
        handlers.onStatus("正在等待云端回复…")
        val emitter = SentenceEmitter(handlers)
        val round = runAnswerRound(messages, null, handlers, emitter, t0, config.timeoutMs, config.timeoutMs)
        if (!round.ok) {
            val fail = roundFailure(round, t0, mode, 0)
            diag("cloudllm: fail kind=${fail.kind} status=${fail.status} ms=${fail.ms} mode=$mode toolRounds=0")
            return fail
        }
        if (round.content.trim().isEmpty()) {
            val empty = CloudCallResult(
                ok = false,
                kind = "empty",
                status = round.status,
                userMessage = "云端没有返回内容",
                ms = nowMs() - t0,
                mode = mode,
            )
            diag("cloudllm: fail kind=empty status=${round.status} ms=${empty.ms} mode=$mode toolRounds=0")
            return empty
        }
        return finishAnswer(round, emitter, handlers, t0, toolId, mode, 0)
    }

    /**
     * auto + tools：OpenAI function calling 循环。最多 2 轮工具执行；之后发一轮不带 tools 的请求强制最终回答。
     * 首轮 tools 请求失败且尚未吐字 → degrade=true（由 executeChat 降级为提示词注入再试一次，仅一次）。
     */
    private fun runAutoAttempt(
        userText: String,
        context: String,
        handlers: CloudChatHandlers,
        t0: Long,
    ): AutoAttempt {
        val conf = config
        val sys = buildCloudSystemPrompt(currentPersonaPrompt(), "auto", true, conf.systemPromptOverride)
        val messages = ArrayList(buildCloudMessages(sys, context, null, userText))
        var roundsLeft = CLOUD_LLM_MAX_TOOL_ROUNDS
        var roundIndex = 0
        var toolId = ""

        while (true) {
            if (userStopped) return AutoAttempt(aborted(t0, "auto", roundIndex), false)
            val useTools = roundsLeft > 0
            val defs: JSONArray? = if (useTools) enabledToolDefinitions(toolRuntime.enabledToolNames()) else null
            val sendTools = if (defs != null && defs.length() > 0) defs else null
            handlers.onStatus(if (roundIndex == 0) "正在等待云端回复…" else "正在继续回答…")
            val emitter = SentenceEmitter(handlers)
            val round = runAnswerRound(messages, sendTools, handlers, emitter, t0, conf.timeoutMs, conf.timeoutMs)
            if (!round.ok) {
                val fail = roundFailure(round, t0, "auto", roundIndex)
                val degrade = roundIndex == 0 && emitter.emittedJa == 0 &&
                    shouldDegradeToolsFailure(round.kind, round.status)
                diag("cloudllm: fail kind=${fail.kind} status=${fail.status} ms=${fail.ms} mode=auto toolRounds=$roundIndex")
                return AutoAttempt(fail, degrade)
            }
            if (!useTools || round.toolCalls.isEmpty()) {
                if (round.content.trim().isEmpty()) {
                    val empty = CloudCallResult(
                        ok = false,
                        kind = "empty",
                        status = round.status,
                        userMessage = "云端没有返回内容",
                        ms = nowMs() - t0,
                        toolRounds = roundIndex,
                        mode = "auto",
                    )
                    val degrade = roundIndex == 0 && emitter.emittedJa == 0
                    diag("cloudllm: fail kind=empty status=${round.status} ms=${empty.ms} mode=auto toolRounds=$roundIndex")
                    return AutoAttempt(empty, degrade)
                }
                return AutoAttempt(finishAnswer(round, emitter, handlers, t0, toolId, "auto", roundIndex), false)
            }

            // 模型请求调用工具：单轮最多执行 6 个。
            val executed = ArrayList<CloudToolCallPayload>()
            val toolMsgs = ArrayList<CloudChatMessage>()
            val limit = minOf(round.toolCalls.size, CLOUD_LLM_MAX_CALLS_PER_ROUND)
            handlers.onStatus("正在查询工具…")
            for (i in 0 until limit) {
                val call = round.toolCalls[i]
                val name = call.name.trim()
                val id = call.id.ifEmpty { "call_${roundIndex}_$i" }
                executed.add(CloudToolCallPayload(id, name, call.arguments))
                val result = try {
                    toolRuntime.executeToolCall(name, call.arguments)
                } catch (_: Throwable) {
                    null
                }
                val content = if (result != null) {
                    toolId = result.tool
                    if (result.ok) {
                        result.summary + "\n来源: " + result.source
                    } else {
                        "工具查询失败: " + result.error.ifEmpty { "unknown" } + "\n用户中文提示: " + result.zh
                    }
                } else {
                    "工具不可用或参数无效（${name.ifEmpty { "unknown" }}）；请如实说明无法查询，不要编造。"
                }
                toolMsgs.add(CloudChatMessage("tool", content, toolCallId = id))
                // 只记工具名/轮次/成功与否：不记参数与结果内容。
                diag("cloudllm: tool round=$roundIndex name=${name.ifEmpty { "unknown" }} ok=${result != null && result.ok}")
                if (userStopped) return AutoAttempt(aborted(t0, "auto", roundIndex), false)
            }
            messages.add(CloudChatMessage("assistant", "", toolCalls = executed))
            messages.addAll(toolMsgs)
            roundsLeft--
            roundIndex++
        }
    }

    private fun aborted(t0: Long, mode: String, toolRounds: Int): CloudCallResult = CloudCallResult(
        ok = false,
        kind = "aborted",
        userMessage = "已取消",
        ms = nowMs() - t0,
        mode = mode,
        toolRounds = toolRounds,
    )

    private fun roundFailure(round: RoundOutcome, t0: Long, mode: String, toolRounds: Int): CloudCallResult =
        CloudCallResult(
            ok = false,
            kind = round.kind,
            status = round.status,
            userMessage = round.userMessage.ifEmpty { "云端请求失败" },
            ms = nowMs() - t0,
            mode = mode,
            toolRounds = toolRounds,
        )

    // ------------------------------------------------------------------
    // 单轮 HTTP + SSE
    // ------------------------------------------------------------------

    private data class RoundOutcome(
        val ok: Boolean,
        val kind: String = "",
        val status: Int = 0,
        val userMessage: String = "",
        val content: String = "",
        val toolCalls: List<CloudToolCall> = emptyList(),
        val firstTextAt: Long = 0L,
    )

    /** 把流式累积的 content 里已经完整的日语句子逐句交给 onSentence（只读 `|||` 左侧）。 */
    private class SentenceEmitter(private val handlers: CloudChatHandlers) {
        var emittedJa: Int = 0
        var firstTextAt: Long = 0L

        fun onContent(rawSoFar: String, t0: Long, now: Long) {
            if (firstTextAt == 0L) firstTextAt = (now - t0).coerceAtLeast(1L)
            val sep = rawSoFar.indexOf("|||")
            val jaRegion = if (sep >= 0) rawSoFar.substring(0, sep) else rawSoFar
            if (jaRegion.length <= emittedJa) return
            val pending = jaRegion.substring(emittedJa)
            val m = SENTENCE_RE.find(pending) ?: return
            val sentence = ReplyParser.firstSentence(m.value)
            if (sentence.isNotEmpty()) {
                emittedJa += m.value.length
                runCatching { handlers.onSentence(sentence) }
            }
        }

        companion object {
            private val SENTENCE_RE = Regex("^[^。！？\\n]*[。！？]")
        }
    }

    /** 仅供测试/设置页：发一条极短 ping（不依赖当前模式；仍需已同意隐私 + Key + 配置完整，超时 ≤15s）。 */
    fun testConnection(): CloudTestResult {
        if (!loaded) init()
        if (!configured() || !config.privacyAccepted) {
            return CloudTestResult(false, "连接失败：请先保存配置与 API Key，并同意隐私说明")
        }
        if (!enter()) {
            stop()
            if (!waitIdle(1500L) || !enter()) return CloudTestResult(false, "连接失败：上一条还在生成")
        }
        val t0 = nowMs()
        val noop = object : CloudChatHandlers {
            override fun onSentence(sentence: String) = Unit
            override fun onDone(ja: String, zh: String) = Unit
            override fun onError(message: String) = Unit
        }
        try {
            val timeout = minOf(config.timeoutMs, TEST_CONNECT_TIMEOUT_MS)
            val messages = listOf(
                CloudChatMessage("system", "Connectivity test. Reply with: ok"),
                CloudChatMessage("user", "ping"),
            )
            val emitter = SentenceEmitter(noop)
            val round = runAnswerRound(messages, null, noop, emitter, t0, timeout, timeout)
            if (!round.ok) {
                val fail = roundFailure(round, t0, "test", 0)
                return CloudTestResult(false, "连接失败：${fail.userMessage}")
            }
            val ms = nowMs() - t0
            return CloudTestResult(true, "连接成功（HTTP ${round.status}，$ms ms）")
        } catch (_: Throwable) {
            return CloudTestResult(false, "连接失败：云端响应解析失败")
        } finally {
            exit()
        }
    }

    private fun buildHeaders(): Map<String, String> = linkedMapOf(
        "Content-Type" to "application/json",
        "Accept" to "text/event-stream",
        "Authorization" to "Bearer $apiKey",
        "User-Agent" to "LiveTTS/1.0 (Android; cloud)",
    )

    /**
     * 单轮 POST + 解析：支持 SSE 增量与「忽略 stream:true 的整包 JSON」兜底；
     * 超时看门狗在 timeoutMs 后中止传输；用户 stop() 时返回 aborted。
     */
    private fun runAnswerRound(
        messages: List<CloudChatMessage>,
        tools: JSONArray?,
        handlers: CloudChatHandlers,
        emitter: SentenceEmitter,
        t0: Long,
        timeoutMs: Long,
        readTimeoutMs: Long,
    ): RoundOutcome {
        val url = buildChatCompletionsUrl(config.baseUrl)
        if (url.isEmpty()) {
            return RoundOutcome(ok = false, kind = "protocol", userMessage = "云端响应解析失败")
        }
        val body = try {
            buildCloudRequestJson(config.model, messages, tools)
        } catch (_: Throwable) {
            return RoundOutcome(ok = false, kind = "protocol", userMessage = "云端响应解析失败")
        }
        val request = CloudHttpRequest(
            url = url,
            headers = buildHeaders(),
            body = body,
            connectTimeoutMs = minOf(CONNECT_TIMEOUT_MS.toLong(), timeoutMs).toInt(),
            readTimeoutMs = readTimeoutMs.coerceAtMost(CLOUD_LLM_MAX_TIMEOUT_MS).toInt(),
        )

        val content = StringBuilder()
        val toolCalls = ArrayList<CloudToolCall>()
        val parser = CloudSseParser()
        val probe = StringBuilder()
        val nonStream = StringBuilder()
        var nonStreamMode = false
        var modeDecided = false
        var sawDone = false
        var streamError = ""
        var badProtocol = false

        fun applyEvent(ev: SseEvent) {
            if (streamError.isNotEmpty() || sawDone) return
            val d = parseSseData(ev)
            if (d.error.isNotEmpty()) {
                streamError = d.error
                return
            }
            if (d.done) {
                sawDone = true
                return
            }
            if (d.content.isNotEmpty()) {
                content.append(d.content)
                emitter.onContent(content.toString(), t0, nowMs())
            }
            for (tc in d.toolCalls) mergeToolCallDelta(toolCalls, tc)
        }

        fun handleChunk(text: String) {
            if (text.isEmpty()) return
            if (nonStreamMode) {
                nonStream.append(text)
                return
            }
            if (!modeDecided) {
                probe.append(text)
                val trimmed = probe.toString().trimStart('\uFEFF', ' ', '\t', '\r', '\n')
                if (trimmed.isEmpty()) return
                modeDecided = true
                val chunk = probe.toString()
                probe.setLength(0)
                if (looksLikeNonStreamJson(trimmed)) {
                    nonStreamMode = true
                    nonStream.append(chunk)
                } else {
                    for (ev in parser.feed(chunk)) applyEvent(ev)
                }
            } else {
                for (ev in parser.feed(text)) applyEvent(ev)
            }
        }

        val token = roundSeq.incrementAndGet()
        val timedOut = AtomicBoolean(false)
        val watchdog = scheduler.schedule(
            {
                if (roundSeq.get() == token && !userStopped) {
                    timedOut.set(true)
                    (transport as? CancellableCloudTransport)?.cancelActive()
                }
            },
            timeoutMs,
            TimeUnit.MILLISECONDS,
        )
        val result: CloudHttpResult
        try {
            result = try {
                transport.post(request) { chunk -> handleChunk(chunk) }
            } catch (_: Throwable) {
                CloudHttpResult(errorKind = "network", errorMessage = describeTransportKind("network", timeoutMs))
            }
        } finally {
            watchdog.cancel(false)
            roundSeq.incrementAndGet()
        }

        if (userStopped) {
            return RoundOutcome(ok = false, kind = "aborted", userMessage = "已取消")
        }
        if (timedOut.get() || result.errorKind == "timeout") {
            return RoundOutcome(
                ok = false,
                kind = "timeout",
                userMessage = "云端请求超时（${Math.round(timeoutMs / 1000.0)} 秒）",
            )
        }
        if (result.cancelled || result.errorKind == "cancelled") {
            return RoundOutcome(ok = false, kind = "aborted", userMessage = "已取消")
        }
        if (result.errorKind == "http") {
            return RoundOutcome(
                ok = false,
                kind = "http",
                status = result.status,
                userMessage = result.errorMessage.ifEmpty { describeHttpStatus(result.status) },
            )
        }
        if (result.errorKind.isNotEmpty()) {
            return RoundOutcome(
                ok = false,
                kind = "network",
                userMessage = result.errorMessage.ifEmpty { describeTransportKind(result.errorKind, timeoutMs) },
            )
        }

        // 结束收尾：非流式整包 JSON 或 SSE 尾部残留事件。
        if (nonStreamMode) {
            val text = nonStream.toString().trim()
            if (text.isEmpty()) {
                return RoundOutcome(ok = true, status = result.status)
            }
            val comp = parseNonStreamCompletion(text)
            if (comp == null) {
                return RoundOutcome(ok = false, kind = "protocol", status = result.status, userMessage = "云端响应解析失败")
            }
            if (comp.error.isNotEmpty()) {
                return RoundOutcome(
                    ok = false,
                    kind = "sse-error",
                    status = result.status,
                    userMessage = "云端返回错误：${sanitizeCloudError(comp.error, apiKey)}",
                )
            }
            if (comp.content.isNotEmpty()) {
                content.append(comp.content)
                emitter.onContent(content.toString(), t0, nowMs())
            }
            for (tc in comp.toolCalls) mergeToolCallDelta(toolCalls, tc)
        } else {
            if (!modeDecided) {
                // 整个响应只有空白：当作空回复。
                return RoundOutcome(ok = true, status = result.status)
            }
            for (ev in parser.flush()) applyEvent(ev)
            if (probe.isNotEmpty()) {
                badProtocol = true
            }
        }
        if (streamError.isNotEmpty()) {
            return RoundOutcome(
                ok = false,
                kind = "sse-error",
                status = result.status,
                userMessage = "云端返回错误：${sanitizeCloudError(streamError, apiKey)}",
            )
        }
        if (badProtocol) {
            return RoundOutcome(ok = false, kind = "protocol", status = result.status, userMessage = "云端响应解析失败")
        }
        return RoundOutcome(
            ok = true,
            status = result.status,
            content = content.toString(),
            toolCalls = toolCalls,
            firstTextAt = emitter.firstTextAt,
        )
    }

    /** 最终回答收尾：补最后一句（<40 字）+ 解析双语 + 回调 onDone + diag（只记长度/耗时）。 */
    private fun finishAnswer(
        round: RoundOutcome,
        emitter: SentenceEmitter,
        handlers: CloudChatHandlers,
        t0: Long,
        toolId: String,
        mode: String,
        toolRounds: Int,
    ): CloudCallResult {
        val raw = round.content
        val sepEnd = raw.indexOf("|||")
        val jaAll = if (sepEnd >= 0) raw.substring(0, sepEnd) else raw
        val jaClean = ReplyParser.stripTags(jaAll)
        if (emitter.emittedJa < jaClean.length) {
            val tail = jaClean.substring(minOf(emitter.emittedJa, jaClean.length))
            val tailSentence = ReplyParser.firstSentence(tail)
            if (tailSentence.isNotEmpty() && tailSentence.length < 40) {
                emitter.emittedJa = jaClean.length
                runCatching { handlers.onSentence(tailSentence) }
            }
        }
        val reply = ReplyParser.parse(raw, done = true)
        if (reply.isEmpty) {
            val empty = CloudCallResult(
                ok = false,
                kind = "empty",
                status = round.status,
                userMessage = "云端没有返回内容",
                ms = nowMs() - t0,
                mode = mode,
                toolRounds = toolRounds,
            )
            diag("cloudllm: fail kind=empty status=${round.status} ms=${empty.ms} mode=$mode toolRounds=$toolRounds")
            return empty
        }
        val ms = nowMs() - t0
        lastPerf = "cloud ms=$ms first=${round.firstTextAt}ms status=${round.status} mode=$mode toolRounds=$toolRounds"
        diag(
            "cloudllm: ok ms=$ms ja=${reply.jp.length} zh=${reply.zh.length} " +
                "tool=${toolId.ifEmpty { "-" }} mode=$mode toolRounds=$toolRounds first=${round.firstTextAt}ms",
        )
        runCatching { handlers.onDone(reply.jp, reply.zh) }
        return CloudCallResult(
            ok = true,
            status = round.status,
            ms = ms,
            toolRounds = toolRounds,
            mode = mode,
            emittedText = emitter.emittedJa > 0,
        )
    }
}
