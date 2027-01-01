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

    fun encode(list: List<FollowUp.Authorization>): String {
        val arr = JSONArray()
        for (a in list) {
            arr.put(JSONObject()
                .put("taskId", a.taskId)
                .put("cardId", a.cardId)
                .put("title", a.title)
                .put("due", a.due)
                .put("grantedAt", a.grantedAt)
                .put("dismissed", a.dismissed)
                .put("lastTriggeredAt", a.lastTriggeredAt)
            )
        }
        return JSONObject().put("version", 1).put(KEY_AUTH, arr).toString()
    }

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
            out += FollowUp.Authorization(
                taskId = id,
                cardId = card,
                title = title,
                due = o.optLong("due", 0L),
                grantedAt = o.optLong("grantedAt", 0L),
                dismissed = o.optBoolean("dismissed", false),
                lastTriggeredAt = o.optLong("lastTriggeredAt", 0L),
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
        val engine = engine(ctx)
        when (val decision = engine.evaluate(tasks, state)) {
            is FollowUp.Decision.Trigger -> {
                main.post {
                    ConversationController.sayProactive(
                        ctx.applicationContext,
                        decision.text,
                        source = FollowUp.SOURCE,
                        // 一次性授权在提醒真正上屏并朗读完成后才消耗；未上屏则保留，
                        // 下次前台检查再试（audit 缺陷 #5）。
                        onDelivered = { engine.markShown(decision.auth.taskId) },
                    )
                }
            }
            is FollowUp.Decision.Skip -> Unit
        }
    }
}
