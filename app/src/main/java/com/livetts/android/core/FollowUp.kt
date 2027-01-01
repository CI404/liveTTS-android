package com.livetts.android.core

import java.security.MessageDigest
import java.util.UUID

/**
 * AND-V3-008｜B3 角色主动跟进任务（纯决策层，无 Android 依赖）。
 *
 * 对照 Joint-02 实际实现（`Companion.ets` 的 care 授权/撤销与敏感待办拦截、
 * `PlanPane.ets` 的「请角色跟进」/「撤销跟进」、`CompanionBook.followUp`、
 * `Proactive.canFollowUp/followUpShown`）与 joint-01 离线原型 `Care` 的 30 拦截场景：
 *
 *  - 一任务仅一条授权，绑定 `{grantId, taskId, cardId, title, due, grantedAt, dismissed,
 *    lastTriggeredAt}`；每次 `grant` 生成全新的唯一 `grantId`（UUID），**绝不复用**；
 *    编辑/延期/完成/删除后本体或签名变化即失效；
 *  - 授权**只保存在本机私有存储**，不写入 Book.encode / Facts.encode / 导入导出；
 *  - 触发前逐门校验：前台、当前卡片、非忙/非朗读/非录音、非专注/面板、安静时段
 *    22:00–07:00、冷却 ≥30 分钟（与主动问候共享）、每日上限 2 次、任务到期且未改、
 *    跨角色不匹配跳过、同一任务只触发一次（持久化 lastTriggeredAt 防重启重复）；
 *  - 消耗回调必须同时带上 `grantId + taskId + cardId` 并由存储中的当前授权校验
 *    （见 [Engine.markShown]）；**旧授权回调绝不能影响同 taskId 的新授权**
 *    （RC02 audit Check.java：`new B authorization consumed by A callback=true`）；
 *  - 并发：所有 load-modify-save 复合操作由进程级共享锁 [FollowUpRuntime.lock] 串行
 *    （Engine 每次 `new`、实例锁不可跨实例），`evaluate` 命中后在进程级预占
 *    `grantId`（不持久化），投递完成/失败/切卡/后台前同一授权（同一时刻也只允许一条
 *    主动提醒）不会被另一个 Engine/线程再次 Trigger；进程重启预占自然丢失，
 *    因 `lastTriggeredAt` 未落盘可再次触发；
 *  - 提醒**真正展示后**才能消耗授权：展示失败/未上屏/切卡/后台不消耗，授权保留。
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
    /**
     * 内置角色（未导入角色卡时的 HK416）的稳定角色标识：与 [Companion.cardKey] 的 `.builtin`
     * 约定一致。跟进授权必须绑定非空 cardId，而 `CardStore.activeId()` 在内置角色下返回 null；
     * RC03 集成实测：全新安装点「请角色跟进」只提示「请先选择角色」，B3 在内置角色上无法授权。
     * 这里给「跟进授权」链路补一个稳定 id，不改 `CardStore.activeId()` 本身语义。
     */
    const val BUILTIN_CARD_ID = ".builtin"

    /** 跟进授权用的角色 id：导入卡用卡 id，内置角色（activeId==null）用 [BUILTIN_CARD_ID]。 */
    @JvmStatic
    fun cardKey(activeId: String?): String = activeId ?: BUILTIN_CARD_ID

    const val SOURCE = "来自任务跟进"
    const val CONFIRM_TEXT =
        "允许当前角色在稍后提醒/跟进这条任务？可随时撤销（仅保存在本机，不随导入导出迁移）。"

    /** 敏感待办禁止跟进（与 Joint-02 `isSensitiveText` 同级保护）。 */
    @JvmStatic
    fun isSensitive(text: String): Boolean =
        // 委托统一敏感信息过滤器（space.Facts.privateText）：NFKC 归一 + 繁简体 + 全角 +
        // 分隔符/零宽字符 + leet + 中英文敏感词（password/API Key/驗證碼/密碼 等全覆盖）。
        com.livetts.android.space.Facts.privateText(text)

    /**
     * B3 跟进提醒的日语台词（纯函数，无 Android 依赖）。
     *
     * RC03 DS-05 只读核查：`sayProactive` 的朗读选词对内建/ja 声线取 `jp`，`jp` 为空则跳过朗读，
     * 而中文文本无法由内置日语 G2P 合成 → 之前 `sayProactive` 不传 `jp` 时 B3 必然无声。
     * 因此 `FollowUpCoordinator.check` 在调用 `sayProactive` 时传入本函数生成的日语台词；
     * 中文标题按同一模板嵌入（`jp` 只用于朗读/副行气泡，主行仍是 `Decision.Trigger.text`）。
     */
    @JvmStatic
    fun jaLine(auth: Authorization): String = "「${auth.title}」、覚えてる？今やってみる？"

    /**
     * 一任务一条授权；title+due 是内容签名，编辑或延期后旧授权失效。
     *
     * [grantId]：每次 [Engine.grant] 新生成的唯一授权标识（UUID），是消耗回调的凭据之一。
     * 旧 v1 文件没有该字段，由 [FollowUpCodec] 按内容确定性派生（`v1-` 前缀）并在下次保存时
     * 以 v2 落盘；空 `grantId` 的授权不可触发、不可消耗（只能来自手工构造的非法数据）。
     *
     * @JvmOverloads：保持 Java 侧 5/6/7/8 参构造器兼容（旧代码只传前 5~7 个参数仍可编译）。
     */
    data class Authorization @JvmOverloads constructor(
        val taskId: String,
        val cardId: String,
        val title: String,
        val due: Long,
        val grantedAt: Long,
        val dismissed: Boolean = false,
        val lastTriggeredAt: Long = 0L,
        val grantId: String = "",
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

    /**
     * 进程内共享的投递状态。**不持久化**：进程崩溃/重启后预占自然清空，
     * 此时 `lastTriggeredAt` 尚未写入的授权可以再次触发（符合"真正展示才消耗"）。
     */
    internal class Pending(
        val grantId: String,
        val taskId: String,
        val cardId: String,
        val reservedAt: Long,
    )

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

        fun authorizations(): List<Authorization> = synchronized(FollowUpRuntime.lock) { store.load() }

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

        /**
         * 用户确认后授权：一任务仅一条，绑定当前角色与任务签名。
         * 每次调用都生成新的唯一 [Authorization.grantId]（UUID，绝不复用）——
         * 撤销后重新授权、或给另一角色授权，旧凭据立即失效。
         */
        fun grant(task: Task, cardId: String, now: Long = clock()): Boolean =
            synchronized(FollowUpRuntime.lock) {
                if (task.id.isBlank() || cardId.isBlank() || task.title.isBlank()) return@synchronized false
                if (task.done || task.note || isSensitive(task.title)) return@synchronized false
                val old = store.load()
                val next = Authorization(
                    taskId = task.id,
                    cardId = cardId,
                    title = task.title.trim(),
                    due = task.due,
                    grantedAt = now,
                    grantId = newGrantId(old),
                )
                val list = old.filterNot { it.taskId == task.id } + next
                store.save(list)
                FollowUpRuntime.prunePending(list)
                true
            }

        fun revoke(taskId: String) {
            synchronized(FollowUpRuntime.lock) {
                val next = store.load().filterNot { it.taskId == taskId }
                store.save(next)
                FollowUpRuntime.prunePending(next)
            }
        }

        fun revokeAll() {
            synchronized(FollowUpRuntime.lock) {
                store.save(emptyList())
                FollowUpRuntime.prunePending(emptyList())
            }
        }

        /** 编辑、延期、完成、删除的统一失效入口。 */
        fun invalidate(taskId: String) {
            synchronized(FollowUpRuntime.lock) {
                if (store.load().any { it.taskId == taskId }) revoke(taskId)
            }
        }

        /**
         * 依据任务列表的变化批量失效：删除 / done / note / title / due 任一变化都移除旧授权。
         * Plans 普通保存路径调用它，保证所有修改入口都不会漏掉失效；
         * 内容完全相同的任务保留原授权（含原 grantId）。
         * 注意：整本计划的「导入 / 回退一次」不走这里，而是走 revokeAll 语义
         * （[FollowUpCoordinator.onBookReplaced]），即便同 id 同内容也不继承授权。
         */
        fun syncWithTasks(tasks: List<Task>) {
            synchronized(FollowUpRuntime.lock) {
                val byId = tasks.associateBy { it.id }
                val current = store.load()
                val next = current.filter { auth ->
                    val t = byId[auth.taskId]
                    t != null && !t.done && !t.note && t.title.trim() == auth.title && t.due == auth.due
                }
                if (next.size != current.size) {
                    store.save(next)
                    FollowUpRuntime.prunePending(next)
                }
            }
        }

        /** 主动问候触发时写共享冷却标记（不消耗任务跟进授权）。 */
        fun onProactiveShown(now: Long = clock()) {
            synchronized(FollowUpRuntime.lock) { store.setLastProactiveAt(now) }
        }

        /**
         * 逐门拦截判定。任何一项不满足都返回 [Decision.Skip] 且不写持久状态。
         * 全部通过才返回一次 [Decision.Trigger]（并**在进程内预占**该授权的 grantId，
         * 直到投递成功消耗 / 失败释放 / 切卡后台释放；其它 Engine 并发 evaluate 会得到
         * [Decision.Skip] `"in_flight"`）。调用方随后必须用 Trigger.auth 的
         * `grantId + taskId + cardId` 凭据调用 [markShown]（成功后消耗），
         * 或调用 [releasePending] 释放预占。
         */
        fun evaluate(tasks: List<Task>, state: State, now: Long = clock()): Decision =
            synchronized(FollowUpRuntime.lock) {
                if (!state.foreground) return@synchronized Decision.Skip("background")
                if (state.activeCardId.isNullOrBlank()) return@synchronized Decision.Skip("no_card")
                if (state.busy) return@synchronized Decision.Skip("busy")
                if (state.speaking) return@synchronized Decision.Skip("speaking")
                if (state.recording) return@synchronized Decision.Skip("recording")
                if (state.focus) return@synchronized Decision.Skip("focus")
                if (state.panel) return@synchronized Decision.Skip("panel")
                if (state.drafting) return@synchronized Decision.Skip("drafting")
                if (state.modelLoading) return@synchronized Decision.Skip("model_loading")
                if (state.switchingCard) return@synchronized Decision.Skip("switching_card")
                if (isQuiet(minuteOfDay(now))) return@synchronized Decision.Skip("quiet")
                val day = dayKey(now)
                if (store.todayCount(day) >= maxPerDay) return@synchronized Decision.Skip("daily_cap")
                val last = store.lastProactiveAt()
                if (last > 0 && now - last < cooldownMs) return@synchronized Decision.Skip("cooldown")
                if (state.sessionId != lastSessionId) {
                    lastSessionId = state.sessionId
                    shownInSession.clear()
                }
                val all = store.load()
                // 清理已失效（被撤销/消耗/替换/删掉）的进程内预占，避免陈旧预占挡路。
                FollowUpRuntime.prunePending(all)
                val auths = all.filter { it.cardId == state.activeCardId }
                // 跨角色授权：只认当前角色的授权，不匹配一律跳过/不触发
                if (auths.isEmpty()) return@synchronized Decision.Skip("card_mismatch")
                // 同一时刻只允许一条主动提醒处于投递中（含同一授权的并发触发）。
                if (FollowUpRuntime.pending.isNotEmpty()) return@synchronized Decision.Skip("in_flight")
                val byId = tasks.associateBy { it.id }
                for (auth in auths) {
                    if (auth.grantId.isBlank()) continue
                    if (auth.dismissed || auth.lastTriggeredAt > 0) continue
                    if (auth.grantedAt > now) continue
                    if (auth.taskId in shownInSession) continue
                    val task = byId[auth.taskId] ?: continue
                    if (task.done || task.note) continue
                    if (task.title.trim() != auth.title || task.due != auth.due) continue
                    if (dayKey(task.due) > day) continue
                    // 预占：投递完成（markShown）或失败释放（releasePending）之前不会被再次触发。
                    FollowUpRuntime.pending[auth.grantId] =
                        Pending(auth.grantId, auth.taskId, auth.cardId, now)
                    return@synchronized Decision.Trigger(auth, "「${auth.title}」还记得吗？要不要现在处理一下？")
                }
                Decision.Skip("no_eligible_task")
            }

        /**
         * 安全消耗（主 API）：必须同时匹配 `grantId + taskId + cardId` 且授权当前有效：
         *  - 存储中存在三元组完全一致的当前授权（旧授权回调找不到新授权 → false）；
         *  - 未 dismissed、`lastTriggeredAt == 0`（重复/迟到回调 → false，幂等，不加计数）；
         *  - `grantedAt <= now`；
         *  - 进程内存在同一三元组的活跃预占（由 [evaluate] 命中时建立；展示失败/取消被
         *    [releasePending] 释放后，迟到的"展示成功"回调也不得消耗授权）；
         *  - 成功时以 [now] 计 [dayKey] 当日次数与共享冷却，并移除进程内预占。
         *
         * 成功才写 `dismissed=true`、`lastTriggeredAt=now`、`todayCount+1`、`lastProactiveAt=now`。
         * 返回 false 时**不修改任何持久状态**（旧回调不会消耗/释放新授权）。
         */
        fun markShown(grantId: String, taskId: String, cardId: String, now: Long = clock()): Boolean =
            synchronized(FollowUpRuntime.lock) {
                consume(grantId, taskId, cardId, state = null, now = now)
            }

        /**
         * 带当前状态复核的安全消耗：在 [markShown] 三元组校验之外，还要求
         * `state.foreground == true` 且 `state.activeCardId == cardId`。
         * 切卡/进后台时返回 false，**释放预占**、授权保留（`dismissed/lastTriggeredAt` 不变），
         * 回到前台/切回原角色后可再次触发（同一 grantId 仍然有效）；返回 false 时不消耗授权。
         */
        fun markShown(
            grantId: String,
            taskId: String,
            cardId: String,
            state: State,
            now: Long = clock(),
        ): Boolean = synchronized(FollowUpRuntime.lock) {
            consume(grantId, taskId, cardId, state = state, now = now)
        }

        private fun consume(
            grantId: String,
            taskId: String,
            cardId: String,
            state: State?,
            now: Long,
        ): Boolean {
            if (grantId.isBlank() || taskId.isBlank() || cardId.isBlank()) return false
            val list = store.load()
            val target = list.firstOrNull {
                it.grantId == grantId && it.taskId == taskId && it.cardId == cardId
            } ?: return false
            // 重复回调/迟到回调：幂等返回 false，不重复计数、不改冷却。
            if (target.dismissed || target.lastTriggeredAt > 0L) return false
            // 没有活跃预占（未 Trigger 过，或投递已被 releasePending/状态不符释放）：
            // 迟到的回调不得消耗授权（授权保留供下次触发）。
            if (!FollowUpRuntime.hasPending(grantId, taskId, cardId)) return false
            if (target.grantedAt > now) {
                // 尚未到生效时间：按"当前不可消费"处理，释放预占供稍后重试。
                FollowUpRuntime.release(grantId, taskId, cardId)
                return false
            }
            if (state != null && (!state.foreground || state.activeCardId != cardId)) {
                // 切卡/后台：不消耗、释放预占，授权保留供下次前台触发。
                FollowUpRuntime.release(grantId, taskId, cardId)
                return false
            }
            store.save(list.map {
                if (it.grantId == grantId) it.copy(dismissed = true, lastTriggeredAt = now) else it
            })
            val day = dayKey(now)
            store.setTodayCount(day, store.todayCount(day) + 1)
            store.setLastProactiveAt(now)
            shownInSession += taskId
            FollowUpRuntime.release(grantId, taskId, cardId)
            return true
        }

        /**
         * 释放一次未完成的投递预占（气泡未上屏 / 朗读前失败 / 投递被取消）。
         * 只有 `grantId + taskId + cardId` 全部匹配当前预占时才释放并返回 true；
         * 旧授权凭据不会影响新授权的预占。不修改持久授权（不消耗）。
         */
        fun releasePending(grantId: String, taskId: String, cardId: String): Boolean =
            synchronized(FollowUpRuntime.lock) {
                FollowUpRuntime.release(grantId, taskId, cardId)
            }

        /**
         * @deprecated 按 taskId 消耗授权**本质不安全**：旧授权的迟到回调会消耗同 taskId 的
         * 新授权（或另一角色的授权）——这正是 RC02 audit Check.java 复现的 P1。
         * 新代码必须使用 `markShown(grantId, taskId, cardId, ...)`。
         *
         * 为兼容旧调用方保留签名：**恒返回 false，不修改任何状态**（安全 no-op）。
         * Check.java 的 `new B authorization consumed by A callback` 因此输出 `false`。
         */
        @Deprecated(
            "按 taskId 消耗授权不安全，旧回调会消耗同 taskId 的新授权；请改用 " +
                "markShown(grantId, taskId, cardId, now) 或带 State 的重载。",
            ReplaceWith("markShown(grantId, taskId, cardId, now)"),
        )
        @Suppress("UNUSED_PARAMETER", "DEPRECATION")
        fun markShown(taskId: String, now: Long = clock()): Boolean = false

        private fun newGrantId(existing: List<Authorization>): String {
            // UUID 随机生成，并兜底排除与现有记录重复（理论碰撞）。
            while (true) {
                val id = UUID.randomUUID().toString()
                if (existing.none { it.grantId == id }) return id
            }
        }
    }

    internal fun parseHHMM(raw: String): Int? {
        val m = Regex("^([01]?\\d|2[0-3]):([0-5]\\d)$").matchEntire(raw.trim()) ?: return null
        val (h, min) = m.destructured
        return h.toInt() * 60 + min.toInt()
    }
}

/**
 * 进程级共享协调器（跨 [FollowUp.Engine] 实例）：
 *  - [lock]：所有 load-modify-save 复合操作（grant/revoke/evaluate/markShown/sync...）的
 *    互斥锁。Engine 每次 `FollowUpCoordinator.engine(ctx)` 都会 new 一个，实例级
 *    `@Synchronized` 无法跨实例互斥，所以必须用这把进程级锁。
 *  - [pending]：投递中预占表，key = grantId；**不持久化**，进程重启即清空。
 */
internal object FollowUpRuntime {
    val lock = Any()

    val pending = HashMap<String, FollowUp.Pending>()

    /** 只保留仍与当前授权列表匹配（未消耗、未删除、同 taskId/cardId）的预占。 */
    fun prunePending(auths: List<FollowUp.Authorization>) {
        if (pending.isEmpty()) return
        val byGrant = auths
            .filter { !it.dismissed && it.lastTriggeredAt <= 0L && it.grantId.isNotBlank() }
            .associateBy { it.grantId }
        val it = pending.entries.iterator()
        while (it.hasNext()) {
            val p = it.next().value
            val a = byGrant[p.grantId]
            if (a == null || a.taskId != p.taskId || a.cardId != p.cardId) it.remove()
        }
    }

    /** 仅当三元组与当前预占完全一致时释放。 */
    fun release(grantId: String, taskId: String, cardId: String): Boolean {
        if (grantId.isBlank() || taskId.isBlank() || cardId.isBlank()) return false
        val p = pending[grantId] ?: return false
        if (p.taskId != taskId || p.cardId != cardId) return false
        pending.remove(grantId)
        return true
    }

    /** 是否存在与三元组完全一致的活跃预占（只读）。 */
    fun hasPending(grantId: String, taskId: String, cardId: String): Boolean {
        if (grantId.isBlank() || taskId.isBlank() || cardId.isBlank()) return false
        val p = pending[grantId] ?: return false
        return p.taskId == taskId && p.cardId == cardId
    }
}

/**
 * v1 记录（没有 grantId）的确定性迁移标识：按内容 + 出现序号做 SHA-256。
 * 同一份 v1 文件任意次读取都得到同一个 id，不会"每次 load 变新"导致已触发授权复活；
 * 下一次保存（v2）会把该 id 落盘。
 */
internal fun legacyGrantId(taskId: String, cardId: String, title: String, due: Long, grantedAt: Long, index: Int): String {
    val md = MessageDigest.getInstance("SHA-256")
    val seed = "$taskId\u0001$cardId\u0001$title\u0001$due\u0001$grantedAt\u0001$index"
    val hex = md.digest(seed.toByteArray(Charsets.UTF_8)).joinToString("") { b -> "%02x".format(b) }
    return "v1-" + hex.substring(0, 32)
}
