package com.livetts.android.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.net.URI
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.HttpsURLConnection

/** Restore only an explicitly saved profile before choosing the inference backend. */
internal object CloudChat {
    data class Session(val endpoint: String, val model: String, val token: String)

    /** 多模型配置扩展点：默认只有一个 "default" profile，现有单 profile API 完全不变。 */
    data class Profile(val id: String, val endpoint: String, val model: String, val token: String) {
        val session: Session get() = Session(endpoint, model, token)
    }
    data class Profiles(val activeId: String, val entries: List<Profile>) {
        fun active(): Profile? = entries.firstOrNull { it.id == activeId }
    }

    @Volatile private var session: Session? = null
    /** 加密持久化的 profile 列表（仅内存缓存，进程结束即消失，重启从本机加密存储恢复）。 */
    @Volatile var profiles: Profiles? = null
        private set
    val enabled get() = session != null
    private val worker = Executors.newSingleThreadExecutor()
    private val busy = AtomicBoolean()
    val generating get() = busy.get()
    @Volatile private var request: HttpsURLConnection? = null
    @Volatile private var cancelled = false

    fun endpoint(raw: String): String {
        val uri = URI(raw.trim().trimEnd('/'))
        require(uri.scheme == "https" && !uri.host.isNullOrBlank() && uri.userInfo == null &&
            uri.query == null && uri.fragment == null)
        return if (uri.path.endsWith("/chat/completions")) uri.toASCIIString()
            else uri.toASCIIString() + "/chat/completions"
    }

    @Volatile var restored=false
        private set
    @Volatile var saved=false
        private set
    @Volatile var failed=false
        private set
    val address get()=session?.endpoint.orEmpty()
    val modelName get()=session?.model.orEmpty()
    val hasKey get()=session?.token?.isNotEmpty()==true

    fun profile(url:String,model:String,key:String):Session {
        require(model.isNotBlank() && model.length<=256 && url.length<=2048 && key.length<=8192)
        require(key.trim().none {it.isISOControl()} && model.none {it.isISOControl()})
        return Session(endpoint(url),model.trim(),key.trim())
    }
    fun resolve(old:Session?,url:String,model:String,key:String,reuse:Boolean):Session {
        if(!reuse) return profile(url,model,key)
        require(old!=null && old.endpoint==endpoint(url) && key.isBlank())
        return profile(url,model,old.token)
    }
    @Synchronized fun restore(ctx:android.content.Context) {
        // Keystore 暂时不可用（设备锁定策略/瞬时故障）时允许下次启动重试恢复；
        // 只有确认密文损坏才清理。audit DS-06：不可误删仍可恢复的配置。
        if(restored && !keystoreUnavailable) return
        try {
            restoreFrom(CloudProfile(ctx).backend)
        } catch(_:Exception) {
            runCatching { CloudProfile(ctx).clearQuietly() }
            markCloudFailed()
        }
    }
    /** 真实恢复逻辑（与单测共用）：密文损坏清理回退；Keystore 暂时不可用保留密文待重试。 */
    @Synchronized internal fun restoreFrom(store:CloudProfileStore) {
        if(restored && !keystoreUnavailable) return
        try {
            val p=store.read()
            profiles=p?.let { Profiles(it.activeId,it.profiles) }
            session=p?.active()
            saved=enabled
            keystoreUnavailable=false
        } catch(e:javax.crypto.AEADBadTagException) {
            // 密文被篡改或密钥已永久更换：不可恢复 → 清理后回退本地
            runCatching { store.clear() }
            markCloudFailed()
        } catch(e:org.json.JSONException) {
            // 解密成功但内容损坏：同样不可恢复
            runCatching { store.clear() }
            markCloudFailed()
        } catch(e:Exception) {
            // Keystore 暂时不可用：保留密文，安全回退本地，下次启动再尝试恢复
            keystoreUnavailable=true
            markCloudFailed()
        }
        restored=true
    }

    /** Keystore 暂时不可用标记：true 时 restore 允许重试（不清掉仍可恢复的配置）。 */
    @Volatile var keystoreUnavailable: Boolean = false
        private set

    private fun markCloudFailed() {
        failed=true
        session=null
        profiles=null
        saved=false
        restored=true
    }
    @Synchronized fun connect(ctx:android.content.Context,url:String,model:String,key:String,keep:Boolean,reuse:Boolean) {
        check(!generating && !ConversationController.busy && !LlmSession.generating)
        val next=resolve(session,url,model,key,reuse)
        if(keep) {
            try {
                CloudProfile(ctx).save(next)
            } catch(_:Exception) {
                // 持久化失败：不进入云端模式，避免无加密存储时明文保存或误发网络请求
                session=null
                profiles=null
                saved=false
                failed=true
                restored=true
                return
            }
            profiles=Profiles(CloudProfileStore.DEFAULT_PROFILE_ID,
                listOf(Profile(CloudProfileStore.DEFAULT_PROFILE_ID,next.endpoint,next.model,next.token)))
        } else {
            if(saved || failed) CloudProfile(ctx).clearQuietly()
            profiles=null
        }
        session=next
        saved=keep
        restored=true
        failed=false
    }
    @Synchronized fun disconnect(ctx:android.content.Context) {
        session=null
        profiles=null
        stop()
        if(saved || failed) runCatching { CloudProfile(ctx).clear() }
        saved=false
        failed=false
    }
    /** 快速切换已保存的多模型配置（不重新输入密钥）。 */
    @Synchronized fun useProfile(id: String): Boolean {
        val p=profiles?.entries?.firstOrNull { it.id==id } ?: return false
        session=p.session
        return true
    }
    /** 多模型配置持久化入口（加密保存，供后续设置页扩展）。 */
    @Synchronized fun saveProfiles(ctx:android.content.Context, entries:List<Profile>, activeId:String) {
        check(!generating && !ConversationController.busy && !LlmSession.generating)
        require(entries.isNotEmpty() && entries.any { it.id==activeId })
        val payload=CloudProfileStore.Payload(activeId,entries.map {
            Profile(it.id,endpoint(it.endpoint),it.model.trim(),it.token.trim())
        })
        CloudProfile(ctx).savePayload(payload)
        profiles=Profiles(payload.activeId,payload.profiles)
        session=payload.active()
        saved=true
        restored=true
        failed=false
    }
    @Synchronized fun stop() {
        cancelled = true
        request?.let { old -> Thread { old.disconnect() }.start() }
    }

    /** 仅供 JVM 单测重置进程级内存态，模拟进程重启。 */
    @Synchronized internal fun resetStateForTests() {
        session = null
        profiles = null
        restored = false
        saved = false
        failed = false
        keystoreUnavailable = false
    }

    fun parse(reader: BufferedReader, stream: Boolean, partial: (String) -> Unit): String {
        val answer = StringBuilder()
        fun consume(payload: String) {
            val root = JSONObject(payload)
            if (root.has("error")) throw IOException("API error")
            val item = root.optJSONArray("choices")?.optJSONObject(0) ?: return
            val message = item.optJSONObject("delta") ?: item.optJSONObject("message") ?: return
            val part = message.opt("content") as? String ?: return
            require(answer.length + part.length <= 16384)
            if (part.isNotEmpty()) { answer.append(part); partial(answer.toString()) }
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
        return answer.toString().also { require(it.isNotBlank()) }
    }

    @Synchronized fun generate(system: String, user: String, listener: LlmSession.GenerateListener): Boolean {
        val config = session ?: return false
        if (failed) return false
        if (!busy.compareAndSet(false,true)) return false
        cancelled = false
        worker.execute {
            val start = System.nanoTime()
            fun elapsed() = (System.nanoTime() - start) / 1_000_000
            var first = 0L
            var code = 0
            var result = ""
            var failure: String? = null
            try {
                fun msg(role: String, text: String) = JSONObject().put("role", role).put("content",text)
                val messages = JSONArray().put(msg("system",system+"\n只输出一句日语和中文翻译，格式：日本語|||中文。"))
                    .put(msg("user",user))
                val body = JSONObject().put("model",config.model).put("messages",messages)
                    .put("stream",true).put("max_tokens",384).toString().toByteArray()
                val conn = URI(config.endpoint).toURL().openConnection() as HttpsURLConnection
                request = conn
                check(!cancelled)
                conn.connectTimeout = 12000
                conn.readTimeout = 30000
                conn.instanceFollowRedirects = false
                conn.requestMethod = "POST"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type","application/json")
                conn.setRequestProperty("Accept","text/event-stream, application/json")
                if (config.token.isNotEmpty()) conn.setRequestProperty("Authorization","Bearer " + config.token)
                conn.outputStream.use { it.write(body) }
                code = conn.responseCode
                check(code in 200..299)
                result = conn.inputStream.bufferedReader().use { reader ->
                    parse(reader, conn.contentType.orEmpty().contains("event-stream",true)) {
                        check(!cancelled && elapsed() < 90000)
                        if (first == 0L) first = elapsed()
                        listener.onPartial(it)
                    }
                }
            } catch (_: Exception) {
                failure = if (code >= 300) "云端返回 HTTP $code，请检查地址、模型与密钥" else "云端连接或回复异常，请稍后重试"
            } finally {
                runCatching { request?.disconnect() }
                request = null
                if (cancelled) { failure = "已停止"; result = "" }
                busy.set(false)
                listener.onDone(LlmSession.GenerateResult(result, failure, "cloud", first, elapsed()))
            }
        }
        return true
    }
}
