package com.livetts.android.reminder

import android.content.Context
import java.time.Instant
import java.time.ZoneId

/**
 * 一个槽位在界面上的呈现状态（DESIGN §8.5 的映射表）。
 * 开关永远显示 [enabled]（= 系统真实状态），而不是 desired。
 */
enum class SlotBadge {
    /** 已生效 */
    ACTIVE,

    /** 用户想开，但系统里没有 */
    NOT_REGISTERED,

    /** 用户自己关掉了 */
    OFF
}

data class SlotView(
    val slot: ReminderSlot,
    /** 开关位置该显示的真值 */
    val enabled: Boolean,
    val badge: SlotBadge,
    /** 时间行副标：`下次触发 明天 07:30` / `尚未注册到系统` */
    val timeNote: String,
    /** 用户想开但没开成 —— 页面要显示"重试"入口，否则用户意图就丢了 */
    val needsRepair: Boolean
)

/**
 * 界面适配层。页面只需要这几个函数，别把业务逻辑写进 Composable。
 *
 * 注意：本文件不引用任何 Compose API，保持可单测。
 */
object ReminderUi {

    /** 把内部状态翻译成界面状态。所有"开关该亮还是灭"的判定都只在这一个函数里 */
    fun viewOf(
        slot: ReminderSlot,
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): SlotView {
        val exists = slot.registered && ReminderScheduler.probe(context, slot) != null
        val active = slot.desired && exists
        val badge = when {
            active -> SlotBadge.ACTIVE
            slot.desired && !exists -> SlotBadge.NOT_REGISTERED
            else -> SlotBadge.OFF
        }
        val timeNote = when {
            active -> "下次触发 " + humanTime(slot.nextTriggerAt, nowMillis)
            slot.desired -> "尚未注册到系统"
            else -> "未开启，不会响"
        }
        return SlotView(slot, active, badge, timeNote, needsRepair = slot.desired && !exists)
    }

    /** 把 epoch 说成"今天 07:30 / 明天 07:30 / 12-14 07:30" */
    fun humanTime(epochMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        if (epochMillis <= 0L) return "-"
        val zone = ZoneId.systemDefault()
        val t = Instant.ofEpochMilli(epochMillis).atZone(zone)
        val today = Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
        val hh = if (t.hour < 10) "0${t.hour}" else "${t.hour}"
        val mm = if (t.minute < 10) "0${t.minute}" else "${t.minute}"
        val prefix = when (t.toLocalDate()) {
            today -> "今天"
            today.plusDays(1) -> "明天"
            else -> "${t.monthValue}-${t.dayOfMonth}"
        }
        return "$prefix $hh:$mm"
    }

    /**
     * 「错过」的状态行文案（铁律 7：只在状态行说一次，不弹窗/不响铃/不发通知）。
     *
     * 返回 null = 没有需要说的。
     */
    fun missedNotice(slot: ReminderSlot, nowMillis: Long = System.currentTimeMillis()): String? {
        if (slot.lastFireResult != ReminderScheduler.FIRE_MISSED) return null
        val whenText = humanTime(slot.lastFireAt, nowMillis)
        return "上次 $whenText 的提醒已错过（设备当时不在线）"
    }

    /** 读走"错过"提示并清空标记（只唠叨一次）。调用方拿到非 null 后必须 save() */
    fun consumeMissedNotice(slots: List<ReminderSlot>): String? {
        val hit = slots.firstOrNull { it.lastFireResult == ReminderScheduler.FIRE_MISSED }
            ?: return null
        val text = missedNotice(hit)
        slots.forEach {
            if (it.lastFireResult == ReminderScheduler.FIRE_MISSED) it.lastFireResult = ""
        }
        return text
    }

    /**
     * 「闹钟模式」能不能勾。只有自定义槽位可以（lead 决策 ②）：
     * 问候类勾了会常驻状态栏图标 + 打断勿扰，代价大于收益。
     */
    fun alarmClockToggleVisible(slot: ReminderSlot): Boolean = !slot.isGreeting

    /** 勾选时给用户看的代价说明（不能只给开关不给解释） */
    fun alarmClockToggleHint(slot: ReminderSlot): String =
        if (slot.isGreeting) {
            "问候类提醒不走闹钟模式：几点的问候晚几分钟都无伤，不值得占用状态栏闹钟图标"
        } else {
            "开启后会像系统闹钟一样准点，并在状态栏显示闹钟图标、可打断勿扰"
        }

    /**
     * 「生成内容」按钮。**必须传回调进来**，不许自己 new 一个引擎（一个 llama context 约 1.3 GB）。
     * 返回 (内容, 来源说明)，来源说明直接显示在按钮下方小字 —— 不许把内置默认谎称成"生成"。
     */
    fun generateContent(
        slot: ReminderSlot,
        provider: ((String) -> String?)? = ReminderConfig.sayProvider
    ): Pair<String, String> {
        if (provider == null) {
            return defaultContentFor(slot.key) to
                "人格引擎未加载（App 刚启动或没有模型），已填入内置默认台词"
        }
        val kind = slot.key
        val generated = try {
            provider(kind)
        } catch (t: Throwable) {
            ReminderConfig.log("生成台词失败：${t.message}")
            null
        }
        if (generated.isNullOrBlank()) {
            return defaultContentFor(kind) to "人格引擎正忙或这轮生成失败，已填入内置默认台词"
        }
        return generated.trim() to "已用当前人格生成"
    }
}
