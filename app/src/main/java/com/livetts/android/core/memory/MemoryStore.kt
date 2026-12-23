package com.livetts.android.core.memory

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

/**
 * 一条关于用户的事实。
 *
 * @property kind name | like | dislike | birthday | date | habit | other
 * @property text 给 prompt 与界面看的一句事实，例如「用户喜欢猫」
 * @property key 去重键：`kind:归一化值`
 * @property source rule（本地规则）| llm（可选 LLM 钩子）
 */
data class MemoryFact(
    val id: String,
    val kind: String,
    val text: String,
    val key: String,
    val source: String,
    val createdAt: Long,
    val updatedAt: Long,
)

/**
 * 单张卡的 `memory.json`：事实列表 + 滚动摘要。
 *
 * 格式与上限对齐 docs/ASSISTANT_MEMORY.md §2.1；`load` 缺失 / 损坏返回空数据，
 * `rememberTurn` 没有新事实且话题未变时不写文件。
 */
data class MemoryData(
    val version: Int = MemoryStore.VERSION,
    val cardId: String,
    val facts: List<MemoryFact> = emptyList(),
    val summary: String = "",
    val updatedAt: Long = 0L,
)

/**
 * 长程记忆：本地规则抽取 + 去重合并 + 滚动摘要 + prompt 注入段。
 *
 * 移植自鸿蒙 2.0.1 `MemoryStore.ets`（行为与上限保持一致），并补了两点 Android 侧要求：
 *  - 读改写在同一把 [MemoryFiles.lock] 里做，UI 删除与对话落盘并发时不互相覆盖；
 *  - 规则额外支持句首「我是X」作称呼（任务要求的示例），但过滤「我是学生 / 我是真的喜欢你」
 *    这类身份与描述，避免把普通自述当成名字。
 *
 * 隐私：只写 App 沙箱的卡片目录，不联网；敏感词整条丢弃；用户可在记忆面板逐条删除或清空。
 */
object MemoryStore {

    const val VERSION: Int = 1
    const val FILE_NAME: String = "memory.json"

    /** 最多存多少条事实（超出淘汰最久未更新的）。 */
    const val MAX_FACTS: Int = 40

    /** 单条事实文本最大长度。 */
    const val MAX_FACT_CHARS: Int = 60

    /** 抽取出的单个值最大长度。 */
    const val MAX_PAYLOAD_CHARS: Int = 24

    /** 滚动摘要最大长度。 */
    const val MAX_SUMMARY_CHARS: Int = 100

    /** 滚动摘要里保留的话题数。 */
    const val MAX_TOPICS: Int = 3

    /** 注入段硬上限（字符数；含标题与换行）。 */
    const val MAX_PROMPT_CHARS: Int = 150

    /** 注入段 token 上限（保守估算，见 [estimateTokens]）。 */
    const val MAX_PROMPT_TOKENS: Int = 200

    /** 规则抽取处理的单句最大长度（防止超长文本拖慢落盘线程）。 */
    const val MAX_INPUT_CHARS: Int = 400

    const val PROMPT_HEADER: String = "关于用户的记忆："
    const val SUMMARY_PREFIX: String = "最近聊过："

    val FACT_KINDS: List<String> = listOf("name", "like", "dislike", "birthday", "date", "habit", "other")

    private val GREETING_RE = Regex(
        """^(你好|您好|嗨|哈喽|hello|hi|hey|在吗|在不在|早上好|上午好|中午好|下午好|晚上好|早安|晚安|谢谢|多谢|好的|好|嗯|哦|ok|okay|哈哈+|呵呵|测试|test)[呀啊哦呢吧啦！!。.~～\s]*$""",
        RegexOption.IGNORE_CASE,
    )
    private val SENSITIVE_RE =
        Regex("""密码|验证码|银行卡|信用卡|身份证|护照号|手机号|电话号|社保|住址|家庭地址|工资|存款|余额|病历""")

    /** 这些值没有信息量（指代 / 疑问口头语），不能存成事实。 */
    private val NOISE_PAYLOAD: Set<String> =
        setOf("你", "妳", "您", "他", "她", "它", "什么", "啥", "这个", "那个", "这样", "那样", "吗", "嘛", "呢", "怎样", "如何", "一下")

    private val SENTENCE_SPLIT_RE = Regex("""[。！？!?\n；;]+""")
    private val TRAILING_PARTICLES_RE = Regex("""[了啊呀吧呢啦嘛哈哟喔哦~～]+$""")
    private val TRAILING_PUNCT_RE = Regex("""[，,、。.!！?？;；:：]+$""")
    private val LEADING_PARTICLES_RE = Regex("""^[的地得\s:：]+""")
    private val WHITESPACE_RE = Regex("""\s+""")
    private val TOPIC_TRAIL_RE = Regex("""[。！？!?，,；;~～\s]+$""")

    // ---- 抽取规则（与鸿蒙 MemoryStore.extractSentence 对应）----
    private val NAME_RE = Regex("""我(?:叫|的名字(?:是|叫)?)\s*([\u4e00-\u9fa5A-Za-z·]{1,14})""")
    private val CALL_ME_RE =
        Regex("""你(?:可以|以后|就|直接|平时|一直)?(?:就|直接)?叫我\s*([\u4e00-\u9fa5A-Za-z·]{1,14})""")
    private val EN_NAME_RE = Regex("""(?:my name is|call me)\s+([A-Za-z][A-Za-z .'\-]{0,20})""", RegexOption.IGNORE_CASE)
    private val WO_SHI_RE = Regex("""^\s*我(?:就)?是\s*([\u4e00-\u9fa5A-Za-z·]{1,14})""")
    private val NAME_TRIM_RE = Regex("""(今年|现在|住在|来自|喜欢|爱吃|爱喝|的|是|已经|刚|在读).*$""")
    private val NAME_NOISE_RE = Regex("""什么|啥|吗|呢""")
    private val WO_SHI_DENY_RE =
        Regex("""真的|喜欢|爱|讨厌|觉得|感觉|不是|没有|在|去|来|想|要|会|能|可以|做|学|上班|工作|读书|一个|一名|一位|很|太|超|的|朋友|同学|同事""")
    /** 「我是X」只接受像称呼的短值，这些身份 / 关系词不能当名字。 */
    private val WO_SHI_ROLE_NAMES: Set<String> = setOf(
        "学生", "老师", "教师", "医生", "护士", "程序员", "工程师", "设计师", "上班族", "打工人",
        "中国人", "外国人", "男生", "女生", "男孩", "女孩", "男人", "女人", "大人", "小孩", "孩子",
        "新手", "懒人", "吃货", "夜猫子", "社恐", "社牛", "人类", "好人", "坏人", "普通人",
    )

    private val DISLIKE_CN_RE = Regex(
        """我(?:也|很|最|特别|比较|真的|一直|挺|超级)?(?:不喜欢|讨厌|不爱吃|不爱喝|不爱看|不爱听|不爱玩|受不了)(?:吃|喝|看|听|玩|去|做)?\s*([^，。！？,!?；;:：\n]{1,24})""",
    )
    private val DISLIKE_EN_RE = Regex(
        """\bi\s+(?:really\s+)?(?:don't|don’t|do not)\s+(?:like|love)\s+([^.,!?;:\n]{1,30})""",
        RegexOption.IGNORE_CASE,
    )
    private val LIKE_CN_RE = Regex(
        """我(?:也|还|又|很|最|超|超级|特别|比较|非常|真的|一直|挺|更|平时|平时也)?喜欢(?:吃|喝|看|听|玩|去|做|用)?\s*([^，。！？,!?；;:：\n]{1,24})""",
    )
    private val LIKE_CN2_RE = Regex(
        """我(?:也|还|又|很|最|超|超级|特别|比较|更)?爱(?:吃|喝|看|听|玩|去|做)\s*([^，。！？,!?；;:：\n]{1,24})""",
    )
    private val LIKE_EN_RE = Regex(
        """\bi\s+(?:really\s+|also\s+)?(?:like|love)\s+([^.,!?;:\n]{1,30})""",
        RegexOption.IGNORE_CASE,
    )
    private val IMP_RE = Regex(
        """我(?:的)?(结婚纪念日|纪念日|考试|面试|体检|答辩|出差|旅行|搬家|毕业|报到|入职|开学)(?:是|在|为|：|:)?\s*([^，。！？,!?；;\n]{2,24})""",
    )
    private val REL_DATE_RE = Regex("""(下周[一二三四五六日天]|这周[一二三四五六日天]|周[一二三四五六日天]|明天|后天|今晚|下个月|月底|月初)""")
    private val HABIT_RE = Regex("""我((?:通常|一般|习惯|经常|总是|偏爱|偏好|平时)[^，。！？,!?；;:：\n]{1,20})""")
    private val DATE_YMD_RE = Regex("""([0-9]{1,4})\s*[年/.\-]\s*([0-9]{1,2})\s*[月/.\-]\s*([0-9]{1,2})\s*[日号]?""")
    private val DATE_MD_RE = Regex("""([0-9一二三四五六七八九十]{1,3})\s*月\s*([0-9一二三四五六七八九十]{1,3})\s*[日号]?""")
    private val TOPIC_GREETING_RE = GREETING_RE

    // ------------------------------------------------------------------
    // 路径 / 读 / 写
    // ------------------------------------------------------------------

    fun sanitizeCardId(raw: String?): String = MemoryFiles.sanitizeCardId(raw)

    fun pathOf(filesDir: File, cardId: String): File? = MemoryFiles.fileOf(filesDir, cardId, FILE_NAME)

    fun empty(cardId: String): MemoryData =
        MemoryData(version = VERSION, cardId = MemoryFiles.sanitizeCardId(cardId))

    /** 只读：文件缺失 / 损坏 / 字段类型不对都降级为空数据，不创建文件、不抛异常。 */
    fun load(filesDir: File, cardId: String): MemoryData = synchronized(MemoryFiles.lock) {
        loadLocked(filesDir, cardId)
    }

    private fun loadLocked(filesDir: File, cardId: String): MemoryData {
        val id = MemoryFiles.sanitizeCardId(cardId)
        if (id.isEmpty()) return empty(cardId)
        val root = MemoryFiles.parseObject(MemoryFiles.read(pathOf(filesDir, id))) ?: return empty(id)
        val facts = ArrayList<MemoryFact>()
        val arr = root.optJSONArray("facts")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                if (facts.size >= MAX_FACTS) break
                val raw = arr.optJSONObject(i) ?: continue
                factFromRaw(raw)?.let { facts.add(it) }
            }
        }
        val summary = MemoryFiles.clampText(MemoryFiles.stringOrNull(root, "summary"), MAX_SUMMARY_CHARS)
        return MemoryData(
            version = VERSION,
            cardId = id,
            facts = facts,
            summary = summary,
            updatedAt = MemoryFiles.longOrNull(root, "updatedAt") ?: 0L,
        )
    }

    private fun factFromRaw(raw: JSONObject): MemoryFact? {
        val text = MemoryFiles.clampText(MemoryFiles.stringOrNull(raw, "text"), MAX_FACT_CHARS)
        if (text.isEmpty()) return null
        val rawKind = MemoryFiles.stringOrNull(raw, "kind")
        val kind = if (rawKind != null && rawKind in FACT_KINDS) rawKind else "other"
        val rawKey = MemoryFiles.stringOrNull(raw, "key")
        val key = if (!rawKey.isNullOrEmpty()) rawKey else "$kind:$text"
        val rawId = MemoryFiles.stringOrNull(raw, "id")
        val id = if (!rawId.isNullOrEmpty()) rawId else "f_" + hashKey(key)
        val createdAt = MemoryFiles.longOrNull(raw, "createdAt") ?: 0L
        val updatedAt = MemoryFiles.longOrNull(raw, "updatedAt") ?: createdAt
        val source = MemoryFiles.stringOrNull(raw, "source")?.takeIf { it.isNotEmpty() } ?: "rule"
        return MemoryFact(id, kind, text, key, source, createdAt, updatedAt)
    }

    /** 落盘为 `memory.json`（tmp → rename）；失败返回 false，不抛异常。 */
    fun save(filesDir: File, cardId: String, data: MemoryData): Boolean = synchronized(MemoryFiles.lock) {
        val id = MemoryFiles.sanitizeCardId(cardId)
        val path = pathOf(filesDir, id) ?: return@synchronized false
        try {
            val root = JSONObject()
            root.put("version", VERSION)
            root.put("cardId", id)
            val arr = JSONArray()
            for (f in data.facts) {
                val o = JSONObject()
                o.put("id", f.id)
                o.put("kind", f.kind)
                o.put("text", f.text)
                o.put("key", f.key)
                o.put("source", f.source)
                o.put("createdAt", f.createdAt)
                o.put("updatedAt", f.updatedAt)
                arr.put(o)
            }
            root.put("facts", arr)
            root.put("summary", MemoryFiles.clampText(data.summary, MAX_SUMMARY_CHARS))
            root.put("updatedAt", data.updatedAt)
            MemoryFiles.writeAtomic(path, root.toString(2) + "\n")
        } catch (e: Exception) {
            false
        }
    }

    // ------------------------------------------------------------------
    // 规则抽取
    // ------------------------------------------------------------------

    private fun cleanInput(text: String?): String {
        if (text == null) return ""
        var s = text.replace('\u3000', ' ').trim()
        if (s.length > MAX_INPUT_CHARS) s = s.substring(0, MAX_INPUT_CHARS)
        return s
    }

    /** 与鸿蒙一致：h = (h * 31 + charCode) mod 2147483647，base36。同 key 稳定。 */
    internal fun hashKey(s: String): String {
        var h = 7L
        for (ch in s) {
            h = (h * 31 + ch.code) % 2147483647L
        }
        return h.toString(36)
    }

    private fun isNoisePayload(payload: String): Boolean {
        if (payload.isEmpty() || payload in NOISE_PAYLOAD) return true
        if (payload.contains("什么") || payload.contains("啥")) return true
        if (payload.endsWith("吗") || payload.endsWith("呢")) return true
        val first = payload[0]
        return first == '你' || first == '您' || first == '他' || first == '她' || first == '它' ||
            first == '不' || first == '没' || first == '别'
    }

    /** 清洗抽出来的值：去首尾标点/助词、压缩空白；返回空串表示不可用。 */
    private fun cleanPayload(raw: String, maxChars: Int = 0): String {
        var s = raw.trim()
        s = LEADING_PARTICLES_RE.replace(s, "")
        s = WHITESPACE_RE.replace(s, " ")
        s = TRAILING_PARTICLES_RE.replace(s, "")
        s = TRAILING_PUNCT_RE.replace(s, "")
        s = s.trim()
        val cap = if (maxChars > 0) maxChars else MAX_PAYLOAD_CHARS
        if (s.length > cap) s = s.take(cap).trim()
        if (isNoisePayload(s)) return ""
        return s
    }

    private fun cleanName(raw: String): String {
        var s = raw.trim()
        // 名字后面常紧跟别的分句（「我叫小明今年二十岁」）：在常见后续词前截断。
        s = NAME_TRIM_RE.replace(s, "").trim()
        s = TRAILING_PARTICLES_RE.replace(s, "").trim()
        if (s.isEmpty() || s.length > 12) return ""
        if (s in NOISE_PAYLOAD || NAME_NOISE_RE.containsMatchIn(s)) return ""
        return s
    }

    /**
     * 「我是X」的额外门槛：只接受像称呼的短值，避免把「我是学生 / 我是真的喜欢你」记成名字。
     * 必须在 cleanName 截断之前检查原始捕获：cleanName 会在「的」处截断，
     * 让「真的喜欢你」变成「真」而混过检查。
     */
    private fun plausibleWoShiName(raw: String): Boolean {
        val name = raw.trim()
        if (name.isEmpty() || name.length > 12) return false
        if (name in WO_SHI_ROLE_NAMES) return false
        if (name.endsWith("人") && name.length > 1) return false
        if (WO_SHI_DENY_RE.containsMatchIn(name)) return false
        return true
    }

    /** 从一段话里抽日期表达式（归一成「5月1日」「2001年5月1日」）；没有返回空串。 */
    fun extractDateToken(text: String?): String {
        if (text == null) return ""
        val m1 = DATE_YMD_RE.find(text)
        if (m1 != null) {
            val yearRaw = m1.groupValues[1]
            val y = yearRaw.toIntOrNull() ?: 0
            val m = m1.groupValues[2].toIntOrNull() ?: 0
            val d = m1.groupValues[3].toIntOrNull() ?: 0
            if (m in 1..12 && d in 1..31) {
                if (yearRaw.length >= 3 || m1.value.contains('年')) return "${y}年${m}月${d}日"
                // 5-1-1 这种无「年」的歧义写法不当日期
                return ""
            }
        }
        val m2 = DATE_MD_RE.find(text)
        if (m2 != null) return m2.groupValues[1] + "月" + m2.groupValues[2] + "日"
        return ""
    }

    private fun pushFact(
        out: MutableList<MemoryFact>,
        kind: String,
        payload: String,
        text: String,
        source: String,
        now: Long,
    ) {
        val p = payload.trim()
        if (p.isEmpty()) return
        val body = MemoryFiles.clampText(text, MAX_FACT_CHARS)
        if (body.isEmpty() || SENSITIVE_RE.containsMatchIn(body) || SENSITIVE_RE.containsMatchIn(p)) return
        val key = kind + ":" + p.lowercase(Locale.ROOT)
        if (out.any { it.key == key }) return
        out.add(
            MemoryFact(
                id = "f_" + hashKey(key),
                kind = kind,
                text = body,
                key = key,
                source = source,
                createdAt = now,
                updatedAt = now,
            ),
        )
    }

    private fun addAllMatches(
        re: Regex,
        sentence: String,
        out: MutableList<MemoryFact>,
        kind: String,
        builder: (String) -> String,
        source: String,
        now: Long,
    ) {
        var guard = 0
        for (m in re.findAll(sentence)) {
            guard++
            if (guard > 8) break
            val payload = cleanPayload(m.groupValues[1])
            if (payload.isEmpty()) continue
            var text = builder(payload)
            if (!text.startsWith("用户")) text = "用户$text"
            pushFact(out, kind, payload, text, source, now)
        }
    }

    private fun extractSentence(sentence: String, out: MutableList<MemoryFact>, source: String, now: Long) {
        if (sentence.isBlank()) return

        // 1) 称呼：我叫X / 我的名字是X / 你可以叫我X / my name is X / call me X / 我是X
        NAME_RE.find(sentence)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotEmpty()) pushFact(out, "name", name, "用户叫$name", source, now)
        }
        CALL_ME_RE.find(sentence)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotEmpty()) pushFact(out, "name", name, "用户叫$name", source, now)
        }
        EN_NAME_RE.find(sentence)?.let { m ->
            val name = cleanName(m.groupValues[1])
            if (name.isNotEmpty()) pushFact(out, "name", name, "用户叫$name", source, now)
        }
        WO_SHI_RE.find(sentence.trim())?.let { m ->
            val rawName = m.groupValues[1]
            val name = cleanName(rawName)
            if (plausibleWoShiName(rawName) && name.isNotEmpty() && plausibleWoShiName(name)) {
                pushFact(out, "name", name, "用户叫$name", source, now)
            }
        }

        // 2) 生日（必须在通用「重要日子」之前，避免同句抽两遍）
        if (sentence.contains("生日")) {
            val date = extractDateToken(sentence)
            if (date.isNotEmpty()) pushFact(out, "birthday", date, "用户生日是$date", source, now)
        }

        // 3) 不喜欢（先于「喜欢」跑；正则本身不会把「不喜欢」当喜欢）
        addAllMatches(DISLIKE_CN_RE, sentence, out, "dislike", { p -> "不喜欢$p" }, source, now)
        addAllMatches(DISLIKE_EN_RE, sentence, out, "dislike", { p -> "不喜欢$p" }, source, now)

        // 4) 喜欢：我喜欢(吃/喝/看/听/玩/去/做/用)X / 我爱吃X
        addAllMatches(LIKE_CN_RE, sentence, out, "like", { p -> "喜欢$p" }, source, now)
        addAllMatches(LIKE_CN2_RE, sentence, out, "like", { p -> "喜欢$p" }, source, now)
        addAllMatches(LIKE_EN_RE, sentence, out, "like", { p -> "喜欢$p" }, source, now)

        // 5) 重要日子：我的(纪念日|考试|面试|…)是<日期/相对时间>
        var guard = 0
        for (im in IMP_RE.findAll(sentence)) {
            guard++
            if (guard > 4) break
            val label = im.groupValues[1]
            val rawVal = im.groupValues[2].trim()
            var value = extractDateToken(rawVal)
            if (value.isEmpty()) {
                value = REL_DATE_RE.find(rawVal)?.groupValues?.get(1).orEmpty()
            }
            if (value.isNotEmpty()) {
                pushFact(out, "date", "$label:$value", "用户的${label}是$value", source, now)
            }
        }

        // 6) 习惯 / 偏好：我习惯早睡 / 我经常熬夜 / 我偏爱猫
        addAllMatches(HABIT_RE, sentence, out, "habit", { p -> p }, source, now)
    }

    /**
     * 规则抽取候选事实（纯函数，不读写文件）。
     * 只看用户输入；模型回复不参与，避免把幻觉存成事实。
     */
    fun extractCandidates(text: String?, source: String = "rule", now: Long = 0L): List<MemoryFact> {
        val t = if (now > 0L) now else System.currentTimeMillis()
        val input = cleanInput(text)
        val out = ArrayList<MemoryFact>()
        if (input.isEmpty()) return out
        for (sentence in input.split(SENTENCE_SPLIT_RE)) {
            extractSentence(sentence, out, source, t)
        }
        return out
    }

    // ------------------------------------------------------------------
    // 合并 / 淘汰 / 滚动摘要
    // ------------------------------------------------------------------

    /**
     * 把候选事实并进已有事实：同 key 更新（保留 createdAt / id，刷新 updatedAt，移到末尾）；
     * 超出 [MAX_FACTS] 时淘汰 updatedAt 最早的一条（并列淘汰靠前的）。纯函数。
     */
    fun mergeFacts(existing: List<MemoryFact>, candidates: List<MemoryFact>, now: Long): List<MemoryFact> {
        val out = ArrayList<MemoryFact>()
        for (f in existing) {
            if (f.text.isEmpty()) continue
            out.add(
                f.copy(
                    text = MemoryFiles.clampText(f.text, MAX_FACT_CHARS),
                    key = if (f.key.isNotEmpty()) f.key else f.kind + ":" + f.text,
                ),
            )
        }
        for (cand in candidates) {
            val text = MemoryFiles.clampText(cand.text, MAX_FACT_CHARS)
            if (text.isEmpty() || SENSITIVE_RE.containsMatchIn(text)) continue
            val key = if (cand.key.isNotEmpty()) cand.key else cand.kind + ":" + cand.text
            val idx = out.indexOfFirst { it.key == key }
            if (idx >= 0) {
                val prev = out.removeAt(idx)
                out.add(
                    MemoryFact(
                        id = prev.id,
                        kind = prev.kind,
                        text = text,
                        key = key,
                        source = cand.source.ifEmpty { prev.source },
                        createdAt = if (prev.createdAt > 0) prev.createdAt else now,
                        updatedAt = now,
                    ),
                )
            } else {
                out.add(
                    MemoryFact(
                        id = cand.id.ifEmpty { "f_" + hashKey(key) },
                        kind = cand.kind.ifEmpty { "other" },
                        text = text,
                        key = key,
                        source = cand.source.ifEmpty { "rule" },
                        createdAt = if (cand.createdAt > 0) cand.createdAt else now,
                        updatedAt = now,
                    ),
                )
            }
        }
        while (out.size > MAX_FACTS) {
            var oldest = 0
            for (k in 1 until out.size) {
                if (out[k].updatedAt < out[oldest].updatedAt) oldest = k
            }
            out.removeAt(oldest)
        }
        return out
    }

    /** 一句话 → 摘要话题片段（寒暄 / 太短 / 疑问口头语返回空串）。 */
    fun topicOf(text: String?): String {
        var s = cleanInput(text)
        if (s.isEmpty()) return ""
        s = WHITESPACE_RE.replace(s, " ").trim()
        if (s.length < 2 || TOPIC_GREETING_RE.matches(s)) return ""
        s = TOPIC_TRAIL_RE.replace(s, "")
        if (s.length > 18) s = s.substring(0, 17) + "…"
        return s
    }

    /** 滚动摘要：在旧摘要后追加新话题，去重；只保留最近 [MAX_TOPICS] 个且整串 ≤ [MAX_SUMMARY_CHARS]。 */
    fun nextSummary(prev: String?, userText: String?): String {
        val prevClean = MemoryFiles.clampText(prev, MAX_SUMMARY_CHARS)
        val topic = topicOf(userText)
        if (topic.isEmpty()) return prevClean
        val prefix = SUMMARY_PREFIX
        var body = prevClean
        if (body.startsWith(prefix)) body = body.substring(prefix.length)
        val old = if (body.isNotEmpty()) body.split('；') else emptyList()
        val topics = ArrayList<String>()
        for (o in old) {
            val t = o.trim()
            if (t.isNotEmpty() && t != topic && t !in topics) topics.add(t)
        }
        topics.add(topic)
        while (topics.size > MAX_TOPICS) topics.removeAt(0)
        var res = prefix + topics.joinToString("；")
        while (res.length > MAX_SUMMARY_CHARS && topics.size > 1) {
            topics.removeAt(0)
            res = prefix + topics.joinToString("；")
        }
        if (res.length > MAX_SUMMARY_CHARS) res = res.substring(0, MAX_SUMMARY_CHARS - 1) + "…"
        return res
    }

    // ------------------------------------------------------------------
    // 对话后调用（同步小文件 I/O；调用方在对话线程 / 落盘线程里触发）
    // ------------------------------------------------------------------

    /** 把一批候选并入本卡记忆并落盘；没有候选时不写文件、原样返回。 */
    fun applyCandidates(filesDir: File, cardId: String, candidates: List<MemoryFact>, now: Long = 0L): MemoryData =
        synchronized(MemoryFiles.lock) {
            val t = if (now > 0L) now else System.currentTimeMillis()
            val data = loadLocked(filesDir, cardId)
            if (candidates.isEmpty()) return@synchronized data
            val next = data.copy(facts = mergeFacts(data.facts, candidates, t), updatedAt = t)
            saveLocked(filesDir, cardId, next)
            next
        }

    /**
     * 一轮对话结束后的记忆更新：规则抽取事实 + 追加滚动摘要。
     * 没有抽到事实且话题不变（例如「你好」「谢谢」）时不写文件。
     */
    fun rememberTurn(filesDir: File, cardId: String, userText: String?, now: Long = 0L): MemoryData =
        synchronized(MemoryFiles.lock) {
            val t = if (now > 0L) now else System.currentTimeMillis()
            val data = loadLocked(filesDir, cardId)
            val candidates = extractCandidates(userText, "rule", t)
            val nextSummary = nextSummary(data.summary, userText)
            if (candidates.isEmpty() && nextSummary == data.summary) return@synchronized data
            val facts = if (candidates.isNotEmpty()) mergeFacts(data.facts, candidates, t) else data.facts
            val next = data.copy(facts = facts, summary = nextSummary, updatedAt = t)
            saveLocked(filesDir, cardId, next)
            next
        }

    private fun saveLocked(filesDir: File, cardId: String, data: MemoryData) {
        // save() 自己会再拿一次同一把可重入锁并校验 id；失败只返回 false，不抛异常。
        save(filesDir, cardId, data)
    }

    /** 用户删除某一条事实（按 id）；找不到时不写文件。 */
    fun removeFact(filesDir: File, cardId: String, factId: String, now: Long = 0L): MemoryData =
        synchronized(MemoryFiles.lock) {
            val data = loadLocked(filesDir, cardId)
            val kept = data.facts.filter { it.id != factId }
            if (kept.size == data.facts.size) return@synchronized data
            val next = data.copy(facts = kept, updatedAt = if (now > 0L) now else System.currentTimeMillis())
            saveLocked(filesDir, cardId, next)
            next
        }

    /** 用户「清空记忆」：删除 memory.json（事实 + 摘要一起没）；返回空数据。 */
    fun clear(filesDir: File, cardId: String): MemoryData = synchronized(MemoryFiles.lock) {
        MemoryFiles.deleteQuietly(pathOf(filesDir, cardId))
        empty(cardId)
    }

    // ------------------------------------------------------------------
    // 注入
    // ------------------------------------------------------------------

    /**
     * 保守 token 估算：非 ASCII 非空白字符每字 1 token；连续 ASCII 字母数字算 1 个词 1 token；
     * 其它 ASCII 标点各 1。估算值不低于真实 Qwen tokenizer 的常见中文字符数，配合字符硬上限
     * 是双重保险。
     */
    fun estimateTokens(text: String?): Int {
        if (text == null) return 0
        var tokens = 0
        var inWord = false
        for (ch in text) {
            val code = ch.code
            val isAsciiWord = (code in 48..57) || (code in 65..90) || (code in 97..122)
            if (isAsciiWord) {
                if (!inWord) {
                    tokens++
                    inWord = true
                }
                continue
            }
            inWord = false
            if (ch == ' ' || ch == '\n' || ch == '\t' || ch == '\r') continue
            tokens++
        }
        return tokens
    }

    /**
     * 由记忆数据生成注入段；空记忆（无事实且无摘要）返回空串（调用方此时不注入）。
     * 最新事实优先（最多 6 条），摘要放最后；整段 ≤ [MAX_PROMPT_CHARS]，放不下的行跳过。
     */
    fun promptBlockOf(data: MemoryData?): String {
        if (data == null) return ""
        val facts = data.facts.sortedWith(
            compareByDescending<MemoryFact> { it.updatedAt }.thenByDescending { it.createdAt },
        )
        val lines = ArrayList<String>()
        for (f in facts) {
            if (lines.size >= 6) break
            val text = MemoryFiles.clampText(f.text, MAX_FACT_CHARS)
            if (text.isNotEmpty()) lines.add("- $text")
        }
        val sum = MemoryFiles.clampText(data.summary, MAX_SUMMARY_CHARS)
        if (sum.isNotEmpty()) lines.add("- $sum")
        if (lines.isEmpty()) return ""
        val header = PROMPT_HEADER
        var out = header
        for (line in lines) {
            val cand = out + "\n" + line
            if (cand.length <= MAX_PROMPT_CHARS) out = cand
        }
        // 兜底：单行都放不下时不注入空标题。
        return if (out == header) "" else out
    }

    /** 从磁盘读本卡记忆并生成注入段；没有记忆 / 读失败返回空串。 */
    fun promptBlock(filesDir: File, cardId: String): String = promptBlockOf(load(filesDir, cardId))

    // ------------------------------------------------------------------
    // 可选 LLM 抽取钩子（默认不启用；调用方传入 invoke 才会被调用）
    // ------------------------------------------------------------------

    /** 给 LLM 的抽取提示词（一行 JSON 数组；无事实时 []）。 */
    fun llmPrompt(userText: String?): String =
        "你是记忆抽取器。从用户这句话里抽取值得长期记住的、关于用户本人的事实。\n" +
            "只输出一个 JSON 数组，每项 {\"kind\":\"...\",\"value\":\"...\"}，没有就输出 []。\n" +
            "kind 只能是 name（称呼）/ like（喜欢）/ dislike（不喜欢）/ birthday（生日）/ date（重要日子）/ habit（习惯偏好）。\n" +
            "不要抽取密码、验证码、证件、银行卡、手机号、住址、工资等敏感信息；不要编造。\n" +
            "用户：" + MemoryFiles.clampText(userText, MAX_INPUT_CHARS)

    private fun normalizeLlmKind(kind: String): String = when (kind) {
        "preference", "prefer" -> "like"
        "name", "like", "dislike", "birthday", "date", "habit" -> kind
        else -> ""
    }

    private fun factFromLlm(kindRaw: String, valueRaw: String, now: Long): MemoryFact? {
        val kind = normalizeLlmKind(kindRaw)
        if (kind.isEmpty()) return null
        var value = valueRaw.trim()
        if (value.startsWith("用户")) {
            value = Regex("^用户(叫|喜欢|不喜欢|生日是|习惯|经常|总是|通常|一般|偏爱|偏好|平时)?").replace(value, "").trim()
        }
        value = cleanPayload(value)
        if (value.isEmpty()) return null
        val text = when (kind) {
            "name" -> "用户叫$value"
            "like" -> "用户喜欢$value"
            "dislike" -> "用户不喜欢$value"
            "birthday" -> "用户生日是$value"
            "date" -> "用户提到：$value"
            "habit" -> if (Regex("^(习惯|经常|总是|通常|一般|偏爱|偏好|平时)").containsMatchIn(value)) {
                "用户$value"
            } else {
                "用户习惯：$value"
            }
            else -> ""
        }
        if (text.isEmpty() || SENSITIVE_RE.containsMatchIn(text)) return null
        val key = kind + ":" + value.lowercase(Locale.ROOT)
        return MemoryFact(
            id = "f_" + hashKey(key),
            kind = kind,
            text = MemoryFiles.clampText(text, MAX_FACT_CHARS),
            key = key,
            source = "llm",
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun pushParsed(out: MutableList<MemoryFact>, f: MemoryFact) {
        if (out.any { it.key == f.key }) return
        out.add(f)
    }

    /**
     * 解析 LLM 返回的 JSON 数组 `[{"kind":"like","value":"猫"}]`；解析失败再按行 `kind:value` 兜底。
     * 输出仍会做敏感词 / 噪声过滤与长度上限。
     */
    fun parseLlmCandidates(raw: String?, now: Long = 0L): List<MemoryFact> {
        val t = if (now > 0L) now else System.currentTimeMillis()
        val out = ArrayList<MemoryFact>()
        if (raw == null) return out
        val text = raw.replace(Regex("```(?:json)?", RegexOption.IGNORE_CASE), "").replace("```", "").trim()
        if (text.isEmpty()) return out
        val left = text.indexOf('[')
        val right = text.lastIndexOf(']')
        if (left >= 0 && right > left) {
            try {
                val arr = JSONArray(text.substring(left, right + 1))
                for (i in 0 until arr.length()) {
                    if (i >= 12) break
                    val item = arr.optJSONObject(i) ?: continue
                    val kind = (MemoryFiles.stringOrNull(item, "kind") ?: "").trim().lowercase(Locale.ROOT)
                    val value = MemoryFiles.stringOrNull(item, "value")
                        ?: MemoryFiles.stringOrNull(item, "text")
                        ?: ""
                    factFromLlm(kind, value, t)?.let { pushParsed(out, it) }
                }
                if (out.isNotEmpty()) return out
            } catch (e: Exception) {
                // 落到行解析兜底
            }
        }
        val lines = text.split(Regex("\\r?\\n"))
        for (i in 0 until lines.size) {
            if (i >= 12) break
            val line = lines[i].replace(Regex("^[\\s\\-*]+"), "").trim()
            val colon = line.indexOf(':')
            val colon2 = if (colon >= 0) colon else line.indexOf('：')
            if (colon2 <= 0) continue
            val kindRaw = line.substring(0, colon2).trim()
            val valRaw = line.substring(colon2 + 1).trim()
            factFromLlm(kindRaw, valRaw, t)?.let { pushParsed(out, it) }
        }
        return out
    }

    /**
     * 可选 LLM 抽取：规则结果 +（若提供 invoke）LLM 结果，按 key 去重（规则优先）。
     * LLM 抛错 / 超时 / 乱答时只用规则结果，绝不因 LLM 失败丢掉规则事实。
     * 默认链路不传 invoke（纯规则，0 额外模型调用；若走云端必须先取得用户同意）。
     */
    fun extractWithLlm(text: String?, invoke: ((String) -> String)?, now: Long = 0L): List<MemoryFact> {
        val t = if (now > 0L) now else System.currentTimeMillis()
        val out = ArrayList(extractCandidates(text, "rule", t))
        if (invoke == null) return out
        try {
            val raw = invoke(llmPrompt(text))
            for (extra in parseLlmCandidates(raw, t)) pushParsed(out, extra)
        } catch (e: Exception) {
            // LLM 可选：失败就只用规则结果
        }
        return out
    }

    /** 界面用的 kind 中文名。 */
    fun kindLabel(kind: String): String = when (kind) {
        "name" -> "称呼"
        "like" -> "喜欢"
        "dislike" -> "不喜欢"
        "birthday" -> "生日"
        "date" -> "重要日子"
        "habit" -> "习惯"
        else -> "其他"
    }
}
