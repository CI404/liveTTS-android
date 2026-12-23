package com.livetts.android.core.controls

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
 * 三开关 + 上次页面（[ControlsStore] / [UserControlsState]）单测：
 * 默认值 / 持久化 / 读改写不互相覆盖 / 坏文件与非法字段回退默认并记日志 / 写失败保持原状态。
 */
class UserControlsTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val warnings = ArrayList<String>()

    @Before
    fun setUp() {
        warnings.clear()
        ControlsStore.logger = { warnings += it }
    }

    @After
    fun tearDown() {
        ControlsStore.logger = null
    }

    private fun newDir(name: String = "state"): File = tmp.newFolder(name)

    // ------------------------------------------------------- 默认值

    @Test
    fun missingFileUsesProductDefaults() {
        val dir = newDir()
        val snap = ControlsStore.read(dir)
        assertEquals(UserControls(), snap.controls)
        assertFalse("缺省 = 不静音（正常朗读）", snap.controls.voiceMuted)
        assertTrue("缺省 = 可触摸互动", snap.controls.touchInteraction)
        assertFalse("缺省 = 不恢复上次页面", snap.controls.restoreLastScreen)
        assertNull(snap.lastScreen)
        assertTrue(warnings.isEmpty())
        assertFalse("只读不写盘", ControlsStore.fileOf(dir).exists())

        val c = UserControlsState.load(dir)
        assertEquals(UserControls(), c)
        assertFalse(UserControlsState.voiceMuted)
        assertTrue(UserControlsState.touchInteraction)
        assertFalse(UserControlsState.restoreLastScreen)
    }

    // ------------------------------------------------------- 写入 / 持久化

    @Test
    fun settersPersistEachSwitchWithoutClobberingOthers() {
        val dir = newDir()
        UserControlsState.load(dir)

        assertTrue(UserControlsState.setVoiceMuted(dir, true))
        assertTrue(UserControlsState.voiceMuted)
        assertTrue(ControlsStore.read(dir).controls.voiceMuted)
        assertTrue("改静音不能把触摸互动改关", ControlsStore.read(dir).controls.touchInteraction)
        assertFalse(ControlsStore.read(dir).controls.restoreLastScreen)

        assertTrue(UserControlsState.setTouchInteraction(dir, false))
        assertFalse(UserControlsState.touchInteraction)
        var snap = ControlsStore.read(dir)
        assertTrue("改触摸不能把静音改回去", snap.controls.voiceMuted)
        assertFalse(snap.controls.touchInteraction)
        assertFalse(snap.controls.restoreLastScreen)

        assertTrue(UserControlsState.setRestoreLastScreen(dir, true))
        snap = ControlsStore.read(dir)
        assertEquals(UserControls(voiceMuted = true, touchInteraction = false, restoreLastScreen = true), snap.controls)
        assertTrue(UserControlsState.restoreLastScreen)

        assertTrue(UserControlsState.setVoiceMuted(dir, false))
        assertTrue(UserControlsState.setTouchInteraction(dir, true))
        assertTrue(UserControlsState.setRestoreLastScreen(dir, false))
        assertEquals(UserControls(), ControlsStore.read(dir).controls)
        assertTrue(warnings.isEmpty())
    }

    @Test
    fun stateReadsFromDiskAsInFreshProcess() {
        val dir = newDir()
        // 模拟上一个进程写下的文件（直接写 JSON，不走 setter）
        ControlsStore.fileOf(dir).writeText(
            """{"version":1,"voice_muted":true,"touch_interaction":false,"restore_last_screen":true,"last_screen":"CapabilityOverview"}""",
            Charsets.UTF_8,
        )
        val c = UserControlsState.load(dir)
        assertEquals(UserControls(true, false, true), c)
        assertTrue(UserControlsState.voiceMuted)
        assertFalse(UserControlsState.touchInteraction)
        assertTrue(UserControlsState.restoreLastScreen)
        assertEquals("CapabilityOverview", UserControlsState.lastScreenForRestore(dir))
    }

    @Test
    fun fileFormatIsJsonWithStableKeysAndNoBom() {
        val dir = newDir()
        UserControlsState.load(dir)
        assertTrue(UserControlsState.setVoiceMuted(dir, true))
        val f = ControlsStore.fileOf(dir)
        assertEquals("user_controls.json", f.name)
        val bytes = f.readBytes()
        assertFalse("不能有 BOM", bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte())
        val text = String(bytes, Charsets.UTF_8)
        assertTrue(text.contains("\"voice_muted\":true"))
        assertTrue(text.contains("\"touch_interaction\":true"))
        assertTrue(text.contains("\"restore_last_screen\":false"))
        assertFalse(text.contains("\"last_screen\""))
        assertTrue(text.contains("\"version\":1"))
    }

    // ------------------------------------------------------- 坏文件 / 非法值

    @Test
    fun corruptedOrEmptyFileFallsBackToDefaultsAndLogs() {
        val dir = newDir()
        val f = ControlsStore.fileOf(dir)
        f.writeText("{definitely not json", Charsets.UTF_8)
        assertEquals(ControlsSnapshot(), ControlsStore.read(dir))
        assertTrue("坏 JSON 必须记日志", warnings.isNotEmpty())
        assertTrue(warnings.any { it.contains("read failed") })

        warnings.clear()
        f.writeText("", Charsets.UTF_8)
        assertEquals(ControlsSnapshot(), ControlsStore.read(dir))
        assertTrue("空文件必须记日志", warnings.isNotEmpty())

        // 坏文件之后通过 setter 写回，应恢复成合法 JSON，且只改被改的字段
        warnings.clear()
        val s = UserControlsState.load(dir)
        assertEquals(UserControls(), s)
        assertTrue(UserControlsState.setTouchInteraction(dir, false))
        val snap = ControlsStore.read(dir)
        assertFalse(snap.controls.touchInteraction)
        assertFalse("不能因为坏文件把静音变成开", snap.controls.voiceMuted)
        assertFalse(snap.controls.restoreLastScreen)
    }

    @Test
    fun invalidFieldTypesFallBackPerFieldAndLog() {
        val dir = newDir()
        ControlsStore.fileOf(dir).writeText(
            """{"version":1,"voice_muted":"yes","touch_interaction":"off","restore_last_screen":true,"last_screen":123}""",
            Charsets.UTF_8,
        )
        val snap = ControlsStore.read(dir)
        // 非法类型 → 该字段用默认值（不是从字符串猜 true/false）
        assertFalse("voice_muted 非法 → 默认 false", snap.controls.voiceMuted)
        assertTrue("touch_interaction 非法 → 默认 true", snap.controls.touchInteraction)
        assertTrue("restore_last_screen 合法 true 保留", snap.controls.restoreLastScreen)
        assertNull("last_screen 非法 → null", snap.lastScreen)
        assertTrue(warnings.any { it.contains("voice_muted") })
        assertTrue(warnings.any { it.contains("touch_interaction") })
        assertTrue(warnings.any { it.contains("last_screen") })
        assertFalse("合法字段不应报非法", warnings.any { it.contains("restore_last_screen") })
    }

    @Test
    fun missingFieldsKeepDefaultsAndExtraKeysAreIgnored() {
        val dir = newDir()
        ControlsStore.fileOf(dir).writeText(
            """{"version":99,"unknown":"x","touch_interaction":false}""",
            Charsets.UTF_8,
        )
        val snap = ControlsStore.read(dir)
        assertFalse(snap.controls.voiceMuted)
        assertFalse(snap.controls.touchInteraction)
        assertFalse(snap.controls.restoreLastScreen)
        assertNull(snap.lastScreen)
    }

    @Test
    fun nonRegularFileIsTreatedAsDefaultsWithLog() {
        val dir = newDir()
        val f = ControlsStore.fileOf(dir)
        assertTrue(f.mkdirs())
        File(f, "child.txt").writeText("keep")
        assertEquals(ControlsSnapshot(), ControlsStore.read(dir))
        assertTrue(warnings.any { it.contains("not a regular file") })
        assertFalse(UserControlsState.setVoiceMuted(dir, true))
        assertFalse(UserControlsState.voiceMuted)
    }

    // ------------------------------------------------------- 上次页面

    @Test
    fun recordLastScreenIsIndependentFromSwitches() {
        val dir = newDir()
        UserControlsState.load(dir)
        assertTrue(UserControlsState.recordLastScreen(dir, "PersonaEdit"))
        assertEquals("PersonaEdit", ControlsStore.read(dir).lastScreen)

        assertTrue(UserControlsState.setVoiceMuted(dir, true))
        assertTrue(UserControlsState.setTouchInteraction(dir, false))
        assertTrue(UserControlsState.setRestoreLastScreen(dir, true))
        val snap = ControlsStore.read(dir)
        assertEquals("PersonaEdit", snap.lastScreen)
        assertEquals(UserControls(true, false, true), snap.controls)

        assertTrue(UserControlsState.recordLastScreen(dir, "CapabilityOverview"))
        assertEquals("CapabilityOverview", ControlsStore.read(dir).lastScreen)
        assertTrue("切页面不能丢开关值", ControlsStore.read(dir).controls.voiceMuted)
        assertTrue(ControlsStore.read(dir).controls.restoreLastScreen)
    }

    @Test
    fun lastScreenForRestoreHonoursSwitchButKeepsStoredValue() {
        val dir = newDir("last-screen")
        UserControlsState.load(dir)
        assertTrue(UserControlsState.recordLastScreen(dir, "Settings"))
        // 开关默认关：忽略记录
        assertNull(UserControlsState.lastScreenForRestore(dir))

        assertTrue(UserControlsState.setRestoreLastScreen(dir, true))
        assertEquals("Settings", UserControlsState.lastScreenForRestore(dir))

        // 关闭恢复：保留已存值但忽略（下次开启仍可恢复最近一次停留）
        assertTrue(UserControlsState.setRestoreLastScreen(dir, false))
        assertNull(UserControlsState.lastScreenForRestore(dir))
        assertEquals("Settings", ControlsStore.read(dir).lastScreen)
        assertTrue(ControlsStore.read(dir).controls.restoreLastScreen.not())
    }

    // ------------------------------------------------------- 写失败

    @Test
    fun writeFailureReturnsFalseAndKeepsRuntimeState() {
        val okDir = newDir("ok-funds")
        UserControlsState.load(okDir)
        assertTrue(UserControlsState.setVoiceMuted(okDir, true))
        assertTrue(UserControlsState.setTouchInteraction(okDir, false))
        assertTrue(UserControlsState.restoreLastScreen.not())

        // filesDir 实际是普通文件 → 不能写 → 全部 setter 返回 false，内存状态保持原值
        val notDir = tmp.newFile("not-a-dir")
        assertFalse(UserControlsState.setVoiceMuted(notDir, false))
        assertTrue("写失败不能把静音改掉", UserControlsState.voiceMuted)
        assertFalse(UserControlsState.setTouchInteraction(notDir, true))
        assertFalse("写失败不能把触摸互动改掉", UserControlsState.touchInteraction)
        assertFalse(UserControlsState.setRestoreLastScreen(notDir, true))
        assertFalse(UserControlsState.restoreLastScreen)
        assertFalse(UserControlsState.recordLastScreen(notDir, "Settings"))
        assertTrue(warnings.isNotEmpty())
    }

    @Test
    fun writeFailureWhenTargetPathIsDirectoryLeavesOldRuntimeState() {
        val dir = newDir("blocked-target")
        UserControlsState.load(dir)
        assertFalse(UserControlsState.voiceMuted)
        // 目标路径被一个非空目录占用：临时文件能写，替换目标必须失败
        val targetAsDir = ControlsStore.fileOf(dir)
        assertTrue(targetAsDir.mkdirs())
        File(targetAsDir, "child.txt").writeText("keep")
        assertFalse(ControlsStore.update(dir) { it.copy(controls = it.controls.copy(voiceMuted = true)) })
        assertFalse(UserControlsState.setVoiceMuted(dir, true))
        assertFalse("写失败后内存开关保持 false", UserControlsState.voiceMuted)
        assertTrue("失败后不能遗留 .tmp", dir.listFiles()?.none { it.name.endsWith(".tmp") } == true)
        assertTrue(warnings.isNotEmpty())
    }

    @Test
    fun encodeProducesValidRoundTripJson() {
        val snap = ControlsSnapshot(UserControls(voiceMuted = true, touchInteraction = false, restoreLastScreen = true), "Reminder")
        val encoded = ControlsStore.encode(snap)
        assertNotNull(encoded)
        val dir = newDir("roundtrip")
        ControlsStore.fileOf(dir).writeText(encoded, Charsets.UTF_8)
        assertEquals(snap, ControlsStore.read(dir))
    }
}
