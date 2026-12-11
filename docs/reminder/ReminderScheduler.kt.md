# ReminderScheduler 骨架代码（Kotlin）

> 本文件**不是**可编译的源码文件，只是一个装着源码的 markdown（后缀 `.md`，避免被 Gradle 误编译）。
> 落地时按每节标题给出的路径拆成 `.kt` 文件，放在 `app/src/main/java/com/livetts/android/reminder/`。
>
> 设计依据：`ANDROID_DESIGN.md`（下称 DESIGN）、`SPEC.md`。
> 本文里所有"为什么"都指向 DESIGN 的章节号，代码注释只写**这一行不能改的原因**。
>
> **v2 变更（2026-12-11，lead 拍板后）**：`ReminderSlot` 增加 `alarmClockMode` / `lastFireAt` /
> `lastFireResult`（`firedAt` 改名并兼容旧键）；调度改成按 `effectiveAlarmClockMode` 分支
> （问候类恒不勾，决策 ②）；`rescheduleAll()` 增加"错过"判定且必须在覆盖前做（铁律 7）；
> `scheduleOneShot()` 增加 7 天上限校验（决策 ①）；新增 `ExactAlarmPermission`（双路径）与
> `ReminderCapability`（能力门，DESIGN §3.3 / §3.4 / §3.6）。

## 0. 先决条件（由 A1 决定的部分）

| 项 | 值 | 说明 |
|---|---|---|
| 包名 | `com.livetts.android` | 代码里**不出现**包名字符串：一律用 `Intent(context, X::class.java)` 与 `FLAG_NO_CREATE` 探测，天然免疫包名变更 |
| `minSdk` | **26** | 低于 26 需要 `NotificationChannel` 的兼容分支与 `java.time` desugaring，本骨架两者都不做 |
| `compileSdk` | **36**（A1 已定，见 `app/build.gradle.kts`） | 代码里用 `Build.VERSION.SDK_INT >= 34` 的数字判断，不依赖 `UPSIDE_DOWN_CAKE` 常量是否存在；compileSdk 36 时 `Build.VERSION_CODES.S` 等常量都可用 |
| `targetSdk` | **36**（A1 已定） | 落在 DESIGN §3.2 的"34+"行。当前声明 `USE_EXACT_ALARM` 所以精确闹钟安装即授予；一旦按 §3.4 切到 `SCHEDULE_EXACT_ALARM`，新装默认拒绝、必须走引导。`POST_NOTIFICATIONS` 无论哪条路径都必须运行时申请；FSI 默认受限 |
| 依赖 | Android 内置 `org.json` | 不引 Gson/Moshi/第三方库 |
| Activity | `MainActivity`（A1 建） | 只在 `ReminderConfig` 里注入一次，其余代码不引用 |

标了 `[A1]` 的注释 = 需要等 A1 的工程结构定稿后才能确定的值。

---

## 1. 文件：`ReminderConfig.kt`

提醒模块与 App 其余部分的**唯一接缝**。所有对"App 结构"的依赖都收在这一个 object 里，
这样 A1 挪目录、改包名、换 Activity 时只改注入点。

```kotlin
package com.livetts.android.reminder

/**
 * 提醒模块的配置注入点。
 *
 * 为什么集中在这里：骨架要能先于工程结构存在。所有"A1 才知道"的东西
 * （图标资源 id、MainActivity、人格引擎回调）都从这里注入，
 * 于是本模块其余文件没有一处硬编码 App 结构 —— 换包名/换 Activity 时只改注入点。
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
     * 点通知要打开的 Activity，由 Application 注入 `MainActivity::class.java`。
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
```

---

## 2. 文件：`ReminderSlot.kt`

数据模型 + JSON 序列化。字段语义见 SPEC §2，扩展字段见 SPEC §8.5。

```kotlin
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
 * 用户意图单独存在 `desired` 里 —— 这是 Android 侧唯一允许的语义扩展，
 * 否则一次注册失败就把用户的设置弄丢了（SPEC §2、§8.5）。
 */
data class ReminderSlot(
    val id: Int,                 // 0/1/2，用于 requestCode 与通知 id
    val key: String,             // "morning"/"evening"/"custom"，JSON 键名
    val label: String,           // 界面标题
    val hint: String,            // 副标题
    var enabled: Boolean,        // 系统里现在有没有（= 开关的真实值）
    var hour: Int,
    var minute: Int,
    var content: String,         // `日本語|||中国語`
    var desired: Boolean = enabled,   // 用户意图
    var registered: Boolean = false,  // 我们上一次是否成功注册
    var nextTriggerAt: Long = 0L,     // 下次触发 epoch 毫秒（0 = 没有）
    /**
     * 「闹钟模式」：true 时该槽位用 setAlarmClock（准点、状态栏闹钟图标、可打断勿扰）。
     *
     * 产品规则（lead 决策 ②，已定）：问候类（morning/evening）**恒为 false**，
     * 只有 custom 可以由用户勾选，默认 false。
     * 即使有人手改 json 把 morning 改成 true，[ReminderScheduler.schedule] 也必须忽略 ——
     * 问候和闹钟是不同的产品语义，不能用同一种调度策略硬套。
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
     */
    var lastFireResult: String = "",
    var lastError: String = ""        // 上次失败的 code + 原始 message（横幅用）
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
     * 一次性提醒用 2000+ 段，别来抢这三个号（DESIGN §4.4）。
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
         * 因此界面判"已生效"必须看 `desired && registered`（DESIGN §8.5），不能只看 enabled。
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
            if (!raw.has("lastFireAt") && raw.has("firedAt")) dst.lastFireAt = raw.optLong("firedAt", 0L)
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
```

---

## 3. 文件：`ReminderStore.kt`

`reminders.json` 的读写。比鸿蒙版多一件事：**原子写**（临时文件 + fsync + rename），
直接消掉"写一半断电导致 JSON 坏掉"这个失败模式。

```kotlin
package com.livetts.android.reminder

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream

/** 读取结果：slots 一定可用（坏文件退回默认值），error 说明发生了什么 */
data class LoadResult(
    val slots: List<ReminderSlot>,
    val error: String?,
    /** true = 本次读到的文件缺少 Android 扩展键，已按"来自鸿蒙版"处理（SPEC §7.3） */
    val migrated: Boolean
)

object ReminderStore {

    private const val FILE_NAME = "reminders.json"

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /**
     * 读配置。三种「不理想」的状态必须能区分，因为用户下一步动作不同：
     *  - 文件不存在  -> 第一次装 / 还没设过，用默认值，**不算错**
     *  - 文件读不出  -> 沙箱异常，error 里说明
     *  - JSON 坏了   -> 手改过或写一半断电，error 里说明，仍退回默认值让页面可用
     */
    fun load(context: Context): LoadResult {
        val slots = ReminderSlot.defaults().toMutableList()
        val f = file(context)
        if (!f.exists()) return LoadResult(slots, null, false)

        val text = try {
            f.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            return LoadResult(slots, "读 $FILE_NAME 失败：${t.message}（已改用默认值）", false)
        }

        val root = try {
            JSONObject(text.trim())
        } catch (t: Throwable) {
            return LoadResult(slots, "$FILE_NAME 不是合法 JSON（已改用默认值）", false)
        }

        var migrated = false
        for (slot in slots) {
            val raw = root.optJSONObject(slot.key)
            if (raw != null && !raw.has("desired")) migrated = true
            ReminderSlot.merge(slot, raw)
        }
        return LoadResult(slots, null, migrated)
    }

    /** 写配置。返回 null = 成功；否则是人话错误 */
    fun save(context: Context, slots: List<ReminderSlot>): String? {
        val root = JSONObject()
        for (s in slots) root.put(s.key, ReminderSlot.toJson(s))

        val target = file(context)
        val tmp = File(target.parentFile, "$FILE_NAME.tmp")
        return try {
            // 先写临时文件并 sync，再 rename 覆盖：断电最坏是丢这一次修改，
            // 不会留下半个 JSON 把整张表打坏（鸿蒙侧直接 TRUNC 写在这一点上是劣于本方案）
            FileOutputStream(tmp).use { out ->
                out.write(root.toString().toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(target)) {
                tmp.delete()
                return "写 $FILE_NAME 失败：无法替换旧文件（重启后会丢掉这次的设置）"
            }
            null
        } catch (t: Throwable) {
            tmp.delete()
            "写 $FILE_NAME 失败：${t.message}（重启后会丢掉这次的设置）"
        }
    }
}
```

---

## 4. 文件：`ReminderScheduler.kt`

核心。`nextTriggerAt()` 是纯函数（可单测），`schedule()` 就地写回 slot 的注册状态
（调用方负责落盘）。

```kotlin
package com.livetts.android.reminder

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import java.time.Instant
import java.time.ZoneId

/** 一次注册的结果。Failed 带 code 是为了让界面能分支出不同话术（DESIGN §8.7） */
sealed class ScheduleResult {
    data class Ok(val triggerAt: Long) : ScheduleResult()
    data class Failed(val code: String, val message: String) : ScheduleResult()
}

/** 一次"和系统对账"的结果（对应鸿蒙的 ReconcileResult） */
data class ReconcileResult(
    val alive: Int,        // 系统侧本来就在的条数
    val repaired: Int,     // 本次重新注册的条数
    val failed: Int,       // 失败的条数
    val missed: Int,       // 本次检测到"错过"的条数（只记账，不补发，铁律 7）
    val firstError: String?
)

object ReminderScheduler {

    // ---- 身份常量：改这里等于换一套闹钟，老条目会变成孤儿 ----
    const val ACTION_FIRE = "com.livetts.android.action.REMINDER_FIRE"
    const val ACTION_FIRE_ONESHOT = "com.livetts.android.action.REMINDER_FIRE_ONESHOT"
    const val EXTRA_SLOT_KEY = "livetts.slot_key"
    const val EXTRA_TITLE = "livetts.title"
    const val EXTRA_TEXT = "livetts.text"

    private const val REQUEST_BASE_SLOT = 1000     // 槽位：1000 + id
    private const val REQUEST_BASE_ONESHOT = 2000  // 一次性：2000 + seq
    private const val REQUEST_BASE_OPEN = 3000     // 点通知打开 App

    // ---- lastFireResult 的取值（只这四个，SPEC §8.5） ----
    const val FIRE_FIRED = "fired"
    const val FIRE_NOTIFY_FAILED = "notify_failed"
    const val FIRE_MISSED = "missed"

    // ---- 错误码（我们自定义；Android 本身没有可对用户展示的业务错误码） ----
    const val E_NO_EXACT_PERM = "E_NO_EXACT_PERM"
    const val E_SECURITY = "E_SECURITY"
    const val E_TOO_FAR = "E_TOO_FAR"
    const val E_TOO_SOON = "E_TOO_SOON"
    const val E_UNKNOWN = "E_UNKNOWN"

    fun requestCodeOf(slot: ReminderSlot): Int = REQUEST_BASE_SLOT + slot.id

    /** 一次性提醒的 requestCode。取模是防止序号无限增长后溢出；撞号会覆盖上一条（可接受） */
    fun requestCodeForOneShot(seq: Int): Int = REQUEST_BASE_ONESHOT + (seq % 1000)

    /**
     * 闹钟的"身份证"。
     *
     * PendingIntent 的比较用的是 Intent.filterEquals（action/data/type/class/categories）
     * + requestCode，**不比较 extras**。所以：
     *  - 显式组件（不用隐式 action 广播，Android 8+ 后台隐式广播受限）
     *  - action 与 requestCode 三者一起决定身份，不能重复
     */
    fun fireIntent(context: Context, slot: ReminderSlot): Intent =
        Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE
            // 只放 key：内容在触发时重新从 json 读，保证是用户最后确认的那句（DESIGN §8.6）
            putExtra(EXTRA_SLOT_KEY, slot.key)
        }

    /** 创建/更新闹钟用的 PendingIntent */
    fun firePendingIntent(context: Context, slot: ReminderSlot): PendingIntent =
        PendingIntent.getBroadcast(
            context,
            requestCodeOf(slot),
            fireIntent(context, slot),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * 探测：系统里还有没有这个 PendingIntent。
     *
     * FLAG_NO_CREATE 的语义是"不存在就返回 null，绝不创建" —— 这正是我们要的只读探测。
     * API 31+ 要求所有 PendingIntent 调用都显式给可变性 flag，组合 NO_CREATE 时同样要带
     * FLAG_IMMUTABLE，漏了会抛异常。
     */
    fun probe(context: Context, slot: ReminderSlot): PendingIntent? =
        PendingIntent.getBroadcast(
            context,
            requestCodeOf(slot),
            fireIntent(context, slot),
            PendingIntent.FLAG_NO_CREATE or PendingIntent.FLAG_IMMUTABLE
        )

    /**
     * 精确闹钟权限是否可用。
     *
     * Android 12(31) 起才有这个权限概念；14(34) 起 targetSdk>=33 的新装应用**默认拒绝**
     * （DESIGN §3.2）。所以这个判断必须每次真调，不能缓存 —— 用户随时能在设置里改。
     */
    fun canScheduleExact(context: Context): Boolean {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return false
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) am.canScheduleExactAlarms() else true
    }

    /**
     * 算出"下一次该响的时刻"（epoch 毫秒）。纯函数，可直接单测（DESIGN §6.2 有 12 条用例）。
     *
     * 关键点：
     *  1. 用 LocalDate.atTime().atZone() 而不是 Calendar.set(HOUR_OF_DAY) —— atZone 按
     *     **目标日期当天**的时区规则解析，夏令时切换日才是对的；
     *  2. 只顺延一天，不用 while：今天的候选不在将来 ⇒ 明天的同一本地时间必然在将来；
     *  3. "正好等于 now"也算已过 —— 否则用户设完会立刻响一声。
     */
    fun nextTriggerAt(slot: ReminderSlot, nowMillis: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val now = Instant.ofEpochMilli(nowMillis)
        val today = now.atZone(zone).toLocalDate()
        var candidate = today.atTime(slot.hour, slot.minute).atZone(zone)
        if (!candidate.toInstant().isAfter(now)) {
            candidate = today.plusDays(1).atTime(slot.hour, slot.minute).atZone(zone)
        }
        return candidate.toInstant().toEpochMilli()
    }

    // 调度形态的选择不在这里，而在 slot.effectiveAlarmClockMode：
    // 问候类恒 false、自定义由用户勾选（lead 决策 ②），落盘手改也会被压回 false。

    /**
     * 注册一个槽位的下一次提醒。
     *
     * **就地写回** slot 的 enabled / registered / nextTriggerAt / lastError —— 调用方负责
     * ReminderStore.save()。这样拆是为了让 receiver 能"一次 schedule 顺带得到下一次时间"。
     *
     * 幂等：同一个 PendingIntent 再设一次会覆盖旧条目（官方保证 "the previous alarm
     * will first be canceled"），所以改时间、开机恢复都直接调它，不需要先 cancel。
     */
    fun schedule(
        context: Context,
        slot: ReminderSlot,
        nowMillis: Long = System.currentTimeMillis()
    ): ScheduleResult {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ScheduleResult.Failed(E_UNKNOWN, "拿不到 AlarmManager")

        if (!canScheduleExact(context)) {
            slot.registered = false
            slot.nextTriggerAt = 0L
            slot.enabled = false
            slot.lastError = "$E_NO_EXACT_PERM: 系统还没允许本应用设置精确闹钟"
            return ScheduleResult.Failed(E_NO_EXACT_PERM, "系统还没允许本应用设置精确闹钟")
        }

        val triggerAt = nextTriggerAt(slot, nowMillis)
        val pi = try {
            firePendingIntent(context, slot)
        } catch (t: Throwable) {
            slot.registered = false
            slot.enabled = false
            slot.lastError = "$E_UNKNOWN: 创建 PendingIntent 失败 ${t.message}"
            return ScheduleResult.Failed(E_UNKNOWN, "创建 PendingIntent 失败：${t.message}")
        }

        return try {
            if (slot.effectiveAlarmClockMode) {
                // setAlarmClock：用户可见的闹钟，系统永不推迟送达时间，Doze 下照常触发。
                // 代价是状态栏闹钟图标 + 可以打断勿扰（lead 决策 ②：只有用户显式勾选才走这里）。
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAt, showIntent(context, slot)), pi)
            } else {
                // setExactAndAllowWhileIdle：精确，Doze 下仍触发，但受"每 app 每 9 分钟一次"节流。
                // 每天一次的槽位完全不受影响（DESIGN §5.1）。
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
            }
            slot.enabled = true
            slot.registered = true
            slot.nextTriggerAt = triggerAt
            slot.lastError = ""
            ScheduleResult.Ok(triggerAt)
        } catch (se: SecurityException) {
            // 权限可能在 canScheduleExactAlarms() 之后被撤销，或个别 ROM 行为不一致。
            // 失败 ⇒ 系统里没有 ⇒ 开关必须是关的（铁律 1）。
            slot.enabled = false
            slot.registered = false
            slot.nextTriggerAt = 0L
            slot.lastError = "$E_SECURITY: ${se.message}"
            ScheduleResult.Failed(E_SECURITY, se.message ?: "SecurityException")
        } catch (t: Throwable) {
            // 兜底：少数 ROM 在权限异常时抛的是 IllegalStateException/IllegalArgumentException
            // 而不是 SecurityException。无论哪种，结论都一样：系统里没有 ⇒ 开关必须是关的。
            slot.enabled = false
            slot.registered = false
            slot.nextTriggerAt = 0L
            slot.lastError = "$E_UNKNOWN: ${t.javaClass.simpleName} ${t.message}"
            ScheduleResult.Failed(E_UNKNOWN, "${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /**
     * 取消一个槽位。
     *
     * **必须做两件事**，只做第一件会让"已注册/未注册"的判定全部失真：
     *  1. alarmManager.cancel(pi) —— 让闹钟不响；
     *  2. pi.cancel() —— 销毁系统里的 PendingIntent 记录，否则 FLAG_NO_CREATE 探测永远返回非空。
     * 这是 Android 侧最容易漏的一行（DESIGN §2.5）。
     */
    fun cancel(context: Context, slot: ReminderSlot) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
        val pi = probe(context, slot)
        if (pi != null) {
            am?.cancel(pi)
            pi.cancel()
        }
        slot.enabled = false
        slot.registered = false
        slot.nextTriggerAt = 0L
    }

    /**
     * 和系统对账：把 desired=true 的槽位全部重排一次。
     *
     * 对应鸿蒙的 reconcileSlots + resyncRemindersOnBoot。Android 版简单得多：
     * 没有 getAllValidReminders() 可查，但重排本身是幂等的（同 PendingIntent 覆盖），
     * 所以"全部重排"就是最可靠的对账手段（DESIGN §2.6 / §8.4）。
     *
     * 失败处理与鸿蒙一致：**不抛异常**，把第一个错误带回去显示；失败的槽位 enabled 一律 false。
     */
    fun rescheduleAll(
        context: Context,
        nowMillis: Long = System.currentTimeMillis()
    ): ReconcileResult {
        val loaded = ReminderStore.load(context)
        val slots = loaded.slots

        var alive = 0
        var repaired = 0
        var failed = 0
        var missed = 0
        var firstError: String? = loaded.error

        for (slot in slots) {
            if (!slot.desired) {
                // 用户关掉的：顺手清掉可能的残留（残留会让探测失真）
                if (probe(context, slot) != null) {
                    cancel(context, slot)
                } else {
                    slot.enabled = false
                    slot.registered = false
                    slot.nextTriggerAt = 0L
                }
                continue
            }

            // ---- 第 0 步：先判"有没有错过"，必须在覆盖 nextTriggerAt 之前做（SPEC §7.1/§8.6）----
            // 顺序反了就永远检测不到：旧的 nextTriggerAt 是唯一证据。
            if (markMissedIfNeeded(slot, nowMillis)) missed++

            // "本来就在" = 本地记账是已注册 **且** 探测非空（DESIGN §8.2 最后一行）
            val existed = slot.registered && probe(context, slot) != null
            when (val r = schedule(context, slot, nowMillis)) {
                is ScheduleResult.Ok -> if (existed) alive++ else repaired++
                is ScheduleResult.Failed -> {
                    failed++
                    if (firstError == null) firstError = "${r.code}: ${r.message}"
                    slot.enabled = false   // 铁律 1
                }
            }
        }

        val saveErr = ReminderStore.save(context, slots)
        if (saveErr != null && firstError == null) firstError = saveErr

        return ReconcileResult(alive, repaired, failed, missed, firstError)
    }

    /**
     * 判定并记录"这次错过了"。返回 true = 本次新发现的错过。
     *
     * 只记账，**绝不补发**（铁律 7：半夜补一句「早上好」比不补更糟）。
     * 界面下次打开时读 `lastFireResult == "missed"`，在状态行说一句就清掉。
     *
     * 四个前置判断缺一不可，特别是第 4 条：Doze 下闹钟晚到 9 分钟时，
     * receiver 已经写了 lastFireAt >= nextTriggerAt，这时不能误判成错过。
     */
    private fun markMissedIfNeeded(slot: ReminderSlot, nowMillis: Long): Boolean {
        if (!slot.desired) return false                                  // 用户关掉的，不关心
        if (slot.nextTriggerAt == 0L) return false                       // 从没排过
        if (slot.nextTriggerAt + ReminderConfig.MISSED_GRACE_MS > nowMillis) return false // 还没到点
        if (slot.lastFireAt >= slot.nextTriggerAt) return false          // 已经响过了，不算错过

        slot.lastFireResult = FIRE_MISSED
        // 以"计划时刻"记账，界面才能说"上次 07:30"而不是"上次 23:41"
        slot.lastFireAt = slot.nextTriggerAt
        ReminderConfig.log("检测到错过：${slot.key} 计划 ${slot.nextTriggerAt} 未触发")
        return true
    }

    /** 点通知打开 App 的 PendingIntent；没注入 MainActivity 时返回 null（不崩） */
    fun openPendingIntent(context: Context, slotKey: String, requestCode: Int): PendingIntent? {
        val cls = ReminderConfig.mainActivityClass ?: return null
        val i = Intent(context, cls).apply {
            action = Intent.ACTION_MAIN
            addCategory(Intent.CATEGORY_LAUNCHER)
            // CLEAR_TOP + SINGLE_TOP：App 在后台时复用同一实例，
            // 避免点过三个槽位就叠出三个 MainActivity（DESIGN §4.5）
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_CLEAR_TOP or
                Intent.FLAG_ACTIVITY_SINGLE_TOP
            putExtra(EXTRA_SLOT_KEY, slotKey)
            putExtra("livetts.from_reminder", true)   // 让首页知道"要念这句"
        }
        return try {
            PendingIntent.getActivity(
                context, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (t: Throwable) {
            ReminderConfig.log("创建打开 App 的 PendingIntent 失败：${t.message}")
            null
        }
    }

    /** setAlarmClock 需要的 showIntent（用户点状态栏闹钟图标时打开哪里） */
    private fun showIntent(context: Context, slot: ReminderSlot): PendingIntent? =
        openPendingIntent(context, slot.key, REQUEST_BASE_OPEN + slot.id)

    /**
     * 一次性提醒（"10 分钟后提醒我喝水"）。对应鸿蒙的 REMINDER_TYPE_TIMER/CALENDAR。
     *
     * 与槽位链的区别：不落盘、不重排、不参与对账。丢了就丢了（用户再说一次即可）。
     * 通知 id 由调用方给（2000+ 段），避免覆盖槽位通知（DESIGN §4.4）。
     *
     * **范围校验是本方法的重点**（lead 决策 ①）：最远 7 天、最近 5 秒。
     * 超限返回 E_TOO_FAR / E_TOO_SOON 让调用方如实告诉用户，
     * **绝不静默截断**——截断等于用户以为设上了、时间被偷偷改过，是另一种假成功。
     */
    fun scheduleOneShot(
        context: Context,
        requestCode: Int,
        triggerAtMillis: Long,
        title: String,
        text: String,
        asAlarmClock: Boolean = false,
        nowMillis: Long = System.currentTimeMillis()
    ): ScheduleResult {
        // 7 天上限：陪伴类提醒不是日程管理，更远的承诺必然在换机/重装后失效（SPEC §9.2）
        if (triggerAtMillis - nowMillis > ReminderConfig.ONESHOT_MAX_AHEAD_MS) {
            return ScheduleResult.Failed(
                E_TOO_FAR,
                "最远只能设到 7 天内（${ReminderConfig.ONESHOT_MAX_AHEAD_MS / 86_400_000L} 天）"
            )
        }
        if (triggerAtMillis - nowMillis < ReminderConfig.ONESHOT_MIN_AHEAD_MS) {
            return ScheduleResult.Failed(E_TOO_SOON, "这个时间已经过去（或太近）了")
        }

        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            ?: return ScheduleResult.Failed(E_UNKNOWN, "拿不到 AlarmManager")
        if (!canScheduleExact(context)) {
            return ScheduleResult.Failed(E_NO_EXACT_PERM, "系统还没允许本应用设置精确闹钟")
        }
        val i = Intent(context, ReminderReceiver::class.java).apply {
            action = ACTION_FIRE_ONESHOT
            putExtra(EXTRA_TITLE, title)
            putExtra(EXTRA_TEXT, text)
        }
        return try {
            val pi = PendingIntent.getBroadcast(
                context, requestCode, i,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            if (asAlarmClock) {
                am.setAlarmClock(AlarmManager.AlarmClockInfo(triggerAtMillis, null), pi)
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAtMillis, pi)
            }
            ScheduleResult.Ok(triggerAtMillis)
        } catch (se: SecurityException) {
            ScheduleResult.Failed(E_SECURITY, se.message ?: "SecurityException")
        } catch (t: Throwable) {
            ScheduleResult.Failed(E_UNKNOWN, "设置一次性提醒失败：${t.message}")
        }
    }
}
```

---

## 5. 文件：`ReminderNotifier.kt`

渠道 + 通知组装。渠道重要性**一经创建不可修改**，这是本文件最重要的约束（DESIGN §4.1）。

```kotlin
package com.livetts.android.reminder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.os.Build

object ReminderNotifier {

    /**
     * 渠道 id。带 `_v1` 的原因：渠道重要性一旦创建就**不能通过代码修改**，
     * 将来若必须提高重要性，只能换一个新 id（reminder_alarm_v2）并删旧渠道。
     */
    const val CHANNEL_ID = "reminder_alarm_v1"
    private const val CHANNEL_NAME = "角色提醒"

    /** 一次性提醒的通知 id 起点（避开槽位的 1001~1003） */
    private const val ONESHOT_ID_BASE = 2000

    /**
     * 建渠道。幂等：已存在就返回，**绝不 delete 后重建** ——
     * 那样会把用户在系统设置里做过的个性化调整清掉。
     */
    fun ensureChannel(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CHANNEL_ID) != null) return

        val channel = NotificationChannel(
            CHANNEL_ID,
            CHANNEL_NAME,
            // IMPORTANCE_HIGH 是唯一能"横幅弹出"的等级；LOW/MIN 会静默，
            // 表现就是"到点了但什么都不响"（鸿蒙侧踩过同样的坑）
            NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "早安、晚间关怀与自定义提醒"
            // 渠道级默认可见性 + 单条 setVisibility 都要给，
            // 只给一个时部分 ROM 仍会显示"内容已隐藏"
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            enableVibration(true)
            vibrationPattern = longArrayOf(0, 400, 200, 400)

            // 走闹钟音量通道，听感接近闹钟而不是一条普通通知（DESIGN §4.7 方案 B）。
            // 拿不到闹钟音就退回通知音，不要因为拿不到铃声就静默。
            val uri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
                ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            if (uri != null) {
                val attrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                setSound(uri, attrs)
            }
        }
        nm.createNotificationChannel(channel)
    }

    /** 小图标：必须是 24dp 单色矢量；用启动图标的 mipmap 会渲染成白块（DESIGN §4.3） */
    private fun smallIconRes(): Int {
        val injected = ReminderConfig.smallIconRes
        if (injected != 0) return injected
        ReminderConfig.log("未注入 smallIconRes，退回系统图标（通知外观会不对，但提醒不会丢）")
        return android.R.drawable.ic_lock_idle_alarm
    }

    /**
     * 全屏通知权限。Android 14(34) 起 targetSdk>=34 的应用默认拿不到，
     * Play 还会对非通话/闹钟类应用撤销（DESIGN §4.6）。
     * 拿不到就只发横幅 —— 这是降级，不是失败，**不要**因此回滚开关。
     */
    private fun canUseFullScreen(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        return try {
            nm.canUseFullScreenIntent()
        } catch (t: Throwable) {
            false
        }
    }

    private fun baseBuilder(
        context: Context,
        title: String,
        text: String,
        category: String
    ): Notification.Builder = Notification.Builder(context, CHANNEL_ID)
        .setSmallIcon(smallIconRes())
        .setContentTitle(title)
        .setContentText(text)
        .setStyle(Notification.BigTextStyle().bigText(text))
        .setCategory(category)
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        // API 26+ 由渠道决定优先级，这一行在标准系统上是空操作；
        // 但个别 ROM 会读它，留着成本为零（DESIGN §4.2）
        .setPriority(Notification.PRIORITY_HIGH)
        .setAutoCancel(true)
        .setShowWhen(true)
        .setWhen(System.currentTimeMillis())

    /**
     * 发一个槽位通知。返回 false = 没发出去（调用方负责把原因写进 lastError，不许静默）。
     */
    fun notifySlot(context: Context, slot: ReminderSlot): Boolean {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) {
            ReminderConfig.log("通知被关闭，本次提醒无法显示（${slot.key}）")
            return false
        }

        val category = if (slot.key == ReminderSlot.KEY_MORNING) {
            Notification.CATEGORY_ALARM
        } else {
            Notification.CATEGORY_REMINDER
        }
        val builder = baseBuilder(
            context,
            "LiveTTS · ${slot.label}",
            notificationTextOf(slot),
            category
        )
        val open = ReminderScheduler.openPendingIntent(context, slot.key, 3000 + slot.id)
        if (open != null) {
            builder.setContentIntent(open)
            // 全屏意图只对屏幕熄灭/锁屏生效，亮屏时表现为横幅
            if (canUseFullScreen(context)) builder.setFullScreenIntent(open, true)
        }
        return try {
            nm.notify(slot.notificationId(), builder.build())
            true
        } catch (t: Throwable) {
            ReminderConfig.log("notify 失败：${t.message}")
            false
        }
    }

    /** 一次性提醒的通知：不涉及槽位状态，失败只记日志 */
    fun notifyOneShot(context: Context, seq: Int, title: String, text: String): Boolean {
        ensureChannel(context)
        val nm = context.getSystemService(NotificationManager::class.java) ?: return false
        if (!nm.areNotificationsEnabled()) return false
        val builder = baseBuilder(context, title, text, Notification.CATEGORY_REMINDER)
        val open = ReminderScheduler.openPendingIntent(context, "", ONESHOT_ID_BASE + (seq % 1000))
        if (open != null) builder.setContentIntent(open)
        return try {
            nm.notify(ONESHOT_ID_BASE + (seq % 1000), builder.build())
            true
        } catch (t: Throwable) {
            ReminderConfig.log("notifyOneShot 失败：${t.message}")
            false
        }
    }
}
```

---

## 6. 文件：`ReminderReceiver.kt`

**顺序是这一个类里唯一不能动的东西**：先重排、后发通知（DESIGN §2.2）。

```kotlin
package com.livetts.android.reminder

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 闹钟触发入口。Manifest 里 `exported="false"`，只接受显式 Intent（DESIGN §2.4）。
 *
 * onReceive 在**主线程**、预算约 10 秒。这里只做三件事：重排、落盘（几 KB 的 json）、发通知。
 * 绝对不要在这里跑 TTS 或 LLM —— 4B 模型冷启动 30 秒以上，必然被系统杀掉（铁律 3）。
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
        // 用计划时刻才能和 nextTriggerAt 比较，从而让 rescheduleAll 判断"这次到底算不算响过"。
        // 若这里写 System.currentTimeMillis()，Doze 下晚到 9 分钟的时刻会大于旧的 nextTriggerAt，
        // 判定会"碰巧"正确；但跨天/重排后就不再可比 —— 所以统一用计划时刻。
        val plannedAt = slot.nextTriggerAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        slot.lastFireAt = plannedAt
        slot.lastFireResult = ReminderScheduler.FIRE_FIRED

        // 1) 先重排下一次。顺序不能反：通知组装抛异常时不能把这条链打断，
        //    否则明天的闹钟会静默消失，而用户什么都不知道。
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
            // 用 notify_failed 而不是 missed —— "响了但没看见"和"压根没响"是两件事（SPEC §8.5）。
            slot.lastFireResult = ReminderScheduler.FIRE_NOTIFY_FAILED
            slot.lastError = "E_NO_NOTIFY: 通知被关闭，本次提醒没有显示"
            ReminderStore.save(context, slots)
        }
    }

    private fun handleOneShot(context: Context, intent: Intent) {
        val title = intent.getStringExtra(ReminderScheduler.EXTRA_TITLE) ?: "LiveTTS · 提醒"
        val text = intent.getStringExtra(ReminderScheduler.EXTRA_TEXT) ?: "时间到啦"
        val seq = (System.currentTimeMillis() / 1000L % 1000L).toInt()
        ReminderNotifier.notifyOneShot(context, seq, title, text)
    }
}
```

---

## 7. 文件：`BootReceiver.kt`

开机 / 升级 / 改时间 / 改时区 / 权限变更，全部走 `rescheduleAll()`。

```kotlin
package com.livetts.android.reminder

import android.app.AlarmManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 系统事件 → 重排。
 *
 * 为什么需要这么多 action（每一个都对应一种"闹钟失效"的现实）：
 *  - BOOT_COMPLETED            关机后闹钟全部丢失
 *  - MY_PACKAGE_REPLACED       应用升级时会被 force-stop，闹钟被清
 *  - TIME_SET / TIMEZONE_CHANGED   RTC_WAKEUP 存的是 epoch，改时区后它不再等于当地 07:30
 *  - SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED  用户刚授予权限，官方要求在此重排
 *
 * 不接 LOCKED_BOOT_COMPLETED：那时 filesDir（credential-encrypted）还读不到
 * reminders.json，接只会收到一个什么都干不了的广播。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (!shouldResync(action)) return

        ReminderConfig.log("BootReceiver: $action，开始重排")
        // onReceive 返回后进程随时可能被杀，所以必须用 goAsync() 把生命周期撑到线程结束
        val pending = goAsync()
        Thread {
            try {
                val r = ReminderScheduler.rescheduleAll(context.applicationContext)
                ReminderConfig.log(
                    "重排完成：alive=${r.alive} repaired=${r.repaired} " +
                        "failed=${r.failed} missed=${r.missed} firstError=${r.firstError}"
                )
            } catch (t: Throwable) {
                ReminderConfig.log("重排异常：${t.javaClass.simpleName} ${t.message}")
            } finally {
                pending.finish()
            }
        }.start()
    }

    private fun shouldResync(action: String): Boolean = when (action) {
        Intent.ACTION_BOOT_COMPLETED,
        Intent.ACTION_MY_PACKAGE_REPLACED,
        Intent.ACTION_TIME_CHANGED,
        Intent.ACTION_TIMEZONE_CHANGED,
        "android.app.action.SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED" -> true
        else -> false
    }
}
```

> 注：`SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` 这里写字符串字面量而不是用
> `AlarmManager.ACTION_SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED` 常量 —— 后者要
> compileSdk>=31 才存在，而它的值就是上面这个字符串。**A1 的 compileSdk 是 36**，
> 所以改成常量更好（编译期就能发现拼写错误），字符串写法只是"骨架不假设 compileSdk"的保守选择。

---

## 8. 文件：`ReminderPermissions.kt`

权限状态检查 + 跳转。本文件包含三个声明（顺序有意义，方便对照 DESIGN）：

| 声明 | 职责 | 对应 |
|---|---|---|
| `ExactAlarmPermission` | 精确闹钟的**双路径**（`USE_EXACT_ALARM` / `SCHEDULE_EXACT_ALARM`） | DESIGN §3.3、§3.4 技术债 |
| `ReminderCapability` | 能力门：精确闹钟 **且** 通知，两条一起校验 | DESIGN §3.6 |
| `ReminderPermissions` | 通知 / 电池优化 / 自启动的检查与跳转 | DESIGN §3.5、§5.2 |

厂商页面全部 `try/catch` + 回退（DESIGN §5.2）。

```kotlin
package com.livetts.android.reminder

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings

/**
 * 精确闹钟权限的**双路径**封装（DESIGN §3.3）。
 *
 * 关键点：两条路径对上层**只有一个判断**（[isGranted]），不散落成 if。
 *  - USE_EXACT_ALARM（当前采用）：安装即授予、用户不可撤销 → canScheduleExactAlarms() 恒 true；
 *  - SCHEDULE_EXACT_ALARM（上架兼容路径）：Android 14+ 新装默认拒绝，需要用户去设置页开。
 *
 * 上架 Play 时必须把 [MODE] 和 Manifest 一起换成 SCHEDULE_EXACT_ALARM（DESIGN §3.4 技术债）。
 * **不要**因为"当前路径永远授予"就把这个对象删了 —— 切换时它就是唯一的约束点。
 */
object ExactAlarmPermission {

    /** 当前构建声明的是哪一个。必须与 AndroidManifest 保持一致（改这里就改那里） */
    enum class Mode { USE_EXACT_ALARM, SCHEDULE_EXACT_ALARM }

    /** 与 Manifest 对应的当前模式（enum 不能用 const val，用 val 即可） */
    val MODE: Mode = Mode.USE_EXACT_ALARM

    /** 是否需要"引导用户去设置页"这条路径（只有 SCHEDULE_EXACT_ALARM 需要） */
    val needsUserGrantPath: Boolean get() = MODE == Mode.SCHEDULE_EXACT_ALARM

    /**
     * 是否已获得精确闹钟能力。
     *
     * 两个模式共用同一个判断：API<31 没有这个概念，恒 true；
     * USE_EXACT_ALARM 下 canScheduleExactAlarms() 恒 true，走不到引导；
     * SCHEDULE_EXACT_ALARM 下它反映用户的真实设置。
     */
    fun isGranted(context: Context): Boolean = ReminderScheduler.canScheduleExact(context)

    /**
     * 跳转用的 Intent。**普通 App 无法主动授予**，只能把用户送到正确页面；
     * USE_EXACT_ALARM 模式下返回 null（不需要引导）。
     */
    fun requestIntent(context: Context): Intent? {
        if (!needsUserGrantPath) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return null
        val pkgUri = Uri.parse("package:${context.packageName}")
        return Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkgUri)
    }
}

/**
 * 能力门（DESIGN §3.6）：**精确闹钟 + 通知必须一起校验**。
 *
 * 为什么不能只看一条：
 *  - 只看精确闹钟 → USE_EXACT_ALARM 构建下永远为 true，于是"全绿"，
 *    但通知被拒时闹钟照响、用户啥也看不见 —— 这就是换了个平台的假成功；
 *  - 只看通知 → 精确闹钟不可用时只能退化成不精确闹钟，问候会漂到不可接受的位置。
 */
data class ReminderCapability(
    val exactAlarmOk: Boolean,
    val notifyOk: Boolean
) {
    val allOk: Boolean get() = exactAlarmOk && notifyOk

    companion object {
        /** 每次都要实时求值，不缓存：用户随时能在设置里改 */
        fun read(context: Context): ReminderCapability = ReminderCapability(
            exactAlarmOk = ExactAlarmPermission.isGranted(context),
            // 必须包含渠道检查：用户可以在"应用通知"开着的情况下单独关掉"角色提醒"渠道
            notifyOk = ReminderPermissions.notificationsEnabled(context) &&
                ReminderPermissions.channelEnabled(context)
        )
    }
}

object ReminderPermissions {

    /** 通知总开关（会被用户在系统里关掉，所以要每次查） */
    fun notificationsEnabled(context: Context): Boolean {
        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return false
        return nm.areNotificationsEnabled()
    }

    /** 本应用的通知渠道是否被用户关掉（IMPORTANCE_NONE） */
    fun channelEnabled(context: Context): Boolean {
        val nm = context.getSystemService(android.app.NotificationManager::class.java) ?: return false
        val ch = nm.getNotificationChannel(ReminderNotifier.CHANNEL_ID) ?: return true // 还没建 = 不阻塞
        return ch.importance != android.app.NotificationManager.IMPORTANCE_NONE
    }

    /** 精确闹钟是否可用。**委托给 ExactAlarmPermission**，避免两条逻辑分叉 */
    fun exactAlarmAllowed(context: Context): Boolean = ExactAlarmPermission.isGranted(context)

    /** 是否已加入电池优化白名单 */
    fun ignoringBatteryOptimizations(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        return pm.isIgnoringBatteryOptimizations(context.packageName)
    }

    /**
     * 「闹钟和提醒」设置页。
     *
     * USE_EXACT_ALARM 模式下没有可引导的页面（安装即授予），返回 null ——
     * 调用方必须处理 null（不要假设永远有页面可跳）。
     */
    fun exactAlarmSettingsIntent(context: Context): Intent? {
        val direct = ExactAlarmPermission.requestIntent(context)
        if (direct != null) return direct
        // 兼容路径下如果系统没有该设置页，回退到应用详情页
        return if (ExactAlarmPermission.needsUserGrantPath) appDetailsIntent(context) else null
    }

    /** 本应用通知设置页 */
    fun notificationSettingsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
            putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
        }

    /** 电池优化设置页（列表，让用户自己选 —— Play 合规的推荐路径） */
    fun batteryOptimizationListIntent(context: Context): Intent =
        Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)

    /**
     * 直接申请"忽略电池优化"的确认框。
     * 需要 manifest 里声明 REQUEST_IGNORE_BATTERY_OPTIMIZATIONS，
     * 且 Play 政策对"直接申请"有限制 —— 上架版本应改走列表页（DESIGN §5.2）。
     */
    fun requestIgnoreBatteryOptimizationsIntent(context: Context): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    fun appDetailsIntent(context: Context): Intent =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.parse("package:${context.packageName}")
        }

    /**
     * 厂商"自启动管理"页。全部是**未公开**组件，随时可能失效，
     * 所以逐个 resolveActivity 试探，全失败就回退到应用详情页。
     * 加厂商只改这张表（DESIGN §5.2）。
     */
    private val OEM_AUTOSTART_PAGES: List<Pair<String, String>> = listOf(
        "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
        "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
        "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"
    )

    @Suppress("DEPRECATION")
    fun autoStartIntent(context: Context): Intent {
        val pm = context.packageManager
        for ((pkg, cls) in OEM_AUTOSTART_PAGES) {
            val cn = ComponentName(pkg, cls)
            val probe = Intent().setComponent(cn)
            val resolved = try {
                pm.resolveActivity(probe, 0)
            } catch (t: Throwable) {
                null
            }
            if (resolved != null) return probe
        }
        // 找不到就走应用详情页：用户至少能自己找到"自启动"/"电池"入口
        return appDetailsIntent(context)
    }
}
```

---

## 9. 文件：`ReminderUi.kt`（薄的一层，给页面用）

页面只需要这几个函数，别把业务逻辑写进 Composable。

```kotlin
package com.livetts.android.reminder

/**
 * 一个槽位在界面上的呈现状态（DESIGN §8.5 的映射表）。
 * 开关永远显示 [enabled]（= 系统真实状态），而不是 desired。
 */
enum class SlotBadge { ACTIVE, NOT_REGISTERED, OFF }

data class SlotView(
    val slot: ReminderSlot,
    /** 开关位置该显示的真值 */
    val enabled: Boolean,
    val badge: SlotBadge,
    /** 时间行副标：`下班 …` / `下次触发 明天 07:30` */
    val timeNote: String,
    /** 用户想开但没开成 —— 页面要显示"重试"入口，否则用户意图就丢了 */
    val needsRepair: Boolean
)

object ReminderUi {

    /** 把内部状态翻译成界面状态。所有"开关该亮还是灭"的判定都只在这一个函数里 */
    fun viewOf(slot: ReminderSlot, context: android.content.Context, nowMillis: Long = System.currentTimeMillis()): SlotView {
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

    /**
     * 「错过」的状态行文案（铁律 7：只在状态行说一次，不弹窗/不响铃/不发通知）。
     *
     * 返回 null = 没有需要说的。调用方读完必须把 `lastFireResult` 清空，
     * 否则用户每次进页面都会被告知同一件事。
     */
    fun missedNotice(slot: ReminderSlot, nowMillis: Long = System.currentTimeMillis()): String? {
        if (slot.lastFireResult != ReminderScheduler.FIRE_MISSED) return null
        val whenText = humanTime(slot.lastFireAt, nowMillis)
        return "上次 $whenText 的提醒已错过（设备当时不在线）"
    }

    /** 读走"错过"提示并清空标记（只唠叨一次） */
    fun consumeMissedNotice(slots: List<ReminderSlot>): String? {
        val hit = slots.firstOrNull { it.lastFireResult == ReminderScheduler.FIRE_MISSED } ?: return null
        val text = missedNotice(hit)
        slots.forEach { if (it.lastFireResult == ReminderScheduler.FIRE_MISSED) it.lastFireResult = "" }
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

    /** 把 epoch 说成"今天 07:30 / 明天 07:30 / 12-14 07:30" */
    fun humanTime(epochMillis: Long, nowMillis: Long = System.currentTimeMillis()): String {
        if (epochMillis <= 0L) return "-"
        val zone = java.time.ZoneId.systemDefault()
        val t = java.time.Instant.ofEpochMilli(epochMillis).atZone(zone)
        val today = java.time.Instant.ofEpochMilli(nowMillis).atZone(zone).toLocalDate()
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
     * 「生成内容」按钮。**必须传回调进来**，不许自己 new 一个引擎（一个 llama context 约 1.3 GB）。
     * 返回 (内容, 来源说明)，来源说明直接显示在按钮下方小字 —— 不许把内置默认谎称成"生成"。
     */
    fun generateContent(
        slot: ReminderSlot,
        provider: ((String) -> String?)? = ReminderConfig.sayProvider
    ): Pair<String, String> {
        if (provider == null) {
            return defaultContentFor(slot.key) to "人格引擎未加载（App 刚启动或没有模型），已填入内置默认台词"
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
```

---

## 10. 接线清单（A1 建好工程后照着改）

### 10.1 文件放置

```
app/src/main/java/com/livetts/android/reminder/
    ReminderConfig.kt
    ReminderSlot.kt          (含 clampInt / defaultContentFor / mainLineOf / subLineOf / notificationTextOf)
    ReminderStore.kt
    ReminderScheduler.kt
    ReminderNotifier.kt
    ReminderPermissions.kt
    ReminderReceiver.kt
    BootReceiver.kt
    ReminderUi.kt
app/src/main/res/drawable/ic_stat_reminder.xml      (DESIGN §4.3 的 vector)
```

> `defaultContentFor` / `mainLineOf` / `subLineOf` / `notificationTextOf` / `clampInt` 是
> `internal` 顶层函数，必须和 `ReminderSlot` 在**同一个 module**（同包或不同包都行，internal 按 module 可见）。

### 10.2 `Application.onCreate`（`LivettsApp`，lead 已批准新增）

> lead 决策：**批准新增 `LivettsApp : Application`**，`ensureChannel` 放这里比塞 `MainActivity` 干净；
> 但 `notifySlot()` 内部的渠道自建**必须保留**（双保险：进程被重建时 Application 也会走，
> 保险不嫌多）。
>
> 注意一个副作用：应用被闹钟广播拉起时进程会先创建 Application，
> 于是每次触发都会顺带跑一次 `rescheduleAll()`。它幂等、3 个槽位开销可忽略，可以接受。

```kotlin
override fun onCreate() {
    super.onCreate()
    // [A1] 资源 id 与 Activity 在这里注入，reminder 模块不引用 R / MainActivity
    ReminderConfig.smallIconRes = R.drawable.ic_stat_reminder
    ReminderConfig.mainActivityClass = MainActivity::class.java
    ReminderConfig.sayProvider = { kind -> /* 借用主页那个人格实例；没有就 return null */ null }

    // 双保险之一（之二是 notifySlot 内部自建），所以这里失败也不致命
    ReminderNotifier.ensureChannel(this)

    // 启动即修：等价于鸿蒙的 resyncRemindersOnBoot（那边一直没接上，这边必须接）。
    // 顺带会做"错过"判定（铁律 7），所以必须在后台线程跑文件 IO。
    Thread { ReminderScheduler.rescheduleAll(this) }.start()
}
```

### 10.3 Manifest

见 DESIGN §9.2 的完整片段（`<application android:name=".LivettsApp">` + 两条 receiver + 权限）。
要点复述：

- 精确闹钟权限**二选一**：当前 `USE_EXACT_ALARM`（侧载），上架 Play 换 `SCHEDULE_EXACT_ALARM`，
  并把 `ExactAlarmPermission.MODE` 一起改（DESIGN §3.4）；
- `USE_FULL_SCREEN_INTENT` / `VIBRATE` 标注为【可选】，删掉不影响提醒是否响，但进 Play 需申报；
- `ReminderReceiver`：**不加** `<intent-filter>`，`android:exported="false"`；
- `BootReceiver`：五个 action，`android:exported="false"`（protected broadcast，系统投递不受影响）；
- 不要加 `LOCKED_BOOT_COMPLETED`。

### 10.4 提醒设置页（Compose）

| 需求 | 用哪个函数 |
|---|---|
| 三张卡渲染 | `ReminderUi.viewOf(slot, context)` |
| 点开关 | **先 `ReminderCapability.read(context).allOk`**（§3.6 能力门），再 `schedule()` / `cancel()` + `save()`；成功后**重读** `viewOf()` |
| 权限缺失横幅 | `ReminderCapability.read(context)` 的两个字段，**原因分开写**（精确闹钟 / 通知） |
| 「去开启」 | `ReminderPermissions.exactAlarmSettingsIntent()`（**可能返回 null**，USE_EXACT_ALARM 下无可引导页）、`notificationSettingsIntent()` |
| 「重新同步到系统」 | `ReminderScheduler.rescheduleAll()`，把 `ReconcileResult` 拼成状态行（含 `missed`） |
| 错过提示 | `ReminderUi.consumeMissedNotice(slots)` → 状态行显示一次 → `save()`（铁律 7：不弹窗、不响铃） |
| 「闹钟模式」开关 | 只在 `ReminderUi.alarmClockToggleVisible(slot)` 为 true（= 自定义槽位）时显示，旁边挂 `alarmClockToggleHint()` |
| 「全部关闭」 | 三个槽位逐个 `cancel()`（**先二次确认**），再 `save()` |
| 「生成内容」 | `ReminderUi.generateContent(slot)`，结果与来源说明一起显示 |
| 改时间/台词（确定） | 复制一个 probe 槽位 → `schedule(probe)` → 成功后才把值搬回真实槽位（铁律 4） |

### 10.5 与一句话意图的对接（`AssistantExt` 的移植方）

```kotlin
// "10 分钟后提醒我喝水" / "明天下午三点提醒我开会" 都归到这里
val seq = (System.currentTimeMillis() / 1000L % 1000L).toInt()
val r = ReminderScheduler.scheduleOneShot(
    context = ctx,
    requestCode = ReminderScheduler.requestCodeForOneShot(seq),
    triggerAtMillis = targetEpochMillis,   // 相对时间 = now + relSec*1000；绝对时间 = LocalDateTime -> epoch
    title = "LiveTTS · 提醒",
    text = content.ifBlank { "時間だよ" },
    asAlarmClock = false                   // 一次性提醒不用闹钟形态，避免用户对状态栏图标困惑
)
// r is Failed 时如实告诉用户"这次没能设置成功"，不要假装成功。
// 特别注意 E_TOO_FAR / E_TOO_SOON（lead 决策 ①）：这两个必须**明确告诉用户原因**并
// 让他改时间，绝不能静默把 triggerAtMillis 截断到 7 天内 —— 那是另一种假成功。
when (val r = ReminderScheduler.scheduleOneShot(...)) {
    is ScheduleResult.Ok -> { /* 正常回应 */ }
    is ScheduleResult.Failed -> when (r.code) {
        ReminderScheduler.E_TOO_FAR ->
            say("いちしゅうかんより、さきのことは、まだおぼえられないわ。",
                "超过一周的提醒我记不住，说个近一点的时间吧。")
        ReminderScheduler.E_TOO_SOON ->
            say("そのじかん、もうすぎてるみたい。", "这个时间已经过去了。")
        else -> say("ごめん、いまは、うまくせっていできないわ。", "抱歉，这次没能设置成功。")
    }
}
```

---

## 11. 自测点（写完先跑这几条）

| # | 断言 | 怎么测 |
|---|---|---|
| 1 | `nextTriggerAt` 12 条边界用例全过 | 纯 JVM 单测，显式传 `now` 与 `ZoneId`（DESIGN §6.2） |
| 2 | 三个槽位的 `PendingIntent` 两两不 `filterEquals` | 单测比较 `requestCode` 与 action |
| 3 | `cancel()` 之后 `probe()` 返回 null | 仪器测试或 adb（TEST_PLAN §3.6） |
| 4 | `ReminderStore` 对坏 JSON 不崩、退回默认值 | 单测喂 `"{"` / `"[]"` / `null` / 空文件 |
| 5 | 鸿蒙格式的 json 能被解析成 `desired=原 enabled, enabled=false` | 单测喂 SPEC §8.1 的样例（含 `reminderId`） |
| 6 | **闹钟模式**：`morning` 即使 json 里写成 `alarmClockMode=true`，`effectiveAlarmClockMode` 仍为 false；`custom` 写 true 则为 true | 纯 JVM 单测（不碰系统） |
| 7 | **错过判定**：构造 `nextTriggerAt = now - 10min`、`lastFireAt = 0` → `rescheduleAll` 后 `lastFireResult == "missed"`；再构造 `lastFireAt == nextTriggerAt` → 不得判错过 | 纯 JVM 单测（把 `markMissedIfNeeded` 的输入显式化） |
| 8 | **错过顺序**：先判错过、后覆盖 `nextTriggerAt` | 单测断言：一次 `rescheduleAll()` 之后 `lastFireAt` 等于**旧的** `nextTriggerAt`，不是新的 |
| 9 | **一次性提醒范围**：+8 天 → `E_TOO_FAR`；+1 秒 → `E_TOO_SOON`；两者都不应真的调 `AlarmManager` | 单测（范围校验在调系统前返回） |
| 10 | **旧键兼容**：json 里只有 `firedAt` 时能读进 `lastFireAt` | 单测喂 `{"morning":{"firedAt":1730000000000}}` |
| 11 | **能力门**：`exactAlarmOk=true, notifyOk=false` 时 `allOk == false` | 纯 JVM 单测（`ReminderCapability` 是 data class，直接构造） |

