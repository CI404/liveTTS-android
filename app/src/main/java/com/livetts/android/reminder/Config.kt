package com.livetts.android.reminder

/**
 * 提醒模块的配置注入点。
 *
 * 为什么集中在这里：本模块必须能先于工程结构存在。所有"A1 才知道"的东西
 * （图标资源 id、MainActivity、人格引擎回调）都从这里注入，
 * 于是其余 8 个文件没有一处硬编码 App 结构 —— 换包名/换 Activity 时只改注入点。
 *
 * 设计依据：docs/reminder/ANDROID_DESIGN.md（下称 DESIGN）、SPEC.md。
 */
object ReminderConfig {

    /**
     * 通知小图标。A1 建好 `res/drawable/ic_stat_reminder.xml` 后注入
     * `R.drawable.ic_stat_reminder`。
     *
     * 为什么不给默认值：`setSmallIcon(0)` 会让通知在部分 ROM 上直接发不出来。
     * 0 表示"未注入"，[ReminderNotifier] 会退回系统图标并打日志（难看但不丢提醒）。
     */
    @Volatile
    var smallIconRes: Int = 0

    /**
     * 点通知要打开的 Activity，由 LivettsApp 注入 `MainActivity::class.java`。
     * null = 通知不可点（不崩，只是少了"点开听她说话"这一步）。
     */
    @Volatile
    var mainActivityClass: Class<*>? = null

    /**
     * 台词生成回调（可选）。kind ∈ {"morning","evening","custom"}，返回 null = 不可用。
     *
     * 为什么是回调而不是直接 new PersonaEngine：鸿蒙侧的硬结论是一个 llama context
     * 约 1.3 GB native 内存，两个 context 会把 VmHWM 顶到 5.71 GB 被系统杀。
     * 提醒模块只能"借用"主页那一个实例，绝不能自己造。
     */
    @Volatile
    var sayProvider: ((kind: String) -> String?)? = null

    /**
     * 一次性提醒能设多远。**7 天，lead 决策 ①（已定，别再讨论放开）。**
     *
     * 理由：这是陪伴类提醒不是日程管理。三个月后的提醒在换机/重装/清数据后必然失效，
     * 属于给出无法兑现的承诺。超限时 UI 必须**明确挡住并说明**，绝不静默截断
     * （静默截断 = 用户以为设上了、时间被偷偷改过，是另一种假成功）。
     *
     * 注意：三个固定槽位不受此限 —— 它们每次触发后只排下一次，永远落在 7 天内。
     */
    const val ONESHOT_MAX_AHEAD_MS: Long = 7L * 24 * 60 * 60 * 1000

    /** 一次性提醒最少要留的提前量，避免"设完立刻响"或时间已过 */
    const val ONESHOT_MIN_AHEAD_MS: Long = 5_000L

    /**
     * 判定"错过"的容忍窗口（SPEC §8.6）。
     *
     * 90 秒的理由：Doze 下 setExactAndAllowWhileIdle 可能晚到（最多 9 分钟），
     * 但这段晚到里 receiver 仍会正常记账（lastFireAt >= nextTriggerAt），不会误判。
     * 90 秒只用于吸收系统时钟微调与探测延迟。
     */
    const val MISSED_GRACE_MS: Long = 90_000L

    /** 日志出口。A1 有自己的 logger 就换掉。 */
    @Volatile
    var logger: (String) -> Unit = { msg -> android.util.Log.i("Reminder", msg) }

    fun log(msg: String) = logger(msg)
}
