package com.livetts.android.core

import com.livetts.android.space.Book
import com.livetts.android.space.Facts
import com.livetts.android.space.Item
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * DS-03 云端 API 多模型管理（v3）专项测试。
 *
 * - 全部使用**假密钥**（`sk-test-DUMMY-…`）与**注入的假传输层**：不触真实网络、不使用真实用户密钥。
 * - 加密后端用固定测试密钥模拟 Android Keystore（与 CloudProfilePersistenceTest 同款），
 *   「重启」= [CloudChat.resetStateForTests] 清空进程级内存态后，用新 store 实例读同一文件。
 * - [CloudChat] 是进程级单例：@Before / @After 都重置（含 busy / 取消令牌 / transport / 外部忙钩子），
 *   避免顺序污染（曾经影响过 V3AuditFixTest 的 prompt* 用例）。
 */
class CloudProfilesTest {
    @get:Rule val tmp = TemporaryFolder()

    private val keyA = "sk-test-DUMMY-openai-0001"
    private val keyB = "sk-test-DUMMY-deepseek-0002"

    /** 模拟 Android Keystore AES-GCM：固定测试密钥、稳定别名，可模拟不可用/已销毁。 */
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

    private class RecordingListener : LlmSession.GenerateListener {
        val partials = Collections.synchronizedList(ArrayList<String>())
        val done = CountDownLatch(1)
        val firstPartial = CountDownLatch(1)
        val doneCount = AtomicInteger(0)

        @Volatile var result: LlmSession.GenerateResult? = null

        override fun onPartial(text: String) {
            partials.add(text)
            firstPartial.countDown()
        }

        override fun onDone(result: LlmSession.GenerateResult) {
            this.result = result
            doneCount.incrementAndGet()
            done.countDown()
        }
    }

    /**
     * 可控假传输（generate 路径）：第 1 次调用会阻塞到 release / abort，
     * 用来制造「网络请求进行中切换配置 / 停止」的时序；记录每次调用使用的会话与请求体。
     */
    private class ControlledTransport : CloudChat.Transport {
        val calls = Collections.synchronizedList(ArrayList<CloudChat.Session>())
        val bodies = Collections.synchronizedList(ArrayList<String>())
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val aborted = CountDownLatch(1)

        @Volatile var ignoreAbort = false
        @Volatile var latePartial = false
        @Volatile var firstResult = "旧请求完整回复|||旧配置"
        @Volatile var nextResult = "新配置的回复|||新配置"
        @Volatile var nextPartial: String? = null

        override fun stream(request: CloudChat.StreamRequest): String {
            val index: Int
            synchronized(calls) {
                calls.add(request.session)
                index = calls.size - 1
            }
            bodies.add(String(request.body, Charsets.UTF_8))
            if (index == 0) {
                request.abort.onCancel {
                    aborted.countDown()
                    if (!ignoreAbort) release.countDown()
                }
                request.partial("旧请求的首段字幕")
                started.countDown()
                release.await(10, TimeUnit.SECONDS)
                if (latePartial) request.partial("旧请求切换后的字幕")
                if (request.abort.cancelled) throw CloudChat.TransportException(CloudChat.TransportException.Kind.CANCELLED)
                return firstResult
            }
            nextPartial?.let { request.partial(it) }
            return nextResult
        }

        override fun probe(request: CloudChat.ProbeRequest): CloudChat.ProbeResponse =
            CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"pong"}}]}""")
    }

    /** 连接测试用假传输：可编程返回 / 抛指定错误分类。 */
    private class FakeProbeTransport : CloudChat.Transport {
        val sessions = Collections.synchronizedList(ArrayList<CloudChat.Session>())
        val bodies = Collections.synchronizedList(ArrayList<String>())

        @Volatile var behaviour: (CloudChat.ProbeRequest) -> CloudChat.ProbeResponse = {
            CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""")
        }

        override fun probe(request: CloudChat.ProbeRequest): CloudChat.ProbeResponse {
            sessions.add(request.session)
            bodies.add(String(request.body, Charsets.UTF_8))
            return behaviour(request)
        }

        override fun stream(request: CloudChat.StreamRequest): String = "unused|||unused"
    }

    /** generate 用脚本化假传输。 */
    private class ScriptedTransport : CloudChat.Transport {
        val sessions = Collections.synchronizedList(ArrayList<CloudChat.Session>())
        @Volatile var script: (CloudChat.StreamRequest) -> String = { "完整回复|||中文" }

        override fun stream(request: CloudChat.StreamRequest): String {
            sessions.add(request.session)
            return script(request)
        }

        override fun probe(request: CloudChat.ProbeRequest): CloudChat.ProbeResponse =
            CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""")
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

    @After fun tearDown() {
        CloudChat.resetStateForTests()
    }

    private fun newStore() = CloudProfileStore(file, keystore)

    private fun awaitIdle() {
        val deadline = System.currentTimeMillis() + 5000
        while (CloudChat.generating && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertFalse("云端请求应在限定时间内结束（不得卡死工作线程）", CloudChat.generating)
    }

    private fun awaitLatch(latch: CountDownLatch, label: String) {
        assertTrue("等待超时：$label", latch.await(5, TimeUnit.SECONDS))
    }

    // ------------------------------------------------------------------
    // 1. CRUD 全流程
    // ------------------------------------------------------------------

    @Test fun crudLifecyclePersistsEncryptedAndRestoresAfterRestart() {
        val store = newStore()
        // 新增：没有任何已保存配置时，第一条自动启用
        val a = CloudChat.addProfile(store, "OpenAI 小模型", "https://api.openai.example.test/v1", "gpt-4o-mini", keyA)
        assertTrue(CloudChat.enabled)
        assertTrue(CloudChat.saved)
        assertEquals("gpt-4o-mini", CloudChat.modelName)
        assertEquals("OpenAI 小模型", CloudChat.currentProfileName)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
        assertTrue("id 必须稳定唯一、不依赖数组下标", a.id.startsWith("p_") && a.id != "default")

        // 新增并启用另一条
        val b = CloudChat.addProfile(store, "DeepSeek 对话", "https://api.deepseek.example.test/v1", "deepseek-chat", keyB, activate = true)
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals("deepseek-chat", CloudChat.modelName)
        assertEquals("DeepSeek 对话", CloudChat.currentProfileName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        assertEquals(2, CloudChat.listProfiles().size)
        assertNotEquals(a.id, b.id)

        // 编辑非当前配置：名称/模型可改，同端点密钥留空沿用原密钥
        val a2 = CloudChat.updateProfile(store, a.id, "OpenAI 备用", "https://api.openai.example.test/v1", "gpt-4o", key = null)
        assertEquals("OpenAI 备用", a2.name)
        assertEquals("gpt-4o", a2.model)
        assertEquals(keyA, a2.token)
        assertEquals("https://api.openai.example.test/v1/chat/completions", a2.endpoint)
        assertEquals("当前仍应是 b", "deepseek-chat", CloudChat.modelName)

        // 重命名当前配置
        CloudChat.renameProfile(store, b.id, "DeepSeek 主力")
        assertEquals("DeepSeek 主力", CloudChat.currentProfileName)

        // 复制：同 endpoint/model，密钥仅在同接口内复制，需新 id，不能改当前 active
        val copy = CloudChat.duplicateProfile(store, a.id)
        assertNotEquals(a.id, copy.id)
        assertEquals("OpenAI 备用 副本", copy.name)
        assertTrue(copy.name.length <= CloudChat.PROFILE_NAME_MAX)
        assertEquals(a2.endpoint, copy.endpoint)
        assertEquals("gpt-4o", copy.model)
        assertEquals(keyA, copy.token)
        assertEquals(3, CloudChat.listProfiles().size)
        assertEquals(b.id, CloudChat.currentProfileId)

        // 磁盘必须是密文：token / 地址 / 模型 / 自定义名称都不得以明文出现；无 .tmp 残留
        val raw = String(file.readBytes(), Charsets.ISO_8859_1)
        assertFalse(raw.contains(keyA))
        assertFalse(raw.contains(keyB))
        assertFalse(raw.contains("api.openai.example.test"))
        assertFalse(raw.contains("DeepSeek"))
        assertFalse(File(dir, "cloud-profile-v1.tmp").exists())

        // 删除非当前配置：当前不变
        CloudChat.deleteProfile(store, a.id)
        assertEquals(setOf(b.id, copy.id), CloudChat.listProfiles().map { it.id }.toSet())
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals("deepseek-chat", CloudChat.modelName)

        // 模拟重启：内存态清零后用新 store 实例读同一文件
        CloudChat.resetStateForTests()
        assertFalse(CloudChat.enabled)
        CloudChat.restoreFrom(newStore())
        assertTrue(CloudChat.enabled)
        assertTrue(CloudChat.saved)
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals("DeepSeek 主力", CloudChat.currentProfileName)
        assertEquals("deepseek-chat", CloudChat.modelName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        assertEquals(2, CloudChat.listProfiles().size)
    }

    // ------------------------------------------------------------------
    // 2. 同一服务商多模型 + 跨服务商快速切换 + 重启恢复上次选择
    // ------------------------------------------------------------------

    @Test fun sameProviderMultipleModelsAndCrossProviderSwitchPersistAcrossRestart() {
        val store = newStore()
        val fast = CloudChat.addProfile(store, "同服务商 · 快模型", "https://api.example.test/v1", "model-fast", keyA, activate = true)
        val strong = CloudChat.addProfile(store, "同服务商 · 强模型", "https://api.example.test/v1", "model-strong", keyB, activate = false)
        assertEquals(fast.id, CloudChat.currentProfileId)
        assertEquals("model-fast", CloudChat.modelName)

        // 两条配置端点相同，但模型与密钥各自独立保存
        val saved = newStore().read()!!
        assertEquals(2, saved.profiles.size)
        assertEquals(setOf("model-fast", "model-strong"), saved.profiles.map { it.model }.toSet())
        assertEquals(setOf(keyA, keyB), saved.profiles.map { it.token }.toSet())
        assertEquals(1, saved.profiles.map { it.endpoint }.toSet().size)
        assertEquals(setOf("同服务商 · 快模型", "同服务商 · 强模型"), saved.profiles.map { it.name }.toSet())

        // 同一服务商内切换模型：地址不变，模型/密钥随之切换
        CloudChat.switchProfile(store, strong.id)
        assertEquals("model-strong", CloudChat.modelName)
        assertEquals("https://api.example.test/v1/chat/completions", CloudChat.address)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        assertEquals(strong.id, CloudChat.currentProfileId)
        assertEquals("同服务商 · 强模型", CloudChat.currentProfileName)

        // 新增并切换到另一个服务商
        val other = CloudChat.addProfile(store, "另一服务商", "https://api.other.example.test/v1", "other-model", "sk-test-DUMMY-other-0003", activate = true)
        assertEquals("https://api.other.example.test/v1/chat/completions", CloudChat.address)
        assertEquals("other-model", CloudChat.modelName)
        assertEquals("sk-test-DUMMY-other-0003", CloudChat.activeSession()!!.token)
        assertEquals(other.id, CloudChat.currentProfileId)

        // 重启恢复最后选择（跨服务商）
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals(other.id, CloudChat.currentProfileId)
        assertEquals("other-model", CloudChat.modelName)
        assertEquals("另一服务商", CloudChat.currentProfileName)
        assertEquals("sk-test-DUMMY-other-0003", CloudChat.activeSession()!!.token)

        // 再切回同服务商强模型并重启
        CloudChat.switchProfile(newStore(), strong.id)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals(strong.id, CloudChat.currentProfileId)
        assertEquals("model-strong", CloudChat.modelName)
        assertEquals("同服务商 · 强模型", CloudChat.currentProfileName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        assertEquals("https://api.example.test/v1/chat/completions", CloudChat.address)
    }

    // ------------------------------------------------------------------
    // 3. v1 / v2 → v3 无损迁移
    // ------------------------------------------------------------------

    @Test fun v1AndV2MigrateLosslesslyToV3() {
        // --- v1 单配置密文直接落盘（模拟 3.0.0 旧数据）---
        val v1 = """{"url":"https://api.example.test/v1","model":"legacy-model","token":"$keyA"}"""
        file.writeBytes(keystore.encrypt(v1.toByteArray(Charsets.UTF_8)))
        CloudChat.restoreFrom(newStore())
        assertTrue(CloudChat.enabled)
        assertTrue(CloudChat.saved)
        assertEquals("legacy-model", CloudChat.modelName)
        assertEquals("无名称 → 回退模型名", "legacy-model", CloudChat.currentProfileName)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
        val migratedV1 = CloudChat.listProfiles().single()
        assertEquals("default", migratedV1.id)
        assertEquals(keyA, migratedV1.token)
        assertEquals("https://api.example.test/v1/chat/completions", migratedV1.endpoint)

        // 迁移后首次写盘升级为 v3：原 id/url/model/token 保留
        CloudChat.renameProfile(newStore(), migratedV1.id, "旧版配置")
        val afterV1 = JSONObject(String(keystore.decrypt(file.readBytes()), Charsets.UTF_8))
        assertEquals(3, afterV1.getInt("version"))
        assertEquals("default", afterV1.getString("activeId"))
        val jp1 = afterV1.getJSONArray("profiles").getJSONObject(0)
        assertEquals("default", jp1.getString("id"))
        assertEquals("旧版配置", jp1.getString("name"))
        assertEquals("https://api.example.test/v1/chat/completions", jp1.getString("url"))
        assertEquals("legacy-model", jp1.getString("model"))
        assertEquals(keyA, jp1.getString("token"))

        // --- v2 双配置（无 name 字段）---
        val v2 = """{"version":2,"activeId":"fast","profiles":[
            {"id":"default","url":"https://api.example.test/v1","model":"demo-model","token":"$keyA"},
            {"id":"fast","url":"https://api.example.test/v1","model":"demo-fast","token":"$keyB"}]}"""
        file.writeBytes(keystore.encrypt(v2.toByteArray(Charsets.UTF_8)))
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals("fast", CloudChat.currentProfileId)
        assertEquals("demo-fast", CloudChat.modelName)
        assertEquals("v2 无 name → 取 model", "demo-fast", CloudChat.currentProfileName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        val preserved = CloudChat.listProfiles().associateBy { it.id }
        assertEquals(setOf("default", "fast"), preserved.keys)
        assertEquals(keyA, preserved["default"]!!.token)
        assertEquals("demo-model", preserved["default"]!!.name)
        assertEquals(keyB, preserved["fast"]!!.token)
        assertEquals("https://api.example.test/v1/chat/completions", preserved["fast"]!!.endpoint)

        // 写盘升级 v3：原 id/url/model/token/activeId 全部保留
        CloudChat.renameProfile(newStore(), "fast", "快速模型")
        val afterV2 = JSONObject(String(keystore.decrypt(file.readBytes()), Charsets.UTF_8))
        assertEquals(3, afterV2.getInt("version"))
        assertEquals("fast", afterV2.getString("activeId"))
        val arr = afterV2.getJSONArray("profiles")
        assertEquals(2, arr.length())
        val encoded = (0 until arr.length()).associate { i ->
            val o = arr.getJSONObject(i)
            assertTrue("v3 每条都必须有 name/id", o.has("name") && o.has("id"))
            o.getString("id") to o
        }
        assertEquals("demo-model", encoded["default"]!!.getString("name"))
        assertEquals("demo-model", encoded["default"]!!.getString("model"))
        assertEquals(keyA, encoded["default"]!!.getString("token"))
        assertEquals("https://api.example.test/v1/chat/completions", encoded["default"]!!.getString("url"))
        assertEquals("快速模型", encoded["fast"]!!.getString("name"))
        assertEquals("demo-fast", encoded["fast"]!!.getString("model"))
        assertEquals(keyB, encoded["fast"]!!.getString("token"))
    }

    // ------------------------------------------------------------------
    // 4. 删除 active 回退 / 删最后一条回本地
    // ------------------------------------------------------------------

    @Test fun deleteActiveFallsBackToAnotherOrLocalAndClearsStorage() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val b = CloudChat.addProfile(store, "B", "https://b.example.test/v1", "model-b", keyB, activate = false)
        val c = CloudChat.addProfile(store, "C", "https://c.example.test/v1", "model-c", "sk-test-DUMMY-c-0004", activate = false)
        CloudChat.switchProfile(store, b.id)
        assertEquals(b.id, CloudChat.currentProfileId)

        // 删除当前 active 的 B → 立即回退到剩余列表第一条（A），并持久化
        CloudChat.deleteProfile(store, b.id)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals("model-a", CloudChat.modelName)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
        assertNull(CloudChat.listProfiles().firstOrNull { it.id == b.id })
        assertEquals(a.id, newStore().read()!!.activeId)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals("重启后不得悬空 activeId", a.id, CloudChat.currentProfileId)
        assertEquals("model-a", CloudChat.modelName)

        // 删除非当前配置不影响当前
        CloudChat.deleteProfile(newStore(), c.id)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals(keyA, CloudChat.activeSession()!!.token)

        // 删除最后一条 → 回到本地模型模式，密文与 Keystore 条目一起清除
        CloudChat.deleteProfile(newStore(), a.id)
        assertFalse(CloudChat.enabled)
        assertFalse(CloudChat.saved)
        assertNull(CloudChat.profiles)
        assertTrue(CloudChat.listProfiles().isEmpty())
        assertFalse(file.exists())
        assertTrue(keystore.destroyed)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertFalse(CloudChat.enabled)
        assertFalse(CloudChat.failed)

        // 删除不存在的配置：明确报错，不改状态
        val e = assertThrows(CloudProfileException::class.java) { CloudChat.deleteProfile(newStore(), "p_missing") }
        assertTrue(e.message!!.contains("不存在"))
    }

    @Test fun deletingSavedProfilesInSessionOnlyOrLocalModeKeepsRuntimeSession() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val once = CloudChat.useOnce("https://c.example.test/v1", "model-c", "sk-test-DUMMY-once-1111")
        assertFalse(CloudChat.saved)
        val b = CloudChat.addProfile(store, "B", "https://b.example.test/v1", "model-b", keyB, activate = false)

        // 仅本次使用中删除「持久化 active」的 A：仅本次会话不受影响，持久化 active 回退到 B
        CloudChat.deleteProfile(newStore(), a.id)
        assertEquals("model-c", CloudChat.modelName)
        assertFalse(CloudChat.saved)
        assertEquals(once, CloudChat.activeSession())
        assertEquals(listOf(b.id), CloudChat.listProfiles().map { it.id })
        assertEquals(b.id, newStore().read()!!.activeId)

        // 删除最后一条已保存配置：仅本次会话继续有效；密文与 Keystore 清除
        CloudChat.deleteProfile(newStore(), b.id)
        assertEquals("model-c", CloudChat.modelName)
        assertFalse(CloudChat.saved)
        assertEquals(once, CloudChat.activeSession())
        assertTrue(CloudChat.listProfiles().isEmpty())
        assertFalse(file.exists())
        assertTrue(keystore.destroyed)

        // 重启后仅本次会话消失，回到本地
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertFalse(CloudChat.enabled)
        assertFalse(CloudChat.failed)
    }

    // ------------------------------------------------------------------
    // 5. 禁止跨接口复用旧密钥
    // ------------------------------------------------------------------

    @Test fun oldKeyNeverTravelsToAnotherEndpoint() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://api.old.example.test/v1", "model-a", keyA, activate = true)

        // 1) 改到新接口但密钥留空（null）→ 拒绝，旧密钥不得带到新接口
        val ex = assertThrows(CloudProfileException::class.java) {
            CloudChat.updateProfile(store, a.id, "A", "https://api.new.example.test/v1", "model-a", key = null)
        }
        assertTrue(ex.message!!.contains("API Key"))
        assertFalse("异常文案不得包含密钥", ex.message!!.contains(keyA))
        assertEquals("https://api.old.example.test/v1/chat/completions", CloudChat.address)
        assertEquals(keyA, newStore().read()!!.profiles.single().token)
        assertEquals(keyA, CloudChat.activeSession()!!.token)

        // 2) 显式提供新密钥 → 允许，旧密钥被替换
        val newKey = "sk-test-DUMMY-newkey-0009"
        val updated = CloudChat.updateProfile(store, a.id, "A", "https://api.new.example.test/v1", "model-a", key = newKey)
        assertEquals(newKey, updated.token)
        assertEquals("https://api.new.example.test/v1/chat/completions", CloudChat.address)
        assertEquals(newKey, CloudChat.activeSession()!!.token)
        assertFalse("旧密钥不得残留", String(keystore.decrypt(file.readBytes()), Charsets.UTF_8).contains(keyA))

        // 3) 同端点改模型时 key=null 允许沿用同端点密钥
        val same = CloudChat.updateProfile(store, a.id, "A", "https://api.new.example.test/v1", "model-b", key = null)
        assertEquals(newKey, same.token)
        assertEquals("model-b", CloudChat.modelName)

        // 4) 复制只在同 endpoint 内复制密钥；副本改端点同样要求新密钥
        val copy = CloudChat.duplicateProfile(store, a.id)
        assertEquals(newKey, copy.token)
        assertEquals(updated.endpoint, copy.endpoint)
        val copyEx = assertThrows(CloudProfileException::class.java) {
            CloudChat.updateProfile(store, copy.id, "副本", "https://api.fourth.example.test/v1", "model-b", key = null)
        }
        assertTrue(copyEx.message!!.contains("API Key"))
        assertEquals("https://api.new.example.test/v1/chat/completions", copy.endpoint)

        // 5) 改端点时显式清空密钥（key=""）：允许，但绝不保留旧密钥
        val cleared = CloudChat.updateProfile(store, a.id, "A", "https://api.third.example.test/v1", "model-b", key = "")
        assertEquals("", cleared.token)
        assertEquals("", CloudChat.activeSession()!!.token)
        val storedAfterClear = newStore().read()!!.profiles.associateBy { it.id }
        assertEquals("改到第三接口后 a 不得再带旧密钥", "", storedAfterClear[a.id]!!.token)
        assertEquals("https://api.third.example.test/v1/chat/completions", storedAfterClear[a.id]!!.endpoint)
        assertEquals("副本是独立配置，仍保留自己的密钥", newKey, storedAfterClear[copy.id]!!.token)

        // 6) resolve / useOnce 跨端点复用旧密钥一律拒绝（仅本次模式同一规则）
        val session = CloudChat.activeSession()!!
        assertTrue(runCatching { CloudChat.resolve(session, "https://api.fourth.example.test/v1", "m", "", true) }.isFailure)
        assertTrue(runCatching { CloudChat.useOnce("https://api.fourth.example.test/v1", "m", "", reuse = true) }.isFailure)
        assertEquals("被拒绝的仅本次切换不得改变当前配置", a.id, CloudChat.currentProfileId)
        // 同端点沿用旧密钥仍然可以（模型不同也可）
        val reused = CloudChat.resolve(session, session.endpoint, "another-model", "", true)
        assertEquals(session.token, reused.token)
        assertEquals("another-model", reused.model)
    }

    // ------------------------------------------------------------------
    // 6. 密钥不进磁盘明文 / 导出 / 异常消息
    // ------------------------------------------------------------------

    @Test fun keysNeverAppearInStorageExportsOrErrorMessages() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "主配置", "https://api.example.test/v1", "model-a", keyA, activate = true)

        // 存储：密文（不含 token / 模型 / 主机名 / 自定义名称），无临时文件残留
        val asText = String(file.readBytes(), Charsets.ISO_8859_1)
        listOf(keyA, "api.example.test", "model-a", "主配置", "chat/completions").forEach {
            assertFalse("磁盘密文不得出现明文：$it", asText.contains(it))
        }
        assertEquals(listOf("cloud-profile-v1"), dir.list()!!.filter { it.startsWith("cloud-profile") })

        // 异常文案不得包含密钥：把密钥塞进非法名称 / 地址 / 模型 / 密钥
        val badInputs: List<() -> CloudChat.Profile> = listOf(
            { CloudChat.addProfile(store, "名\n称", "https://api.example.test/v1", "model", keyA) },
            { CloudChat.addProfile(store, "名称", "http://api.example.test/v1?key=$keyA", "model", keyA) },
            { CloudChat.addProfile(store, "名称", "https://user:$keyA@api.example.test/v1", "model", keyA) },
            { CloudChat.addProfile(store, "名称", "https://api.example.test/v1", "model\n$keyA", keyA) },
            { CloudChat.addProfile(store, "名称", "https://api.example.test/v1", "model", "$keyA\n绕过") },
            { CloudChat.addProfile(store, "", "https://api.example.test/v1", "model", keyA) },
        )
        badInputs.forEach { call ->
            val e = runCatching { call() }.exceptionOrNull()
            assertNotNull("非法输入必须被拒绝", e)
            assertFalse("异常文案不得包含密钥", e!!.message.orEmpty().contains(keyA))
            assertFalse("异常文案不得包含密钥片段", e.message.orEmpty().contains("DUMMY"))
        }
        // 全部失败后状态不变
        assertEquals(1, CloudChat.listProfiles().size)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals(keyA, CloudChat.activeSession()!!.token)

        // 连接测试失败文案同样不包含密钥
        val fake = FakeProbeTransport()
        CloudChat.transport = fake
        fake.behaviour = { throw CloudChat.TransportException(CloudChat.TransportException.Kind.NETWORK) }
        val bad = CloudChat.testDraft("https://api.example.test/v1", "model-a", keyA)
        assertFalse(bad.message.contains(keyA))
        assertFalse(bad.message.contains("DUMMY"))
        fake.behaviour = { CloudChat.ProbeResponse(200, "application/json", """{"error":{"message":"invalid key $keyA"}}""") }
        val err = CloudChat.testDraft("https://api.example.test/v1", "model-a", keyA)
        assertFalse("服务端错误原文不得回显", err.message.contains(keyA))
        assertFalse(err.message.contains("DUMMY"))

        // 普通导出（记忆/事实）不包含云端配置或密钥
        val exported = Book.encode(listOf(Item("记得买牛奶", 0L))) +
            Facts.encode("A", listOf(com.livetts.android.space.Fact("记得买牛奶")))
        assertFalse(exported.contains(keyA))
        assertFalse(exported.contains("api.example.test"))
        assertFalse(exported.contains("cloud-profile"))
        assertFalse(exported.contains("chat/completions"))
    }

    // ------------------------------------------------------------------
    // 7. 仅本次使用 / 本地模式（保留已保存配置）/ 切回本地并清除
    // ------------------------------------------------------------------

    @Test fun sessionOnlyAndLocalModesKeepSavedProfiles() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val b = CloudChat.addProfile(store, "B", "https://b.example.test/v1", "model-b", keyB, activate = false)
        val before = file.readBytes()

        // 仅本次使用：不写盘、不破坏已保存列表/active，进程结束即失效
        val once = CloudChat.useOnce("https://c.example.test/v1", "model-c", "sk-test-DUMMY-once-0005")
        assertEquals("model-c", CloudChat.modelName)
        assertTrue(CloudChat.enabled)
        assertFalse(CloudChat.saved)
        assertNull(CloudChat.currentProfileId)
        assertEquals("", CloudChat.currentProfileName)
        assertEquals(2, CloudChat.listProfiles().size)
        assertEquals(a.id, CloudChat.profiles!!.activeId)
        assertArrayEquals("仅本次使用不得写盘", before, file.readBytes())
        assertEquals("sk-test-DUMMY-once-0005", CloudChat.activeSession()!!.token)

        // 仅本次复用旧密钥仅限同端点；跨端点拒绝
        val once2 = CloudChat.useOnce("https://c.example.test/v1", "model-c2", "", reuse = true)
        assertEquals("sk-test-DUMMY-once-0005", once2.token)
        assertTrue(runCatching { CloudChat.useOnce("https://d.example.test/v1", "model-d", "", reuse = true) }.isFailure)
        assertArrayEquals("被拒绝的仅本次切换也不得写盘", before, file.readBytes())

        // 重启后仅本次会话消失，恢复上次保存的 active（A）
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals("model-a", CloudChat.modelName)

        // 切回本地（保留已保存配置）：session=null，profiles 仍在，activeId 持久化为本地标记
        CloudChat.useLocal(newStore())
        assertFalse(CloudChat.enabled)
        assertFalse(CloudChat.saved)
        assertNull(CloudChat.currentProfileId)
        assertEquals(2, CloudChat.listProfiles().size)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertFalse("重启后仍是本地模式", CloudChat.enabled)
        assertEquals("已保存配置不丢", 2, CloudChat.listProfiles().size)
        assertEquals("", CloudChat.profiles!!.activeId)

        // 本地模式下可直接切回任一已保存配置并重启恢复
        CloudChat.switchProfile(newStore(), b.id)
        assertTrue(CloudChat.enabled)
        assertEquals("model-b", CloudChat.modelName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals(keyB, CloudChat.activeSession()!!.token)

        // 本地模式下新增（不启用）不改变本地状态；启用则切到新配置
        CloudChat.useLocal(newStore())
        CloudChat.addProfile(newStore(), "C", "https://c.example.test/v1", "model-c", "sk-test-DUMMY-c-0006", activate = false)
        assertFalse(CloudChat.enabled)
        assertEquals(3, CloudChat.listProfiles().size)
        val d = CloudChat.addProfile(newStore(), "D", "https://d.example.test/v1", "model-d", "sk-test-DUMMY-d-0007", activate = true)
        assertTrue(CloudChat.enabled)
        assertEquals(d.id, CloudChat.currentProfileId)
        assertEquals("model-d", CloudChat.modelName)

        // 切回本地并清除配置：密文与 Keystore 条目一起删除
        CloudChat.disconnect(newStore())
        assertFalse(CloudChat.enabled)
        assertNull(CloudChat.profiles)
        assertTrue(CloudChat.listProfiles().isEmpty())
        assertFalse(file.exists())
        assertTrue(keystore.destroyed)
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertFalse(CloudChat.enabled)
        assertFalse(CloudChat.failed)
        assertTrue(CloudChat.listProfiles().isEmpty())
    }

    // ------------------------------------------------------------------
    // 8. 连接测试：成功 / HTTP 错误 / 超时 / DNS / TLS / 格式 / 无效地址 / 防重复
    // ------------------------------------------------------------------

    @Test fun connectionTestMatrixNeverTouchesStateOrNetwork() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "主配置", "https://api.example.test/v1", "model-a", keyA, activate = true)
        val b = CloudChat.addProfile(store, "备用", "https://api.backup.example.test/v1", "model-b", keyB, activate = false)
        val beforeSession = CloudChat.activeSession()
        val beforeBytes = file.readBytes()
        val beforeProfiles = CloudChat.listProfiles()
        val fake = FakeProbeTransport()
        CloudChat.transport = fake

        fun probeWith(block: () -> CloudChat.ProbeResponse): CloudChat.TestResult {
            fake.behaviour = { block() }
            return CloudChat.testProfile(newStore(), a.id)
        }

        // 成功：HTTP 200 + 合法 choices
        val ok = probeWith { CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""") }
        assertTrue(ok.ok)
        assertEquals(CloudChat.TestKind.OK, ok.kind)
        assertTrue(ok.message.contains("连接成功"))
        assertTrue(ok.message.contains("HTTP 200"))

        // 请求体：最小请求、max_tokens 小、stream=false、模型正确；密钥只在传输层会话里（真实实现放 Authorization 头），不进 body
        val body = JSONObject(fake.bodies.last())
        assertEquals("model-a", body.getString("model"))
        assertEquals(8, body.getInt("max_tokens"))
        assertFalse(body.getBoolean("stream"))
        assertFalse("请求体不得携带密钥", fake.bodies.last().contains(keyA))
        assertTrue(body.getJSONArray("messages").length() >= 1)
        assertEquals(keyA, fake.sessions.last().token)
        assertEquals("https://api.example.test/v1/chat/completions", fake.sessions.last().endpoint)

        // 测试指定配置：使用那条配置自己的密钥/模型
        fake.behaviour = { CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""") }
        assertTrue(CloudChat.testProfile(newStore(), b.id).ok)
        assertEquals("model-b", fake.sessions.last().model)
        assertEquals(keyB, fake.sessions.last().token)
        assertEquals("备用", CloudChat.listProfiles().first { it.id == b.id }.name)

        // 编辑中的配置测试：同端点 key=null 复用已保存密钥（只在内存，不改存储/active）；跨端点绝不沿用
        fake.behaviour = { CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""") }
        val editSame = CloudChat.testEdit(newStore(), a.id, "https://api.example.test/v1", "model-a-edit", key = null)
        assertTrue(editSame.ok)
        assertEquals("model-a-edit", fake.sessions.last().model)
        assertEquals(keyA, fake.sessions.last().token)
        assertEquals("https://api.example.test/v1/chat/completions", fake.sessions.last().endpoint)
        val callsBeforeCross = fake.sessions.size
        val editCross = CloudChat.testEdit(newStore(), a.id, "https://api.other.example.test/v1", "model-a-edit", key = null)
        assertEquals(CloudChat.TestKind.INVALID_INPUT, editCross.kind)
        assertTrue(editCross.message.contains("API Key"))
        assertFalse(editCross.message.contains(keyA))
        assertEquals("跨端点无新密钥不得触传输层", callsBeforeCross, fake.sessions.size)
        val editNewKey = CloudChat.testEdit(newStore(), a.id, "https://api.other.example.test/v1", "model-a-edit", key = "sk-test-DUMMY-edit-0012")
        assertTrue(editNewKey.ok)
        assertEquals("sk-test-DUMMY-edit-0012", fake.sessions.last().token)
        assertEquals("https://api.other.example.test/v1/chat/completions", fake.sessions.last().endpoint)
        val editMissing = CloudChat.testEdit(newStore(), "p_missing", "https://api.example.test/v1", "m", key = "k")
        assertEquals(CloudChat.TestKind.INVALID_INPUT, editMissing.kind)

        // 失败矩阵：每一类都有清晰中文文案，且不回传密钥
        val auth401 = probeWith { CloudChat.ProbeResponse(401, "application/json", "") }
        assertFalse(auth401.ok); assertEquals(CloudChat.TestKind.AUTH, auth401.kind); assertTrue(auth401.message.contains("鉴权失败")); assertEquals(401, auth401.httpCode)
        val auth403 = probeWith { CloudChat.ProbeResponse(403, "application/json", "") }
        assertEquals(CloudChat.TestKind.AUTH, auth403.kind); assertTrue(auth403.message.contains("403"))
        val notFound = probeWith { CloudChat.ProbeResponse(404, "application/json", "") }
        assertEquals(CloudChat.TestKind.HTTP, notFound.kind); assertTrue(notFound.message.contains("404"))
        val limited = probeWith { CloudChat.ProbeResponse(429, "application/json", "") }
        assertEquals(CloudChat.TestKind.HTTP, limited.kind); assertTrue(limited.message.contains("429"))
        val server = probeWith { CloudChat.ProbeResponse(503, "application/json", "") }
        assertEquals(CloudChat.TestKind.HTTP, server.kind); assertTrue(server.message.contains("503"))
        val httpThrown = probeWith { throw CloudChat.TransportException(CloudChat.TransportException.Kind.HTTP, httpCode = 500) }
        assertEquals(CloudChat.TestKind.HTTP, httpThrown.kind); assertTrue(httpThrown.message.contains("500"))
        val timeoutRead = probeWith { throw CloudChat.TransportException(CloudChat.TransportException.Kind.TIMEOUT_READ) }
        assertEquals(CloudChat.TestKind.TIMEOUT, timeoutRead.kind); assertTrue(timeoutRead.message.contains("超时")); assertTrue(timeoutRead.message.contains("读取"))
        val timeoutConnect = probeWith { throw CloudChat.TransportException(CloudChat.TransportException.Kind.TIMEOUT_CONNECT) }
        assertEquals(CloudChat.TestKind.TIMEOUT, timeoutConnect.kind); assertTrue(timeoutConnect.message.contains("连接超时"))
        val dns = probeWith { throw CloudChat.TransportException(CloudChat.TransportException.Kind.DNS) }
        assertEquals(CloudChat.TestKind.DNS, dns.kind); assertTrue(dns.message.contains("域名"))
        val tls = probeWith { throw CloudChat.TransportException(CloudChat.TransportException.Kind.TLS) }
        assertEquals(CloudChat.TestKind.TLS, tls.kind); assertTrue(tls.message.contains("TLS"))
        val network = probeWith { throw CloudChat.TransportException(CloudChat.TransportException.Kind.NETWORK) }
        assertEquals(CloudChat.TestKind.NETWORK, network.kind); assertTrue(network.message.contains("网络"))
        val badJson = probeWith { CloudChat.ProbeResponse(200, "text/html", "<html>oops</html>") }
        assertEquals(CloudChat.TestKind.FORMAT, badJson.kind); assertTrue(badJson.message.contains("JSON"))
        val noChoices = probeWith { CloudChat.ProbeResponse(200, "application/json", """{"id":"x"}""") }
        assertEquals(CloudChat.TestKind.FORMAT, noChoices.kind); assertTrue(noChoices.message.contains("choices"))
        val apiError = probeWith { CloudChat.ProbeResponse(200, "application/json", """{"error":{"message":"bad key $keyA"}}""") }
        assertEquals(CloudChat.TestKind.FORMAT, apiError.kind); assertFalse(apiError.message.contains(keyA))
        val unknown = probeWith { throw IllegalStateException("boom $keyA") }
        assertEquals(CloudChat.TestKind.UNKNOWN, unknown.kind); assertFalse(unknown.message.contains(keyA))
        listOf(auth401, auth403, notFound, limited, server, httpThrown, timeoutRead, timeoutConnect, dns, tls, network, badJson, noChoices, apiError, unknown).forEach {
            assertFalse("失败结果不得包含密钥", it.message.contains(keyA) || it.message.contains("DUMMY"))
        }

        // 无效地址 / 非法输入：本地校验直接拒绝，不触传输层
        val callsBefore = fake.sessions.size
        val invalidUrl = CloudChat.testDraft("http://api.example.test/v1", "m", keyA)
        assertEquals(CloudChat.TestKind.INVALID_INPUT, invalidUrl.kind); assertTrue(invalidUrl.message.contains("https"))
        val invalidModel = CloudChat.testDraft("https://api.example.test/v1", "  ", keyA)
        assertEquals(CloudChat.TestKind.INVALID_INPUT, invalidModel.kind)
        val invalidKey = CloudChat.testDraft("https://api.example.test/v1", "m", "$keyA\nx")
        assertEquals(CloudChat.TestKind.INVALID_INPUT, invalidKey.kind); assertFalse(invalidKey.message.contains(keyA))
        val missing = CloudChat.testProfile(newStore(), "p_missing")
        assertEquals(CloudChat.TestKind.INVALID_INPUT, missing.kind)
        assertEquals("非法输入不得触传输层", callsBefore, fake.sessions.size)

        // 所有连接测试（成功/失败）都不得改写当前 active 会话、已保存配置或磁盘
        assertEquals(beforeSession, CloudChat.activeSession())
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals(beforeProfiles, CloudChat.listProfiles())
        assertArrayEquals(beforeBytes, file.readBytes())
        assertTrue(CloudChat.enabled && CloudChat.saved)

        // 防重复点击：进行中的测试占用 testBusy，第二次调用直接返回 BUSY
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        fake.behaviour = {
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""")
        }
        val resultRef = AtomicReference<CloudChat.TestResult>()
        val worker = Thread { resultRef.set(CloudChat.testProfile(newStore(), a.id)) }
        worker.start()
        awaitLatch(entered, "连接测试开始")
        assertTrue(CloudChat.testing)
        val busy = CloudChat.testProfile(newStore(), a.id)
        assertEquals(CloudChat.TestKind.BUSY, busy.kind)
        assertTrue(busy.message.contains("测试"))
        release.countDown()
        worker.join(5000)
        assertFalse("进行中的测试线程应已结束", worker.isAlive)
        assertTrue(resultRef.get()!!.ok)
        assertFalse(CloudChat.testing)
        assertEquals(beforeSession, CloudChat.activeSession())
        assertEquals(a.id, CloudChat.currentProfileId)
    }

    // ------------------------------------------------------------------
    // 9. 请求隔离：网络请求期间切换配置
    // ------------------------------------------------------------------

    @Test fun switchDuringGenerationDropsOldCallbacksAndOldWorkerIsExclusive() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val b = CloudChat.addProfile(store, "B", "https://b.example.test/v1", "model-b", keyB, activate = false)
        val fake = ControlledTransport().apply {
            ignoreAbort = true   // 故意不响应断开：制造「旧 worker 尚未退出」的窗口
            latePartial = true   // 切换后旧请求仍试图回调 partial
        }
        CloudChat.transport = fake
        val first = RecordingListener()
        assertTrue(CloudChat.generate("系统提示", "第一次提问", first))
        awaitLatch(fake.started, "旧请求启动")
        awaitLatch(first.firstPartial, "旧请求首个 partial")
        assertEquals(listOf("旧请求的首段字幕"), first.partials.toList())
        assertTrue(CloudChat.generating)

        // 网络请求进行中切换配置：切到 B，立即生效并持久化
        val switched = CloudChat.switchProfile(newStore(), b.id)
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals("model-b", switched.model)
        assertEquals("model-b", CloudChat.modelName)
        awaitLatch(fake.aborted, "旧请求被作废并断开")
        assertEquals(b.id, newStore().read()!!.activeId)

        // 旧 worker 还没退出：新请求不得并行（generate 被拒绝）
        assertTrue(CloudChat.generating)
        val blocked = RecordingListener()
        assertFalse("旧 worker 结束前不得并行新请求", CloudChat.generate("系统提示", "第二次提问", blocked))
        assertEquals(0, blocked.doneCount.get())
        assertEquals(1, fake.calls.size)

        // 旧 worker 结束：迟到 partial 被丢弃；旧监听器只收到一次「已停止」，raw 为空（旧回复绝不落入新会话）
        fake.release.countDown()
        awaitLatch(first.done, "旧请求收尾")
        awaitIdle()
        assertEquals(1, first.doneCount.get())
        assertEquals("已停止", first.result!!.error)
        assertEquals("", first.result!!.raw)
        assertFalse(first.result!!.ok)
        assertFalse("旧配置的迟到字幕不得进入旧监听器", first.partials.contains("旧请求切换后的字幕"))
        assertEquals(listOf("旧请求的首段字幕"), first.partials.toList())

        // 新请求在切换后的配置上运行，并拿到完整结果
        val second = RecordingListener()
        assertTrue(CloudChat.generate("系统提示", "第二次提问", second))
        awaitLatch(second.done, "新请求完成")
        awaitIdle()
        assertEquals(1, second.doneCount.get())
        assertNull(second.result!!.error)
        assertEquals("新配置的回复|||新配置", second.result!!.raw)
        assertEquals(2, fake.calls.size)
        assertEquals("model-a", fake.calls[0].model)
        assertEquals(keyA, fake.calls[0].token)
        assertEquals("model-b", fake.calls[1].model)
        assertEquals(keyB, fake.calls[1].token)
        assertEquals("https://b.example.test/v1/chat/completions", fake.calls[1].endpoint)
        assertTrue(fake.bodies[0].contains("第一次提问"))
        assertTrue(fake.bodies[1].contains("第二次提问"))
        assertFalse("新请求体不得带旧问题", fake.bodies[1].contains("第一次提问"))
        assertTrue(fake.bodies[1].contains("model-b"))
        assertFalse(fake.bodies[1].contains("model-a"))
        // 旧监听器不会再收到任何东西
        assertEquals(1, first.doneCount.get())
        assertEquals(listOf("旧请求的首段字幕"), first.partials.toList())

        // 切换已持久化：重启后仍是 B 及其密钥
        CloudChat.resetStateForTests()
        CloudChat.restoreFrom(newStore())
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals("model-b", CloudChat.modelName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
    }

    // ------------------------------------------------------------------
    // 10. stop() 语义：一次终态回调 + 可继续下一次请求
    // ------------------------------------------------------------------

    @Test fun stopDeliversSingleTerminalResultAndAllowsNextRequest() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val fake = ControlledTransport().apply { latePartial = true }
        CloudChat.transport = fake
        val first = RecordingListener()
        assertTrue(CloudChat.generate("系统", "提问", first))
        awaitLatch(fake.started, "请求启动")
        awaitLatch(first.firstPartial, "首个 partial")
        CloudChat.stop()
        CloudChat.stop() // 重复停止不应产生多次回调
        awaitLatch(fake.aborted, "停止并断开")
        awaitLatch(first.done, "旧请求收尾")
        awaitIdle()
        assertEquals(1, first.doneCount.get())
        assertEquals("已停止", first.result!!.error)
        assertEquals("", first.result!!.raw)
        assertEquals("停止后旧 partial 不再送达", listOf("旧请求的首段字幕"), first.partials.toList())

        // 停止后可立即发起新请求（仍为同一配置 a，未被改动）
        val second = RecordingListener()
        assertTrue(CloudChat.generate("系统", "再问一次", second))
        awaitLatch(second.done, "新请求完成")
        awaitIdle()
        assertTrue(second.result!!.ok)
        assertEquals("新配置的回复|||新配置", second.result!!.raw)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
    }

    // ------------------------------------------------------------------
    // 11. 本地模型 / 角色编排进行中：切换类操作拒绝并明确提示
    // ------------------------------------------------------------------

    @Test fun sessionChangingOperationsRefusedWhileExternalBusy() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val b = CloudChat.addProfile(store, "B", "https://b.example.test/v1", "model-b", keyB, activate = false)
        CloudChat.externalBusy = { true }
        val before = newStore().read()!!

        val e1 = assertThrows(IllegalStateException::class.java) { CloudChat.switchProfile(newStore(), b.id) }
        assertTrue(e1.message!!.isNotBlank())
        assertEquals(a.id, CloudChat.currentProfileId)
        assertThrows(IllegalStateException::class.java) { CloudChat.useLocal(newStore()) }
        assertThrows(IllegalStateException::class.java) { CloudChat.useOnce("https://c.example.test/v1", "model-c", "sk-test-DUMMY-c-0001") }
        assertThrows(IllegalStateException::class.java) {
            CloudChat.updateProfile(newStore(), a.id, "A", "https://a.example.test/v1", "model-a2", key = null)
        }
        assertThrows(IllegalStateException::class.java) { CloudChat.deleteProfile(newStore(), a.id) }
        assertThrows(IllegalStateException::class.java) { CloudChat.disconnect(newStore()) }
        assertThrows(IllegalStateException::class.java) {
            CloudChat.addProfile(newStore(), "C", "https://c.example.test/v1", "model-c", "sk-test-DUMMY-c-0002", activate = true)
        }
        // 被拒绝的操作不得改状态、不得落盘
        assertEquals(before, newStore().read()!!)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals("model-a", CloudChat.modelName)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
        assertEquals(2, CloudChat.listProfiles().size)
        assertEquals("true 时不得开启云端切换", true, CloudChat.enabled)

        // 不改变生效会话的操作仍允许：改名 / 复制 / 新增但不启用
        assertEquals("A 改名", CloudChat.renameProfile(newStore(), a.id, "A 改名").name)
        assertEquals("A 改名", CloudChat.currentProfileName)
        val copy = CloudChat.duplicateProfile(newStore(), a.id)
        assertEquals("A 改名 副本", copy.name)
        CloudChat.addProfile(newStore(), "C", "https://c.example.test/v1", "model-c", "sk-test-DUMMY-c-0003", activate = false)
        assertEquals(4, CloudChat.listProfiles().size)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals("model-a", CloudChat.modelName)

        // 外部忙解除后切换成功
        CloudChat.externalBusy = { false }
        CloudChat.switchProfile(newStore(), b.id)
        assertEquals(b.id, CloudChat.currentProfileId)
        assertEquals("model-b", CloudChat.modelName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
    }

    // ------------------------------------------------------------------
    // 12. 非法输入
    // ------------------------------------------------------------------

    @Test fun invalidInputsRejectedWithClearMessagesAndNoKeyLeak() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "A", "https://a.example.test/v1", "model-a", keyA, activate = true)
        val before = newStore().read()!!
        val longName = "名".repeat(CloudChat.PROFILE_NAME_MAX + 1)
        val longModel = "m".repeat(CloudChat.MODEL_MAX + 1)
        val longKey = "k".repeat(CloudChat.TOKEN_MAX + 1)
        val longUrl = "https://a.example.test/" + "a".repeat(CloudChat.URL_MAX)

        val cases: List<Pair<String, () -> Unit>> = listOf(
            "空白名称" to { CloudChat.addProfile(store, "  ", "https://b.example.test/v1", "m", keyA) },
            "名称过长" to { CloudChat.addProfile(store, longName, "https://b.example.test/v1", "m", keyA) },
            "名称含控制字符" to { CloudChat.addProfile(store, "a\u0001b", "https://b.example.test/v1", "m", keyA) },
            "模型为空" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1", "   ", keyA) },
            "模型过长" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1", longModel, keyA) },
            "模型含控制字符" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1", "m\u0007n", keyA) },
            "密钥过长" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1", "m", longKey) },
            "密钥含换行" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1", "m", "abc\ndef") },
            "地址为空" to { CloudChat.addProfile(store, "B", "", "m", keyA) },
            "非 https" to { CloudChat.addProfile(store, "B", "http://b.example.test/v1", "m", keyA) },
            "地址含账号" to { CloudChat.addProfile(store, "B", "https://u:p@b.example.test/v1", "m", keyA) },
            "地址含查询参数" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1?x=1", "m", keyA) },
            "地址含片段" to { CloudChat.addProfile(store, "B", "https://b.example.test/v1#frag", "m", keyA) },
            "地址无主机" to { CloudChat.addProfile(store, "B", "https:///v1", "m", keyA) },
            "地址过长" to { CloudChat.addProfile(store, "B", longUrl, "m", keyA) },
            "地址格式错误" to { CloudChat.addProfile(store, "B", "https://b example.test/v1", "m", keyA) },
            "切换不存在" to { CloudChat.switchProfile(store, "p_missing") },
            "编辑不存在" to { CloudChat.updateProfile(store, "p_missing", "X", "https://b.example.test/v1", "m", keyA) },
            "重命名不存在" to { CloudChat.renameProfile(store, "p_missing", "X") },
            "复制不存在" to { CloudChat.duplicateProfile(store, "p_missing") },
            "删除不存在" to { CloudChat.deleteProfile(store, "p_missing") },
            "编辑为非法模型" to { CloudChat.updateProfile(store, a.id, "A", "https://a.example.test/v1", "m\u0002x", key = null) },
            "重命名为空白" to { CloudChat.renameProfile(store, a.id, " ") },
            "重命名过长" to { CloudChat.renameProfile(store, a.id, longName) },
            "编辑为非法地址" to { CloudChat.updateProfile(store, a.id, "A", "ftp://a.example.test/v1", "model-a", key = null) },
        )
        cases.forEach { (label, call) ->
            val e = runCatching { call() }.exceptionOrNull()
            assertNotNull("应被拒绝：$label", e)
            assertTrue("应抛 CloudProfileException：$label 实际 ${e!!.javaClass.simpleName}", e is CloudProfileException)
            assertTrue("错误文案应非空：$label", e.message.orEmpty().isNotBlank())
            assertFalse("错误文案不得包含密钥：$label", e.message.orEmpty().contains(keyA))
            assertFalse("错误文案不得包含密钥片段：$label", e.message.orEmpty().contains("DUMMY"))
        }
        // 全部失败后状态不变
        assertEquals(before, newStore().read()!!)
        assertEquals(a.id, CloudChat.currentProfileId)
        assertEquals("model-a", CloudChat.modelName)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
        assertEquals(1, CloudChat.listProfiles().size)

        // 边界值允许：名称恰好 40 字、模型恰好 256 字、同端点允许空密钥（兼容无需密钥的服务）
        val okName = CloudChat.renameProfile(store, a.id, "名".repeat(CloudChat.PROFILE_NAME_MAX))
        assertEquals(CloudChat.PROFILE_NAME_MAX, okName.name.length)
        val emptyKey = CloudChat.addProfile(store, "免密钥", "https://b.example.test/v1", "local-model", "")
        assertEquals("", emptyKey.token)
        assertFalse(CloudChat.hasKey == false && CloudChat.currentProfileId == a.id) // 当前仍是 a，hasKey 仍为 true
        assertTrue(CloudChat.hasKey)
        assertEquals(a.id, CloudChat.currentProfileId)
    }

    // ------------------------------------------------------------------
    // 13. 解码健壮性：损坏条目 / 悬空 active / 本地标记
    // ------------------------------------------------------------------

    @Test fun decodeHandlesCorruptEntriesAndDanglingActive() {
        val longName = "长".repeat(60)
        val v3 = """{"version":3,"activeId":"gone","profiles":[
            null,
            {"id":"a","name":"","url":"https://api.example.test/v1","model":"mA","token":"$keyA"},
            {"id":"a","name":"重复","url":"https://api.example.test/v1","model":"mB","token":""},
            {"id":"","name":"无 id","url":"https://api.example.test/v1","model":"mC","token":"$keyB"},
            {"id":"bad-url","name":"坏地址","url":"http://insecure.test/v1","model":"mD","token":"x"},
            {"id":"no-model","name":"缺模型","url":"https://api.example.test/v1","model":"","token":"x"},
            {"id":"ctrl","name":"坏密钥","url":"https://api.example.test/v1","model":"mE","token":"bad\nkey"},
            {"id":"long","name":"$longName","url":"https://api.example.test/v1","model":"mF","token":"$keyB"}
        ]}"""
        val p = CloudProfileStore.decode(v3)
        // 损坏条目（null / 坏地址 / 缺模型）被跳过；重复 id 改写；空 id 补齐；active 不悬空
        assertEquals(5, p.profiles.size)
        assertEquals(listOf("a", "a-2", "default", "ctrl", "long"), p.profiles.map { it.id })
        assertEquals("a", p.activeId)
        assertNotNull(p.active())
        val byId = p.profiles.associateBy { it.id }
        assertEquals(keyA, byId["a"]!!.token)
        assertEquals("空显示名回退模型名", "mA", byId["a"]!!.name)
        assertEquals("空 token 合法", "", byId["a-2"]!!.token)
        assertEquals("损坏的密钥被清空但条目保留", "", byId["ctrl"]!!.token)
        assertEquals("mE", byId["ctrl"]!!.model)
        assertEquals("过长名称截断到上限", CloudChat.PROFILE_NAME_MAX, byId["long"]!!.name.length)
        assertEquals("mF", byId["long"]!!.model)
        assertEquals(keyB, byId["long"]!!.token)
        assertTrue(p.profiles.all { it.id.isNotBlank() })
        assertTrue(p.profiles.map { it.id }.toSet().size == p.profiles.size)

        // 完全不是 JSON → JSONException（restoreFrom 会清理该密文并回退本地）
        assertTrue(runCatching { CloudProfileStore.decode("not-json") }.exceptionOrNull() is org.json.JSONException)

        // v2 悬空 activeId → 回退到第一条，不留悬空
        val dangling = CloudProfileStore.decode(
            """{"version":2,"activeId":"missing","profiles":[{"id":"x","url":"https://api.example.test/v1","model":"m","token":""}]}""",
        )
        assertEquals("x", dangling.activeId)
        assertNotNull(dangling.active())
        assertEquals(1, dangling.profiles.size)

        // 显式 activeId:"" 是「本地模式（保留配置）」标记，不应被回退成第一条
        val local = CloudProfileStore.decode(
            """{"version":3,"activeId":"","profiles":[{"id":"x","name":"X","url":"https://api.example.test/v1","model":"m","token":""}]}""",
        )
        assertEquals("", local.activeId)
        assertNull(local.active())
        assertEquals(1, local.profiles.size)

        // 缺 activeId 字段（损坏）→ 第一条，而不是被误判成本地模式
        val missingActive = CloudProfileStore.decode(
            """{"version":3,"profiles":[{"id":"x","name":"X","url":"https://api.example.test/v1","model":"m","token":""}]}""",
        )
        assertEquals("x", missingActive.activeId)

        // 空 profiles → 无 active；不崩溃
        val empty = CloudProfileStore.decode("""{"version":3,"activeId":"whatever","profiles":[]}""")
        assertEquals("", empty.activeId)
        assertTrue(empty.profiles.isEmpty())
        assertNull(empty.active())
    }

    // ------------------------------------------------------------------
    // 14. 旧版整体保存 / useProfile 兼容 + generate 错误映射（假传输）
    // ------------------------------------------------------------------

    @Test fun legacySaveProfilesAndUseProfileStillWork() {
        val store = newStore()
        val entries = listOf(
            CloudChat.Profile("p1", "https://a.example.test/v1", "mA", keyA, "配置一"),
            CloudChat.Profile("p2", "https://b.example.test/v1", "mB", keyB, "配置二"),
        )
        CloudChat.saveProfiles(store, entries, "p2")
        assertEquals("mB", CloudChat.modelName)
        assertEquals("p2", CloudChat.currentProfileId)
        assertEquals("配置二", CloudChat.currentProfileName)
        assertEquals(keyB, CloudChat.activeSession()!!.token)
        assertEquals("https://b.example.test/v1/chat/completions", CloudChat.address)

        assertTrue(CloudChat.useProfile("p1"))
        assertEquals("mA", CloudChat.modelName)
        assertEquals("p1", CloudChat.currentProfileId)
        assertEquals(keyA, CloudChat.activeSession()!!.token)
        assertEquals("useProfile 持久化 activeId", "p1", newStore().read()!!.activeId)

        assertFalse(CloudChat.useProfile("missing"))
        assertEquals("mA", CloudChat.modelName)
        assertEquals("p1", CloudChat.currentProfileId)

        // 旧版整体保存校验：active 必须存在
        assertThrows(CloudProfileException::class.java) { CloudChat.saveProfiles(newStore(), entries, "missing") }
        assertEquals("p1", CloudChat.currentProfileId)
    }

    @Test fun generateUsesInjectedTransportAndMapsErrorsWithoutLeakingKey() {
        val store = newStore()
        val a = CloudChat.addProfile(store, "主配置", "https://api.example.test/v1", "model-a", keyA, activate = true)
        val fake = ScriptedTransport()
        CloudChat.transport = fake

        // 成功：partial 透传（累积全文），完整结果进 onDone；请求体含模型与用户输入
        fake.script = { req ->
            req.partial("前半句")
            req.partial("前半句后半句")
            "前半句后半句"
        }
        val ok = RecordingListener()
        assertTrue(CloudChat.generate("系统", "你好", ok))
        awaitLatch(ok.done, "成功生成")
        awaitIdle()
        assertTrue(ok.result!!.ok)
        assertEquals("前半句后半句", ok.result!!.raw)
        assertNull(ok.result!!.error)
        assertEquals(listOf("前半句", "前半句后半句"), ok.partials.toList())
        assertEquals("model-a", fake.sessions.last().model)
        assertEquals(keyA, fake.sessions.last().token)
        assertEquals("https://api.example.test/v1/chat/completions", fake.sessions.last().endpoint)
        assertEquals(a.id, CloudChat.currentProfileId)

        // 错误分类：HTTP 401 / 404 / 超时 / DNS / TLS / 格式；文案清晰且不含密钥
        fun failureOf(kind: CloudChat.TransportException.Kind, code: Int): LlmSession.GenerateResult {
            fake.script = { throw CloudChat.TransportException(kind, httpCode = code) }
            val l = RecordingListener()
            assertTrue(CloudChat.generate("系统", "你好", l))
            awaitLatch(l.done, "失败生成 $kind")
            awaitIdle()
            assertEquals(1, l.doneCount.get())
            assertEquals("", l.result!!.raw)
            assertFalse(l.result!!.ok)
            return l.result!!
        }
        val auth = failureOf(CloudChat.TransportException.Kind.HTTP, 401)
        assertTrue(auth.error!!.contains("鉴权失败"))
        val notFound = failureOf(CloudChat.TransportException.Kind.HTTP, 404)
        assertTrue(notFound.error!!.contains("404"))
        val timeout = failureOf(CloudChat.TransportException.Kind.TIMEOUT_READ, 0)
        assertTrue(timeout.error!!.contains("超时"))
        val dns = failureOf(CloudChat.TransportException.Kind.DNS, 0)
        assertTrue(dns.error!!.contains("域名"))
        val tls = failureOf(CloudChat.TransportException.Kind.TLS, 0)
        assertTrue(tls.error!!.contains("TLS"))
        val format = failureOf(CloudChat.TransportException.Kind.FORMAT, 0)
        assertTrue(format.error!!.contains("格式"))
        listOf(auth, notFound, timeout, dns, tls, format).forEach {
            assertFalse("错误文案不得包含密钥", it.error.orEmpty().contains(keyA))
            assertFalse("错误文案不得包含密钥片段", it.error.orEmpty().contains("DUMMY"))
        }
        // 错误后会话状态不变，仍可继续向同一配置发请求
        assertEquals(a.id, CloudChat.currentProfileId)
        assertTrue(CloudChat.enabled)
        assertTrue(CloudChat.saved)
        assertEquals(keyA, CloudChat.activeSession()!!.token)

        // 无会话时 generate 直接拒绝（不触传输层、不回调）
        val noSession = RecordingListener()
        CloudChat.useLocal(newStore())
        assertFalse(CloudChat.generate("系统", "你好", noSession))
        assertEquals(0, noSession.doneCount.get())
        val callsAfterLocal = fake.sessions.size
        assertFalse(CloudChat.generate("系统", "你好", noSession))
        assertEquals(callsAfterLocal, fake.sessions.size)
    }
}
