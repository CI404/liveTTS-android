package com.livetts.android.space

import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import java.util.UUID

internal const val MAX_DAY_MS = 253402300799999L
/**
 * 显示日期：越界时间戳安全转 LocalDate，转换后本地日期必须在 1970-01-01..9999-12-31，否则返回 null。
 *
 * 注意：这是**显示层**的约束（对齐鸿蒙 CardState / Probe.java 的历史行为），不是数据是否合法的判据。
 * 历史 epoch 时间戳（0..MAX_DAY_MS）在极端时区会落在 1969-12-31（如洛杉矶的 0）或 10000-01-01
 * （如上海的 253402300799999）；它们仍是合法历史数据，必须原样读取/保存/回传。判断数据合法性请用
 * [readableTimestamp]，判断能否新建/改期请用 [day] 的可用结果（见 Book.checkItem）。
 */
internal fun Long.safeDay(): LocalDate? = runCatching {
    if (this < 0 || this > MAX_DAY_MS) return null
    Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate().takeIf { it.validDay() }
}.getOrNull()
/**
 * 给 UI 的显示日期：越界或本地日期不在 1970..9999 时回退 1970-01-01，绝不产生 1969 或 +10000 年条目、
 * 绝不崩溃。**只用于显示/按日筛选，不回写 due**；被夹取的条目（[dayClamped] 为 true）的 raw due 保持原值。
 */
internal fun Long.day(): LocalDate = safeDay() ?: LocalDate.of(1970,1,1)
/**
 * 历史数据兼容 / 导入校验的唯一 due 判据：合法 epoch 毫秒范围 0..MAX_DAY_MS。
 *
 * 该范围与 [LocalDate.time] 的输出范围一致（鸿蒙 companion 存档也只会产生这个范围的值）。
 * 它刻意**不**依赖当前时区：同一份合法历史数据在 UTC/上海/洛杉矶/东京/伦敦/奥克兰读出来必须相同，
 * 跨时区后本地日期落到 1969 或 10000 年不构成数据非法。负值或超过 9999-12-31 末毫秒的值不属于
 * 本应用任何版本会生成的数据，按损坏/非法拒绝（由 [SpaceStore] 隔离并提示，而不是崩溃）。
 */
internal fun Long.readableTimestamp(): Boolean = this in 0..MAX_DAY_MS
/** due 是合法历史时间戳、但当前时区下无法直接显示为 1970..9999 日期（[day] 已夹取）。 */
internal fun Long.dayClamped(): Boolean = readableTimestamp() && safeDay() == null
/** 严格日历日期：拒绝 1970 前与 9999 后，以及不可能的日期（如 2026-02-30）。 */
internal fun LocalDate?.validDay(): Boolean = this != null && year >= 1970 && year <= 9999
internal fun LocalDate.time() = atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli().coerceIn(0,MAX_DAY_MS)
internal data class Item(val title:String, val due:Long, val kind:String="task", val done:Boolean=false,
                         val id:String=UUID.randomUUID().toString()) {
    val note get() = kind=="note"
}
internal enum class Filter(val scope:String) {
    DAY("所选日期任务"), OPEN("全部待办任务"), DONE("已完成任务"), NOTES("全部笔记")
}
internal object Book {
    fun split(text:String):List<String> = text.split(Regex("[\\n；;、]+|然后|接着|最后"))
        .map { it.trim().trimStart('•','-','·',' ') }.filter { it.isNotBlank() }.distinct()
        .also { require(it.size in 1..30 && it.all { s -> s.length<=240 }) { "每次 1 至 30 项，每项限 240 字" } }
    fun view(items:List<Item>, mode:Filter, date:LocalDate, query:String):List<Item> {
        val rows=items.filter { it.title.contains(query.trim(),true) && when(mode) {
            Filter.DAY -> !it.note && it.due.day()==date
            Filter.OPEN -> !it.note && !it.done
            Filter.DONE -> !it.note && it.done
            Filter.NOTES -> it.note
        } }
        return when(mode) {
            Filter.OPEN -> rows.sortedBy { it.due }
            Filter.DONE -> rows.sortedByDescending { it.due }
            else -> rows
        }
    }
    /**
     * 同一天判定：显示日期相同即同一天，但被夹取的历史时间戳（1969/10000 年落到 1970-01-01）只与原值
     * 完全相同的条目视为同一天 —— 避免「10000 年的历史任务」在 UI 上显示成 1970-01-01 后，把真正
     * 1970-01-01 的新任务误判为重复合并/拒绝。
     */
    private fun sameDay(a:Long,b:Long):Boolean {
        if(a==b) return true
        val x=a.safeDay() ?: return false
        return x==b.safeDay()
    }
    private fun conflict(rows:List<Item>, x:Item) = !x.done && rows.any {
        it.id!=x.id && !it.done && it.title==x.title && it.kind==x.kind && sameDay(it.due,x.due)
    }
    fun add(rows:List<Item>, batch:List<Item>):List<Item> {
        val fresh=batch.distinctBy { Triple(it.title,it.kind,it.due.day()) }.filterNot { conflict(rows,it) }
        require(fresh.isNotEmpty()) { "已有相同条目" }
        require(rows.size+fresh.size<=300) { "任务和笔记最多 300 条" }
        fresh.forEach { checkItem(it) }
        return fresh+rows
    }
    fun change(rows:List<Item>, old:Item, new:Item?):List<Item> {
        require(old in rows) { "条目已更新，请重试" }
        if(new==null) return rows-old
        checkItem(new,old)
        require(new.id==old.id && !conflict(rows,new)) { "该日期已有同名条目" }
        return rows.map { if(it==old) new else it }
    }
    /**
     * 新建 / 改期校验（历史兼容与导入校验**不**走这里）：
     *  - 新建条目的 due 必须在当前时区映射到 1970-01-01..9999-12-31 的合法日期（防止用户新建越界日期）；
     *  - 编辑已有条目但 **due 原样不变** 时，只要原 due 是合法历史时间戳（[readableTimestamp]）就允许保留，
     *    这样 241 字历史任务、跨时区显示夹取的历史条目都能完成/转笔记/缩短/删除而不被迫改写日期；
     *  - 任何改 due 的编辑仍按新建规则校验。
     * 普通任务 1–240 字、笔记 1–1000 字；历史超长任务允许转为笔记、缩短或原样保留以安全整理。
     */
    private fun checkItem(x:Item,existing:Item?=null) {
        val legacy=existing!=null && existing.id==x.id && !existing.note && existing.title.length>240
        val legacySafe=legacy && x.kind=="task" && x.title==existing.title
        val lengthOk=x.title.length<=1000 && (x.note || x.title.length<=240 || legacySafe)
        val keepLegacyDue=existing!=null && existing.id==x.id && x.due==existing.due && x.due.readableTimestamp()
        require((x.due.safeDay().validDay() || keepLegacyDue) && x.title.isNotBlank() && lengthOk) {
            "请检查日期、任务（1–240 字）或笔记（1–1000 字）；超长任务可转为笔记或缩短后保存" }
    }
    /**
     * 编码（保存 / 导出共用）：只做 schema 级校验 + due 为合法历史/当前 epoch 范围（[readableTimestamp]），
     * **不**要求本地显示日期在 1970..9999 —— 否则跨时区后历史数据无法保存/导出（原 P1 缺陷）。
     */
    fun encode(rows:List<Item>):String {
        require(rows.size<=300)
        val a=JSONArray()
        rows.forEach {
            require(it.id.matches(Regex("[a-zA-Z0-9_-]{1,80}")) && it.kind in listOf("task","note") &&
                it.title.isNotBlank() && it.title.length<=1000 && it.due.readableTimestamp()) {
                "请检查日期、任务或笔记格式" }
            a.put(JSONObject().put("id",it.id).put("title",it.title).put("kind",it.kind)
                .put("done",it.done).put("due",it.due))
        }
        return JSONObject().put("schema","livetts.companion/1").put("items",a).toString()
    }
    /**
     * 解码（加载 / 外部导入共用）：校验 schema、items 上限、id 唯一且合法、kind、title 长度、done 布尔、
     * due 为整数且在合法 epoch 范围（[readableTimestamp]）。对本地日期越出 1970..9999 的历史时间戳照常接受
     * 并保留 raw due（不夹取、不改写）；真正非法（缺失字段、非整数、越出 epoch 范围、重复 id 等）抛
     * IllegalArgumentException，由 [SpaceStore] 隔离提示，不静默丢弃原数据。
     */
    fun decode(raw:String):List<Item> {
        require(raw.length<=1500000)
        val obj=JSONObject(raw)
        require(obj.get("schema")=="livetts.companion/1")
        val a=obj.getJSONArray("items")
        require(a.length()<=300)
        val ids=mutableSetOf<String>()
        return List(a.length()) {
            val x=a.getJSONObject(it)
            val id=x.get("id") as String
            val kind=x.get("kind") as String
            val title=x.get("title") as String
            val due=x.integer("due")
            require(id.matches(Regex("[a-zA-Z0-9_-]{1,80}")) && ids.add(id))
            require(kind in listOf("task","note") && title.isNotBlank() && title.length<=1000 && due.readableTimestamp())
            Item(title,due,kind,x.get("done") as Boolean,id)
        }
    }
}
internal fun JSONObject.integer(key:String):Long {
    val n=get(key)
    require(n is Int || n is Long)
    return (n as Number).toLong()
}
internal data class Focus(val end:Long=0,val remaining:Long=0,val sessions:Int=0) {
    val active get()=end>0 || remaining>0
    fun left(now:Long)=if(end>0) (end-now).coerceAtLeast(0) else remaining
    fun tick(now:Long)=if(end>0 && now>=end) Focus(sessions=sessions+1) else this
    fun toggle(now:Long)=when {
        end>0 && now>=end -> tick(now)
        end>0 -> Focus(0,end-now,sessions)
        else -> if(remaining>0) Focus(now+remaining,0,sessions) else this
    }
}
