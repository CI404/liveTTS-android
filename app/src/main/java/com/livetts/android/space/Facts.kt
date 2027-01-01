package com.livetts.android.space

import org.json.JSONArray
import org.json.JSONObject
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

internal data class Fact(val text:String, val locked:Boolean=false, val source:String="manual",
    val id:String="f_"+UUID.randomUUID(),val kind:String="other",val key:String="$kind:$text",
    val created:Long=System.currentTimeMillis(),val updated:Long=created)
    /** 载入报告：不合规键被规范化、敏感条目被隔离、外部键被保留时用于显式提示，绝不静默删除原有数据。 */
    internal data class FactsReport(val sanitizedKeys:Int=0,val isolatedRows:Int=0,val foreignKeys:Int=0,val message:String?=null)
    /** 解码结果：行与验证报告绑定返回，预览与提交共用同一份结果（不依赖全局可变状态）。 */
    internal data class DecodedFacts(val rows:List<Fact>, val report:FactsReport)
internal object Facts {
    private val sensitive=Regex("""(密码|密碼|验证码|驗證碼|银行卡|銀行卡|信用卡|身份证|身份證|身分證|护照号|護照號|手机号|手機號|电话号|電話號|社保|住址|家庭地址|地址|工资|工資|存款|余额|餘額|病历|病歷|口令|银行账号|银行帐号|銀行帳號|銀行賬號|pin码|pass\s*word|passcode|passwd|\bpwd[0-9]*|bank\s*card|credit\s*card|debit\s*card|card\s*number|bank\s*account|account\s*number|phone\s*number|mobile\s*number|telephone\s*number|contact\s*number|verification\s*code|security\s*code|\bid\s*number|\bid\s*card|identification\s*number|passport|social\s*security|\bssn[0-9]*|\botp[0-9]*|\bcvv[0-9]*\b|routing\s*number|sort\s*code|\biban\b|\biban(?=[a-z]{2}\d)|home\s*address|street\s*address|\baddress\b|salary|salaries|\bpin\s*(?:code|number)|api[ _-]?key|bearer\s|sk-|\btoken\b|[a-z0-9._%+\-]+@[a-z0-9.\-]+\.[a-z]{2,}|密钥|金鑰|[0-9]{7})""",RegexOption.IGNORE_CASE)
    private val separator=Regex("""[\p{Z}\p{Cf}\p{P}\s]+""")
    /** 保留 @ 供 leet 映射（@→a），对齐鸿蒙 SENSITIVE_SEP_KEEP_LEET_RE。 */
    private val separatorKeepAt=Regex("""[\p{Z}\p{Cf}\p{P}\s&&[^@]]+""")
    private val leet=mapOf('0' to 'o','1' to 'i','3' to 'e','4' to 'a','5' to 's','7' to 't','@' to 'a')
    private fun foldLeet(s:String)=s.map { leet[it] ?: it }.joinToString("")
    /** 对齐鸿蒙 MemoryTypes：NFKC 归一、去零宽/格式符、大小写无关。 */
    private fun normalizeSensitive(text:String):String =
        Normalizer.normalize(text.lowercase(),Normalizer.Form.NFKC).filter { it.category!=CharCategory.FORMAT }
    /** 完整书名/标题判定（对齐鸿蒙 V3 MemoryRules）：成对『』与《》、「」、“” 同样视为完整标题。 */
    private val completeTitle=Regex("""^(?:《[^《》]+》|「[^「」]+」|『[^『』]+』|“[^“”]+”)$""")
    fun isCompleteTitle(text:String):Boolean=completeTitle.matches(text.trim())
    fun privateText(text:String):Boolean {
        if(text.isEmpty()) return false
        val norm=normalizeSensitive(text)
        if(sensitive.containsMatchIn(norm)) return true
        val compact=norm.replace(separator,"")
        if(compact.isNotEmpty() && (sensitive.containsMatchIn(compact) || sensitive.containsMatchIn(foldLeet(compact)))) return true
        val keepAt=foldLeet(norm.replace(separatorKeepAt,""))
        if(keepAt.isNotEmpty() && sensitive.containsMatchIn(keepAt)) return true
        // 连续单字符片段拼接（对齐鸿蒙 N05g：p a s s w o r d / 手 机 号）
        val parts=compact.split(Regex("""\s+"""))
        var i=0
        while(i<parts.size) {
            if(parts[i].length!=1) {i++;continue}
            var j=i
            while(j+1<parts.size && parts[j+1].length==1) j++
            val run=(i..j).joinToString("") {parts[it]}
            val cands=mutableListOf(run)
            if(i>0 && parts[i-1].length>1) cands.add(parts[i-1]+run)
            if(j+1<parts.size && parts[j+1].length>1) cands.add(run+parts[j+1])
            if(cands.any { sensitive.containsMatchIn(it) || sensitive.containsMatchIn(foldLeet(it)) }) return true
            i=j+1
        }
        return false
    }
    fun valid(s:String)=s.isNotBlank() && s.length<=60 && '\r' !in s && '\n' !in s && !privateText(s)
    fun safeKey(kind:String,text:String):Boolean {
        val key="$kind:$text"
        return valid(text) && key.length<=160 && !privateText(key)
    }
    private val kinds=listOf("name","like","dislike","birthday","date","habit","other")
    private val idRe=Regex("""f_[a-zA-Z0-9_-]{1,48}""")
    private const val MAX_TIME=253402300799999L
    /** 最近一次载入的信息报告（仅提示用；导入是否成功由调用方持有的 DecodedFacts 决定）。 */
    @Volatile var lastReport:FactsReport?=null
        private set
    fun encode(card:String,rows:List<Fact>):String {
        require(rows.size<=40)
        val a=JSONArray()
        rows.forEach { x ->
            // 键允许两种合法形态：Android 规范键 kind:text，或鸿蒙合法短键（如 like:茶）。
            // 两种都必须不含敏感信息——导出即校验，敏感键绝不落盘。
            val okKey=(x.key==x.kind+":"+x.text) ||
                (x.key.startsWith(x.kind+":") && x.key.length<=160 && !privateText(x.key))
            require(x.kind in kinds && x.id.matches(idRe) && valid(x.text) && okKey &&
                x.created in 0..MAX_TIME && x.updated in 0..MAX_TIME) {
                "记忆包含敏感信息或格式不合规，未导出" }
            a.put(JSONObject().put("text",x.text).put("locked",x.locked).put("id",x.id)
                .put("source",x.source).put("kind",x.kind).put("key",x.key).put("createdAt",x.created).put("updatedAt",x.updated))
        }
        return JSONObject().put("schema","livetts.facts/1").put("cardId",card).put("facts",a).toString()
    }
    fun decode(card:String,raw:String,external:Boolean=true):List<Fact> = decodeWithReport(card,raw,external).rows
    fun decodeWithReport(card:String,raw:String,external:Boolean=true):DecodedFacts {
        require(raw.length<=100000)
        val o=JSONObject(raw)
        require(o.get("schema")=="livetts.facts/1" && o.get("cardId")==card)
        val a=o.getJSONArray("facts")
        require(a.length()<=40)
        val ids=mutableSetOf<String>()
        val keys=mutableSetOf<String>()
        val limit=System.currentTimeMillis()+86400000
            val rows=mutableListOf<Fact>()
            var sanitized=0
            var isolated=0
            var foreign=0
        for(i in 0 until a.length()) {
            val x=a.getJSONObject(i)
            val id=x.get("id") as String
            val kind=x.get("kind") as String
            val key=x.get("key") as String
            val txt=x.get("text") as String
            val c=x.integer("createdAt")
            val u=x.integer("updatedAt")
            require(kind in kinds && id.matches(idRe) && ids.add(id) && c in 0..limit && u in 0..limit)
            if(!valid(txt)) {
                require(!external) { "记忆正文含敏感信息或格式不合规，未导入" }
                isolated++
                continue
            }
            // 键分三类：① Android 规范键（与正文一致）② 鸿蒙合法短键/外部键（非敏感、
            //   前缀与 kind 一致）→ 原样保留，导出可回传鸿蒙 ③ 敏感/超长键 → 规范化为
            //   安全键。只有③计入 sanitized；②绝不作为拒绝理由（对齐鸿蒙兼容）。
            val canonical="$kind:$txt"
            val keySensitive=privateText(key) || key.length>160
            val foreignOk=!keySensitive && key.startsWith("$kind:") && key.drop(kind.length+1).isNotBlank()
            val useKey=when {
                !keySensitive && key==canonical -> canonical
                foreignOk -> { foreign++; key }
                else -> { sanitized++; canonical }
            }
            require(useKey.length<=160 && keys.add(useKey))
            rows.add(Fact(txt,x.opt("locked")==true,if(external) "import" else x.optString("source","manual"),
                id,kind,useKey,c,u))
        }
        val parts=mutableListOf<String>()
        if(sanitized>0) parts.add("$sanitized 条不合规键已规范为安全键")
        if(isolated>0) parts.add("$isolated 条敏感内容已隔离")
        if(foreign>0) parts.add("$foreign 条沿用外部记忆键")
        val report=FactsReport(sanitized,isolated,foreign,
            if(parts.isNotEmpty()) "记忆中有 "+parts.joinToString("、")+"；原文件未被修改" else null)
        lastReport=report
        return DecodedFacts(rows,report)
    }
    fun merge(old:List<Fact>,lines:List<String>):List<Fact> {
        val list=lines.filter { valid(it) && safeKey("other",it) }.distinct().map { s -> old.find { it.text==s } ?: Fact(s) }
        return if(list.size<=40) list else {
            val pinned=list.filter { it.locked }
            pinned+list.filterNot { it.locked }.takeLast(40-pinned.size)
        }
    }
}

/**
 * 今日简报的「重要日子」（DS-14，对齐鸿蒙 `DailyBriefing.occasions` / `lines`）。
 *
 * 数据来源：当前角色的事实记忆（`Companion.facts`）里 kind=birthday 的生日，以及 kind=date 的
 * 重要日子（文本形如「用户的考试是6月5日」「用户生日是6月1日」「用户的结婚纪念日是2001年5月1日」）。
 * 这些条目可由 B1 规则/LLM 抽取（「我生日是6月1日」「我的考试是6月5日」…）或手动编辑产生；
 * 只读事实，不写日记、不注册通知、不联网。
 *
 * 日期规则（与鸿蒙一致）：
 *  - 生日 / 结婚纪念日 / 纪念日 每年重复；
 *  - 考试 / 面试 / 体检 / 答辩 / 出差 / 旅行 / 搬家 / 毕业 / 报到 / 入职 / 开学 只在当年生效
 *    （写了年份按年份；没写年份按事实创建年份）；
 *  - 支持阿拉伯数字与中文数字月份/日期（如「六月一日」）；
 *  - 2 月 30 日这类不存在的日期、未来年份不命中；同一天多个同类标签只列一次。
 */
internal object DailyBriefing {
    private val occasionRe = Regex(
        "^用户的?(生日|结婚纪念日|纪念日|考试|面试|体检|答辩|出差|旅行|搬家|毕业|报到|入职|开学)是" +
            "(?:(\\d{4})年)?([0-9一二三四五六七八九十]{1,3})月([0-9一二三四五六七八九十]{1,3})日$"
    )
    private val chineseRe = Regex("^(?:[一二三]?十[一二三四五六七八九]?|[一二三四五六七八九])$")

    /** 阿拉伯数字或中文数字（一…三十一）；非法返回 -1。 */
    fun calendarNumber(value: String): Int {
        if (Regex("^\\d+$").matches(value)) return value.toIntOrNull() ?: -1
        if (!chineseRe.matches(value)) return -1
        val digits = "零一二三四五六七八九"
        val parts = value.split("十")
        if (parts.size == 1) return digits.indexOf(value)
        val tens = if (parts[0].isNotEmpty()) digits.indexOf(parts[0]) else 1
        val ones = digits.indexOf(parts[1])
        return tens * 10 + ones
    }

    /** 今天命中的重要日子标签（按事实顺序、去重）；没有返回空列表。 */
    fun occasions(facts: List<Fact>, today: LocalDate): List<String> {
        val result = mutableListOf<String>()
        var birthday: Fact? = null
        for (f in facts) {
            if (f.kind != "birthday") continue
            val cur = birthday
            if (cur == null || (f.locked && !cur.locked) || (f.locked == cur.locked && f.updated > cur.updated)) birthday = f
        }
        for (f in facts) {
            if (f.kind != "date" && (birthday == null || f.id != birthday!!.id)) continue
            val m = occasionRe.matchEntire(f.text.trim()) ?: continue
            val label = m.groupValues[1]
            if (calendarNumber(m.groupValues[3]) != today.monthValue || calendarNumber(m.groupValues[4]) != today.dayOfMonth) continue
            val annual = label == "生日" || label.endsWith("纪念日")
            val yearText = m.groupValues[2]
            val year = if (yearText.isNotEmpty()) (yearText.toIntOrNull() ?: -1)
                else Instant.ofEpochMilli(f.created).atZone(ZoneId.systemDefault()).year
            if (year < 0 || year > today.year) continue
            if (!annual && year != today.year) continue
            if (yearText.isNotEmpty()) {
                // 2 月 30 日这类不存在的日期会溢出到别的月份 → 跳过
                val date = runCatching { LocalDate.of(year, today.monthValue, today.dayOfMonth) }.getOrNull() ?: continue
                if (date.monthValue != today.monthValue) continue
            }
            if (label !in result) result.add(label)
        }
        return result
    }

    /** 今日简报的一行文案：「今天是你的生日、纪念日」；没有命中返回空串。 */
    fun line(facts: List<Fact>, today: LocalDate): String {
        val o = occasions(facts, today)
        return if (o.isEmpty()) "" else "今天是你的" + o.joinToString("、")
    }
}
