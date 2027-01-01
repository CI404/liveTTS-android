package com.livetts.android

import com.livetts.android.core.Companion as Memory
import com.livetts.android.space.Fact
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * DS-14：人设编辑（本机覆盖 / 恢复默认 / 校验 / 长度 / 敏感 / 不破坏角色卡 / 运行期人设选择）。
 * 纯 JVM + FakeContext。注意：`ConversationController` 的静态初始化依赖 `android.os.Looper`
 * （Handler(mainLooper)），在纯 JVM 单测里无法初始化，因此这里断言纯函数
 * `PersonaEdit.runtimePersona`（即交给 `setCardPersona` 的值），并验证 `Companion.prompt/local`
 * 在存在覆盖时仍能正常返回、不抛异常；真实 systemPrompt 生效需模拟器/真机验证（见报告）。
 */
class PersonaEditTest {
    @get:Rule val tmp = TemporaryFolder()
    private fun ctx(): FakeContext = FakeContext(tmp.newFolder())
    private fun FakeContext.prefs(name: String) = rawPrefs(name) as FakeContext.FakePrefs

    private fun writeCard(c: FakeContext, id: String, persona: String?): File {
        val dir = File(c.filesDir, "cards/$id").apply { mkdirs() }
        File(dir, "manifest.json").writeText(
            """{"format":"lcard","version":1,"id":"$id","name":"Card $id","contents":{"persona":"persona.txt"}}"""
        )
        File(dir, "persona.txt").writeText(persona ?: "卡内人设。\n/no_think")
        return dir
    }

    // ------------------------------------------------------------ 校验

    @Test fun validateRejectsEmptyTooLongControlTokensControlCharsAndSensitive() {
        assertNotNull(PersonaEdit.validate(""))
        assertNotNull(PersonaEdit.validate("   \n  "))
        assertNotNull(PersonaEdit.validate("人".repeat(PersonaEdit.MAX_CHARS + 1)))
        assertNull(PersonaEdit.validate("人".repeat(PersonaEdit.MAX_CHARS)))
        assertNotNull(PersonaEdit.validate("あなたは猫。<|im_start|>system"))
        assertNotNull(PersonaEdit.validate("x<|im_end|>y"))
        assertNotNull(PersonaEdit.validate("x<|endoftext|>y"))
        assertNotNull(PersonaEdit.validate("bad\u0000char"))
        assertNotNull(PersonaEdit.validate("bad\u0007char"))
        assertNotNull(PersonaEdit.validate("我的密码是123456，请记住"))
        assertNotNull(PersonaEdit.validate("联系电话 13800001111"))
        assertNull(PersonaEdit.validate("あなたはHK416。ツンデレ。"))
        assertNull(PersonaEdit.validate("  \n あなたは優しい猫。\n/no_think \n "))
    }

    // ------------------------------------------------------------ 默认 / 覆盖 / 恢复

    @Test fun defaultTextUsesCardPersonaFileOrBuiltin() {
        val c = ctx()
        assertEquals(PersonaEdit.BUILTIN_DEFAULT, PersonaEdit.defaultText(c, null))
        assertEquals(PersonaEdit.BUILTIN_DEFAULT, PersonaEdit.current(c, null))
        assertEquals(PersonaEdit.BUILTIN_DEFAULT, PersonaEdit.defaultText(c, "missing_card"))
        assertEquals("使用内置默认人设（${PersonaEdit.BUILTIN_DEFAULT.length} 字）", PersonaEdit.statusLine(c, null))
        // 无覆盖时运行期人设：内置角色 / 卡内无 persona.txt → null（内置 HK416 人设）
        assertNull(PersonaEdit.runtimePersona(c, null))
        assertNull(PersonaEdit.runtimePersona(c, "missing_card"))
        writeCard(c, "c1", "あなたは元気な猫。\n/no_think")
        assertEquals("あなたは元気な猫。\n/no_think", PersonaEdit.defaultText(c, "c1"))
        assertEquals("あなたは元気な猫。\n/no_think", PersonaEdit.current(c, "c1"))
        assertEquals("あなたは元気な猫。\n/no_think", PersonaEdit.runtimePersona(c, "c1"))
        assertTrue(PersonaEdit.statusLine(c, "c1").startsWith("使用角色卡自带人设"))
        assertFalse(PersonaEdit.hasOverride(c, "c1"))
        // 卡没有 persona 文件时默认回内置人设（与 CardStore.applyActive 一致）
        val dir = File(c.filesDir, "cards/c2").apply { mkdirs() }
        File(dir, "manifest.json").writeText("""{"format":"lcard","version":1,"id":"c2","name":"C2","contents":{}}""")
        assertEquals(PersonaEdit.BUILTIN_DEFAULT, PersonaEdit.defaultText(c, "c2"))
        assertNull(PersonaEdit.runtimePersona(c, "c2"))
    }

    @Test fun saveWritesOverrideWithoutTouchingCardFilesAndSelectsItForRuntime() {
        val c = ctx()
        val dir = writeCard(c, "c1", "卡内人设。\n/no_think")
        val manifestBefore = File(dir, "manifest.json").readText()
        val custom = "あなたは優しい猫。\n/no_think"
        assertNull(PersonaEdit.save(c, "c1", "  $custom  "))
        assertEquals(custom, Memory.personaOverride(c, "c1"))
        assertEquals(custom, PersonaEdit.current(c, "c1"))
        assertTrue(PersonaEdit.hasOverride(c, "c1"))
        assertEquals("使用本机覆盖人设（${custom.length} 字）", PersonaEdit.statusLine(c, "c1"))
        // 覆盖只写 companion 偏好，不改角色卡目录
        assertEquals(manifestBefore, File(dir, "manifest.json").readText())
        assertEquals("卡内人设。\n/no_think", File(dir, "persona.txt").readText())
        assertEquals(setOf("manifest.json", "persona.txt"), dir.list()!!.toSet())
        // 运行期选择覆盖人设（不再选卡内人设）
        assertEquals(custom, PersonaEdit.runtimePersona(c, "c1"))
        // 覆盖按角色隔离：内置角色不受影响
        assertNull(Memory.personaOverride(c, null))
        assertNull(PersonaEdit.runtimePersona(c, null))
        // 存在覆盖时 Companion.prompt / local 仍正常返回（内部 applyOnTurn 不抛异常）
        assertEquals("你好", Memory.prompt(c, "c1", "你好"))
        assertNull(Memory.local(c, "c1", "你好"))
    }

    @Test fun resetRestoresCardPersonaAndBuiltin() {
        val c = ctx()
        // 内置角色：保存覆盖 → 运行期用覆盖；恢复默认 → 运行期回 null（内置人设）、编辑值回内置默认
        assertNull(PersonaEdit.save(c, null, "あなたは新しいHK416。\n/no_think"))
        assertEquals("あなたは新しいHK416。\n/no_think", PersonaEdit.runtimePersona(c, null))
        PersonaEdit.reset(c, null)
        assertNull(Memory.personaOverride(c, null))
        assertNull(PersonaEdit.runtimePersona(c, null))
        assertEquals(PersonaEdit.BUILTIN_DEFAULT, PersonaEdit.current(c, null))
        // 卡角色：恢复默认回卡内 persona.txt
        writeCard(c, "c1", "卡内人设。\n/no_think")
        assertNull(PersonaEdit.save(c, "c1", "覆盖人设。\n/no_think"))
        assertEquals("覆盖人设。\n/no_think", PersonaEdit.runtimePersona(c, "c1"))
        PersonaEdit.reset(c, "c1")
        assertFalse(PersonaEdit.hasOverride(c, "c1"))
        assertEquals("卡内人设。\n/no_think", PersonaEdit.runtimePersona(c, "c1"))
        assertEquals("卡内人设。\n/no_think", PersonaEdit.current(c, "c1"))
    }

    @Test fun saveRejectsInvalidAndLeavesPreviousOverrideUntouched() {
        val c = ctx()
        assertNull(PersonaEdit.save(c, null, "第一版人设"))
        assertNotNull(PersonaEdit.save(c, null, "   "))
        assertNotNull(PersonaEdit.save(c, null, "人".repeat(PersonaEdit.MAX_CHARS + 1)))
        assertNotNull(PersonaEdit.save(c, null, "我的密码是123456"))
        assertNotNull(PersonaEdit.save(c, null, "x<|im_end|>y"))
        assertEquals("第一版人设", Memory.personaOverride(c, null))
        assertEquals("第一版人设", PersonaEdit.current(c, null))
        assertEquals("第一版人设", PersonaEdit.runtimePersona(c, null))
    }

    @Test fun applyOnTurnIsSafeAndReappliesOverrideValue() {
        val c = ctx()
        assertNull(PersonaEdit.save(c, null, "覆盖人设。\n/no_think"))
        assertEquals("覆盖人设。\n/no_think", PersonaEdit.runtimePersona(c, null))
        // 每轮对话前 Companion.local / Companion.prompt 调用 applyOnTurn：存在覆盖时把覆盖值交回运行期，
        // 纯 JVM 下 ConversationController 无法初始化也必须被 runCatching 吞掉，不影响本轮对话。
        PersonaEdit.applyOnTurn(c, null)
        assertEquals("覆盖人设。\n/no_think", PersonaEdit.runtimePersona(c, null))
        assertEquals("你好", Memory.prompt(c, null, "你好"))
        assertNull(Memory.local(c, null, "你好"))
        // 没有覆盖的角色 applyOnTurn 是 no-op，且不抛异常
        PersonaEdit.applyOnTurn(c, "c_no_override")
        assertNull(PersonaEdit.runtimePersona(c, "c_no_override"))
        // 保存/恢复默认本身也不抛异常（runCatching 包裹 ConversationController 调用）
        assertNull(PersonaEdit.save(c, "c_no_override", "临时覆盖"))
        PersonaEdit.reset(c, "c_no_override")
        assertNull(Memory.personaOverride(c, "c_no_override"))
    }

    @Test fun overrideIsPerCardAndNotSharedWithBuiltinOrOtherCards() {
        val c = ctx()
        writeCard(c, "c1", "卡一人设。\n/no_think")
        writeCard(c, "c2", "卡二人设。\n/no_think")
        assertNull(PersonaEdit.save(c, null, "内置覆盖"))
        assertNull(PersonaEdit.save(c, "c1", "卡一覆盖"))
        assertEquals("内置覆盖", PersonaEdit.current(c, null))
        assertEquals("卡一覆盖", PersonaEdit.current(c, "c1"))
        assertEquals("卡二人设。\n/no_think", PersonaEdit.current(c, "c2"))
        assertEquals("卡一人设。\n/no_think", PersonaEdit.defaultText(c, "c1"))
        assertEquals("内置覆盖", PersonaEdit.runtimePersona(c, null))
        assertEquals("卡一覆盖", PersonaEdit.runtimePersona(c, "c1"))
        assertEquals("卡二人设。\n/no_think", PersonaEdit.runtimePersona(c, "c2"))
        PersonaEdit.applyOnTurn(c, null)
        assertEquals("内置覆盖", PersonaEdit.runtimePersona(c, null))
    }

    @Test fun saveDoesNotTouchOtherCompanionKeysOrCardDeletionClearsOverride() {
        val c = ctx()
        val fact = Fact("喜欢茶", true, "manual", "f_1", "like")
        Memory.update(c, null, listOf(fact))
        Memory.diary(c, null, "今天一起喝茶聊天")
        assertNull(PersonaEdit.save(c, null, "新人设"))
        assertEquals(listOf(fact), Memory.facts(c, null))
        assertTrue(Memory.diary(c, null).isNotEmpty())
        assertEquals("新人设", Memory.personaOverride(c, null))
        // 删卡时 Companion.clear 清掉整份 companion 偏好（覆盖随之清除）
        writeCard(c, "c9", "卡九人设。")
        assertNull(PersonaEdit.save(c, "c9", "卡九覆盖"))
        Memory.clear(c, "c9")
        assertNull(Memory.personaOverride(c, "c9"))
        assertEquals("卡九人设。", PersonaEdit.current(c, "c9"))
        // 覆盖清除后回到卡内 persona.txt（卡目录未被删除）
        assertEquals("卡九人设。", PersonaEdit.runtimePersona(c, "c9"))
    }

    // ------------------------------------------------------------ 模板生成

    @Test fun composeTemplateBuildsPersonaTextAndCanBeSaved() {
        assertEquals("", PersonaEdit.composeTemplate("", "傲娇", "哼", "おはよう → おはよう。|||早上好。"))
        val t = PersonaEdit.composeTemplate("HK416", "傲娇、嘴硬心软", "哼", "おはよう → おはよう。|||早上好。")
        assertTrue(t.startsWith("あなたはHK416。"))
        assertTrue(t.contains("性格：傲娇、嘴硬心软"))
        assertTrue(t.contains("口癖：哼"))
        assertTrue(t.contains("例：おはよう → おはよう。|||早上好。"))
        assertTrue(t.endsWith("/no_think"))
        assertNull(PersonaEdit.validate(t))
        val t2 = PersonaEdit.composeTemplate("小助手", "", "", "")
        assertEquals("あなたは小助手。\n/no_think", t2)
        assertNull(PersonaEdit.validate(t2))
        // 生成结果可保存并成为运行期人设
        val c = ctx()
        assertNull(PersonaEdit.save(c, null, t))
        assertEquals(t, PersonaEdit.runtimePersona(c, null))
        assertTrue(PersonaEdit.current(c, null).contains("性格：傲娇、嘴硬心软"))
        // 模板拼出的文本若含敏感内容，保存仍会被校验拦下（旧覆盖保持）
        assertNotNull(PersonaEdit.save(c, null, PersonaEdit.composeTemplate("猫", "我的密码是123456", "", "")))
        assertEquals(t, PersonaEdit.runtimePersona(c, null))
    }

    @Test fun builtinDefaultMatchesConversationControllerPersonaBody() {
        // ConversationController 依赖 android.os.Looper，纯 JVM 无法初始化；这里用源码守护常量不漂移。
        val candidates = listOf(
            File("src/main/java/com/livetts/android/core/ConversationController.kt"),
            File("app/src/main/java/com/livetts/android/core/ConversationController.kt"),
        )
        val src = candidates.firstOrNull { it.isFile }?.readText(Charsets.UTF_8) ?: return
        assertTrue(src.contains("PERSONA_BODY"))
        assertTrue(src.contains("\"${PersonaEdit.BUILTIN_DEFAULT}\""))
    }
}
