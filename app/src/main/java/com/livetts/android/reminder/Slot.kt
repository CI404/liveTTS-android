package com.livetts.android.reminder

import org.json.JSONObject

/** 防止手改的 json 里出现 hour=99 这种值（鸿蒙侧原样塞给系统会被判 401） */
internal fun clampInt(v: Int, min: Int, max: Int): Int = when {
    v < min -> min
    v > max -> max
    else -> v
}

/**
 * 一个提醒槽位。
 *
 * `enabled` 的语义刻意收窄成「系统里现在确实有这条提醒」，不是「用户想要它开」：
 * 注册失败时两者会分离，界面必须显示前者（否则就是骗用户）。
 * 用户意图单独存在 `desired` 里 —— 否则一次注册失败就把用户的设置弄丢了。
 */
data class ReminderSlot(
    /** 0/1/2，用于 requestCode 与通知 id */
    val id: Int,
    /** "morning"/"evening"/"custom"，JSON 键名 */
    val key: String,
    /** 界面标题 */
    val label: String,
    /** 副标题 */
    val hint: String,
    /** 系统里现在有没有（= 开关的真实值） */
    var enabled: Boolean,
    var hour: Int,
    var minute: Int,
    /** `日本語|||中国語` */
    var content: String,
    /** 用户意图 */
    var desired: Boolean = enabled,
    /** 我们上一次是否成功注册 */
    var registered: Boolean = false,
    /** 下次触发 epoch 毫秒（0 = 没有） */
    var nextTriggerAt: Long = 0L,
    /**
     * 「闹钟模式」：true 时该槽位用 setAlarmClock（准点、状态栏闹钟图标、可打断勿扰）。
     *
     * 产品规则（lead 决策 ②，已定）：问候类（morning/evening）**恒为 false**，
     * 只有 custom 可以由用户勾选，默认 false。
     * 即使有人手改 json 把 morning 改成 true，读取时 [merge] 会压回 false，
     * [ReminderScheduler.schedule] 用的也是 [effectiveAlarmClockMode] —— 两道都拦住。
     * 理由：问候和闹钟是不同的产品语义，不能用同一种调度策略硬套。
     */
    var alarmClockMode: Boolean = false,
    /**
     * 上次**应当被触发**的时刻（不是"上次成功弹通知的时刻"）。
     * 用"计划时刻"记账才能和 nextTriggerAt 比较，从而判断这次到底错过没有。
     */
    var lastFireAt: Long = 0L,
    /**
     * 上次的结果：""（从没触发）/ "fired" / "notify_failed" / "missed"。
     * 只允许这四个值 —— 界面靠它区分"没响"和"响了但没看见"。
     * 取值常量见 [ReminderScheduler.FIRE_FIRED] 等。
     */
    var lastFireResult: String = "",
    /** 上次失败的 code + 原始 message（横幅用） */
    var lastError: String = ""
) {

    /** 问候类槽位不允许抢占闹钟图标（lead 决策 ②） */
    val isGreeting: Boolean get() = key == KEY_MORNING || key == KEY_EVENING

    /** 真正生效的闹钟模式：问候类永远 false，忽略落盘值 */
    val effectiveAlarmClockMode: Boolean get() = alarmClockMode && !isGreeting

    /**
     * 系统通知 id：1001/1002/1003。
     *
     * 为什么固定：同一个 notificationId 的通知是「覆盖」而不是「新增」，
     * 避免启动补注册之后通知栏堆出一串重复卡片（与鸿蒙侧一致）。
     * 一次性提醒用 2000+ 段，别来抢这三个号。
     */
    fun notificationId(): Int = 1001 + id

    companion object {
        const val KEY_MORNING = "morning"
        const val KEY_EVENING = "evening"
        const val KEY_CUSTOM = "custom"

        /** 内置默认台词：人格引擎不可用时，用户仍能一键得到一句像样的角色台词（逐字沿用鸿蒙） */
        const val DEFAULT_MORNING = "おはよう、今日も一緒に頑張ろうね|||早上好，今天也一起加油吧"
        const val DEFAULT_EVENING = "おやすみ、ゆっくり休んでね|||晚安，好好休息哦"
        const val DEFAULT_CUSTOM = "時間だよ、ちょっと一息つこうか|||到时间啦，稍微歇一会儿吧"

        /**
         * 出厂默认值，与鸿蒙 ReminderEdit.defaultSlots() 逐字对齐。
         *
         * 早安/晚间 enabled 默认 true 是**产品默认意图**，不代表"已经注册成功"：
         * 进页面会立刻尝试注册，失败就翻回 false。
         * 因此界面判"已生效"必须看 `desired && registered`，不能只看 enabled。
         *
         * `alarmClockMode` 三个都默认 false（lead 决策 ②）：问候类恒不勾，自定义由用户勾。
         */
        fun defaults(): List<ReminderSlot> = listOf(
            ReminderSlot(
                id = 0, key = KEY_MORNING, label = "早安问候", hint = "起床后的第一句",
                enabled = true, hour = 7, minute = 30,
                content = DEFAULT_MORNING, desired = true, alarmClockMode = false
            ),
            ReminderSlot(
                id = 1, key = KEY_EVENING, label = "晚间关怀", hint = "睡前道一声晚安",
                enabled = true, hour = 22, minute = 30,
                content = DEFAULT_EVENING, desired = true, alarmClockMode = false
            ),
            ReminderSlot(
                id = 2, key = KEY_CUSTOM, label = "自定义提醒", hint = "你自己定的时间点",
                enabled = false, hour = 12, minute = 0,
                content = DEFAULT_CUSTOM, desired = false, alarmClockMode = false
            )
        )

        /** 槽位 → JSON。共用键名一个字都不能改，否则鸿蒙版读不了（SPEC §8.5） */
        fun toJson(s: ReminderSlot): JSONObject = JSONObject().apply {
            put("enabled", s.enabled)
            put("hour", s.hour)
            put("minute", s.minute)
            put("reminderId", -1)          // Android 没有系统注册 id，固定 -1
            put("content", s.content)
            // 以下为 Android 扩展键（鸿蒙侧只取已知字段，未知键会被忽略）
            put("desired", s.desired)
            put("registered", s.registered)
            put("nextTriggerAt", s.nextTriggerAt)
            put("alarmClockMode", s.alarmClockMode)
            put("lastFireAt", s.lastFireAt)
            put("lastFireResult", s.lastFireResult)
            put("lastError", s.lastError)
        }

        /**
         * JSON → 槽位（就地覆盖兜底值）。
         *
         * 逐字段合并：坏字段单独回落默认值，不让一个字段拖垮整张表。
         * 缺 `desired` 键 ⇒ 文件来自鸿蒙版 ⇒ 用户意图取鸿蒙的 `enabled`，
         * 但系统状态一律重置（鸿蒙的"开"在 Android 上什么都没有，SPEC §7.3）。
         */
        fun merge(dst: ReminderSlot, raw: JSONObject?) {
            if (raw == null) return
            if (raw.has("enabled")) dst.enabled = raw.optBoolean("enabled", dst.enabled)
            if (raw.has("hour")) dst.hour = clampInt(raw.optInt("hour", dst.hour), 0, 23)
            if (raw.has("minute")) dst.minute = clampInt(raw.optInt("minute", dst.minute), 0, 59)
            if (raw.has("content")) dst.content = raw.optString("content", dst.content)
            if (raw.has("desired")) dst.desired = raw.optBoolean("desired", dst.desired)
            if (raw.has("registered")) dst.registered = raw.optBoolean("registered", false)
            if (raw.has("nextTriggerAt")) dst.nextTriggerAt = raw.optLong("nextTriggerAt", 0L)
            // alarmClockMode 只有自定义槽位允许为 true，问候类读进来也压成 false（决策 ②）
            if (raw.has("alarmClockMode")) {
                dst.alarmClockMode = raw.optBoolean("alarmClockMode", false) && dst.key == KEY_CUSTOM
            }
            if (raw.has("lastFireAt")) dst.lastFireAt = raw.optLong("lastFireAt", 0L)
            if (raw.has("lastFireResult")) dst.lastFireResult = raw.optString("lastFireResult", "")
            // 兼容 v1 文档里的旧键 firedAt（从没真正落盘过，纯防御）
            if (!raw.has("lastFireAt") && raw.has("firedAt")) {
                dst.lastFireAt = raw.optLong("firedAt", 0L)
            }
            if (raw.has("lastError")) dst.lastError = raw.optString("lastError", "")

            if (!raw.has("desired")) {
                // 迁移判定：来自鸿蒙版 / 从没被本版写过
                dst.desired = raw.optBoolean("enabled", dst.desired)
                dst.enabled = false
                dst.registered = false
                dst.nextTriggerAt = 0L
                dst.lastError = ""
            }
        }
    }
}

/** 该槽位的内置默认台词 */
internal fun defaultContentFor(key: String): String = when (key) {
    ReminderSlot.KEY_MORNING -> ReminderSlot.DEFAULT_MORNING
    ReminderSlot.KEY_EVENING -> ReminderSlot.DEFAULT_EVENING
    else -> ReminderSlot.DEFAULT_CUSTOM
}

/** `日本語|||中国語` 的主行；没有分隔符时整段都是主行（PersonaBridge 返回的就是单行） */
internal fun mainLineOf(content: String): String {
    val i = content.indexOf("|||")
    return if (i >= 0) content.substring(0, i).trim() else content.trim()
}

/** 译文行；没有分隔符时为空串（界面据此决定要不要画第二行） */
internal fun subLineOf(content: String): String {
    val i = content.indexOf("|||")
    return if (i >= 0) content.substring(i + 3).trim() else ""
}

/**
 * 拼给系统通知看的文案。
 *
 * 为什么要把 `|||` 换成 `｜`：`|||` 是 App 内部的双语分隔符，
 * 原样丢进系统通知只会显示成三个竖线（噪音），通知里一行读完更自然。
 * 空台词回落到默认台词，否则通知正文是空的。
 */
internal fun notificationTextOf(s: ReminderSlot): String {
    val content = if (s.content.isBlank()) defaultContentFor(s.key) else s.content
    return content.replace("|||", "｜")
}
