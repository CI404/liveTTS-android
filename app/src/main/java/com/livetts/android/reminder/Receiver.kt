package com.livetts.android.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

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
        when (intent.action) {
            ReminderScheduler.ACTION_FIRE -> handleSlotFire(context, intent)
            ReminderScheduler.ACTION_FIRE_ONESHOT -> handleOneShot(context, intent)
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
        val seq = intent.getIntExtra(ReminderScheduler.EXTRA_SEQ, -1)
        val notifySeq: Int
        if (seq >= 0) {
            val entry = ReminderStore.load(context).pending.firstOrNull { it.seq == seq }
            if (entry == null) {
                // 用户已取消（或条目已被清理）：残留闹钟不响 —— 取消后绝不能再冒出来
                ReminderConfig.log("一次性提醒 seq=$seq 不在 pending（已取消/已触发），本次不响")
                return
            }
            if (entry.isRepeating) {
                // 重复提醒：**先续排下一次，再发本次通知**（与槽位同一顺序纪律）。
                // 用 max(now, 计划时刻) 起算：Doze 晚到/关机错过多次也只补下一次，不连响。
                val next = ReminderScheduler.nextTriggerAt(entry, maxOf(System.currentTimeMillis(), entry.at))
                if (next != null) {
                    val updated = entry.copy(at = next)
                    if (ReminderScheduler.rescheduleOneShot(context, updated)) {
                        val err = ReminderStore.addPending(context, updated)
                        if (err != null) ReminderConfig.log("重复提醒续排成功但没写盘 seq=$seq：$err")
                        ReminderConfig.log("重复提醒 seq=$seq 已续排下一次 at=$next")
                    } else {
                        // 排不上（如精确闹钟权限被撤）：条目保留原样，等开机/提醒页 healPending 重试
                        ReminderConfig.log("重复提醒 seq=$seq 续排失败（保持原条目，等开机/提醒页补排）")
                    }
                } else {
                    ReminderConfig.log("重复提醒 seq=$seq 算不出下一次（保持原条目）")
                }
            } else {
                // 一次性：触发即"已用掉"，从 pending 删掉（提醒页列表随之消失）
                ReminderStore.removePending(context, seq)
                ReminderConfig.log("一次性提醒已触发，移出 pending：seq=$seq \"$text\"")
            }
            notifySeq = seq
        } else {
            notifySeq = (System.currentTimeMillis() / 1000L % 1000L).toInt()
        }
        ReminderNotifier.notifyOneShot(context, notifySeq, title, text)
    }
}
