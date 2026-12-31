package com.livetts.android.core

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * 生产加密后端：`noBackupFilesDir` + Android Keystore AES-GCM（稳定别名，进程重启与手机重启后
 * 都能恢复；不依赖内存态、不进备份/导出、日志中不出现密钥）。
 *
 * 编解码与原子写委托给 [CloudProfileStore]，使单测能模拟"强制结束进程 → 新建实例读同一目录"。
 */
internal class CloudProfile(ctx: Context) {
    private val alias = "livetts.cloud.v1"
    private val store = CloudProfileStore(
        file = File(ctx.applicationContext.noBackupFilesDir, "cloud-profile-v1"),
        crypto = object : CloudProfileStore.Crypto {
            private fun vault(): KeyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            private fun existing(): SecretKey? = vault().getKey(alias, null) as? SecretKey
            private fun create(): SecretKey {
                val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
                generator.init(KeyGenParameterSpec.Builder(
                    alias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                    .setKeySize(256).build())
                return generator.generateKey()
            }
            private fun key(): SecretKey = existing() ?: create()
            override fun encrypt(plain: ByteArray): ByteArray {
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.ENCRYPT_MODE, key())
                require(cipher.iv.size == 12)
                return cipher.iv + cipher.doFinal(plain)
            }
            override fun decrypt(payload: ByteArray): ByteArray {
                require(payload.size > 28)
                val cipher = Cipher.getInstance("AES/GCM/NoPadding")
                cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, payload, 0, 12))
                return cipher.doFinal(payload, 12, payload.size - 12)
            }
            override fun destroy() {
                vault().deleteEntry(alias)
            }
        },
    )

    internal val backend: CloudProfileStore get() = store

    fun read(): CloudChat.Session? = store.read()?.active()
    fun readPayload(): CloudProfileStore.Payload? = store.read()
    fun save(s: CloudChat.Session) = store.write(CloudProfileStore.single(s))
    fun savePayload(p: CloudProfileStore.Payload) = store.write(p)
    fun clear() = store.clear()

    /** Keystore 异常时的清理：失败只记录布尔状态，绝不把明文落盘、绝不崩溃。 */
    fun clearQuietly() {
        runCatching { clear() }
    }

    companion object {
        @JvmStatic
        fun encrypt(s: CloudChat.Session, key: SecretKey): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            require(cipher.iv.size == 12)
            return cipher.iv + cipher.doFinal(CloudProfileStore.encode(CloudProfileStore.single(s)).toByteArray())
        }

        @JvmStatic
        fun decrypt(bytes: ByteArray, key: SecretKey): CloudChat.Session {
            require(bytes.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            val payload = CloudProfileStore.decode(
                String(cipher.doFinal(bytes, 12, bytes.size - 12), Charsets.UTF_8),
            )
            return payload.active() ?: error("no active cloud profile")
        }
    }
}
