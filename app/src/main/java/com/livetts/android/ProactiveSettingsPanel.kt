package com.livetts.android

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.ConversationController
import com.livetts.android.core.FollowUpCoordinator
import com.livetts.android.core.FollowUpStorage
import com.livetts.android.core.Proactive
import com.livetts.android.core.Companion as Assistant
import org.json.JSONArray
import org.json.JSONObject
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Switch
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.time.LocalDate
import java.time.ZoneId

/**
 * P2 主动关怀：Android 持久化/运行时 + 设置面板。
 *
 * 为什么运行时放在这个文件而不是 core/Proactive.kt：
 *  - `core/Proactive.kt` 必须保持纯 Kotlin（无 android.*），JVM 单测直接跑决策层；
 *  - SharedPreferences 读写、角色记忆（生日）读取、`sayProactive` 投递、与 FollowUp 共享冷却
 *    这些 Android 胶水集中在这里（本任务文件所有权只允许新建 ProactiveSettingsPanel.kt）。
 *
 * 存储：SharedPreferences `proactive_v1`（本机私有，不参与导入导出），键 `config` / `state` 各一段 JSON。
 * 坏 JSON/坏字段逐项回落默认值，不崩、不清空其它字段。
 */
internal object ProactiveCodec {
    private const val VERSION = 1

    fun encodeConfig(c: Proactive.Config): String = JSONObject()
        .put("v", VERSION)
        .put("greetingEnabled", c.greetingEnabled)
        .put("quietStart", c.quietStart)
        .put("quietEnd", c.quietEnd)
        .put("eventEnabled", c.eventEnabled)
        .put("eventIntervalMin", c.eventIntervalMin)
        .put("eventChance", c.eventChance)
        .put("eventFrequency", c.eventFrequency)
        .put("eventMaxPerDay", c.eventMaxPerDay)
        .put("weatherEnabled", c.weatherEnabled)
        .put("llmEnabled", c.llmEnabled)
        .put("weatherTimeoutMs", c.weatherTimeoutMs)
        .put("llmTimeoutMs", c.llmTimeoutMs)
        .put("longAbsenceHours", c.longAbsenceHours)
        .put("sharedCooldownMs", c.sharedCooldownMs)
        .toString()

    fun decodeConfig(raw: String?): Proactive.Config {
        val d = Proactive.Config()
        if (raw.isNullOrBlank()) return d
        val o = try {
            JSONObject(raw)
        } catch (t: Throwable) {
            return d
        }
        val qs = Proactive.normalizeHHMM(o.optString("quietStart", d.quietStart)).ifEmpty { d.quietStart }
        val qe = Proactive.normalizeHHMM(o.optString("quietEnd", d.quietEnd)).ifEmpty { d.quietEnd }
        // 损坏数据（开始==结束，安静时段会失效）：整对回落默认值，不静音也不全关
        val (start, end) = if (qs == qe) d.quietStart to d.quietEnd else qs to qe
        val freq = o.optString("eventFrequency", d.eventFrequency)
        val chance = o.optDouble("eventChance", d.eventChance)
        return Proactive.Config(
            greetingEnabled = o.optBoolean("greetingEnabled", d.greetingEnabled),
            quietStart = start,
            quietEnd = end,
            eventEnabled = o.optBoolean("eventEnabled", d.eventEnabled),
            eventIntervalMin = o.optInt("eventIntervalMin", d.eventIntervalMin).coerceIn(5, 1440),
            eventChance = if (chance.isNaN()) d.eventChance else chance.coerceIn(0.0, 1.0),
            eventFrequency = if (freq == Proactive.FREQ_LOW || freq == Proactive.FREQ_MEDIUM || freq == Proactive.FREQ_HIGH) freq else d.eventFrequency,
            eventMaxPerDay = o.optInt("eventMaxPerDay", d.eventMaxPerDay).coerceIn(1, 20),
            weatherEnabled = o.optBoolean("weatherEnabled", d.weatherEnabled),
            llmEnabled = o.optBoolean("llmEnabled", d.llmEnabled),
            weatherTimeoutMs = o.optInt("weatherTimeoutMs", d.weatherTimeoutMs).coerceIn(100, 10000),
            llmTimeoutMs = o.optInt("llmTimeoutMs", d.llmTimeoutMs).coerceIn(200, 15000),
            longAbsenceHours = o.optInt("longAbsenceHours", d.longAbsenceHours).coerceIn(0, 24 * 365),
            sharedCooldownMs = o.optLong("sharedCooldownMs", d.sharedCooldownMs).coerceIn(0L, 24L * 3_600_000L),
        )
    }

    fun encodeState(s: Proactive.State): String {
        val g = JSONObject()
        for ((k, v) in s.greeted) g.put(k, v)
        val recent = JSONArray()
        for (id in s.recentEvents) recent.put(id)
        return JSONObject()
            .put("v", VERSION)
            .put("greeted", g)
            .put("lastEventAt", s.lastEventAt)
            .put("eventDay", s.eventDay)
            .put("eventCount", s.eventCount)
            .put("recentEvents", recent)
            .put("lastInteractionAt", s.lastInteractionAt)
            .put("specialDayShown", s.specialDayShown)
            .put("absenceShownDay", s.absenceShownDay)
            .toString()
    }

    fun decodeState(raw: String?): Proactive.State {
        val d = Proactive.State()
        if (raw.isNullOrBlank()) return d
        val o = try {
            JSONObject(raw)
        } catch (t: Throwable) {
            return d
        }
        val greeted = LinkedHashMap<String, Long>()
        o.optJSONObject("greeted")?.let { g ->
            val keys = g.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val v = g.optLong(k, 0L)
                // 只收合法去重 key（"YYYY-MM-DD|slot"，长度>=10），坏 key 丢弃不影响其它记录
                if (k.length >= 10 && v > 0L) greeted[k] = v
            }
        }
        val recent = ArrayList<String>()
        o.optJSONArray("recentEvents")?.let { a ->
            for (i in 0 until a.length()) {
                val id = a.optString(i, "")
                if (id.isNotEmpty()) recent += id
            }
        }
        return Proactive.State(
            greeted = greeted,
            lastEventAt = o.optLong("lastEventAt", 0L).coerceAtLeast(0L),
            eventDay = o.optString("eventDay", ""),
            eventCount = o.optInt("eventCount", 0).coerceAtLeast(0),
            recentEvents = recent.takeLast(5),
            lastInteractionAt = o.optLong("lastInteractionAt", 0L).coerceAtLeast(0L),
            specialDayShown = o.optString("specialDayShown", ""),
            absenceShownDay = o.optString("absenceShownDay", ""),
        )
    }
}

/** SharedPreferences 版 [Proactive.Store]（`proactive_v1`，本机私有）。 */
internal class ProactivePrefsStore(ctx: Context) : Proactive.Store {
    private val app = ctx.applicationContext
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    override fun load(): Proactive.Snapshot {
        val cfgRaw = runCatching { prefs.getString(KEY_CONFIG, null) }.getOrNull()
        val stRaw = runCatching { prefs.getString(KEY_STATE, null) }.getOrNull()
        val cfg = runCatching { ProactiveCodec.decodeConfig(cfgRaw) }.getOrNull() ?: Proactive.Config()
        val st = runCatching { ProactiveCodec.decodeState(stRaw) }.getOrNull() ?: Proactive.State()
        return Proactive.Snapshot(cfg, st)
    }

    @Synchronized
    override fun save(snapshot: Proactive.Snapshot) {
        runCatching {
            prefs.edit()
                .putString(KEY_CONFIG, ProactiveCodec.encodeConfig(snapshot.config))
                .putString(KEY_STATE, ProactiveCodec.encodeState(snapshot.state))
                // 同步落盘：状态是去重/冷却依据，丢一次会重复打扰
                .commit()
        }
    }

    companion object {
        const val PREFS = "proactive_v1"
        const val KEY_CONFIG = "config"
        const val KEY_STATE = "state"
        /** 自动探测互动用的游标（当前角色日记今日对话次数），不属于 Proactive.State */
        const val KEY_DIARY_DAY = "diary_day"
        const val KEY_DIARY_COUNT = "diary_count"
    }
}

/**
 * 主动关怀运行时（Android 胶水）：
 *  - [check] 由 MainActivity 的 60s 前台循环调用（建议在 IO 线程，与 FollowUpCoordinator.check 同处）；
 *  - 命中后主线程 `ConversationController.sayProactive` 上屏+朗读（source =「主动关怀」），
 *    上屏成功再 `FollowUpCoordinator.onProactiveShown` 写共享冷却（与 B3 跟进共用 30 分钟）；
 *  - 任何异常都吞掉，绝不打断对话。
 */
internal object ProactiveRuntime {
    private const val TAG = "Proactive"
    private const val SOURCE_BUBBLE = "主动关怀"
    private val main = Handler(Looper.getMainLooper())

    fun engine(ctx: Context): Proactive.Engine {
        val app = ctx.applicationContext
        return Proactive.Engine(
            store = ProactivePrefsStore(app),
            clock = { System.currentTimeMillis() },
            rng = { Math.random() },
            zone = { ZoneId.systemDefault() },
            specialDays = { date -> specialDaysFor(app, date) },
            sharedLastProactiveAt = {
                runCatching { FollowUpStorage(app).lastProactiveAt() }.getOrDefault(0L)
            },
        )
    }

    fun config(ctx: Context): Proactive.Config = engine(ctx).config()
    fun state(ctx: Context): Proactive.State = engine(ctx).state()

    fun setGreetingEnabled(ctx: Context, on: Boolean) = engine(ctx).setGreetingEnabled(on)
    fun setEventEnabled(ctx: Context, on: Boolean) = engine(ctx).setEventEnabled(on)
    fun setQuietHours(ctx: Context, start: String, end: String): String = engine(ctx).setQuietHours(start, end)
    fun setEventFrequency(ctx: Context, level: String): Boolean = engine(ctx).setEventFrequency(level)
    fun setLongAbsenceHours(ctx: Context, hours: Int) = engine(ctx).setLongAbsenceHours(hours)
    fun clearTodayGreetings(ctx: Context) = engine(ctx).clearTodayGreetings()
    fun greetedTodayCount(ctx: Context): Int = engine(ctx).greetedTodayCount()

    /** 记录一次用户互动（久未互动计时起点）。宿主可在发送消息处调用；[check] 也会自动探测。 */
    fun noteInteraction(ctx: Context, now: Long = System.currentTimeMillis()) {
        runCatching { engine(ctx).noteInteraction(now) }
    }

    /** 当前角色记忆里 kind=birthday 的生日（公历月日）；读不到/解析失败返回空，不抛。 */
    private fun birthdayDays(ctx: Context, date: LocalDate): List<Proactive.SpecialDay> {
        return try {
            val id = CardStore.activeId(ctx)
            val facts = Assistant.facts(ctx, id)
            val out = ArrayList<Proactive.SpecialDay>()
            for (f in facts) {
                if (f.kind != "birthday") continue
                val md = Proactive.parseBirthday(f.text) ?: continue
                if (md.first == date.monthValue && md.second == date.dayOfMonth) {
                    Proactive.birthdayDay(md.first, md.second)?.let { out += it }
                    break
                }
            }
            out
        } catch (t: Throwable) {
            emptyList()
        }
    }

    private fun specialDaysFor(ctx: Context, date: LocalDate): List<Proactive.SpecialDay> =
        Proactive.defaultSpecialDays(date) + birthdayDays(ctx, date)

    /**
     * 自动探测用户互动：当前角色日记今日对话次数比上次记录多（或换了一天且 >0）→ noteInteraction。
     * `Assistant.diary(ctx, id)` 空 input 是只读、不写盘。日记格式变化/读取失败只会让探测失效（返回），
     * 不影响主动关怀其它逻辑；显式调用 [noteInteraction] 仍然有效。
     */
    private fun autoDetectInteraction(ctx: Context, now: Long) {
        try {
            val id = CardStore.activeId(ctx)
            val lines = Assistant.diary(ctx, id)
            val first = lines.firstOrNull() ?: return
            val day = first.take(10)
            if (day.length != 10 || day[4] != '-' || day[7] != '-') return
            val afterDot = first.substringAfter("·", "").trim()
            val count = Regex("^(\\d+)").find(afterDot)?.groupValues?.get(1)?.toIntOrNull() ?: return
            val prefs = ctx.applicationContext.getSharedPreferences(ProactivePrefsStore.PREFS, Context.MODE_PRIVATE)
            val lastDay = prefs.getString(ProactivePrefsStore.KEY_DIARY_DAY, "") ?: ""
            val lastCount = prefs.getInt(ProactivePrefsStore.KEY_DIARY_COUNT, 0)
            if (day == lastDay && count == lastCount) return
            if (day != lastDay || count > lastCount) {
                if (count > 0) engine(ctx).noteInteraction(now)
            }
            prefs.edit()
                .putString(ProactivePrefsStore.KEY_DIARY_DAY, day)
                .putInt(ProactivePrefsStore.KEY_DIARY_COUNT, count)
                .apply()
        } catch (t: Throwable) {
            Log.w(TAG, "autoDetectInteraction skipped", t)
        }
    }

    /**
     * 前台 tick（MainActivity 60s 循环里调用，建议在 IO 线程）：
     *  1) 自动探测互动（久未互动计时）；
     *  2) 任一"不能插话"门为真直接返回 false；
     *  3) engine.tick → 命中后主线程 sayProactive 上屏+朗读；上屏成功 → FollowUpCoordinator.onProactiveShown。
     *
     * @return true = 已产出一条并投递到主线程（是否真正上屏由 sayProactive 决定，仅用于日志）
     */
    fun check(
        ctx: Context,
        input: Proactive.Input,
        lang: String = "zh",
        cardId: String? = null,
        trigger: String = Proactive.TRIGGER_TIMER,
        now: Long = System.currentTimeMillis(),
    ): Boolean {
        val app = ctx.applicationContext
        return try {
            autoDetectInteraction(app, now)
            if (!input.canSpeak) return false
            val u = engine(app).tick(trigger, input, now, Proactive.WEATHER_UNKNOWN, lang) ?: return false
            val posted = main.post {
                val shown = try {
                    ConversationController.sayProactive(
                        app,
                        zh = u.textZh,
                        jp = u.textJa,
                        source = SOURCE_BUBBLE,
                    )
                } catch (t: Throwable) {
                    Log.w(TAG, "sayProactive failed", t)
                    false
                }
                if (shown) {
                    runCatching { FollowUpCoordinator.onProactiveShown(app, cardId) }
                }
                Log.i(TAG, "proactive kind=${u.kind} slot=${u.slot} source=${u.source} shown=$shown")
            }
            posted
        } catch (t: Throwable) {
            Log.w(TAG, "proactive check failed", t)
            false
        }
    }
}

/**
 * 主动关怀设置面板（P2）：开关、安静时段、频率（冷却/概率/上限）、久未互动阈值、今日问候计数/重置。
 *
 * 接入：`SettingsScreen.kt` 设置页 `CompanionPanel()` 之后插入一行 `ProactiveSettingsPanel()`
 * （面板自带 `SmallTitle("主动关怀")`，放在「提醒」分组前）。不提供 Scaffold/顶栏，直接嵌在设置页 Column 里。
 *
 * 视觉：MiuixTheme 颜色（onSurface / onSurfaceVariantSummary / primary / error），长文本自动换行、
 * 不用 maxLines=1；按钮行用 FlowRow，窄屏/大字号自动换行不溢出。
 * 诚实标注：天气感知 / 云端 LLM 润色在 Android 当前版本未接入（只用本地模板），因此不提供这两个开关，
 * 只保留配置字段（默认值与鸿蒙一致）并在脚注说明。
 */
@Composable
internal fun ProactiveSettingsPanel() {
    val ctx = LocalContext.current
    val colors = MiuixTheme.colorScheme
    var cfg by remember { mutableStateOf(ProactiveRuntime.config(ctx)) }
    var todayCount by remember { mutableIntStateOf(ProactiveRuntime.greetedTodayCount(ctx)) }
    var note by remember { mutableStateOf<String?>(null) }
    var quietStartDraft by remember { mutableStateOf(cfg.quietStart) }
    var quietEndDraft by remember { mutableStateOf(cfg.quietEnd) }

    fun refresh() {
        cfg = ProactiveRuntime.config(ctx)
        todayCount = ProactiveRuntime.greetedTodayCount(ctx)
    }

    SmallTitle("主动关怀")
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "她会主动开口，但不会打扰",
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                text = "在 App 打开时，按时间（早 / 午 / 晚 / 深夜）主动说一句问候；偶尔冒出一句随机小事件，" +
                    "节日、生日和很久没聊时也会来打个招呼。同一时段每天最多一次，安静时段不开口；" +
                    "所有记录只存在本机。",
                fontSize = 12.sp,
                color = colors.onSurfaceVariantSummary,
            )
            HorizontalDivider()

            // ---- 主动问候 ----
            BasicComponent(
                title = "主动问候 · " + if (cfg.greetingEnabled) "已开启" else "已关闭",
                summary = "冷启 / 回前台 / 每 60 秒检查时触发；同一时段（早 / 午 / 晚 / 深夜）每天最多 1 次。",
                endActions = {
                    Switch(
                        checked = cfg.greetingEnabled,
                        onCheckedChange = { on ->
                            ProactiveRuntime.setGreetingEnabled(ctx, on)
                            refresh()
                            note = if (on) "主动问候已开启：冷启 / 回前台 / 前台定时时检查（同一时段每天最多一次）。"
                            else "主动问候已关闭。"
                        },
                    )
                },
            )
            HorizontalDivider()

            // ---- 随机小事件 ----
            BasicComponent(
                title = "随机小事件 · " + if (cfg.eventEnabled) "已开启" else "已关闭",
                summary = "偶尔冒出一句关心（喝水 / 休息 / 天气…）；" + Proactive.frequencyLabel(cfg.eventFrequency),
                endActions = {
                    Switch(
                        checked = cfg.eventEnabled,
                        onCheckedChange = { on ->
                            ProactiveRuntime.setEventEnabled(ctx, on)
                            refresh()
                            note = if (on) "随机小事件已开启（默认低频率，只在 App 前台）。" else "随机小事件已关闭（节日/生日/久未互动也一并关闭）。"
                        },
                    )
                },
            )
            Text(
                text = "频率（冷却间隔 / 每次机会 / 每日上限）",
                fontSize = 12.sp,
                color = colors.onSurfaceVariantSummary,
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                listOf(
                    Proactive.FREQ_LOW to "低（默认）",
                    Proactive.FREQ_MEDIUM to "中",
                    Proactive.FREQ_HIGH to "高",
                ).forEach { (level, label) ->
                    val selected = cfg.eventFrequency == level
                    TextButton(
                        text = if (selected) "✓$label" else label,
                        onClick = {
                            if (ProactiveRuntime.setEventFrequency(ctx, level)) {
                                refresh()
                                note = "随机事件频率：" + Proactive.frequencyLabel(level)
                            } else {
                                note = "未知的频率档位，未修改。"
                            }
                        },
                        minWidth = 0.dp,
                        minHeight = 40.dp,
                        colors = if (selected) {
                            ButtonDefaults.textButtonColors(color = colors.primary, textColor = colors.onPrimary)
                        } else {
                            ButtonDefaults.textButtonColors(
                                color = colors.secondaryContainerVariant,
                                textColor = colors.onSecondaryVariant,
                            )
                        },
                        insideMargin = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            HorizontalDivider()

            // ---- 久未互动（Android 扩展事件） ----
            BasicComponent(
                title = "久未互动 · " + if (cfg.longAbsenceHours > 0) "超过 ${cfg.longAbsenceHours} 小时" else "已关闭",
                summary = "很久没聊天时，她会在前台主动来一句（每天最多一次，计入事件每日上限）。",
                endActions = {
                    Switch(
                        checked = cfg.longAbsenceHours > 0,
                        onCheckedChange = { on ->
                            ProactiveRuntime.setLongAbsenceHours(ctx, if (on) 72 else 0)
                            refresh()
                            note = if (on) "久未互动提醒已开启（默认 72 小时）。" else "久未互动提醒已关闭。"
                        },
                    )
                },
            )
            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                listOf(24 to "1 天", 72 to "3 天", 168 to "7 天", 0 to "关闭").forEach { (hours, label) ->
                    val selected = cfg.longAbsenceHours == hours
                    TextButton(
                        text = if (selected) "✓$label" else label,
                        onClick = {
                            ProactiveRuntime.setLongAbsenceHours(ctx, hours)
                            refresh()
                            note = if (hours == 0) "久未互动提醒已关闭。" else "久未互动阈值：超过 ${hours} 小时没聊时提醒。"
                        },
                        minWidth = 0.dp,
                        minHeight = 40.dp,
                        colors = if (selected) {
                            ButtonDefaults.textButtonColors(color = colors.primary, textColor = colors.onPrimary)
                        } else {
                            ButtonDefaults.textButtonColors(
                                color = colors.secondaryContainerVariant,
                                textColor = colors.onSecondaryVariant,
                            )
                        },
                        insideMargin = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    )
                }
            }
            HorizontalDivider()

            // ---- 安静时段 ----
            Text(
                text = "安静时段（含开始、不含结束；支持跨午夜，例如 23:30 – 07:30）",
                fontSize = 12.sp,
                color = colors.onSurfaceVariantSummary,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                QuietField("开始 HH:MM", quietStartDraft, Modifier.weight(1f)) { quietStartDraft = it }
                QuietField("结束 HH:MM", quietEndDraft, Modifier.weight(1f)) { quietEndDraft = it }
            }
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                TextButton(
                    text = "保存安静时段",
                    onClick = {
                        val err = ProactiveRuntime.setQuietHours(ctx, quietStartDraft, quietEndDraft)
                        if (err.isEmpty()) {
                            refresh()
                            quietStartDraft = cfg.quietStart
                            quietEndDraft = cfg.quietEnd
                            note = "安静时段已保存：${cfg.quietStart} – ${cfg.quietEnd}（含起点、不含终点；跨午夜有效）。"
                        } else {
                            note = err
                        }
                    },
                    minWidth = 0.dp,
                    minHeight = 40.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                )
                Text(
                    text = "当前 ${cfg.quietStart} – ${cfg.quietEnd}",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            HorizontalDivider()

            // ---- 今日状态 ----
            Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Text(
                    text = "今日已问候 $todayCount 个时段",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    text = "重置今日问候记录",
                    onClick = {
                        ProactiveRuntime.clearTodayGreetings(ctx)
                        refresh()
                        note = "已清除今天的问候记录：下次触发时会重新问候。"
                    },
                    minWidth = 0.dp,
                    minHeight = 40.dp,
                    insideMargin = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                )
            }

            note?.let {
                Text(text = it, fontSize = 12.sp, color = colors.primary)
            }
            Text(
                text = "与任务跟进共享 30 分钟冷却（任一主动发声都会推迟下一次）。数据只存本机，不随导入导出迁移。" +
                    "天气感知与云端润色当前版本未接入，只用本地模板。",
                fontSize = 11.sp,
                color = colors.onSurfaceVariantSummary,
            )
        }
    }
}

@Composable
private fun QuietField(label: String, value: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    val c = MiuixTheme.colorScheme
    OutlinedTextField(
        value = value,
        onValueChange = { onChange(it.take(5)) },
        modifier = modifier,
        label = { Text(label, fontSize = 13.sp) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = c.onSurface,
            unfocusedTextColor = c.onSurface,
            focusedBorderColor = c.primary,
            unfocusedBorderColor = c.onSurfaceVariantSummary,
            cursorColor = c.primary,
            focusedLabelColor = c.primary,
            unfocusedLabelColor = c.onSurfaceSecondary,
        ),
    )
}
