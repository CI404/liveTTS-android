package com.livetts.android.reminder

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream

/** 读取结果：slots 一定可用（坏文件退回默认值），error 说明发生了什么 */
data class LoadResult(
    val slots: List<ReminderSlot>,
    val error: String?,
    /** true = 本次读到的文件缺少 Android 扩展键，已按"来自鸿蒙版"处理（SPEC §7.3） */
    val migrated: Boolean,
    /** 待触发的一次性提醒（老文件没有这个字段 → 空列表） */
    val pending: List<PendingOneShot> = emptyList(),
    /** 下一个可用的一次性序号（单调递增，落盘） */
    val nextSeq: Int = 1,
)

/**
 * 一条**已排定、尚未触发**的一次性提醒（"明天早上八点叫我"）。
 *
 * 为什么要落盘：以前只排进 AlarmManager 不记账 —— 界面看不到、也没法取消，
 * 用户设了就只能等它响（真机事故：一条 09:00 的一次性闹钟挂了一整天）。
 *
 * P2：同一结构也承载**重复提醒**（[repeat] != none）。`at` 始终表示「下一次触发时刻」：
 *  - 一次性（none）：固定不变，触发后移出 pending；
 *  - 重复：每次触发后由 Receiver 重排下一次并回写 `at`；开机/时区变化由 BootReceiver 重排。
 * 新增字段全部带默认值，老 `reminders.json`（只有 seq/at/title/text）读出来仍是 none，不丢数据。
 */
data class PendingOneShot(
    val seq: Int,
    /** 计划触发时刻（epoch ms）；重复提醒 = 下一次触发时刻 */
    val at: Long,
    val title: String,
    val text: String,
    /** none / daily / weekly / weekdays / weekends / monthly（见 [ReminderRepeat]） */
    val repeat: String = ReminderRepeat.NONE,
    /** weekly 用：ISO 1=周一..7=周日（其它类型为空） */
    val daysOfWeek: List<Int> = emptyList(),
    /** monthly 用：每月几号 1..31（其它类型为 0） */
    val monthDay: Int = 0,
    /** 重复提醒的本地钟面时间（0..23 / 0..59）；-1 = 老数据/一次性，由 `at` 推导 */
    val hour: Int = -1,
    val minute: Int = -1,
    /** 是否用 setAlarmClock（用户说"叫我起床"的闹钟语义；开机重排时保持） */
    val asAlarmClock: Boolean = false,
) {
    /** 是否重复提醒（未知重复类型按 none 处理） */
    val isRepeating: Boolean get() = ReminderRepeat.normalize(repeat) != ReminderRepeat.NONE

    /** 重复类型的归一值（写盘/比较用） */
    val repeatType: String get() = ReminderRepeat.normalize(repeat)

    /** 中文重复标签（"仅一次"/"每天"/"每周一、三"…） */
    fun repeatLabelZh(): String = ReminderRepeat.labelZh(repeat, daysOfWeek, monthDay)

    fun toJson(): JSONObject = JSONObject().apply {
        put("seq", seq)
        put("at", at)
        put("title", title)
        put("text", text)
        // ---- P2 扩展键（老版本忽略未知键；缺这些键 = none） ----
        put("repeat", repeatType)
        if (daysOfWeek.isNotEmpty()) {
            put("daysOfWeek", org.json.JSONArray().apply { for (d in ReminderRepeat.normalizeDays(daysOfWeek)) put(d) })
        }
        if (monthDay in 1..31) put("monthDay", monthDay)
        if (hour in 0..23) put("hour", hour)
        if (minute in 0..59) put("minute", minute)
        if (asAlarmClock) put("asAlarmClock", true)
    }

    /**
     * 已过期（计划时刻已过但没触发：关机/Doze 错过）。
     * 重复提醒永远有下一次，不显示"已过期"（过期后由 Receiver/BootReceiver/提醒页补排）。
     */
    fun expired(now: Long = System.currentTimeMillis()): Boolean = !isRepeating && at <= now

    companion object {
        fun fromJson(o: JSONObject): PendingOneShot? {
            val seq = o.optInt("seq", -1)
            val at = o.optLong("at", 0L)
            if (seq < 0 || at <= 0L) return null
            val repeat = ReminderRepeat.normalize(o.optString("repeat", ReminderRepeat.NONE))
            val days = ArrayList<Int>()
            o.optJSONArray("daysOfWeek")?.let { arr ->
                for (i in 0 until arr.length()) {
                    val d = arr.optInt(i, 0)
                    if (d in 1..7 || d == 0) days += d
                }
            }
            val monthDay = if (repeat == ReminderRepeat.MONTHLY) o.optInt("monthDay", 0) else 0
            val hour = o.optInt("hour", -1).let { if (it in 0..23) it else -1 }
            val minute = o.optInt("minute", -1).let { if (it in 0..59) it else -1 }
            // weekly 没选星期 = 无法计算下一次：退回 none（不丢提醒、不崩）
            val safeRepeat = if (repeat == ReminderRepeat.WEEKLY && ReminderRepeat.normalizeDays(days).isEmpty()) {
                ReminderRepeat.NONE
            } else if (repeat == ReminderRepeat.MONTHLY && monthDay !in 1..31) {
                ReminderRepeat.NONE
            } else {
                repeat
            }
            return PendingOneShot(
                seq = seq,
                at = at,
                title = o.optString("title", "LiveTTS · 提醒"),
                text = o.optString("text", "时间到啦"),
                repeat = safeRepeat,
                daysOfWeek = ReminderRepeat.normalizeDays(days),
                monthDay = monthDay,
                hour = hour,
                minute = minute,
                asAlarmClock = o.optBoolean("asAlarmClock", false),
            )
        }
    }
}

/**
 * `reminders.json` 的读写。
 *
 * 位置：`context.getFilesDir()/reminders.json`，与鸿蒙版的相对路径相同。
 * 比鸿蒙版多一件事：**原子写**（临时文件 + fsync + rename），
 * 直接消掉"写一半断电导致 JSON 坏掉"这个失败模式。
 */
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
        val pending = parsePending(root)
        val nextSeq = root.optInt("nextSeq", (pending.maxOfOrNull { it.seq } ?: 0) + 1)
            .coerceAtLeast(1)
        return LoadResult(slots, null, migrated, pending, nextSeq)
    }

    /** 解析 `pending` 数组（缺字段/坏条目直接跳过，不让一条坏记录打死整张表）。 */
    internal fun parsePending(root: JSONObject): List<PendingOneShot> {
        val arr = root.optJSONArray("pending") ?: return emptyList()
        val out = ArrayList<PendingOneShot>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            PendingOneShot.fromJson(o)?.let { out += it }
        }
        return out.sortedBy { it.at }
    }

    /**
     * 写配置。返回 null = 成功；否则是人话错误
     *
     * `@Synchronized` 不是可有可无的：Application.onCreate 的启动重排与 BootReceiver
     * （MY_PACKAGE_REPLACED / BOOT_COMPLETED / TIME_SET ...）各自起线程跑 rescheduleAll，
     * 两个线程会用**同一个** 临时文件名。实测（API 33，装包后立刻）出现过
     * "写 reminders.json 失败：无法替换旧文件"：A 线程 rename 走了 tmp，B 线程再 rename 就找不到
     * 自己的 tmp。最坏情况下 B 的 rename 会把 A 正在写的半截文件改名成正式文件。
     * 加锁后同一进程内的写入变成串行，断电安全与文件完整性都回到设计预期。
     */
    @Synchronized
    fun save(context: Context, slots: List<ReminderSlot>): String? {
        // 老调用点只关心槽位：把磁盘上的 pending/nextSeq 原样带上，避免被覆盖丢条目
        val existing = runCatching { load(context) }.getOrNull()
        return saveAll(
            context, slots,
            existing?.pending ?: emptyList(),
            existing?.nextSeq ?: 1,
        )
    }

    /** 全量写：槽位 + 待触发的一次性提醒 + 下一个序号。 */
    @Synchronized
    fun saveAll(
        context: Context,
        slots: List<ReminderSlot>,
        pending: List<PendingOneShot>,
        nextSeq: Int,
    ): String? {
        val root = JSONObject()
        for (s in slots) root.put(s.key, ReminderSlot.toJson(s))
        if (pending.isNotEmpty()) {
            val arr = org.json.JSONArray()
            for (p in pending) arr.put(p.toJson())
            root.put("pending", arr)
        }
        root.put("nextSeq", nextSeq.coerceAtLeast(1))

        val target = file(context)
        val tmp = File(target.parentFile, FILE_NAME + ".tmp")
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

    /** 分配一个单调递增的 seq（并立即落盘，避免崩溃后重复使用）。 */
    @Synchronized
    fun allocateSeq(context: Context): Int {
        val l = load(context)
        val seq = l.nextSeq
        saveAll(context, l.slots, l.pending, seq + 1)
        return seq
    }

    /** 追加一条待触发的一次性提醒（同 seq 覆盖）。 */
    @Synchronized
    fun addPending(context: Context, entry: PendingOneShot): String? {
        val l = load(context)
        val list = l.pending.filter { it.seq != entry.seq } + entry
        return saveAll(context, l.slots, list.sortedBy { it.at }, l.nextSeq)
    }

    /** 移除一条（触发后 / 用户取消）。 */
    @Synchronized
    fun removePending(context: Context, seq: Int): String? {
        val l = load(context)
        val list = l.pending.filter { it.seq != seq }
        if (list.size == l.pending.size) return null
        return saveAll(context, l.slots, list, l.nextSeq)
    }

    /**
     * 从外部流导入（SAF 选中的 json）。
     *
     * P2 功能（lead 决策 ④：做，但排在 P2）。校验规则见 SPEC §11.1，
     * 其中最关键一条：**导入的 `enabled` 一律置 false 后再重排** ——
     * 别的设备上的"已开启"在本机没有任何系统条目，原样相信就是假成功。
     *
     * 故意用 TODO 而不是写个半成品：导入涉及字段校验、大小上限、失败话术，
     * 半成品比没有更危险（用户会以为迁移成功了）。
     */
    fun importFrom(context: Context, input: InputStream): LoadResult {
        // TODO(P2): 按 SPEC §11.1 实现 —— 大小上限 1MB、字段 clamp、`|||` 最多一个、
        //           enabled 置 false、完成后必须调用 ReminderScheduler.rescheduleAll()。
        TODO("P2: SAF 导入尚未实现（SPEC §11.1）")
    }

    /**
     * 导出到用户可见位置（换机用）。
     *
     * P2 功能。目标：`MediaStore.Downloads` 下的 `liveTTS/reminders-日期.json`，
     * 原样输出 `reminders.json` 的文本（含 Android 扩展键，UTF-8 无 BOM）。
     * 导出到 Download 而不是只留 filesDir，否则换机时拿不到。
     */
    fun exportTo(context: Context): String {
        // TODO(P2): 走 MediaStore.Downloads 写入，返回给用户看的一行结果（含文件名）。
        TODO("P2: 导出尚未实现（SPEC §11.1）")
    }
}
