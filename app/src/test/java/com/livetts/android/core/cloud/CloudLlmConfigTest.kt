package com.livetts.android.core.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class CloudLlmConfigTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun baseUrlValidation() {
        assertEquals("https://api.openai.com/v1", normalizeBaseUrl("  https://api.openai.com/v1///  "))
        assertEquals("https://api.example.com:8443/openai/v1", normalizeBaseUrl("https://api.example.com:8443/openai/v1/"))
        assertEquals("https://api.example.com/v1/chat/completions", normalizeBaseUrl("https://api.example.com/v1/chat/completions"))
        // 非 https / 带账号 / 查询串 / 片段 / .. / 空格 / 非法字符
        assertEquals("", normalizeBaseUrl("http://api.example.com/v1"))
        assertEquals("", normalizeBaseUrl("https://user:pass@api.example.com/v1"))
        assertEquals("", normalizeBaseUrl("https://user@api.example.com/v1"))
        assertEquals("", normalizeBaseUrl("https://api.example.com/v1?x=1"))
        assertEquals("", normalizeBaseUrl("https://api.example.com/v1#frag"))
        assertEquals("", normalizeBaseUrl("https://api.example.com/v1/../v2"))
        assertEquals("", normalizeBaseUrl("https://api.example.com/v1/.."))
        assertEquals("", normalizeBaseUrl("https://api.example.com/v 1"))
        assertEquals("", normalizeBaseUrl("https://api.example.com/v1\\x"))
        assertEquals("", normalizeBaseUrl("ftp://api.example.com/v1"))
        assertEquals("", normalizeBaseUrl(""))
        assertEquals("", normalizeBaseUrl("   "))
        assertEquals("", normalizeBaseUrl("https://api.example.com/" + "a".repeat(500)))
        // 512 字符以内合法
        val longButOk = "https://a.example.com/" + "b".repeat(512 - "https://a.example.com/".length)
        assertEquals(512, normalizeBaseUrl(longButOk).length)
    }

    @Test
    fun chatCompletionsUrlDoesNotDuplicateSuffix() {
        assertEquals("https://api.example.com/v1/chat/completions", buildChatCompletionsUrl("https://api.example.com/v1"))
        assertEquals("https://api.example.com/v1/chat/completions", buildChatCompletionsUrl("https://api.example.com/v1/"))
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            buildChatCompletionsUrl("https://api.example.com/v1/chat/completions"),
        )
        assertEquals(
            "https://api.example.com/v1/chat/completions",
            buildChatCompletionsUrl("https://api.example.com/v1/chat/completions/"),
        )
        assertEquals("", buildChatCompletionsUrl("http://api.example.com/v1"))
    }

    @Test
    fun modelValidation() {
        assertEquals("", validateCloudModel("gpt-4o-mini"))
        assertEquals("", validateCloudModel("deepseek-ai/DeepSeek-V3:latest"))
        assertEquals("", validateCloudModel("org/model@2026+beta_v1.2"))
        assertEquals("", validateCloudModel("a"))
        assertEquals("", validateCloudModel("a".repeat(128)))
        assertTrue(validateCloudModel("").isNotEmpty())
        assertTrue(validateCloudModel("   ").isNotEmpty())
        assertTrue(validateCloudModel("a".repeat(129)).isNotEmpty())
        assertTrue(validateCloudModel(".bad").isNotEmpty())
        assertTrue(validateCloudModel("bad model").isNotEmpty())
        assertTrue(validateCloudModel("bad;model").isNotEmpty())
        assertTrue(validateCloudModel("bad?model=1").isNotEmpty())
        assertTrue(validateCloudModel("模型").isNotEmpty())
        assertTrue(validateCloudModel("-leading-dash").isNotEmpty())
    }

    @Test
    fun apiKeyValidation() {
        assertEquals("", validateCloudApiKey("sk-abc_123-XYZ"))
        assertTrue(validateCloudApiKey("").isNotEmpty())
        assertTrue(validateCloudApiKey("   ").isNotEmpty())
        assertTrue(validateCloudApiKey("has space").isNotEmpty())
        assertTrue(validateCloudApiKey("line\nbreak").isNotEmpty())
        assertTrue(validateCloudApiKey("tab\there").isNotEmpty())
        assertTrue(validateCloudApiKey("中文key").isNotEmpty())
        assertTrue(validateCloudApiKey("a".repeat(4097)).isNotEmpty())
        assertEquals("", validateCloudApiKey("a".repeat(4096)))
    }

    @Test
    fun timeoutClamp() {
        assertEquals(30_000L, clampCloudTimeout(Double.NaN))
        assertEquals(30_000L, clampCloudTimeout(Double.POSITIVE_INFINITY))
        assertEquals(5_000L, clampCloudTimeout(0.0))
        assertEquals(5_000L, clampCloudTimeout(1000.0))
        assertEquals(5_000L, clampCloudTimeout(4999.0))
        assertEquals(5000L, clampCloudTimeout(5000.0))
        assertEquals(30_000L, clampCloudTimeout(30_000.0))
        assertEquals(120_000L, clampCloudTimeout(120_000.0))
        assertEquals(120_000L, clampCloudTimeout(999_999.0))
    }

    @Test
    fun toolModeNormalization() {
        assertEquals("auto", normalizeToolMode("auto"))
        assertEquals("prompt", normalizeToolMode("  PROMPT "))
        assertEquals("off", normalizeToolMode("off"))
        assertEquals("auto", normalizeToolMode("bogus"))
        assertEquals("auto", normalizeToolMode(""))
        assertEquals("auto", normalizeToolMode(null))
    }

    @Test
    fun defaultConfigMatchesSpec() {
        val c = CloudLlmConfig()
        assertEquals(1, c.version)
        assertEquals("https://api.openai.com/v1", c.baseUrl)
        assertEquals("", c.model)
        assertEquals(30_000L, c.timeoutMs)
        assertTrue(c.fallbackLocal)
        assertFalse(c.privacyAccepted)
        assertEquals("auto", c.toolMode)
        assertEquals("", c.systemPromptOverride)
        val json = c.toJson()
        assertFalse(json.contains("apiKey", ignoreCase = true))
        assertFalse(json.contains("sk-"))
    }

    @Test
    fun parseCorruptJsonFallsBackToDefaults() {
        val c = CloudLlmConfig.parse("{not valid json")
        assertEquals(CloudLlmConfig.default(), c)
        assertEquals(CloudLlmConfig.default(), CloudLlmConfig.parse(""))
        assertEquals(CloudLlmConfig.default(), CloudLlmConfig.parse("[]"))
    }

    @Test
    fun parseSanitizesBadFields() {
        val raw = """
            {
              "baseUrl": "http://evil.example.com/v1",
              "model": "bad model!",
              "timeoutMs": 1,
              "fallbackLocal": "no",
              "privacyAccepted": "true",
              "toolMode": "weird",
              "systemPromptOverride": "  custom env  "
            }
        """.trimIndent()
        val c = CloudLlmConfig.parse(raw)
        assertEquals("https://api.openai.com/v1", c.baseUrl)
        assertEquals("", c.model)
        assertEquals(5000L, c.timeoutMs)
        assertTrue(c.fallbackLocal) // 非 boolean → 默认 true
        assertFalse(c.privacyAccepted) // 只认 boolean true
        assertEquals("auto", c.toolMode)
        assertEquals("custom env", c.systemPromptOverride)

        val tooLong = CloudLlmConfig.parse(
            """{"baseUrl":"https://api.example.com/v1","model":"m1","timeoutMs":999999,"privacyAccepted":true,"toolMode":"off","systemPromptOverride":"${"x".repeat(8001)}"}""",
        )
        assertEquals("https://api.example.com/v1", tooLong.baseUrl)
        assertEquals("m1", tooLong.model)
        assertEquals(120_000L, tooLong.timeoutMs)
        assertTrue(tooLong.privacyAccepted)
        assertEquals("off", tooLong.toolMode)
        assertEquals("", tooLong.systemPromptOverride)
    }

    @Test
    fun storeRoundTripAndCorruptFileFallback() {
        val file = File(tmp.root, "llm_cloud.json")
        val store = CloudLlmConfigStore(file)
        val conf = CloudLlmConfig(
            baseUrl = "https://api.example.com/v1/",
            model = "gpt-4o-mini",
            timeoutMs = 20_000L,
            fallbackLocal = false,
            privacyAccepted = true,
            toolMode = "prompt",
            systemPromptOverride = "env text",
        ).copy(baseUrl = "https://api.example.com/v1")
        assertTrue(store.save(conf))
        assertEquals(conf, store.load())
        val text = file.readText()
        assertTrue(text.contains("\"model\":\"gpt-4o-mini\""))
        assertFalse(text.contains("apiKey"))
        // 坏 JSON 降级默认
        file.writeText("{broken")
        assertEquals(CloudLlmConfig.default(), store.load())
        // 无临时文件残留
        assertFalse(File(tmp.root, "llm_cloud.json.tmp").exists())
    }

    @Test
    fun sanitizeErrorRedactsKeyAndTruncates() {
        val key = "sk-super-secret-1234567890"
        val out = sanitizeCloudError("failed with $key\nand more", key)
        assertFalse(out.contains(key))
        assertTrue(out.contains("***"))
        assertFalse(out.contains("\n"))
        val long = sanitizeCloudError("x".repeat(200))
        assertEquals(121, long.length)
        assertTrue(long.endsWith("…"))
    }

    @Test
    fun inferenceModeDefaultsToLocalAndPersists() {
        val dir = tmp.newFolder("mode")
        // 默认 / 文件不存在 → local
        assertEquals(InferenceMode.LOCAL, InferenceMode.read(dir))
        assertTrue(InferenceMode.write(dir, InferenceMode.CLOUD))
        assertEquals(InferenceMode.CLOUD, InferenceMode.read(dir))
        assertEquals("cloud", InferenceMode.fileOf(dir).readText().trim())
        assertTrue(InferenceMode.write(dir, InferenceMode.LOCAL))
        assertEquals(InferenceMode.LOCAL, InferenceMode.read(dir))
        // 非法内容 → local；大小写/空白容忍
        InferenceMode.fileOf(dir).writeText("weird\n")
        assertEquals(InferenceMode.LOCAL, InferenceMode.read(dir))
        InferenceMode.fileOf(dir).writeText(" CLOUD \n")
        assertEquals(InferenceMode.CLOUD, InferenceMode.read(dir))
        // 写入非法值按 local 落盘
        assertTrue(InferenceMode.write(dir, "bogus"))
        assertEquals(InferenceMode.LOCAL, InferenceMode.read(dir))
        assertFalse(File(dir, "inference_mode.txt.tmp").exists())
    }
}
