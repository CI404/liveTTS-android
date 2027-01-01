package com.livetts.android.core

import androidx.core.content.edit
import android.content.Context
import android.content.SharedPreferences
import android.os.BatteryManager
import org.json.JSONArray
import org.json.JSONObject
import java.math.BigDecimal
import java.math.MathContext
import java.time.LocalDateTime
import com.livetts.android.PersonaEdit
import com.livetts.android.space.Fact
import com.livetts.android.space.Facts

internal object Companion {
    /** 记忆文件损坏或含不合规内容时的显式提示（不删旧数据、不静默覆盖）。 */
    @Volatile var lastFactsError:String?=null
        private set
    /**
     * 最近一次与业务入口（Companion.*）一起传入的应用 Context。
     *
     * Dialogue.record 没有 Context 参数，而「最近对话落盘 + 记忆抽取」只能写本机偏好，
     * 所以在 prefs() 里顺手记住应用 Context（每次调用都刷新，生产里始终是同一个 app context）。
     * 测试里未绑定 Context 时 onTurnRecorded 直接跳过，不会写盘。
     */
    @Volatile private var appContext: Context? = null
    private fun prefs(ctx: Context, id: String?): SharedPreferences {
        appContext = ctx.applicationContext ?: ctx
        return ctx.getSharedPreferences("companion_" + (id ?: ".builtin"), Context.MODE_PRIVATE)
    }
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
        val todayKey=today.toString()
        val lines=p.getString("journal","").orEmpty().lines().filter { it.isNotBlank() }
        fun dayOf(line:String):java.time.LocalDate? =
            if(line.length<12) null
            else runCatching { java.time.LocalDate.parse(line.take(10)) }.getOrNull()
        // 只显示当前时区的最近 30 天（含今天）；与解析后的日期比较（不靠字符串比较），
        // 1969/+10000 越界或 2026-02-30 这类不存在的日期解析失败/被拒，不显示也不崩溃。
        val floor=today.minusDays(29)
        val days=lines.filter { line ->
            val parsed=dayOf(line) ?: return@filter false
            parsed.year>=1970 && !parsed.isAfter(today) && !parsed.isBefore(floor)
        }
        if(input.isBlank()) return days.map { it.take(10)+"   ·   "+it.drop(11).substringBefore("  ")+" 次对话\n"+it.substringAfter("  ","") }
        val row=days.firstOrNull { it.startsWith(todayKey) }.orEmpty().drop(11).split("  ")
        val count=(row.first().toIntOrNull() ?: 0)+1
        val point=input.trim().replace(Regex("\\s+")," ").take(40)
            .takeIf { it.length>=4 && Facts.valid(it) && !Facts.privateText(input.take(2048)) && !it.startsWith("记住") && !it.startsWith("記住") } ?: "随口聊了几句"
        val summary=(row.drop(1)+point).distinct().takeLast(3).joinToString("  ")
        // 写回时只按产品规则清理超过 30 天的旧行；以下两类行原样保留、不在界面显示：
        //  - 未来日期的合法行：向西跨时区时“昨天写的日记”会短暂落到未来日期（如东京 12-29 写给洛杉矶的 12-28），
        //    绝不能因为一次写入就静默丢弃，等当地日期追上后照常显示；
        //  - 无法解析/1970 前的损坏行：不静默丢弃（详情页/清空日记仍可处理），也不参与计数与摘要。
        val keep=lines.filter { line ->
            val parsed=dayOf(line)
            if(parsed==null) return@filter true
            if(parsed.year<1970) return@filter true
            parsed.isAfter(today)
        }
        val next=listOf("$today $count  $summary")+days.filterNot { it.startsWith(todayKey) }+keep
        p.edit { putString("journal",next.joinToString("\n")) }
        return next
    }
    @Synchronized fun clearDiary(ctx:Context,id:String?) { prefs(ctx,id).edit {remove("journal")} }
    fun clear(ctx: Context, id: String) { prefs(ctx,id).edit { clear() } }
    fun normalize(notes: String) = notes.lines().map { it.trim().take(60) }.filter { it.isNotEmpty() }
        .distinct().takeLast(40).joinToString("\n")

    // ------------------------------------------------------------------
    // 最近对话（DS-14）：companion_<card> 偏好里的 "chat" 键，按角色隔离，最多 20 轮
    // ------------------------------------------------------------------
    const val RECENT_KEY = "chat"
    const val RECENT_MAX_TURNS = 20
    const val RECENT_MAX_CHARS = 120

    /** 只读：当前角色保存在本机的最近对话（损坏时返回空列表，不删除原文）。 */
    fun recentChat(ctx: Context, id: String?): List<Dialogue.Turn> =
        RecentChatCodec.decode(prefs(ctx, id).getString(RECENT_KEY, null))

    /** 追加一轮到最近对话；损坏的旧值先隔离到 chat_quarantine 再写新值（不静默丢弃）。 */
    @Synchronized fun appendRecent(ctx: Context, id: String?, turn: Dialogue.Turn) {
        val p = prefs(ctx, id)
        val existing = p.getString(RECENT_KEY, null)
        val decoded = RecentChatCodec.decodeResult(existing)
        val next = RecentChatCodec.append(decoded.turns, turn)
        p.edit {
            if (existing != null && !decoded.ok) putString("chat_quarantine", existing)
            putString(RECENT_KEY, RecentChatCodec.encode(next))
        }
    }

    /** 只移除当前角色的 "chat" 键（记忆/日记/状态/人设覆盖等其它键一律保留）。 */
    @Synchronized fun clearRecent(ctx: Context, id: String?) { prefs(ctx, id).edit { remove(RECENT_KEY) } }

    // ------------------------------------------------------------------
    // 人设本机覆盖（DS-14）：companion_<card> 偏好里的 "persona_override" 键
    // 不改角色卡目录内的 persona.txt / manifest.json；删卡时随 Companion.clear 一起清除。
    // ------------------------------------------------------------------
    fun personaOverride(ctx: Context, id: String?): String? =
        prefs(ctx, id).getString("persona_override", null)?.trim()?.takeIf { it.isNotEmpty() }
    fun savePersonaOverride(ctx: Context, id: String?, text: String) {
        prefs(ctx, id).edit { putString("persona_override", text) }
    }
    fun clearPersonaOverride(ctx: Context, id: String?) { prefs(ctx, id).edit { remove("persona_override") } }

    /**
     * 每轮对话记录后的统一钩子（Dialogue.record 调用）：
     *  1) 最近对话落盘（只写本机偏好）；
     *  2) B1 记忆抽取：默认仅本地规则（0 额外模型调用）；若注入了 LLM 生成器则放后台线程，不阻塞对话。
     * 全部失败静默，绝不影响本轮对话。
     */
    fun onTurnRecorded(id: String?, turn: Dialogue.Turn) {
        val ctx = appContext ?: return
        runCatching { appendRecent(ctx, id, turn) }
        val input = turn.user
        if (input.isBlank()) return
        // 「记住：xxx」已由 Companion.local 显式保存，不再重复抽取
        if (input.startsWith("记住：") || input.startsWith("記住：")) return
        val gen = MemoryExtractor.generator
        if (gen == null) runCatching { MemoryExtractor.processTurn(ctx, id, input, null) }
        else MemoryExtractor.processTurnAsync(ctx, id, input, gen)
    }

    /**
     * 把抽取出的候选事实并进当前角色的记忆（DS-14 / B1）。
     *
     * 安全边界（与手动编辑/导入共用同一套 Facts 校验）：
     *  - 磁盘已有 facts 但解码失败（损坏）→ 不写、不覆盖，返回 0 并保留原数据；
     *  - 逐条走 Facts.valid / 敏感词 / kind / id / key 校验；不合规直接跳过；
     *  - 按 text 与 key 去重（已有条目原样保留，不刷新、不覆盖）；
     *  - 上限 40 条：满了就不再新增，绝不淘汰/覆盖已有（尤其是锁定）条目；
     *  - 写盘前先 Facts.encode 行级校验 + 回读 decode；写 facts 与 memory 两个键，不重置对话上下文。
     * @return 实际新增条数（失败/无新增均为 0）
     */
    @Synchronized fun applyExtracted(ctx: Context, id: String?, candidates: List<Fact>, now: Long = System.currentTimeMillis()): Int {
        if (candidates.isEmpty()) return 0
        val p = prefs(ctx, id)
        val existingRaw = p.getString("facts", null)
        val base: List<Fact> = if (existingRaw != null) {
            try {
                Facts.decode(cardKey(id), existingRaw, false)
            } catch (_: Exception) {
                lastFactsError = "记忆文件损坏，已保留原数据；本次未写入自动提取"
                return 0
            }
        } else facts(ctx, id)
        val merged = base.toMutableList()
        val texts = merged.map { it.text }.toMutableSet()
        val keys = merged.map { it.key }.toMutableSet()
        val ids = merged.map { it.id }.toMutableSet()
        var added = 0
        for (c in candidates) {
            if (merged.size >= 40) break
            if (!candidateOk(c)) continue
            if (c.text in texts || c.key in keys || c.id in ids) continue
            val row = c.copy(locked = false, created = now, updated = now)
            merged.add(row); texts.add(row.text); keys.add(row.key); ids.add(row.id); added++
        }
        if (added == 0) return 0
        return try {
            val raw = Facts.encode(cardKey(id), merged)
            Facts.decode(cardKey(id), raw, false)
            p.edit {
                putString("facts", raw)
                putString("memory", merged.joinToString("\n") { it.text })
            }
            lastFactsError = Facts.lastReport?.message
            added
        } catch (e: Exception) {
            lastFactsError = e.message ?: "自动记忆未保存"
            0
        }
    }
    private val factKinds = listOf("name","like","dislike","birthday","date","habit","other")
    private val factIdRe = Regex("f_[a-zA-Z0-9_-]{1,48}")
    private fun candidateOk(c: Fact): Boolean {
        if (c.kind !in factKinds) return false
        if (!Facts.valid(c.text)) return false
        if (!factIdRe.matches(c.id)) return false
        if (Facts.privateText(c.key) || c.key.length > 160) return false
        return c.key == c.kind + ":" + c.text || c.key.startsWith(c.kind + ":")
    }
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
        PersonaEdit.applyOnTurn(ctx, id)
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
        PersonaEdit.applyOnTurn(ctx, id)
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

/**
 * B1 记忆抽取（DS-14）：对齐鸿蒙 `MemoryRules` 的 `llmPrompt` / `parseLlmCandidates` /
 * `factFromLlm` / `extractCandidates`（规则）/ `extractWithLlm`。
 *
 * 全部是纯函数：不读写磁盘、不调用模型。LLM 路径由调用方注入 `invoke: (prompt) -> 原始回复`；
 * 不注入（默认）时就是纯本地规则抽取 —— 与鸿蒙默认链路一致（0 额外模型调用、离线可用）。
 * 隐私：输入命中敏感词规则时绝不调用 `invoke`（生成器可能是云端/外部模型）。
 */
internal object MemoryExtraction {
    const val MAX_INPUT_CHARS = 400
    const val MAX_CANDIDATES = 12
    const val MAX_FACT_CHARS = 60
    const val MAX_PAYLOAD_CHARS = 24
    private val NOISE = listOf("你","妳","您","他","她","它","什么","啥","这个","那个","这样","那样","吗","嘛","呢","怎样","如何","一下")
    private val NOISE_RE = Regex("什么|啥|吗$|呢$|^(你|您|他|她|它|不|没|别)")
    private val HABIT_RE = Regex("^(习惯|经常|总是|通常|一般|偏爱|偏好|平时)")
    private val USER_PREFIX_RE = Regex("^用户(叫|喜欢|不喜欢|生日是|习惯|经常|总是|通常|一般|偏爱|偏好|平时)?")

    fun cleanInput(text: String): String {
        var s = text.replace('\u3000', ' ').trim()
        if (s.length > MAX_INPUT_CHARS) s = s.substring(0, MAX_INPUT_CHARS)
        return s
    }

    /** 给 LLM 的抽取提示词（一行 JSON 数组；无事实时 []）。逐字对齐鸿蒙 `MemoryRules.llmPrompt`。 */
    fun llmPrompt(userText: String): String =
        "你是记忆抽取器。从用户这句话里抽取值得长期记住的、关于用户本人的事实。\n" +
            "只输出一个 JSON 数组，每项 {\"kind\":\"...\",\"value\":\"...\"}，没有就输出 []。\n" +
            "kind 只能是 name（称呼）/ like（喜欢）/ dislike（不喜欢）/ birthday（生日）/ date（重要日子）/ habit（习惯偏好）。\n" +
            "不要抽取密码、验证码、证件、银行卡、手机号、住址、工资等敏感信息；不要编造。\n" +
            "用户：" + cleanInput(userText)

    fun normalizeKind(kind: String): String {
        val k = kind.trim().lowercase()
        return when (k) {
            "preference", "prefer" -> "like"
            "name", "like", "dislike", "birthday", "date", "habit" -> k
            else -> ""
        }
    }

    /** 与鸿蒙 `MemoryRules.hashKey` 同一算法（h=7; h=(h*31+code)%2147483647; base36）。 */
    fun hashKey(s: String): String {
        var h = 7L
        for (ch in s) h = (h * 31 + ch.code) % 2147483647L
        return java.lang.Long.toString(h, 36)
    }

    private fun clamp(text: String, max: Int): String = if (text.length <= max) text else text.substring(0, max)

    private fun isNoisePayload(payload: String): Boolean {
        if (payload.isEmpty()) return true
        if (payload in NOISE) return true
        return NOISE_RE.containsMatchIn(payload)
    }

    /** 清洗抽出来的值：去首尾标点/助词、压缩空白；返回空串表示不可用。 */
    fun cleanPayload(raw: String, maxChars: Int = MAX_PAYLOAD_CHARS): String {
        var s = raw.trim()
        s = s.replace(Regex("^[的地得\\s:：]+"), "")
        s = s.replace(Regex("\\s+"), " ")
        s = s.replace(Regex("[了啊呀吧呢啦嘛哈哟喔哦~～]+$"), "")
        s = s.replace(Regex("[，,、。.!！?？;；:：]+$"), "")
        s = s.trim()
        val cap = if (maxChars > 0) maxChars else MAX_PAYLOAD_CHARS
        if (s.length > cap) s = s.substring(0, cap).trim()
        if (isNoisePayload(s)) return ""
        return s
    }

    fun cleanName(raw: String): String {
        var s = raw.trim()
        s = s.replace(Regex("(今年|现在|住在|来自|喜欢|爱吃|爱喝|的|是|已经|刚|在读).*$"), "").trim()
        s = s.replace(Regex("[了啊呀吧呢啦嘛哈哟喔哦~～]+$"), "").trim()
        if (s.isEmpty() || s.length > 12) return ""
        if (s in NOISE || Regex("什么|啥|吗|呢").containsMatchIn(s)) return ""
        return s
    }

    private val dateFull = Regex("([0-9]{1,4})\\s*[年/.\\-]\\s*([0-9]{1,2})\\s*[月/.\\-]\\s*([0-9]{1,2})\\s*[日号]?")
    private val dateMd = Regex("([0-9一二三四五六七八九十]{1,3})\\s*月\\s*([0-9一二三四五六七八九十]{1,3})\\s*[日号]?")

    /** 从一段话里抽日期表达式（归一成「5月1日」「2001年5月1日」）；没有返回空串。 */
    fun extractDateToken(text: String): String {
        val full = dateFull.find(text)
        if (full != null) {
            val y = full.groupValues[1].toIntOrNull() ?: -1
            val m = full.groupValues[2].toIntOrNull() ?: -1
            val d = full.groupValues[3].toIntOrNull() ?: -1
            if (m in 1..12 && d in 1..31) {
                return if (full.groupValues[1].length >= 3 || full.value.contains('年')) "${y}年${m}月${d}日" else ""
            }
            return ""
        }
        val md = dateMd.find(text) ?: return ""
        return md.groupValues[1] + "月" + md.groupValues[2] + "日"
    }

    private fun push(
        out: MutableList<Fact>, kind: String, payload: String, text: String,
        source: String, now: Long,
    ) {
        val p = payload.trim()
        if (p.isEmpty()) return
        val body = clamp(text, MAX_FACT_CHARS)
        if (body.isEmpty() || Facts.privateText(body) || Facts.privateText(p)) return
        val key = "$kind:" + p.lowercase()
        if (key.length > 160 || Facts.privateText(key)) return
        if (out.any { it.key == key }) return
        out.add(Fact(body, false, source, "f_" + hashKey(key), kind, key, now, now))
    }

    private fun pushParsed(out: MutableList<Fact>, f: Fact) {
        if (out.any { it.key == f.key }) return
        out.add(f)
    }

    /** 把 LLM 给的 kind/value 归一成候选事实；不合规/敏感返回 null。对齐鸿蒙 `factFromLlm`。 */
    fun fromLlm(kindRaw: String, valueRaw: String, now: Long): Fact? {
        val kind = normalizeKind(kindRaw)
        if (kind.isEmpty()) return null
        var value = valueRaw.trim()
        if (value.startsWith("用户")) value = value.replace(USER_PREFIX_RE, "").trim()
        value = cleanPayload(value)
        if (value.isEmpty()) return null
        val text = when (kind) {
            "name" -> "用户叫$value"
            "like" -> "用户喜欢$value"
            "dislike" -> "用户不喜欢$value"
            "birthday" -> "用户生日是$value"
            "date" -> "用户提到：$value"
            "habit" -> if (HABIT_RE.containsMatchIn(value)) "用户$value" else "用户习惯：$value"
            else -> ""
        }
        if (text.isEmpty() || !Facts.valid(text)) return null
        val key = "$kind:" + value.lowercase()
        if (key.length > 160 || Facts.privateText(key)) return null
        return Fact(text, false, "llm", "f_" + hashKey(key), kind, key, now, now)
    }

    /**
     * 解析 LLM 返回的 JSON 数组 `[{"kind":"like","value":"猫"}]`；解析失败再按行 `kind:value` 兜底。
     * 输出仍会做敏感词/噪声过滤与长度上限（最多 12 条，同 key 去重）。
     */
    fun parseLlmCandidates(raw: String?, now: Long = 0L): List<Fact> {
        val t = if (now > 0) now else System.currentTimeMillis()
        val out = mutableListOf<Fact>()
        if (raw == null) return out
        val text = raw.replace(Regex("```(?:json)?", RegexOption.IGNORE_CASE), "").replace("```", "").trim()
        if (text.isEmpty()) return out
        val left = text.indexOf('[')
        val right = text.lastIndexOf(']')
        if (left >= 0 && right > left) {
            try {
                val arr = JSONArray(text.substring(left, right + 1))
                var i = 0
                while (i < arr.length() && i < MAX_CANDIDATES) {
                    val item = arr.optJSONObject(i)
                    if (item != null) {
                        val kind = item.optString("kind", "")
                        val value = when {
                            item.opt("value") is String -> item.optString("value")
                            item.opt("text") is String -> item.optString("text")
                            else -> ""
                        }
                        fromLlm(kind, value, t)?.let { pushParsed(out, it) }
                    }
                    i++
                }
                if (out.isNotEmpty()) return out
            } catch (_: Exception) { /* 落到行解析兜底 */ }
        }
        for (line0 in text.split(Regex("\\r?\\n")).take(MAX_CANDIDATES)) {
            val line = line0.replace(Regex("^[\\s\\-*]+"), "").trim()
            val c1 = line.indexOf(':')
            val c2 = if (c1 >= 0) c1 else line.indexOf('：')
            if (c2 <= 0) continue
            val kindRaw = line.substring(0, c2).trim()
            val valRaw = line.substring(c2 + 1).trim()
            fromLlm(kindRaw, valRaw, t)?.let { pushParsed(out, it) }
        }
        return out
    }

    private fun addAll(
        re: Regex, sentence: String, out: MutableList<Fact>, kind: String,
        builder: (String) -> String, source: String, now: Long, limit: Int = 8,
    ) {
        var n = 0
        for (m in re.findAll(sentence)) {
            if (n >= limit) break
            n++
            val payload = cleanPayload(m.groupValues.getOrNull(1).orEmpty())
            if (payload.isEmpty()) continue
            var body = builder(payload)
            if (!body.startsWith("用户")) body = "用户$body"
            push(out, kind, payload, body, source, now)
        }
    }

    private fun extractSentence(sentence: String, out: MutableList<Fact>, source: String, now: Long) {
        if (sentence.isBlank()) return
        // 1) 称呼：我叫X / 我的名字是X / 你可以叫我X / my name is X
        Regex("我(?:叫|的名字(?:是|叫)?)\\s*([\\u4e00-\\u9fa5A-Za-z·]{1,14})").find(sentence)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotEmpty()) push(out, "name", name, "用户叫$name", source, now)
        }
        Regex("你(?:可以|以后|就|直接|平时|一直)?(?:就|直接)?叫我\\s*([\\u4e00-\\u9fa5A-Za-z·]{1,14})").find(sentence)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotEmpty()) push(out, "name", name, "用户叫$name", source, now)
        }
        Regex("(?:my name is|call me)\\s+([A-Za-z][A-Za-z .'\\-]{0,20})", RegexOption.IGNORE_CASE).find(sentence)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotEmpty()) push(out, "name", name, "用户叫$name", source, now)
        }
        // 2) 生日（必须在通用「重要日子」之前）
        Regex("(?:我的?生日|(?:^|[，,])\\s*生日)\\s*(?:是|在|为|：|:)?\\s*([0-9一二三四五六七八九十][^，,；;。！？\\n]{1,23})").find(sentence)?.let { m ->
            val date = extractDateToken(m.groupValues[1])
            if (date.isNotEmpty()) push(out, "birthday", date, "用户生日是$date", source, now)
        }
        // 3) 不喜欢（先于「喜欢」跑）
        addAll(
            Regex("我(?:也|很|最|特别|比较|真的|一直|挺|超级)?(?:不喜欢|讨厌|不爱吃|不爱喝|不爱看|不爱听|不爱玩|受不了)(?:吃|喝|看|听|玩|去|做)?\\s*([^，。！？,!?；;:：\\n]{1,24})"),
            sentence, out, "dislike", { "不喜欢$it" }, source, now,
        )
        addAll(
            Regex("\\bi\\s+(?:really\\s+)?(?:don't|do not)\\s+(?:like|love)\\s+([^.,!?;:\\n]{1,30})", RegexOption.IGNORE_CASE),
            sentence, out, "dislike", { "不喜欢$it" }, source, now,
        )
        // 4) 喜欢
        addAll(
            Regex("我(?:也|还|又|很|最|超|超级|特别|比较|非常|真的|一直|挺|更|平时|平时也)?喜欢(?:吃|喝|看|听|玩|去|做|用)?\\s*([^，。！？,!?；;:：\\n]{1,24})"),
            sentence, out, "like", { "喜欢$it" }, source, now,
        )
        addAll(
            Regex("我(?:也|还|又|很|最|超|超级|特别|比较|更)?爱(?:吃|喝|看|听|玩|去|做)\\s*([^，。！？,!?；;:：\\n]{1,24})"),
            sentence, out, "like", { "喜欢$it" }, source, now,
        )
        addAll(
            Regex("\\bi\\s+(?:really\\s+|also\\s+)?(?:like|love)\\s+([^.,!?;:\\n]{1,30})", RegexOption.IGNORE_CASE),
            sentence, out, "like", { "喜欢$it" }, source, now,
        )
        // 5) 重要日子：我的(纪念日|考试|面试|…)是<日期/相对时间>
        val imp = Regex("我(?:的)?(结婚纪念日|纪念日|考试|面试|体检|答辩|出差|旅行|搬家|毕业|报到|入职|开学)(?:是|在|为|：|:)?\\s*([^，。！？,!?；;\\n]{2,24})")
        var n = 0
        for (m in imp.findAll(sentence)) {
            if (n >= 4) break
            n++
            val label = m.groupValues[1]
            val rawVal = m.groupValues[2].trim()
            var v = extractDateToken(rawVal)
            if (v.isEmpty()) {
                Regex("(下周[一二三四五六日天]|这周[一二三四五六日天]|周[一二三四五六日天]|明天|后天|今晚|下个月|月底|月初)").find(rawVal)?.let { v = it.value }
            }
            if (v.isNotEmpty()) push(out, "date", "$label:$v", "用户的${label}是$v", source, now)
        }
        // 6) 习惯 / 偏好：我习惯早睡 / 我经常熬夜 / 我偏爱猫
        addAll(
            Regex("我((?:通常|一般|习惯|经常|总是|偏爱|偏好|平时)[^，。！？,!?；;:：\\n]{1,20})"),
            sentence, out, "habit", { it }, source, now,
        )
    }

    /**
     * 规则抽取候选事实（纯函数，不读写文件）。只看用户输入，模型回复不参与（避免把幻觉存成事实）。
     * 对齐鸿蒙 `MemoryRules.extractCandidates` 的六类规则：称呼/生日/不喜欢/喜欢/重要日子/习惯。
     */
    fun ruleCandidates(text: String, now: Long = 0L): List<Fact> {
        val t = if (now > 0) now else System.currentTimeMillis()
        val input = cleanInput(text)
        val out = mutableListOf<Fact>()
        if (input.isEmpty()) return out
        for (sentence in input.split(Regex("[。！？!?\\n；;]+"))) {
            if (sentence.isBlank()) continue
            extractSentence(sentence, out, "rule", t)
        }
        return out.take(MAX_CANDIDATES)
    }

    /**
     * 规则结果 +（若提供 invoke）LLM 结果，按 key 去重（规则优先）。
     * 失败 / 超时 / 返回空都由这里兜住，**绝不因 LLM 失败丢掉规则结果**。
     * 隐私：输入命中敏感词规则时不调用 invoke（不把敏感内容送给外部模型）。
     */
    fun extract(text: String, invoke: ((String) -> String)?, now: Long = 0L): List<Fact> {
        val t = if (now > 0) now else System.currentTimeMillis()
        val out = ruleCandidates(text, t).toMutableList()
        if (invoke == null) return out
        if (Facts.privateText(text)) return out
        val raw = try { invoke(llmPrompt(text)) } catch (_: Throwable) { null }
        if (raw != null) for (f in parseLlmCandidates(raw, t)) pushParsed(out, f)
        return out.take(MAX_CANDIDATES)
    }
}

/**
 * B1 运行时入口：对话后把抽取结果写进当前角色记忆。
 *
 * 默认 [generator] = null → 仅本地规则抽取（对齐鸿蒙默认链路：0 额外模型调用、离线可用）。
 * 如需 LLM 抽取，由集成方注入一个「prompt → 模型原始回复」的生成器：
 *  - 本地 LlmSession 不适合每轮默认调用（不同 system 会重建 A9 warm 快照，下一轮首字明显变慢）；
 *  - CloudChat.generate 固定追加双语回复指令并占用对话 busy 标志，不能直接复用；
 * 因此真实 LLM 提取作为注入点保留，质量/云端请求列待验（见 DS-14 报告）。
 */
internal object MemoryExtractor {
    /** prompt → 模型原始回复；抛异常/返回 null 时自动降级为规则结果。 */
    @Volatile var generator: ((String) -> String)? = null

    private val worker = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "livetts-memory").apply { isDaemon = true }
    }

    /** 处理一轮对话的用户输入（同步；测试可直接调用）。返回新增条数；任何失败都静默返回 0。 */
    fun processTurn(
        ctx: Context, id: String?, input: String,
        invoke: ((String) -> String)? = generator,
        now: Long = System.currentTimeMillis(),
    ): Int {
        if (input.isBlank()) return 0
        return try {
            val candidates = MemoryExtraction.extract(input, invoke, now)
            if (candidates.isEmpty()) 0 else Companion.applyExtracted(ctx, id, candidates, now)
        } catch (_: Throwable) { 0 }
    }

    fun processTurnAsync(ctx: Context, id: String?, input: String, invoke: (String) -> String) {
        runCatching { worker.execute { runCatching { processTurn(ctx, id, input, invoke, System.currentTimeMillis()) } } }
    }
}
