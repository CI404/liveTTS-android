package com.livetts.android.core

/**
 * AND-V3-008｜B3 角色主动跟进任务（纯决策层，无 Android 依赖）。
 *
 * 对照 Joint-02 实际实现（`Companion.ets` 的 care 授权/撤销与敏感待办拦截、
 * `PlanPane.ets` 的「请角色跟进」/「撤销跟进」、`CompanionBook.followUp`、
 * `Proactive.canFollowUp/followUpShown`）与 joint-01 离线原型 `Care` 的 30 拦截场景：
 *
 *  - 一任务仅一条授权，绑定 `{taskId, cardId, title, due, grantedAt, dismissed,
 *    lastTriggeredAt}`；编辑/延期/完成/删除后本体或签名变化即失效；
 *  - 授权**只保存在本机私有存储**，不写入 Book.encode / Facts.encode / 导入导出；
 *  - 触发前逐门校验：前台、当前卡片、非忙/非朗读/非录音、非专注/面板、安静时段
 *    22:00–07:00、冷却 ≥30 分钟（与主动问候共享）、每日上限 2 次、任务到期且未改、
 *    跨角色不匹配跳过、同一任务只触发一次（持久化 lastTriggeredAt 防重启重复）。
 *
 * 所有时间与日历由外部注入，使 30 拦截场景可在 JVM 单元测试完整覆盖。
 */
object FollowUp {
    const val FILE_NAME = "followup_authorizations.json"
    const val PREFS = "followup_state"
    const val QUIET_START = "22:00"
    const val QUIET_END = "07:00"
    const val DEFAULT_COOLDOWN_MS = 30L * 60_000L
    const val MAX_PER_DAY = 2
    const val SOURCE = "来自任务跟进"
    const val CONFIRM_TEXT =
        "允许当前角色在稍后提醒/跟进这条任务？可随时撤销（仅保存在本机，不随导入导出迁移）。"

    /** 敏感待办禁止跟进（与 Joint-02 `isSensitiveText` 同级保护）。 */
    @JvmStatic
    fun isSensitive(text: String): Boolean =
        // 委托统一敏感信息过滤器（space.Facts.privateText）：NFKC 归一 + 繁简体 + 全角 +
        // 分隔符/零宽字符 + leet + 中英文敏感词（password/API Key/驗證碼/密碼 等全覆盖）。
        com.livetts.android.space.Facts.privateText(text)

    /** 一任务一条授权；title+due 是内容签名，编辑或延期后旧授权失效。 */
    data class Authorization(
        val taskId: String,
        val cardId: String,
        val title: String,
        val due: Long,
        val grantedAt: Long,
        val dismissed: Boolean = false,
        val lastTriggeredAt: Long = 0L,
    )

    data class Task(val id: String, val title: String, val due: Long, val done: Boolean, val note: Boolean = false)

    /** 触发时的 authoritative 状态，缺项一律拒绝（不靠猜测）。 */
    data class State @JvmOverloads constructor(
        val activeCardId: String?,
        val foreground: Boolean = true,
        val busy: Boolean = false,
        val speaking: Boolean = false,
        val recording: Boolean = false,
        val focus: Boolean = false,
        val panel: Boolean = false,
        val sessionId: Long = 0L,
        /** 输入框有未发送草稿（对齐鸿蒙 canOffer：输入中不插话）。 */
        val drafting: Boolean = false,
        /** 本地模型加载中（推理占满 CPU）。 */
        val modelLoading: Boolean = false,
        /** 正在切卡/重建渲染（避免跨角色误触发）。 */
        val switchingCard: Boolean = false,
    )

    sealed class Decision {
        data class Trigger(val auth: Authorization, val text: String) : Decision()
        data class Skip(val reason: String) : Decision()
    }

    interface Store {
        fun load(): List<Authorization>
        fun save(list: List<Authorization>)
        /** 与主动问候共享的上次触发时间，避免叠加轰炸。 */
        fun lastProactiveAt(): Long
        fun setLastProactiveAt(at: Long)
        fun todayCount(day: String): Int
        fun setTodayCount(day: String, count: Int)
    }

    class Engine(
        private val store: Store,
        private val clock: () -> Long,
        private val minuteOfDay: (Long) -> Int,
        private val dayKey: (Long) -> String,
        private val quietStart: String = QUIET_START,
        private val quietEnd: String = QUIET_END,
        val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
        val maxPerDay: Int = MAX_PER_DAY,
    ) {
        private val sStart = parseHHMM(quietStart)
        private val sEnd = parseHHMM(quietEnd)
        private var lastSessionId: Long = -1L
        private val shownInSession = mutableSetOf<String>()

        fun authorizations(): List<Authorization> = store.load()

        /** 安静时段 [start, end)，支持跨午夜（22:00–07:00）。格式非法时保守视为不静音。 */
        fun isQuiet(minute: Int): Boolean {
            val s = sStart ?: return false
            val e = sEnd ?: return false
            if (s == e) return false
            val m = ((minute % 1440) + 1440) % 1440
            return if (s < e) m in s until e else m >= s || m < e
        }

        /** 敏感待办禁止跟进（委托给 [FollowUp.isSensitive]）。 */
        fun isSensitive(text: String): Boolean = FollowUp.isSensitive(text)

        /** 用户确认后授权：一任务仅一条，绑定当前角色与任务签名。 */
        @Synchronized fun grant(task: Task, cardId: String, now: Long = clock()): Boolean {
            if (task.id.isBlank() || cardId.isBlank() || task.title.isBlank()) return false
            if (task.done || task.note || isSensitive(task.title)) return false
            val next = Authorization(task.id, cardId, task.title.trim(), task.due, now)
            val list = store.load().filterNot { it.taskId == task.id } + next
            store.save(list)
            return true
        }

        @Synchronized fun revoke(taskId: String) {
            store.save(store.load().filterNot { it.taskId == taskId })
        }

        @Synchronized fun revokeAll() = store.save(emptyList())

        /** 编辑、延期、完成、删除的统一失效入口。 */
        @Synchronized fun invalidate(taskId: String) {
            if (store.load().any { it.taskId == taskId }) revoke(taskId)
        }

        /**
         * 依据任务列表的变化批量失效：删除 / done / note / title / due 任一变化都移除旧授权。
         * Plans 的保存路径调用它，保证所有修改入口都不会漏掉失效。
         */
        @Synchronized fun syncWithTasks(tasks: List<Task>) {
            val byId = tasks.associateBy { it.id }
            val next = store.load().filter { auth ->
                val t = byId[auth.taskId]
                t != null && !t.done && !t.note && t.title.trim() == auth.title && t.due == auth.due
            }
            if (next.size != store.load().size) store.save(next)
        }

        /** 主动问候触发时写共享冷却标记（不消耗任务跟进授权）。 */
        @Synchronized fun onProactiveShown(now: Long = clock()) {
            store.setLastProactiveAt(now)
        }

        /**
         * 逐门拦截判定。任何一项不满足都返回 [Decision.Skip] 且不写状态。
         * 全部通过才返回一次 [Decision.Trigger]，调用方随后必须调用 [markShown]。
         */
        @Synchronized fun evaluate(tasks: List<Task>, state: State, now: Long = clock()): Decision {
            if (!state.foreground) return Decision.Skip("background")
            if (state.activeCardId.isNullOrBlank()) return Decision.Skip("no_card")
            if (state.busy) return Decision.Skip("busy")
            if (state.speaking) return Decision.Skip("speaking")
            if (state.recording) return Decision.Skip("recording")
        if (state.focus) return Decision.Skip("focus")
        if (state.panel) return Decision.Skip("panel")
        if (state.drafting) return Decision.Skip("drafting")
        if (state.modelLoading) return Decision.Skip("model_loading")
        if (state.switchingCard) return Decision.Skip("switching_card")
            if (isQuiet(minuteOfDay(now))) return Decision.Skip("quiet")
            val day = dayKey(now)
            if (store.todayCount(day) >= maxPerDay) return Decision.Skip("daily_cap")
            val last = store.lastProactiveAt()
            if (last > 0 && now - last < cooldownMs) return Decision.Skip("cooldown")
            if (state.sessionId != lastSessionId) {
                lastSessionId = state.sessionId
                shownInSession.clear()
            }
            val auths = store.load().filter { it.cardId == state.activeCardId }
            // 跨角色授权：只认当前角色的授权，不匹配一律跳过/不触发
            if (auths.isEmpty()) return Decision.Skip("card_mismatch")
            val byId = tasks.associateBy { it.id }
            for (auth in auths) {
                if (auth.dismissed || auth.lastTriggeredAt > 0) continue
                if (auth.grantedAt > now) continue
                if (auth.taskId in shownInSession) continue
                val task = byId[auth.taskId] ?: continue
                if (task.done || task.note) continue
                if (task.title.trim() != auth.title || task.due != auth.due) continue
                if (dayKey(task.due) > day) continue
                return Decision.Trigger(auth, "「${auth.title}」还记得吗？要不要现在处理一下？")
            }
            return Decision.Skip("no_eligible_task")
        }

        @Synchronized fun markShown(taskId: String, now: Long = clock()): Boolean {
            val list = store.load()
            val target = list.firstOrNull { it.taskId == taskId } ?: return false
            store.save(list.map {
                if (it.taskId == taskId) it.copy(dismissed = true, lastTriggeredAt = now) else it
            })
            val day = dayKey(now)
            store.setTodayCount(day, store.todayCount(day) + 1)
            store.setLastProactiveAt(now)
            shownInSession += taskId
            return true
        }
    }

    internal fun parseHHMM(raw: String): Int? {
        val m = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$").matchEntire(raw.trim()) ?: return null
        val (h, min) = m.destructured
        return h.toInt() * 60 + min.toInt()
    }
}
