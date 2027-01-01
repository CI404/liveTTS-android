package com.livetts.android.reminder

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 系统事件 → 重排。
 *
 * 为什么需要这么多 action（每一个都对应一种"闹钟失效"的现实）：
 *  - BOOT_COMPLETED            关机后闹钟全部丢失
 *  - MY_PACKAGE_REPLACED       应用升级时会被 force-stop，闹钟被清
 *  - TIME_SET / TIMEZONE_CHANGED   RTC_WAKEUP 存的是 epoch，改时区后它不再等于当地 07:30
 *  - SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED  用户刚授予权限，官方要求在此重排
 *
 * 不接 LOCKED_BOOT_COMPLETED：那时 filesDir（credential-encrypted）还读不到
 * reminders.json，接只会收到一个什么都干不了的广播。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (!shouldResync(action)) return

        ReminderConfig.log("BootReceiver: $action，开始重排")
        // onReceive 返回后进程随时可能被杀，所以必须用 goAsync() 把生命周期撑到线程结束
        val pending = goAsync()
        val appContext = context.applicationContext
        Thread {
            try {
                val r = ReminderScheduler.rescheduleAll(appContext)
                ReminderConfig.log(
                    "重排完成：alive=${r.alive} repaired=${r.repaired} " +
                        "failed=${r.failed} missed=${r.missed} firstError=${r.firstError}"
                )
                // 一次性/重复提醒在重启后会丢（AlarmManager 不持久化）→ 按 pending 重排：
                //  - 重复：按当前时区重算下一次并回写 at（错过的多次只补下一次，不连响）；
                //  - 一次性未来：按原 at 重排；已过期的留在列表里显示「已过期」，用户可手动取消
                val h = ReminderScheduler.healPending(appContext)
                ReminderConfig.log(
                    "pending 重排：rescheduled=${h.rescheduled} failed=${h.failed} expired=${h.expired}"
                )
            } catch (t: Throwable) {
                ReminderConfig.log("重排异常：${t.javaClass.simpleName} ${t.message}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun shouldResync(action: String): Boolean = when (action) {
        Intent.ACTION_BOOT_COMPLETED,
        Intent.ACTION_MY_PACKAGE_REPLACED,
        Intent.ACTION_TIME_CHANGED,
        Intent.ACTION_TIMEZONE_CHANGED,
        // compileSdk 36 下这个常量可用；用常量而非字符串的好处是拼错会编译期报错。
        // 它的字面量是 "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED"，
        // Manifest 里必须写同一个值。
        AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED -> true
        else -> false
    }
}
