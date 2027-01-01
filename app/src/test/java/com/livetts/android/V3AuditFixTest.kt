package com.livetts.android

import com.livetts.android.core.Companion as Memory
import com.livetts.android.core.ConversationController
import com.livetts.android.space.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.util.TimeZone

/**
 * AND-V3-001 ~ 006 回归测试。使用纯 JVM FakeContext 驱动真实业务入口
 * （Companion.facts/update/prompt/diary、Facts.decode/encode、Book.decode/encode/change）。
 */
class V3AuditFixTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun ctx(): FakeContext = FakeContext(tmp.newFolder("ctx"))
    private fun factsJson(card: String, vararg rows: JSONObject) = JSONObject()
        .put("schema", "livetts.facts/1").put("cardId", card)
        .put("facts", JSONArray().also { a -> rows.forEach { a.put(it) } }).toString()
    private fun factRow(text: String, key: String = "other:$text", id: String = "f_a", kind: String = "other") =
        JSONObject().put("id", id).put("kind", kind).put("text", text).put("key", key)
            .put("createdAt", 1L).put("updatedAt", 1L).put("locked", false)
    private fun bookJson(vararg rows: JSONObject) = JSONObject()
        .put("schema", "livetts.companion/1")
        .put("items", JSONArray().also { a -> rows.forEach { a.put(it) } }).toString()
    private fun itemRow(title: String, due: Long, kind: String = "task", id: String = "i1", done: Boolean = false) =
        JSONObject().put("id", id).put("kind", kind).put("title", title).put("due", due).put("done", done)
    private fun withZone(zone: String, block: () -> Unit) {
        val old = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(zone))
            block()
        } finally { TimeZone.setDefault(old) }
    }
    private fun FakeContext.prefs(name: String) = rawPrefs(name) as FakeContext.FakePrefs

    // ---------------------------------------------------------------- AND-V3-001
    @Test fun diaryClearCopyDistinguishesCurrentAndAll() {
        assertEquals("清空当前角色日记？", DiaryClearFlow.title(DiaryClearStep.CURRENT))
        assertTrue(DiaryClearFlow.body(DiaryClearStep.CURRENT, "小明").contains("只清空「小明」最近 30 天的日记"))
        assertEquals("清空全部角色的日记？", DiaryClearFlow.title(DiaryClearStep.ALL_FIRST))
        for (step in listOf(DiaryClearStep.ALL_FIRST, DiaryClearStep.ALL_SECOND)) {
            val body = DiaryClearFlow.body(step, "小明")
            assertTrue(body.contains("危险操作"))
            assertTrue(body.contains("这将清空所有角色的日记，操作不可撤销"))
            assertFalse(body.contains("只清空所选角色"))
        }
        assertFalse(DiaryClearFlow.confirmed(DiaryClearStep.ALL_FIRST))
        assertTrue(DiaryClearFlow.confirmed(DiaryClearStep.ALL_SECOND))
    }

    @Test fun diaryClearAllRequiresIndependentSecondConfirmation() {
        var step = DiaryClearStep.NONE
        step = DiaryClearFlow.request(step, true)
        assertEquals(DiaryClearStep.ALL_FIRST, step)
        assertFalse(DiaryClearFlow.confirmed(step))
        step = DiaryClearStep.NONE
        assertEquals(DiaryClearStep.NONE, step)
        step = DiaryClearFlow.request(step, true)
        assertEquals(DiaryClearStep.ALL_FIRST, step)
        step = DiaryClearFlow.request(step, true)
        assertEquals(DiaryClearStep.ALL_SECOND, step)
        assertTrue(DiaryClearFlow.confirmed(step))
        // 当前角色始终一次确认
        assertEquals(DiaryClearStep.CURRENT, DiaryClearFlow.request(DiaryClearStep.NONE, false))
        assertTrue(DiaryClearFlow.confirmed(DiaryClearStep.CURRENT))
    }

    @Test fun diaryCancelLeavesEveryPrefUntouched() {
        val c = ctx()
        Memory.update(c, "c1", listOf(Fact("喜欢茶", true, "manual", "f_1", "like")))
        Memory.diary(c, "c1", "今天一起喝茶聊天")
        val store = SpaceStore(c)
        store.save(listOf(Item("整理书桌", LocalDate.of(2026, 12, 28).time())))
        val before = c.prefs("companion_c1").data().toMap()
        val beforeSpace = c.prefs("space_v1").data().toMap()
        // 取消任意一步：只置状态，绝不调用 executeDiaryClear
        var step = DiaryClearFlow.request(DiaryClearStep.NONE, false)
        step = DiaryClearStep.NONE
        assertEquals(DiaryClearStep.NONE, step)
        step = DiaryClearFlow.request(DiaryClearStep.NONE, true)
        step = DiaryClearStep.NONE
        step = DiaryClearFlow.request(DiaryClearStep.NONE, true)
        step = DiaryClearFlow.request(step, true)
        assertTrue(DiaryClearFlow.confirmed(step))
        assertEquals(before, c.prefs("companion_c1").data())
        assertEquals(beforeSpace, c.prefs("space_v1").data())
        assertTrue(Memory.diary(c, "c1").isNotEmpty())
    }

    @Test fun diaryClearOnlyRemovesJournalAndKeepsAllOtherData() {
        val c = ctx()
        val fact = Fact("喜欢茶", true, "manual", "f_1", "like")
        Memory.update(c, "c1", listOf(fact))
        Memory.diary(c, "c1", "今天一起喝茶聊天")
        val store = SpaceStore(c)
        val items = listOf(Item("整理书桌", LocalDate.of(2026, 12, 28).time()))
        store.save(items)
        c.prefs("companion_c1").data()["reminder"] = "明天九点"
        executeDiaryClear(c, "c1", false)
        assertEquals(listOf(fact), Memory.facts(c, "c1"))
        assertEquals("喜欢茶", Memory.memory(c, "c1"))
        assertTrue(Memory.diary(c, "c1").isEmpty())
        assertEquals(items, store.items())
        assertEquals("明天九点", c.prefs("companion_c1").data()["reminder"])
        assertFalse(c.prefs("companion_c1").data().containsKey("facts_quarantine"))
        // 全部角色清空同样只碰 journal
        Memory.diary(c, "c1", "今天一起喝茶聊天")
        Memory.diary(c, null, "默认角色聊天")
        val cardDir = File(c.filesDir, "cards/c1").apply { mkdirs() }
        File(cardDir, "manifest.json").writeText(
            """{"format":"lcard","version":1,"id":"c1","name":"C1","contents":{"live2d":{"entry":"a"}}}"""
        )
        executeDiaryClear(c, null, true)
        assertTrue(Memory.diary(c, "c1").isEmpty())
        assertTrue(Memory.diary(c, null).isEmpty())
        assertEquals(listOf(fact), Memory.facts(c, "c1"))
        assertEquals(items, store.items())
    }

    // ---------------------------------------------------------------- AND-V3-002
    @Test fun sensitiveRulesAlignWithHarmonyAcrossScriptsAndSeparators() {
        for (s in listOf(
            "密码", "密碼", "密 碼", "密-码", "密\u200B码", "密。码", "密碼：123",
            "验证码", "驗證碼", "验-证-码", "银行卡", "銀行卡", "身份证", "身份證", "身分證",
            "手机号", "手機號", "住址", "家庭地址", "工资", "工資", "病历", "病歷", "密钥", "金鑰", "口令",
            "password", "PASSWORD", "ｐａｓｓｗｏｒｄ", "p a s s w o r d", "passw0rd", "p@ssword",
            "api key", "API-KEY", "api_key", "bearer abc", "sk-abcdef", "token", "bank card",
            "credit card", "phone number", "passport", "my ssn", "IBAN", "otp", "cvv", "address", "salary",
            "1234567890", "a@b.com"
        )) assertTrue("应判敏感: $s", Facts.privateText(s))
        for (s in listOf("我的生日是六月一日", "喜欢喝茶", "今天去公园散步", "读了一本小说", "记得带伞"))
            assertFalse("不应误伤: $s", Facts.privateText(s))
    }

    @Test fun sensitiveKeyIsSanitizedNeverPersistedOnExport() {
        val raw = factsJson("sample", factRow("tea", "other:密码TEST_ONLY"))
        val decoded = Facts.decode("sample", raw, true)
        assertEquals(1, decoded.size)
        assertEquals("tea", decoded[0].text)
        assertEquals("other:tea", decoded[0].key)
        assertNotNull(Facts.lastReport)
        val exported = Facts.encode("sample", decoded)
        assertFalse(exported.contains("TEST_ONLY"))
        assertFalse(exported.contains("密码"))
        assertEquals(decoded, Facts.decode("sample", exported, true))
    }

    @Test fun encodeRejectsSensitiveTextOrKeyInsteadOfWriting() {
        assertTrue(runCatching { Facts.encode("sample", listOf(Fact("tea", key = "other:密码TEST_ONLY"))) }.isFailure)
        assertTrue(runCatching { Facts.encode("sample", listOf(Fact("我的密码是123456"))) }.isFailure)
        assertTrue(runCatching { Facts.encode("sample", listOf(Fact("喜欢茶", key = "like:密码"))) }.isFailure)
        val ok = Facts.encode("sample", listOf(Fact("喜欢茶")))
        assertTrue(ok.contains("other:喜欢茶"))
    }

    @Test fun sensitiveTextImportCannotOverwriteExistingFacts() {
        val c = ctx()
        val existing = Fact("喜欢茶", true, "manual", "f_keep", "like")
        Memory.update(c, "c1", listOf(existing))
        val before = c.prefs("companion_c1").data()["facts"] as String
        // 敏感正文导入：预览即拒绝，原有数据零覆盖
        assertTrue(runCatching {
            val bad = Facts.decodeWithReport("c1", factsJson("c1", factRow("密码123456")), true)
            Memory.update(c, "c1", bad.rows)
        }.isFailure)
        assertEquals(before, c.prefs("companion_c1").data()["facts"])
        assertEquals(listOf(existing), Memory.facts(c, "c1"))
    }

    @Test fun legacyForeignKeysArePreservedWithoutLosingEntries() {
        val raw = factsJson("c1", factRow("喜欢茶", "other:旧标签"), factRow("喜欢咖啡", "other:旧备注", "f_b"))
        val rows = Facts.decode("c1", raw, false)
        assertEquals(2, rows.size)
        // 非敏感的外部键原样保留（兼容鸿蒙合法短键），条目零丢失、可双向回传
        assertEquals("other:旧标签", rows[0].key)
        assertEquals("other:旧备注", rows[1].key)
        assertEquals(rows, Facts.decode("c1", Facts.encode("c1", rows), false))
        assertEquals(2, Facts.decode("c1", Facts.encode("c1", rows), true).size)
    }

    @Test fun corruptFactsDegradeSafelyWithoutDeletingOrOverwriting() {
        val c = ctx()
        val broken = "{not-json"
        c.prefs("companion_c1").data()["facts"] = broken
        assertTrue(Memory.facts(c, "c1").isEmpty())
        assertNotNull(Memory.lastFactsError)
        assertEquals(broken, c.prefs("companion_c1").data()["facts"])
        assertFalse(Memory.updateIfCurrent(c, "c1", emptyList(), listOf(Fact("覆盖"))))
        assertEquals(broken, c.prefs("companion_c1").data()["facts"])
        // 显式保存时先隔离原文，不静默丢弃
        Memory.update(c, "c1", listOf(Fact("喜欢茶")))
        assertEquals(broken, c.prefs("companion_c1").data()["facts_quarantine"])
        assertEquals(listOf("喜欢茶"), Memory.facts(c, "c1").map { it.text })
    }

    @Test fun saveUpdateAndUpdateIfCurrentShareFactsValidation() {
        val c = ctx()
        Memory.save(c, "c1", "喜欢茶\n我的密码是123456")
        assertEquals(listOf("喜欢茶"), Memory.facts(c, "c1").map { it.text })
        assertTrue(runCatching { Memory.update(c, "c1", listOf(Fact("tea", key = "other:密码TEST_ONLY"))) }.isFailure)
        val current = Memory.facts(c, "c1")
        assertTrue(Memory.updateIfCurrent(c, "c1", current,
            listOf(current.single().copy(text = "喜欢咖啡", kind = "like", key = "like:喜欢咖啡"))))
        assertEquals("like:喜欢咖啡", Memory.facts(c, "c1").single().key)
    }

    // ---------------------------------------------------------------- AND-V3-003
    @Test fun promptUsesCompleteTitleViaRealBusinessEntry() {
        val c = ctx()
        Memory.update(c, "c1", listOf(
            Fact("喜欢喝茶", false, "manual", "f_2", "like"),
            Fact("《它的一生》很感人", true, "manual", "f_1", "like")
        ))
        val out = Memory.prompt(c, "c1", "《它的一生》里喜欢什么？")
        assertTrue(out.startsWith("关于用户的记忆："))
        assertTrue(out.contains("《它的一生》很感人"))
        assertTrue(out.indexOf("《它的一生》很感人") < out.indexOf("喜欢喝茶"))
        // 完整标题中的「它」未被折叠成独立主体，标题原文完整注入
        assertFalse(out.contains("关于用户的记忆：它"))
    }

    @Test fun promptProtectionBranchSkipsFoldingAndKeepsPriority() {
        val c = ctx()
        Memory.update(c, "c1", listOf(
            Fact("他喜欢茶", false, "manual", "f_2", "like"),
            Fact("用户喜欢咖啡", true, "manual", "f_1", "like")
        ))
        val out = Memory.prompt(c, "c1", "今天天气怎么样？")
        assertTrue(out.contains("关于用户的记忆：用户喜欢咖啡\n他喜欢茶\n今天天气怎么样？"))
    }

    @Test fun promptKeepsSpecialPronounOwnershipUnrewritten() {
        val c = ctx()
        Memory.update(c, "c1", listOf(
            Fact("用户喜欢咖啡", false, "manual", "f_2", "like"),
            Fact("祂喜欢茶", true, "manual", "f_1", "like")
        ))
        val out = Memory.prompt(c, "c1", "祂喜欢什么？")
        assertTrue(out.contains("祂喜欢茶"))
        assertTrue(out.indexOf("祂喜欢茶") < out.indexOf("用户喜欢咖啡"))
        assertFalse(out.contains("它喜欢茶"))
    }

    @Test fun promptKeepsBudgetAndLockedPriority() {
        val c = ctx()
        val rows = (1..20).map { Fact("普通记忆$it", false, "manual", "f_p$it") } +
            listOf(Fact("锁定记忆很重要", true, "manual", "f_lock", "other"))
        Memory.update(c, "c1", rows)
        val out = Memory.prompt(c, "c1", "我的生日是什么时候？")
        val memory = out.substringAfter("关于用户的记忆：").substringBefore("\n我的生日是什么时候？")
        assertTrue(memory.length <= 150)
        assertTrue(memory.contains("锁定记忆很重要"))
    }

    // ---------------------------------------------------------------- AND-V3-004
    @Test fun legacy241CharTaskCanBeKeptConvertedOrShortened() {
        val raw = bookJson(itemRow("x".repeat(241), 0L))
        val items = Book.decode(raw)
        assertEquals(241, items.single().title.length)
        // 探针路径：原样 no-op 编辑必须成功
        assertEquals(items, Book.change(items, items[0], items[0]))
        // 安全整理路径一：转为笔记
        val asNote = Book.change(items, items[0], items[0].copy(kind = "note"))
        assertTrue(asNote.single().note)
        assertEquals(241, asNote.single().title.length)
        assertEquals(asNote, Book.decode(Book.encode(asNote)))
        // 安全整理路径二：缩短到 240 字
        val shortened = Book.change(items, items[0], items[0].copy(title = "x".repeat(240)))
        assertEquals(240, shortened.single().title.length)
        // 完成 / 延期 / 恢复均不丢历史条目
        val done = Book.change(items, items[0], items[0].copy(done = true))
        assertTrue(done.single().done)
        val postponed = Book.change(items, items[0], items[0].copy(due = LocalDate.of(2026, 12, 29).time()))
        assertEquals(LocalDate.of(2026, 12, 29), postponed.single().due.day())
        assertEquals(items, Book.decode(Book.encode(items)))
    }

    @Test fun new241CharTaskIsRejectedInAllCreationPaths() {
        val base = Item("整理", LocalDate.of(2026, 12, 28).time())
        assertTrue(runCatching { Book.add(emptyList(), listOf(Item("x".repeat(241), base.due))) }.isFailure)
        assertTrue(runCatching { Book.split("x".repeat(241)) }.isFailure)
        assertTrue(runCatching { Book.change(listOf(base), base, base.copy(title = "x".repeat(241))) }.isFailure)
        // 普通任务直接转 241 字笔记属于安全整理路径
        assertEquals(241, Book.change(listOf(base), base, base.copy(title = "x".repeat(241), kind = "note"))
            .single().title.length)
        assertTrue(runCatching { Book.change(listOf(base), base, base.copy(kind = "note", title = "x".repeat(1001))) }
            .isFailure)
    }

    @Test fun noteLengthBoundaryAndRoundTrip() {
        val note = Item("n".repeat(1000), LocalDate.of(2026, 12, 28).time(), "note")
        assertEquals(listOf(note), Book.add(emptyList(), listOf(note)))
        assertEquals(listOf(note), Book.decode(Book.encode(listOf(note))))
        assertTrue(runCatching { Book.add(emptyList(), listOf(note.copy(title = "n".repeat(1001)))) }.isFailure)
        assertTrue(runCatching { Book.decode(bookJson(itemRow("n".repeat(1001), 0L, "note"))) }.isFailure)
    }

    // ---------------------------------------------------------------- AND-V3-005
    @Test fun dayBoundaryAcrossTimeZonesNeverProduces1969Or10000() {
        for (tz in listOf("UTC", "Asia/Shanghai", "America/Los_Angeles")) withZone(tz) {
            for (ms in listOf(0L, 253402300799999L, -1L, Long.MAX_VALUE, Long.MIN_VALUE)) {
                val d = ms.day()
                assertTrue("$tz $ms -> $d", d.validDay())
                assertTrue(d.year <= 9999)
                assertNotEquals(1969, d.year)
            }
            assertEquals(if (tz == "Asia/Shanghai") LocalDate.of(1970, 1, 1) else LocalDate.of(9999, 12, 31),
                253402300799999L.day())
            assertEquals(LocalDate.of(1970, 1, 1), 0L.day())
        }
    }

    @Test fun bookRejectsOutOfRangeDueDatesInEveryTimeZone() {
        for (tz in listOf("UTC", "Asia/Shanghai", "America/Los_Angeles")) withZone(tz) {
            for (ms in listOf(-1L, Long.MAX_VALUE, Long.MIN_VALUE, 253402300800000L)) {
                assertTrue(runCatching { Book.decode(bookJson(itemRow("整理", ms))) }.isFailure)
                assertTrue(runCatching { Book.add(emptyList(), listOf(Item("整理", ms))) }.isFailure)
            }
            // 合法历史 epoch 时间戳：任意时区可读、raw due 原样保留、可重新编码往返（历史兼容）
            for (ms in listOf(0L, 253402300799999L)) {
                val row = Book.decode(bookJson(itemRow("整理", ms))).single()
                assertEquals(ms, row.due)
                assertEquals(listOf(row), Book.decode(Book.encode(listOf(row))))
                assertTrue(row.due.day().validDay())
            }
        }
        withZone("America/Los_Angeles") {
            // due=0 在洛杉矶本地是 1969-12-31：历史数据可读可存，显示日期夹到 1970-01-01，raw due 不变
            val row = Book.decode(bookJson(itemRow("整理", 0L))).single()
            assertEquals(0L, row.due)
            assertEquals(LocalDate.of(1970, 1, 1), row.due.day())
            // 新建/改期仍必须映射到当前时区的合法日期 → 洛杉矶新建 due=0 被拒
            assertTrue(runCatching { Book.add(emptyList(), listOf(Item("整理", 0L))) }.isFailure)
            // 编辑历史项但保持 due 不变（完成/转笔记/缩短）：允许，绝不能因时区而无法整理
            assertTrue(Book.change(listOf(row), row, row.copy(done = true)).single().done)
            assertEquals(0L, Book.change(listOf(row), row, row.copy(kind = "note")).single().due)
            // 改 due 仍按新建规则校验
            assertTrue(runCatching { Book.change(listOf(row), row, row.copy(due = 1L)) }.isFailure)
            assertEquals(LocalDate.of(9999, 12, 31),
                Book.decode(bookJson(itemRow("整理", 253402300799999L))).single().due.day())
        }
        withZone("Asia/Shanghai") {
            // 253402300799999 在上海本地是 +10000-01-01：历史数据可读可存可导出，raw due 原样保留，显示夹到 1970-01-01
            val row = Book.decode(bookJson(itemRow("整理", 253402300799999L))).single()
            assertEquals(253402300799999L, row.due)
            assertEquals(LocalDate.of(1970, 1, 1), row.due.day())
            assertEquals(listOf(row), Book.decode(Book.encode(listOf(row))))
            assertTrue(Book.change(listOf(row), row, row.copy(done = true)).single().done)
            // 新建仍必须落在合法显示日期内
            assertTrue(runCatching { Book.add(emptyList(), listOf(Item("整理", 253402300799999L))) }.isFailure)
            // 改 due（换一个仍越界的其它值）按新建规则拒绝
            assertTrue(runCatching { Book.change(listOf(row), row, row.copy(due = 253402300799998L)) }.isFailure)
        }
    }

    @Test fun leapYearsInvalidDatesCrossDayAndDstSwitch() {
        assertTrue(LocalDate.of(2024, 2, 29).validDay())
        assertTrue(runCatching { LocalDate.of(2023, 2, 29) }.isFailure)
        assertTrue(runCatching { LocalDate.parse("2026-02-30") }.isFailure)
        withZone("UTC") { assertEquals(LocalDate.of(1970, 1, 2), 86400000L.day()) }
        withZone("America/Los_Angeles") {
            // 2024-03-10 美国夏令时切换日：本地 02:00 不存在，日界仍为 03-10
            val before = LocalDate.of(2024, 3, 10).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val after = LocalDate.of(2024, 3, 11).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertEquals(LocalDate.of(2024, 3, 10), (before + 3600_000L).day())
            assertEquals(LocalDate.of(2024, 3, 10), (after - 3600_000L).day())
        }
    }

    @Test fun diaryFiltersInvalidDatesAcrossTimeZones() {
        val c = ctx()
        for (tz in listOf("UTC", "Asia/Shanghai", "America/Los_Angeles")) withZone(tz) {
            // 「今天」的日记行必须在当前时区内生成：否则 UTC 与 LA 跨日历日时
            // 测试写的日期会落到被测逻辑的「未来」而被过滤（RC01 的不稳定根因）
            val journal = listOf(
                "1969-12-31 1  越界日记",
                "+10000-01-01 1  越界日记",
                "2026-02-30 1  不存在日期",
                LocalDate.now().toString() + " 1  今天的日记"
            ).joinToString("\n")
            c.prefs("companion_c1").data()["journal"] = journal
            val shown = Memory.diary(c, "c1")
            assertEquals(1, shown.size)
            assertTrue(shown[0].contains("今天的日记"))
        }
    }

    // ---------------------------------------------------------------- AND-V3-006
    @Test fun buildConfigRecordsRealSourceProvenance() {
        assertEquals("3.0.0", BuildConfig.VERSION_NAME)
        assertEquals(9, BuildConfig.VERSION_CODE)
        assertTrue(BuildConfig.SOURCE_COMMIT.matches(Regex("[0-9a-f]{40}")) ||
            BuildConfig.SOURCE_COMMIT == "unavailable")
        assertTrue(BuildConfig.SOURCE_TREE_HASH.matches(Regex("[0-9a-f]{40}")) ||
            BuildConfig.SOURCE_TREE_HASH == "unavailable")
        // 脱离 Git 的源码压缩包构建：两个字段同为 unavailable 属合法状态
        if (BuildConfig.SOURCE_COMMIT.matches(Regex("[0-9a-f]{40}")) &&
            BuildConfig.SOURCE_TREE_HASH.matches(Regex("[0-9a-f]{40}"))) {
            assertNotEquals(BuildConfig.SOURCE_COMMIT, BuildConfig.SOURCE_TREE_HASH)
        }
        assertTrue(BuildConfig.BUILD_COMMAND.isNotBlank())
        assertTrue(BuildConfig.BUILD_TIME.toLongOrNull() != null && BuildConfig.BUILD_TIME.toLong() > 0L)
    }

    // ---------------------------------------------------------------- RC02 DS-02/03/04
    @Test fun harmonyShortKeyImportRoundTrips() {
        // 鸿蒙合法记忆（text=用户喜欢茶，key=like:茶）导入成功且键原样保留，可双向回传
        val rows = Facts.decode("c1", factsJson("c1", factRow("用户喜欢茶", "like:茶", kind = "like")), true)
        assertEquals("用户喜欢茶", rows.single().text)
        assertEquals("like:茶", rows.single().key)
        val c = ctx()
        Memory.update(c, "c1", rows, true, false)
        assertEquals(rows, Memory.facts(c, "c1"))
        assertEquals(rows, Facts.decode("c1", Facts.encode("c1", Memory.facts(c, "c1")), true))
    }
    @Test fun sensitiveKeyNormalizedWithoutDataLoss() {
        val rows = Facts.decodeWithReport("c1", factsJson("c1", factRow("tea", "other:密码TEST_ONLY")), true).rows
        assertEquals("tea", rows.single().text)
        assertFalse(rows.single().key.contains("密码"))
        assertFalse(rows.single().key.contains("TEST_ONLY"))
        val c = FakeContext(tmp.newFolder("ctxA"))
        Memory.update(c, "c1", rows, false, false)
        assertEquals(rows, Memory.facts(c, "c1"))
        val exported = Facts.encode("c1", Memory.facts(c, "c1"))
        assertFalse(exported.contains("TEST_ONLY"))
        // 敏感正文仍拒绝且原有数据零覆盖
        val c2 = ctx()
        Memory.update(c2, "c2", listOf(Fact("合法记忆")), false, false)
        assertTrue(runCatching { Memory.update(c2, "c2", listOf(Fact("密码123456")), false, false) }.isFailure)
        assertEquals(listOf("合法记忆"), Memory.facts(c2, "c2").map { it.text })
        assertEquals("other:合法记忆", Memory.facts(c2, "c2").single().key)
    }
    @Test fun speechTextFollowsCardLanguage() {
        assertEquals("こんにちは", com.livetts.android.core.TurnMood.speechTextFor("ja", "早上好", "こんにちは"))
        assertEquals("早上好", com.livetts.android.core.TurnMood.speechTextFor("zh", "早上好", ""))
        assertEquals("早上好", com.livetts.android.core.TurnMood.speechTextFor("zh", "早上好", "こんにちは"))
        assertEquals("", com.livetts.android.core.TurnMood.speechTextFor("ja", "早上好", ""))
        assertEquals("", com.livetts.android.core.TurnMood.speechTextFor(null, "早上好", ""))
    }
}
