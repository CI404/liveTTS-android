package com.livetts.android.core

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

/**
 * 配置校验 / 保存 / 切换时的用户可读错误。**文案中绝不包含 API Key**。
 * 继承 IllegalArgumentException，兼容旧调用方对参数错误的捕获。
 */
class CloudProfileException(message: String) : IllegalArgumentException(message)

/**
 * 云端对话服务（多模型配置 + 请求隔离）。
 *
 * 数据面（全部经 [CloudProfileStore] 加密落盘，测试注入假 Keystore / 假 transport）：
 * - CRUD：`addProfile / updateProfile / renameProfile / duplicateProfile / deleteProfile`
 * - 切换：`switchProfile / setActive`、`useLocal`（本地模式，保留已保存配置）、
 *   `useOnce`（仅本次使用，不写盘）、`disconnect`（切回本地并清除）
 * - 读取：`listProfiles()`（内存）、`readSavedProfiles()`（IO 线程读盘）
 * - 连接测试：`testDraft / testProfile`，超时与错误分类在 [TestResult] 中，不触网也可测
 *
 * 请求隔离：
 * - 每次 `generate` 捕获当时的会话与一个递增的 generation；`switchProfile` / `useLocal` /
 *   `useOnce` / `disconnect` / `stop()` / 修改或删除当前配置都会使旧 generation 失效并断开旧连接。
 * - 旧请求之后到达的 partial 被丢弃（监听器不再收到）；旧请求最终只回调一次 `onDone`，
 *   且 `error="已停止"`、`raw=""`，因此旧配置的回复不会写进新会话。
 * - `busy` 直到旧 worker 真正退出才释放：新请求在旧 worker 结束前一律被拒绝（不并行）。
 * - UI（ChatScreen）另有请求序号作为第二道防线。
 *
 * 兼容：`enabled / generating / address / modelName / hasKey / restored / saved / failed`、
 * `generate(system,user,listener)`、`stop()`、`connect`、`disconnect`、`useProfile`、
 * `saveProfiles`、`profile`、`resolve`、`parse` 等现有调用保持可用。
 */
internal object CloudChat {
    data class Session(val endpoint: String, val model: String, val token: String)

    /**
     * 一条云端模型配置。`name` 是自定义显示名（缺省回退 model），`id` 稳定唯一。
     * `token` 只在内存与本机加密存储中出现，**不写日志、不进导出/备份、不显示在 UI**。
     */
    data class Profile(
        val id: String,
        val endpoint: String,
        val model: String,
        val token: String,
        val name: String = model,
    ) {
        val session: Session get() = Session(endpoint, model, token)
        val displayName: String get() = name.trim().ifEmpty { model.trim().ifEmpty { "未命名配置" } }
    }

    data class Profiles(val activeId: String, val entries: List<Profile>) {
        fun active(): Profile? = entries.firstOrNull { it.id == activeId }
    }

    // ------------------------------------------------------------------
    // 可注入传输层（JVM 单测用假实现，不触网）
    // ------------------------------------------------------------------

    internal interface Transport {
        /** 流式对话请求：返回完整回复文本；partial 回调累积全文。取消时抛 [TransportException] CANCELLED。 */
        fun stream(request: StreamRequest): String
        /** 非流式最小探活请求：返回 HTTP 状态；网络/TLS/DNS/超时抛 [TransportException]。 */
        fun probe(request: ProbeRequest): ProbeResponse
    }

    /** 取消令牌：切换配置 / stop() 时触发，用于断开旧连接。 */
    internal class Abort {
        @Volatile var cancelled: Boolean = false
            private set
        private val actions = CopyOnWriteArrayList<() -> Unit>()

        fun onCancel(action: () -> Unit) {
            actions += action
            if (cancelled) runCatching { action() }
        }

        fun cancel() {
            if (cancelled) return
            cancelled = true
            actions.forEach { runCatching { it() } }
        }
    }

    internal class StreamRequest(
        val session: Session,
        val body: ByteArray,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
        val totalTimeoutMs: Long,
        val startedNanos: Long,
        val partial: (String) -> Unit,
        val abort: Abort,
        /** 可选：流式/非流式 `tool_calls` 增量收集器（旧假 transport 不写它 = 无工具调用）。 */
        val toolCalls: ToolCallCollector? = null,
    )

    /** OpenAI tool_calls 增量（index 合并；name/id 取首个非空，arguments 累加）。 */
    internal data class ToolCallDelta(val index: Int, val id: String?, val name: String?, val arguments: String?)

    internal data class ToolCall(val id: String, val name: String, val arguments: String)

    /** 一轮响应里模型请求的工具调用收集器（HttpsTransport 的 parseRound 写入；假 transport 可直接 add）。 */
    internal class ToolCallCollector {
        private val deltas = ArrayList<ToolCallDelta>()

        @Synchronized fun add(d: ToolCallDelta) {
            deltas.add(d)
        }

        @Synchronized fun hasCalls(): Boolean = deltas.isNotEmpty()

        /** 按 index 合并增量（与鸿蒙 mergeToolCallDelta 语义一致；单轮最多保留 33 个槽位）。 */
        @Synchronized fun merged(): List<ToolCall> {
            val acc = ArrayList<ToolCall>()
            for (d in deltas) {
                var idx = if (d.index >= 0) d.index else acc.size
                if (idx > 32) idx = 32
                while (acc.size <= idx) acc.add(ToolCall("", "", ""))
                val cur = acc[idx]
                val id = if (!d.id.isNullOrEmpty()) d.id else cur.id
                val name = if (!d.name.isNullOrEmpty()) d.name else cur.name
                acc[idx] = ToolCall(id, name, cur.arguments + (d.arguments ?: ""))
            }
            return acc
        }
    }

    internal class ProbeRequest(
        val session: Session,
        val body: ByteArray,
        val connectTimeoutMs: Int,
        val readTimeoutMs: Int,
    )

    internal data class ProbeResponse(val code: Int, val contentType: String, val body: String)

    /** 传输层错误分类（不含任何请求头/密钥文本）。 */
    internal class TransportException(
        val kind: Kind,
        val httpCode: Int = 0,
        cause: Throwable? = null,
    ) : Exception(cause) {
        enum class Kind {
            TIMEOUT_CONNECT, TIMEOUT_READ, TIMEOUT_TOTAL, NETWORK, DNS, TLS, HTTP, FORMAT, CANCELLED, INVALID_ADDRESS
        }
    }

    enum class TestKind { OK, INVALID_INPUT, BUSY, HTTP, AUTH, TIMEOUT, DNS, TLS, NETWORK, FORMAT, CANCELLED, UNKNOWN }

    /** 连接测试结果：`message` 是可直接展示的中文文案，绝不包含密钥。 */
    data class TestResult(
        val ok: Boolean,
        val kind: TestKind,
        val message: String,
        val httpCode: Int = 0,
        val elapsedMs: Long = 0,
    )

    // ------------------------------------------------------------------
    // 校验常量与规则（错误文案不含密钥）
    // ------------------------------------------------------------------

    const val PROFILE_NAME_MAX = 40
    const val MODEL_MAX = 256
    const val TOKEN_MAX = 8192
    const val URL_MAX = 2048

    private const val CONNECT_TIMEOUT_MS = 12000
    private const val READ_TIMEOUT_MS = 30000
    private const val TOTAL_TIMEOUT_MS = 90000L
    private const val PROBE_CONNECT_TIMEOUT_MS = 8000
    private const val PROBE_READ_TIMEOUT_MS = 10000
    private const val PROBE_MAX_TOKENS = 8
    private const val PROBE_MAX_BODY = 65536
    private const val STOPPED = "已停止"

    // ------------------------------------------------------------------
    // 进程级状态
    // ------------------------------------------------------------------

    @Volatile private var session: Session? = null

    /** 加密持久化的 profile 列表（内存缓存；重启从本机加密存储恢复）。本地模式 / 仅本次覆盖时仍保留。 */
    @Volatile var profiles: Profiles? = null
        private set

    val enabled get() = session != null

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "livetts-cloud").apply { isDaemon = true; priority = Thread.NORM_PRIORITY - 1 }
    }
    private val busy = AtomicBoolean()
    val generating get() = busy.get()
    private val generation = AtomicLong(0)
    @Volatile private var current: Request? = null
    @Volatile private var backend: CloudProfileStore? = null
    @Volatile internal var transport: Transport = HttpsTransport
    private val testBusy = AtomicBoolean()
    val testing get() = testBusy.get()

    private val observers = CopyOnWriteArrayList<() -> Unit>()

    /**
     * 外部忙状态（本地模型生成 / 角色编排进行中）。这些路径无法被 CloudChat 安全作废，
     * 因此切换类操作会被拒绝并明确提示。单测由 [resetStateForTests] 置为 `{ false }`，
     * 避免在 JVM 单测里初始化依赖 Android Looper 的单例。
     */
    @Volatile internal var externalBusy: () -> Boolean = { ConversationController.busy || LlmSession.generating }

    @Volatile var restored = false
        private set
    /** 当前生效的会话是否来自已加密保存的配置（仅本次使用 / 本地模式为 false）。 */
    @Volatile var saved = false
        private set
    @Volatile var failed = false
        private set

    /** Keystore 暂时不可用标记：true 时 restore 允许重试（不清掉仍可恢复的配置）。 */
    @Volatile var keystoreUnavailable: Boolean = false
        private set

    val address get() = session?.endpoint.orEmpty()
    val modelName get() = session?.model.orEmpty()
    val hasKey get() = session?.token?.isNotEmpty() == true

    /** 当前生效的已保存配置 id；仅本次使用 / 本地模式 / 仅本次覆盖时为 null。 */
    val currentProfileId: String?
        get() = if (saved) profiles?.activeId?.takeIf { it.isNotEmpty() } else null

    /** 当前生效配置的自定义名称；仅本次使用 / 本地模式为空串（UI 显示模型名）。 */
    val currentProfileName: String
        get() = currentProfileId?.let { id -> profiles?.entries?.firstOrNull { it.id == id }?.displayName }.orEmpty()

    /** 当前接口主机名（仅用于 UI 展示，不含路径/密钥）。 */
    val currentEndpointHost: String
        get() = runCatching { URI(address).host.orEmpty() }.getOrDefault("")

    /** 仅供内部与单测断言当前会话（含 token）；绝不用于展示、日志或导出。 */
    internal fun activeSession(): Session? = session

    // ------------------------------------------------------------------
    // 观察者（UI 状态刷新用；回调线程 = 触发变更的线程）
    // ------------------------------------------------------------------

    fun addObserver(observer: () -> Unit): () -> Unit {
        observers += observer
        return { observers -= observer }
    }

    private fun notifyChanged() {
        observers.forEach { runCatching { it() } }
    }

    // ------------------------------------------------------------------
    // 校验
    // ------------------------------------------------------------------

    fun endpoint(raw: String): String {
        val text = raw.trim()
        if (text.isEmpty()) throw CloudProfileException("接口地址不能为空")
        if (text.length > URL_MAX) throw CloudProfileException("接口地址过长（最多 $URL_MAX 个字符）")
        val uri = try {
            URI(text.trimEnd('/'))
        } catch (_: Exception) {
            throw CloudProfileException("接口地址格式无效，请填写以 https:// 开头的完整地址")
        }
        if (uri.scheme != "https" || uri.host.isNullOrBlank() || uri.userInfo != null ||
            uri.query != null || uri.fragment != null
        ) {
            throw CloudProfileException("接口地址需以 https:// 开头，且不能包含账号、查询参数或 # 片段")
        }
        val clean = uri.toASCIIString()
        return if (clean.endsWith("/chat/completions")) clean else "$clean/chat/completions"
    }

    internal fun parseName(raw: String): String {
        val n = raw.trim()
        if (n.isEmpty()) throw CloudProfileException("配置名称不能为空")
        if (n.length > PROFILE_NAME_MAX) throw CloudProfileException("配置名称过长（最多 $PROFILE_NAME_MAX 个字符）")
        if (n.any { it.isISOControl() }) throw CloudProfileException("配置名称不能包含换行等控制字符")
        return n
    }

    internal fun parseModel(raw: String): String {
        val m = raw.trim()
        if (m.isEmpty()) throw CloudProfileException("模型名称不能为空")
        if (m.length > MODEL_MAX) throw CloudProfileException("模型名称过长（最多 $MODEL_MAX 个字符）")
        if (m.any { it.isISOControl() }) throw CloudProfileException("模型名称不能包含换行等控制字符")
        return m
    }

    internal fun parseKey(raw: String): String {
        val k = raw.trim()
        if (k.length > TOKEN_MAX) throw CloudProfileException("API Key 过长（最多 $TOKEN_MAX 个字符）")
        if (k.any { it.isISOControl() }) throw CloudProfileException("API Key 不能包含换行等控制字符")
        return k
    }

    fun profile(url: String, model: String, key: String): Session =
        Session(endpoint(url), parseModel(model), parseKey(key))

    /**
     * 旧版单配置解析。`reuse=true` 仅允许：旧会话存在、接口地址完全一致、未填新密钥。
     * **切换接口地址时绝不沿用旧密钥**（抛 [CloudProfileException]）。
     */
    fun resolve(old: Session?, url: String, model: String, key: String, reuse: Boolean): Session {
        if (!reuse) return profile(url, model, key)
        val next = endpoint(url)
        if (old == null) throw CloudProfileException("没有可复用的旧密钥，请重新填写 API Key")
        if (old.endpoint != next) throw CloudProfileException("接口地址已变更，不能沿用旧接口的 API Key，请重新填写")
        if (key.isNotBlank()) throw CloudProfileException("沿用旧密钥时不要同时填写新的 API Key")
        return profile(url, model, old.token)
    }

    private fun requireSessionChangeAllowed() {
        if (externalBusy()) throw IllegalStateException("当前正在回复或播放，请稍后再切换配置")
    }

    private fun notFound(): CloudProfileException = CloudProfileException("配置不存在或已删除")

    private fun newProfileId(existing: Set<String>): String {
        while (true) {
            val id = "p_" + UUID.randomUUID().toString().replace("-", "").take(12)
            if (id !in existing) return id
        }
    }

    // ------------------------------------------------------------------
    // 恢复 / 旧版单配置 API
    // ------------------------------------------------------------------

    @Synchronized fun restore(ctx: Context) {
        // 联网工具设置与全局隐私同意（DS-13 PrivacyConsent）在同一启动 IO 路径初始化；
        // 失败不影响云端配置恢复（CloudTools 保持默认关闭）。
        runCatching { CloudTools.init(ctx) }
        // Keystore 暂时不可用（设备锁定策略/瞬时故障）时允许下次启动重试恢复；
        // 只有确认密文损坏才清理。audit DS-06：不可误删仍可恢复的配置。
        if (restored && !keystoreUnavailable) return
        try {
            restoreFrom(CloudProfile(ctx).backend)
        } catch (_: Exception) {
            runCatching { CloudProfile(ctx).clearQuietly() }
            markCloudFailed()
            notifyChanged()
        }
    }

    /** 真实恢复逻辑（与单测共用）：密文损坏清理回退；Keystore 暂时不可用保留密文待重试。 */
    @Synchronized internal fun restoreFrom(store: CloudProfileStore) {
        if (restored && !keystoreUnavailable) return
        try {
            val p = store.read()
            profiles = p?.let { Profiles(it.activeId, it.profiles) }
            session = p?.active()
            saved = enabled
            failed = false
            keystoreUnavailable = false
            backend = store
        } catch (e: javax.crypto.AEADBadTagException) {
            // 密文被篡改或密钥已永久更换：不可恢复 → 清理后回退本地
            runCatching { store.clear() }
            markCloudFailed()
        } catch (e: org.json.JSONException) {
            // 解密成功但内容损坏：同样不可恢复
            runCatching { store.clear() }
            markCloudFailed()
        } catch (e: Exception) {
            // Keystore 暂时不可用：保留密文，安全回退本地，下次启动再尝试恢复
            keystoreUnavailable = true
            markCloudFailed()
        }
        restored = true
        notifyChanged()
    }

    private fun markCloudFailed() {
        failed = true
        session = null
        profiles = null
        saved = false
        restored = true
    }

    /**
     * 旧版单配置入口（兼容）。keep=true：保存为单条 "default" 配置并启用（会覆盖多配置列表，
     * 新 UI 不使用它）；keep=false：仅本次使用，**不写盘、不破坏已保存的多配置列表/active**。
     */
    @Synchronized fun connect(ctx: Context, url: String, model: String, key: String, keep: Boolean, reuse: Boolean) {
        if (!keep) {
            useOnce(url, model, key, reuse)
            return
        }
        requireSessionChangeAllowed()
        val next = resolve(session, url, model, key, reuse)
        val payload = CloudProfileStore.single(next)
        val store = CloudProfile(ctx).backend
        invalidateInFlight()
        try {
            store.write(payload)
        } catch (_: Exception) {
            // 持久化失败：不进入云端模式，避免无加密存储时明文保存或误发网络请求
            session = null
            profiles = null
            saved = false
            failed = true
            restored = true
            notifyChanged()
            return
        }
        profiles = Profiles(payload.activeId, payload.profiles)
        session = next
        saved = true
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
    }

    /** 仅本次使用：只在内存中生效，不写盘；已保存配置列表与 active 完全不变；进程退出即失效。 */
    @Synchronized fun useOnce(url: String, model: String, key: String, reuse: Boolean = false): Session {
        requireSessionChangeAllowed()
        val next = resolve(session, url, model, key, reuse)
        invalidateInFlight()
        session = next
        saved = false
        restored = true
        failed = false
        keystoreUnavailable = false
        notifyChanged()
        return next
    }

    /** 切回本地并清除全部云端配置（密文文件 + Keystore 条目）。 */
    @Synchronized fun disconnect(ctx: Context) {
        disconnect(CloudProfile(ctx).backend)
    }

    @Synchronized fun disconnect(store: CloudProfileStore) {
        requireSessionChangeAllowed()
        invalidateInFlight()
        var failure: Exception? = null
        try {
            store.clear()
        } catch (e: Exception) {
            failure = e
        }
        session = null
        profiles = null
        saved = false
        failed = false
        restored = true
        keystoreUnavailable = false
        backend = store
        notifyChanged()
        if (failure != null) throw failure
    }

    /** 旧版内存切换（兼容）：同时持久化 activeId（若已知加密存储），失败返回 false 且不改状态。 */
    @Synchronized fun useProfile(id: String): Boolean {
        val currentProfiles = profiles ?: return false
        val p = currentProfiles.entries.firstOrNull { it.id == id } ?: return false
        val store = backend
        if (store != null) {
            val payload = CloudProfileStore.Payload(id, currentProfiles.entries).normalized()
            return try {
                invalidateInFlight()
                store.write(payload)
                profiles = Profiles(payload.activeId, payload.profiles)
                session = payload.active() ?: return false
                saved = true
                restored = true
                failed = false
                backend = store
                notifyChanged()
                true
            } catch (_: Exception) {
                false
            }
        }
        invalidateInFlight()
        session = p.session
        saved = true
        restored = true
        notifyChanged()
        return true
    }

    /** 旧版整体保存入口（兼容）。新 UI 使用 add/update/delete/switchProfile。 */
    @Synchronized fun saveProfiles(ctx: Context, entries: List<Profile>, activeId: String) {
        saveProfiles(CloudProfile(ctx).backend, entries, activeId)
    }

    @Synchronized internal fun saveProfiles(store: CloudProfileStore, entries: List<Profile>, activeId: String) {
        requireSessionChangeAllowed()
        if (entries.isEmpty() || entries.none { it.id == activeId }) throw CloudProfileException("请选择要启用的配置")
        val normalizedEntries = entries.map {
            Profile(
                id = it.id.trim(),
                endpoint = endpoint(it.endpoint),
                model = parseModel(it.model),
                token = parseKey(it.token),
                name = it.name.trim().ifEmpty { parseModel(it.model) },
            )
        }
        if (normalizedEntries.any { it.id.isEmpty() }) throw CloudProfileException("配置标识不能为空")
        if (normalizedEntries.map { it.id }.toSet().size != normalizedEntries.size) throw CloudProfileException("配置标识重复")
        val payload = CloudProfileStore.Payload(activeId, normalizedEntries).normalized()
        if (payload.activeId != activeId) throw CloudProfileException("请选择要启用的配置")
        invalidateInFlight()
        store.write(payload)
        profiles = Profiles(payload.activeId, payload.profiles)
        session = payload.active()
        saved = session != null
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
    }

    // ------------------------------------------------------------------
    // 多模型配置 CRUD（全部经加密存储；失败不改内存态、异常文案不含密钥）
    // ------------------------------------------------------------------

    /** 新增配置。没有任何已保存配置时自动启用；`activate=true` 时保存并立即切换到它。 */
    @Synchronized fun addProfile(ctx: Context, name: String, url: String, model: String, key: String, activate: Boolean = false): Profile =
        addProfile(CloudProfile(ctx).backend, name, url, model, key, activate)

    @Synchronized fun addProfile(store: CloudProfileStore, name: String, url: String, model: String, key: String, activate: Boolean = false): Profile {
        val cleanName = parseName(name)
        val cleanModel = parseModel(model)
        val cleanKey = parseKey(key)
        val ep = endpoint(url)
        val existing = profiles?.entries.orEmpty()
        val p = Profile(newProfileId(existing.map { it.id }.toSet()), ep, cleanModel, cleanKey, cleanName)
        val doActivate = activate || existing.isEmpty()
        if (doActivate) {
            requireSessionChangeAllowed()
            invalidateInFlight()
        }
        val nextActive = if (doActivate) p.id else (profiles?.activeId ?: "")
        val payload = CloudProfileStore.Payload(nextActive, existing + p).normalized()
        store.write(payload)
        profiles = Profiles(payload.activeId, payload.profiles)
        if (doActivate) {
            session = payload.active()
            saved = session != null
        }
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
        return payload.profiles.first { it.id == p.id }
    }

    /**
     * 编辑配置。`name` 必填；`key == null` 表示沿用旧密钥——但仅当接口地址未变时才允许；
     * 接口地址变化时必须显式传入新密钥（否则抛 [CloudProfileException]，禁止跨接口复用旧密钥）。
     * `key = ""` 表示明确清空密钥（无需密钥的兼容服务）。
     */
    @Synchronized fun updateProfile(ctx: Context, id: String, name: String, url: String, model: String, key: String? = null): Profile =
        updateProfile(CloudProfile(ctx).backend, id, name, url, model, key)

    @Synchronized fun updateProfile(store: CloudProfileStore, id: String, name: String, url: String, model: String, key: String? = null): Profile {
        val entries = profiles?.entries ?: throw notFound()
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) throw notFound()
        val old = entries[index]
        val cleanName = parseName(name)
        val ep = endpoint(url)
        val cleanModel = parseModel(model)
        val newToken = when {
            key != null -> parseKey(key)
            ep == old.endpoint -> old.token
            else -> throw CloudProfileException("接口地址已变更，必须重新填写该接口的 API Key，不能沿用旧接口的密钥")
        }
        val updated = old.copy(name = cleanName, endpoint = ep, model = cleanModel, token = newToken)
        val list = entries.toMutableList().also { it[index] = updated }
        val wasSavedActive = currentProfileId == id
        val sessionChanged = updated.session != old.session
        val payload = CloudProfileStore.Payload(
            activeId = if (wasSavedActive) id else (profiles?.activeId ?: ""),
            profiles = list,
        ).normalized()
        if (wasSavedActive && sessionChanged) {
            requireSessionChangeAllowed()
            invalidateInFlight()
            store.write(payload)
            profiles = Profiles(payload.activeId, payload.profiles)
            session = updated.session
            saved = true
        } else {
            val keepSession = session
            val keepSaved = saved
            store.write(payload)
            profiles = Profiles(payload.activeId, payload.profiles)
            session = keepSession
            saved = keepSaved
        }
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
        return payload.profiles.first { it.id == id }
    }

    /** 重命名（只改显示名，不改变当前生效的会话/密钥，也不会作废进行中的请求）。 */
    @Synchronized fun renameProfile(ctx: Context, id: String, name: String): Profile =
        renameProfile(CloudProfile(ctx).backend, id, name)

    @Synchronized fun renameProfile(store: CloudProfileStore, id: String, name: String): Profile {
        val currentProfiles = profiles ?: throw notFound()
        val entries = currentProfiles.entries
        val index = entries.indexOfFirst { it.id == id }
        if (index < 0) throw notFound()
        val cleanName = parseName(name)
        val renamed = entries[index].copy(name = cleanName)
        val list = entries.toMutableList().also { it[index] = renamed }
        val payload = CloudProfileStore.Payload(currentProfiles.activeId, list).normalized()
        val keepSession = session
        val keepSaved = saved
        store.write(payload)
        profiles = Profiles(payload.activeId, payload.profiles)
        session = keepSession
        saved = keepSaved
        restored = true
        backend = store
        notifyChanged()
        return payload.profiles.first { it.id == id }
    }

    /**
     * 复制配置：新 id、名称加「 副本」后缀；同 endpoint/model，密钥只在**同一接口**内复制。
     * 不改变当前生效的配置，也不会让副本自动成为 active。
     */
    @Synchronized fun duplicateProfile(ctx: Context, id: String): Profile =
        duplicateProfile(CloudProfile(ctx).backend, id)

    @Synchronized fun duplicateProfile(store: CloudProfileStore, id: String): Profile {
        val currentProfiles = profiles ?: throw notFound()
        val entries = currentProfiles.entries
        val source = entries.firstOrNull { it.id == id } ?: throw notFound()
        val base = source.displayName.take(PROFILE_NAME_MAX - 3)
        val copy = source.copy(id = newProfileId(entries.map { it.id }.toSet()), name = "$base 副本")
        val payload = CloudProfileStore.Payload(currentProfiles.activeId, entries + copy).normalized()
        val keepSession = session
        val keepSaved = saved
        store.write(payload)
        profiles = Profiles(payload.activeId, payload.profiles)
        session = keepSession
        saved = keepSaved
        restored = true
        backend = store
        notifyChanged()
        return payload.profiles.first { it.id == copy.id }
    }

    /**
     * 删除配置（持久化）。删的是当前生效配置时：回退到剩余第一条并立即切换；没有剩余则回到本地
     * 并清除密文与 Keystore 条目。删非当前配置不影响正在生效的会话（含仅本次 / 本地模式）。
     */
    @Synchronized fun deleteProfile(ctx: Context, id: String) {
        deleteProfile(CloudProfile(ctx).backend, id)
    }

    @Synchronized fun deleteProfile(store: CloudProfileStore, id: String) {
        val currentProfiles = profiles ?: throw notFound()
        val entries = currentProfiles.entries
        if (entries.none { it.id == id }) throw notFound()
        val remaining = entries.filterNot { it.id == id }
        val runtimeUsesDeleted = currentProfileId == id
        val nextActive = when {
            remaining.isEmpty() -> ""
            currentProfiles.activeId.isEmpty() -> ""
            currentProfiles.activeId != id -> currentProfiles.activeId
            else -> remaining.first().id
        }
        if (remaining.isEmpty()) {
            if (runtimeUsesDeleted) {
                requireSessionChangeAllowed()
                invalidateInFlight()
                store.clear()
                profiles = null
                session = null
                saved = false
            } else {
                // 仅本次 / 本地模式：去掉最后一条已保存配置，运行时状态不受影响
                store.clear()
                profiles = null
            }
        } else {
            val payload = CloudProfileStore.Payload(nextActive, remaining).normalized()
            if (runtimeUsesDeleted) {
                requireSessionChangeAllowed()
                invalidateInFlight()
                store.write(payload)
                profiles = Profiles(payload.activeId, payload.profiles)
                session = payload.active()
                saved = session != null
            } else {
                val keepSession = session
                val keepSaved = saved
                store.write(payload)
                profiles = Profiles(payload.activeId, payload.profiles)
                session = keepSession
                saved = keepSaved
            }
        }
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
    }

    /**
     * 切换到已保存配置：立即生效 + 持久化 activeId（重启恢复）。切换会作废并断开进行中的云端请求；
     * 本地模型生成 / 角色编排进行中时拒绝并提示（抛 IllegalStateException）。
     */
    @Synchronized fun switchProfile(ctx: Context, id: String): Session = switchProfile(CloudProfile(ctx).backend, id)

    @Synchronized fun setActive(ctx: Context, id: String): Session = switchProfile(ctx, id)

    @Synchronized fun switchProfile(store: CloudProfileStore, id: String): Session {
        val currentProfiles = profiles ?: throw notFound()
        val target = currentProfiles.entries.firstOrNull { it.id == id } ?: throw notFound()
        if (currentProfileId == id) return target.session
        requireSessionChangeAllowed()
        invalidateInFlight()
        val payload = CloudProfileStore.Payload(id, currentProfiles.entries).normalized()
        store.write(payload)
        profiles = Profiles(payload.activeId, payload.profiles)
        session = payload.active()
        saved = session != null
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
        return target.session
    }

    /**
     * 切回本地模型模式，但**保留已保存配置**：session 置空，activeId 持久化为空串（重启仍为本地），
     * 已保存的配置列表原样保留，可随时再切回任一配置。清除配置请用 [disconnect]。
     */
    @Synchronized fun useLocal(ctx: Context) {
        useLocal(CloudProfile(ctx).backend)
    }

    @Synchronized fun useLocal(store: CloudProfileStore) {
        requireSessionChangeAllowed()
        invalidateInFlight()
        val currentProfiles = profiles
        val list = currentProfiles?.entries.orEmpty()
        if (list.isEmpty()) {
            if (currentProfiles != null) {
                store.clear()
                profiles = null
            }
            session = null
            saved = false
            restored = true
            failed = false
            backend = store
            notifyChanged()
            return
        }
        val payload = CloudProfileStore.Payload("", list).normalized()
        store.write(payload)
        profiles = Profiles(payload.activeId, payload.profiles)
        session = null
        saved = false
        restored = true
        failed = false
        keystoreUnavailable = false
        backend = store
        notifyChanged()
    }

    /** 内存中的已保存配置列表（不触盘、不触网，可在主线程调用）。 */
    fun listProfiles(): List<Profile> = profiles?.entries.orEmpty()

    /** 从加密存储读取已保存配置（**IO 线程调用**；不改内存态、不触网；Keystore 失败时抛异常）。 */
    fun readSavedProfiles(store: CloudProfileStore): Profiles? =
        store.read()?.let { Profiles(it.activeId, it.profiles) }

    fun readSavedProfiles(ctx: Context): Profiles? = readSavedProfiles(CloudProfile(ctx).backend)

    // ------------------------------------------------------------------
    // 连接测试（不修改 active 会话 / 已保存配置；防并发重复测试；不触发网络日志）
    // ------------------------------------------------------------------

    /** 测试表单里尚未保存的地址/模型/密钥（不做任何保存）。 */
    fun testDraft(url: String, model: String, key: String): TestResult {
        val config = try {
            profile(url, model, key)
        } catch (e: CloudProfileException) {
            return TestResult(false, TestKind.INVALID_INPUT, e.message ?: "请检查接口地址、模型名称与 API Key")
        } catch (_: Exception) {
            return TestResult(false, TestKind.INVALID_INPUT, "请检查接口地址、模型名称与 API Key")
        }
        return runProbe(config)
    }

    /** 测试一条已保存配置（从加密存储读取，不依赖也不修改当前会话）。 */
    fun testProfile(ctx: Context, id: String): TestResult = testProfile(CloudProfile(ctx).backend, id)

    fun testProfile(store: CloudProfileStore, id: String): TestResult {
        val p = try {
            store.read()?.profiles?.firstOrNull { it.id == id }
        } catch (_: Exception) {
            null
        } ?: return TestResult(false, TestKind.INVALID_INPUT, "无法读取该配置，请确认它仍然存在")
        return runProbe(p.session)
    }

    fun testProfile(profile: Profile): TestResult = runProbe(profile.session)

    /**
     * 测试「编辑中但尚未保存」的配置（不写盘、不改 active）。
     * `key == null` 表示沿用该配置已保存的密钥——仅当接口地址未变时允许（同端点），
     * 接口地址变化时返回 INVALID_INPUT 明确要求重新填写；密钥只在内存中传给传输层，不回显给 UI。
     */
    fun testEdit(ctx: Context, id: String, url: String, model: String, key: String?): TestResult {
        return testEdit(CloudProfile(ctx).backend, id, url, model, key)
    }

    fun testEdit(store: CloudProfileStore, id: String, url: String, model: String, key: String?): TestResult {
        val saved = try {
            store.read()?.profiles?.firstOrNull { it.id == id }
        } catch (_: Exception) {
            null
        } ?: return TestResult(false, TestKind.INVALID_INPUT, "无法读取该配置，请确认它仍然存在")
        val config = try {
            val ep = endpoint(url)
            val m = parseModel(model)
            val token = when {
                key != null -> parseKey(key)
                ep == saved.endpoint -> saved.token
                else -> throw CloudProfileException("接口地址已变更，必须重新填写该接口的 API Key，不能沿用旧接口的密钥")
            }
            Session(ep, m, token)
        } catch (e: CloudProfileException) {
            return TestResult(false, TestKind.INVALID_INPUT, e.message ?: "请检查配置内容")
        }
        return runProbe(config)
    }

    private fun runProbe(config: Session): TestResult {
        if (!testBusy.compareAndSet(false, true)) {
            return TestResult(false, TestKind.BUSY, "已有连接测试在进行中，请稍候")
        }
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        try {
            val body = JSONObject()
                .put("model", config.model)
                .put("messages", JSONArray().put(JSONObject().put("role", "user").put("content", "ping")))
                .put("max_tokens", PROBE_MAX_TOKENS)
                .put("stream", false)
                .toString().toByteArray(Charsets.UTF_8)
            val response = transport.probe(
                ProbeRequest(config, body, PROBE_CONNECT_TIMEOUT_MS, PROBE_READ_TIMEOUT_MS),
            )
            val ms = elapsed()
            return classifyProbe(response, ms)
        } catch (e: TransportException) {
            val ms = elapsed()
            val kind: TestKind
            val message: String
            when (e.kind) {
                TransportException.Kind.TIMEOUT_CONNECT -> {
                    kind = TestKind.TIMEOUT
                    message = "连接超时（${PROBE_CONNECT_TIMEOUT_MS / 1000} 秒内未建立连接），请检查网络与接口地址"
                }
                TransportException.Kind.TIMEOUT_READ, TransportException.Kind.TIMEOUT_TOTAL -> {
                    kind = TestKind.TIMEOUT
                    message = "读取超时（${PROBE_READ_TIMEOUT_MS / 1000} 秒内没有响应），请稍后重试"
                }
                TransportException.Kind.DNS -> {
                    kind = TestKind.DNS
                    message = "域名解析失败，请检查接口地址与网络"
                }
                TransportException.Kind.TLS -> {
                    kind = TestKind.TLS
                    message = "TLS 校验失败：证书无效或系统时间不正确"
                }
                TransportException.Kind.HTTP -> {
                    kind = if (e.httpCode == 401 || e.httpCode == 403) TestKind.AUTH else TestKind.HTTP
                    message = httpMessage(e.httpCode)
                }
                TransportException.Kind.FORMAT -> {
                    kind = TestKind.FORMAT
                    message = "接口响应格式异常，请确认其兼容 OpenAI Chat Completions"
                }
                TransportException.Kind.CANCELLED -> {
                    kind = TestKind.CANCELLED
                    message = "测试已取消"
                }
                TransportException.Kind.INVALID_ADDRESS -> {
                    kind = TestKind.INVALID_INPUT
                    message = "接口地址无效，请填写以 https:// 开头的地址"
                }
                TransportException.Kind.NETWORK -> {
                    kind = TestKind.NETWORK
                    message = "网络连接失败，请检查网络后重试"
                }
            }
            return TestResult(false, kind, message, e.httpCode, ms)
        } catch (_: Exception) {
            return TestResult(false, TestKind.UNKNOWN, "连接测试失败，请稍后重试", 0, elapsed())
        } finally {
            testBusy.set(false)
        }
    }

    private fun httpMessage(code: Int): String = when (code) {
        401, 403 -> "鉴权失败（HTTP $code）：请检查 API Key 是否正确、是否有该模型的权限"
        404 -> "接口不存在（HTTP 404）：请检查地址是否包含 /v1，且服务兼容 OpenAI Chat Completions"
        429 -> "请求被限流或额度不足（HTTP 429），请稍后重试"
        in 500..599 -> "服务暂时不可用（HTTP $code），请稍后重试"
        else -> "服务返回 HTTP $code，请检查接口地址、模型名称与 API Key"
    }

    private fun classifyProbe(response: ProbeResponse, ms: Long): TestResult {
        if (response.code !in 200..299) {
            val kind = if (response.code == 401 || response.code == 403) TestKind.AUTH else TestKind.HTTP
            return TestResult(false, kind, httpMessage(response.code), response.code, ms)
        }
        val root = try {
            JSONObject(response.body)
        } catch (_: Exception) {
            return TestResult(false, TestKind.FORMAT, "接口响应不是有效的 JSON，请确认其兼容 OpenAI Chat Completions", response.code, ms)
        }
        if (root.has("error") && !root.isNull("error")) {
            // 不回显服务端原文（可能包含请求信息），只给出可操作提示
            return TestResult(false, TestKind.FORMAT, "接口返回错误（HTTP ${response.code}），请检查模型名称与 API Key", response.code, ms)
        }
        val choices = root.optJSONArray("choices")
        val first = choices?.optJSONObject(0)
        if (first == null || (first.optJSONObject("message") == null && first.optJSONObject("delta") == null)) {
            return TestResult(false, TestKind.FORMAT, "接口响应缺少 choices/message，请确认其兼容 OpenAI Chat Completions", response.code, ms)
        }
        return TestResult(true, TestKind.OK, "连接成功 · HTTP ${response.code} · ${ms}ms", response.code, ms)
    }

    // ------------------------------------------------------------------
    // 生成 / 请求隔离
    // ------------------------------------------------------------------

    private class Request(
        val generation: Long,
        val session: Session,
        val listener: LlmSession.GenerateListener,
        val abort: Abort = Abort(),
    )

    private fun isCurrent(req: Request): Boolean = req.generation == generation.get() && !req.abort.cancelled

    /** 使进行中的云端请求失效并断开：旧 generation 的 partial 被丢弃，最终只回调一次「已停止」。 */
    private fun invalidateInFlight() {
        generation.incrementAndGet()
        current?.abort?.cancel()
    }

    /** 停止当前云端生成（用户点「停止」/ 超时）。旧 worker 退出时回调一次 onDone(error="已停止", raw="")。 */
    @Synchronized fun stop() {
        generation.incrementAndGet()
        current?.abort?.cancel()
    }

    /** 仅供 JVM 单测：切回本地（清运行时会话，不触盘），用于验证 IntentRouter 的在线门控。 */
    @Synchronized internal fun useLocalForTests() {
        invalidateInFlight()
        session = null
        saved = false
    }

    /** 仅供 JVM 单测重置进程级内存态，模拟进程重启；同时清掉 busy / 取消令牌 / 传输层等可残留状态。 */
    @Synchronized internal fun resetStateForTests() {
        generation.incrementAndGet()
        current?.abort?.cancel()
        current = null
        session = null
        profiles = null
        restored = false
        saved = false
        failed = false
        keystoreUnavailable = false
        backend = null
        busy.set(false)
        testBusy.set(false)
        transport = HttpsTransport
        externalBusy = { false }
        observers.clear()
        // 联网工具进程级状态（配置/注入 transport/日志/地区/城市缓存）一并复位，避免测试顺序污染
        runCatching { CloudTools.resetForTests() }
    }

    fun parse(reader: BufferedReader, stream: Boolean, partial: (String) -> Unit): String =
        parseRound(reader, stream, partial, null)

    /**
     * 解析一轮响应（流式 SSE 或整包 JSON）：content 增量走 [partial]（累积全文），
     * `choices[0].(delta|message).tool_calls` 增量写入 [toolCalls]（index 合并）。
     * 纯工具调用轮（content 为空但有 tool_calls）返回 ""；既无内容也无 tool_calls 仍按旧语义抛错（FORMAT）。
     */
    internal fun parseRound(
        reader: BufferedReader,
        stream: Boolean,
        partial: (String) -> Unit,
        toolCalls: ToolCallCollector?,
    ): String {
        val answer = StringBuilder()
        fun consume(payload: String) {
            val root = JSONObject(payload)
            if (root.has("error")) throw IOException("API error")
            val item = root.optJSONArray("choices")?.optJSONObject(0) ?: return
            val message = item.optJSONObject("delta") ?: item.optJSONObject("message") ?: return
            val part = message.opt("content") as? String
            if (part != null) {
                require(answer.length + part.length <= 16384)
                if (part.isNotEmpty()) {
                    answer.append(part)
                    partial(answer.toString())
                }
            }
            val calls = message.optJSONArray("tool_calls")
            if (calls != null && toolCalls != null) {
                for (i in 0 until calls.length()) {
                    val tc = calls.optJSONObject(i) ?: continue
                    val fn = tc.optJSONObject("function")
                    toolCalls.add(
                        ToolCallDelta(
                            index = if (tc.has("index")) tc.optInt("index", i) else i,
                            id = tc.optString("id", "").ifEmpty { null },
                            name = fn?.optString("name", "")?.ifEmpty { null },
                            arguments = fn?.optString("arguments", "") ?: "",
                        ),
                    )
                }
            }
        }
        if (!stream) consume(reader.readText()) else {
            val data = mutableListOf<String>()
            while (true) {
                val line = reader.readLine()
                if (line.isNullOrEmpty()) {
                    val event = data.joinToString("\n").trim()
                    data.clear()
                    if (event == "[DONE]") break
                    if (event.isNotBlank()) consume(event)
                    if (line == null) break
                } else if (line.startsWith("data:")) data += line.removePrefix("data:").trimStart()
            }
        }
        val text = answer.toString()
        if (text.isBlank() && toolCalls?.hasCalls() != true) require(text.isNotBlank())
        return text
    }

    private fun msg(role: String, text: String) = JSONObject().put("role", role).put("content", text)

    private const val FORMAT_SUFFIX = "\n只输出一句日语和中文翻译，格式：日本語|||中文。"
    private const val MAX_TOOL_ROUNDS = 2
    private const val MAX_CALLS_PER_ROUND = 6

    private fun buildChatBody(model: String, system: String, user: String): ByteArray {
        val messages = JSONArray()
            .put(msg("system", system + FORMAT_SUFFIX))
            .put(msg("user", user))
        return JSONObject().put("model", model).put("messages", messages)
            .put("stream", true).put("max_tokens", 384).toString().toByteArray(Charsets.UTF_8)
    }

    /** 带 tools / tool 消息的请求体（tools 仅在 function calling 模式传入；不含任何 Key）。 */
    private fun buildToolBody(model: String, messages: JSONArray, tools: JSONArray?): ByteArray {
        val root = JSONObject().put("model", model).put("messages", messages).put("stream", true).put("max_tokens", 384)
        if (tools != null && tools.length() > 0) root.put("tools", tools)
        return root.toString().toByteArray(Charsets.UTF_8)
    }

    /** 提示词注入模式的消息：system（人设+格式+工具说明）→ 工具 system 消息（tool 转 system）→ user。 */
    private fun buildPromptMessages(baseSystem: String, ctx: CloudToolLlmContext?, user: String): JSONArray {
        val arr = JSONArray()
        arr.put(msg("system", baseSystem + "\n\n" + CloudTools.buildToolPromptBlock(CloudTools.TOOL_MODE_PROMPT, true)))
        if (ctx != null) {
            for (m in ctx.messages) {
                val role = if (m.role == "tool") "system" else m.role
                arr.put(JSONObject().put("role", role).put("content", m.content))
            }
        }
        arr.put(msg("user", user))
        return arr
    }

    /** 首轮带 tools 请求失败且尚未吐字时，是否值得降级为提示词注入模式（端点不支持 tools 的常见表现）。 */
    private fun shouldDegradeToolsFailure(e: TransportException): Boolean = when (e.kind) {
        TransportException.Kind.HTTP -> e.httpCode == 400 || e.httpCode == 404 || e.httpCode == 422 || e.httpCode == 500 || e.httpCode == 501
        TransportException.Kind.FORMAT -> true
        else -> false
    }

    private fun toolDiag(msg: String) {
        // 只记工具名/轮次/成功与否：不记参数（城市/词条/算式/金额）与工具结果内容；也不记 Key
        runCatching { CloudTools.debugLog(msg) }
    }

    private fun streamRound(
        req: Request,
        body: ByteArray,
        collector: ToolCallCollector?,
        start: Long,
        onPartial: (String) -> Unit,
    ): String = transport.stream(
        StreamRequest(
            session = req.session,
            body = body,
            connectTimeoutMs = CONNECT_TIMEOUT_MS,
            readTimeoutMs = READ_TIMEOUT_MS,
            totalTimeoutMs = TOTAL_TIMEOUT_MS,
            startedNanos = start,
            partial = { text ->
                // 切换 / 停止后到达的旧 partial 直接丢弃（抛 CANCELLED 让传输层尽快结束）
                if (!isCurrent(req)) throw TransportException(TransportException.Kind.CANCELLED)
                if ((System.nanoTime() - start) / 1_000_000 > TOTAL_TIMEOUT_MS) {
                    throw TransportException(TransportException.Kind.TIMEOUT_TOTAL)
                }
                onPartial(text)
            },
            abort = req.abort,
            toolCalls = collector,
        ),
    )

    @Synchronized fun generate(system: String, user: String, listener: LlmSession.GenerateListener): Boolean {
        val config = session ?: return false
        if (failed) return false
        if (!busy.compareAndSet(false, true)) return false
        val req = Request(generation.incrementAndGet(), config, listener)
        current = req
        worker.execute { runRequest(req, system, user) }
        return true
    }

    private fun runRequest(req: Request, system: String, user: String) {
        val start = System.nanoTime()
        fun elapsed() = (System.nanoTime() - start) / 1_000_000
        var first = 0L
        var result = ""
        var failure: String? = null
        try {
            val baseSystem = system + FORMAT_SUFFIX
            val mode = CloudTools.toolMode()
            val toolDefs = if (CloudTools.isEnabled() && mode != CloudTools.TOOL_MODE_OFF) CloudTools.enabledToolDefinitions() else JSONArray()
            val toolsAvailable = toolDefs.length() > 0
            fun forward(text: String) {
                if (first == 0L) first = elapsed()
                req.listener.onPartial(text)
            }
            if (!toolsAvailable) {
                // 未开启联网工具 / 模式 off / 无启用工具：完全保持旧行为（不带 tools、不注入工具上下文）
                val body = buildChatBody(req.session.model, system, user)
                result = streamRound(req, body, null, start) { forward(it) }
                if (!isCurrent(req)) {
                    result = ""
                    failure = STOPPED
                } else if (elapsed() > TOTAL_TIMEOUT_MS) {
                    result = ""
                    failure = generateFailureMessage(TransportException(TransportException.Kind.TIMEOUT_TOTAL))
                }
            } else if (mode == CloudTools.TOOL_MODE_PROMPT) {
                // 仅提示词注入：不发送 tools，先在 worker 线程执行工具，把 system/tool 文本插到 user 之前
                val ctx = runCatching { CloudTools.prepareLlmContext(user) }.getOrNull()
                val body = buildToolBody(req.session.model, buildPromptMessages(baseSystem, ctx, user), null)
                result = streamRound(req, body, null, start) { forward(it) }
                if (!isCurrent(req)) {
                    result = ""
                    failure = STOPPED
                } else if (elapsed() > TOTAL_TIMEOUT_MS) {
                    result = ""
                    failure = generateFailureMessage(TransportException(TransportException.Kind.TIMEOUT_TOTAL))
                }
            } else {
                // auto：OpenAI tools（function calling）循环；最多 2 轮工具，之后发不带 tools 的最终回答请求；
                // 首轮 tools 请求失败且尚未吐字 → 降级为提示词注入重试一次。
                val messages = JSONArray()
                    .put(msg("system", baseSystem + "\n\n" + CloudTools.buildToolPromptBlock(CloudTools.TOOL_MODE_AUTO, true)))
                    .put(msg("user", user))
                var roundsLeft = MAX_TOOL_ROUNDS
                var roundIndex = 0
                while (true) {
                    if (!isCurrent(req)) {
                        result = ""
                        failure = STOPPED
                        break
                    }
                    val useTools = roundsLeft > 0
                    val collector = ToolCallCollector()
                    val roundBody = buildToolBody(req.session.model, messages, if (useTools) toolDefs else null)
                    val roundText: String
                    try {
                        roundText = streamRound(req, roundBody, collector, start) { forward(it) }
                    } catch (e: TransportException) {
                        if (!isCurrent(req) || e.kind == TransportException.Kind.CANCELLED) {
                            result = ""
                            failure = STOPPED
                            break
                        }
                        if (roundIndex == 0 && first == 0L && shouldDegradeToolsFailure(e)) {
                            // 降级：提示词注入模式重试一次（不带 tools）
                            val ctx = runCatching { CloudTools.prepareLlmContext(user) }.getOrNull()
                            val body = buildToolBody(req.session.model, buildPromptMessages(baseSystem, ctx, user), null)
                            result = streamRound(req, body, null, start) { forward(it) }
                            if (!isCurrent(req)) {
                                result = ""
                                failure = STOPPED
                            } else if (elapsed() > TOTAL_TIMEOUT_MS) {
                                result = ""
                                failure = generateFailureMessage(TransportException(TransportException.Kind.TIMEOUT_TOTAL))
                            }
                            break
                        }
                        throw e
                    }
                    if (!isCurrent(req)) {
                        result = ""
                        failure = STOPPED
                        break
                    }
                    if (elapsed() > TOTAL_TIMEOUT_MS) {
                        result = ""
                        failure = generateFailureMessage(TransportException(TransportException.Kind.TIMEOUT_TOTAL))
                        break
                    }
                    val calls = collector.merged()
                    if (!useTools || calls.isEmpty()) {
                        if (roundText.isBlank()) {
                            if (roundIndex == 0 && first == 0L) {
                                // 首轮既无内容也无 tool_calls：按“端点不支持 tools/空回复”降级为提示词注入
                                val ctx = runCatching { CloudTools.prepareLlmContext(user) }.getOrNull()
                                val body = buildToolBody(req.session.model, buildPromptMessages(baseSystem, ctx, user), null)
                                result = streamRound(req, body, null, start) { forward(it) }
                                if (!isCurrent(req)) {
                                    result = ""
                                    failure = STOPPED
                                } else if (elapsed() > TOTAL_TIMEOUT_MS) {
                                    result = ""
                                    failure = generateFailureMessage(TransportException(TransportException.Kind.TIMEOUT_TOTAL))
                                }
                                break
                            }
                            throw TransportException(TransportException.Kind.FORMAT)
                        }
                        result = roundText
                        break
                    }
                    // 执行工具（单轮最多 MAX_CALLS_PER_ROUND 个；参数/结果不进日志）
                    val executed = JSONArray()
                    val toolMsgs = ArrayList<JSONObject>()
                    val limit = minOf(calls.size, MAX_CALLS_PER_ROUND)
                    var stopped = false
                    for (i in 0 until limit) {
                        val call = calls[i]
                        val name = call.name.trim()
                        val id = call.id.ifEmpty { "call_${roundIndex}_$i" }
                        executed.put(
                            JSONObject().put("id", id).put("type", "function")
                                .put("function", JSONObject().put("name", name).put("arguments", call.arguments)),
                        )
                        val toolResult: CloudToolChatResult? = try {
                            CloudTools.executeToolCall(name, call.arguments)
                        } catch (_: Exception) {
                            null
                        }
                        val content = when {
                            toolResult == null -> "工具不可用或参数无效（${name.ifEmpty { "unknown" }}）；请如实说明无法查询，不要编造。"
                            toolResult.ok -> toolResult.summary + "\n来源: " + toolResult.source
                            else -> "工具查询失败: " + (toolResult.error.ifEmpty { "unknown" }) + "\n用户中文提示: " + toolResult.zh
                        }
                        toolMsgs.add(JSONObject().put("role", "tool").put("tool_call_id", id).put("content", content))
                        toolDiag("cloudllm: tool round=$roundIndex name=${name.ifEmpty { "unknown" }} ok=${toolResult != null && toolResult.ok}")
                        if (!isCurrent(req)) {
                            result = ""
                            failure = STOPPED
                            stopped = true
                            break
                        }
                    }
                    if (stopped) break
                    messages.put(JSONObject().put("role", "assistant").put("content", "").put("tool_calls", executed))
                    for (m in toolMsgs) messages.put(m)
                    roundsLeft--
                    roundIndex++
                }
            }
        } catch (e: TransportException) {
            result = ""
            failure = if (!isCurrent(req) || e.kind == TransportException.Kind.CANCELLED) STOPPED
            else generateFailureMessage(e)
        } catch (e: Exception) {
            result = ""
            failure = if (!isCurrent(req)) STOPPED else "云端连接或回复异常，请稍后重试"
        } finally {
            if (current === req) current = null
            busy.set(false)
            // 每个请求恰好一次 onDone；旧 generation 只会得到 error="已停止" 且 raw=""，不会污染新会话
            runCatching { req.listener.onDone(LlmSession.GenerateResult(result, failure, "cloud", first, elapsed())) }
        }
    }

    private fun generateFailureMessage(e: TransportException): String = when (e.kind) {
        TransportException.Kind.TIMEOUT_CONNECT -> "连接云端超时，请检查网络或接口地址"
        TransportException.Kind.TIMEOUT_READ, TransportException.Kind.TIMEOUT_TOTAL -> "云端响应超时，请检查网络或稍后重试"
        TransportException.Kind.DNS -> "无法解析云端域名，请检查接口地址与网络"
        TransportException.Kind.TLS -> "云端连接失败：TLS 校验未通过"
        TransportException.Kind.HTTP -> when (e.httpCode) {
            401, 403 -> "云端鉴权失败（HTTP ${e.httpCode}），请检查 API Key"
            404 -> "云端接口地址不存在（HTTP ${e.httpCode}），请检查接口地址"
            else -> "云端返回 HTTP ${e.httpCode}，请检查地址、模型与密钥"
        }
        TransportException.Kind.FORMAT -> "云端回复格式异常，请检查接口是否兼容 OpenAI"
        TransportException.Kind.CANCELLED -> STOPPED
        TransportException.Kind.INVALID_ADDRESS -> "接口地址无效，请检查云端配置"
        TransportException.Kind.NETWORK -> "云端连接异常，请检查网络后重试"
    }

    // ------------------------------------------------------------------
    // 真实传输层：HttpsURLConnection（不跟随重定向、不关闭 TLS 校验、不打印任何请求头）
    // ------------------------------------------------------------------

    private object HttpsTransport : Transport {
        private fun open(session: Session, connectTimeoutMs: Int, readTimeoutMs: Int, abort: Abort?): HttpsURLConnection {
            val conn = try {
                URI(session.endpoint).toURL().openConnection() as HttpsURLConnection
            } catch (_: Exception) {
                throw TransportException(TransportException.Kind.INVALID_ADDRESS)
            }
            abort?.onCancel { Thread { runCatching { conn.disconnect() } }.start() }
            conn.connectTimeout = connectTimeoutMs
            conn.readTimeout = readTimeoutMs
            conn.instanceFollowRedirects = false
            conn.requestMethod = "POST"
            conn.doOutput = true
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("Accept", "application/json, text/event-stream")
            if (session.token.isNotEmpty()) conn.setRequestProperty("Authorization", "Bearer " + session.token)
            return conn
        }

        private fun send(conn: HttpsURLConnection, body: ByteArray) {
            try {
                conn.outputStream.use { it.write(body) }
            } catch (e: IOException) {
                throw mapIo(e, connectPhase = true)
            }
        }

        private fun mapIo(e: IOException, connectPhase: Boolean): TransportException = when (e) {
            is SocketTimeoutException -> TransportException(
                if (connectPhase) TransportException.Kind.TIMEOUT_CONNECT else TransportException.Kind.TIMEOUT_READ,
                cause = e,
            )
            is UnknownHostException -> TransportException(TransportException.Kind.DNS, cause = e)
            is SSLException -> TransportException(TransportException.Kind.TLS, cause = e)
            else -> TransportException(TransportException.Kind.NETWORK, cause = e)
        }

        override fun stream(request: StreamRequest): String {
            val conn = open(request.session, request.connectTimeoutMs, request.readTimeoutMs, request.abort)
            try {
                send(conn, request.body)
                val code = try {
                    conn.responseCode
                } catch (e: IOException) {
                    throw mapIo(e, connectPhase = false)
                }
                if (code !in 200..299) throw TransportException(TransportException.Kind.HTTP, httpCode = code)
                try {
                    return conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        parseRound(reader, conn.contentType.orEmpty().contains("event-stream", true), { text ->
                            if (request.abort.cancelled) throw TransportException(TransportException.Kind.CANCELLED)
                            if ((System.nanoTime() - request.startedNanos) / 1_000_000 > request.totalTimeoutMs) {
                                throw TransportException(TransportException.Kind.TIMEOUT_TOTAL)
                            }
                            request.partial(text)
                        }, request.toolCalls)
                    }
                } catch (e: TransportException) {
                    throw e
                } catch (e: IOException) {
                    if (e.message == "API error") throw TransportException(TransportException.Kind.FORMAT, cause = e)
                    throw mapIo(e, connectPhase = false)
                } catch (e: org.json.JSONException) {
                    throw TransportException(TransportException.Kind.FORMAT, cause = e)
                } catch (e: IllegalArgumentException) {
                    throw TransportException(TransportException.Kind.FORMAT, cause = e)
                }
            } finally {
                runCatching { conn.disconnect() }
            }
        }

        override fun probe(request: ProbeRequest): ProbeResponse {
            val conn = open(request.session, request.connectTimeoutMs, request.readTimeoutMs, abort = null)
            try {
                send(conn, request.body)
                val code = try {
                    conn.responseCode
                } catch (e: IOException) {
                    throw mapIo(e, connectPhase = false)
                }
                if (code !in 200..299) return ProbeResponse(code, conn.contentType.orEmpty(), "")
                val text = try {
                    conn.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        val sb = StringBuilder()
                        val buf = CharArray(4096)
                        var total = 0
                        while (total < PROBE_MAX_BODY) {
                            val n = reader.read(buf)
                            if (n < 0) break
                            sb.append(buf, 0, n)
                            total += n
                        }
                        sb.toString()
                    }
                } catch (e: IOException) {
                    throw mapIo(e, connectPhase = false)
                }
                return ProbeResponse(code, conn.contentType.orEmpty(), text)
            } finally {
                runCatching { conn.disconnect() }
            }
        }
    }
}
