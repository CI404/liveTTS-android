package com.livetts.android.core.controls

import com.livetts.android.Screen
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [RestorePolicy] 单测：白名单 / 非法值回退角色页 / 关闭即不恢复 / 冷启恢复的优先级条件。
 */
class RestorePolicyTest {

    @Test
    fun whitelistMatchesScreenEnumAndNewScreensHaveSettingsAsParent() {
        // 新增 Screen 枚举项时若忘记同步 RestorePolicy，本断言会提醒（否则该页只会安全回退到角色页）。
        assertEquals(Screen.entries.map { it.name }.toSet(), RestorePolicy.RESTORABLE_SCREENS)
        assertEquals("Character", RestorePolicy.HOME)
        assertEquals(Screen.Settings, Screen.PersonaEdit.parent)
        assertEquals(Screen.Settings, Screen.CapabilityOverview.parent)
        assertEquals(Screen.Settings, Screen.Live2DModels.parent)
        assertEquals(Screen.Settings, Screen.Reminder.parent)
        assertEquals(Screen.Settings, Screen.Memory.parent)
        assertEquals(Screen.Settings, Screen.Proactive.parent)
        assertEquals(Screen.Settings, Screen.CloudLlm.parent)
        assertEquals(Screen.Settings, Screen.CloudToolsSettings.parent)
        assertEquals(Screen.Settings, Screen.Legal.parent)
        assertEquals(Screen.Character, Screen.Chat.parent)
    }

    @Test
    fun knownMainScreensAreRestorableAndGatesAreNot() {
        for (name in listOf(
            "Character", "Chat", "Settings", "Reminder", "Memory", "Proactive",
            "CloudLlm", "CloudToolsSettings", "Legal", "PersonaEdit", "CapabilityOverview",
            "Live2DModels",
        )) {
            assertTrue("应可恢复：$name", RestorePolicy.isRestorable(name))
        }
        // 闸门 / 引导 / 闸门内的法律全文不是 Screen（不会被记录），手改进来的名字也一律不认
        for (bad in listOf(null, "", " ", "Onboarding", "PrivacyGate", "Gate", "Privacy", "SPLASH")) {
            assertFalse("不可恢复：$bad", RestorePolicy.isRestorable(bad))
        }
    }

    @Test
    fun targetNameRestoresKnownNonHomeScreensAndRejectsEverythingElse() {
        assertEquals("Chat", RestorePolicy.targetName("Chat", true))
        assertEquals("Settings", RestorePolicy.targetName("Settings", true))
        assertEquals("Reminder", RestorePolicy.targetName("Reminder", true))
        assertEquals("Memory", RestorePolicy.targetName("Memory", true))
        assertEquals("Proactive", RestorePolicy.targetName("Proactive", true))
        assertEquals("CloudLlm", RestorePolicy.targetName("CloudLlm", true))
        assertEquals("CloudToolsSettings", RestorePolicy.targetName("CloudToolsSettings", true))
        assertEquals("Legal", RestorePolicy.targetName("Legal", true))
        assertEquals("PersonaEdit", RestorePolicy.targetName("PersonaEdit", true))
        assertEquals("CapabilityOverview", RestorePolicy.targetName("CapabilityOverview", true))
        // 去除首尾空白后匹配
        assertEquals("PersonaEdit", RestorePolicy.targetName("  PersonaEdit \n", true))

        // 记录为首页 → 不需要恢复（留在 Character）
        assertNull(RestorePolicy.targetName("Character", true))
        // 已删除 / 非法 / 大小写不对 / 旧名字 → Character（null）
        assertNull(RestorePolicy.targetName("RemovedScreen", true))
        assertNull(RestorePolicy.targetName("chat", true))
        assertNull(RestorePolicy.targetName("Onboarding", true))
        assertNull(RestorePolicy.targetName("PrivacyGate", true))
        assertNull(RestorePolicy.targetName("", true))
        assertNull(RestorePolicy.targetName("   ", true))
        assertNull(RestorePolicy.targetName(null, true))
    }

    @Test
    fun disabledSwitchNeverRestoresEvenWithValidStoredScreen() {
        for (name in RestorePolicy.RESTORABLE_SCREENS) {
            assertNull("关闭恢复时 $name 必须不生效", RestorePolicy.targetName(name, enabled = false))
        }
    }

    @Test
    fun shouldRestoreOnlyOnFirstFreshMainEntryWithSwitchOn() {
        assertTrue(
            RestorePolicy.shouldRestoreFromDisk(
                enabled = true,
                hasSavedInstanceState = false,
                restoreConsumedInProcess = false,
                explicitTarget = false,
            ),
        )
        // 开关关闭
        assertFalse(RestorePolicy.shouldRestoreFromDisk(false, false, false, false))
        // Activity 重建带 saved state：以 saved state 为准，不重读盘
        assertFalse(RestorePolicy.shouldRestoreFromDisk(true, true, false, false))
        // 同进程已恢复/已消费过
        assertFalse(RestorePolicy.shouldRestoreFromDisk(true, false, true, false))
        // 首次引导「去设置导入」等显式目标
        assertFalse(RestorePolicy.shouldRestoreFromDisk(true, false, false, true))
        assertFalse(RestorePolicy.shouldRestoreFromDisk(false, true, true, true))
    }
}
