package com.livetts.android.core.cloud

import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * API Key 的安全存储（对齐 CLOUD_LLM.md §2.2，平台差异：Android 用 Keystore 替代 HUKS）。
 *
 * - 密钥材料由 Android Keystore 生成并保管（别名 `livetts_cloud_llm_key_v1`，AES-256-GCM），不可导出；
 * - SharedPreferences `llm_cloud_secret` 里只存 Base64 的密文与随机 IV；
 * - Keystore 不可用/加解密失败时**不落明文**（与鸿蒙的 prefs 降级不同，宁可让用户重新填写）。
 * - Key 不进配置、日志、diag、气泡；只有发请求时才拼进 Authorization 头。
 */
data class EncryptedSecret(val cipher: ByteArray, val iv: ByteArray)

interface SecretCipher {
    /** 加密失败返回 null（不抛异常给调用方）。 */
    fun encrypt(plain: ByteArray): EncryptedSecret?

    /** 解密失败返回 null。 */
    fun decrypt(cipher: ByteArray, iv: ByteArray): ByteArray?
}

/** Keystore 保护的最小键值接口，便于单测用内存实现替换 SharedPreferences。 */
interface KeyValueStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun remove(key: String)
}

class PrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun getString(key: String): String? = prefs.getString(key, null)
    override fun putString(key: String, value: String) {
        // commit：Key 密文/IV 必须立即落盘，避免刚保存就被杀进程导致冷启丢 Key。
        prefs.edit().putString(key, value).commit()
    }

    override fun remove(key: String) {
        prefs.edit().remove(key).commit()
    }
}

/** Android Keystore AES-256-GCM 实现（minSdk 26）。 */
class AndroidKeystoreCipher(
    private val alias: String = KEY_ALIAS,
    private val keyStoreProvider: () -> KeyStore = {
        KeyStore.getInstance("AndroidKeyStore").also { it.load(null) }
    },
) : SecretCipher {

    private fun obtainKey(): SecretKey? = try {
        val ks = keyStoreProvider()
        val existing = ks.getKey(alias, null) as? SecretKey
        if (existing != null) {
            existing
        } else {
            val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
            val spec = KeyGenParameterSpec.Builder(
                alias,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build()
            generator.init(spec)
            generator.generateKey()
        }
    } catch (_: Throwable) {
        null
    }

    override fun encrypt(plain: ByteArray): EncryptedSecret? = try {
        val key = obtainKey() ?: return null
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key)
        EncryptedSecret(cipher.doFinal(plain), cipher.iv)
    } catch (_: Throwable) {
        null
    }

    override fun decrypt(cipher: ByteArray, iv: ByteArray): ByteArray? = try {
        val key = (keyStoreProvider().getKey(alias, null) as? SecretKey) ?: return null
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        c.doFinal(cipher)
    } catch (_: Throwable) {
        null
    }

    companion object {
        const val KEY_ALIAS: String = "livetts_cloud_llm_key_v1"
    }
}

/**
 * Key 的密文存储。SharedPreferences 键：`keyCipher` / `keyNonce` / `keyScheme`（v1）。
 * 兼容旧版鸿蒙字段名，Android 上永远是 Keystore 方案；没有明文键。
 */
class CloudKeyStore(
    private val cipher: SecretCipher,
    private val store: KeyValueStore,
) {
    fun hasStoredKey(): Boolean =
        !store.getString(KEY_CIPHER).isNullOrEmpty() && !store.getString(KEY_NONCE).isNullOrEmpty()

    /** 读取并解密；没有/损坏/解密失败返回 null（调用方视为未配置 Key）。 */
    fun load(): String? {
        val cipherB64 = store.getString(KEY_CIPHER) ?: return null
        val nonceB64 = store.getString(KEY_NONCE) ?: return null
        return try {
            val cipherBytes = Base64.getDecoder().decode(cipherB64)
            val iv = Base64.getDecoder().decode(nonceB64)
            val plain = cipher.decrypt(cipherBytes, iv) ?: return null
            plain.toString(Charsets.UTF_8)
        } catch (_: Throwable) {
            null
        }
    }

    /** 加密并写入密文/IV；失败不写入任何明文。 */
    fun save(rawKey: String): Boolean {
        val encrypted = cipher.encrypt(rawKey.toByteArray(Charsets.UTF_8)) ?: return false
        return try {
            val enc = Base64.getEncoder().encodeToString(encrypted.cipher)
            val iv = Base64.getEncoder().encodeToString(encrypted.iv)
            store.putString(KEY_CIPHER, enc)
            store.putString(KEY_NONCE, iv)
            store.putString(KEY_SCHEME, SCHEME_V1)
            true
        } catch (_: Throwable) {
            false
        }
    }

    /** 清除内存外的密文/IV（Keystore 密钥条目保留，供下次加密使用）。 */
    fun clear() {
        store.remove(KEY_CIPHER)
        store.remove(KEY_NONCE)
        store.remove(KEY_SCHEME)
    }

    companion object {
        const val PREFS_NAME: String = "llm_cloud_secret"
        const val KEY_CIPHER: String = "keyCipher"
        const val KEY_NONCE: String = "keyNonce"
        const val KEY_SCHEME: String = "keyScheme"
        const val SCHEME_V1: String = "android-keystore-aes-gcm-v1"
    }
}
