package com.livetts.android.core.controls

/**
 * 「启动时恢复上次页面」的纯规则（便于 JVM 单测钉死优先级与非法值回退）。
 *
 * 界面枚举 `Screen` 在 MainActivity.kt 里；这里只维护可恢复页面的名字白名单：
 *  - 只有主界面（AppPhase.MAIN）里的页面会被记录；隐私闸门、首次引导、闸门里的法律全文都不在其中；
 *  - 白名单与 `Screen` 枚举同步维护（漏加 = 该页按角色页处理，属于安全回退）；
 *  - 任何不在白名单里的值（已删除页面 / 手改文件 / 未来版本页面）→ 角色页。
 */
object RestorePolicy {

    /** 默认 / 回退页面。 */
    const val HOME: String = "Character"

    val RESTORABLE_SCREENS: Set<String> = setOf(
        "Character",
        "Chat",
        "Settings",
        "Reminder",
        "Memory",
        "Proactive",
        "CloudLlm",
        "CloudToolsSettings",
        "Legal",
        "PersonaEdit",
        "CapabilityOverview",
        "Live2DModels",
    )

    fun isRestorable(name: String?): Boolean = name != null && name in RESTORABLE_SCREENS

    /**
     * 把「盘上记录的页面名 + 恢复开关」解析成要恢复的页面名；null = 不恢复（留在角色页）。
     * 关闭开关 → null；未知 / 非法 / 空 → null；记录为 Character → null（已经在角色页）。
     */
    fun targetName(stored: String?, enabled: Boolean): String? {
        if (!enabled) return null
        val name = stored?.trim() ?: return null
        return if (name in RESTORABLE_SCREENS && name != HOME) name else null
    }

    /**
     * 冷启首次进入 MAIN 时，是否应该从磁盘恢复（而不是被 saved state / 显式目标 / 同进程已恢复过覆盖）。
     *
     * @param enabled 恢复开关当前值
     * @param hasSavedInstanceState Activity 重建带了已保存的页面（以 saved state 为准，不重读盘）
     * @param restoreConsumedInProcess 本进程是否已经做过一次恢复判定（避免同进程重建重复覆盖）
     * @param explicitTarget 本次进入 MAIN 有显式目标（例如首次引导「去设置导入」）
     */
    fun shouldRestoreFromDisk(
        enabled: Boolean,
        hasSavedInstanceState: Boolean,
        restoreConsumedInProcess: Boolean,
        explicitTarget: Boolean,
    ): Boolean = enabled && !hasSavedInstanceState && !restoreConsumedInProcess && !explicitTarget
}
