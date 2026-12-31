package com.livetts.android.space

import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID

internal data class Fact(val text:String, val locked:Boolean=false, val source:String="manual",
    val id:String="f_"+UUID.randomUUID(),val kind:String="other",val key:String="$kind:$text",
    val created:Long=System.currentTimeMillis(),val updated:Long=created)
internal object Facts {
    private val sensitive=Regex("""(密码|密碼|验证码|驗證碼|银行卡|銀行卡|信用卡|身份证|身份證|身分證|护照号|護照號|手机号|手機號|电话号|電話號|社保|住址|家庭地址|工资|工資|存款|余额|餘額|病历|病歷|口令|银行账号|银行帐号|銀行帳號|銀行賬號|pin码|pass\s*word|passcode|passwd|\bpwd[0-9]*|bank\s*card|credit\s*card|debit\s*card|card\s*number|bank\s*account|account\s*number|phone\s*number|mobile\s*number|telephone\s*number|contact\s*number|verification\s*code|security\s*code|\bid\s*number|\bid\s*card|identification\s*number|passport|social\s*security|\bssn[0-9]*|\botp[0-9]*|routing\s*number|sort\s*code|\biban\b|\biban(?=[a-z]{2}\d)|home\s*address|street\s*address|salary|salaries|\bpin\s*(?:code|number)|[a-z0-9._%+\-]+@[a-z0-9.\-]+\.[a-z]{2,})|api[ _-]?key|bearer\s|sk-|token|密钥|金鑰|[0-9]{7}""",RegexOption.IGNORE_CASE)
    private val separator=Regex("""[\p{Z}\p{Cf}\p{P}\s]+""")
    /** 完整书名/标题判定（对齐鸿蒙 V3 MemoryRules）：成对『』与《》、「」、“” 同样视为完整标题。 */
    private val completeTitle=Regex("""^(?:《[^《》]+》|「[^「」]+」|『[^『』]+』|“[^“”]+”)$""")
    fun isCompleteTitle(text:String):Boolean=completeTitle.matches(text.trim())
    fun privateText(text:String):Boolean {
        val norm=java.text.Normalizer.normalize(text,java.text.Normalizer.Form.NFKC)
        return sensitive.containsMatchIn(norm) || sensitive.containsMatchIn(norm.replace(separator,""))
    }
    fun valid(s:String)=s.isNotBlank() && s.length<=60 && '\r' !in s && '\n' !in s && !privateText(s)
    fun encode(card:String,rows:List<Fact>):String {
        val a=JSONArray()
        rows.forEach { x -> a.put(JSONObject().put("text",x.text).put("locked",x.locked).put("id",x.id)
            .put("source",x.source).put("kind",x.kind).put("key",x.key).put("createdAt",x.created).put("updatedAt",x.updated)) }
        return JSONObject().put("schema","livetts.facts/1").put("cardId",card).put("facts",a).toString()
    }
    fun decode(card:String,raw:String,external:Boolean=true):List<Fact> {
        require(raw.length<=100000)
        val o=JSONObject(raw)
        require(o.get("schema")=="livetts.facts/1" && o.get("cardId")==card)
        val a=o.getJSONArray("facts")
        require(a.length()<=40)
        val ids=mutableSetOf<String>()
        val keys=mutableSetOf<String>()
        val limit=System.currentTimeMillis()+86400000
        return List(a.length()) {
            val x=a.getJSONObject(it)
            val id=x.get("id") as String
            val kind=x.get("kind") as String
            val key=x.get("key") as String
            val txt=x.get("text") as String
            val c=x.integer("createdAt")
            val u=x.integer("updatedAt")
            require(kind in listOf("name","like","dislike","birthday","date","habit","other"))
            require(id.matches(Regex("f_[a-zA-Z0-9_-]{1,48}")) && ids.add(id))
            require(key.startsWith("$kind:") && key.length<=160 && keys.add(key))
            if(external) require(valid(txt) && c in 0..limit && u in 0..limit)
            Fact(txt,x.opt("locked")==true,if(external) "import" else x.optString("source","manual"),id,kind,key,c,u)
        }
    }
    fun merge(old:List<Fact>,lines:List<String>):List<Fact> {
        val list=lines.distinct().map { s -> old.find { it.text==s } ?: Fact(s) }
        return if(list.size<=40) list else {
            val pinned=list.filter { it.locked }
            pinned+list.filterNot { it.locked }.takeLast(40-pinned.size)
        }
    }
}
