package com.livetts.android.core

import androidx.core.content.edit
import android.content.Context
import android.os.BatteryManager
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDateTime
import com.livetts.android.space.Fact
import com.livetts.android.space.Facts

internal object Companion {
    /** 记忆文件损坏或含不合规内容时的显式提示（不删旧数据、不静默覆盖）。 */
    @Volatile var lastFactsError:String?=null
        private set
    private fun prefs(ctx: Context, id: String?) = ctx.getSharedPreferences(
        "companion_" + (id ?: ".builtin"), Context.MODE_PRIVATE)
    fun memory(ctx: Context, id: String?) = prefs(ctx,id).getString("memory", "").orEmpty()
    fun cardKey(id:String?)=id ?: ".builtin"
    @Synchronized fun facts(ctx:Context,id:String?):List<Fact> {
        val raw=prefs(ctx,id).getString("facts",null)
        if(raw!=null) return try {
            val rows=Facts.decode(cardKey(id),raw,false)
            Facts.lastReport?.message?.let { lastFactsError=it }
            rows
        } catch(_:Exception) {
            // 安全降级：保留磁盘原样，仅内存返回空列表，绝不静默删除或覆盖旧数据
            lastFactsError="记忆文件损坏，已保留原数据；请检查导出备份或回退"
            emptyList()
        }
        Facts.lastReport?.message?.let { lastFactsError=it }
        return normalize(memory(ctx,id)).lines().filter { it.isNotBlank() }
            .filter { Facts.valid(it) && Facts.safeKey("other",it) }.map { Fact(it) }
    }
    @Synchronized fun update(ctx:Context,id:String?,rows:List<Fact>,backup:Boolean=false,undo:Boolean=false) {
        val before=facts(ctx,id)
        // 行级校验即提交校验：敏感信息或不合规键在写盘前直接失败，原有数据零覆盖
        val raw=try {
            Facts.encode(cardKey(id),rows)
        } catch(e:IllegalArgumentException) {
            lastFactsError=e.message ?: "记忆包含敏感信息或格式不合规，未保存"
            throw IllegalStateException(lastFactsError!!, e)
        }
        Facts.decode(cardKey(id),raw,false)
        val p=prefs(ctx,id)
        val existing=p.getString("facts",null)
        val corrupt=lastFactsError!=null && existing!=null
        p.edit {
            if(corrupt) putString("facts_quarantine",existing)
            if(backup) putString("undo",Facts.encode(cardKey(id),before))
            if(undo) remove("undo")
            putString("facts",raw)
            putString("memory",rows.joinToString("\n") { it.text })
        }
        lastFactsError=Facts.lastReport?.message
        Dialogue.forCard(id).forgetContext()
    }
    fun rollback(ctx:Context,id:String?)=prefs(ctx,id).getString("undo",null)
    @Synchronized fun save(ctx: Context, id: String?, notes: String) {
        val lines=notes.lines().map { it.trim().take(60) }.filter { it.isNotEmpty() }
        update(ctx,id,Facts.merge(facts(ctx,id),lines))
    }
    @Synchronized fun updateIfCurrent(ctx:Context,id:String?,expected:List<Fact>,next:List<Fact>):Boolean {
        val current=facts(ctx,id)
        // 记忆文件损坏（有内容但读不出条目）时不通过「空列表等于预期」的路径覆盖原有数据；
        // 其余情况下按内容一致性判断（不同操作抛出的错误不应让后续保存永久失败）
        if(prefs(ctx,id).contains("facts") && current.isEmpty()) return false
        if(current!=expected && (prefs(ctx,id).contains("facts") || current.map{it.text}!=expected.map{it.text})) return false
        update(ctx,id,next)
        return true
    }
    @Synchronized fun diary(ctx:Context,id:String?,input:String=""):List<String> {
        val p=prefs(ctx,id)
        val today=java.time.LocalDate.now()
          val floor=today.minusDays(29).toString()
          val days=p.getString("journal","").orEmpty().lines().filter { line ->
              if(line.length<12) return@filter false
              val key=line.take(10)
              if(key<floor) return@filter false
              val parsed=runCatching { java.time.LocalDate.parse(key) }.getOrNull()
              parsed!=null && parsed.year>=1970 && key<=today.toString()
          }
        if(input.isBlank()) return days.map { it.take(10)+"   ·   "+it.drop(11).substringBefore("  ")+" 次对话\n"+it.substringAfter("  ","") }
        val row=days.firstOrNull { it.startsWith(today.toString()) }.orEmpty().drop(11).split("  ")
        val count=(row.first().toIntOrNull() ?: 0)+1
        val point=input.trim().replace(Regex("\\s+")," ").take(40)
            .takeIf { it.length>=4 && Facts.valid(it) && !Facts.privateText(input.take(2048)) && !it.startsWith("记住") && !it.startsWith("記住") } ?: "随口聊了几句"
        val summary=(row.drop(1)+point).distinct().takeLast(3).joinToString("  ")
        val next=listOf("$today $count  $summary")+days.filterNot { it.startsWith(today.toString()) }
        p.edit { putString("journal",next.take(30).joinToString("\n")) }
        return next
    }
    @Synchronized fun clearDiary(ctx:Context,id:String?) { prefs(ctx,id).edit {remove("journal")} }
    fun clear(ctx: Context, id: String) { prefs(ctx,id).edit { clear() } }
    fun normalize(notes: String) = notes.lines().map { it.trim().take(60) }.filter { it.isNotEmpty() }
        .distinct().takeLast(40).joinToString("\n")
    /** 记忆注入的用户前缀：锁定优先、≤150 字；指代/归属类问题接入完整标题识别，避免误折叠主体。 */
    private val questionPronouns=Regex("""[他它牠祂]|喜欢什么|讨厌什么|生日|名字|叫什么|最爱|是谁""")
    private val specialPronouns=Regex("""[牠祂]""")
    private val prefixStrip=Regex("""^用户(不喜欢|喜欢|叫|的)?|^提到[:：]?""")
    /** 完整标题中的代词不作为独立主体折叠；其余主体仅在指代分支做保守折叠。 */
    private fun subjectOf(text:String,fold:Boolean):String {
        val raw=text.trim().replace(prefixStrip,"").trim()
        if(Facts.isCompleteTitle(raw) || Facts.isCompleteTitle(text)) return raw.lowercase()
        val s=if(fold) raw.replace(Regex("[牠祂]"),"它").replace("他","它") else raw
        return s.trim().lowercase()
    }
    private fun score(f:Fact,q:String,fold:Boolean):Int {
        val subject=subjectOf(f.text,fold)
        var s=0
        if(subject.length>=2 && q.contains(subject)) s+=100+subject.length
        if(Facts.isCompleteTitle(f.text) && q.contains(f.text.trim())) s+=60
        if(q.contains("喜欢") && f.kind in listOf("like","dislike")) s+=50
        if(q.contains("生日") && f.kind=="birthday") s+=50
        if(q.contains("名字") && f.kind=="name") s+=50
        return s
    }
    internal fun promptMemory(rows:List<Fact>,text:String,maxChars:Int=150):String {
        if(rows.isEmpty()) return ""
        val q=text.trim().take(512).lowercase()
        val referential=questionPronouns.containsMatchIn(q)
        val special=specialPronouns.containsMatchIn(q) || rows.any { specialPronouns.containsMatchIn(it.text) }
        // 保护分支：无上下文桥且问句与事实均不含牠/祂时跳过多余的主体折叠
        val hasBridge=referential && rows.any { subjectOf(it.text,false).length>=2 && q.contains(subjectOf(it.text,false)) }
        val fold=referential && (special || hasBridge)
        val ordered=if(!fold) rows.sortedBy { !it.locked }
            else rows.sortedWith(compareByDescending<Fact> { it.locked }
                .thenByDescending { score(it,q,fold) }.thenByDescending { it.updated })
        val out=StringBuilder()
        for(f in ordered) {
            val line=f.text.trim()
            if(line.isEmpty()) continue
            val cand=if(out.isEmpty()) line else "$out\n$line"
            if(cand.length<=maxChars) { out.setLength(0); out.append(cand) }
        }
        return out.toString()
    }
    fun prompt(ctx: Context, id: String?, text: String): String {
        val memory = promptMemory(facts(ctx,id), text)
        return if (memory.isBlank() || CloudChat.enabled) text else "关于用户的记忆：$memory\n$text"
    }

    fun greetings(ctx: Context,id: String?) = prefs(ctx,id).getBoolean("greet",false)
    fun enable(ctx: Context,id: String?, enabled: Boolean) {
        prefs(ctx,id).edit { putBoolean("greet",enabled) }
    }
    fun period(hour: Int) = when(hour) {
        in 7..11 -> "早安，今天有什么计划？" to "おはよう。今日は何をするの？"
        in 12..17 -> "下午好，要休息一下吗？" to "こんにちは。少し休まない？"
        in 18..21 -> "晚上好，今天过得怎么样？" to "こんばんは。今日はどうだった？"
        else -> null
    }
    fun greeting(ctx: Context,id: String?): Pair<String,String>? {
        if (!greetings(ctx,id)) return null
        val now = LocalDateTime.now()
        val line = period(now.hour) ?: return null
        val key = now.toLocalDate().toString() + line.first
        val p = prefs(ctx,id)
        if (p.getString("last","") == key) return null
        p.edit { putString("last",key) }
        return line
    }

    private val math = Regex("""(?:计算|算一下|算算)?\s*(-?\d{1,15}(?:\.\d{1,8})?)\s*([+*/×÷-])\s*(-?\d{1,15}(?:\.\d{1,8})?)\s*[=？?]?""")
    fun calculate(text: String): String? {
        val match = math.matchEntire(text.trim()) ?: return null
        val (left,op,right) = match.destructured
        val x = BigDecimal(left)
        val y = BigDecimal(right)
        return when (op) {
            "+" -> x+y
            "-" -> x-y
            "*","×" -> x*y
            else -> if (y.signum()==0) return "不能除以零" else x.divide(y, MathContext.DECIMAL64)
        }.stripTrailingZeros().toPlainString()
    }
    @Synchronized fun local(ctx: Context,id: String?,input: String): String? {
        calculate(input)?.let { return "计算结果为 $it" }
        if (input.startsWith("记住：") || input.startsWith("記住：")) {
            val note = input.substring(3).trim()
            if (note.isBlank()) return "请在冒号后写下要记住的内容"
            if(!Facts.valid(note)) return "请使用 60 字以内的非敏感内容"
            if(facts(ctx,id).count { it.locked }>=40) return "记忆已锁满，请先整理"
            save(ctx,id,memory(ctx,id)+"\n"+note.take(60))
            return "已保存在当前角色的本地记忆中"
        }
        if (input in listOf("查看记忆","查看記憶")) return memory(ctx,id).ifBlank { "当前角色还没有记忆" }
        if (input in listOf("现在几点","現在幾點","现在几点了","現在幾點了"))
            return java.time.LocalTime.now().format(java.time.format.DateTimeFormatter.ofPattern("HH:mm"))
        if (input in listOf("手机电量","手機電量","电量","電量","还剩多少电")) return battery(ctx)
        return null
    }
    fun battery(ctx: Context): String {
        val value = ctx.getSystemService(BatteryManager::class.java)?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
        return if (value != null && value in 0..100) "当前电量 $value%" else "无法读取当前电量"
    }
}
