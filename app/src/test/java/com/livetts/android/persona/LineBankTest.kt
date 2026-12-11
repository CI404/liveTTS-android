package com.livetts.android.persona

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.random.Random

/**
 * [LineBank] 的单测（纯 JVM）。
 *
 * 规格依据：docs/assets/LCARD_SPEC.md §9 决策 6/7（`lines.json` 格式、轻点 key 契约）、
 * PORT §9.3（送 TTS 的日语文本不能含阿拉伯数字）。
 *
 * 这里刻意**不依赖真角色卡**：`lines.json` 的内容由字符串/临时 ZIP 构造，
 * 真卡只在最后一条可选用例里验证（卡不在就 skip）。
 */
class LineBankTest {

    /** 真实 `lines.json` 的缩略版：字段名、嵌套数组、转义都照原样。 */
    private val json = """
        {
         "model": "HK416",
         "sample_rate": 22050,
         "lines": [
          {
           "key": "hello",
           "text": "こんにちは、指揮官。",
           "zh": "你好，指挥官。",
           "ids": [0, 24, 0, 28],
           "w_ceil": [1, 2, 2, 3]
          },
          {
           "key": "tap_head",
           "text": "な、なに…？",
           "zh": "什、什么…？",
           "ids": [],
           "w_ceil": []
          },
          {
           "key": "no_text",
           "zh": "没有 text 字段的条目要跳过"
          },
          {
           "key": "escaped",
           "text": "あ\"い\nう",
           "zh": "诶"
          },
          {
           "key": "uni",
           "text": "\u3042\u3044",
           "zh": "ai"
          }
         ]
        }
    """.trimIndent()

    @Before
    fun reset() {
        LineBank.configure(null)
        LineBank.clear()
        LineBank.logger = null
    }

    @After
    fun tearDown() {
        LineBank.configure(null)
        LineBank.clear()
        LineBank.logger = null
    }

    // ----------------------------------------------------- 内置兜底

    @Test
    fun builtinLinesAreUsedWhenNoCardIsConfigured() {
        assertEquals(LineBank.DEFAULT_LINES.size, LineBank.current().size)
        assertTrue(LineBank.source().startsWith("builtin"))
        assertTrue(LineBank.DEFAULT_LINES.size in 5..10)
    }

    @Test
    fun defaultLinesAreSafeForTts() {
        for (line in LineBank.DEFAULT_LINES) {
            assertTrue("empty key", line.key.isNotEmpty())
            assertTrue("empty text", line.text.isNotEmpty())
            assertTrue("empty zh", line.zh.isNotEmpty())
            // G2P 会丢掉阿拉伯数字（PORT §9.3）：内置台词不能含数字
            assertFalse("digit in ${line.text}", TtsText.hasAsciiDigit(line.text))
            assertFalse("digit in ${line.zh}", TtsText.hasAsciiDigit(line.zh))
        }
    }

    @Test
    fun defaultLinesCoverBothTapContracts() {
        // LCARD §9 决策 7：头部 ['tap_head','hello','wait','good']，身体 ['tap_body','ready','thanks','bye']
        val keys = LineBank.DEFAULT_LINES.map { it.key }.toSet()
        for (key in listOf("tap_head", "hello", "wait", "good", "tap_body", "ready", "thanks", "bye")) {
            assertTrue("缺少 key=$key", key in keys)
        }
    }

    // -------------------------------------------------- lines.json 解析

    @Test
    fun parseRealisticLinesJson() {
        val lines = LineBank.parseLinesJson(json)
        assertEquals(4, lines.size) // no_text 被跳过
        assertEquals("hello", lines[0].key)
        assertEquals("こんにちは、指揮官。", lines[0].text)
        assertEquals("你好，指挥官。", lines[0].zh)
        assertEquals("な、なに…？", lines[1].text)
        assertEquals("あ\"い\nう", lines[2].text)
        assertEquals("あい", lines[3].text) // \u3042\u3044
    }

    @Test
    fun parseIsTolerantOfMissingOrBrokenParts() {
        assertEquals(0, LineBank.parseLinesJson("{}").size)
        assertEquals(0, LineBank.parseLinesJson("").size)
        assertEquals(0, LineBank.parseLinesJson("not json at all").size)
        assertEquals(0, LineBank.parseLinesJson("{\"lines\": []}").size)
        // 截断的 JSON：能解析多少算多少，不抛异常
        val truncated = "{\"lines\": [{\"key\": \"a\", \"text\": \"あ\"}, {\"key\": \"b\", \"tex"
        assertEquals(1, LineBank.parseLinesJson(truncated).size)
    }

    @Test
    fun parseSkipsNestedStructuresAroundStringFields() {
        val weird = "{\"lines\": [{\"meta\": {\"x\": \"dot\"}, \"key\": \"k\", \"text\": \"あ。\", \"ids\": [[1, 2], [3]]}]}"
        val lines = LineBank.parseLinesJson(weird)
        assertEquals(1, lines.size)
        assertEquals("k", lines[0].key)
        assertEquals("あ。", lines[0].text)
    }

    // ------------------------------------------------ ZIP / 目录 / 坏路径

    @Test
    fun readsLinesFromZipWithoutTouchingOtherEntries() {
        val zip = File.createTempFile("a11-lines", ".lcard")
        zip.deleteOnExit()
        try {
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("lines.json"))
                zos.write(json.toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
                // 放一个比较大的“模型文件”条目：只读中央目录 + lines.json，不应解压它
                zos.putNextEntry(ZipEntry("vits/mel2wav.ms"))
                zos.write(ByteArray(1 shl 20))
                zos.closeEntry()
            }
            LineBank.configureCard(zip)
            val lines = LineBank.current()
            assertEquals(4, lines.size)
            assertEquals("こんにちは、指揮官。", lines[0].text)
            assertTrue(LineBank.source(), LineBank.source().startsWith("card:"))
            assertNotNull(LineBank.byKey("hello"))
        } finally {
            zip.delete()
        }
    }

    @Test
    fun zipWithoutLinesJsonFallsBackToBuiltin() {
        val zip = File.createTempFile("a11-empty", ".lcard")
        zip.deleteOnExit()
        try {
            ZipOutputStream(zip.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                zos.write("{}".toByteArray(StandardCharsets.UTF_8))
                zos.closeEntry()
            }
            LineBank.configureCard(zip)
            assertEquals(LineBank.DEFAULT_LINES.size, LineBank.current().size)
            assertTrue(LineBank.source().startsWith("builtin"))
        } finally {
            zip.delete()
        }
    }

    @Test
    fun readsLinesFromUnpackedCardDirectory() {
        val dir = File.createTempFile("a11-card", "")
        assertTrue(dir.delete())
        assertTrue(dir.mkdirs())
        try {
            File(dir, "lines.json").writeText(json, StandardCharsets.UTF_8)
            LineBank.configureCard(dir)
            assertEquals(4, LineBank.current().size)
        } finally {
            File(dir, "lines.json").delete()
            dir.delete()
        }
    }

    @Test
    fun missingCardFallsBackToBuiltin() {
        val logs = ArrayList<String>()
        LineBank.logger = { logs += it }
        LineBank.configure("/definitely/not/here.lcard")
        assertEquals(LineBank.DEFAULT_LINES.size, LineBank.current().size)
        assertTrue(LineBank.source().startsWith("builtin"))
        assertTrue(logs.isNotEmpty())
    }

    @Test
    fun garbageFileFallsBackToBuiltin() {
        val file = File.createTempFile("a11-garbage", ".lcard")
        file.deleteOnExit()
        try {
            file.writeText("this is not a zip", StandardCharsets.UTF_8)
            LineBank.configureCard(file)
            assertEquals(LineBank.DEFAULT_LINES.size, LineBank.current().size)
            assertTrue(LineBank.source().startsWith("builtin"))
        } finally {
            file.delete()
        }
    }

    // -------------------------------------------------------- 取台词

    @Test
    fun tapHeadAndBodyUseTheirKeyContracts() {
        LineBank.configure(null)
        val headKeys = setOf("tap_head", "hello", "wait", "good")
        val bodyKeys = setOf("tap_body", "ready", "thanks", "bye")
        repeat(20) { seed ->
            assertTrue(LineBank.tapHead(Random(seed)).key in headKeys)
            assertTrue(LineBank.tapBody(Random(seed)).key in bodyKeys)
        }
    }

    @Test
    fun randomDoesNotRepeatTheSameLineTwiceInARow() {
        LineBank.configure(null)
        var previous = LineBank.random(Random(7)).text
        repeat(50) {
            val next = LineBank.random(Random(it)).text
            assertFalse("连续两句相同: $next", next == previous)
            previous = next
        }
    }

    @Test
    fun randomStaysInPool() {
        LineBank.configure(null)
        val pool = LineBank.DEFAULT_LINES.map { it.text }.toSet()
        repeat(30) { assertTrue(LineBank.random(Random(it)).text in pool) }
    }

    @Test
    fun byKeyReturnsNullWhenAbsent() {
        LineBank.configure(null)
        assertEquals("こんにちは。", LineBank.byKey("hello")?.text)
        assertEquals(null, LineBank.byKey("nope"))
    }

    // ------------------------------------------------------- 真卡（可选）

    /**
     * 真卡验证：113 MB 的 ZIP 里只取 `lines.json`，必须快且只出 10 条台词。
     *
     * 卡不在本机就 skip（`Assume`），CI 上没有 `<assets-dir>` 也能过。
     */
    @Test
    fun realCardLinesIfPresent() {
        val card = File("<assets-dir>/_cards/hk416_full.lcard")
        Assume.assumeTrue("真卡不在本机，跳过", card.isFile)

        LineBank.configureCard(card)
        val t0 = System.nanoTime()
        val lines = LineBank.current()
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000

        assertEquals(10, lines.size)
        assertEquals("hello", lines[0].key)
        assertEquals("こんにちは、指揮官。", lines[0].text)
        assertEquals("你好，指挥官。", lines[0].zh)
        assertEquals("tap_head", lines[4].key)
        assertTrue("读真卡用了 ${elapsedMs}ms（只该解压 1.1KB）", elapsedMs < 3000)
        assertTrue(LineBank.source().startsWith("card:"))
    }
}
