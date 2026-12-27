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
    class Session(val endpoint: String, val model: String, val token: String)
    @Volatile private var session: Session? = null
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
        if(restored) return
        try {
            session=CloudProfile(ctx).read()
            saved=enabled
        } catch(_:Exception) {failed=true;session=null}
        restored=true
    }
    @Synchronized fun connect(ctx:android.content.Context,url:String,model:String,key:String,keep:Boolean,reuse:Boolean) {
        check(!generating && !ConversationController.busy && !LlmSession.generating)
        val next=resolve(session,url,model,key,reuse)
        if(keep) CloudProfile(ctx).save(next) else if(saved || failed) CloudProfile(ctx).clear()
        session=next
        saved=keep
        restored=true
        failed=false
    }
    @Synchronized fun disconnect(ctx:android.content.Context) {
        session=null
        stop()
        if(saved || failed) CloudProfile(ctx).clear()
        saved=false
        failed=false
    }
    @Synchronized fun stop() {
        cancelled = true
        request?.let { old -> Thread { old.disconnect() }.start() }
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
