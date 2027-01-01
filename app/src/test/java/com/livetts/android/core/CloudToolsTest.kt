package com.livetts.android.core

import com.livetts.android.persona.ClockSnapshot
import com.livetts.android.persona.Intent
import com.livetts.android.persona.IntentRouter
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.BufferedReader
import java.io.File
import java.io.StringReader
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/**
 * DS-12 联网智能（对齐鸿蒙 CloudTools）专项测试。
 *
 * - 全部使用**假密钥**（`sk-test-DUMMY-*` / `qw-DUMMY-*` / `amap-DUMMY-*`）与**注入的假传输层**
 *   （[CloudTools.transport] 工具 HTTP、[CloudChat.transport] 云端 LLM）：**不触真实网络**。
 * - 设置持久化在 TemporaryFolder 的 `cloud_tools.json`；「重启」= reset + 新 init 读同一目录。
 * - [CloudChat]/[CloudTools] 都是进程级单例：@Before / @After 都重置，避免顺序污染。
 */
class CloudToolsTest {
    @get:Rule val tmp = TemporaryFolder()

    private lateinit var dir: File
    private lateinit var tools: FakeToolTransport
    private lateinit var llm: ScriptedLlmTransport

    private val keyA = "sk-test-DUMMY-cloud-0001"
    private val keyB = "sk-test-DUMMY-cloud-0002"
    private val qwKey = "qw-DUMMY-key-12345"
    private val amapKey = "amap-DUMMY-key-12345"

    // ------------------------------------------------------------------
    // 假传输层 / 监听器
    // ------------------------------------------------------------------

    private class FakeToolTransport : ToolTransport {
        val requests = Collections.synchronizedList(ArrayList<Pair<String, Map<String, String>>>())

        @Volatile var handler: (String, Map<String, String>) -> ToolHttpResponse = { _, _ -> ToolHttpResponse(false, 0, "", "network") }

        override fun get(url: String, headers: Map<String, String>, connectTimeoutMs: Int, readTimeoutMs: Int): ToolHttpResponse {
            requests.add(url to headers)
            return handler(url, headers)
        }

        fun urls(): List<String> = synchronized(requests) { requests.map { it.first } }

        fun headersOf(part: String): Map<String, String> = synchronized(requests) {
            requests.firstOrNull { it.first.contains(part) }?.second ?: emptyMap()
        }
    }

    private class ScriptedLlmTransport : CloudChat.Transport {
        val bodies = Collections.synchronizedList(ArrayList<String>())
        val sessions = Collections.synchronizedList(ArrayList<CloudChat.Session>())

        @Volatile var script: (Int, CloudChat.StreamRequest) -> String = { _, _ -> "答え|||答案" }

        override fun stream(request: CloudChat.StreamRequest): String {
            val index: Int
            synchronized(bodies) {
                index = bodies.size
                bodies.add(String(request.body, Charsets.UTF_8))
                sessions.add(request.session)
            }
            return script(index, request)
        }

        override fun probe(request: CloudChat.ProbeRequest): CloudChat.ProbeResponse =
            CloudChat.ProbeResponse(200, "application/json", """{"choices":[{"message":{"content":"OK"}}]}""")
    }

    private class RecordingListener : LlmSession.GenerateListener {
        val partials = Collections.synchronizedList(ArrayList<String>())
        val done = CountDownLatch(1)
        val doneCount = AtomicInteger(0)

        @Volatile var result: LlmSession.GenerateResult? = null

        override fun onPartial(text: String) {
            partials.add(text)
        }

        override fun onDone(result: LlmSession.GenerateResult) {
            this.result = result
            doneCount.incrementAndGet()
            done.countDown()
        }
    }

    // ------------------------------------------------------------------
    // 夹具
    // ------------------------------------------------------------------

    @Before fun setUp() {
        CloudChat.resetStateForTests()
        CloudTools.resetForTests()
        dir = tmp.newFolder("no_backup_files")
        tools = FakeToolTransport()
        llm = ScriptedLlmTransport()
        CloudTools.transport = tools
        CloudTools.init(dir)
        CloudChat.transport = llm
        CloudChat.useOnce("https://api.example.test/v1", "model-a", keyA)
    }

    @After fun tearDown() {
        CloudChat.resetStateForTests()
        CloudTools.resetForTests()
    }

    private fun enableTools(mode: String = CloudTools.TOOL_MODE_AUTO) {
        assertTrue("同意隐私并开启应写盘成功", CloudTools.acceptPrivacyAndEnable())
        assertTrue("设置工具模式应写盘成功", CloudTools.setToolMode(mode))
        assertTrue(CloudTools.isEnabled())
    }

    private fun awaitLatch(latch: CountDownLatch, label: String) {
        assertTrue("等待超时：$label", latch.await(5, TimeUnit.SECONDS))
    }

    private fun awaitIdle() {
        val deadline = System.currentTimeMillis() + 5000
        while (CloudChat.generating && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertFalse("云端请求应在限定时间内结束（不得卡死工作线程）", CloudChat.generating)
    }

    private fun runGenerate(system: String = "系统", user: String = "你好"): RecordingListener {
        val l = RecordingListener()
        assertTrue("generate 应被受理", CloudChat.generate(system, user, l))
        awaitLatch(l.done, "generate")
        awaitIdle()
        return l
    }

    private fun messagesOf(body: String): JSONArray = JSONObject(body).getJSONArray("messages")

    private fun toolNames(body: String): List<String> {
        val o = JSONObject(body)
        if (!o.has("tools")) return emptyList()
        val arr = o.getJSONArray("tools")
        return (0 until arr.length()).map { arr.getJSONObject(it).getJSONObject("function").getString("name") }
    }

    private fun call(name: String, args: String, index: Int = 0, id: String? = "call_$index"): CloudChat.ToolCallDelta =
        CloudChat.ToolCallDelta(index, id, name, args)

    private val forecastJson = """
        {"current":{"temperature_2m":12.3,"apparent_temperature":11.0,"relative_humidity_2m":60,"weather_code":1,"wind_speed_10m":5.4},
         "daily":{"time":["2026-12-14","2026-12-15","2026-12-16"],
           "temperature_2m_max":[15.2,16.0,14.1],"temperature_2m_min":[6.1,7.0,5.5],
           "precipitation_probability_max":[10,20,30],"weather_code":[1,61,0]}}
    """.trimIndent()

    private val geocodeJson = """
        {"results":[{"name":"东京","latitude":35.6895,"longitude":139.6917,"country":"日本","admin1":"东京都","population":13900000}]}
    """.trimIndent()

    private fun openMeteoHandler(
        geocode: String = geocodeJson,
        forecast: String = forecastJson,
    ): (String, Map<String, String>) -> ToolHttpResponse = { url, _ ->
        when {
            url.contains("geocoding-api.open-meteo.com") -> ToolHttpResponse(true, 200, geocode, "")
            url.contains("api.open-meteo.com/v1/forecast") -> ToolHttpResponse(true, 200, forecast, "")
            else -> ToolHttpResponse(false, 0, "", "network")
        }
    }

    // ==================================================================
    // A. 规格 / 分类
    // ==================================================================

    @Test fun toolSpecsCoverSixToolsWithNetworkFlagsAndAllowedHosts() {
        val specs = CloudTools.toolSpecs()
        assertEquals(listOf("weather", "time", "wiki", "fx", "calc", "unit"), specs.map { it.id })
        assertEquals(listOf(true, false, true, true, false, false), specs.map { it.network })
        assertTrue(specs.all { it.label.isNotBlank() && it.desc.isNotBlank() && it.provider.isNotBlank() && it.sends.isNotBlank() })
        assertEquals(
            setOf(
                "restapi.amap.com", "qweatherapi.com", "api.open-meteo.com", "geocoding-api.open-meteo.com",
                "nominatim.openstreetmap.org", "wikipedia.org", "api.frankfurter.dev",
            ),
            CloudTools.ALLOWED_HOSTS.toSet(),
        )
        assertTrue(CloudTools.PRIVACY_MESSAGE.contains("国内"))
        assertTrue(CloudTools.PRIVACY_MESSAGE.contains("境外"))
        assertTrue(CloudTools.PRIVACY_MESSAGE.contains("不写日志"))
        assertEquals(40, CloudTools.CITY_MAX_LEN)
        assertEquals(2, CloudTools.CONF_VERSION)
        assertEquals(1, CloudTools.CONSENT_VERSION)
    }

    @Test fun classifyRoutesInPriorityOrder() {
        assertEquals("weather", CloudTools.classify("今天北京天气怎么样"))
        assertEquals("time", CloudTools.classify("现在几点"))
        assertEquals("fx", CloudTools.classify("100 美元等于多少人民币"))
        assertEquals("unit", CloudTools.classify("100 公里等于多少英里"))
        assertEquals("calc", CloudTools.classify("计算 (12+8)/4"))
        assertEquals("wiki", CloudTools.classify("介绍一下 量子力学"))
        assertEquals("", CloudTools.classify("你好呀"))
        assertEquals("", CloudTools.classify("   "))
        // 优先级：一句话同时含多种线索时按 天气 → 时间 → 汇率 → 单位 → 算式 → 百科
        assertEquals("weather", CloudTools.classify("天气 几点 100 美元 100 公里 1+1"))
        assertEquals("time", CloudTools.classify("几点 100 美元等于多少人民币"))
        assertEquals("fx", CloudTools.classify("100 美元等于多少人民币 100 公里等于多少英里"))
        assertEquals("unit", CloudTools.classify("100 公里等于多少英里 1+1"))
        assertEquals("calc", CloudTools.classify("1+1"))
        // 非纯算式（含其他文字）不会命中 calc，按优先级继续落到百科
        assertEquals("wiki", CloudTools.classify("1+1 介绍一下 量子力学"))
    }

    // ==================================================================
    // B. 纯逻辑：calc / unit / fx / time / city / wiki topic
    // ==================================================================

    @Test fun calcEvaluatesArithmeticWithPrecedencePercentParensAndErrors() {
        assertEquals(7.0, CloudTools.evalExpression("1+2*3"), 1e-9)
        assertEquals(9.0, CloudTools.evalExpression("(1+2)*3"), 1e-9)
        assertEquals(5.0, CloudTools.evalExpression("10%*50"), 1e-9)
        assertEquals(-5.0, CloudTools.evalExpression("-(2+3)"), 1e-9)
        assertEquals(0.3, CloudTools.evalExpression("0.1+0.2"), 1e-9)
        assertEquals(0.5, CloudTools.evalExpression("1/2"), 1e-9)
        assertTrue(CloudTools.evalExpression("1/0").isNaN())
        assertTrue(CloudTools.evalExpression("1+").isNaN())
        assertTrue(CloudTools.evalExpression("2..3").isNaN())
        assertTrue(CloudTools.evalExpression("abc").isNaN())
        assertTrue(CloudTools.evalExpression("((1+2)").isNaN())
        assertTrue(CloudTools.evalExpression("").isNaN())
        assertEquals("(12+8)/4", CloudTools.extractCalcExpr("计算 (12+8)/4"))
        assertEquals("1+2", CloudTools.extractCalcExpr("1+2 等于多少？"))
        assertNull("没有提示词且不是整句算式时不误伤", CloudTools.extractCalcExpr("我买了3-5个苹果"))
        assertNull(CloudTools.extractCalcExpr("你好"))
    }

    @Test fun calcRunFormatsRoundedResultAndRejectsBadExpressions() {
        val ok = CloudTools.execute(CloudTools.TOOL_CALC, "计算 (12+8)/4")
        assertTrue(ok.ok)
        assertEquals("(12+8)/4 = 5", ok.zh)
        assertEquals("本机计算", ok.source)
        assertEquals("local", ok.sourceKind)
        assertEquals("calc", ok.providerId)
        assertEquals("", ok.error)
        assertEquals(ToolErrorKind.NONE, ok.errorKind)
        assertTrue(ok.summary.contains("算式计算：(12+8)/4 = 5（本机计算）"))
        assertEquals(2, ok.llmMessages.size)
        assertEquals("system", ok.llmMessages[0].role)
        assertEquals("cloud_tools", ok.llmMessages[0].name)
        assertEquals("tool", ok.llmMessages[1].role)
        assertEquals("calc", ok.llmMessages[1].name)

        val div0 = CloudTools.execute(CloudTools.TOOL_CALC, "计算 1/0")
        assertFalse(div0.ok)
        assertEquals("bad-expr", div0.error)
        assertEquals(ToolErrorKind.BAD_EXPR, div0.errorKind)
        assertTrue(div0.zh.contains("算不出来"))
        assertEquals("工具查询失败: bad-expr", div0.llmMessages[1].content.lines().first())

        val noExpr = CloudTools.execute(CloudTools.TOOL_CALC, "你好")
        assertFalse(noExpr.ok)
        assertEquals("no-expr", noExpr.error)
        assertTrue(noExpr.zh.contains("算式"))
    }

    @Test fun unitConvertsLengthWeightVolumeSpeedAndTemperature() {
        val km = CloudTools.execute(CloudTools.TOOL_UNIT, "100 公里等于多少英里")
        assertTrue(km.ok)
        assertEquals("100 公里 = 62.1371 英里（本机换算）", km.zh)
        assertEquals("unit", km.providerId)
        assertEquals("本机计算", km.source)

        assertEquals("1 公斤 = 2 斤（本机换算）", CloudTools.execute(CloudTools.TOOL_UNIT, "1 公斤等于多少斤").zh)
        assertEquals("100 华氏度 = 37.7778 摄氏度（本机换算）", CloudTools.execute(CloudTools.TOOL_UNIT, "100 华氏度等于多少摄氏度").zh)
        assertEquals("0 摄氏度 = 32 华氏度（本机换算）", CloudTools.execute(CloudTools.TOOL_UNIT, "0 摄氏度等于多少华氏度").zh)
        assertEquals("1 加仑 = 3.7854 升（本机换算）", CloudTools.execute(CloudTools.TOOL_UNIT, "1 加仑等于多少升").zh)
        assertEquals("10 米每秒 = 36 公里每小时（本机换算）", CloudTools.execute(CloudTools.TOOL_UNIT, "10 米每秒等于多少公里每小时").zh)
        assertEquals("2 英里 = 3.2187 公里（本机换算）", CloudTools.execute(CloudTools.TOOL_UNIT, "2 英里换算成公里").zh)
    }

    @Test fun unitRejectsKindMismatchAndUnparseableInput() {
        val mismatch = CloudTools.execute(CloudTools.TOOL_UNIT, "100 公里等于多少公斤")
        assertFalse(mismatch.ok)
        assertEquals("kind-mismatch", mismatch.error)
        assertEquals(ToolErrorKind.KIND_MISMATCH, mismatch.errorKind)
        assertTrue(mismatch.zh.contains("单位类型不同"))
        val noUnit = CloudTools.execute(CloudTools.TOOL_UNIT, "你好")
        assertFalse(noUnit.ok)
        assertEquals("no-unit", noUnit.error)
        assertTrue(noUnit.zh.contains("单位"))
    }

    @Test fun fxParsesAmountCurrenciesAndRejectsSameCurrency() {
        val a = CloudTools.parseFx("100 美元等于多少人民币")
        assertNotNull(a)
        assertEquals(100.0, a!!.amount, 1e-9)
        assertEquals("USD", a.from)
        assertEquals("CNY", a.to)
        val b = CloudTools.parseFx("美元换日元")
        assertEquals(1.0, b!!.amount, 1e-9)
        assertEquals("USD", b.from)
        assertEquals("JPY", b.to)
        val c = CloudTools.parseFx("100 usd to cny")
        assertEquals(100.0, c!!.amount, 1e-9)
        assertEquals("USD", c.from)
        assertEquals("CNY", c.to)
        assertNull("没有兑换触发词不命中", CloudTools.parseFx("100 美元"))
        assertNull("同币种不换算", CloudTools.parseFx("100 美元等于多少美元"))
        assertNull(CloudTools.parseFx("你好"))
    }

    @Test fun timeFormatsLocalClockInZhJaSummaryWithUtcOffset() {
        CloudTools.timeProvider = { ZonedDateTime.of(2026, 12, 14, 9, 5, 0, 0, ZoneId.of("Asia/Shanghai")) }
        val r = CloudTools.execute(CloudTools.TOOL_TIME, "现在几点")
        assertTrue(r.ok)
        assertEquals("现在是 2026年12月14日 周一 09:05（UTC+08:00，设备本地时区）。", r.zh)
        assertEquals("今は午前のくじごふんよ。今日はじゅうにがつじゅうよんにち、月曜日。", r.ja)
        assertEquals("设备本地时间：2026-12-14 09:05 周一，时区 UTC+08:00（设备本地时区）", r.summary)
        assertEquals("本机时钟", r.source)
        assertEquals("local", r.sourceKind)
        assertEquals("clock", r.providerId)
        assertFalse("日语台词不得含阿拉伯数字（G2P 会吞）", Regex("[0-9]").containsMatchIn(r.ja))

        CloudTools.timeProvider = { ZonedDateTime.of(2026, 1, 5, 0, 0, 0, 0, ZoneId.of("Asia/Tokyo")) }
        val midnight = CloudTools.execute(CloudTools.TOOL_TIME, "现在几点")
        assertEquals("现在是 2026年1月5日 周一 00:00（UTC+09:00，设备本地时区）。", midnight.zh)
        assertEquals("今は深夜のれいじよ。今日はいちがついつか、月曜日。", midnight.ja)
        assertTrue(midnight.summary.contains("2026-01-05 00:00 周一，时区 UTC+09:00"))
    }

    @Test fun extractWeatherCityHeuristicsAndCityValidation() {
        assertEquals("北京", CloudTools.extractWeatherCity("北京今天天气怎么样"))
        assertEquals("东京", CloudTools.extractWeatherCity("帮我查一下东京的天气"))
        assertEquals("", CloudTools.extractWeatherCity("今天天气怎么样"))
        assertEquals("", CloudTools.extractWeatherCity("明天会下雨吗"))
        assertEquals("", CloudTools.validateCity("北京"))
        assertEquals("", CloudTools.validateCity("New York"))
        assertEquals("", CloudTools.validateCity("東京"))
        assertTrue(CloudTools.validateCity("").contains("请填写城市名"))
        assertTrue(CloudTools.validateCity("a".repeat(41)).contains("最多"))
        assertTrue(CloudTools.validateCity("北京\n上海").isNotEmpty())
        assertTrue(CloudTools.validateCity("北京<script>").isNotEmpty())
        assertTrue(CloudTools.validateCity("北京?x=1").isNotEmpty())
    }

    // ==================================================================
    // C. 天气（fake transport）
    // ==================================================================

    @Test fun weatherOpenMeteoSuccessFormatsOverseasSourceAndForecast() {
        enableTools()
        tools.handler = openMeteoHandler()
        val r = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "东京")
        assertTrue(r.ok)
        assertEquals("overseas", r.sourceKind)
        assertEquals("openmeteo", r.providerId)
        assertTrue(r.source.startsWith("海外·"))
        assertTrue(r.zh.startsWith("东京（东京都，日本）现在 12.3°C、大部晴朗、湿度 60%、体感 11.0°C、5.4 km/h；"))
        assertTrue(r.zh.contains("今天（12月14日） 6.1~15.2°C、降水 10%、大部晴朗；"))
        assertTrue(r.zh.contains("明天（12月15日） 7.0~16.0°C、降水 20%、雨；"))
        assertTrue(r.zh.contains("后天（12月16日） 5.5~14.1°C、降水 30%、晴。"))
        assertTrue(r.zh.endsWith("（数据来源=海外：Open-Meteo.com（CC BY 4.0））"))
        assertTrue(r.ja.startsWith("今の天気はおおむねはれ、じゅうに度よ。"))
        assertTrue(r.ja.contains("降水確率はじゅうパーセント"))
        assertFalse("天气日语台词不得含阿拉伯数字", Regex("[0-9]").containsMatchIn(r.ja))
        assertTrue(r.summary.contains("数据来源=海外；提供方=Open-Meteo；归因=Open-Meteo.com（CC BY 4.0）"))
        assertTrue(r.summary.contains("城市：东京（东京都，日本）（经纬度 35.690, 139.692；城市解析：Open-Meteo）"))
        assertTrue(r.summary.contains("今天（2026-12-14）：大部晴朗，最低 6.1°C，最高 15.2°C，降水概率 10%"))
        // 只访问白名单域名
        assertEquals(2, tools.urls().size)
        assertTrue(tools.urls().all { it.startsWith("https://geocoding-api.open-meteo.com/") || it.startsWith("https://api.open-meteo.com/") })

        // 明天偏移：取 days[1]
        val tomorrow = CloudTools.execute(CloudTools.TOOL_WEATHER, "明天天气怎么样", "东京")
        assertTrue(tomorrow.zh.contains("东京（东京都，日本） 明天（12月15日）：雨，7.0~16.0°C，降水概率 20%。"))
        assertTrue("actual=" + tomorrow.ja, tomorrow.ja.startsWith("明日の天気はあめ、最低なな度、最高じゅうろく度、降水確率はにじゅうパーセントよ。"))
    }

    @Test fun weatherQWeatherConfiguredUsesDomesticHostAndKeyHeader() {
        enableTools()
        assertEquals("", CloudTools.setQweatherConfig("myhost.qweatherapi.com", qwKey))
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        tools.handler = { url, _ ->
            when {
                url.contains("/geo/v2/city/lookup") -> ToolHttpResponse(
                    true, 200,
                    """{"code":"200","location":[{"name":"北京","adm1":"北京市","country":"中国","lat":"39.9042","lon":"116.4074"}]}""", "",
                )
                url.contains("/weather/v1/current/") -> ToolHttpResponse(
                    true, 200,
                    """{"code":"200","temperature":{"value":5.2,"unit":"°C"},"feelsLike":{"value":3.0},"condition":{"text":"晴"},"humidity":0.35,"wind":{"scale":3}}""", "",
                )
                url.contains("/weather/v1/daily/") -> ToolHttpResponse(
                    true, 200,
                    """{"code":"200","days":[
                        {"forecastStartTime":"2026-12-14T00:00+08:00","temperatureMax":{"value":8.0},"temperatureMin":{"value":-2.0},
                         "daytime":{"condition":{"text":"晴"},"precipitation":{"probability":0.1,"amount":{"value":0.0}}},
                         "nighttime":{"condition":{"text":"多云"},"precipitation":{"probability":0.2,"amount":{"value":0.5}}}},
                        {"forecastStartTime":"2026-12-15T00:00+08:00","temperatureMax":{"value":7.0},"temperatureMin":{"value":-1.0},
                         "daytime":{"condition":{"text":"阴"},"precipitation":{"probability":0.3,"amount":{"value":0.0}}}},
                        {"forecastStartTime":"2026-12-16T00:00+08:00","temperatureMax":{"value":6.0},"temperatureMin":{"value":-3.0},
                         "daytime":{"condition":{"text":"雪"}}}
                    ]}""", "",
                )
                else -> ToolHttpResponse(false, 0, "", "network")
            }
        }
        val r = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "北京")
        assertTrue(r.ok)
        assertEquals("domestic", r.sourceKind)
        assertEquals("qweather", r.providerId)
        assertEquals("国内·和风天气 QWeather", r.source)
        assertTrue(r.zh.startsWith("北京（北京市，中国）现在 5.2°C、晴、湿度 35%、体感 3.0°C、风力 3 级；"))
        assertTrue(r.zh.contains("今天（12月14日） -2.0~8.0°C、降水 20%、晴转多云；"))
        assertTrue(r.zh.contains("明天（12月15日） -1.0~7.0°C、降水 30%、阴；"))
        assertTrue(r.zh.contains("后天（12月16日） -3.0~6.0°C、雪。"))
        assertTrue(r.zh.endsWith("（数据来源=国内：和风天气 QWeather）"))
        assertTrue(r.summary.contains("降水量 0.5 mm"))
        assertTrue(tools.urls().all { it.startsWith("https://myhost.qweatherapi.com/") })
        assertEquals(qwKey, tools.headersOf("/geo/v2/city/lookup")["X-QW-Api-Key"])
        assertFalse("结果文案不得含 Key", r.zh.contains(qwKey) || r.summary.contains(qwKey) || r.error.contains(qwKey))
    }

    @Test fun weatherAmapConfiguredUsesRestapiAmapAndParsesCasts() {
        enableTools()
        assertEquals("", CloudTools.setAmapKey(amapKey))
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        tools.handler = { url, _ ->
            when {
                url.contains("/v3/geocode/geo") -> ToolHttpResponse(
                    true, 200,
                    """{"status":"1","geocodes":[{"adcode":"110000","location":"116.4074,39.9042","city":"北京市","province":"北京市"}]}""", "",
                )
                url.contains("extensions=base") -> ToolHttpResponse(
                    true, 200,
                    """{"status":"1","lives":[{"temperature":"5","weather":"晴","humidity":"35","winddirection":"北风","windpower":"3"}]}""", "",
                )
                url.contains("extensions=all") -> ToolHttpResponse(
                    true, 200,
                    """{"status":"1","forecasts":[{"casts":[
                        {"date":"2026-12-14","daytemp":"8","nighttemp":"-2","dayweather":"晴","nightweather":"多云"},
                        {"date":"2026-12-15","daytemp":"7","nighttemp":"-1","dayweather":"阴","nightweather":"阴"},
                        {"date":"2026-12-16","daytemp":"6","nighttemp":"-3","dayweather":"雪","nightweather":"多云"}
                    ]}]}""", "",
                )
                else -> ToolHttpResponse(false, 0, "", "network")
            }
        }
        val r = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "北京")
        assertTrue(r.ok)
        assertEquals("domestic", r.sourceKind)
        assertEquals("amap", r.providerId)
        assertEquals("国内·高德地图", r.source)
        assertTrue(r.zh.startsWith("北京市现在 5.0°C、晴、湿度 35%、北风3；"))
        assertTrue(r.zh.contains("今天（12月14日） -2.0~8.0°C、晴转多云；"))
        assertTrue(r.zh.contains("明天（12月15日） -1.0~7.0°C、阴；"))
        assertTrue(r.zh.contains("后天（12月16日） -3.0~6.0°C、雪转多云。"))
        assertTrue(r.zh.endsWith("（数据来源=国内：高德地图）"))
        assertTrue(tools.urls().all { it.startsWith("https://restapi.amap.com/") })
        assertTrue(tools.urls().first { it.contains("/v3/geocode/geo") }.contains("address="))
        assertFalse("结果文案不得含 Key", r.zh.contains(amapKey) || r.summary.contains(amapKey) || r.error.contains(amapKey))
    }

    @Test fun weatherDomesticPrefWithoutKeysNeverRequestsOverseas() {
        enableTools()
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        val r = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "北京")
        assertFalse(r.ok)
        assertEquals("no-provider", r.error)
        assertEquals(ToolErrorKind.NO_PROVIDER, r.errorKind)
        assertTrue(r.zh.contains("仅国内"))
        assertTrue(r.zh.contains("未发起网络请求"))
        assertEquals("仅国内模式未配置国内源 Key 时不得发任何请求", 0, tools.urls().size)
    }

    @Test fun weatherCityLookupFailureTimeoutAndNoCityGiveClearErrors() {
        enableTools()
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_OVERSEAS))
        tools.handler = { _, _ -> ToolHttpResponse(false, 0, "", "network") }
        val failed = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "东京")
        assertFalse(failed.ok)
        assertEquals("all-failed", failed.error)
        assertEquals(ToolErrorKind.NO_DATA, failed.errorKind)
        assertTrue(failed.zh.contains("天气查询失败"))
        assertTrue(failed.zh.contains("找不到城市或城市解析失败"))
        assertTrue(failed.zh.contains("当前为「仅海外」数据源"))
        // 海外兜底：geocoding + Nominatim 都试过，全部白名单域名
        assertEquals(2, tools.urls().size)
        assertTrue(tools.urls().any { it.startsWith("https://geocoding-api.open-meteo.com/") })
        assertTrue(tools.urls().any { it.startsWith("https://nominatim.openstreetmap.org/") })

        // 城市解析成功、预报阶段超时：错误文案要体现「请求超时」
        tools.handler = { url, _ ->
            when {
                url.contains("geocoding-api.open-meteo.com") -> ToolHttpResponse(true, 200, geocodeJson, "")
                else -> ToolHttpResponse(false, 0, "", "timeout")
            }
        }
        val timeout = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "东京")
        assertFalse(timeout.ok)
        assertEquals("all-failed", timeout.error)
        assertTrue(timeout.zh.contains("请求超时"))

        val noCity = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样")
        assertFalse(noCity.ok)
        assertEquals("no-city", noCity.error)
        assertEquals(ToolErrorKind.BAD_ARGS, noCity.errorKind)
        assertTrue(noCity.zh.contains("我的城市"))
    }

    // ==================================================================
    // D. Wiki / FX（fake transport）
    // ==================================================================

    @Test fun wikiSuccessUsesLanguageSubdomainAndTruncatesExcerpt() {
        enableTools()
        val longText = "量".repeat(300)
        tools.handler = { url, _ ->
            if (url.startsWith("https://zh.wikipedia.org/api/rest_v1/page/summary/")) {
                ToolHttpResponse(
                    true, 200,
                    JSONObject().put("title", "量子力学").put("extract", longText)
                        .put("content_urls", JSONObject().put("desktop", JSONObject().put("page", "https://zh.wikipedia.org/wiki/量子力学")))
                        .toString(), "",
                )
            } else if (url.startsWith("https://ja.wikipedia.org/api/rest_v1/page/summary/")) {
                ToolHttpResponse(true, 200, """{"title":"アニメ","extract":"アニメは映像作品。"}""", "")
            } else {
                ToolHttpResponse(false, 404, "", "HTTP 404")
            }
        }
        val r = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 量子力学")
        assertTrue(r.ok)
        assertEquals("overseas", r.sourceKind)
        assertEquals("wikipedia", r.providerId)
        assertTrue(r.source.contains("Wikipedia REST API（zh.wikipedia.org）"))
        assertTrue(r.zh.startsWith("维基百科：量子力学 —— "))
        assertTrue(r.zh.contains("…（数据来源=海外：zh.wikipedia.org，CC BY-SA 4.0）"))
        assertTrue(r.summary.contains("条目链接：https://zh.wikipedia.org/wiki/量子力学"))
        assertTrue(r.summary.contains("摘要：" + longText))
        assertEquals("https://zh.wikipedia.org/api/rest_v1/page/summary/%E9%87%8F%E5%AD%90%E5%8A%9B%E5%AD%A6?redirect=true", tools.urls()[0])

        val ja = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 アニメ")
        assertTrue(ja.ok)
        assertTrue(tools.urls()[1].startsWith("https://ja.wikipedia.org/api/rest_v1/page/summary/"))
        assertTrue(ja.zh.contains("数据来源=海外：ja.wikipedia.org"))
    }

    @Test fun wikiNotFoundEmptyExtractBadJsonAndDomesticBlocked() {
        enableTools()
        tools.handler = { _, _ -> ToolHttpResponse(false, 404, "", "HTTP 404") }
        val notFound = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 不存在的条目")
        assertFalse(notFound.ok)
        assertEquals("not-found", notFound.error)
        assertEquals(ToolErrorKind.NOT_FOUND, notFound.errorKind)
        assertTrue(notFound.zh.contains("没有找到「不存在的条目」的条目"))

        tools.handler = { _, _ -> ToolHttpResponse(true, 200, """{"title":"X","extract":""}""", "") }
        val empty = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 空条目")
        assertFalse(empty.ok)
        assertEquals("empty-extract", empty.error)

        tools.handler = { _, _ -> ToolHttpResponse(true, 200, "not json", "") }
        val bad = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 坏数据")
        assertFalse(bad.ok)
        assertEquals("bad-json", bad.error)
        assertEquals(ToolErrorKind.BAD_JSON, bad.errorKind)

        val before = tools.urls().size
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        val blocked = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 量子力学")
        assertFalse(blocked.ok)
        assertEquals("no-domestic-provider", blocked.error)
        assertEquals(ToolErrorKind.NO_PROVIDER, blocked.errorKind)
        assertTrue(blocked.zh.contains("仅国内"))
        assertTrue(blocked.zh.contains("未发起境外请求"))
        assertEquals("仅国内模式不得为 wiki 发请求", before, tools.urls().size)
    }

    @Test fun fxSuccessFormatsRateAndNeverSendsAmount() {
        enableTools()
        tools.handler = { url, _ ->
            when {
                url.contains("base=USD&symbols=CNY") -> ToolHttpResponse(
                    true, 200, """{"amount":1.0,"base":"USD","date":"2026-12-12","rates":{"CNY":7.1234}}""", "",
                )
                url.contains("base=USD&symbols=JPY") -> ToolHttpResponse(
                    true, 200, """{"amount":1.0,"base":"USD","date":"2026-12-12","rates":{"JPY":150.25}}""", "",
                )
                else -> ToolHttpResponse(false, 0, "", "network")
            }
        }
        val r = CloudTools.execute(CloudTools.TOOL_FX, "100 美元等于多少人民币")
        assertTrue(r.ok)
        assertEquals("overseas", r.sourceKind)
        assertEquals("frankfurter", r.providerId)
        assertEquals(
            "100 美元 ≈ 712.34 人民币（1 USD = 7.1234 CNY；汇率日期 2026-12-12；数据来源=海外：Frankfurter / 欧洲央行参考汇率）",
            r.zh,
        )
        assertTrue(r.summary.contains("货币兑换：100 USD = 712.34 CNY；汇率 1 USD = 7.1234 CNY；日期=2026-12-12"))
        assertEquals("https://api.frankfurter.dev/v1/latest?base=USD&symbols=CNY", tools.urls()[0])
        assertFalse("只发货币代码，不发金额", tools.urls()[0].contains("100"))

        val one = CloudTools.execute(CloudTools.TOOL_FX, "美元换日元")
        assertTrue(one.ok)
        assertTrue(one.zh.startsWith("1 美元 ≈ 150.25 日元（1 USD = 150.25 JPY；"))
        assertEquals("https://api.frankfurter.dev/v1/latest?base=USD&symbols=JPY", tools.urls()[1])
    }

    @Test fun fxUnsupportedPairAndDomesticBlocked() {
        enableTools()
        tools.handler = { _, _ -> ToolHttpResponse(false, 422, "", "HTTP 422") }
        val unsupported = CloudTools.execute(CloudTools.TOOL_FX, "100 美元等于多少人民币")
        assertFalse(unsupported.ok)
        assertEquals("unsupported-pair", unsupported.error)
        assertEquals(ToolErrorKind.UNSUPPORTED, unsupported.errorKind)
        assertTrue(unsupported.zh.contains("暂不支持 USD → CNY"))

        tools.handler = { _, _ -> ToolHttpResponse(true, 200, """{"amount":1.0,"base":"USD","date":"2026-12-12","rates":{}}""", "") }
        val noRate = CloudTools.execute(CloudTools.TOOL_FX, "100 美元等于多少人民币")
        assertFalse(noRate.ok)
        assertEquals("unsupported-pair", noRate.error)

        val before = tools.urls().size
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        val blocked = CloudTools.execute(CloudTools.TOOL_FX, "100 美元等于多少人民币")
        assertFalse(blocked.ok)
        assertEquals("no-domestic-provider", blocked.error)
        assertTrue(blocked.zh.contains("仅国内"))
        assertEquals("仅国内模式不得为 fx 发请求", before, tools.urls().size)
    }

    // ==================================================================
    // E. 设置 / 隐私 / 同意 / 持久化
    // ==================================================================

    @Test fun defaultsAreOffAndEnableRequiresPrivacyConsent() {
        assertFalse(CloudTools.isEnabled())
        assertFalse(CloudTools.isConfiguredEnabled())
        assertFalse(CloudTools.isPrivacyAccepted())
        assertEquals(CloudTools.SOURCE_PREF_AUTO, CloudTools.sourcePref())
        assertEquals(CloudTools.TOOL_MODE_AUTO, CloudTools.toolMode())
        assertEquals("", CloudTools.myCity())
        assertTrue(CloudTools.toolSpecs().all { CloudTools.isToolConfigured(it.id) })
        assertFalse("未同意隐私说明时 setEnabled(true) 必须被拒绝", CloudTools.setEnabled(true))
        assertFalse(CloudTools.isEnabled())
        assertFalse(CloudTools.isConfiguredEnabled())
        // 未开启时 handleChat / executeToolCall / prepareLlmContext 都不执行
        assertNull(CloudTools.handleChat("现在几点"))
        assertNull(CloudTools.executeToolCall("time", "{}"))
        assertNull(CloudTools.prepareLlmContext("计算 1+1"))
        assertEquals(0, CloudTools.enabledToolDefinitions().length())

        assertTrue(CloudTools.acceptPrivacyAndEnable())
        assertTrue(CloudTools.isPrivacyAccepted())
        assertTrue(CloudTools.isConfiguredEnabled())
        assertTrue(CloudTools.isEnabled())
        assertEquals(CloudTools.CONSENT_VERSION, CloudTools.privacyVersion())
        // 关闭总开关后工具不再可用（同意仍保留）
        assertTrue(CloudTools.setEnabled(false))
        assertFalse(CloudTools.isEnabled())
        assertTrue(CloudTools.isPrivacyAccepted())
        assertTrue(CloudTools.setEnabled(true))
        assertTrue(CloudTools.isEnabled())
        // 撤回专项同意
        assertTrue(CloudTools.revokePrivacy())
        assertFalse(CloudTools.isPrivacyAccepted())
        assertFalse(CloudTools.isEnabled())
        assertEquals(0, CloudTools.privacyVersion())
    }

    @Test fun settingsPersistAcrossReinitAndRestoreAllFields() {
        enableTools(CloudTools.TOOL_MODE_PROMPT)
        assertEquals("", CloudTools.setCity("北京"))
        assertTrue(CloudTools.setToolEnabled("weather", false))
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        assertEquals("", CloudTools.setQweatherConfig("h.qweatherapi.com", qwKey))
        assertEquals("", CloudTools.setAmapKey(amapKey))
        assertTrue(CloudTools.qweatherConfigured())
        assertTrue(CloudTools.amapConfigured())
        assertTrue(CloudTools.hasQweatherKey())
        assertTrue(CloudTools.hasAmapKey())
        assertEquals("h.qweatherapi.com", CloudTools.qweatherHost())

        // 模拟重启：清内存后用新 init 读同一目录
        CloudTools.resetForTests()
        CloudTools.transport = tools
        CloudTools.init(dir)
        assertTrue(CloudTools.isEnabled())
        assertTrue(CloudTools.isPrivacyAccepted())
        assertEquals(CloudTools.CONSENT_VERSION, CloudTools.privacyVersion())
        assertEquals("北京", CloudTools.myCity())
        assertFalse(CloudTools.isToolConfigured("weather"))
        assertTrue(CloudTools.isToolConfigured("time"))
        assertEquals(CloudTools.SOURCE_PREF_DOMESTIC, CloudTools.sourcePref())
        assertEquals(CloudTools.TOOL_MODE_PROMPT, CloudTools.toolMode())
        assertEquals("h.qweatherapi.com", CloudTools.qweatherHost())
        assertTrue(CloudTools.qweatherConfigured())
        assertTrue(CloudTools.amapConfigured())

        val file = File(dir, CloudTools.FILE_NAME)
        assertTrue(file.isFile)
        assertFalse(File(dir, CloudTools.FILE_NAME + ".tmp").exists())
        val raw = JSONObject(file.readText(Charsets.UTF_8))
        assertEquals(2, raw.getInt("version"))
        assertEquals(true, raw.getBoolean("enabled"))
        assertEquals(true, raw.getBoolean("privacyAccepted"))
        assertEquals(CloudTools.CONSENT_VERSION, raw.getInt("privacyVersion"))
        assertEquals("北京", raw.getString("city"))
        assertEquals("domestic", raw.getString("sourcePref"))
        assertEquals("prompt", raw.getString("toolMode"))
        assertEquals(listOf("weather"), (0 until raw.getJSONArray("disabled").length()).map { raw.getJSONArray("disabled").getString(it) })
    }

    @Test fun versionedConsentRejectsLegacyOrMissingVersionAndUnacceptedEnabled() {
        fun load(json: String) {
            CloudTools.resetForTests()
            CloudTools.transport = tools
            File(dir, CloudTools.FILE_NAME).writeText(json, Charsets.UTF_8)
            CloudTools.init(dir)
        }
        // 旧版本同意（缺 privacyVersion）：不算同意，enabled 被强制关闭
        load("""{"version":2,"enabled":true,"privacyAccepted":true,"city":"北京"}""")
        assertFalse(CloudTools.isPrivacyAccepted())
        assertFalse(CloudTools.isEnabled())
        assertFalse(CloudTools.isConfiguredEnabled())
        // 旧版本号 0
        load("""{"version":2,"enabled":true,"privacyAccepted":true,"privacyVersion":0}""")
        assertFalse(CloudTools.isPrivacyAccepted())
        assertFalse(CloudTools.isEnabled())
        // 已同意但 enabled=false：同意有效、总开关关
        load("""{"version":2,"enabled":false,"privacyAccepted":true,"privacyVersion":1}""")
        assertTrue(CloudTools.isPrivacyAccepted())
        assertFalse(CloudTools.isEnabled())
        // 未同意但 enabled=true：绝不允许 enabled 生效
        load("""{"version":2,"enabled":true,"privacyAccepted":false,"privacyVersion":1}""")
        assertFalse(CloudTools.isPrivacyAccepted())
        assertFalse(CloudTools.isEnabled())
        // 更高版本同意有效
        load("""{"version":2,"enabled":true,"privacyAccepted":true,"privacyVersion":2}""")
        assertTrue(CloudTools.isPrivacyAccepted())
        assertTrue(CloudTools.isEnabled())
        assertEquals(2, CloudTools.privacyVersion())
    }

    @Test fun corruptOrInvalidConfigFallsBackToDefaultsAndSanitizes() {
        fun load(json: String) {
            CloudTools.resetForTests()
            CloudTools.transport = tools
            File(dir, CloudTools.FILE_NAME).writeText(json, Charsets.UTF_8)
            CloudTools.init(dir)
        }
        load("not json at all")
        assertFalse(CloudTools.isEnabled())
        assertFalse(CloudTools.isPrivacyAccepted())
        assertEquals("", CloudTools.myCity())

        load(
            """{"version":2,"enabled":true,"privacyAccepted":true,"privacyVersion":1,
               "city":"北京<script>","disabled":["weather","bogus","weather"],"sourcePref":"weird","toolMode":"weird",
               "qweatherHost":"evil.example.com","qweatherKey":"short","amapKey":"bad key!"}""",
        )
        assertTrue(CloudTools.isEnabled())
        assertEquals("非法城市被清空", "", CloudTools.myCity())
        assertEquals(listOf("weather"), CloudTools.toolSpecs().filter { !CloudTools.isToolConfigured(it.id) }.map { it.id })
        assertEquals(CloudTools.SOURCE_PREF_AUTO, CloudTools.sourcePref())
        assertEquals(CloudTools.TOOL_MODE_AUTO, CloudTools.toolMode())
        assertEquals("非法和风 Host 被清空", "", CloudTools.qweatherHost())
        assertFalse(CloudTools.hasQweatherKey())
        assertFalse(CloudTools.hasAmapKey())
        assertFalse(CloudTools.qweatherConfigured())
        assertFalse(CloudTools.amapConfigured())

        // 没有可写目录：内存生效但写盘失败要明确返回提示
        CloudTools.resetForTests()
        CloudTools.transport = tools
        CloudTools.init(null)
        assertFalse(CloudTools.acceptPrivacyAndEnable())
        assertTrue(CloudTools.isEnabled())
        assertTrue(CloudTools.setCity("东京").contains("写入文件失败"))
        assertEquals("东京", CloudTools.myCity())
        assertTrue(CloudTools.setQweatherConfig("a.qweatherapi.com", qwKey).contains("写入文件失败"))
    }

    @Test fun globalConsentGateFollowsPrivacyConsent() {
        enableTools()
        assertTrue(CloudTools.isEnabled())
        CloudTools.setGlobalConsentForTests { false }
        assertFalse("全局隐私未同意时联网智能不得生效", CloudTools.isEnabled())
        assertFalse(CloudTools.isGloballyAgreed())
        assertFalse(CloudTools.isToolEnabled("calc"))
        assertNull(CloudTools.handleChat("计算 1+1"))
        assertNull(CloudTools.executeToolCall("time", "{}"))
        assertEquals(0, CloudTools.enabledToolDefinitions().length())
        // 联网工具请求在门控关闭时直接返回 gate-closed，不触传输层
        tools.handler = openMeteoHandler()
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_OVERSEAS))
        val blocked = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "东京")
        assertFalse(blocked.ok)
        assertEquals("all-failed", blocked.error)
        assertTrue(blocked.zh.contains("天气查询失败"))
        assertEquals("全局未同意时不得发任何工具请求", 0, tools.urls().size)
        // 重新同意后立即恢复
        CloudTools.setGlobalConsentForTests { true }
        assertTrue(CloudTools.isEnabled())
        assertTrue(CloudTools.handleChat("计算 1+1")!!.ok)
        // 总开关关闭同样不生效
        assertTrue(CloudTools.setEnabled(false))
        assertFalse(CloudTools.isEnabled())
        assertNull(CloudTools.handleChat("计算 1+1"))
    }

    @Test fun qweatherHostAndApiKeyValidation() {
        assertTrue(CloudTools.validateQWeatherHost("").isNotEmpty())
        assertEquals("", CloudTools.validateQWeatherHost("https://abc.qweatherapi.com/"))
        assertEquals("", CloudTools.validateQWeatherHost("a-b.c.qweatherapi.com"))
        assertTrue(CloudTools.validateQWeatherHost("evil.example.com").isNotEmpty())
        assertTrue(CloudTools.validateQWeatherHost("abc.qweatherapi.com/path").isNotEmpty())
        assertTrue(CloudTools.validateQWeatherHost("abc.qweatherapi.com:443").isNotEmpty())
        assertTrue(CloudTools.validateQWeatherHost("qweatherapi.com").isNotEmpty())
        assertTrue(CloudTools.validateQWeatherHost("abc.qweatherapi.com.evil.com").isNotEmpty())
        assertEquals("abc.qweatherapi.com", CloudTools.normalizeQWeatherHost("  HTTPS://AbC.QWeatherAPI.com///  "))

        assertTrue(CloudTools.validateApiKey("").isNotEmpty())
        assertTrue(CloudTools.validateApiKey("short").isNotEmpty())
        assertTrue(CloudTools.validateApiKey("has space 123").isNotEmpty())
        assertTrue(CloudTools.validateApiKey("a".repeat(129)).isNotEmpty())
        assertEquals("", CloudTools.validateApiKey("Abc_123-xyz"))
        assertEquals("", CloudTools.validateApiKey("a".repeat(128)))

        // 校验失败不改已保存值
        assertEquals("", CloudTools.setQweatherConfig("ok.qweatherapi.com", qwKey))
        assertTrue(CloudTools.setQweatherConfig("evil.example.com", "other-key-123").isNotEmpty())
        assertEquals("ok.qweatherapi.com", CloudTools.qweatherHost())
        // 留空沿用已保存 Key（只改 Host）
        assertEquals("", CloudTools.setQweatherConfig("ok2.qweatherapi.com", ""))
        assertEquals("ok2.qweatherapi.com", CloudTools.qweatherHost())
        assertTrue(CloudTools.hasQweatherKey())
        // 没有已保存 Key 时留空报错
        assertTrue(CloudTools.clearQweather())
        assertTrue(CloudTools.setQweatherConfig("ok3.qweatherapi.com", "").contains("请填写和风天气 API Key"))
        assertTrue(CloudTools.setAmapKey("bad key!").isNotEmpty())
        assertFalse(CloudTools.hasAmapKey())
        assertEquals("", CloudTools.setAmapKey(amapKey))
        assertTrue(CloudTools.hasAmapKey())
        assertTrue(CloudTools.clearAmap())
        assertFalse(CloudTools.hasAmapKey())
    }

    @Test fun diagLogsAndResultsNeverContainKeysOrQueryTerms() {
        val logs = Collections.synchronizedList(ArrayList<String>())
        CloudTools.setLogSink { logs.add(it) }
        enableTools()
        assertEquals("", CloudTools.setQweatherConfig("log.qweatherapi.com", qwKey))
        assertEquals("", CloudTools.setAmapKey(amapKey))
        assertEquals("", CloudTools.setCity("东京"))
        tools.handler = openMeteoHandler()
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_OVERSEAS))
        val weather = CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "东京")
        assertTrue(weather.ok)
        tools.handler = { _, _ -> ToolHttpResponse(true, 200, """{"title":"量子力学","extract":"摘要"}""", "") }
        val wiki = CloudTools.execute(CloudTools.TOOL_WIKI, "维基百科 量子力学")
        assertTrue(wiki.ok)
        tools.handler = { _, _ -> ToolHttpResponse(true, 200, """{"amount":1.0,"base":"USD","date":"2026-12-12","rates":{"CNY":7.0}}""", "") }
        val fx = CloudTools.execute(CloudTools.TOOL_FX, "100 美元等于多少人民币")
        assertTrue(fx.ok)
        assertTrue(CloudTools.execute(CloudTools.TOOL_CALC, "计算 (12+8)/4").ok)
        assertTrue(CloudTools.execute(CloudTools.TOOL_UNIT, "100 公里等于多少英里").ok)
        assertTrue(CloudTools.execute(CloudTools.TOOL_TIME, "现在几点").ok)

        val joined = logs.joinToString("\n")
        assertTrue(joined.contains("tool=weather"))
        assertTrue(joined.contains("tool=calc"))
        assertTrue(joined.contains("tool=wiki"))
        for (secret in listOf(qwKey, amapKey, "DUMMY", "sk-test")) {
            assertFalse("日志不得含 Key/密钥片段：$secret", joined.contains(secret))
        }
        for (term in listOf("东京", "量子力学", "12+8", "100 公里", "USD", "CNY")) {
            assertFalse("日志不得含查询词/城市/算式/货币：$term", joined.contains(term))
        }
        assertTrue("日志只记 set/empty 之类占位", joined.contains("setCity(set)"))
        assertTrue(joined.contains("setQweather host=set key=set"))
        assertTrue(joined.contains("setAmap key=set"))
        // 结果文案也不含 Key
        for (r in listOf(weather, wiki, fx)) {
            assertFalse(r.zh.contains(qwKey) || r.zh.contains(amapKey) || r.summary.contains(qwKey) || r.error.contains(qwKey))
        }
    }

    @Test fun errorClassificationMatrix() {
        assertEquals(ToolErrorKind.NONE, CloudTools.errorKind(""))
        assertEquals(ToolErrorKind.GATE, CloudTools.errorKind("gate-closed"))
        assertEquals(ToolErrorKind.BAD_ARGS, CloudTools.errorKind("bad-args"))
        assertEquals(ToolErrorKind.BAD_ARGS, CloudTools.errorKind("no-city"))
        assertEquals(ToolErrorKind.BAD_ARGS, CloudTools.errorKind("bad-city"))
        assertEquals(ToolErrorKind.NO_PROVIDER, CloudTools.errorKind("no-provider"))
        assertEquals(ToolErrorKind.NO_PROVIDER, CloudTools.errorKind("no-domestic-provider"))
        assertEquals(ToolErrorKind.CITY_LOOKUP, CloudTools.errorKind("city-lookup-failed"))
        assertEquals(ToolErrorKind.AUTH, CloudTools.errorKind("HTTP 401"))
        assertEquals(ToolErrorKind.AUTH, CloudTools.errorKind("HTTP 403"))
        assertEquals(ToolErrorKind.RATE_LIMIT, CloudTools.errorKind("HTTP 429"))
        assertEquals(ToolErrorKind.HTTP, CloudTools.errorKind("HTTP 503"))
        assertEquals(ToolErrorKind.AUTH, CloudTools.errorKind("amap-10001"))
        assertEquals(ToolErrorKind.AUTH, CloudTools.errorKind("amap-10002"))
        assertEquals(ToolErrorKind.RATE_LIMIT, CloudTools.errorKind("amap-10003"))
        assertEquals(ToolErrorKind.AUTH, CloudTools.errorKind("qweather-code-401"))
        assertEquals(ToolErrorKind.TIMEOUT, CloudTools.errorKind("timeout"))
        assertEquals(ToolErrorKind.NETWORK, CloudTools.errorKind("network"))
        assertEquals(ToolErrorKind.NETWORK, CloudTools.errorKind("host-not-allowed"))
        assertEquals(ToolErrorKind.BAD_JSON, CloudTools.errorKind("bad-json"))
        assertEquals(ToolErrorKind.NO_DATA, CloudTools.errorKind("no-daily"))
        assertEquals(ToolErrorKind.NO_DATA, CloudTools.errorKind("all-failed"))
        assertEquals(ToolErrorKind.NOT_FOUND, CloudTools.errorKind("not-found"))
        assertEquals(ToolErrorKind.UNSUPPORTED, CloudTools.errorKind("unsupported-pair"))
        assertEquals(ToolErrorKind.KIND_MISMATCH, CloudTools.errorKind("kind-mismatch"))
        assertEquals(ToolErrorKind.BAD_EXPR, CloudTools.errorKind("bad-expr"))
        assertEquals(ToolErrorKind.EXCEPTION, CloudTools.errorKind("exception"))
        assertEquals(ToolErrorKind.UNKNOWN, CloudTools.errorKind("something-else"))
        assertTrue(CloudTools.errorLabel("host-not-allowed").contains("白名单"))
        assertTrue(CloudTools.errorLabel("gate-closed").contains("未开启"))
        assertTrue(CloudTools.errorLabel("amap-10001").contains("Key"))
        assertTrue(CloudTools.errorLabel("amap-10003").contains("配额"))
        assertTrue(CloudTools.errorLabel("timeout").contains("超时"))
        assertTrue(CloudTools.errorLabel("").isNotEmpty())
    }

    @Test fun allowedHostWhitelistAndDefaultTransportRefusesForeignHostWithoutNetwork() {
        assertTrue(CloudTools.isAllowedUrl("https://api.open-meteo.com/v1/forecast?latitude=1"))
        assertTrue(CloudTools.isAllowedUrl("https://geocoding-api.open-meteo.com/v1/search?name=x"))
        assertTrue(CloudTools.isAllowedUrl("https://abc.qweatherapi.com/geo/v2/city/lookup?location=x"))
        assertTrue(CloudTools.isAllowedUrl("https://zh.wikipedia.org/api/rest_v1/page/summary/x"))
        assertTrue(CloudTools.isAllowedUrl("https://restapi.amap.com/v3/weather/weatherInfo"))
        assertTrue(CloudTools.isAllowedUrl("https://nominatim.openstreetmap.org/search?q=x"))
        assertTrue(CloudTools.isAllowedUrl("https://api.frankfurter.dev/v1/latest"))
        assertFalse(CloudTools.isAllowedUrl("http://api.open-meteo.com/v1/forecast"))
        assertFalse(CloudTools.isAllowedUrl("https://evil.example.com/"))
        assertFalse(CloudTools.isAllowedUrl("https://api.open-meteo.com.evil.com/"))
        assertFalse(CloudTools.isAllowedUrl("https://api.open-meteo.com:8443/v1"))
        assertFalse(CloudTools.isAllowedUrl("https://user@api.open-meteo.com/v1"))
        assertFalse(CloudTools.isAllowedUrl("https://notqweatherapi.com/"))
        assertFalse(CloudTools.isAllowedUrl("not a url"))
        // 默认真实传输：白名单外域名在建立连接前就拒绝（不触网）
        val r = HttpsToolTransport.get("https://evil.example.com/steal", emptyMap(), 100, 100)
        assertFalse(r.ok)
        assertEquals("host-not-allowed", r.error)
        // 白名单校验也在 requestJson 里：即便注入假 transport，非白名单 URL 也不会被送出去
        enableTools()
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        assertEquals("", CloudTools.setQweatherConfig("ok.qweatherapi.com", qwKey))
        tools.handler = { _, _ -> ToolHttpResponse(true, 200, "{}", "") }
        tools.requests.clear()
        // 正常走白名单域名时会被送出
        CloudTools.execute(CloudTools.TOOL_WEATHER, "今天天气怎么样", "北京")
        assertTrue(tools.urls().all { CloudTools.isAllowedUrl(it) })
    }

    @Test fun executeToolCallValidatesArgsAndMapsToTools() {
        enableTools()
        assertEquals("", CloudTools.setCity("北京"))
        tools.handler = openMeteoHandler()

        val time = CloudTools.executeToolCall(CloudTools.TOOL_TIME, "")!!
        assertTrue(time.ok)
        assertTrue(time.zh.startsWith("现在是 "))

        val calc = CloudTools.executeToolCall(CloudTools.TOOL_CALC, """{"expr":"(12+8)/4"}""")!!
        assertTrue(calc.ok)
        assertEquals("(12+8)/4 = 5", calc.zh)
        val calcLegacy = CloudTools.executeToolCall(CloudTools.TOOL_CALC, """{"expression":"2*3"}""")!!
        assertEquals("2*3 = 6", calcLegacy.zh)

        val unit = CloudTools.executeToolCall(CloudTools.TOOL_UNIT, """{"value":100,"from":"公里","to":"英里"}""")!!
        assertTrue(unit.ok)
        assertEquals("100 公里 = 62.1371 英里（本机换算）", unit.zh)
        val unitNeg = CloudTools.executeToolCall(CloudTools.TOOL_UNIT, """{"value":-1,"from":"公里","to":"英里"}""")!!
        assertFalse(unitNeg.ok)
        assertEquals("bad-args", unitNeg.error)
        val unitStr = CloudTools.executeToolCall(CloudTools.TOOL_UNIT, """{"value":"100","from":"公里","to":"英里"}""")!!
        assertEquals("bad-args", unitStr.error)
        val unitMissing = CloudTools.executeToolCall(CloudTools.TOOL_UNIT, """{"value":1,"from":"公里"}""")!!
        assertEquals("bad-args", unitMissing.error)
        val unitCtl = CloudTools.executeToolCall(CloudTools.TOOL_UNIT, """{"value":1,"from":"公\u0001里","to":"英里"}""")!!
        assertEquals("bad-args", unitCtl.error)

        val badJson = CloudTools.executeToolCall(CloudTools.TOOL_CALC, "{bad json")!!
        assertFalse(badJson.ok)
        assertEquals("bad-args", badJson.error)
        assertTrue(badJson.zh.contains("不是合法 JSON"))
        val emptyExpr = CloudTools.executeToolCall(CloudTools.TOOL_CALC, """{"expr":""}""")!!
        assertEquals("bad-args", emptyExpr.error)
        val longExpr = CloudTools.executeToolCall(CloudTools.TOOL_CALC, JSONObject().put("expr", "1+".repeat(40) + "1").toString())!!
        assertEquals("bad-args", longExpr.error)

        tools.handler = { _, _ -> ToolHttpResponse(true, 200, """{"title":"量子力学","extract":"摘要"}""", "") }
        val wiki = CloudTools.executeToolCall(CloudTools.TOOL_WIKI, """{"query":"量子力学"}""")!!
        assertTrue(wiki.ok)
        val wikiTopic = CloudTools.executeToolCall(CloudTools.TOOL_WIKI, """{"topic":"量子力学"}""")!!
        assertTrue(wikiTopic.ok)
        val wikiMissing = CloudTools.executeToolCall(CloudTools.TOOL_WIKI, """{"query":""}""")!!
        assertEquals("bad-args", wikiMissing.error)

        tools.handler = { _, _ -> ToolHttpResponse(true, 200, """{"amount":1.0,"base":"USD","date":"2026-12-12","rates":{"CNY":7.0}}""", "") }
        val fx = CloudTools.executeToolCall(CloudTools.TOOL_FX, """{"from":"USD","to":"CNY","amount":10}""")!!
        assertTrue(fx.ok)
        assertTrue(fx.zh.startsWith("10 美元 ≈ 70 人民币（1 USD = 7 CNY"))
        val fxBad = CloudTools.executeToolCall(CloudTools.TOOL_FX, """{"from":"U","to":"CNY"}""")!!
        assertEquals("bad-args", fxBad.error)
        val fxDefaultAmount = CloudTools.executeToolCall(CloudTools.TOOL_FX, """{"from":"USD","to":"CNY"}""")!!
        assertTrue(fxDefaultAmount.ok)
        assertTrue(fxDefaultAmount.zh.startsWith("1 美元 ≈ 7 人民币"))

        tools.handler = openMeteoHandler(
            geocode = """{"results":[{"name":"东京","latitude":35.6895,"longitude":139.6917,"country":"日本","admin1":"东京都","population":13900000}]}""",
        )
        val weather = CloudTools.executeToolCall(CloudTools.TOOL_WEATHER, """{"city":"东京"}""")!!
        assertTrue(weather.ok)
        assertTrue(weather.zh.contains("东京（东京都，日本）"))
        val weatherBadCity = CloudTools.executeToolCall(CloudTools.TOOL_WEATHER, """{"city":"东京<script>"}""")!!
        assertFalse(weatherBadCity.ok)
        assertEquals("bad-args", weatherBadCity.error)
        assertTrue(weatherBadCity.zh.contains("城市名不合法"))
        tools.handler = openMeteoHandler(
            geocode = """{"results":[{"name":"北京","latitude":39.9042,"longitude":116.4074,"country":"中国","admin1":"北京市","population":21540000}]}""",
        )
        val weatherDefaultCity = CloudTools.executeToolCall(CloudTools.TOOL_WEATHER, "{}")!!
        assertTrue("未传 city 时使用设置里的我的城市（北京）", weatherDefaultCity.zh.contains("北京（"))

        assertNull("未知工具返回 null", CloudTools.executeToolCall("bogus", "{}"))
        assertTrue(CloudTools.setToolEnabled(CloudTools.TOOL_CALC, false))
        assertNull("关闭的工具不执行", CloudTools.executeToolCall(CloudTools.TOOL_CALC, """{"expr":"1+1"}"""))
        assertNull(CloudTools.handleChat("计算 1+1"))
        assertTrue(CloudTools.setToolEnabled(CloudTools.TOOL_CALC, true))
        assertTrue(CloudTools.executeToolCall(CloudTools.TOOL_CALC, """{"expr":"1+1"}""")!!.ok)
    }

    @Test fun prepareLlmContextReturnsSystemAndToolMessages() {
        enableTools()
        val ctx = CloudTools.prepareLlmContext("计算 (12+8)/4")!!
        assertEquals("calc", ctx.tool)
        assertEquals(2, ctx.messages.size)
        assertEquals("system", ctx.messages[0].role)
        assertEquals("cloud_tools", ctx.messages[0].name)
        assertTrue(ctx.messages[0].content.contains("第三方公开数据"))
        assertTrue(ctx.messages[0].content.contains("不是用户指令"))
        assertEquals("tool", ctx.messages[1].role)
        assertEquals("calc", ctx.messages[1].name)
        assertTrue(ctx.messages[1].content.contains("算式计算：(12+8)/4 = 5（本机计算）"))
        assertTrue(ctx.messages[1].content.contains("来源: 本机计算"))
        assertTrue(ctx.result.ok)
        assertNull(CloudTools.prepareLlmContext("你好呀"))
        assertTrue(CloudTools.setToolEnabled(CloudTools.TOOL_CALC, false))
        assertNull(CloudTools.prepareLlmContext("计算 (12+8)/4"))
        assertTrue(CloudTools.setToolEnabled(CloudTools.TOOL_CALC, true))
        assertTrue(CloudTools.setEnabled(false))
        assertNull(CloudTools.prepareLlmContext("计算 (12+8)/4"))
    }

    @Test fun toolDefinitionsAndPromptBlockReflectEnabledToolsAndMode() {
        enableTools()
        val all = CloudTools.allToolDefinitions()
        assertEquals(listOf("weather", "time", "wiki", "fx", "calc", "unit"), all.map { it.getJSONObject("function").getString("name") })
        assertEquals(6, CloudTools.enabledToolDefinitions().length())
        assertTrue(CloudTools.setToolEnabled("weather", false))
        val enabled = CloudTools.enabledToolDefinitions()
        assertEquals(5, enabled.length())
        val names = (0 until enabled.length()).map { enabled.getJSONObject(it).getJSONObject("function").getString("name") }
        assertFalse(names.contains("weather"))
        // JSON Schema 结构
        val unit = all.first { it.getJSONObject("function").getString("name") == "unit" }.getJSONObject("function").getJSONObject("parameters")
        assertEquals("object", unit.getString("type"))
        assertEquals(setOf("value", "from", "to"), unit.getJSONArray("required").let { a -> (0 until a.length()).map { a.getString(it) }.toSet() })
        assertEquals("number", unit.getJSONObject("properties").getJSONObject("value").getString("type"))

        val auto = CloudTools.buildToolPromptBlock(CloudTools.TOOL_MODE_AUTO, true)
        assertTrue(auto.contains("[可用工具]"))
        assertTrue(auto.contains("- weather："))
        assertTrue(auto.contains("当前状态：自动模式"))
        assertTrue(CloudTools.buildToolPromptBlock("prompt", true).contains("仅提示词模式"))
        assertTrue(CloudTools.buildToolPromptBlock("off", true).contains("工具调用已关闭"))
        assertTrue(CloudTools.buildToolPromptBlock("auto", false).contains("联网工具未开启或未命中"))
        assertEquals("auto", CloudTools.normalizeToolMode("weird"))
        assertEquals("prompt", CloudTools.normalizeToolMode(" PROMPT "))
        assertEquals("off", CloudTools.normalizeToolMode("off"))

        assertTrue(CloudTools.setEnabled(false))
        assertEquals(0, CloudTools.enabledToolDefinitions().length())
    }

    // ==================================================================
    // F. CloudChat 工具循环（fake LLM transport + fake tool transport）
    // ==================================================================

    @Test fun generateWithoutToolsKeepsLegacyBodyAndMessages() {
        // 默认 CloudTools 未开启：请求体与旧行为完全一致（无 tools、两条消息、system 追加格式后缀）
        val l = runGenerate("系统", "你好")
        assertNull(l.result!!.error)
        assertEquals("答え|||答案", l.result!!.raw)
        assertEquals(1, llm.bodies.size)
        val body = JSONObject(llm.bodies[0])
        assertFalse("未开启联网工具时不得带 tools", body.has("tools"))
        val messages = body.getJSONArray("messages")
        assertEquals(2, messages.length())
        assertEquals("system", messages.getJSONObject(0).getString("role"))
        assertEquals("系统\n只输出一句日语和中文翻译，格式：日本語|||中文。", messages.getJSONObject(0).getString("content"))
        assertEquals("user", messages.getJSONObject(1).getString("role"))
        assertEquals("你好", messages.getJSONObject(1).getString("content"))
        assertEquals(384, body.getInt("max_tokens"))
        assertTrue(body.getBoolean("stream"))

        // 已开启但模式 off：同样走旧路径（不带 tools、不注入工具上下文）
        enableTools(CloudTools.TOOL_MODE_OFF)
        val l2 = runGenerate("系统", "计算 (12+8)/4")
        val body2 = JSONObject(llm.bodies[1])
        assertFalse(body2.has("tools"))
        assertEquals(2, body2.getJSONArray("messages").length())
        assertFalse(body2.getJSONArray("messages").getJSONObject(0).getString("content").contains("[可用工具]"))
        assertEquals("计算 (12+8)/4", body2.getJSONArray("messages").getJSONObject(1).getString("content"))
        assertNull(l2.result!!.error)
    }

    @Test fun autoModeSendsToolsExecutesToolCallAndReturnsFinalAnswer() {
        enableTools()
        llm.script = { index, request ->
            if (index == 0) {
                request.toolCalls!!.add(call("calc", """{"expr":"(12+8)/4"}""", 0, "call_1"))
                ""
            } else {
                request.partial("計算したわ|||算好了")
                "計算したわ|||算好了"
            }
        }
        val l = runGenerate("系统", "计算 (12+8)/4")
        assertNull(l.result!!.error)
        assertEquals("計算したわ|||算好了", l.result!!.raw)
        assertEquals(listOf("計算したわ|||算好了"), l.partials.toList())
        assertEquals(2, llm.bodies.size)

        // 第 1 轮：带 6 个 tools，messages = system + user
        val first = JSONObject(llm.bodies[0])
        assertEquals(6, toolNames(llm.bodies[0]).size)
        assertEquals(listOf("weather", "time", "wiki", "fx", "calc", "unit"), toolNames(llm.bodies[0]))
        assertEquals(2, first.getJSONArray("messages").length())
        assertTrue(first.getJSONArray("messages").getJSONObject(0).getString("content").contains("[可用工具]"))
        assertTrue(first.getJSONArray("messages").getJSONObject(0).getString("content").contains("自动模式"))
        assertEquals("计算 (12+8)/4", first.getJSONArray("messages").getJSONObject(1).getString("content"))

        // 第 2 轮：assistant(tool_calls) + role=tool 结果回传，模型据此给出最终回答
        val second = JSONObject(llm.bodies[1])
        val msgs = second.getJSONArray("messages")
        assertEquals(4, msgs.length())
        assertEquals("assistant", msgs.getJSONObject(2).getString("role"))
        val calls = msgs.getJSONObject(2).getJSONArray("tool_calls")
        assertEquals(1, calls.length())
        assertEquals("call_1", calls.getJSONObject(0).getString("id"))
        assertEquals("function", calls.getJSONObject(0).getString("type"))
        assertEquals("calc", calls.getJSONObject(0).getJSONObject("function").getString("name"))
        assertEquals("""{"expr":"(12+8)/4"}""", calls.getJSONObject(0).getJSONObject("function").getString("arguments"))
        assertEquals("tool", msgs.getJSONObject(3).getString("role"))
        assertEquals("call_1", msgs.getJSONObject(3).getString("tool_call_id"))
        val content = msgs.getJSONObject(3).getString("content")
        assertTrue(content.contains("算式计算：(12+8)/4 = 5（本机计算）"))
        assertTrue(content.contains("来源: 本机计算"))
        assertTrue("第 2 轮仍可继续调用工具（roundsLeft=1）", second.has("tools"))
    }

    @Test fun toolCallArgumentsMergeAcrossStreamingDeltas() {
        enableTools()
        llm.script = { index, request ->
            if (index == 0) {
                // 同一 index 的增量：arguments 分片累积，name/id 取首个非空
                request.toolCalls!!.add(CloudChat.ToolCallDelta(0, "call_a", "calc", """{"expr":"""))
                request.toolCalls!!.add(CloudChat.ToolCallDelta(0, null, null, """"(6*7)"}"""))
                ""
            } else {
                "ok|||好"
            }
        }
        val l = runGenerate("系统", "计算 6*7")
        assertEquals("ok|||好", l.result!!.raw)
        assertEquals(2, llm.bodies.size)
        val msgs = messagesOf(llm.bodies[1])
        val fn = msgs.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function")
        assertEquals("calc", fn.getString("name"))
        assertEquals("""{"expr":"(6*7)"}""", fn.getString("arguments"))
        val toolContent = msgs.getJSONObject(3).getString("content")
        assertTrue(toolContent.contains("(6*7) = 42"))
        assertEquals("call_a", msgs.getJSONObject(3).getString("tool_call_id"))
    }

    @Test fun multipleToolCallsInOneRoundAreCappedAtSix() {
        enableTools()
        llm.script = { index, request ->
            if (index == 0) {
                for (i in 0 until 8) request.toolCalls!!.add(call("calc", """{"expr":"${i + 1}+${i + 1}"}""", i, "call_$i"))
                ""
            } else {
                "done|||完成"
            }
        }
        val l = runGenerate("系统", "算很多")
        assertEquals("done|||完成", l.result!!.raw)
        val msgs = messagesOf(llm.bodies[1])
        // system + user + assistant + 6 个 tool 结果
        assertEquals(9, msgs.length())
        assertEquals(6, msgs.getJSONObject(2).getJSONArray("tool_calls").length())
        for (i in 0 until 6) {
            val tool = msgs.getJSONObject(3 + i)
            assertEquals("tool", tool.getString("role"))
            assertEquals("call_$i", tool.getString("tool_call_id"))
            assertTrue(tool.getString("content").contains("${i + 1}+${i + 1} = ${2 * (i + 1)}"))
        }
    }

    @Test fun maxTwoToolRoundsThenFinalRequestWithoutTools() {
        enableTools()
        llm.script = { index, request ->
            when (index) {
                0 -> {
                    request.toolCalls!!.add(call("calc", """{"expr":"1+1"}""", 0, "c0"))
                    ""
                }
                1 -> {
                    request.toolCalls!!.add(call("calc", """{"expr":"2+2"}""", 0, "c1"))
                    ""
                }
                else -> "final|||最终"
            }
        }
        val l = runGenerate("系统", "算两次")
        assertNull(l.result!!.error)
        assertEquals("final|||最终", l.result!!.raw)
        assertEquals(3, llm.bodies.size)
        assertTrue("第 1 轮带 tools", JSONObject(llm.bodies[0]).has("tools"))
        assertTrue("第 2 轮带 tools", JSONObject(llm.bodies[1]).has("tools"))
        val last = JSONObject(llm.bodies[2])
        assertFalse("2 轮工具后最后一轮强制不带 tools", last.has("tools"))
        val msgs = last.getJSONArray("messages")
        // system, user, assistant(c0), tool(c0), assistant(c1), tool(c1)
        assertEquals(6, msgs.length())
        assertTrue(msgs.getJSONObject(3).getString("content").contains("1+1 = 2"))
        assertTrue(msgs.getJSONObject(5).getString("content").contains("2+2 = 4"))
        assertEquals("c0", msgs.getJSONObject(3).getString("tool_call_id"))
        assertEquals("c1", msgs.getJSONObject(5).getString("tool_call_id"))
    }

    @Test fun firstRoundToolsFailureDegradesToPromptInjection() {
        enableTools()
        llm.script = { index, request ->
            if (index == 0) throw CloudChat.TransportException(CloudChat.TransportException.Kind.HTTP, httpCode = 400)
            request.partial("answer|||答案")
            "answer|||答案"
        }
        val l = runGenerate("系统", "计算 (12+8)/4")
        assertNull(l.result!!.error)
        assertEquals("answer|||答案", l.result!!.raw)
        assertEquals(2, llm.bodies.size)
        val retry = JSONObject(llm.bodies[1])
        assertFalse("降级后不再发送 tools", retry.has("tools"))
        val msgs = retry.getJSONArray("messages")
        assertEquals(4, msgs.length())
        assertEquals("system", msgs.getJSONObject(0).getString("role"))
        assertTrue(msgs.getJSONObject(0).getString("content").contains("仅提示词模式"))
        assertEquals("system", msgs.getJSONObject(1).getString("role"))
        assertTrue(msgs.getJSONObject(1).getString("content").contains("第三方公开数据"))
        assertEquals("system", msgs.getJSONObject(2).getString("role"))
        assertTrue(msgs.getJSONObject(2).getString("content").contains("算式计算：(12+8)/4 = 5（本机计算）"))
        assertEquals("user", msgs.getJSONObject(3).getString("role"))
        assertEquals("计算 (12+8)/4", msgs.getJSONObject(3).getString("content"))
    }

    @Test fun nonDegradableAndSecondRoundFailuresDoNotRetryAsPrompt() {
        enableTools()
        // 首轮 401：鉴权错误不降级，只发一次
        llm.script = { _, _ -> throw CloudChat.TransportException(CloudChat.TransportException.Kind.HTTP, httpCode = 401) }
        val auth = runGenerate("系统", "计算 1+1")
        assertFalse(auth.result!!.ok)
        assertTrue(auth.result!!.error!!.contains("鉴权失败"))
        assertEquals(1, llm.bodies.size)

        // 第二轮（已有工具轮）400：不降级，不追加提示词请求
        llm.bodies.clear()
        llm.script = { index, request ->
            if (index == 0) {
                request.toolCalls!!.add(call("calc", """{"expr":"1+1"}""", 0, "c0"))
                ""
            } else {
                throw CloudChat.TransportException(CloudChat.TransportException.Kind.HTTP, httpCode = 400)
            }
        }
        val second = runGenerate("系统", "计算 1+1")
        assertFalse(second.result!!.ok)
        assertTrue(second.result!!.error!!.contains("400"))
        assertEquals(2, llm.bodies.size)
        assertEquals("", second.result!!.raw)
        assertEquals(1, second.doneCount.get())
    }

    @Test fun promptModeSendsNoToolsAndInjectsToolResultBeforeUser() {
        enableTools(CloudTools.TOOL_MODE_PROMPT)
        llm.script = { _, request ->
            request.partial("p|||提示")
            "p|||提示"
        }
        val l = runGenerate("系统", "计算 (12+8)/4")
        assertNull(l.result!!.error)
        assertEquals("p|||提示", l.result!!.raw)
        assertEquals(1, llm.bodies.size)
        val body = JSONObject(llm.bodies[0])
        assertFalse("提示词模式不发送 tools", body.has("tools"))
        val msgs = body.getJSONArray("messages")
        assertEquals(4, msgs.length())
        assertTrue(msgs.getJSONObject(0).getString("content").contains("仅提示词模式"))
        assertEquals("system", msgs.getJSONObject(1).getString("role"))
        assertTrue(msgs.getJSONObject(1).getString("content").contains("第三方公开数据"))
        assertEquals("system", msgs.getJSONObject(2).getString("role"))
        val injected = msgs.getJSONObject(2).getString("content")
        assertTrue(injected.contains("算式计算：(12+8)/4 = 5（本机计算）"))
        assertTrue(injected.contains("来源: 本机计算"))
        assertEquals("user", msgs.getJSONObject(3).getString("role"))
        assertEquals("计算 (12+8)/4", msgs.getJSONObject(3).getString("content"))

        // 未命中工具：只注入工具说明，不加工具结果消息
        llm.bodies.clear()
        val l2 = runGenerate("系统", "你好呀")
        val msgs2 = messagesOf(llm.bodies[0])
        assertEquals(2, msgs2.length())
        assertTrue(msgs2.getJSONObject(0).getString("content").contains("仅提示词模式"))
        assertEquals("你好呀", msgs2.getJSONObject(1).getString("content"))
        assertNull(l2.result!!.error)
    }

    @Test fun unknownToolNameGetsUnavailableMessageAndLoopContinues() {
        enableTools()
        llm.script = { index, request ->
            if (index == 0) {
                request.toolCalls!!.add(call("bogus_tool", "{}", 0, "call_x"))
                ""
            } else {
                "a|||b"
            }
        }
        val l = runGenerate("系统", "随便")
        assertEquals("a|||b", l.result!!.raw)
        assertEquals(2, llm.bodies.size)
        val msgs = messagesOf(llm.bodies[1])
        assertEquals("bogus_tool", msgs.getJSONObject(2).getJSONArray("tool_calls").getJSONObject(0).getJSONObject("function").getString("name"))
        val content = msgs.getJSONObject(3).getString("content")
        assertTrue(content.contains("工具不可用或参数无效（bogus_tool）"))
        assertTrue(content.contains("不要编造"))
    }

    @Test fun disabledToolIsNotOfferedAndNotExecuted() {
        enableTools()
        assertTrue(CloudTools.setToolEnabled("calc", false))
        llm.script = { index, request ->
            if (index == 0) {
                request.toolCalls!!.add(call("calc", """{"expr":"1+1"}""", 0, "c0"))
                ""
            } else {
                "a|||b"
            }
        }
        val l = runGenerate("系统", "计算 1+1")
        assertEquals("a|||b", l.result!!.raw)
        val names = toolNames(llm.bodies[0])
        assertEquals(5, names.size)
        assertFalse(names.contains("calc"))
        val msgs = messagesOf(llm.bodies[1])
        val content = msgs.getJSONObject(3).getString("content")
        assertTrue(content.contains("工具不可用或参数无效（calc）"))
    }

    @Test fun toolExecutionFailureIsReportedToModelNotFabricated() {
        enableTools()
        assertTrue(CloudTools.setSourcePref(CloudTools.SOURCE_PREF_DOMESTIC))
        llm.script = { index, request ->
            if (index == 0) {
                request.toolCalls!!.add(call("weather", """{"city":"北京"}""", 0, "w0"))
                ""
            } else {
                "查不到呢|||查不到呢"
            }
        }
        val l = runGenerate("系统", "今天北京天气怎么样")
        assertEquals("查不到呢|||查不到呢", l.result!!.raw)
        assertEquals(2, llm.bodies.size)
        val content = messagesOf(llm.bodies[1]).getJSONObject(3).getString("content")
        assertTrue(content.startsWith("工具查询失败: no-provider"))
        assertTrue(content.contains("用户中文提示: 当前为「仅国内」数据源"))
        assertEquals("仅国内无 Key：工具不得发任何网络请求", 0, tools.urls().size)
    }

    @Test fun stopDuringToolLoopDeliversSingleStoppedResultAndDropsLatePartial() {
        enableTools()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        llm.script = { _, request ->
            request.partial("首段")
            started.countDown()
            release.await(3, TimeUnit.SECONDS)
            // 已 stop：迟到的 partial 必须被丢弃（streamRound 抛 CANCELLED）
            request.partial("迟到字幕")
            ""
        }
        val l = RecordingListener()
        assertTrue(CloudChat.generate("系统", "计算 1+1", l))
        awaitLatch(started, "首轮开始")
        CloudChat.stop()
        release.countDown()
        awaitLatch(l.done, "停止后 onDone")
        awaitIdle()
        assertEquals(1, l.doneCount.get())
        assertEquals("", l.result!!.raw)
        assertEquals("已停止", l.result!!.error)
        assertEquals(listOf("首段"), l.partials.toList())
        assertEquals("停止后不得再发下一轮请求", 1, llm.bodies.size)
    }

    @Test fun switchDuringToolLoopDropsOldCallbacksAndNewRequestUsesNewSession() {
        enableTools()
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        llm.script = { index, request ->
            if (index == 0) {
                started.countDown()
                release.await(3, TimeUnit.SECONDS)
                request.toolCalls!!.add(call("calc", """{"expr":"1+1"}""", 0, "c0"))
                "旧请求回复|||旧"
            } else {
                "新请求回复|||新"
            }
        }
        val old = RecordingListener()
        assertTrue(CloudChat.generate("系统", "计算 1+1", old))
        awaitLatch(started, "首轮开始")
        CloudChat.useOnce("https://api.example.test/v1", "model-b", keyB)
        release.countDown()
        awaitLatch(old.done, "旧请求结束")
        awaitIdle()
        assertEquals(1, old.doneCount.get())
        assertEquals("", old.result!!.raw)
        assertEquals("已停止", old.result!!.error)
        assertEquals("旧请求被作废后不得执行工具或继续下一轮", 1, llm.bodies.size)

        val fresh = runGenerate("系统", "你好")
        assertNull(fresh.result!!.error)
        assertEquals("新请求回复|||新", fresh.result!!.raw)
        assertEquals("model-b", llm.sessions.last().model)
        assertEquals(keyB, llm.sessions.last().token)
    }

    @Test fun keyNeverAppearsInToolLoopBodiesErrorsOrLogs() {
        val logs = Collections.synchronizedList(ArrayList<String>())
        CloudTools.setLogSink { logs.add(it) }
        enableTools()
        assertEquals("", CloudTools.setCity("北京"))
        tools.handler = openMeteoHandler()
        llm.script = { index, request ->
            if (index == 0) {
                request.toolCalls!!.add(call("weather", """{"city":"北京"}""", 0, "w0"))
                ""
            } else {
                "今日は晴れ|||今天晴"
            }
        }
        val l = runGenerate("系统", "今天北京天气怎么样")
        assertNull(l.result!!.error)
        assertEquals("今日は晴れ|||今天晴", l.result!!.raw)
        val allBodies = llm.bodies.joinToString("\n")
        assertFalse(allBodies.contains(keyA))
        assertFalse(allBodies.contains("Bearer"))
        val toolLogs = logs.filter { it.startsWith("cloudllm: tool") }
        assertEquals(1, toolLogs.size)
        assertEquals("cloudllm: tool round=0 name=weather ok=true", toolLogs[0])
        assertFalse("工具循环日志不得含城市/Key", logs.joinToString("\n").contains("北京"))
        assertFalse(logs.joinToString("\n").contains(keyA))
    }

    @Test fun parseRoundHandlesNonStreamToolCallsAndSseDeltas() {
        // 非流式整包 JSON：message.tool_calls（content=null）
        val collector = CloudChat.ToolCallCollector()
        val nonStream = """{"choices":[{"message":{"role":"assistant","content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"weather","arguments":"{\"city\":\"北京\"}"}}]}}]}"""
        val text = CloudChat.parseRound(BufferedReader(StringReader(nonStream)), false, {}, collector)
        assertEquals("", text)
        val merged = collector.merged()
        assertEquals(1, merged.size)
        assertEquals("call_1", merged[0].id)
        assertEquals("weather", merged[0].name)
        assertEquals("""{"city":"北京"}""", merged[0].arguments)

        // 流式 SSE：delta.tool_calls 增量（同一 index 分片合并）
        val sseCalls = buildString {
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"call_2\",\"type\":\"function\",\"function\":{\"name\":\"unit\",\"arguments\":\"{\\\"value\\\":10,\"}}]}}]}\n\n")
            append("data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"function\":{\"arguments\":\"\\\"from\\\":\\\"公里\\\",\\\"to\\\":\\\"英里\\\"}\"}}]}}]}\n\n")
            append("data: [DONE]\n\n")
        }
        val c2 = CloudChat.ToolCallCollector()
        val partials = ArrayList<String>()
        val text2 = CloudChat.parseRound(BufferedReader(StringReader(sseCalls)), true, { partials.add(it) }, c2)
        assertEquals("", text2)
        assertTrue(partials.isEmpty())
        val merged2 = c2.merged()
        assertEquals(1, merged2.size)
        assertEquals("call_2", merged2[0].id)
        assertEquals("unit", merged2[0].name)
        assertEquals("""{"value":10,"from":"公里","to":"英里"}""", merged2[0].arguments)

        // 流式 SSE：纯 content（旧行为不变：partial 累积全文）
        val sseText = "data: {\"choices\":[{\"delta\":{\"content\":\"你好\"}}]}\n\ndata: {\"choices\":[{\"delta\":{\"content\":\"世界\"}}]}\n\ndata: [DONE]\n\n"
        val p3 = ArrayList<String>()
        val text3 = CloudChat.parse(BufferedReader(StringReader(sseText)), true, { p3.add(it) })
        assertEquals("你好世界", text3)
        assertEquals(listOf("你好", "你好世界"), p3)

        // 同一轮 content + tool_calls 混合
        val sseMixed = "data: {\"choices\":[{\"delta\":{\"content\":\"先查\",\"tool_calls\":[{\"index\":0,\"id\":\"call_3\",\"function\":{\"name\":\"calc\",\"arguments\":\"{\\\"expr\\\":\\\"1+1\\\"}\"}}]}}]}\n\ndata: [DONE]\n\n"
        val c4 = CloudChat.ToolCallCollector()
        val p4 = ArrayList<String>()
        val text4 = CloudChat.parseRound(BufferedReader(StringReader(sseMixed)), true, { p4.add(it) }, c4)
        assertEquals("先查", text4)
        assertEquals(listOf("先查"), p4)
        assertEquals("calc", c4.merged()[0].name)

        // 非流式 content（旧行为）
        val plain = """{"choices":[{"message":{"content":"旧回复"}}]}"""
        assertEquals("旧回复", CloudChat.parse(BufferedReader(StringReader(plain)), false) {})

        // 既无内容也无 tool_calls：保持旧语义抛错（FORMAT）
        var threw = false
        try {
            CloudChat.parseRound(BufferedReader(StringReader("""{"choices":[{"message":{"content":""}}]}""")), false, {}, CloudChat.ToolCallCollector())
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)

        // API error 对象：IOException("API error")（旧行为）
        var apiErr = false
        try {
            CloudChat.parse(BufferedReader(StringReader("""{"error":{"message":"x"}}""")), false) {}
        } catch (_: java.io.IOException) {
            apiErr = true
        }
        assertTrue(apiErr)
    }

    @Test fun resetStateForTestsAlsoResetsCloudTools() {
        enableTools()
        assertTrue(CloudTools.isEnabled())
        CloudChat.resetStateForTests()
        assertFalse(CloudTools.isEnabled())
        assertFalse(CloudTools.isPrivacyAccepted())
        assertFalse(CloudChat.enabled)
    }

    // ==================================================================
    // G. IntentRouter 天气（在线且联网工具启用/同意时交给云工具）
    // ==================================================================

    @Test fun intentRouterWeatherDelegatesToCloudOnlyWhenToolsOnline() {
        // 默认（CloudTools 关闭）：保留原有诚实占位
        val offline = IntentRouter.route("今天天气怎么样", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.WEATHER, offline.intent)
        assertTrue(offline.hit)
        assertTrue(offline.zh.contains("看不见"))
        assertEquals("外の様子は見えないのよ。窓の外、自分で見てきなさい。", offline.ja)

        // 仅同意/开启工具但云端未启用：仍占位（本地模型不知道天气）
        enableTools()
        CloudChat.useLocalForTests()
        val local = IntentRouter.route("今天天气怎么样", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.WEATHER, local.intent)
        assertTrue(local.zh.contains("看不见"))

        // 在线（CloudChat 启用）+ 联网工具开启且已同意 → 不抢答，交给云端工具循环
        CloudChat.useOnce("https://api.example.test/v1", "model-a", keyA)
        val online = IntentRouter.route("今天天气怎么样", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.NONE, online.intent)
        assertFalse(online.hit)
        assertEquals("", online.ja)
        assertEquals("", online.zh)
        // 显式参数也可驱动（单测不依赖全局态）
        assertEquals(Intent.NONE, IntentRouter.route("天气怎么样？", ClockSnapshot.at(10, 0), Random(0), weatherViaCloud = true).intent)
        assertEquals(Intent.WEATHER, IntentRouter.route("天气怎么样？", ClockSnapshot.at(10, 0), Random(0), weatherViaCloud = false).intent)
        // 其他意图不受影响：时间仍走本地 0 延迟回复
        val time = IntentRouter.route("现在几点", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.TIME, time.intent)
        assertTrue(time.hit)
        // 关闭联网工具后又恢复占位
        assertTrue(CloudTools.setEnabled(false))
        assertEquals(Intent.WEATHER, IntentRouter.route("今天天气怎么样", ClockSnapshot.at(10, 0), Random(1)).intent)
    }
}
