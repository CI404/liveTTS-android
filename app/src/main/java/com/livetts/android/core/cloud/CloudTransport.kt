package com.livetts.android.core.cloud

import java.io.IOException
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLException

/** 一次云端 HTTP POST 的请求描述（headers 里只在发请求时临时拼 Authorization）。 */
data class CloudHttpRequest(
    val url: String,
    val headers: Map<String, String>,
    val body: String,
    val connectTimeoutMs: Int,
    val readTimeoutMs: Int,
)

/**
 * 传输层结果：
 * - 成功：status=HTTP 状态码（2xx），errorKind=""；
 * - 失败：status=0 或 HTTP 状态码，errorKind ∈ timeout/dns/connect/tls/network/io/permission/cleartext/cancelled/http，
 *   errorMessage 已是用户可读中文；
 * - [cancelled] 表示被 stop()/新请求/超时看门狗中断（调用方结合自己的标志区分用户取消与超时）。
 */
data class CloudHttpResult(
    val status: Int = 0,
    val errorKind: String = "",
    val errorMessage: String = "",
    val cancelled: Boolean = false,
)

/** 可注入的云端传输接口（单测用 fake，不发真实请求）。 */
interface CloudHttpTransport {
    /**
     * 阻塞直到响应体读完或失败；每收到一段解码后的文本就调用一次 [onChunk]。
     * 实现必须保证：不记录请求体/响应体/Authorization/Key；不跟随重定向（避免把 Key 带到别的域名）。
     */
    fun post(request: CloudHttpRequest, onChunk: (String) -> Unit): CloudHttpResult
}

/** 支持从其他线程中止当前请求的传输（stop / 超时看门狗）。 */
interface CancellableCloudTransport : CloudHttpTransport {
    fun cancelActive()
}

/**
 * 基于 HttpURLConnection 的传输实现（不引入第三方依赖）。
 * 连接超时 ≤10s，读取超时 = 配置超时；总超时由引擎的看门狗另外兜住。
 */
class HttpUrlConnectionTransport : CancellableCloudTransport {
    private val active = AtomicReference<HttpURLConnection?>(null)

    @Volatile
    private var cancelled = false

    override fun post(request: CloudHttpRequest, onChunk: (String) -> Unit): CloudHttpResult {
        cancelled = false
        if (request.url.isBlank()) {
            return CloudHttpResult(errorKind = "network", errorMessage = "无法解析端点域名，请检查 Base URL 与网络")
        }
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(request.url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                doOutput = true
                useCaches = false
                instanceFollowRedirects = false
                connectTimeout = request.connectTimeoutMs
                readTimeout = request.readTimeoutMs
                for ((k, v) in request.headers) setRequestProperty(k, v)
            }
            active.set(conn)
            if (cancelled) return CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
            conn.outputStream.use { out ->
                out.write(request.body.toByteArray(Charsets.UTF_8))
                out.flush()
            }
            val status = conn.responseCode
            if (status !in 200..299) {
                // 只读掉少量错误流以便连接复用；不把响应体/URL/头写进日志。
                runCatching {
                    conn.errorStream?.use { s ->
                        val buf = ByteArray(2048)
                        var total = 0
                        while (total < 4096) {
                            val n = s.read(buf, 0, buf.size)
                            if (n <= 0) break
                            total += n
                        }
                    }
                }
                return CloudHttpResult(status = status, errorKind = "http", errorMessage = describeHttpStatus(status))
            }
            conn.inputStream.use { input ->
                val reader = input.reader(Charsets.UTF_8)
                val buf = CharArray(2048)
                while (true) {
                    if (cancelled) return CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
                    val n = reader.read(buf)
                    if (n <= 0) break
                    onChunk(String(buf, 0, n))
                }
            }
            if (cancelled) {
                CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
            } else {
                CloudHttpResult(status = status)
            }
        } catch (_: SocketTimeoutException) {
            if (cancelled) CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
            else CloudHttpResult(errorKind = "timeout", errorMessage = describeTransportKind("timeout", request.readTimeoutMs.toLong()))
        } catch (_: UnknownHostException) {
            CloudHttpResult(errorKind = "dns", errorMessage = describeTransportKind("dns", request.readTimeoutMs.toLong()))
        } catch (_: ConnectException) {
            if (cancelled) CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
            else CloudHttpResult(errorKind = "connect", errorMessage = describeTransportKind("connect", request.readTimeoutMs.toLong()))
        } catch (_: SSLException) {
            CloudHttpResult(errorKind = "tls", errorMessage = describeTransportKind("tls", request.readTimeoutMs.toLong()))
        } catch (_: SecurityException) {
            CloudHttpResult(errorKind = "permission", errorMessage = describeTransportKind("permission", request.readTimeoutMs.toLong()))
        } catch (_: IllegalArgumentException) {
            CloudHttpResult(errorKind = "cleartext", errorMessage = describeTransportKind("cleartext", request.readTimeoutMs.toLong()))
        } catch (_: IOException) {
            if (cancelled) CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
            else CloudHttpResult(errorKind = "network", errorMessage = describeTransportKind("network", request.readTimeoutMs.toLong()))
        } catch (_: Throwable) {
            if (cancelled) CloudHttpResult(cancelled = true, errorKind = "cancelled", errorMessage = "已取消")
            else CloudHttpResult(errorKind = "network", errorMessage = describeTransportKind("network", request.readTimeoutMs.toLong()))
        } finally {
            active.compareAndSet(conn, null)
            runCatching { conn?.disconnect() }
        }
    }

    override fun cancelActive() {
        cancelled = true
        runCatching { active.get()?.disconnect() }
    }
}
