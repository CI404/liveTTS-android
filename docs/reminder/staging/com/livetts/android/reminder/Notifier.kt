package com.livetts.android.reminder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build

/**
 * 渠道 + 通知组装。
 *
 * 最重要的约束：**渠道重要性一经创建不可修改**。
 * 如果第一版误建了 LOW，改代码没有用 —— 必须换渠道 id（见 [CHANNEL_ID] 里的 `_v1`）。
 */
object ReminderNotifier {

    /**
     * 渠道 id。带 `_v1` 的原因：渠道重要性一旦创建就**不能通过代码修改**，
     * 将来若必须提高重要性，只能换一个新 id（reminder_alarm_v2）并删旧渠道。
     */
    const val CHANNEL_ID = "reminder_alarm_v1"
    private const val CHANNEL_NAME = "角色提醒"

    /** 一次性提醒的通知 id 起点（避开槽位的 1001~1003） */
    private const val ONESHOT_ID_BASE = 2000

    /**
     * 建渠道。幂等：已存在就返回，**绝不 delete 后重建** ——
     * 那样会把用户在系统设置里做过的个性化调整清掉。
     *
     * 双保险：Application 会调一次，[notifySlot] 内部也调一次。
     * 进程被闹钟广播拉起时 Application 会走，但保险不嫌多。
     */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            // IMPORTANCE_HIGH 是唯一能"横幅弹出"的等级；LOW/MIN 会静默，
            // 表现就是"到点了但什么都不响"（鸿蒙侧踩过同样的坑）
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "早安、晚间关怀与自定义提醒"
            // 渠道级默认可见性 + 单条 setVisibility 都要给，
            // 只给一个时部分 ROM 仍会显示"内容已隐藏"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 400, 200, 400)

            // 走闹钟音量通道，听感接近闹钟而不是一条普通通知（DESIGN §4.7 方案 B）。
            // 拿不到闹钟音就退回通知音，不要因为拿不到铃声就静默。
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (uri != null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                setSound(uri, attrs)
            }
        }
        nm.createNotificationChannel(channel)
    }

    /** 小图标：必须是 24dp 单色矢量；用启动图标的 mipmap 会渲染成白块（DESIGN §4.3） */
    private fun smallIconRes(): Int {
        val injected = ReminderConfig.smallIconRes
        if (injected != 0) return injected
        ReminderConfig.log("未注入 smallIconRes，退回系统图标（通知外观会不对，但提醒不会丢）")
        return android.R.drawable.ic_lock_idle_alarm
    }

    /**
     * 全屏通知权限。Android 14(34) 起 targetSdk>=34 的应用默认拿不到，
     * Play 还会对非通话/闹钟类应用撤销（DESIGN §4.6）。
     * 拿不到就只发横幅 —— 这是降级，不是失败，**不要**因此回滚开关。
     */
    private fun canUseFullScreen(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            nm.canUseFullScreenIntent()
        } catch (t: Throwable) {
            false
        }
    }

    private fun baseBuilder(
        context: Context,
        title: String,
        text: String,
        category: String
    ): Notification.Builder = Notification.Builder(context, CHANNEL_ID)
        .setSmallIcon(smallIconRes())
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setCategory(category)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        // API 26+ 由渠道决定优先级，这一行在标准系统上是空操作；
        // 但个别 ROM 会读它，留着成本为零（DESIGN §4.2）
        .setPriority(Notification.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setShowWhen(true)
        .setWhen(System.currentTimeMillis())

    /**
     * 发一个槽位通知。返回 false = 没发出去（调用方负责把原因写进 lastError，不许静默）。
     */
    fun notifySlot(context: Context, slot: ReminderSlot): Boolean {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) {
            ReminderConfig.log("通知被关闭，本次提醒无法显示（${slot.key}）")
            return false
        }

        val category = if (slot.key == ReminderSlot.KEY_MORNING) {
            Notification.CATEGORY_ALARM
        } else {
            Notification.CATEGORY_REMINDER
        }
        val builder = baseBuilder(
            context,
            "LiveTTS · ${slot.label}",
            notificationTextOf(slot),
            category
        )
        val open = ReminderScheduler.openPendingIntent(context, slot.key, 3000 + slot.id)
        if (open != null) {
            builder.setContentIntent(open)
            // 全屏意图只对屏幕熄灭/锁屏生效，亮屏时表现为横幅
            if (canUseFullScreen(context)) builder.setFullScreenIntent(open, true)
        }
        return try {
            nm.notify(slot.notificationId(), builder.build())
            true
        } catch (t: Throwable) {
            ReminderConfig.log("notify 失败：${t.message}")
            false
        }
    }

    /** 一次性提醒的通知：不涉及槽位状态，失败只记日志 */
    fun notifyOneShot(context: Context, seq: Int, title: String, text: String): Boolean {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val builder = baseBuilder(context, title, text, Notification.CATEGORY_REMINDER)
        val open = ReminderScheduler.openPendingIntent(context, "", ONESHOT_ID_BASE + (seq % 1000))
        if (open != null) builder.setContentIntent(open)
        return try {
            nm.notify(ONESHOT_ID_BASE + (seq % 1000), builder.build())
            true
        } catch (t: Throwable) {
            ReminderConfig.log("notifyOneShot 失败：${t.message}")
            false
        }
    }
}
