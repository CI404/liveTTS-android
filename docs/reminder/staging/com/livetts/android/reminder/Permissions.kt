package com.livetts.android.reminder

import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 精确闹钟权限的**双路径**封装（DESIGN §3.3）。
 *
 * 关键点：两条路径对上层**只有一个判断**（[isGranted]），不散落成 if。
 *  - USE_EXACT_ALARM（当前采用）：安装即授予、用户不可撤销 → canScheduleExactAlarms() 恒 true；
 *  - SCHEDULE_EXACT_ALARM（上架兼容路径）：Android 14+ 新装默认拒绝，需要用户去设置页开。
 *
 * 上架 Play 时必须把 [MODE] 和 Manifest 一起换成 SCHEDULE_EXACT_ALARM（DESIGN §3.4 技术债）。
 * **不要**因为"当前路径永远授予"就把这个对象删了 —— 切换时它就是唯一的约束点。
 */
object ExactAlarmPermission {

    /** 当前构建声明的是哪一个。必须与 AndroidManifest 保持一致（改这里就改那里） */
    enum class Mode { USE_EXACT_ALARM, SCHEDULE_EXACT_ALARM }

    /** 与 Manifest 对应的当前模式（enum 不能用 const val，用 val 即可） */
    val MODE: Mode = Mode.USE_EXACT_ALARM

    /** 是否需要"引导用户去设置页"这条路径（只有 SCHEDULE_EXACT_ALARM 需要） */
    val needsUserGrantPath: Boolean get() = MODE == Mode.SCHEDULE_EXACT_ALARM

    /**
     * 是否已获得精确闹钟能力。
     *
     * 两个模式共用同一个判断：API<31 没有这个概念，恒 true；
     * USE_EXACT_ALARM 下 canScheduleExactAlarms() 恒 true，走不到引导；
     * SCHEDULE_EXACT_ALARM 下它反映用户的真实设置。
     */
    fun isGranted(context: Context): Boolean = ReminderScheduler.canScheduleExact(context)

    /**
     * 跳转用的 Intent。**普通 App 无法主动授予**，只能把用户送到正确页面；
     * USE_EXACT_ALARM 模式下返回 null（不需要引导）。
     */
    fun requestIntent(context: Context): Intent? {
        if (!needsUserGrantPath) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val pkgUri = Uri.parse("package:${context.packageName}")
        return Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
    }
}

/**
 * 能力门（DESIGN §3.6）：**精确闹钟 + 通知必须一起校验**。
 *
 * 为什么不能只看一条：
 *  - 只看精确闹钟 → USE_EXACT_ALARM 构建下永远为 true，于是"全绿"，
 *    但通知被拒时闹钟照响、用户啥也看不见 —— 这就是换了个平台的假成功；
 *  - 只看通知 → 精确闹钟不可用时只能退化成不精确闹钟，问候会漂到不可接受的位置。
 */
data class ReminderCapability(
    val exactAlarmOk: Boolean,
    val notifyOk: Boolean
) {
    val allOk: Boolean get() = exactAlarmOk && notifyOk

    companion object {
        /** 每次都要实时求值，不缓存：用户随时能在设置里改 */
        fun read(context: Context): ReminderCapability = ReminderCapability(
            exactAlarmOk = ExactAlarmPermission.isGranted(context),
            // 必须包含渠道检查：用户可以在"应用通知"开着的情况下单独关掉"角色提醒"渠道
            notifyOk = ReminderPermissions.notificationsEnabled(context) &&
                ReminderPermissions.channelEnabled(context)
        )
    }
}

/**
 * 通知 / 电池优化 / 自启动的检查与跳转。
 *
 * 所有厂商页面都是**未公开**组件，随时可能失效，所以逐个试探并回退（DESIGN §5.2）。
 */
object ReminderPermissions {

    /** 通知总开关（会被用户在系统里关掉，所以要每次查） */
    fun notificationsEnabled(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return nm.areNotificationsEnabled()
    }

    /** 本应用的通知渠道是否被用户关掉（IMPORTANCE_NONE） */
    fun channelEnabled(context: Context): Boolean {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        // 渠道还没建 = 不阻塞（首次安装后第一次触发时渠道由 notifySlot 自建）
        val ch = nm.getNotificationChannel(ReminderNotifier.CHANNEL_ID) ?: return true
        return ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    /** 精确闹钟是否可用。**委托给 ExactAlarmPermission**，避免两条逻辑分叉 */
    fun exactAlarmAllowed(context: Context): Boolean = ExactAlarmPermission.isGranted(context)

    /** 是否已加入电池优化白名单 */
    fun ignoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * 「闹钟和提醒」设置页。
     *
     * USE_EXACT_ALARM 模式下没有可引导的页面（安装即授予），返回 null ——
     * 调用方必须处理 null（不要假设永远有页面可跳）。
     */
    fun exactAlarmSettingsIntent(context: Context): Intent? {
        val direct = ExactAlarmPermission.requestIntent(context)
        if (direct != null) return direct
        // 兼容路径下如果系统没有该设置页，回退到应用详情页
        return if (ExactAlarmPermission.needsUserGrantPath) appDetailsIntent(context) else null
    }

    /** 本应用通知设置页 */
    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    /** 电池优化设置页（列表，让用户自己选 —— Play 合规的推荐路径） */
    fun batteryOptimizationListIntent(context: Context): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /**
     * 直接申请"忽略电池优化"的确认框。
     * 需要 manifest 里声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，
     * 且 Play 政策对"直接申请"有限制 —— 上架版本应改走列表页（DESIGN §5.2）。
     */
    fun requestIgnoreBatteryOptimizationsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    /**
     * 厂商"自启动管理"页。全部是**未公开**组件，随时可能失效，
     * 所以逐个 resolveActivity 试探，全失败就回退到应用详情页。
     * 加厂商只改这张表（DESIGN §5.2）。
     */
    private val OEM_AUTOSTART_PAGES: List<Pair<String, String>> = listOf(
        "com.miui.securitycenter" to
            "com.miui.permcenter.autostart.AutoStartManagementActivity",
        "com.huawei.systemmanager" to
            "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.coloros.safecenter" to
            "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.vivo.permissionmanager" to
            "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
    )

    @Suppress("DEPRECATION")
    fun autoStartIntent(context: Context): Intent {
        val pm = context.packageManager
        for ((pkg, cls) in OEM_AUTOSTART_PAGES) {
            val target = ComponentName(pkg, cls)
            val probe = Intent().setComponent(target)
            val resolved = try {
                pm.resolveActivity(probe, 0)
            } catch (t: Throwable) {
                null
            }
            if (resolved != null) return probe
        }
        // 找不到就走应用详情页：用户至少能自己找到"自启动"/"电池"入口
        return appDetailsIntent(context)
    }
}
