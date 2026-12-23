package com.livetts.android.core.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 内存版 KeyValueStore（替代 SharedPreferences）。 */
internal class MemoryKeyValueStore : KeyValueStore {
    val map: MutableMap<String, String> = LinkedHashMap()
    override fun getString(key: String): String? = map[key]
    override fun putString(key: String, value: String) {
        map[key] = value
    }

    override fun remove(key: String) {
        map.remove(key)
    }
}

/** 可逆但非明文的假加密（按字节取反 + 带 IV 异或），用于验证 KeyStore 的存取/清除逻辑。 */
internal class FakeCipher(private val failEncrypt: Boolean = false, private val failDecrypt: Boolean = false) : SecretCipher {
    override fun encrypt(plain: ByteArray): EncryptedSecret? {
        if (failEncrypt) return null
        val iv = ByteArray(12) { (it * 7 + 3).toByte() }
        val out = ByteArray(plain.size) { i -> (plain[i].toInt() xor iv[i % iv.size].toInt()).toByte() }
        return EncryptedSecret(out, iv)
    }

    override fun decrypt(cipher: ByteArray, iv: ByteArray): ByteArray? {
        if (failDecrypt || iv.size != 12) return null
        return ByteArray(cipher.size) { i -> (cipher[i].toInt() xor iv[i % iv.size].toInt()).toByte() }
    }
}

class CloudKeyStoreTest {
    private val plain = "sk-test-secret-key-0123456789"

    @Test
    fun savesCiphertextOnlyAndRoundTrips() {
        val kv = MemoryKeyValueStore()
        val store = CloudKeyStore(FakeCipher(), kv)
        assertFalse(store.hasStoredKey())
        assertNull(store.load())
        assertTrue(store.save(plain))
        assertTrue(store.hasStoredKey())
        assertEquals(plain, store.load())
        // 持久化里没有明文 Key
        val all = kv.map.values.joinToString("|")
        assertFalse(all.contains(plain))
        assertFalse(all.contains("apiKey"))
        assertTrue(kv.map.containsKey(CloudKeyStore.KEY_CIPHER))
        assertTrue(kv.map.containsKey(CloudKeyStore.KEY_NONCE))
        assertEquals(CloudKeyStore.SCHEME_V1, kv.map[CloudKeyStore.KEY_SCHEME])
        // 每次保存的密文不直接等于明文
        assertNotEquals(plain, kv.map[CloudKeyStore.KEY_CIPHER])
        // 清除
        store.clear()
        assertFalse(store.hasStoredKey())
        assertNull(store.load())
        assertTrue(kv.map.isEmpty())
    }

    @Test
    fun failedEncryptionStoresNothing() {
        val kv = MemoryKeyValueStore()
        val store = CloudKeyStore(FakeCipher(failEncrypt = true), kv)
        assertFalse(store.save(plain))
        assertFalse(store.hasStoredKey())
        assertTrue(kv.map.isEmpty())
    }

    @Test
    fun failedDecryptionReturnsNullNotCiphertext() {
        val kv = MemoryKeyValueStore()
        val saved = CloudKeyStore(FakeCipher(), kv)
        assertTrue(saved.save(plain))
        val broken = CloudKeyStore(FakeCipher(failDecrypt = true), kv)
        assertTrue(broken.hasStoredKey())
        assertNull(broken.load())
    }

    @Test
    fun corruptedBase64OrMissingNonceReturnsNull() {
        val kv = MemoryKeyValueStore()
        val store = CloudKeyStore(FakeCipher(), kv)
        kv.putString(CloudKeyStore.KEY_CIPHER, "!!!not-base64!!!")
        kv.putString(CloudKeyStore.KEY_NONCE, "AAAA")
        assertNull(store.load())
        kv.remove(CloudKeyStore.KEY_NONCE)
        assertFalse(store.hasStoredKey())
        assertNull(store.load())
    }

    @Test
    fun apiKeyValidationHappensBeforeStoreInEngine() {
        // 引擎层：非法 Key 不落盘；空串 = 清除
        val kv = MemoryKeyValueStore()
        val keyStore = CloudKeyStore(FakeCipher(), kv)
        val tmp = java.nio.file.Files.createTempDirectory("cloudkey").toFile()
        try {
            val engine = CloudLlmEngine(
                configStore = CloudLlmConfigStore(java.io.File(tmp, "llm_cloud.json")),
                keyStore = keyStore,
                transport = object : CloudHttpTransport {
                    override fun post(request: CloudHttpRequest, onChunk: (String) -> Unit): CloudHttpResult =
                        error("不应发请求")
                },
            )
            engine.init()
            assertTrue(engine.setApiKey("bad key with space").isNotEmpty())
            assertFalse(keyStore.hasStoredKey())
            assertFalse(engine.hasApiKey())
            assertEquals("", engine.setApiKey("  $plain  "))
            assertTrue(engine.hasApiKey())
            assertTrue(keyStore.hasStoredKey())
            assertEquals(plain, keyStore.load())
            assertEquals("", engine.setApiKey(""))
            assertFalse(engine.hasApiKey())
            assertFalse(keyStore.hasStoredKey())
        } finally {
            tmp.deleteRecursively()
        }
    }
}
