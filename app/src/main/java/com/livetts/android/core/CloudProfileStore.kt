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
 * 格式 v2：`{"version":2,"activeId":...,"profiles":[{"id","url","model","token"}]}`，
 * 兼容旧版 v1 单 profile `{"url","model","token"}`（避免 3.0.0 已保存配置的用户升级后丢失）。
 * `profiles` 也是多模型配置与快速切换的扩展点，默认仍只有一个 `"default"` profile。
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
        fun active(): CloudChat.Session? =
            profiles.firstOrNull { it.id == activeId }?.let { CloudChat.Session(it.endpoint, it.model, it.token) }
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

        fun single(session: CloudChat.Session): Payload = Payload(
            activeId = DEFAULT_PROFILE_ID,
            profiles = listOf(CloudChat.Profile(DEFAULT_PROFILE_ID, session.endpoint, session.model, session.token)),
        )

        fun encode(payload: Payload): String {
            val arr = JSONArray()
            for (p in payload.profiles) {
                arr.put(JSONObject()
                    .put("id", p.id)
                    .put("url", p.endpoint)
                    .put("model", p.model)
                    .put("token", p.token)
                )
            }
            return JSONObject()
                .put("version", 2)
                .put("activeId", payload.activeId)
                .put("profiles", arr)
                .toString()
        }

        fun decode(raw: String): Payload {
            val o = JSONObject(raw)
            // 旧版单 profile：补齐 id 后按 v2 结构读
            if (!o.has("profiles") && o.has("url")) {
                val url = o.getString("url")
                val model = o.optString("model")
                val token = o.optString("token")
                return single(CloudChat.Session(CloudChat.endpoint(url), model, token))
            }
            val arr = o.optJSONArray("profiles") ?: return Payload(DEFAULT_PROFILE_ID, emptyList())
            val list = ArrayList<CloudChat.Profile>(arr.length())
            for (i in 0 until arr.length()) {
                val p = arr.optJSONObject(i) ?: continue
                val url = p.optString("url")
                val model = p.optString("model")
                if (url.isEmpty() || model.isEmpty()) continue
                list += CloudChat.Profile(
                    id = p.optString("id", DEFAULT_PROFILE_ID).ifEmpty { DEFAULT_PROFILE_ID },
                    endpoint = CloudChat.endpoint(url),
                    model = model,
                    token = p.optString("token"),
                )
            }
            val active = o.optString("activeId", DEFAULT_PROFILE_ID).ifEmpty { DEFAULT_PROFILE_ID }
            return Payload(if (list.any { it.id == active }) active else DEFAULT_PROFILE_ID, list)
        }
    }
}
