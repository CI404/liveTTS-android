package com.livetts.android.space

import org.json.JSONArray
import org.json.JSONObject
import java.time.*
import java.util.UUID

internal const val MAX_DAY_MS = 253402300799999L
/** 越界时间戳安全转 LocalDate：转换后本地日期必须在 1970-01-01..9999-12-31，失败返回 null（对齐鸿蒙 CardState）。 */
internal fun Long.safeDay(): LocalDate? = runCatching {
    if (this < 0 || this > MAX_DAY_MS) return null
    Instant.ofEpochMilli(this).atZone(ZoneId.systemDefault()).toLocalDate().takeIf { it.validDay() }
}.getOrNull()
/** 越界时回退 1970-01-01，绝不产生 1969 或 +10000 年条目、绝不崩溃。 */
internal fun Long.day(): LocalDate = safeDay() ?: LocalDate.of(1970,1,1)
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
    private fun conflict(rows:List<Item>, x:Item) = !x.done && rows.any {
        it.id!=x.id && !it.done && it.title==x.title && it.kind==x.kind && it.due.day()==x.due.day()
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
    /** 普通任务 1–240 字、笔记 1–1000 字；历史超长任务允许转为笔记、缩短或原样保留以安全整理。 */
    private fun checkItem(x:Item,existing:Item?=null) {
        val legacy=existing!=null && existing.id==x.id && !existing.note && existing.title.length>240
        val legacySafe=legacy && x.kind=="task" && x.title==existing.title
        val lengthOk=x.title.length<=1000 && (x.note || x.title.length<=240 || legacySafe)
        require(x.due.safeDay().validDay() && x.title.isNotBlank() && lengthOk) {
            "请检查日期、任务（1–240 字）或笔记（1–1000 字）；超长任务可转为笔记或缩短后保存" }
    }
    fun encode(rows:List<Item>):String {
        require(rows.size<=300)
        val a=JSONArray()
        rows.forEach {
            require(it.id.matches(Regex("[a-zA-Z0-9_-]{1,80}")) && it.kind in listOf("task","note") &&
                it.title.isNotBlank() && it.title.length<=1000 && it.due.safeDay().validDay()) {
                "请检查日期、任务或笔记格式" }
            a.put(JSONObject().put("id",it.id).put("title",it.title).put("kind",it.kind)
                .put("done",it.done).put("due",it.due))
        }
        return JSONObject().put("schema","livetts.companion/1").put("items",a).toString()
    }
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
            require(kind in listOf("task","note") && title.isNotBlank() && title.length<=1000 && due.safeDay().validDay())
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
