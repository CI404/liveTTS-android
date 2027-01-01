package com.livetts.android.core

import com.livetts.android.space.Book
import com.livetts.android.space.Facts
import com.livetts.android.space.Item
import org.junit.Assert.*
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * 云端 API 专项回归 1–8：只使用固定测试假 token（"fake-test-token"），绝不使用真实用户密钥。
 *
 * 通过 [CloudProfileStore] 的注入式加密后端模拟「强制结束进程 / 重启手机（同一稳定别名）」：
 * 每次新建实例读同一 noBackupFilesDir 文件，跑的就是生产 `CloudProfile` 同一份编解码与清理逻辑。
 */
class CloudProfilePersistenceTest {
    @get:Rule val tmp = TemporaryFolder()

    private val fakeToken = "fake-test-token"
    private val endpoint = "https://api.example.test/v1"
    private val model = "demo-model"

    /** 模拟 Android Keystore AES-GCM：固定测试密钥、稳定别名，可模拟损坏/不可用。 */
    private class FakeKeystore : CloudProfileStore.Crypto {
        private val key = SecretKeySpec(ByteArray(16) { (it * 7 + 3).toByte() }, "AES")
        var available = true
        var destroyed = false

        override fun encrypt(plain: ByteArray): ByteArray {
            check(available && !destroyed)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            return cipher.iv + cipher.doFinal(plain)
        }
        override fun decrypt(payload: ByteArray): ByteArray {
            check(available && !destroyed)
            require(payload.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, payload, 0, 12))
            return cipher.doFinal(payload, 12, payload.size - 12)
        }
        override fun destroy() {
            destroyed = true
        }
    }

    private lateinit var dir: File
    private lateinit var file: File
    private lateinit var keystore: FakeKeystore

    @Before fun setUp() {
        dir = tmp.newFolder("no_backup_files")
        file = File(dir, "cloud-profile-v1")
        keystore = FakeKeystore()
        CloudChat.resetStateForTests()
    }

    /**
     * DS-03 修复：CloudChat 是进程级单例，用例结束时若留下 enabled=true / saved=true，
     * 会污染同一 JVM 里后续依赖「未启用云端」的测试（V3AuditFixTest prompt* 曾因此失败）。
     * 每个用例结束后必须重置：session/profiles/busy/取消令牌/transport 等全部清零。
     */
    @After fun tearDown() {
        CloudChat.resetStateForTests()
    }

    private fun newStore() = CloudProfileStore(file, keystore)
    private fun session() = CloudChat.profile(endpoint, model, fakeToken)

    /** 1. 保存后强制结束进程 → 新建实例自动恢复并进入云端模式。 */
    @Test fun survivesProcessKillAndAutoRestores() {
        val saved = session()
        newStore().write(CloudProfileStore.single(saved))

        // 模拟进程被杀：所有内存态清零，仅剩磁盘密文 + Keystore 别名
        CloudChat.resetStateForTests()
        assertFalse(CloudChat.enabled)
        val storeAfterKill = newStore()
        CloudChat.restoreFrom(storeAfterKill)
        assertTrue(CloudChat.restored)
        assertTrue(CloudChat.enabled)
        assertTrue(CloudChat.saved)
        assertEquals(saved.endpoint, CloudChat.address)
        assertEquals(model, CloudChat.modelName)
        assertTrue(CloudChat.hasKey)
        assertEquals(saved, storeAfterKill.read()!!.active())
        // 同端点复用密钥（用户仅改模型名时不需重填）
        assertEquals(fakeToken, CloudChat.resolve(saved, endpoint, "another-model", "", true).token)
    }

    /** 2. 重启手机后仍可用：路径与 Keystore 别名稳定，不依赖内存态。 */
    @Test fun survivesDeviceRebootWithStableAliasAndNoBackupDir() {
        newStore().write(CloudProfileStore.single(session()))
        // 新进程 + 新实例 + 同一 noBackupFilesDir 与同一别名
        CloudChat.resetStateForTests()
        assertEquals("cloud-profile-v1", file.name)
        assertTrue(file.absolutePath.contains("no_backup_files"))
        CloudChat.restoreFrom(newStore())
        assertTrue(CloudChat.enabled)
        assertEquals(fakeToken, CloudChat.Session(CloudChat.address, CloudChat.modelName, fakeToken).token)
        assertNotNull(newStore().read())
    }

    /** 3. 仅本次使用模式不得持久化（内存态随进程结束消失）。 */
    @Test fun sessionOnlyModeNeverPersists() {
        val inMemory = session()
        assertFalse(file.exists())
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertFalse("没有保存过，重启后不得恢复", CloudChat.enabled)
        assertFalse(file.exists())
        assertFalse(CloudChat.saved)
        // 仅本次使用模式切换端点时也不允许复用旧密钥
        assertTrue(runCatching {
            CloudChat.resolve(inMemory, "https://other.example.test/v1", model, "", false).token.isEmpty()
        }.getOrDefault(false))
    }

    /** 4. 切换接口地址不得泄露旧密钥。 */
    @Test fun endpointChangeNeverLeaksOldToken() {
        val old = session()
        assertTrue("切换端点且要求复用旧密钥必须被拒绝",
            runCatching { CloudChat.resolve(old, "https://other.example.test/v1", model, "", true) }.isFailure)
        assertTrue(runCatching {
            CloudChat.resolve(old, "https://other.example.test/v1", model, fakeToken, true)
        }.isFailure)
        val fresh = CloudChat.resolve(old, "https://other.example.test/v1", model, "", false)
        assertEquals("", fresh.token)
        assertEquals("https://other.example.test/v1/chat/completions", fresh.endpoint)
        // 同端点才允许复用
        assertEquals(fakeToken, CloudChat.resolve(old, endpoint, "new-model", "", true).token)
        // 地址末尾斜杠归一后仍判同端点
        assertEquals(fakeToken, CloudChat.resolve(old, endpoint + "/", model, "", true).token)
    }

    /** 5. 清除配置后重启不得恢复（同时清密文与 Keystore 条目）。 */
    @Test fun clearRemovesCiphertextAndKeystoreEntry() {
        newStore().write(CloudProfileStore.single(session()))
        assertTrue(file.exists())
        newStore().clear()
        assertFalse(file.exists())
        assertTrue(keystore.destroyed)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertFalse(CloudChat.enabled)
        assertNull(newStore().read())
    }

    /** 6. Keystore 异常 / 密文损坏：安全回退本地，不崩溃、不明文、不请求网络。 */
    @Test fun keystoreFailureFallsBackToLocalWithoutNetwork() {
        newStore().write(CloudProfileStore.single(session()))
        // 场景 A：密钥库不可用
        keystore.available = false
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertTrue(CloudChat.failed)
        assertFalse(CloudChat.enabled)
        assertFalse("恢复失败后不得进入云端网络路径", CloudChat.generate("s", "u", object : LlmSession.GenerateListener {
            override fun onPartial(text: String) = Unit
            override fun onDone(result: LlmSession.GenerateResult) = Unit
        }))
        // Keystore 暂时不可用 ≠ 密文损坏：保留密文（下次启动可恢复），且密文仍加密
        assertTrue("可恢复的配置不得误删", file.exists())
        assertFalse(runCatching { String(file.readBytes()) }.getOrDefault("").contains(fakeToken))
        assertTrue(CloudChat.keystoreUnavailable)

        // 场景 B：密文被篡改（认证标签失败）—— 新 Keystore 实例模拟重启后的恢复
        keystore = FakeKeystore()
        newStore().write(CloudProfileStore.single(session()))
        val bytes = file.readBytes()
        bytes[bytes.size - 1] = (bytes[bytes.size - 1].toInt() xor 0xFF).toByte()
        file.writeBytes(bytes)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertTrue(CloudChat.failed)
        assertFalse(CloudChat.enabled)
        assertFalse(file.exists())
        assertFalse(runCatching { String(file.readBytes()) }.getOrDefault("").contains(fakeToken))
    }

    /** 7. 日志/备份/导出文件不得包含密钥。 */
    @Test fun tokenNeverAppearsInCiphertextOrExports() {
        newStore().write(CloudProfileStore.single(session()))
        val cipherText = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse("磁盘必须是密文，不得出现明文 token", cipherText.contains(fakeToken))
        assertFalse("磁盘不得出现接口地址明文", cipherText.contains("api.example.test"))
        val exported = Book.encode(listOf(Item("记得买牛奶", 0L))) +
            Facts.encode("A", listOf(com.livetts.android.space.Fact("记得买牛奶")))
        assertFalse(exported.contains(fakeToken))
        assertFalse(exported.contains("endpoint"))
        assertFalse(exported.contains("authorizations"))
    }

    /** 8. 多模型配置扩展点 + 旧版 v1 单 profile 兼容，快速切换不破坏现有 API。 */
    @Test fun multiProfileExtensionAndV1Compatibility() {
        val p1 = CloudChat.Profile("default", endpoint, model, fakeToken)
        val p2 = CloudChat.Profile("fast", "https://fast.example.test/v1", "demo-fast", "fake-test-token-2")
        val payload = CloudProfileStore.Payload("fast", listOf(p1, p2))
        newStore().write(payload)
        assertFalse("写盘内容必须是加密的", String(file.readBytes(), Charsets.ISO_8859_1).contains("demo-fast"))

        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertTrue(CloudChat.enabled)
        assertEquals("demo-fast", CloudChat.modelName)
        assertTrue(CloudChat.useProfile("default"))
        assertEquals(model, CloudChat.modelName)
        assertFalse(CloudChat.useProfile("missing"))
        assertEquals(model, CloudChat.modelName)

        // v1 单 profile 文件解码兼容（3.0.0 已保存配置的用户升级后不丢）
        val v1 = """{"url":"$endpoint","model":"$model","token":"$fakeToken"}"""
        val decoded = CloudProfileStore.decode(v1)
        assertEquals(1, decoded.profiles.size)
        assertEquals(session(), decoded.active())
    }
}
