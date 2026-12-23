package com.livetts.android.reminder

import android.content.Context
import com.livetts.android.core.compliance.PrivacyConsent
import com.livetts.android.core.nlreminder.NlReminderService

/**
 * 提醒自愈重排（槽位 + 未来一次性提醒 + 自然语言重复规则）。
 *
 * 与鸿蒙 2.0.1 `EntryAbility` 的口径一致：**未同意当前隐私政策前不重排/不响铃**；
 * 同意之后（以及已同意用户的系统事件广播）按已有 `reminders.json` / `nl_reminders.json`
 * 重新排定未来提醒——升级用户不会因为「同意前跳过重排」而丢提醒。
 *
 * 只做幂等重排，不修改/清空用户的提醒内容；失败只记日志并返回摘要。
 */
object ReminderResync {

    /** 是否允许重排/发提醒：必须已经同意当前版本的隐私政策。 */
    fun isAllowed(context: Context): Boolean = PrivacyConsent.isAgreed(context.filesDir)

    /** 执行一次完整重排，返回一行日志摘要。不抛异常。 */
    fun resync(context: Context): String {
        val appContext = context.applicationContext
        var summary = ""
        try {
            val r = ReminderScheduler.rescheduleAll(appContext)
            // 一次性提醒：AlarmManager 不持久化，按 pending 重排未来条目；过期条目留列表显示
            val loaded = ReminderStore.load(appContext)
            val now = System.currentTimeMillis()
            val future = loaded.pending.filter { it.at > now }
            val expired = loaded.pending.size - future.size
            var reOk = 0
            for (p in future) if (ReminderScheduler.rescheduleOneShot(appContext, p)) reOk++
            // 自然语言创建的重复规则：保证每条都有未来排程（pending 或「再排」闹钟）
            runCatching { NlReminderService.onBoot(appContext) }
                .onFailure { ReminderConfig.log("NL 重复提醒开机恢复异常：${it.message}") }
            summary = "alive=${r.alive} repaired=${r.repaired} failed=${r.failed} missed=${r.missed} " +
                "firstError=${r.firstError} oneshotFuture=${future.size} oneshotOk=$reOk expired=$expired"
            ReminderConfig.log("重排完成：$summary")
        } catch (t: Throwable) {
            summary = "failed: ${t.javaClass.simpleName} ${t.message}"
            ReminderConfig.log("重排异常：$summary")
        }
        return summary
    }
}
