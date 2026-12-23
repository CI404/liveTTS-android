package com.livetts.android.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.livetts.android.core.compliance.PrivacyConsent
import com.livetts.android.core.nlreminder.NlReminderService

/**
 * 闹钟触发入口。Manifest 里 `exported="false"`，只接受显式 Intent（DESIGN §2.4）。
 *
 * onReceive 在**主线程**、预算约 10 秒。这里只做三件事：记账、重排、发通知（几 KB 的 json）。
 * 绝对不要在这里跑 TTS 或 LLM —— 4B 模型冷启动 30 秒以上，必然被系统杀掉（铁律 3）。
 *
 * **顺序是这一个类里唯一不能动的东西**：先重排、后发通知。
 * 反过来的话，通知组装抛异常（比如小图标资源写错）会中断链，
 * 第二天的闹钟就静默消失 —— 而用户什么都不知道（DESIGN §2.2）。
 */
class ReminderReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        // 合规闸门：未同意当前隐私政策（含 1.0 旧同意）时不响铃、不重排、不发通知；
        // 同意后由 MainActivity / BootReceiver 的 ReminderResync 依据已有 reminders.json 重新排定。
        if (!PrivacyConsent.isAgreed(context.filesDir)) {
            ReminderConfig.log("未同意当前隐私政策：忽略提醒广播 ${intent.action}")
            return
        }
        when (intent.action) {
            ReminderScheduler.ACTION_FIRE -> handleSlotFire(context, intent)
            ReminderScheduler.ACTION_FIRE_ONESHOT -> handleOneShot(context, intent)
            // 长周期重复的「再排」闹钟（下一次 > 7 天时先挂它，到点把规则落回普通 pending）
            NlReminderService.ACTION_NL_ARM -> {
                val id = intent.getIntExtra(NlReminderService.EXTRA_NL_ID, -1)
                if (id >= 0) {
                    runCatching { NlReminderService.onArmFired(context, id) }
                        .onFailure { ReminderConfig.log("NL 再排闹钟处理异常：${it.message}") }
                }
            }
            else -> ReminderConfig.log("ReminderReceiver 收到未知 action：${intent.action}")
        }
    }

    private fun handleSlotFire(context: Context, intent: Intent) {
        val key = intent.getStringExtra(ReminderScheduler.EXTRA_SLOT_KEY)
        if (key == null) {
            ReminderConfig.log("槽位提醒缺少 slot_key，丢弃")
            return
        }
        val slots = ReminderStore.load(context).slots
        val slot = slots.firstOrNull { it.key == key }
        if (slot == null) {
            ReminderConfig.log("未知槽位：$key")
            return
        }

        // 用户已经关掉、闹钟却还在：说明 cancel 没清干净（例如被系统恢复了条目）。
        // 宁可少响一次，也不要在用户关掉之后再打扰他。
        if (!slot.desired) {
            ReminderScheduler.cancel(context, slot)
            ReminderStore.save(context, slots)
            ReminderConfig.log("槽位 $key 已被用户关闭，本次不响")
            return
        }

        // 记账：lastFireAt 写**计划触发时刻**（不是"现在"）。
        // 用计划时刻才能和 nextTriggerAt 比较，从而让 rescheduleAll 判断"这次算不算响过"。
        // 若这里写 System.currentTimeMillis()，Doze 下晚到的时刻会大于旧的 nextTriggerAt，
        // 单次判定碰巧正确，但跨天/重排后就不再可比 —— 所以统一用计划时刻。
        val plannedAt = slot.nextTriggerAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        slot.lastFireAt = plannedAt
        slot.lastFireResult = ReminderScheduler.FIRE_FIRED

        // 1) 先重排下一次
        when (val r = ReminderScheduler.schedule(context, slot)) {
            is ScheduleResult.Ok ->
                ReminderConfig.log("重排 ${slot.key} 成功，下次 ${r.triggerAt}")
            is ScheduleResult.Failed -> {
                // 重排失败 ⇒ 系统里没有下一次 ⇒ 开关必须是关的（铁律 1）
                slot.enabled = false
                slot.lastError = "${r.code}: ${r.message}"
                ReminderConfig.log("重排 ${slot.key} 失败：${r.code} ${r.message}")
            }
        }
        ReminderStore.save(context, slots)

        // 2) 再发通知
        val posted = ReminderNotifier.notifySlot(context, slot)
        if (!posted) {
            // 闹钟响了但通知没出去：必须留下痕迹，等用户打开 App 时横幅告诉他。
            // 用 notify_failed 而不是 missed ——"响了但没看见"和"压根没响"是两件事（SPEC §8.5）。
            slot.lastFireResult = ReminderScheduler.FIRE_NOTIFY_FAILED
            slot.lastError = "E_NO_NOTIFY: 通知被关闭，本次提醒没有显示"
            ReminderStore.save(context, slots)
        }
    }

    private fun handleOneShot(context: Context, intent: Intent) {
        val title = intent.getStringExtra(ReminderScheduler.EXTRA_TITLE) ?: "LiveTTS · 提醒"
        val text = intent.getStringExtra(ReminderScheduler.EXTRA_TEXT) ?: "时间到啦"
        // 触发即"已用掉"：从 pending 里删掉（提醒页列表随之消失）
        val seq = intent.getIntExtra(ReminderScheduler.EXTRA_SEQ, -1)
        if (seq >= 0) {
            ReminderStore.removePending(context, seq)
            ReminderConfig.log("一次性提醒已触发，移出 pending：seq=$seq \"$text\"")
        }
        // 重复提醒（NL 创建）先重排下一次，再发通知 —— 顺序与槽位一致：重排失败也不能被通知异常打断。
        if (seq >= 0) {
            runCatching { NlReminderService.onOneShotFired(context.applicationContext, seq) }
                .onFailure { ReminderConfig.log("NL 重复提醒重排异常：${it.message}") }
        }
        val notifySeq = if (seq >= 0) seq else (System.currentTimeMillis() / 1000L % 1000L).toInt()
        ReminderNotifier.notifyOneShot(context, notifySeq, title, text)
    }
}
