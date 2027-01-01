package com.livetts.android.core

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.Instant
import java.time.ZoneId

/**
 * B3 本机私有存储：授权只写 [FollowUp.FILE_NAME]（filesDir，不参与备份/导入导出），
 * 冷却与每日计数写独立 SharedPreferences。与 `Book.encode` / `Facts.encode` 完全隔离。
 */
internal object FollowUpCodec {
    private const val KEY_AUTH = "authorizations"
    private const val KEY_GRANT = "grantId"
    /** v2：每条授权新增不可复用的 `grantId`；v1 文件仍可读取（见 [legacyGrantId]）。 */
    const val VERSION = 2

    fun encode(list: List<FollowUp.Authorization>): String {
        val arr = JSONArray()
        for (a in list) {
            arr.put(JSONObject()
                .put(KEY_GRANT, a.grantId)
                .put("taskId", a.taskId)
                .put("cardId", a.cardId)
                .put("title", a.title)
                .put("due", a.due)
                .put("grantedAt", a.grantedAt)
                .put("dismissed", a.dismissed)
                .put("lastTriggeredAt", a.lastTriggeredAt)
            )
        }
        return JSONObject().put("version", VERSION).put(KEY_AUTH, arr).toString()
    }

    /**
     * 读取 v1 / v2 文件：
     *  - v2：直接使用记录里的 `grantId`（缺失/空串则按 v1 规则派生）；
     *  - v1（无 `grantId`）：按记录内容 + 出现序号确定性派生（`v1-` 前缀，SHA-256），
     *    同一文件任意次 load 得到同一个 id（不会让已触发授权复活），
     *    下一次 save 以 v2 把该 id 落盘。旧数据一条不丢。
     */
    fun decode(raw: String): List<FollowUp.Authorization> {
        val root = JSONObject(raw)
        val arr = root.optJSONArray(KEY_AUTH) ?: return emptyList()
        val out = ArrayList<FollowUp.Authorization>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("taskId")
            val card = o.optString("cardId")
            val title = o.optString("title")
            if (id.isEmpty() || card.isEmpty() || title.isEmpty()) continue
            val due = o.optLong("due", 0L)
            val grantedAt = o.optLong("grantedAt", 0L)
            val stored = o.optString(KEY_GRANT, "").let { if (it == "null") "" else it }
            val grantId = if (stored.isNotBlank()) stored else legacyGrantId(id, card, title, due, grantedAt, i)
            out += FollowUp.Authorization(
                taskId = id,
                cardId = card,
                title = title,
                due = due,
                grantedAt = grantedAt,
                dismissed = o.optBoolean("dismissed", false),
                lastTriggeredAt = o.optLong("lastTriggeredAt", 0L),
                grantId = grantId,
            )
        }
        return out
    }
}

internal class FollowUpStorage(ctx: Context) : FollowUp.Store {
    private val app = ctx.applicationContext
    private val file = File(app.filesDir, FollowUp.FILE_NAME)
    private val prefs = app.getSharedPreferences(FollowUp.PREFS, Context.MODE_PRIVATE)

    @Synchronized
    override fun load(): List<FollowUp.Authorization> {
        val raw = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        return runCatching { FollowUpCodec.decode(raw) }.getOrDefault(emptyList())
    }

    @Synchronized
    override fun save(list: List<FollowUp.Authorization>) {
        val text = FollowUpCodec.encode(list)
        val tmp = File(app.filesDir, FollowUp.FILE_NAME + ".tmp")
        runCatching {
            tmp.writeText(text)
            if (!tmp.renameTo(file)) {
                file.writeText(text)
                tmp.delete()
            }
        }.onFailure {
            tmp.delete()
            Log.w(TAG, "save follow-up authorizations failed", it)
        }
    }

    override fun lastProactiveAt(): Long = prefs.getLong("last_proactive_at", 0L)
    override fun setLastProactiveAt(at: Long) {
        prefs.edit().putLong("last_proactive_at", at).apply()
    }

    override fun todayCount(day: String): Int {
        val storedDay = prefs.getString("count_day", "") ?: ""
        return if (storedDay == day) prefs.getInt("count", 0) else 0
    }

    override fun setTodayCount(day: String, count: Int) {
        prefs.edit().putString("count_day", day).putInt("count", count).apply()
    }

    fun cooldownMinutes(): Int = prefs.getInt("cooldown_min", (FollowUp.DEFAULT_COOLDOWN_MS / 60_000).toInt())
    fun setCooldownMinutes(minutes: Int) {
        prefs.edit().putInt("cooldown_min", minutes.coerceAtLeast(30)).apply()
    }

    private companion object {
        const val TAG = "LivettsFollowUp"
    }
}

/** B3 触发与 UI/后台之间的桥：真实入口是 MainActivity 前台检查 + ConversationController.sayProactive。 */
internal object FollowUpCoordinator {
    private val main = Handler(Looper.getMainLooper())

    /**
     * 内置角色（未导入角色卡时的 HK416）的稳定角色标识：与 [Companion.cardKey] 的
     * `.builtin` 约定一致。跟进授权必须绑定一个非空 cardId，而 [CardStore.activeId]
     * 在内置角色下返回 null（RC03 集成实测：全新安装点「请角色跟进」只提示「请先选择角色」，
     * B3 在内置角色上无法授权）。这里只给「跟进授权」这一条链路补稳定 id，不改
     * [CardStore.activeId] 本身的语义（对话/记忆/人格仍按 null=内置 处理）。
     */
    const val BUILTIN_CARD_ID = FollowUp.BUILTIN_CARD_ID

    /** 当前角色用于跟进授权的稳定 id：导入卡用卡 id，内置角色用 [BUILTIN_CARD_ID]。 */
    fun activeCardKey(ctx: Context): String = FollowUp.cardKey(CardStore.activeId(ctx))

    fun engine(ctx: Context): FollowUp.Engine {
        val store = FollowUpStorage(ctx)
        return FollowUp.Engine(
            store = store,
            clock = { System.currentTimeMillis() },
            minuteOfDay = { LocalDateTime.now().let { it.hour * 60 + it.minute } },
            // ★ 必须用传入的时间戳换算本地日期：忽略时间戳会让「明天到期」的任务
            //   在今天就被判定为到期而提前触发（audit Check.java 复现）。
            dayKey = { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).toLocalDate().toString() },
            cooldownMs = store.cooldownMinutes() * 60_000L,
        )
    }

    fun authorizations(ctx: Context): List<FollowUp.Authorization> =
        engine(ctx).authorizations()

    fun grant(ctx: Context, task: FollowUp.Task, cardId: String): Boolean =
        engine(ctx).grant(task, cardId)

    fun revoke(ctx: Context, taskId: String) = engine(ctx).revoke(taskId)
    fun revokeAll(ctx: Context) = engine(ctx).revokeAll()
    fun invalidate(ctx: Context, taskId: String) = engine(ctx).invalidate(taskId)

    /**
     * 整本计划/笔记被「文件导入」或「回退一次」整体替换时调用（Files.Transfer）。
     * 即使任务 id、标题、到期时间与原来完全相同，也**不继承**任何旧跟进授权；
     * 与 Plans 普通保存的 [syncWithRows]（仅变化的任务失效）刻意区分。
     */
    fun onBookReplaced(ctx: Context) = engine(ctx).revokeAll()

    /** Plans 保存任务列表后调用：编辑/延期/完成/删除后原授权自动失效。 */
    fun syncWithRows(ctx: Context, rows: List<com.livetts.android.space.Item>) {
        val tasks = rows.map {
            FollowUp.Task(id = it.id, title = it.title, due = it.due, done = it.done, note = it.note)
        }
        engine(ctx).syncWithTasks(tasks)
    }

    /** 与主动问候共享冷却：任一主动发声都会推迟下一次跟进至少 30 分钟。 */
    fun onProactiveShown(ctx: Context, cardId: String?) {
        runCatching { engine(ctx).onProactiveShown() }
    }

    /**
     * 前台检查（仅主线程可见时由 MainActivity 每 60 s / 回前台调一次）。
     * 通过全部拦截后才标记已触发并发起气泡提醒；异常绝不打断对话。
     */
    fun check(ctx: Context, state: FollowUp.State, tasks: List<FollowUp.Task>) {
        val appCtx = ctx.applicationContext
        val engine = engine(appCtx)
        when (val decision = engine.evaluate(tasks, state)) {
            is FollowUp.Decision.Trigger -> {
                val auth = decision.auth
                // 只带本次 Trigger 的 grantId/taskId/cardId 凭据；旧回调不再可能按 taskId 误消耗。
                val posted = main.post {
                    // 气泡真正上屏才返回 true；sink 缺失/展示失败 -> 释放预占、不消耗、稍后重试。
                    val shown = ConversationController.sayProactive(
                        appCtx,
                        decision.text,
                        // 日语台词：内置/ja 声线读 jp，jp 为空会跳过朗读（RC03 DS-05 核查 B3 必然无声）。
                        jp = FollowUp.jaLine(decision.auth),
                        source = FollowUp.SOURCE,
                        // 一次性授权只在气泡上屏且朗读结束（或被用户打断）后消耗；
                        // 消耗前按**当前真实状态**复核：切卡/进后台 -> 不消耗、释放预占，
                        // 授权保留供下次前台检查再触发（audit 缺陷 #4/#5）。
                        onDelivered = {
                            val current = FollowUp.State(
                                activeCardId = activeCardKey(appCtx),
                                foreground = ConversationController.proactiveVisible(),
                            )
                            val consumed = engine.markShown(auth.grantId, auth.taskId, auth.cardId, current)
                            if (!consumed) engine.releasePending(auth.grantId, auth.taskId, auth.cardId)
                        },
                        // 朗读异常/结束时已切页或进后台：不消耗，释放预占供下次再试。
                        onAborted = { engine.releasePending(auth.grantId, auth.taskId, auth.cardId) },
                    )
                    if (!shown) engine.releasePending(auth.grantId, auth.taskId, auth.cardId)
                }
                if (!posted) engine.releasePending(auth.grantId, auth.taskId, auth.cardId)
            }
            is FollowUp.Decision.Skip -> Unit
        }
    }
}
