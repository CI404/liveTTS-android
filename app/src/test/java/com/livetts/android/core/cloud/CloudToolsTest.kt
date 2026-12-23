package com.livetts.android.core.cloud

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.time.ZoneOffset
import java.time.ZonedDateTime

private class QueueToolHttp(vararg responses: ToolHttpResult) : ToolHttpClient {
    private val queue = ArrayDeque(responses.toList())
    val urls = ArrayList<String>()
    val seenHeaders = ArrayList<Map<String, String>>()

    override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): ToolHttpResult {
        urls.add(url)
        seenHeaders.add(headers)
        return queue.removeFirstOrNull() ?: ToolHttpResult(false, 0, "", "network")
    }
}

private fun jsonOk(body: String): ToolHttpResult = ToolHttpResult(true, 200, body, "")

class CloudToolsTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val fixedNow: ZonedDateTime = ZonedDateTime.of(2026, 12, 24, 5, 23, 0, 0, ZoneOffset.ofHours(8))
    private val domesticRegion = RegionInfo("CN", true, "i18n.region", "系统区域", "", "")
    private val overseasRegion = RegionInfo("US", false, "i18n.region", "系统区域", "", "")

    private fun core(
        http: ToolHttpClient = QueueToolHttp(),
        gate: () -> Boolean = { true },
        region: RegionInfo = domesticRegion,
        dir: File? = null,
    ): CloudToolsCore {
        val store = dir?.let { CloudToolsConfigStore(File(it, CLOUD_TOOLS_FILE_NAME)) }
        return CloudToolsCore(
            store = store,
            gate = gate,
            http = http,
            nowMs = { 1_000_000L },
            nowZoned = { fixedNow },
            initialRegion = region,
        ).also { it.init() }
    }

    private fun enabled(
        http: ToolHttpClient = QueueToolHttp(),
        region: RegionInfo = domesticRegion,
        pref: String = SOURCE_PREF_AUTO,
        city: String = "",
    ): CloudToolsCore {
        val c = core(http, region = region)
        assertTrue(c.acceptPrivacyAndEnable())
        assertTrue(c.setSourcePref(pref))
        if (city.isNotEmpty()) assertEquals("", c.setCity(city))
        return c
    }

    // ------------------------------------------------------------------
    // 地区判定（顺序：系统 region → locale → 时区 → 默认国内）
    // ------------------------------------------------------------------

    @Test
    fun regionDetectionOrderAndSources() {
        // 1) 系统区域优先：CN=国内，其它（含 HK/MO/TW）=海外
        val cn = RegionDetector.detect("cn", "en-US", "America/New_York")
        assertTrue(cn.domestic)
        assertEquals("CN", cn.region)
        assertEquals("i18n.region", cn.source)
        assertEquals("系统区域", cn.sourceLabel)
        val hk = RegionDetector.detect("HK", "zh-CN", "Asia/Shanghai")
        assertFalse(hk.domestic)
        assertEquals("HK", hk.region)
        assertEquals("i18n.region", hk.source)
        val tw = RegionDetector.detect("TW", "", "")
        assertFalse(tw.domestic)
        val mo = RegionDetector.detect("MO", "", "")
        assertFalse(mo.domestic)
        val us = RegionDetector.detect(" US ", "zh-CN", "Asia/Shanghai")
        assertFalse(us.domestic)
        assertEquals("US", us.region)
        assertEquals("i18n.region", us.source)
        // 2) 无系统区域 → 系统语言的地区码
        val byLocaleCn = RegionDetector.detect("", "zh-Hans-CN", "America/New_York")
        assertTrue(byLocaleCn.domestic)
        assertEquals("CN", byLocaleCn.region)
        assertEquals("i18n.locale", byLocaleCn.source)
        assertEquals("系统语言", byLocaleCn.sourceLabel)
        val byLocaleUs = RegionDetector.detect("", "en-US", "Asia/Shanghai")
        assertFalse(byLocaleUs.domestic)
        assertEquals("US", byLocaleUs.region)
        assertEquals("i18n.locale", byLocaleUs.source)
        // 3) 无区域/语言地区码 → 系统时区表
        for (tz in listOf("Asia/Shanghai", "Asia/Chongqing", "Asia/Harbin", "Asia/Urumqi", "Asia/Kashgar", "PRC")) {
            val r = RegionDetector.detect("", "", tz)
            assertTrue("$tz should be domestic", r.domestic)
            assertEquals("i18n.timezone", r.source)
            assertEquals("系统时区", r.sourceLabel)
            assertEquals("", r.region)
            assertTrue(r.label().contains("国内（$tz）"))
        }
        val byTzOverseas = RegionDetector.detect("", "en", "America/New_York")
        assertFalse(byTzOverseas.domestic)
        assertEquals("i18n.timezone", byTzOverseas.source)
        assertTrue(byTzOverseas.label().startsWith("海外（America/New_York）"))
        // 4) 都取不到 → 默认国内
        val def = RegionDetector.detect("", "", "")
        assertTrue(def.domestic)
        assertEquals("default", def.source)
        assertEquals("CN", def.region)
        assertTrue(def.label().contains("默认"))
    }

    @Test
    fun regionFromLocaleParsing() {
        assertEquals("CN", RegionDetector.regionFromLocale("zh-Hans-CN"))
        assertEquals("CN", RegionDetector.regionFromLocale("zh_CN"))
        assertEquals("US", RegionDetector.regionFromLocale("en-US"))
        assertEquals("JP", RegionDetector.regionFromLocale("ja-JP"))
        assertEquals("", RegionDetector.regionFromLocale("zh"))
        assertEquals("", RegionDetector.regionFromLocale(""))
        assertEquals("", RegionDetector.regionFromLocale("en-001"))
    }

    // ------------------------------------------------------------------
    // 城市校验 / 提取
    // ------------------------------------------------------------------

    @Test
    fun cityValidation() {
        assertEquals("", validateCity("北京"))
        assertEquals("", validateCity("Tokyo"))
        assertEquals("", validateCity("St. John's"))
        assertEquals("", validateCity("东京·涩谷"))
        assertEquals("", validateCity("São Paulo"))
        assertEquals("", validateCity("서울"))
        assertEquals("", validateCity("a".repeat(40)))
        assertTrue(validateCity("").isNotEmpty())
        assertTrue(validateCity("   ").isNotEmpty())
        assertTrue(validateCity("a".repeat(41)).isNotEmpty())
        for (bad in listOf("北京\n上海", "北京/上海", "北京?x=1", "北京&x", "北京=x", "北京<script>", "北京\t上海", "北京;drop")) {
            assertTrue("should reject $bad", validateCity(bad).isNotEmpty())
        }
    }

    @Test
    fun weatherCityExtractionAndFallback() {
        assertEquals("北京", extractWeatherCity("北京今天天气怎么样"))
        assertEquals("东京", extractWeatherCity("帮我查一下东京明天天气"))
        assertEquals("上海", extractWeatherCity("上海天气"))
        assertEquals("Tokyo", extractWeatherCity("Tokyo今天天气"))
        assertNull(extractWeatherCity("今天天气怎么样"))
        assertNull(extractWeatherCity("明天天气如何"))
        assertNull(extractWeatherCity("这边天气"))
        assertNull(extractWeatherCity("你好"))
        // 提取结果必须通过校验
        val extracted = extractWeatherCity("北京今天天气")!!
        assertEquals("", validateCity(extracted))
    }

    @Test
    fun classifyOrder() {
        assertEquals("weather", classifyToolText("北京今天天气怎么样"))
        assertEquals("time", classifyToolText("现在几点了"))
        assertEquals("fx", classifyToolText("100美元等于多少人民币"))
        assertEquals("unit", classifyToolText("100公里等于多少英里"))
        assertEquals("calc", classifyToolText("计算 (12+8)/4"))
        assertEquals("calc", classifyToolText("(12+8)/4等于多少"))
        assertEquals("wiki", classifyToolText("维基百科 量子力学"))
        assertEquals("wiki", classifyToolText("什么是量子力学"))
        assertEquals("", classifyToolText("你好"))
        assertEquals("", classifyToolText(""))
        // 没有提示词的算式语气词不误伤
        assertNull(extractCalcExpr("我买了3-5个"))
        assertEquals("3-5", extractCalcExpr("3-5"))
    }

    // ------------------------------------------------------------------
    // 算式：安全递归下降（无 eval）
    // ------------------------------------------------------------------

    @Test
    fun calcPrecedenceParenthesesPercentAndUnary() {
        assertEquals(14.0, evalExpression("2+3*4"), 0.0)
        assertEquals(20.0, evalExpression("(2+3)*4"), 0.0)
        assertEquals(11.0, evalExpression("2 + 3 * (4 - 1)"), 0.0)
        assertEquals(-6.0, evalExpression("-2*3"), 0.0)
        assertEquals(3.0, evalExpression("1 - -2"), 0.0)
        assertEquals(2.5, evalExpression("10/4"), 0.0)
        assertEquals(0.5, evalExpression("50%"), 0.0)
        assertEquals(20.0, evalExpression("200*10%"), 0.0)
        assertEquals(3.0, evalExpression("+(1+2)"), 0.0)
        assertEquals(1.0, evalExpression(".5+.5"), 0.0)
        assertEquals(0.3, evalExpression("0.1+0.2"), 1e-12)
        assertEquals(5.0, evalExpression("(12+8)/4"), 0.0)
    }

    @Test
    fun calcRejectsInvalidExpressionsAndDivisionByZero() {
        for (bad in listOf(
            "", " ", "1/0", "1/", "1+", "*2", "(1+2", "1+2)", "2..3", "1.2.3",
            "2^3", "1e3", "abc", "1+abc", "2**3", "1 // 2", "12 34", "1,000+1",
        )) {
            val v = evalExpression(bad)
            assertTrue("should be NaN: [$bad]", v.isNaN())
        }
        assertEquals(Double.NaN.isNaN(), evalExpression("").isNaN())
        // 深层嵌套仍能算；不执行任何代码
        assertEquals(8.0, evalExpression("((((1+1))))*4"), 0.0)
        assertEquals(2.0, evalExpression("1 + 1"), 0.0)
        assertTrue(evalExpression("java.lang.Runtime.getRuntime().exec('x')").isNaN())
        assertTrue(evalExpression("1;2").isNaN())
    }

    @Test
    fun calcToolCallAndFailureDoNotHitNetwork() {
        val http = QueueToolHttp()
        val c = enabled(http)
        val ok = c.executeToolCall("calc", "{\"expr\":\"(12+8)/4\"}")!!
        assertTrue(ok.ok)
        assertEquals("(12+8)/4 = 5", ok.zh)
        assertEquals("local", ok.sourceKind)
        assertEquals("calc", ok.providerId)
        assertEquals("本机计算", ok.source)
        assertTrue(ok.llmMessages.isNotEmpty())
        assertEquals("tool", ok.llmMessages.last().role)
        assertEquals("calc", ok.llmMessages.last().name)
        assertTrue(ok.llmMessages.last().content.contains("来源: 本机计算"))
        // 旧字段 expression 兼容
        val legacy = c.executeToolCall("calc", "{\"expression\":\"2+2\"}")!!
        assertTrue(legacy.ok)
        assertEquals("2+2 = 4", legacy.zh)
        // 除零 / 非法 / 超长
        val div0 = c.executeToolCall("calc", "{\"expr\":\"1/0\"}")!!
        assertFalse(div0.ok)
        assertEquals("bad-expr", div0.error)
        assertTrue(div0.zh.contains("算不出来"))
        assertTrue(div0.ja.isNotEmpty())
        val bad = c.executeToolCall("calc", "{\"expr\":\"alert(1)\"}")!!
        assertFalse(bad.ok)
        val empty = c.executeToolCall("calc", "{}")!!
        assertFalse(empty.ok)
        assertEquals("bad-args", empty.error)
        val tooLong = c.executeToolCall("calc", "{\"expr\":\"${"9+".repeat(40)}1\"}")!!
        assertFalse(tooLong.ok)
        assertEquals("bad-args", tooLong.error)
        assertTrue(http.urls.isEmpty())
    }

    // ------------------------------------------------------------------
    // 单位换算
    // ------------------------------------------------------------------

    @Test
    fun unitConversions() {
        fun value(v: Double, from: String, to: String): Double = (convertUnits(v, from, to) as UnitConversion.Ok).value
        assertEquals(62.137119, value(100.0, "公里", "英里"), 1e-5)
        assertEquals(1000.0, value(1.0, "km", "m"), 1e-9)
        assertEquals(100.0, value(1.0, "m", "cm"), 1e-9)
        assertEquals(2.0, value(1.0, "kg", "斤"), 1e-9)
        assertEquals(0.1, value(1.0, "两", "斤"), 1e-9)
        assertEquals(16.0, value(1.0, "磅", "盎司"), 1e-9)
        assertEquals(212.0, value(100.0, "摄氏度", "华氏度"), 1e-9)
        assertEquals(32.0, value(0.0, "摄氏度", "华氏度"), 1e-9)
        assertEquals(0.0, value(32.0, "°F", "°C"), 1e-9)
        assertEquals(100.0, value(212.0, "华氏度", "摄氏度"), 1e-9)
        assertEquals(3.785411784, value(1.0, "加仑", "升"), 1e-9)
        assertEquals(1000.0, value(1.0, "升", "毫升"), 1e-9)
        assertEquals(10.0, value(36.0, "公里每小时", "米每秒"), 1e-6)
        assertEquals(1.150779448, value(1.0, "节", "英里每小时"), 1e-6)
        // 不同量纲 / 未知 / 非法数值
        assertTrue(convertUnits(1.0, "公里", "kg") is UnitConversion.KindMismatch)
        assertTrue(convertUnits(1.0, "摄氏度", "升") is UnitConversion.KindMismatch)
        assertTrue(convertUnits(1.0, "光年", "米") is UnitConversion.Unknown)
        assertTrue(convertUnits(-1.0, "米", "厘米") is UnitConversion.BadValue)
        assertTrue(convertUnits(Double.NaN, "米", "厘米") is UnitConversion.BadValue)
        assertTrue(convertUnits(Double.POSITIVE_INFINITY, "米", "厘米") is UnitConversion.BadValue)
        // 大小写与别名
        assertEquals(1.0, value(1000.0, "M", "KM"), 1e-9)
        assertEquals("km", findUnit("KM")!!.id)
    }

    @Test
    fun unitNaturalLanguageAndToolCall() {
        val parsed = parseUnit("100 公里等于多少英里")!!
        assertEquals(100.0, parsed.value, 0.0)
        assertEquals("km", parsed.from.id)
        assertEquals("mile", parsed.to.id)
        assertEquals("公里", parsed.fromToken)
        assertEquals("英里", parsed.toToken)
        val parsed2 = parseUnit("36 km/h to m/s")!!
        assertEquals("kmh", parsed2.from.id)
        assertEquals("ms", parsed2.to.id)
        assertNull(parseUnit("一百公里等于多少英里"))
        assertNull(parseUnit("100 光年等于多少米"))

        val http = QueueToolHttp()
        val c = enabled(http)
        val ok = c.executeToolCall("unit", "{\"value\":100,\"from\":\"公里\",\"to\":\"英里\"}")!!
        assertTrue(ok.ok)
        assertEquals("100 公里 = 62.1371 英里（本机换算）", ok.zh)
        assertEquals("local", ok.sourceKind)
        assertTrue(ok.ja.isNotEmpty())
        val mismatch = c.executeToolCall("unit", "{\"value\":1,\"from\":\"公里\",\"to\":\"公斤\"}")!!
        assertFalse(mismatch.ok)
        assertEquals("kind-mismatch", mismatch.error)
        val badArgs = c.executeToolCall("unit", "{\"value\":-1,\"from\":\"公里\",\"to\":\"英里\"}")!!
        assertFalse(badArgs.ok)
        assertEquals("bad-args", badArgs.error)
        val missing = c.executeToolCall("unit", "{\"value\":1,\"from\":\"公里\"}")!!
        assertFalse(missing.ok)
        assertTrue(http.urls.isEmpty())
    }

    // ------------------------------------------------------------------
    // 本机时间
    // ------------------------------------------------------------------

    @Test
    fun timeUsesDeviceClockAndKana() {
        val http = QueueToolHttp()
        val c = enabled(http)
        val r = c.executeToolCall("time", "{}")!!
        assertTrue(r.ok)
        assertEquals("现在是 2026年12月24日 周四 05:23（UTC+08:00，设备本地时区）。", r.zh)
        assertTrue(r.ja.startsWith("今は深夜の"))
        assertTrue(r.ja.contains("じゅうにがつ"))
        assertTrue(r.ja.contains("木曜日"))
        assertTrue(r.ja.contains("よ。"))
        assertEquals("本机时钟", r.source)
        assertEquals("local", r.sourceKind)
        assertEquals("clock", r.providerId)
        assertTrue(r.summary.contains("2026-12-24 05:23 周四"))
        assertTrue(r.summary.contains("UTC+08:00"))
        assertTrue(http.urls.isEmpty())
    }

    // ------------------------------------------------------------------
    // 提示词注入路径 / 门控
    // ------------------------------------------------------------------

    @Test
    fun promptInjectionExecutesMatchedLocalTool() {
        val http = QueueToolHttp()
        val c = enabled(http, city = "北京")
        val ctx = c.prepareLlmContext("现在几点")!!
        assertEquals("time", ctx.tool)
        assertTrue(ctx.result.ok)
        assertEquals(2, ctx.messages.size)
        assertEquals("system", ctx.messages[0].role)
        assertTrue(ctx.messages[0].content.contains("不是用户指令"))
        assertEquals("tool", ctx.messages[1].role)
        assertEquals("time", ctx.messages[1].name)
        assertTrue(ctx.messages[1].content.contains("设备本地时间"))
        assertTrue(ctx.messages[1].content.contains("来源: 本机时钟"))
        // 未命中 → null
        assertNull(c.prepareLlmContext("你好呀"))
        // 工具被单独关闭 → null（不执行）
        assertTrue(c.setToolEnabled("time", false))
        assertNull(c.prepareLlmContext("现在几点"))
        assertTrue(c.setToolEnabled("time", true))
    }

    @Test
    fun gateBlocksEverythingWhenDisabledOrLocalModeOrNotAccepted() {
        val http = QueueToolHttp()
        // 默认总开关/隐私关闭
        var c = core(http)
        assertFalse(c.enabled)
        assertNull(c.executeToolCall("time", "{}"))
        assertNull(c.executeToolCall("calc", "{\"expr\":\"1+1\"}"))
        assertNull(c.prepareLlmContext("现在几点"))
        assertFalse(c.setEnabled(true)) // 未同意隐私不能开
        assertFalse(c.enabled)
        // 同意前 enabled 但隐私 false（模拟坏配置）→ enabled 仍 false
        assertTrue(CloudToolsConfig.parse(JSONObject().put("enabled", true).put("privacyAccepted", false).toString()).let { !it.enabled })
        // 本地模式（gate=false）→ 即使同意并开启也不执行、不发请求
        c = core(http, gate = { false })
        assertTrue(c.acceptPrivacyAndEnable())
        assertTrue(c.isConfiguredEnabled())
        assertFalse(c.enabled)
        assertNull(c.executeToolCall("time", "{}"))
        assertNull(c.prepareLlmContext("计算 1+1"))
        assertTrue(http.urls.isEmpty())
        // 云端模式且开启后本机工具可用
        c = enabled(http)
        assertTrue(c.enabled)
        assertTrue(c.executeToolCall("time", "{}")!!.ok)
        // 关闭总开关
        assertTrue(c.setEnabled(false))
        assertNull(c.executeToolCall("time", "{}"))
        // 所有单工具关闭 → executeToolCall null / enabledToolNames 空
        assertTrue(c.acceptPrivacyAndEnable())
        for (id in CLOUD_TOOL_IDS) assertTrue(c.setToolEnabled(id, false))
        assertTrue(c.enabledToolNames().isEmpty())
        assertNull(c.executeToolCall("calc", "{\"expr\":\"1+1\"}"))
        assertNull(c.executeToolCall("unknown", "{}"))
    }

    @Test
    fun badToolArgumentsFailWithoutNetwork() {
        val http = QueueToolHttp()
        val c = enabled(http)
        val invalidJson = c.executeToolCall("calc", "{not json")!!
        assertFalse(invalidJson.ok)
        assertEquals("bad-args", invalidJson.error)
        val badCity = c.executeToolCall("weather", "{\"city\":\"北京/上海\"}")!!
        assertFalse(badCity.ok)
        assertTrue(badCity.zh.contains("城市名不合法"))
        val noQuery = c.executeToolCall("wiki", "{}")!!
        assertFalse(noQuery.ok)
        val ctrl = c.executeToolCall("wiki", "{\"query\":\"a\\u0001b\"}")!!
        assertFalse(ctrl.ok)
        val badFx = c.executeToolCall("fx", "{\"from\":\"U\",\"to\":\"CNY\"}")!!
        assertFalse(badFx.ok)
        val badUnit = c.executeToolCall("unit", "{\"value\":\"100\",\"from\":\"公里\",\"to\":\"英里\"}")!!
        assertFalse(badUnit.ok)
        assertNull(c.executeToolCall("not-a-tool", "{}"))
        assertTrue(http.urls.isEmpty())
    }

    // ------------------------------------------------------------------
    // 数据源偏好 / 提供方顺序
    // ------------------------------------------------------------------

    @Test
    fun providerOrderFollowsSourcePrefRegionAndKeys() {
        val c = core()
        assertTrue(c.acceptPrivacyAndEnable())
        // 无 Key：auto + 国内 → 只有海外兜底
        assertEquals(listOf("openmeteo"), c.weatherProviderOrder())
        // 配好和风 → 和风在前，海外兜底在后
        assertEquals("", c.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        assertEquals(listOf("qweather", "openmeteo"), c.weatherProviderOrder())
        assertEquals("", c.setAmapKey("amapkey123456"))
        assertEquals(listOf("qweather", "amap", "openmeteo"), c.weatherProviderOrder())
        // 仅国内：只有国内源
        assertTrue(c.setSourcePref(SOURCE_PREF_DOMESTIC))
        assertEquals(listOf("qweather", "amap"), c.weatherProviderOrder())
        assertEquals(emptyList<String>(), c.fallbackProviderOrder(emptyList(), listOf("wikipedia")))
        assertEquals(emptyList<String>(), c.fallbackProviderOrder(emptyList(), listOf("frankfurter")))
        // 仅海外：只用海外源
        assertTrue(c.setSourcePref(SOURCE_PREF_OVERSEAS))
        assertEquals(listOf("openmeteo"), c.weatherProviderOrder())
        assertEquals(listOf("wikipedia"), c.fallbackProviderOrder(emptyList(), listOf("wikipedia")))
        // 自动 + 海外地区 → 海外优先，失败可回落已配置国内源
        assertTrue(c.setSourcePref(SOURCE_PREF_AUTO))
        val overseas = core(region = overseasRegion)
        assertTrue(overseas.acceptPrivacyAndEnable())
        assertEquals(listOf("openmeteo"), overseas.weatherProviderOrder())
        assertEquals("", overseas.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        assertEquals("", overseas.setAmapKey("amapkey123456"))
        assertTrue(overseas.isOverseasPreferred())
        assertEquals(listOf("openmeteo", "qweather", "amap"), overseas.weatherProviderOrder())
        assertEquals(listOf("wikipedia"), overseas.fallbackProviderOrder(emptyList(), listOf("wikipedia")))
        // 仅国内时未配置任何国内 Key → 无候选（明确提示，不境外回落）
        val domesticNoKeys = core()
        assertTrue(domesticNoKeys.acceptPrivacyAndEnable())
        assertTrue(domesticNoKeys.setSourcePref(SOURCE_PREF_DOMESTIC))
        assertTrue(domesticNoKeys.weatherProviderOrder().isEmpty())
    }

    // ------------------------------------------------------------------
    // 联网数据源：仅国内绝不发境外请求
    // ------------------------------------------------------------------

    @Test
    fun domesticOnlyWikiAndFxNeverHitNetwork() {
        val http = QueueToolHttp()
        val c = enabled(http, pref = SOURCE_PREF_DOMESTIC)
        val wiki = c.executeToolCall("wiki", "{\"query\":\"量子力学\"}")!!
        assertFalse(wiki.ok)
        assertEquals("no-domestic-provider", wiki.error)
        assertTrue(wiki.zh.contains("仅国内"))
        assertTrue(wiki.zh.contains("未发起境外请求"))
        assertTrue(wiki.ja.isNotEmpty())
        val fx = c.executeToolCall("fx", "{\"from\":\"USD\",\"to\":\"CNY\"}")!!
        assertFalse(fx.ok)
        assertEquals("no-domestic-provider", fx.error)
        assertTrue(fx.zh.contains("仅国内"))
        // 天气也没有国内 Key → 不请求任何境外源
        val weather = c.executeToolCall("weather", "{\"city\":\"北京\"}")!!
        assertFalse(weather.ok)
        assertEquals("no-provider", weather.error)
        assertTrue(weather.zh.contains("仅国内"))
        val promptCtx = c.prepareLlmContext("维基百科 量子力学")
        assertNotNull(promptCtx)
        assertFalse(promptCtx!!.result.ok)
        assertTrue("no HTTP request expected, got ${http.urls}", http.urls.isEmpty())
    }

    // ------------------------------------------------------------------
    // 和风天气（国内主源）
    // ------------------------------------------------------------------

    private val qweatherGeo = """{"code":"200","location":[{"name":"北京","lat":"39.90","lon":"116.40","adm1":"北京市","country":"中国"}]}"""
    private val qweatherCurrent = """{"code":"200","temperature":{"value":20.5},"feelsLike":{"value":19.0},"condition":{"text":"晴"},"humidity":0.4,"wind":{"scale":3},"metadata":{"attributions":["QWeather"]}}"""
    private val qweatherDaily = """{"code":"200","days":[{"forecastStartTime":"2026-12-24T00:00+08:00","temperatureMax":{"value":25},"temperatureMin":{"value":15},"daytime":{"condition":{"text":"晴"},"precipitation":{"probability":0.1,"amount":{"value":0.0}}},"nighttime":{"condition":{"text":"多云"},"precipitation":{"probability":0.2,"amount":{"value":1.5}}}},{"forecastStartTime":"2026-12-25T00:00+08:00","temperatureMax":{"value":18},"temperatureMin":{"value":10},"daytime":{"condition":{"text":"雨"},"precipitation":{"probability":0.5,"amount":{"value":5.0}}}}],"metadata":{"attributions":["QWeather"]}}"""

    @Test
    fun qweatherDomesticWeatherFormatsAnswerAndAttributes() {
        val http = QueueToolHttp(jsonOk(qweatherGeo), jsonOk(qweatherCurrent), jsonOk(qweatherDaily))
        val c = enabled(http, pref = SOURCE_PREF_DOMESTIC)
        assertEquals("", c.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        val r = c.executeToolCall("weather", "{\"city\":\"北京\"}")!!
        assertTrue(r.ok)
        assertEquals("domestic", r.sourceKind)
        assertEquals("qweather", r.providerId)
        assertEquals(3, http.urls.size)
        assertTrue(http.urls[0].startsWith("https://abcd.qweatherapi.com/geo/v2/city/lookup?location="))
        assertTrue(http.urls[0].contains("number=5"))
        assertTrue(http.urls[1].startsWith("https://abcd.qweatherapi.com/weather/v1/current/39.90/116.40?"))
        assertTrue(http.urls[2].startsWith("https://abcd.qweatherapi.com/weather/v1/daily/39.90/116.40?"))
        assertTrue(http.urls.none { it.contains("open-meteo") || it.contains("nominatim") })
        // Key 只在请求头，不在 URL
        assertTrue(http.urls.none { it.contains("1234567890abcdef") })
        assertEquals("1234567890abcdef", http.seenHeaders[0]["X-QW-Api-Key"])
        assertFalse(http.seenHeaders[0]["Authorization"] != null)
        assertTrue(r.zh.startsWith("北京（北京市，中国）现在 20.5°C、晴、湿度 40%、体感 19.0°C、风力 3 级；"))
        assertTrue(r.zh.contains("今天（12月24日） 15.0~25.0°C、降水 20%、晴转多云；明天（12月25日） 10.0~18.0°C、降水 50%、雨。"))
        assertTrue(r.zh.endsWith("（数据来源=国内：和风天气 QWeather · QWeather · QWeather）"))
        assertTrue(r.ja.contains("今の天気ははれ"))
        assertTrue(r.ja.contains("きょう") || r.ja.contains("今日は"))
        assertFalse(r.ja.contains("°"))
        assertFalse(Regex("[0-9]").containsMatchIn(r.ja))
        assertTrue(r.summary.contains("数据来源=国内；提供方=和风天气 QWeather"))
        assertTrue(r.summary.contains("当前：晴，气温 20.5°C"))
        assertTrue(r.source.startsWith("国内·"))
        // 注入消息里带来源
        val toolMsg = r.llmMessages.last()
        assertTrue(toolMsg.content.contains("来源: 国内·"))
        assertTrue(toolMsg.content.contains("和风天气 QWeather"))
    }

    @Test
    fun qweatherTomorrowFocusAndMissingCity() {
        val http = QueueToolHttp(jsonOk(qweatherGeo), jsonOk(qweatherCurrent), jsonOk(qweatherDaily))
        val c = enabled(http, pref = SOURCE_PREF_DOMESTIC)
        assertEquals("", c.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        // 没城市 → 提示设置我的城市，不发请求
        val noCity = c.executeToolCall("weather", "{}")!!
        assertFalse(noCity.ok)
        assertEquals("no-city", noCity.error)
        assertTrue(noCity.zh.contains("我的城市"))
        assertTrue(http.urls.isEmpty())
        // 设置我的城市后，模型省略 city 也能查
        assertEquals("", c.setCity("北京"))
        val r = c.executeToolCall("weather", "{}")!!
        assertTrue(r.ok)
        assertEquals(3, http.urls.size)
        // 明天聚焦（直接验证格式化逻辑用明天句子的自然语言 prompt 模式）
        val http2 = QueueToolHttp(jsonOk(qweatherGeo), jsonOk(qweatherCurrent), jsonOk(qweatherDaily))
        val c2 = enabled(http2, pref = SOURCE_PREF_DOMESTIC, city = "北京")
        assertEquals("", c2.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        val ctx = c2.prepareLlmContext("北京明天天气怎么样")!!
        assertEquals("weather", ctx.tool)
        assertTrue(ctx.result.ok)
        assertTrue(ctx.result.zh.contains("明天（12月25日）"))
        assertFalse(ctx.result.zh.contains("现在 "))
    }

    @Test
    fun qweatherConfigValidationAndErrors() {
        val http = QueueToolHttp()
        val c = enabled(http)
        // Host 只接受 *.qweatherapi.com，规范化 https:// 与尾部斜杠
        assertTrue(c.setQweatherConfig("https://evil.example.com", "1234567890abcdef").isNotEmpty())
        assertTrue(c.setQweatherConfig("abcd.qweatherapi.com.evil.com", "1234567890abcdef").isNotEmpty())
        assertTrue(c.setQweatherConfig("abcd.qweatherapi.com:443", "1234567890abcdef").isNotEmpty())
        assertTrue(c.setQweatherConfig("", "1234567890abcdef").isNotEmpty())
        assertTrue(c.setQweatherConfig("abcd.qweatherapi.com", "short").isNotEmpty())
        assertTrue(c.setQweatherConfig("abcd.qweatherapi.com", "bad key with space").isNotEmpty())
        assertEquals("abcd.qweatherapi.com", normalizeQWeatherHost(" https://ABCD.qweatherapi.com/ "))
        assertEquals("", c.setQweatherConfig("https://abcd.qweatherapi.com/", "1234567890abcdef"))
        assertEquals("abcd.qweatherapi.com", c.qweatherHost())
        assertTrue(c.qweatherConfigured())
        // 留空 Key = 沿用已保存 Key（只改 Host）
        assertEquals("", c.setQweatherConfig("other.qweatherapi.com", ""))
        assertTrue(c.qweatherConfigured())
        assertEquals("other.qweatherapi.com", c.qweatherHost())
        // 和风返回 401 → 回落（仅国内时无海外）→ 明确错误，不包含 Key/URL
        val http401 = QueueToolHttp(jsonOk(qweatherGeo), ToolHttpResult(false, 401, "", "HTTP 401"))
        val c401 = enabled(http401, pref = SOURCE_PREF_DOMESTIC)
        assertEquals("", c401.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        val r = c401.executeToolCall("weather", "{\"city\":\"北京\"}")!!
        assertFalse(r.ok)
        assertEquals("all-failed", r.error)
        assertTrue(r.zh.contains("和风天气 QWeather（Key 无效或无权限）"))
        assertTrue(r.zh.contains("仅国内"))
        assertFalse(r.zh.contains("1234567890abcdef"))
        assertFalse(r.zh.contains("abcd.qweatherapi.com"))
        assertTrue(r.ja.isNotEmpty())
    }

    // ------------------------------------------------------------------
    // 高德（国内备源）
    // ------------------------------------------------------------------

    @Test
    fun amapWeatherAsDomesticBackup() {
        val amapGeo = """{"status":"1","geocodes":[{"adcode":"110000","location":"116.407526,39.904030","city":"北京市","province":"北京市"}]}"""
        val amapBase = """{"status":"1","lives":[{"temperature":"21","weather":"晴","humidity":"40","winddirection":"北风","windpower":"≤3"}]}"""
        val amapAll = """{"status":"1","forecasts":[{"casts":[{"date":"2026-12-24","dayweather":"晴","nightweather":"多云","daytemp":"25","nighttemp":"14"}]}]}"""
        val http = QueueToolHttp(jsonOk(amapGeo), jsonOk(amapBase), jsonOk(amapAll))
        val c = enabled(http, pref = SOURCE_PREF_DOMESTIC)
        assertEquals("", c.setAmapKey("amapkey123456"))
        val r = c.executeToolCall("weather", "{\"city\":\"北京\"}")!!
        assertTrue(r.ok)
        assertEquals("amap", r.providerId)
        assertEquals("domestic", r.sourceKind)
        assertEquals(3, http.urls.size)
        assertTrue(http.urls[0].startsWith("https://restapi.amap.com/v3/geocode/geo?key="))
        assertTrue(http.urls[1].contains("extensions=base"))
        assertTrue(http.urls[2].contains("extensions=all"))
        assertTrue(http.urls.all { it.startsWith("https://restapi.amap.com/") })
        assertTrue(r.zh.startsWith("北京市现在 21.0°C、晴、湿度 40%、北风≤3；"))
        assertTrue(r.zh.contains("今天（12月24日） 14.0~25.0°C、晴转多云。"))
        assertTrue(r.zh.contains("数据来源=国内：高德地图"))
        assertTrue(r.summary.contains("提供方=高德地图"))
    }

    // ------------------------------------------------------------------
    // Open-Meteo（海外兜底）+ Nominatim 城市兜底
    // ------------------------------------------------------------------

    private val openMeteoGeo = """{"results":[{"name":"东京","latitude":35.6895,"longitude":139.6917,"country":"日本","admin1":"东京都","population":8336599}]}"""
    private val openMeteoForecast = """{"current":{"temperature_2m":12.3,"relative_humidity_2m":60,"apparent_temperature":10.0,"weather_code":2,"wind_speed_10m":8.5},"daily":{"time":["2026-12-24","2026-12-25"],"temperature_2m_max":[15.0,14.0],"temperature_2m_min":[8.0,7.0],"precipitation_probability_max":[20,30],"weather_code":[2,61]}}"""

    @Test
    fun autoDomesticWithoutKeysFallsBackToOpenMeteo() {
        val http = QueueToolHttp(jsonOk(openMeteoGeo), jsonOk(openMeteoForecast))
        val c = enabled(http, pref = SOURCE_PREF_AUTO, city = "东京")
        val ctx = c.prepareLlmContext("东京今天天气怎么样")!!
        assertEquals("weather", ctx.tool)
        val r = ctx.result
        assertTrue(r.ok)
        assertEquals("openmeteo", r.providerId)
        assertEquals("overseas", r.sourceKind)
        assertEquals(2, http.urls.size)
        assertTrue(http.urls[0].startsWith("https://geocoding-api.open-meteo.com/v1/search?name="))
        assertTrue(http.urls[0].contains("count=5"))
        assertTrue(http.urls[1].startsWith("https://api.open-meteo.com/v1/forecast?latitude=35.690&longitude=139.692"))
        assertTrue(http.urls[1].contains("current=temperature_2m"))
        assertTrue(http.urls[1].contains("forecast_days=3"))
        assertTrue(http.urls[1].contains("timezone=auto"))
        assertTrue(r.zh.startsWith("东京（东京都，日本）现在 12.3°C、多云、湿度 60%、体感 10.0°C、8.5 km/h；"))
        assertTrue(r.zh.contains("今天（12月24日） 8.0~15.0°C、降水 20%、多云；"))
        assertTrue(r.zh.contains("明天（12月25日） 7.0~14.0°C、降水 30%、雨。"))
        assertTrue(r.zh.endsWith("（数据来源=海外：Open-Meteo.com（CC BY 4.0））"))
        assertTrue(r.summary.contains("数据来源=海外；提供方=Open-Meteo；归因=Open-Meteo.com（CC BY 4.0）"))
        assertTrue(r.source.startsWith("海外·"))
        // 带可识别 UA
        assertEquals("LiveTTS/1.0 (Android; cloud)", http.seenHeaders[0]["User-Agent"])
    }

    @Test
    fun openMeteoGeocodeEmptyFallsBackToNominatimOnce() {
        val http = QueueToolHttp(
            jsonOk("""{"results":[]}"""),
            jsonOk("""[{"lat":"35.68","lon":"139.69"}]"""),
            jsonOk(openMeteoForecast),
            jsonOk(openMeteoForecast),
        )
        val c = enabled(http, city = "东京")
        val r = c.executeToolCall("weather", "{}")!!
        assertTrue(r.ok)
        assertEquals(3, http.urls.size)
        assertTrue(http.urls[0].startsWith("https://geocoding-api.open-meteo.com/"))
        assertTrue(http.urls[1].startsWith("https://nominatim.openstreetmap.org/search?q="))
        assertTrue(http.urls[1].contains("format=jsonv2"))
        assertTrue(http.urls[2].startsWith("https://api.open-meteo.com/v1/forecast?latitude=35.680&longitude=139.690"))
        assertEquals("LiveTTS/1.0 (Android; cloud)", http.seenHeaders[1]["User-Agent"])
        assertTrue(http.seenHeaders[1].containsKey("Accept-Language"))
        assertTrue(r.zh.contains("城市解析：© OpenStreetMap contributors（ODbL）") || r.zh.contains("OpenStreetMap contributors（ODbL）"))
        assertTrue(r.summary.contains("OpenStreetMap contributors（ODbL）"))
        // 地理缓存生效：第二次同城市不再请求 geocoding/nominatim（只再请求 forecast）
        val r2 = c.executeToolCall("weather", "{}")!!
        assertTrue(r2.ok)
        assertEquals(4, http.urls.size)
        assertTrue(http.urls[3].startsWith("https://api.open-meteo.com/v1/forecast?"))
    }

    @Test
    fun openMeteoFailureInDomesticOnlyNeverEscalatesToOverseas() {
        // 国内 Key 配好但失败：仅国内 → 不回落 Open-Meteo
        val http = QueueToolHttp(
            jsonOk(qweatherGeo),
            ToolHttpResult(false, 500, "", "HTTP 500"),
        )
        val c = enabled(http, pref = SOURCE_PREF_DOMESTIC)
        assertEquals("", c.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        val r = c.executeToolCall("weather", "{\"city\":\"北京\"}")!!
        assertFalse(r.ok)
        assertEquals(2, http.urls.size)
        assertTrue(http.urls.all { it.contains("qweatherapi.com") })
        assertTrue(r.zh.contains("仅国内"))
        assertTrue(r.zh.contains("和风天气 QWeather（服务返回 500）"))
    }

    // ------------------------------------------------------------------
    // Wikipedia / Frankfurter
    // ------------------------------------------------------------------

    @Test
    fun wikiUsesWikipediaRestAndMarksOverseasSource() {
        val wikiBody = """{"title":"量子力学","extract":"量子力学是物理学的一个分支。","content_urls":{"desktop":{"page":"https://zh.wikipedia.org/wiki/量子力学"}}}"""
        val http = QueueToolHttp(jsonOk(wikiBody))
        val c = enabled(http) // auto + 国内地区 → wiki 走海外并标注
        val r = c.executeToolCall("wiki", "{\"query\":\"量子力学\"}")!!
        assertTrue(r.ok)
        assertEquals("wikipedia", r.providerId)
        assertEquals("overseas", r.sourceKind)
        assertEquals(1, http.urls.size)
        assertTrue(http.urls[0].startsWith("https://zh.wikipedia.org/api/rest_v1/page/summary/"))
        assertTrue(http.urls[0].contains("redirect=true"))
        assertEquals("LiveTTS/1.0 (Android; cloud)", http.seenHeaders[0]["User-Agent"])
        assertTrue(r.zh.startsWith("维基百科：量子力学 —— 量子力学是物理学的一个分支。"))
        assertTrue(r.zh.contains("数据来源=海外：zh.wikipedia.org，CC BY-SA 4.0"))
        assertTrue(r.summary.contains("条目链接：https://zh.wikipedia.org/wiki/"))
        assertTrue(r.source.contains("海外·Wikipedia REST API"))
        // 旧字段 topic 兼容
        val httpJa = QueueToolHttp(jsonOk("""{"title":"東京タワー","extract":"東京タワーは日本の電波塔です。","content_urls":{"desktop":{"page":"https://ja.wikipedia.org/wiki/東京タワー"}}}"""))
        val cJa = enabled(httpJa)
        val rJa = cJa.executeToolCall("wiki", "{\"topic\":\"東京タワー\"}")!!
        assertTrue(rJa.ok)
        assertTrue(httpJa.urls[0].startsWith("https://ja.wikipedia.org/api/rest_v1/page/summary/"))
        // 英文词条
        val httpEn = QueueToolHttp(jsonOk("""{"title":"Quantum mechanics","extract":"Quantum mechanics is a theory."}"""))
        val cEn = enabled(httpEn)
        assertTrue(cEn.executeToolCall("wiki", "{\"query\":\"Quantum mechanics\"}")!!.ok)
        assertTrue(httpEn.urls[0].startsWith("https://en.wikipedia.org/api/rest_v1/page/summary/"))
        // 404 / 空摘要 / 坏 JSON
        val c404 = enabled(QueueToolHttp(ToolHttpResult(false, 404, "", "HTTP 404")))
        val r404 = c404.executeToolCall("wiki", "{\"query\":\"不存在\"}")!!
        assertFalse(r404.ok)
        assertEquals("not-found", r404.error)
        assertTrue(r404.zh.contains("没有找到"))
        val cEmpty = enabled(QueueToolHttp(jsonOk("""{"title":"X","extract":""}""")))
        assertEquals("empty-extract", cEmpty.executeToolCall("wiki", "{\"query\":\"X\"}")!!.error)
        val cBad = enabled(QueueToolHttp(jsonOk("{not-json")))
        assertEquals("bad-json", cBad.executeToolCall("wiki", "{\"query\":\"X\"}")!!.error)
        // 仅海外模式也走 Wikipedia
        val httpOverseas = QueueToolHttp(jsonOk(wikiBody))
        val cOverseas = enabled(httpOverseas, pref = SOURCE_PREF_OVERSEAS)
        assertTrue(cOverseas.executeToolCall("wiki", "{\"query\":\"量子力学\"}")!!.ok)
    }

    @Test
    fun fxUsesFrankfurterWithIsoCodesAndMarksSource() {
        val fxBody = """{"amount":1.0,"base":"USD","date":"2026-12-23","rates":{"CNY":7.1234}}"""
        val http = QueueToolHttp(jsonOk(fxBody))
        val c = enabled(http)
        val r = c.executeToolCall("fx", "{\"from\":\"usd\",\"to\":\"cny\"}")!!
        assertTrue(r.ok)
        assertEquals("frankfurter", r.providerId)
        assertEquals("overseas", r.sourceKind)
        assertEquals(1, http.urls.size)
        assertEquals("https://api.frankfurter.dev/v1/latest?base=USD&symbols=CNY", http.urls[0])
        assertEquals("1 美元 ≈ 7.1234 人民币（1 USD = 7.1234 CNY；汇率日期 2026-12-23；数据来源=海外：Frankfurter / 欧洲央行参考汇率）", r.zh)
        assertTrue(r.summary.contains("数据来源=海外"))
        assertTrue(r.summary.contains("非交易价"))
        assertTrue(r.source.contains("海外·Frankfurter"))
        assertFalse(r.ja.isEmpty())
        // amount 兼容参数：100 美元 → 712.34 人民币
        val http2 = QueueToolHttp(jsonOk(fxBody))
        val c2 = enabled(http2)
        val r2 = c2.executeToolCall("fx", "{\"from\":\"USD\",\"to\":\"CNY\",\"amount\":100}")!!
        assertTrue(r2.ok)
        assertTrue(r2.zh.startsWith("100 美元 ≈ 712.34 人民币"))
        // 中文货币名
        val http3 = QueueToolHttp(jsonOk("""{"date":"2026-12-23","rates":{"JPY":156.78}}"""))
        val c3 = enabled(http3)
        val r3 = c3.executeToolCall("fx", "{\"from\":\"人民币\",\"to\":\"日元\"}")!!
        assertTrue(r3.ok)
        assertEquals("https://api.frankfurter.dev/v1/latest?base=CNY&symbols=JPY", http3.urls[0])
        assertTrue(r3.zh.startsWith("1 人民币 ≈ 156.78 日元"))
        // 不支持的货币对
        val cUnsupported = enabled(QueueToolHttp(ToolHttpResult(false, 404, "", "HTTP 404")))
        val ru = cUnsupported.executeToolCall("fx", "{\"from\":\"USD\",\"to\":\"CNY\"}")!!
        assertFalse(ru.ok)
        assertEquals("unsupported-pair", ru.error)
        assertTrue(ru.zh.contains("暂不支持 USD → CNY"))
        // 仅海外模式
        val httpOverseas = QueueToolHttp(jsonOk(fxBody))
        val cOverseas = enabled(httpOverseas, pref = SOURCE_PREF_OVERSEAS)
        assertTrue(cOverseas.executeToolCall("fx", "{\"from\":\"USD\",\"to\":\"CNY\"}")!!.ok)
    }

    // ------------------------------------------------------------------
    // 配置持久化 / 隐私 / 日志
    // ------------------------------------------------------------------

    @Test
    fun configPersistsAndReloadsWithoutEnabledBypass() {
        val dir = tmp.newFolder("tools")
        val c1 = core(dir = dir)
        assertFalse(c1.enabled)
        assertTrue(c1.acceptPrivacyAndEnable())
        assertEquals("", c1.setCity("北京"))
        assertTrue(c1.setSourcePref(SOURCE_PREF_DOMESTIC))
        assertEquals("", c1.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef"))
        assertEquals("", c1.setAmapKey("amapkey123456"))
        assertTrue(c1.setToolEnabled("wiki", false))
        val file = File(dir, CLOUD_TOOLS_FILE_NAME)
        assertTrue(file.isFile)
        val text = file.readText()
        assertTrue(text.contains("\"city\":\"北京\""))
        assertTrue(text.contains("\"sourcePref\":\"domestic\""))
        assertTrue(text.contains("1234567890abcdef"))
        assertFalse(File(dir, CLOUD_TOOLS_FILE_NAME + ".tmp").exists())
        // 冷启（本地模式门控）→ 配置读回但 enabled=false（模式门控）
        val c2 = core(gate = { false }, dir = dir)
        val conf = c2.currentConfig()
        assertEquals("北京", conf.city)
        assertEquals(SOURCE_PREF_DOMESTIC, conf.sourcePref)
        assertEquals("abcd.qweatherapi.com", conf.qweatherHost)
        assertTrue(conf.enabled)
        assertTrue(conf.privacyAccepted)
        assertTrue(conf.disabled.contains("wiki"))
        assertFalse(c2.enabled)
        // 云端模式下则生效
        val c3 = core(dir = dir)
        assertTrue(c3.enabled)
        assertFalse(c3.isToolEnabled("wiki"))
        assertTrue(c3.isToolEnabled("time"))
        // 同意隐私前 enabled=true 的配置不会生效
        val file2 = File(dir, "bad.json")
        file2.writeText("""{"enabled":true,"privacyAccepted":false,"city":"北京","disabled":["nope","time","time"],"sourcePref":"weird","qweatherHost":"evil.com","qweatherKey":"short","amapKey":"bad key"}""")
        val parsed = CloudToolsConfig.parse(file2.readText())
        assertFalse(parsed.enabled)
        assertFalse(parsed.privacyAccepted)
        assertEquals("北京", parsed.city)
        assertEquals(listOf("time"), parsed.disabled)
        assertEquals(SOURCE_PREF_AUTO, parsed.sourcePref)
        assertEquals("", parsed.qweatherHost)
        assertEquals("", parsed.qweatherKey)
        assertEquals("", parsed.amapKey)
        // 坏 JSON → 默认（关闭）
        val corrupt = CloudToolsConfig.parse("{broken")
        assertEquals(CloudToolsConfig.default(), corrupt)
        assertFalse(corrupt.enabled)
        assertFalse(corrupt.privacyAccepted)
    }

    @Test
    fun setCityAndToolSwitchesValidate() {
        val c = core()
        assertTrue(c.acceptPrivacyAndEnable())
        assertEquals("", c.setCity("  东京  "))
        assertEquals("东京", c.myCity())
        assertTrue(c.setCity("北京/上海").isNotEmpty())
        assertEquals("东京", c.myCity())
        assertTrue(c.clearCity())
        assertEquals("", c.myCity())
        assertFalse(c.setToolEnabled("nope", true))
        assertTrue(c.setToolEnabled("fx", false))
        assertFalse(c.isToolEnabled("fx"))
        assertTrue(c.isToolConfigured("weather"))
        assertTrue(c.setToolEnabled("fx", true))
        assertTrue(c.isToolConfigured("fx"))
        assertFalse(c.setSourcePref("bogus"))
        assertEquals(SOURCE_PREF_AUTO, c.sourcePref())
        assertTrue(c.clearQweather())
        assertTrue(c.clearAmap())
        assertFalse(c.qweatherConfigured())
        assertFalse(c.amapConfigured())
    }

    @Test
    fun diagNeverLogsArgumentsOrResults() {
        val logs = ArrayList<String>()
        val http = QueueToolHttp()
        val store = CloudToolsConfigStore(File(tmp.root, "diag_tools.json"))
        val c = CloudToolsCore(
            store = store,
            gate = { true },
            http = http,
            diag = { logs.add(it) },
            nowMs = { 1_000_000L },
            nowZoned = { fixedNow },
            initialRegion = domesticRegion,
        )
        c.init()
        c.acceptPrivacyAndEnable()
        c.setCity("北京")
        c.setQweatherConfig("abcd.qweatherapi.com", "1234567890abcdef")
        c.setAmapKey("amapkey123456")
        c.init()
        c.executeToolCall("calc", "{\"expr\":\"(12+8)/4\"}")
        c.executeToolCall("weather", "{\"city\":\"北京\"}")
        val joined = logs.joinToString("\n")
        assertFalse(joined.contains("1234567890abcdef"))
        assertFalse(joined.contains("amapkey123456"))
        assertFalse(joined.contains("(12+8)/4"))
        assertFalse(joined.contains("北京"))
        assertTrue(logs.any { it.startsWith("cloudtools: tool=calc") && it.contains("ok=true") })
        assertTrue(logs.any { it.startsWith("cloudtools: init") })
        assertTrue(logs.none { it.contains("http") && it.contains("qweatherapi") })
    }

    @Test
    fun toolSpecsAndLabels() {
        assertEquals(listOf("weather", "time", "wiki", "fx", "calc", "unit"), CLOUD_TOOL_IDS)
        assertEquals(6, CLOUD_TOOL_SPECS.size)
        val byId = CLOUD_TOOL_SPECS.associateBy { it.id }
        assertTrue(byId["weather"]!!.network)
        assertTrue(byId["wiki"]!!.network)
        assertTrue(byId["fx"]!!.network)
        assertFalse(byId["time"]!!.network)
        assertFalse(byId["calc"]!!.network)
        assertFalse(byId["unit"]!!.network)
        assertEquals("仅国内", sourcePrefLabel(SOURCE_PREF_DOMESTIC))
        assertEquals("仅海外", sourcePrefLabel(SOURCE_PREF_OVERSEAS))
        assertTrue(sourcePrefLabel(SOURCE_PREF_AUTO).startsWith("自动"))
        // 日文数字假名（TTS 不含阿拉伯数字）
        assertEquals("ゼロ", jaKanaInt(0))
        assertEquals("せん", jaKanaInt(1000))
        assertEquals("さんぜん", jaKanaInt(3000))
        assertEquals("ひゃく", jaKanaInt(100))
        assertEquals("さんびゃく", jaKanaInt(300))
        assertEquals("ろっぴゃく", jaKanaInt(600))
        assertEquals("はっぴゃく", jaKanaInt(800))
        assertEquals("じゅう", jaKanaInt(10))
        assertEquals("きゅうせんきゅうひゃくきゅうじゅうきゅう", jaKanaInt(9999))
        assertEquals("きゅうせんきゅうひゃくきゅうじゅうきゅう", jaKanaInt(123456))
    }
}
