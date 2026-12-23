package com.livetts.android.core.persona

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * [PersonaOverrides] 单测：优先级 / trim / 按卡作用域隔离 / 路径安全 / 长度限制 /
 * UTF-8 无 BOM 原子写 / 写失败与删失败的如实返回。
 */
class PersonaOverridesTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val warnings = ArrayList<String>()

    @Before
    fun setUp() {
        warnings.clear()
        PersonaOverrides.logger = { warnings += it }
    }

    @After
    fun tearDown() {
        PersonaOverrides.logger = null
    }

    private fun filesDir(name: String = "files"): File = tmp.newFolder(name)

    // ------------------------------------------------------- 纯逻辑：优先级

    @Test
    fun resolvePrefersTrimmedOverrideThenCardThenDefault() {
        val ov = PersonaOverrides.resolveForController("  自定义人格  ", "卡内人格")
        assertEquals(PersonaOrigin.OVERRIDE, ov.origin)
        assertEquals("自定义人格", ov.text)

        val card = PersonaOverrides.resolveForController("   ", " 卡内人格 ")
        assertEquals(PersonaOrigin.CARD, card.origin)
        assertEquals("卡内人格", card.text)

        val cardWhenNullOverride = PersonaOverrides.resolveForController(null, "卡内人格")
        assertEquals(PersonaOrigin.CARD, cardWhenNullOverride.origin)
        assertEquals("卡内人格", cardWhenNullOverride.text)

        val def = PersonaOverrides.resolveForController("", " \n\t ")
        assertEquals(PersonaOrigin.DEFAULT, def.origin)
        assertNull("默认分支交给 ConversationController 的内置中性人格", def.text)
    }

    @Test
    fun resolvedTextAndSummaryReflectPriority() {
        val default = "内置中性默认"
        assertEquals("ov", PersonaOverrides.resolvedText(" ov ", "卡内", default))
        assertEquals("卡内", PersonaOverrides.resolvedText("   ", " 卡内 ", default))
        assertEquals(default, PersonaOverrides.resolvedText(null, null, default))
        assertEquals(default, PersonaOverrides.resolvedText(" ", "", default))

        assertEquals("当前：自定义人格（2 字）", PersonaOverrides.summary("测试", "卡内人格很长"))
        assertEquals("当前：角色卡人格（4 字）", PersonaOverrides.summary("  ", "卡内人格"))
        assertEquals("当前：默认中性人格", PersonaOverrides.summary(null, null))
        assertEquals("当前：默认中性人格", PersonaOverrides.summary(" \n ", "  "))
    }

    // ------------------------------------------------------- 作用域与路径安全

    @Test
    fun scopeForCardRejectsUnsafeIdsAndKeepsValidCardIds() {
        assertEquals(".default", PersonaOverrides.scopeForCard(null))
        assertEquals(".default", PersonaOverrides.scopeForCard(""))
        assertEquals(".default", PersonaOverrides.scopeForCard("   "))
        assertEquals("hk416", PersonaOverrides.scopeForCard(" hk416 "))
        assertEquals("card-a_1", PersonaOverrides.scopeForCard("card-a_1"))
        assertEquals("a".repeat(32), PersonaOverrides.scopeForCard("a".repeat(32)))
        // 以下全部是不安全 / 非法 id → 回落默认作用域，绝不拼进路径
        assertEquals(".default", PersonaOverrides.scopeForCard("a".repeat(33)))
        assertEquals(".default", PersonaOverrides.scopeForCard("../evil"))
        assertEquals(".default", PersonaOverrides.scopeForCard("..\\evil"))
        assertEquals(".default", PersonaOverrides.scopeForCard("a/b"))
        assertEquals(".default", PersonaOverrides.scopeForCard("a\\b"))
        assertEquals(".default", PersonaOverrides.scopeForCard("/etc/passwd"))
        assertEquals(".default", PersonaOverrides.scopeForCard("C:evil"))
        assertEquals(".default", PersonaOverrides.scopeForCard("HK416"))
        assertEquals(".default", PersonaOverrides.scopeForCard("卡"))
        assertEquals(".default", PersonaOverrides.scopeForCard("a.b"))
        assertEquals(".default", PersonaOverrides.scopeForCard("a b"))
    }

    @Test
    fun fileForRejectsTraversalAndKeepsFilesUnderOverrideDir() {
        val dir = filesDir()
        val root = File(dir, "persona_overrides")
        assertEquals(File(root, ".default.txt"), PersonaOverrides.fileFor(dir, PersonaOverrides.DEFAULT_SCOPE))
        assertEquals(File(root, "hk416.txt"), PersonaOverrides.fileFor(dir, "hk416"))
        assertNull(PersonaOverrides.fileFor(dir, "../escape"))
        assertNull(PersonaOverrides.fileFor(dir, "a/b"))
        assertNull(PersonaOverrides.fileFor(dir, "a\\b"))
        assertNull(PersonaOverrides.fileFor(dir, ""))
        assertNull(PersonaOverrides.fileFor(dir, ".."))
        assertNull(PersonaOverrides.fileFor(dir, "."))
        assertNull(PersonaOverrides.fileFor(dir, "x".repeat(33)))
        assertNull(PersonaOverrides.fileFor(dir, "hk416.txt"))
        assertFalse(PersonaOverrides.isValidScope("../escape"))
        assertTrue(PersonaOverrides.isValidScope(PersonaOverrides.DEFAULT_SCOPE))
    }

    // ------------------------------------------------------- 按作用域存取

    @Test
    fun saveReadDeleteIsPerScopeAndKeepsDefaultScopeSeparate() {
        val dir = filesDir()
        val default = PersonaOverrides.DEFAULT_SCOPE

        assertEquals(PersonaOverrides.SaveResult.Empty, PersonaOverrides.save(dir, default, " \n "))
        assertNull("空内容不写盘", PersonaOverrides.read(dir, default))

        assertEquals(PersonaOverrides.SaveResult.Saved("默认作用域人格"), PersonaOverrides.save(dir, default, "  默认作用域人格  "))
        assertEquals(PersonaOverrides.SaveResult.Saved("卡 A 人格"), PersonaOverrides.save(dir, "card_a", "卡 A 人格"))
        assertEquals(PersonaOverrides.SaveResult.Saved("卡 B 人格"), PersonaOverrides.save(dir, "card_b", "卡 B 人格"))

        // 每个作用域独立读回
        assertEquals("默认作用域人格", PersonaOverrides.read(dir, default))
        assertEquals("卡 A 人格", PersonaOverrides.read(dir, "card_a"))
        assertEquals("卡 B 人格", PersonaOverrides.read(dir, "card_b"))

        // 删除卡 A：只影响 card_a，其他作用域纹丝不动
        assertEquals(PersonaOverrides.DeleteResult.Deleted, PersonaOverrides.delete(dir, "card_a"))
        assertNull(PersonaOverrides.read(dir, "card_a"))
        assertFalse(File(File(dir, "persona_overrides"), "card_a.txt").exists())
        assertEquals("卡 B 人格", PersonaOverrides.read(dir, "card_b"))
        assertEquals("默认作用域人格", PersonaOverrides.read(dir, default))

        // 再次删除 → Absent（等同已恢复默认，不报错）
        assertEquals(PersonaOverrides.DeleteResult.Absent, PersonaOverrides.delete(dir, "card_a"))
        assertTrue(warnings.isEmpty())

        // 恢复默认后，resolve 回落：卡 A 没有 override → 卡人格；默认没有 override → 默认
        assertEquals(PersonaOrigin.CARD, PersonaOverrides.resolveForController(PersonaOverrides.read(dir, "card_a"), "卡 A 原人格").origin)
        assertNull(PersonaOverrides.resolveForController(PersonaOverrides.read(dir, "card_a"), null).text)
    }

    @Test
    fun saveWritesUtf8WithoutBomOrTrailingNewlineAndReadTrims() {
        val dir = filesDir()
        val text = "あなたは猫。|||你是猫。\n/no_think"
        assertEquals(PersonaOverrides.SaveResult.Saved(text), PersonaOverrides.save(dir, "card_utf", " \n$text\t "))

        val f = File(File(dir, "persona_overrides"), "card_utf.txt")
        assertTrue(f.isFile)
        val bytes = f.readBytes()
        assertEquals(text, String(bytes, Charsets.UTF_8))
        assertEquals(text.toByteArray(Charsets.UTF_8).toList(), bytes.toList())
        assertFalse("不能有 UTF-8 BOM", bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
        assertFalse("不追加结尾换行", bytes.last() == '\n'.code.toByte())

        // 盘上带首尾空白的 override：读取按 trim 后文本生效
        f.writeText("  \n  $text  \n", Charsets.UTF_8)
        assertEquals(text, PersonaOverrides.read(dir, "card_utf"))
    }

    @Test
    fun saveOverwritesAndLeavesNoTempFiles() {
        val dir = filesDir()
        assertEquals(PersonaOverrides.SaveResult.Saved("第一版"), PersonaOverrides.save(dir, "card_x", "第一版"))
        assertEquals(PersonaOverrides.SaveResult.Saved("第二版更好"), PersonaOverrides.save(dir, "card_x", "第二版更好"))
        assertEquals("第二版更好", PersonaOverrides.read(dir, "card_x"))
        val names = File(dir, "persona_overrides").listFiles()?.map { it.name }?.sorted().orEmpty()
        assertEquals(listOf("card_x.txt"), names)
        assertTrue("成功写入不应留下 .tmp", names.none { it.contains(".tmp") })
    }

    @Test
    fun saveRejectsEmptyWhitespaceAndOverLimitWithoutTouchingExistingOverride() {
        val dir = filesDir()
        assertEquals(PersonaOverrides.SaveResult.Saved("原人格"), PersonaOverrides.save(dir, "card_lim", "原人格"))

        assertEquals(PersonaOverrides.SaveResult.Empty, PersonaOverrides.save(dir, "card_lim", ""))
        assertEquals(PersonaOverrides.SaveResult.Empty, PersonaOverrides.save(dir, "card_lim", " \n\t "))
        val over = PersonaOverrides.save(dir, "card_lim", "a".repeat(PersonaOverrides.MAX_CHARS + 1))
        assertEquals(PersonaOverrides.SaveResult.TooLong(PersonaOverrides.MAX_CHARS + 1), over)
        // 失败不能破坏盘上原有内容
        assertEquals("原人格", PersonaOverrides.read(dir, "card_lim"))
        assertEquals("原人格", File(File(dir, "persona_overrides"), "card_lim.txt").readText(Charsets.UTF_8))

        // 新作用域超长 → 不会创建文件
        assertEquals(
            PersonaOverrides.SaveResult.TooLong(PersonaOverrides.MAX_CHARS + 1),
            PersonaOverrides.save(dir, "card_new", "b".repeat(PersonaOverrides.MAX_CHARS + 1)),
        )
        assertNull(PersonaOverrides.read(dir, "card_new"))
        assertFalse(File(File(dir, "persona_overrides"), "card_new.txt").exists())
    }

    @Test
    fun saveAtExactLimitIsAcceptedAfterTrim() {
        val dir = filesDir()
        val exact = "x".repeat(PersonaOverrides.MAX_CHARS)
        assertEquals(PersonaOverrides.SaveResult.Saved(exact), PersonaOverrides.save(dir, "card_ok", "  $exact  \n"))
        assertEquals(PersonaOverrides.MAX_CHARS, PersonaOverrides.read(dir, "card_ok")?.length)
        assertEquals("当前：自定义人格（4000 字）", PersonaOverrides.summary(PersonaOverrides.read(dir, "card_ok"), null))
    }

    @Test
    fun invalidScopeIsRejectedWithoutTouchingDisk() {
        val dir = filesDir()
        for (bad in listOf("../escape", "a/b", "a\\b", "", ".hidden", "x".repeat(33))) {
            assertEquals(
                "scope=$bad",
                PersonaOverrides.SaveResult.InvalidScope,
                PersonaOverrides.save(dir, bad, "人格"),
            )
            assertEquals(PersonaOverrides.DeleteResult.InvalidScope, PersonaOverrides.delete(dir, bad))
            assertNull(PersonaOverrides.read(dir, bad))
        }
        assertFalse(File(dir, "persona_overrides").exists())
        assertFalse(File(tmp.root, "escape.txt").exists())
    }

    @Test
    fun readReturnsNullForMissingBlankOrDirectoryTarget() {
        val dir = filesDir()
        assertNull(PersonaOverrides.read(dir, "missing"))
        val target = File(File(dir, "persona_overrides").apply { mkdirs() }, "blank.txt")
        target.writeText("  \n\t ", Charsets.UTF_8)
        assertNull("仅空白的 override 视为不存在", PersonaOverrides.read(dir, "blank"))
        assertTrue(target.delete())
        assertTrue(target.mkdir())
        assertNull("目标不是普通文件 → 不读取", PersonaOverrides.read(dir, "blank"))
        assertTrue("非普通文件要记日志", warnings.any { it.contains("not a regular file") })
    }

    // ------------------------------------------------------- 失败语义

    @Test
    fun saveFailsWhenOverrideDirIsBlockedByRegularFile() {
        val dir = filesDir()
        val blocker = File(dir, "persona_overrides")
        blocker.writeText("not a directory")
        val r = PersonaOverrides.save(dir, "card_a", "人格")
        assertTrue("应为 WriteFailed，实际 $r", r is PersonaOverrides.SaveResult.WriteFailed)
        assertEquals("not a directory", blocker.readText())
        assertNull(PersonaOverrides.read(dir, "card_a"))
        assertTrue(warnings.isNotEmpty())
    }

    @Test
    fun saveFailsWhenFilesDirIsNotADirectory() {
        val notDir = tmp.newFile("files-is-a-file")
        val r = PersonaOverrides.save(notDir, PersonaOverrides.DEFAULT_SCOPE, "人格")
        assertTrue(r is PersonaOverrides.SaveResult.WriteFailed)
        assertNull(PersonaOverrides.read(notDir, PersonaOverrides.DEFAULT_SCOPE))
    }

    @Test
    fun saveAndDeleteFailWhenTargetIsNonEmptyDirectory() {
        val dir = filesDir()
        val overrideDir = File(dir, "persona_overrides").apply { mkdirs() }
        val targetAsDir = File(overrideDir, "card_dir.txt").apply { mkdirs() }
        val child = File(targetAsDir, "keep.txt").apply { writeText("keep") }

        val r = PersonaOverrides.save(dir, "card_dir", "新人格")
        assertTrue("目标被目录占用时必须返回失败，实际 $r", r is PersonaOverrides.SaveResult.WriteFailed)
        assertTrue(child.isFile)
        assertEquals("keep", child.readText())
        // 失败后不能留下临时文件
        val leftovers = overrideDir.listFiles()?.filter { it.name.contains(".tmp") }.orEmpty()
        assertTrue("不能遗留临时文件：$leftovers", leftovers.isEmpty())

        val d = PersonaOverrides.delete(dir, "card_dir")
        assertTrue("非空目录删不掉必须返回失败，实际 $d", d is PersonaOverrides.DeleteResult.Failed)
        assertTrue(child.isFile)
        assertTrue(warnings.isNotEmpty())
    }

    @Test
    fun writeFailedReasonIsNotEmptyAndDeleteFailedReasonIsNotEmpty() {
        val dir = filesDir()
        val overrideDir = File(dir, "persona_overrides").apply { mkdirs() }
        val targetAsDir = File(overrideDir, "card_dir.txt").apply { mkdirs() }
        File(targetAsDir, "keep.txt").writeText("keep")

        val save = PersonaOverrides.save(dir, "card_dir", "x") as PersonaOverrides.SaveResult.WriteFailed
        assertTrue(save.reason.isNotBlank())
        val del = PersonaOverrides.delete(dir, "card_dir") as PersonaOverrides.DeleteResult.Failed
        assertTrue(del.reason.isNotBlank())
    }

    @Test
    fun defaultScopeFileIsNamedWithReservedDefaultName() {
        val dir = filesDir()
        assertEquals(PersonaOverrides.SaveResult.Saved("默认覆盖"), PersonaOverrides.save(dir, PersonaOverrides.DEFAULT_SCOPE, "默认覆盖"))
        val f = File(File(dir, "persona_overrides"), ".default.txt")
        assertTrue(f.isFile)
        assertNotNull(PersonaOverrides.fileFor(dir, PersonaOverrides.DEFAULT_SCOPE))
        assertEquals("默认覆盖", f.readText(Charsets.UTF_8))
        // 不写进 cards/ 目录（CardStore 管理）
        assertFalse(File(dir, "cards").exists())
    }
}
