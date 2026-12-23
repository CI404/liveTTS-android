package com.livetts.android.core.cloud

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale
import java.util.TimeZone

// ============================================================================
// 配置（filesDir/cloud_tools.json；对齐 CLOUD_TOOLS.md §4/§5，鸿蒙同名字段）
// ============================================================================

const val CLOUD_TOOLS_FILE_NAME: String = "cloud_tools.json"
const val SOURCE_PREF_AUTO: String = "auto"
const val SOURCE_PREF_DOMESTIC: String = "domestic"
const val SOURCE_PREF_OVERSEAS: String = "overseas"

data class CloudToolsConfig(
    val version: Int = 2,
    val enabled: Boolean = false,
    val privacyAccepted: Boolean = false,
    val city: String = "",
    val disabled: List<String> = emptyList(),
    val sourcePref: String = SOURCE_PREF_AUTO,
    val qweatherHost: String = "",
    val qweatherKey: String = "",
    val amapKey: String = "",
) {
    fun toJson(): String = JSONObject().apply {
        put("version", version)
        put("enabled", enabled)
        put("privacyAccepted", privacyAccepted)
        put("city", city)
        put("disabled", JSONArray(disabled))
        put("sourcePref", sourcePref)
        put("qweatherHost", qweatherHost)
        put("qweatherKey", qweatherKey)
        put("amapKey", amapKey)
    }.toString()

    companion object {
        fun default(): CloudToolsConfig = CloudToolsConfig()

        /** 解析：坏 JSON/坏字段逐项回落默认；未同意隐私时 enabled 强制 false。 */
        fun parse(text: String): CloudToolsConfig {
            val conf = default()
            if (text.isBlank()) return conf
            val raw = try {
                JSONObject(text)
            } catch (_: Throwable) {
                return conf
            }
            val privacy = raw.opt("privacyAccepted") == true
            val enabled = raw.opt("enabled") == true && privacy
            val cityRaw = (raw.opt("city") as? String ?: "").trim()
            val city = if (validateCity(cityRaw).isEmpty() && cityRaw.isNotEmpty()) cityRaw else ""
            val disabled = ArrayList<String>()
            (raw.opt("disabled") as? JSONArray)?.let { arr ->
                for (i in 0 until arr.length()) {
                    val id = arr.optString(i, "")
                    if (id in CLOUD_TOOL_IDS && id !in disabled) disabled.add(id)
                }
            }
            val pref = normalizeSourcePref(raw.opt("sourcePref") as? String ?: SOURCE_PREF_AUTO)
            val host = normalizeQWeatherHost(raw.opt("qweatherHost") as? String ?: "")
            val qHost = if (validateQWeatherHost(host).isEmpty()) host else ""
            val qKeyRaw = (raw.opt("qweatherKey") as? String ?: "").trim()
            val qKey = if (validateProviderKey(qKeyRaw, "和风天气 API Key").isEmpty()) qKeyRaw else ""
            val aKeyRaw = (raw.opt("amapKey") as? String ?: "").trim()
            val aKey = if (validateProviderKey(aKeyRaw, "高德 Key").isEmpty()) aKeyRaw else ""
            return conf.copy(
                enabled = enabled,
                privacyAccepted = privacy,
                city = city,
                disabled = disabled,
                sourcePref = pref,
                qweatherHost = qHost,
                qweatherKey = qKey,
                amapKey = aKey,
            )
        }
    }
}

class CloudToolsConfigStore(private val file: File) {
    fun load(): CloudToolsConfig {
        val text = try {
            if (file.isFile && file.length() > 0) file.readText(Charsets.UTF_8) else ""
        } catch (_: Throwable) {
            ""
        }
        return CloudToolsConfig.parse(text)
    }

    fun save(conf: CloudToolsConfig): Boolean = writeAtomicText(file, conf.toJson() + "\n")
}

// ============================================================================
// 地区判定（只用系统区域/语言/时区，不定位、不 IP；对齐 CLOUD_TOOLS.md §4.1）
// ============================================================================

data class RegionInfo(
    val region: String,
    val domestic: Boolean,
    val source: String,
    val sourceLabel: String,
    val locale: String,
    val timeZone: String,
) {
    fun label(): String {
        val s = StringBuilder(if (domestic) "国内" else "海外")
        if (region.isNotEmpty()) s.append("（").append(region).append("）")
        else if (timeZone.isNotEmpty()) s.append("（").append(timeZone).append("）")
        s.append(" · 来源：").append(sourceLabel)
        return s.toString()
    }

    companion object {
        fun default(): RegionInfo = RegionInfo(
            region = "CN", domestic = true, source = "default",
            sourceLabel = "默认（系统信息不可用）", locale = "", timeZone = "",
        )
    }
}

object RegionDetector {
    val DOMESTIC_TIMEZONES: Set<String> = setOf(
        "Asia/Shanghai", "Asia/Chongqing", "Asia/Harbin", "Asia/Urumqi", "Asia/Kashgar", "PRC",
    )

    /** 从 locale（zh-Hans-CN / zh_CN / en-US）最后一段解析地区码；解析不到返回 ""。 */
    fun regionFromLocale(locale: String): String {
        val norm = locale.trim().replace('_', '-')
        if (norm.isEmpty()) return ""
        val parts = norm.split('-')
        for (i in parts.indices.reversed()) {
            if (i < 1) break
            val p = parts[i].uppercase(Locale.US)
            if (p.length == 2 && p.all { it in 'A'..'Z' }) return p
        }
        return ""
    }

    /**
     * 顺序：系统 region → locale 地区码 → 时区表 → 默认国内。CN=国内，其它任何地区=海外。
     * 纯函数：入参由调用方从系统读取（[systemRegion]/[systemLocale]/[systemTimeZone]）。
     */
    fun detect(regionRaw: String, locale: String, timeZone: String): RegionInfo {
        val region = regionRaw.trim().uppercase(Locale.US)
        if (region.isNotEmpty()) {
            return RegionInfo(region, region == "CN", "i18n.region", "系统区域", "", "")
        }
        val locRegion = regionFromLocale(locale)
        if (locRegion.isNotEmpty()) {
            return RegionInfo(locRegion, locRegion == "CN", "i18n.locale", "系统语言", locale, "")
        }
        if (timeZone.isNotEmpty()) {
            return RegionInfo(
                "", timeZone in DOMESTIC_TIMEZONES, "i18n.timezone", "系统时区", locale, timeZone,
            )
        }
        return RegionInfo.default()
    }

    fun detectFromSystem(
        locale: Locale = Locale.getDefault(),
        timeZoneId: String = TimeZone.getDefault().id,
    ): RegionInfo = detect(locale.country, locale.toLanguageTag(), timeZoneId)
}

// ============================================================================
// 工具清单
// ============================================================================

data class CloudToolSpec(
    val id: String,
    val label: String,
    val network: Boolean,
    val provider: String,
    val desc: String,
    val sends: String,
)

val CLOUD_TOOL_SPECS: List<CloudToolSpec> = listOf(
    CloudToolSpec(
        "weather", "天气", true,
        "国内：和风天气 / 高德；海外兜底：Open-Meteo（+ OSM Nominatim）",
        "当前天气 + 今日/3 日高低温、降水概率与天气现象（按设置的数据源自动选源/回落）",
        "城市名 → 所选数据源：和风天气 / 高德 / Open-Meteo（必要时 OpenStreetMap Nominatim）；无定位",
    ),
    CloudToolSpec(
        "time", "时间 / 日期", false, "本机时钟",
        "本地时间、日期、星期与时区（不联网）", "不发送（本机读取）",
    ),
    CloudToolSpec(
        "wiki", "维基百科摘要", true,
        "海外：Wikipedia（暂无可靠免费国内百科源）",
        "按提问语言查询维基百科条目摘要（zh / ja / en）；仅自动/仅海外可用，结果标「数据来源=海外」",
        "查询词 → Wikipedia REST API（仅国内模式不发送）",
    ),
    CloudToolSpec(
        "fx", "汇率换算", true,
        "海外：Frankfurter（暂无可靠免费国内汇率源）",
        "常用货币之间的参考汇率（只发货币代码，不发金额）；仅自动/仅海外可用，结果标「数据来源=海外」",
        "源/目标货币代码 → Frankfurter（仅国内模式不发送）",
    ),
    CloudToolSpec(
        "calc", "算式计算", false, "本机计算",
        "四则运算、括号与百分号（本机解析，不联网）", "不发送（本机计算）",
    ),
    CloudToolSpec(
        "unit", "单位换算", false, "本机计算",
        "长度 / 重量 / 温度 / 体积 / 速度换算（不联网）", "不发送（本机计算）",
    ),
)

val CLOUD_TOOL_IDS: List<String> = CLOUD_TOOL_SPECS.map { it.id }

fun normalizeSourcePref(raw: String?): String = when (raw?.trim()) {
    SOURCE_PREF_DOMESTIC -> SOURCE_PREF_DOMESTIC
    SOURCE_PREF_OVERSEAS -> SOURCE_PREF_OVERSEAS
    else -> SOURCE_PREF_AUTO
}

fun sourcePrefLabel(pref: String): String = when (pref) {
    SOURCE_PREF_DOMESTIC -> "仅国内"
    SOURCE_PREF_OVERSEAS -> "仅海外"
    else -> "自动（按地区）"
}

// ---- 城市 ----

const val CITY_MAX_LEN: Int = 40
private val CITY_RE = Regex(
    "^[\\u3400-\\u4DBF\\u4E00-\\u9FFF\\u3040-\\u30FF\\uAC00-\\uD7AFA-Za-z\\u00C0-\\u024F0-9 .,'\\-()·]+$",
)

/** 校验城市名：trim 后 1..40 字符；只允许文字/数字/空格与 . , ' - ( ) ·。返回 "" 合法。 */
fun validateCity(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return "请填写城市名（例如：东京 / Tokyo）"
    if (t.length > CITY_MAX_LEN) return "城市名最多 $CITY_MAX_LEN 个字符"
    if (!CITY_RE.matches(t)) return "城市名只能包含文字、空格和 . , ' - ( ) ·"
    return ""
}

// ---- QWeather Host / 第三方 Key ----

fun normalizeQWeatherHost(raw: String): String {
    var h = raw.trim().lowercase(Locale.US)
    if (h.startsWith("https://")) h = h.substring(8)
    if (h.startsWith("http://")) h = h.substring(7)
    while (h.endsWith("/")) h = h.dropLast(1)
    return h
}

private val QWEATHER_HOST_RE = Regex(
    "^[a-z0-9](?:[a-z0-9-]*[a-z0-9])?(?:\\.[a-z0-9](?:[a-z0-9-]*[a-z0-9])?)*\\.qweatherapi\\.com$",
)

/** 只接受 `*.qweatherapi.com`（避免把 Key 发到其它域名）。 */
fun validateQWeatherHost(raw: String): String {
    val h = normalizeQWeatherHost(raw)
    if (h.isEmpty()) return "请填写和风天气 API Host（控制台-设置里查看，形如 xxxx.qweatherapi.com）"
    if (h.length > 100) return "和风天气 API Host 过长"
    if (!QWEATHER_HOST_RE.matches(h)) {
        return "和风天气 API Host 格式不对（只支持 *.qweatherapi.com，不要带 https://、路径或端口）"
    }
    return ""
}

/** QWeather / 高德 Key：8–128 位字母数字下划线连字符；返回 "" 合法。 */
fun validateProviderKey(raw: String, label: String = "Key"): String {
    val k = raw.trim()
    if (k.isEmpty()) return "请填写$label"
    if (k.length < 8 || k.length > 128) return "$label 长度应为 8-128 个字符"
    if (!Regex("^[A-Za-z0-9_-]+$").matches(k)) return "$label 只能包含字母、数字、下划线和连字符"
    return ""
}

// ============================================================================
// 算式（递归下降；只接受数字与 + - * / ( ) . %，不使用 eval/脚本引擎）
// ============================================================================

class CalcParser(private val s: String) {
    private var i: Int = 0
    private var bad: Boolean = false

    fun parse(): Double {
        i = 0
        bad = false
        val v = expr()
        skipSpace()
        if (bad || i != s.length || !v.isFinite()) return Double.NaN
        return v
    }

    private fun skipSpace() {
        while (i < s.length && s[i] == ' ') i++
    }

    private fun peek(): Char = if (i < s.length) s[i] else '\u0000'

    private fun expr(): Double {
        var v = term()
        while (!bad) {
            skipSpace()
            when (peek()) {
                '+' -> { i++; v += term() }
                '-' -> { i++; v -= term() }
                else -> return v
            }
        }
        return v
    }

    private fun term(): Double {
        var v = factor()
        while (!bad) {
            skipSpace()
            when (peek()) {
                '*' -> { i++; v *= factor() }
                '/' -> {
                    i++
                    val d = factor()
                    if (bad || d == 0.0) {
                        bad = true
                        return 0.0
                    }
                    v /= d
                }
                else -> return v
            }
        }
        return v
    }

    private fun factor(): Double {
        skipSpace()
        when (peek()) {
            '+' -> { i++; return factor() }
            '-' -> { i++; return -factor() }
            '(' -> {
                i++
                val v = expr()
                skipSpace()
                if (peek() != ')') {
                    bad = true
                    return 0.0
                }
                i++
                return percentTail(v)
            }
        }
        val start = i
        var dots = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch in '0'..'9') {
                i++
            } else if (ch == '.') {
                dots++
                if (dots > 1) {
                    bad = true
                    return 0.0
                }
                i++
            } else {
                break
            }
        }
        if (i == start) {
            bad = true
            return 0.0
        }
        val num = s.substring(start, i).toDoubleOrNull()
        if (num == null || !num.isFinite()) {
            bad = true
            return 0.0
        }
        return percentTail(num)
    }

    private fun percentTail(v: Double): Double {
        skipSpace()
        if (peek() == '%') {
            i++
            return v / 100.0
        }
        return v
    }
}

fun evalExpression(expr: String): Double = CalcParser(expr).parse()

/** 从自然语言里提取算式（提示词注入模式用）；无明确提示词时只接受整句就是一个算式。 */
fun extractCalcExpr(text: String): String? {
    var t = text.trim()
    if (!Regex("[0-9]").containsMatchIn(t) || !Regex("[+\\-*/()%]").containsMatchIn(t)) return null
    var s = t
    var cue = false
    val lead = Regex("^(?:请|請|请问|請問|帮我|幫我|麻烦|麻煩|你)?\\s*(?:计算一下|計算一下|计算|計算|算一下|算算|算|求)\\s*")
    if (lead.containsMatchIn(s)) {
        s = lead.replace(s, "")
        cue = true
    }
    val tail = Regex(
        "\\s*(?:等于多少|等於多少|等于几|等於幾|等于什么|等於什麼|等于|等於|是多少呀|是多少啊|是多少|怎么算|怎麼算|结果|結果)\\s*[?？。!！]*$",
    )
    if (tail.containsMatchIn(s)) {
        s = tail.replace(s, "")
        cue = true
    }
    s = s.replace(Regex("[?？。!！\\s]"), "")
    if (s.isEmpty() || s.length > 64) return null
    if (!Regex("^[0-9+\\-*/().%]+$").matches(s)) return null
    if (!Regex("[+\\-*/]").containsMatchIn(s) || !Regex("[0-9]").containsMatchIn(s)) return null
    if (!cue) {
        // 没有「计算/等于」提示词时，只接受整句就是一个算式（避免误伤「我买了3-5个」）。
        val raw = t.replace(Regex("[?？。!！\\s]"), "")
        if (!Regex("^[0-9+\\-*/().%]+$").matches(raw)) return null
    }
    return s
}

// ============================================================================
// 单位换算（长度 / 重量 / 温度 / 体积 / 速度）
// ============================================================================

data class UnitDef(val id: String, val kind: String, val factor: Double, val aliases: List<String>)

val UNIT_SPECS: List<UnitDef> = listOf(
    UnitDef("km", "length", 1000.0, listOf("公里", "千米", "kilometers", "kilometer", "km")),
    UnitDef("m", "length", 1.0, listOf("米", "meters", "meter", "m")),
    UnitDef("cm", "length", 0.01, listOf("厘米", "centimeters", "centimeter", "cm")),
    UnitDef("mm", "length", 0.001, listOf("毫米", "millimeters", "millimeter", "mm")),
    UnitDef("mile", "length", 1609.344, listOf("英里", "miles", "mile")),
    UnitDef("ft", "length", 0.3048, listOf("英尺", "feet", "ft")),
    UnitDef("inch", "length", 0.0254, listOf("英寸", "inches", "inch")),
    UnitDef("nmi", "length", 1852.0, listOf("海里", "nmi")),
    UnitDef("yard", "length", 0.9144, listOf("码", "yards", "yard")),
    UnitDef("kg", "weight", 1.0, listOf("公斤", "千克", "kilograms", "kilogram", "kg")),
    UnitDef("g", "weight", 0.001, listOf("克", "grams", "gram", "g")),
    UnitDef("jin", "weight", 0.5, listOf("斤")),
    UnitDef("liang", "weight", 0.05, listOf("两")),
    UnitDef("lb", "weight", 0.45359237, listOf("磅", "pounds", "pound", "lbs", "lb")),
    UnitDef("oz", "weight", 0.028349523125, listOf("盎司", "ounces", "ounce", "oz")),
    UnitDef("tonne", "weight", 1000.0, listOf("吨", "tonnes", "tonne", "t")),
    UnitDef("c", "temp", 1.0, listOf("摄氏度", "摄氏", "℃", "°C", "celsius")),
    UnitDef("f", "temp", 1.0, listOf("华氏度", "华氏", "℉", "°F", "fahrenheit")),
    UnitDef("l", "volume", 1.0, listOf("升", "liters", "liter", "l")),
    UnitDef("ml", "volume", 0.001, listOf("毫升", "milliliters", "milliliter", "ml")),
    UnitDef("gal", "volume", 3.785411784, listOf("加仑", "gallons", "gallon")),
    UnitDef("kmh", "speed", 0.2777777778, listOf("公里每小时", "千米每小时", "km/h")),
    UnitDef("mph", "speed", 0.44704, listOf("英里每小时", "英里/小时", "mph")),
    UnitDef("ms", "speed", 1.0, listOf("米每秒", "米/秒", "m/s")),
    UnitDef("knot", "speed", 0.5144444444, listOf("节", "knots", "knot")),
)

private val UNIT_ALIAS_PATTERN: String =
    UNIT_SPECS.flatMap { it.aliases }.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }
private const val UNIT_TRIGGER =
    "等于|等於|换算成|换算为|转换为|轉換為|换成|換成|转成|轉成|变成|变为|转为|是|=|to|→|->"

fun findUnit(token: String): UnitDef? {
    val low = token.trim().lowercase(Locale.US)
    return UNIT_SPECS.firstOrNull { def -> def.aliases.any { it.lowercase(Locale.US) == low } }
}

data class UnitParse(val value: Double, val from: UnitDef, val to: UnitDef, val fromToken: String, val toToken: String)

fun parseUnit(text: String): UnitParse? {
    val re = Regex(
        "([0-9]+(?:\\.[0-9]+)?)\\s*($UNIT_ALIAS_PATTERN)\\s*(?:$UNIT_TRIGGER)\\s*(?:多少)?\\s*($UNIT_ALIAS_PATTERN)",
        RegexOption.IGNORE_CASE,
    )
    val m = re.find(text) ?: return null
    val from = findUnit(m.groupValues[2]) ?: return null
    val to = findUnit(m.groupValues[3]) ?: return null
    val value = m.groupValues[1].toDoubleOrNull() ?: return null
    if (!value.isFinite()) return null
    return UnitParse(value, from, to, m.groupValues[2], m.groupValues[3])
}

sealed class UnitConversion {
    data class Ok(val value: Double, val from: UnitDef, val to: UnitDef) : UnitConversion()
    object KindMismatch : UnitConversion()
    object Unknown : UnitConversion()
    object BadValue : UnitConversion()
}

private val CELSIUS_TOKEN_RE = Regex("摄氏|攝氏|℃|°c|celsius", RegexOption.IGNORE_CASE)

/** 解析 from/to 单位并换算；不同量纲返回 KindMismatch，未知单位 Unknown，非法数值 BadValue。 */
fun convertUnits(value: Double, fromToken: String, toToken: String): UnitConversion {
    if (!value.isFinite() || value < 0) return UnitConversion.BadValue
    val from = findUnit(fromToken) ?: return UnitConversion.Unknown
    val to = findUnit(toToken) ?: return UnitConversion.Unknown
    if (from.kind != to.kind) return UnitConversion.KindMismatch
    val result = if (from.kind == "temp") {
        val fromC = CELSIUS_TOKEN_RE.containsMatchIn(fromToken)
        val toC = CELSIUS_TOKEN_RE.containsMatchIn(toToken)
        val celsius = if (fromC) value else (value - 32.0) * 5.0 / 9.0
        if (toC) celsius else celsius * 9.0 / 5.0 + 32.0
    } else {
        value * from.factor / to.factor
    }
    if (!result.isFinite()) return UnitConversion.BadValue
    return UnitConversion.Ok(result, from, to)
}

// ============================================================================
// 货币 / 汇率 / 百科 / 天气句子的分类提取（提示词注入与旧式自然语言入口）
// ============================================================================

private val CURRENCY_PAIRS: List<Pair<String, String>> = listOf(
    "人民币" to "CNY", "人民幣" to "CNY", "RMB" to "CNY", "CNY" to "CNY",
    "美元" to "USD", "美金" to "USD", "USD" to "USD",
    "日元" to "JPY", "日币" to "JPY", "日幣" to "JPY", "JPY" to "JPY", "円" to "JPY",
    "欧元" to "EUR", "歐元" to "EUR", "EUR" to "EUR",
    "英镑" to "GBP", "英鎊" to "GBP", "GBP" to "GBP",
    "港币" to "HKD", "港元" to "HKD", "港幣" to "HKD", "HKD" to "HKD",
    "韩元" to "KRW", "韓元" to "KRW", "韩币" to "KRW", "韓幣" to "KRW", "KRW" to "KRW",
    "新台币" to "TWD", "新臺幣" to "TWD", "台币" to "TWD", "台幣" to "TWD", "TWD" to "TWD",
    "澳大利亚元" to "AUD", "澳元" to "AUD", "AUD" to "AUD",
    "加拿大元" to "CAD", "加元" to "CAD", "CAD" to "CAD",
    "新加坡元" to "SGD", "新币" to "SGD", "SGD" to "SGD",
    "瑞士法郎" to "CHF", "CHF" to "CHF",
    "泰铢" to "THB", "泰銖" to "THB", "THB" to "THB",
    "卢布" to "RUB", "盧布" to "RUB", "RUB" to "RUB",
    "印度卢比" to "INR", "INR" to "INR",
    "林吉特" to "MYR", "MYR" to "MYR",
    "越南盾" to "VND", "VND" to "VND",
    "印尼盾" to "IDR", "IDR" to "IDR",
    "菲律宾比索" to "PHP", "PHP" to "PHP",
    "新西兰元" to "NZD", "NZD" to "NZD",
    "瑞典克朗" to "SEK", "SEK" to "SEK",
    "挪威克朗" to "NOK", "NOK" to "NOK",
    "丹麦克朗" to "DKK", "DKK" to "DKK",
    "波兰兹罗提" to "PLN", "PLN" to "PLN",
    "土耳其里拉" to "TRY", "TRY" to "TRY",
    "南非兰特" to "ZAR", "ZAR" to "ZAR",
    "墨西哥比索" to "MXN", "MXN" to "MXN",
    "巴西雷亚尔" to "BRL", "BRL" to "BRL",
    "沙特里亚尔" to "SAR", "SAR" to "SAR",
    "阿联酋迪拉姆" to "AED", "AED" to "AED",
)

private val CURRENCY_ZH: Map<String, String> = mapOf(
    "CNY" to "人民币", "USD" to "美元", "JPY" to "日元", "EUR" to "欧元", "GBP" to "英镑",
    "HKD" to "港币", "KRW" to "韩元", "TWD" to "新台币", "AUD" to "澳元", "CAD" to "加元",
    "SGD" to "新加坡元", "CHF" to "瑞士法郎", "THB" to "泰铢", "RUB" to "卢布", "INR" to "印度卢比",
    "MYR" to "林吉特", "VND" to "越南盾", "IDR" to "印尼盾", "PHP" to "菲律宾比索", "NZD" to "新西兰元",
    "SEK" to "瑞典克朗", "NOK" to "挪威克朗", "DKK" to "丹麦克朗", "PLN" to "波兰兹罗提",
    "TRY" to "土耳其里拉", "ZAR" to "南非兰特", "MXN" to "墨西哥比索", "BRL" to "巴西雷亚尔",
    "SAR" to "沙特里亚尔", "AED" to "阿联酋迪拉姆",
)

private val CURRENCY_PATTERN: String =
    CURRENCY_PAIRS.map { it.first }.sortedByDescending { it.length }.joinToString("|") { Regex.escape(it) }

/** 货币别名 → ISO 代码（未知别名返回大写原值）。 */
fun currencyCode(token: String): String {
    val t = token.trim()
    CURRENCY_PAIRS.firstOrNull { it.first.equals(t, ignoreCase = true) }?.let { return it.second }
    return t.uppercase(Locale.US)
}

fun currencyZh(code: String): String = CURRENCY_ZH[code.uppercase(Locale.US)] ?: code

data class FxParse(val amount: Double, val from: String, val to: String)

fun parseFx(text: String): FxParse? {
    if (!Regex("换|換|兑|兌|等于|等於|=|to|→|->|多少|汇率|匯率|/|exchange", RegexOption.IGNORE_CASE).containsMatchIn(text)) {
        return null
    }
    val re = Regex("($CURRENCY_PATTERN)", RegexOption.IGNORE_CASE)
    val codes = ArrayList<String>()
    for (m in re.findAll(text)) {
        val code = currencyCode(m.groupValues[1])
        if (code.isNotEmpty() && code !in codes) codes.add(code)
    }
    if (codes.size < 2) return null
    val from = codes[0]
    val to = codes[1]
    if (from == to) return null
    var amount = 1.0
    val first = Regex(CURRENCY_PATTERN, RegexOption.IGNORE_CASE).find(text)
    if (first != null) {
        val prefix = text.substring(0, first.range.first)
        val nm = Regex("([0-9]+(?:\\.[0-9]+)?)").find(prefix)
        if (nm != null) {
            val v = nm.groupValues[1].toDoubleOrNull()
            if (v != null && v.isFinite() && v > 0 && v <= 1e12) amount = v
        }
    }
    return FxParse(amount, from, to)
}

/** 从「维基百科 量子力学 / 什么是量子力学」提取词条名；不命中返回 null。 */
fun extractWikiTopic(text: String): String? {
    val trimmed = text.trim()
    val base = trimmed.replace(Regex("[?？。!！.\\s]+$"), "")
    val cue = Regex("维基|維基|百科|wiki|wikipedia|介绍一下|介紹一下|とは|って何|ってなに", RegexOption.IGNORE_CASE)
        .containsMatchIn(base) ||
        Regex("(是什么|是什麼|是谁|是誰|什么意思|什麼意思)$").containsMatchIn(base) ||
        Regex("^(什么是|什麼是|谁是|誰是|何为|何為)").containsMatchIn(base)
    if (!cue) return null
    var s = base
    s = s.replace(Regex("^(?:请|請|请问|請問|帮我|幫我|麻烦|麻煩|你|能不能|可以|我想知道|想知道|告诉我|告訴我)\\s*"), "")
    s = s.replace(
        Regex("^(?:查一下|查查|查询|查詢|查|介绍一下|介紹一下|介绍下|介紹下|说说|說說|讲讲|講講|维基百科|維基百科|维基|維基|百科)\\s*"),
        "",
    )
    s = s.replace(Regex("\\s*(?:的)?(?:维基百科|維基百科|维基|維基|百科)\\s*$"), "")
    s = s.replace(
        Regex("\\s*(?:是谁|是誰|是什么|是什麼|是什么意思|是什麼意思|什么意思|什麼意思|是什么东西|是什麼東西|的简介|的簡介|简介|簡介)\\s*$"),
        "",
    )
    s = s.replace(Regex("^[：:\\s]+"), "")
    s = s.replace(Regex("^[「『\"'《]+"), "")
    s = s.replace(Regex("[」』\"'》]+$"), "")
    s = s.replace(Regex("^(什么是|什麼是|何为|何為|谁是|誰是)\\s*"), "")
    s = s.trim()
    if (s.isEmpty() || s.length > 60) return null
    if (Regex("[\\u0000-\\u001F]").containsMatchIn(s)) return null
    if (s == "什么" || s == "什麼" || s == "谁" || s == "誰" || s == "介绍" || s == "介紹") return null
    return s
}

fun isWeatherQuery(t: String): Boolean =
    Regex("天气|天氣|天気|气温|氣溫|温度|溫度|下雨|下雪|降水|冷不冷|热不热|熱不熱|多少度|几度|何度|雨(?:吗|嗎|が|は)|雪(?:吗|嗎|が|は)").containsMatchIn(t)

fun isTimeQuery(t: String): Boolean = Regex(
    "几点|几时|什麼時|什么时候|时[间刻].*(样|多少|几)|现在.*时[间刻]|当[前刻].*时[间刻]|日期|几号|星期几|周几|礼拜几|何時|何日|何曜日|今日は何日|いま.*なんじ|なんじ",
).containsMatchIn(t)

private val WEATHER_CITY_RE = Regex(
    "^\\s*(?:帮我|幫我|请问|請問|麻烦|麻煩|请|請|我想|想知道)?\\s*(?:查一下|查查|查询|查詢|查|看看)?\\s*" +
        "([\\u4e00-\\u9fffA-Za-z\\u3040-\\u30ff·.'\\- ]{2,20}?)\\s*" +
        "(?:今天|明天|后天|後天|今日|明日|现在|現在|此刻|目前)?\\s*" +
        "(?:会|會|要|能|可能|应该|應該)?\\s*的?\\s*" +
        "(?:天气|天氣|天気|气温|氣溫|温度|溫度|下雨|下雪|降水|冷不冷|热不热|熱不熱|多少度|几度|何度|雨(?:吗|嗎|が|は)|雪(?:吗|嗎|が|は))",
)

private val WEATHER_CITY_STOP: List<String> = listOf(
    "今天", "明天", "后天", "後天", "今日", "明日", "现在", "現在", "此刻", "目前",
    "这边", "這邊", "那里", "那邊", "这里", "這裡", "外面", "帮我", "幫我", "请问", "請問",
    "麻烦", "麻煩", "查一下", "查查", "查询", "查詢", "一下", "看看", "天气", "天氣", "天気",
    "的", "吗", "嗎", "呢", "啊", "下周", "下週", "这周", "這周", "本周", "本週", "周末", "週末",
    "星期", "礼拜", "禮拜", "上午", "下午", "早上", "晚上", "今晚", "明早", "明晚", "中午",
    "凌晨", "夜里", "夜裡", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六", "星期日",
    "星期天", "周一", "周二", "周三", "周四", "周五", "周六", "周日", "周天",
    "礼拜一", "礼拜二", "礼拜三", "礼拜四", "礼拜五", "礼拜六", "礼拜日", "礼拜天",
)

/** 从「北京今天天气怎么样」提取城市；没有明确城市/校验不过返回 null（调用方回退设置城市）。 */
fun extractWeatherCity(text: String): String? {
    val m = WEATHER_CITY_RE.find(text.trim()) ?: return null
    var c = m.groupValues[1]
    for (stop in WEATHER_CITY_STOP) c = c.replace(stop, "")
    c = c.trim()
    if (c.length < 2) return null
    if (!Regex("[\\u4e00-\\u9fffA-Za-z\\u3040-\\u30ff\\uac00-\\ud7af]").containsMatchIn(c)) return null
    if (validateCity(c).isNotEmpty()) return null
    return c
}

/** 同步分类（顺序即优先级：天气 → 时间 → 汇率 → 单位 → 算式 → 百科）；不认识返回 ""。 */
fun classifyToolText(text: String): String {
    val t = text.trim()
    if (t.isEmpty()) return ""
    if (isWeatherQuery(t)) return "weather"
    if (isTimeQuery(t)) return "time"
    if (parseFx(t) != null) return "fx"
    if (parseUnit(t) != null) return "unit"
    if (extractCalcExpr(t) != null) return "calc"
    if (extractWikiTopic(t) != null) return "wiki"
    return ""
}

// ============================================================================
// 文案小工具（与鸿蒙 CloudTools 保持同口径）
// ============================================================================

fun pad2(n: Int): String = if (n < 10) "0$n" else "$n"

/** 保留 1 位小数（四舍五入，固定 1 位）。 */
fun fmt1(n: Double): String = String.format(Locale.US, "%.1f", Math.round(n * 10.0) / 10.0)

fun fmtInt(n: Double): String = Math.round(n).toString()

/** 去掉小数尾零（单位 / 汇率显示）。 */
fun trimDec(v: Double, digits: Int): String {
    var s = String.format(Locale.US, "%.${digits}f", v)
    if (s.contains('.')) {
        while (s.endsWith("0")) s = s.dropLast(1)
        if (s.endsWith(".")) s = s.dropLast(1)
    }
    if (s.isEmpty() || s == "-0") return "0"
    return s
}

/** '2026-12-14' → '12月14日'；格式不对返回 ''。 */
fun shortDate(iso: String): String {
    val parts = iso.split('-')
    if (parts.size < 3) return ""
    val m = parts[1].toIntOrNull() ?: return ""
    val d = parts[2].toIntOrNull() ?: return ""
    return "${m}月${d}日"
}

/** 日本/欧美等天气文本 → 假名（G2P 只读假名/常见汉字，统一用假名最稳）。 */
fun weatherJaFromZh(zh: String): String {
    val t = zh
    if (t.contains('雷')) return "かみなり"
    if (t.contains('雪')) return "ゆき"
    if (t.contains('雨')) {
        if (t.contains('小')) return "こさめ"
        if (Regex("大|暴|强|強").containsMatchIn(t)) return "つよいあめ"
        if (Regex("阵|陣").containsMatchIn(t)) return "にわかあめ"
        return "あめ"
    }
    if (Regex("雾|霧|霾|沙|尘|塵|风|風").containsMatchIn(t)) return "かぜ"
    if (t.contains('晴')) return "はれ"
    return "くもり"
}

/** WMO weather code（Open-Meteo）→ 中文/假名天气描述。 */
fun weatherDesc(code: Int): Pair<String, String> = when (code) {
    0 -> "晴" to "はれ"
    1 -> "大部晴朗" to "おおむねはれ"
    2 -> "多云" to "くもり"
    3 -> "阴" to "くもり"
    45, 48 -> "雾" to "きり"
    51, 53, 55, 56, 57 -> "毛毛雨" to "こさめ"
    61, 63 -> "雨" to "あめ"
    65 -> "大雨" to "つよいあめ"
    66, 67 -> "冻雨" to "あめ"
    71, 73, 75, 77, 85, 86 -> "雪" to "ゆき"
    80, 81, 82 -> "阵雨" to "にわかあめ"
    95, 96, 99 -> "雷雨" to "かみなり"
    else -> "多云" to "くもり"
}

private val KANA_DIGITS = listOf("ゼロ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう")
val KANA_MONTHS = listOf(
    "いちがつ", "にがつ", "さんがつ", "しがつ", "ごがつ", "ろくがつ",
    "しちがつ", "はちがつ", "くがつ", "じゅうがつ", "じゅういちがつ", "じゅうにがつ",
)
val WEEKDAY_ZH: List<String> = listOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")
val WEEKDAY_JA: List<String> = listOf("日曜日", "月曜日", "火曜日", "水曜日", "木曜日", "金曜日", "土曜日")

/** 0-9999 的日语假名读法（TTS 用：G2P 会吞阿拉伯数字）；超出按 9999。 */
fun jaKanaInt(n: Int): String {
    var v = Math.round(Math.abs(n.toDouble())).toInt()
    if (v > 9999) v = 9999
    if (v == 0) return KANA_DIGITS[0]
    val out = StringBuilder()
    val thousands = v / 1000
    val hundreds = (v % 1000) / 100
    val tens = (v % 100) / 10
    val ones = v % 10
    if (thousands > 0) {
        out.append(
            when (thousands) {
                1 -> "せん"
                3 -> "さんぜん"
                8 -> "はっせん"
                else -> KANA_DIGITS[thousands] + "せん"
            },
        )
    }
    if (hundreds > 0) {
        out.append(
            when (hundreds) {
                1 -> "ひゃく"
                3 -> "さんびゃく"
                6 -> "ろっぴゃく"
                8 -> "はっぴゃく"
                else -> KANA_DIGITS[hundreds] + "ひゃく"
            },
        )
    }
    if (tens > 0) {
        if (tens == 1) out.append("じゅう") else out.append(KANA_DIGITS[tens]).append("じゅう")
    }
    if (ones > 0) out.append(KANA_DIGITS[ones])
    return out.toString()
}

/** 日期的日语读法（1-31；1-10 用特殊读法）。用 Android 已有的 jaNum 读 11+。 */
fun jaDayOfMonth(d: Int): String {
    val special = listOf(
        "", "ついたち", "ふつか", "みっか", "よっか", "いつか",
        "むいか", "なのか", "ようか", "ここのか", "とおか",
    )
    if (d in 1..10) return special[d]
    return com.livetts.android.persona.jaNum(d) + "にち"
}
