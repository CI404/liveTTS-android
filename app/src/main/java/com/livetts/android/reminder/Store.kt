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
    val migrated: Boolean
)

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
        return LoadResult(slots, null, migrated)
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
        val root = JSONObject()
        for (s in slots) root.put(s.key, ReminderSlot.toJson(s))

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
