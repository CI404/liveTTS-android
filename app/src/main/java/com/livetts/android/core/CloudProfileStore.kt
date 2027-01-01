package com.livetts.android.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 云端配置的**可测试持久化层**（Android `CloudProfile` 与 JVM 单测共用同一份编解码、原子写与清理逻辑）。
 *
 * 存储位置由调用方注入：生产是 `Context.noBackupFilesDir/cloud-profile-v1`（不进备份/导出），
 * 加密由 [Crypto] 注入：生产是 Android Keystore AES-GCM（稳定别名，重启手机后仍可解密），
 * 测试是固定假密钥的模拟后端；**任何路径都不把 token 以明文写盘或写日志**。
 *
 * 格式 v3：`{"version":3,"activeId":...,"profiles":[{"id","name","url","model","token"}]}`。
 * - `name` 是自定义显示名（缺省回退 model）；`id` 稳定唯一，不依赖数组下标。
 * - `activeId` 指向 `profiles` 中一条；`activeId == ""` 是「本地模式（保留已保存配置）」标记，
 *   重启后仍保持本地模式，但配置列表不丢。
 * - 兼容旧版 v2（无 `name` 字段：name 取 model）与 v1 单 profile `{"url","model","token"}`；
 *   id / url / model / token / activeId 原样保留，迁移无损。
 * - 解码对损坏条目健壮：非对象条目 / 缺 url / 缺 model / 非 https 地址直接跳过；
 *   重复 id 改写成唯一 id；空白名称回退 model；损坏（含控制字符或超长）的 token 清空但保留条目。
 */
internal class CloudProfileStore(
    private val file: File,
    private val crypto: Crypto,
) {
    interface Crypto {
        /** @return 12 字节 IV + AES-GCM 密文（含 16 字节认证标签）。 */
        fun encrypt(plain: ByteArray): ByteArray
        fun decrypt(payload: ByteArray): ByteArray
        /** 清除 Keystore 密钥条目（与密文文件一起删除）。 */
        fun destroy()
    }

    data class Payload(val activeId: String, val profiles: List<CloudChat.Profile>) {
        /**
         * 当前生效的会话。`activeId == ""`（本地模式标记）或没有配置时返回 null。
         * activeId 意外悬空时退回第一条，避免出现"有配置却无法使用"的悬空状态。
         */
        fun active(): CloudChat.Session? {
            if (profiles.isEmpty() || activeId.isEmpty()) return null
            val p = profiles.firstOrNull { it.id == activeId } ?: profiles.first()
            return p.session
        }

        /** 规范化：去重 id、补全名称、清洗坏 token、保证 activeId 不悬空（显式 "" 本地标记除外）。 */
        fun normalized(): Payload {
            val seen = HashSet<String>()
            val out = ArrayList<CloudChat.Profile>(profiles.size)
            for (p in profiles) {
                val model = p.model.trim()
                val name = p.name.trim().ifEmpty { model.ifEmpty { "未命名配置" } }.take(CloudChat.PROFILE_NAME_MAX)
                val trimmedToken = p.token.trim()
                val token = if (trimmedToken.length <= CloudChat.TOKEN_MAX && trimmedToken.none { it.isISOControl() }) trimmedToken else ""
                val baseId = p.id.trim().ifEmpty { DEFAULT_PROFILE_ID }
                var id = baseId
                var n = 2
                while (!seen.add(id)) {
                    id = "$baseId-$n"
                    n++
                }
                out += p.copy(id = id, name = name, model = model, token = token)
            }
            val active = when {
                out.isEmpty() -> ""
                activeId.isEmpty() -> ""
                else -> out.firstOrNull { it.id == activeId }?.id ?: out.first().id
            }
            return Payload(active, out)
        }
    }

    /** 文件不存在返回 null；密钥损坏/密文被篡改时抛异常，由上层安全回退本地模式。 */
    @Synchronized fun read(): Payload? {
        if (!file.isFile) return null
        val plain = crypto.decrypt(file.readBytes())
        return decode(String(plain, Charsets.UTF_8))
    }

    @Synchronized fun write(payload: Payload) {
        val cipher = crypto.encrypt(encode(payload).toByteArray(Charsets.UTF_8))
        val tmp = File(file.parentFile, file.name + ".tmp")
        try {
            tmp.writeBytes(cipher)
            if (!tmp.renameTo(file)) {
                file.writeBytes(cipher)
                tmp.delete()
            }
            check(file.readBytes().contentEquals(cipher))
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    @Synchronized fun clear() {
        file.delete()
        File(file.parentFile, file.name + ".tmp").delete()
        crypto.destroy()
    }

    companion object {
        const val DEFAULT_PROFILE_ID = "default"
        const val VERSION = 3

        fun single(session: CloudChat.Session): Payload = Payload(
            activeId = DEFAULT_PROFILE_ID,
            profiles = listOf(CloudChat.Profile(DEFAULT_PROFILE_ID, session.endpoint, session.model, session.token)),
        )

        fun encode(payload: Payload): String {
            val p = payload.normalized()
            val arr = JSONArray()
            for (item in p.profiles) {
                arr.put(JSONObject()
                    .put("id", item.id)
                    .put("name", item.displayName)
                    .put("url", item.endpoint)
                    .put("model", item.model)
                    .put("token", item.token)
                )
            }
            return JSONObject()
                .put("version", VERSION)
                .put("activeId", p.activeId)
                .put("profiles", arr)
                .toString()
        }

        fun decode(raw: String): Payload {
            val o = JSONObject(raw)
            // 旧版 v1 单 profile：补齐 id / name 后按 v3 结构读（无损）
            if (!o.has("profiles") && o.has("url")) {
                val url = o.optString("url").trim()
                val model = o.optString("model").trim()
                val token = sanitizeToken(o.optString("token"))
                if (url.isEmpty() || model.isEmpty() || model.length > CloudChat.MODEL_MAX || model.any { it.isISOControl() }) {
                    return Payload("", emptyList())
                }
                val endpoint = runCatching { CloudChat.endpoint(url) }.getOrNull()
                    ?: return Payload("", emptyList())
                val p = CloudChat.Profile(
                    id = DEFAULT_PROFILE_ID,
                    endpoint = endpoint,
                    model = model,
                    token = token,
                    name = model,
                )
                return Payload(DEFAULT_PROFILE_ID, listOf(p))
            }
            val arr = o.optJSONArray("profiles") ?: return Payload("", emptyList())
            val list = ArrayList<CloudChat.Profile>(arr.length())
            val seen = HashSet<String>()
            var missingId = 0
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val rawUrl = p.optString("url").trim()
                val rawModel = p.optString("model").trim()
                if (rawUrl.isEmpty() || rawModel.isEmpty()) continue
                if (rawModel.length > CloudChat.MODEL_MAX || rawModel.any { it.isISOControl() }) continue
                val endpoint = runCatching { CloudChat.endpoint(rawUrl) }.getOrNull() ?: continue
                var id = p.optString("id").trim()
                if (id.isEmpty() || id.any { it.isISOControl() }) {
                    id = if (missingId == 0) DEFAULT_PROFILE_ID else "migrated-${missingId + 1}"
                    missingId++
                }
                var candidate = id
                var n = 2
                while (!seen.add(candidate)) {
                    candidate = "$id-$n"
                    n++
                }
                val name = p.optString("name").trim().take(CloudChat.PROFILE_NAME_MAX).ifEmpty { rawModel }
                list += CloudChat.Profile(
                    id = candidate,
                    endpoint = endpoint,
                    model = rawModel,
                    token = sanitizeToken(p.optString("token")),
                    name = name,
                )
            }
            val rawActive = if (o.has("activeId") && !o.isNull("activeId")) o.optString("activeId").trim() else null
            val active = when {
                list.isEmpty() -> ""
                rawActive == null -> list.first().id          // 缺 activeId 字段 → 回退第一条
                rawActive.isEmpty() -> ""                     // 显式 activeId:"" → 本地模式（保留配置）标记
                list.any { it.id == rawActive } -> rawActive
                else -> list.first().id                       // 悬空 activeId → 回退第一条，不留悬空
            }
            return Payload(active, list)
        }

        /** 非法 token（超长/含控制字符）清空但保留该条目；空 token 合法（部分兼容服务不需要密钥）。 */
        private fun sanitizeToken(raw: String): String {
            val t = raw.trim()
            if (t.length > CloudChat.TOKEN_MAX || t.any { it.isISOControl() }) return ""
            return t
        }
    }
}
