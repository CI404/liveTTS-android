package com.livetts.android.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * [IntentRouter] 的单测（纯 JVM）。
 *
 * 规格依据：PORT §9（9 条意图正则 + hasTimeWord 3 条 + 模板）、§12.2（JS `\s` 含全角空格
 * U+3000，Kotlin 不含 —— 移植最隐蔽的一类偏差）。
 *
 * **重点**：`fullWidthSpace*` 这组用例是 A3 点出的坑。若把 `\s` 原样抄进 Java/Kotlin，
 * 「明天早上八　点叫我」这类带全角空格的 ASR 输出会漏判 → 掉进 LLM → LLM 不知道真实时间，
 * 只能瞎编一个闹钟。
 */
class IntentRouterTest {

    private val chat = "你好呀，今天也要加油哦"

    // ------------------------------------------------------------- TIME

    @Test
    fun timeQueryChinese() {
        val r = IntentRouter.route("现在几点", ClockSnapshot.at(15, 11), Random(1))
        assertEquals(Intent.TIME, r.intent)
        assertOneOf(
            r.ja,
            "今は午後のじゅうごじじゅういっぷんよ。",
            "今はじゅうごじじゅういっぷんよ。そんなこと聞いてどうするの？",
            "今じゅうごじじゅういっぷん。時間くらい自分で見なさいよ。",
        )
        assertOneOf(
            r.zh,
            "现在是下午15点11分。",
            "现在是15点11分。问这个干嘛？",
            "现在15点11分。时间自己看啊。",
        )
    }

    @Test
    fun timeQueryJapaneseAndKana() {
        assertEquals(Intent.TIME, IntentRouter.route("今何時", ClockSnapshot.at(9, 5), Random(1)).intent)
        assertEquals(Intent.TIME, IntentRouter.route("いまなんじ", ClockSnapshot.at(9, 5), Random(1)).intent)
        assertEquals(Intent.TIME, IntentRouter.route("现在的时间", ClockSnapshot.at(9, 5), Random(1)).intent)
    }

    @Test
    fun timePeriodWordFollowsHour() {
        val night = IntentRouter.route("几点", ClockSnapshot.at(3, 0), Random(0))
        assertOneOf(
            night.ja,
            "今は深夜のさんじよ。",
            "今はさんじよ。そんなこと聞いてどうするの？",
            "今さんじ。時間くらい自分で見なさいよ。",
        )
        assertTrue(IntentRouter.route("几点", ClockSnapshot.at(8, 30), Random(0)).ja.contains("午前"))
        assertTrue(IntentRouter.route("几点", ClockSnapshot.at(13, 30), Random(0)).ja.contains("午後"))
        assertTrue(IntentRouter.route("几点", ClockSnapshot.at(20, 30), Random(0)).ja.contains("夜"))
    }

    @Test
    fun timeZeroMinuteHasNoMinuteWord() {
        // 偏差（PORT §9.8 已知瑕疵 1 的建议）：12:00 念成「じゅうにじ」，不是「じゅうにじゼロふん」。
        val clock = ClockSnapshot.at(12, 0)
        repeat(8) { seed ->
            val ja = IntentRouter.route("几点", clock, Random(seed)).ja
            assertFalse("seed=$seed ja=$ja", ja.contains("ゼロ"))
            assertTrue("seed=$seed ja=$ja", ja.contains("じゅうにじ"))
        }
    }

    @Test
    fun timeJapaneseSideNeverContainsAsciiDigits() {
        // G2P 会把阿拉伯数字整段丢掉（PORT §9.3）：日语侧必须全是假名。
        for (hour in 0..23) {
            for (minute in intArrayOf(0, 1, 4, 11, 15, 20, 44, 59)) {
                for (seed in 0..2) {
                    val r = IntentRouter.route("几点", ClockSnapshot.at(hour, minute), Random(seed))
                    assertEquals(Intent.TIME, r.intent)
                    assertFalse(
                        "ja 里出现阿拉伯数字: hour=$hour minute=$minute seed=$seed ja=${r.ja}",
                        r.ja.any { it in '0'..'9' },
                    )
                    // 中文侧允许数字（中文不送日语 G2P）
                    assertTrue(r.zh.isNotEmpty())
                }
            }
        }
    }

    // ------------------------------------------------------------- DATE

    @Test
    fun dateQuery() {
        val clock = ClockSnapshot.at(10, 0, month = 12, dayOfMonth = 25, dayOfWeek = 4)
        val r = IntentRouter.route("明天几号", clock, Random(2))
        assertEquals(Intent.DATE, r.intent)
        assertOneOf(
            r.ja,
            "今日はじゅうにがつにじゅうごにち、木曜日よ。",
            "じゅうにがつにじゅうごにち、木曜日。忘れたの？",
        )
        assertOneOf(r.zh, "今天是12月25日，周四。", "12月25日，周四。忘了？")
        assertFalse(r.ja.any { it in '0'..'9' })
    }

    @Test
    fun dateWeekdayMappingMatchesJsGetDay() {
        // dayOfWeek: 0=日 … 6=土（JS Date.getDay()）。ClockSnapshot.of 的换算也靠这条。
        val expected = arrayOf("日曜日", "月曜日", "火曜日", "水曜日", "木曜日", "金曜日", "土曜日")
        for (wd in 0..6) {
            val r = IntentRouter.route("星期几", ClockSnapshot.at(10, 0, 6, 1, wd), Random(0))
            assertTrue("wd=$wd ja=${r.ja}", r.ja.contains(expected[wd]))
        }
    }

    // ---------------------------------------------------------- WEATHER

    @Test
    fun weatherIsHonestAboutNotSeeingOutside() {
        val r = IntentRouter.route("今天天气怎么样", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.WEATHER, r.intent)
        assertEquals("外の様子は見えないのよ。窓の外、自分で見てきなさい。", r.ja)
        assertEquals("我看不见外面呢。你自己去窗边看一眼吧。", r.zh)
        assertEquals(Intent.WEATHER, IntentRouter.route("何度", ClockSnapshot.at(10, 0), Random(1)).intent)
    }

    // ------------------------------------------------- 四条确定性技能

    @Test
    fun batteryIsClassifiedWithPlaceholder() {
        val r = IntentRouter.route("还有多少电", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.BATTERY, r.intent)
        assertEquals(IntentRouter.PLACEHOLDER_JA, r.ja)
        assertEquals(IntentRouter.PLACEHOLDER_ZH, r.zh)
    }

    @Test
    fun openAppShortCommand() {
        assertEquals(Intent.OPEN_APP, IntentRouter.classify("打开微信"))
        assertEquals(Intent.OPEN_APP, IntentRouter.classify("帮我打开相机"))
        assertEquals(Intent.OPEN_APP, IntentRouter.classify("启动设置"))
    }

    @Test
    fun openAppFullWidthSpace() {
        // JS 的 `\s*` 吃 U+3000；Kotlin 不吃。ASR/输入法会吐全角空格。
        assertEquals(Intent.OPEN_APP, IntentRouter.classify("打开　微信"))
        assertEquals(Intent.OPEN_APP, IntentRouter.classify("帮我　打开　相机"))
        // 反向：Java 的 `\S` 反而包含 U+3000（因为 `\s` 不含它），
        // 如果不显式写 `[^\s\u3000]{1,10}`，这里会误判成命中。
        assertEquals(Intent.NONE, IntentRouter.classify("打开　微信　聊天记录"))
    }

    @Test
    fun openAppStaysNarrow() {
        // 鸿蒙正则对「打开 + 10 字内名字」是放行的，注释说的「打开心结」其实**会被**判成
        // OPEN_APP —— 这是逐字移植后保留的既有行为（执行侧认不出应用名会回兜底台词）。
        assertEquals(Intent.OPEN_APP, IntentRouter.classify("打开心结"))
        // 但不是短命令句的一律不命中：
        assertEquals(Intent.NONE, IntentRouter.classify("你能打开那个东西吗"))
        assertEquals(Intent.NONE, IntentRouter.classify("他打开了话匣子"))
    }

    @Test
    fun alarmKeywordWins() {
        assertEquals(Intent.ALARM, IntentRouter.classify("定个闹钟"))
        assertEquals(Intent.ALARM, IntentRouter.classify("アラーム"))
        assertEquals(Intent.ALARM, IntentRouter.classify("叫我起床"))
    }

    @Test
    fun alarmWithoutKeywordNeedsVerbPlusClock() {
        // ASR 把「闹铃」吃掉后的实测输入
        assertEquals(Intent.ALARM, IntentRouter.classify("定一个明天九点的"))
        assertEquals(Intent.ALARM, IntentRouter.classify("安排一个七点"))
        // 只有「明天」没有钟点 → 不算闹钟（否则「订明天机票」会误判）
        assertEquals(Intent.NONE, IntentRouter.classify("订明天机票"))
    }

    @Test
    fun alarmWakeMeNeedsBothCallAndTime() {
        assertEquals(Intent.ALARM, IntentRouter.classify("明天早上八点叫我"))
        assertEquals(Intent.NONE, IntentRouter.classify("你叫我什么"))
        assertEquals(Intent.ALARM, IntentRouter.classify("八点起こして"))
    }

    @Test
    fun alarmWakeMeFullWidthSpace() {
        // 任务点名的 case。若 `\s` 没补 U+3000，这三条都会漏判。
        assertEquals(Intent.ALARM, IntentRouter.classify("明天早上八　点叫我"))
        assertEquals(Intent.ALARM, IntentRouter.classify("明天早上　八　点　叫我"))
        assertEquals(Intent.ALARM, IntentRouter.classify("明天早上八 点叫我"))
    }

    @Test
    fun alarmVerbPlusClockFullWidthSpace() {
        assertEquals(Intent.ALARM, IntentRouter.classify("定一个　九　点的"))
        // 证明这确实是全角空格的问题：朴素的 Kotlin 正则会漏
        assertFalse(
            Regex("[0-9〇零一二三四五六七八九十]+\\s*[点时點時]").containsMatchIn("定一个　九　点的"),
        )
        assertTrue(IntentRouter.hasTimeWord("九　点"))
    }

    @Test
    fun reminderNeedsExplicitWord() {
        assertEquals(Intent.REMINDER, IntentRouter.classify("提醒我喝水"))
        assertEquals(Intent.REMINDER, IntentRouter.classify("别忘了明天开会"))
        assertEquals(Intent.NONE, IntentRouter.classify("我明天要开会"))
    }

    // ------------------------------------------------------ hasTimeWord

    @Test
    fun hasTimeWordThreePatterns() {
        assertTrue(IntentRouter.hasTimeWord("半小时后"))
        assertTrue(IntentRouter.hasTimeWord("半　小時"))
        assertTrue(IntentRouter.hasTimeWord("八点"))
        assertTrue(IntentRouter.hasTimeWord("八　点"))
        assertTrue(IntentRouter.hasTimeWord("五分钟后"))
        assertTrue(IntentRouter.hasTimeWord("十秒钟"))
        assertTrue(IntentRouter.hasTimeWord("2　时间"))
        assertFalse(IntentRouter.hasTimeWord(chat))
        assertFalse(IntentRouter.hasTimeWord("秒钟"))
    }

    @Test
    fun hasTimeWordHalfHourFullWidthSpace() {
        // 这一条直接钉住「JS \s 含 U+3000」的修正：朴素正则漏，我们的不漏。
        assertFalse(Regex("半\\s*(小时|小時|時間|时间)").containsMatchIn("半　小时"))
        assertTrue(IntentRouter.hasTimeWord("半　小时"))
        assertTrue(IntentRouter.hasTimeWord("半 小时"))
    }

    @Test
    fun fullWidthSpaceEightOClockCase() {
        // 任务里点名的第二个 case：「　八点」。
        // 它本身只含时间词、没有「叫我/起こして」这个触发动词，所以 classify 正确地**不命中**
        // （PORT §9.6：宁可漏判落到 LLM，也不要误判）。它证明的是 hasTimeWord 认得全角空格。
        assertEquals(Intent.NONE, IntentRouter.classify("　八点"))
        assertTrue(IntentRouter.hasTimeWord("　八点"))
        // 加上触发动词后就必须命中：
        assertEquals(Intent.ALARM, IntentRouter.classify("　八点叫我"))
    }

    // ------------------------------------------------------- route 全局

    @Test
    fun emptyInputIsMiss() {
        val r = IntentRouter.route("", ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.NONE, r.intent)
        assertEquals("", r.ja)
        assertEquals("", r.zh)
        assertFalse(r.hit)
        assertEquals(Intent.NONE, IntentRouter.route("   　  ", ClockSnapshot.at(10, 0), Random(1)).intent)
    }

    @Test
    fun plainChatFallsThroughToLlm() {
        val r = IntentRouter.route(chat, ClockSnapshot.at(10, 0), Random(1))
        assertEquals(Intent.NONE, r.intent)
        assertEquals("", r.ja)
        assertFalse(r.hit)
    }

    @Test
    fun timeBeatsAssistantSkills() {
        // 优先级（PORT §9.2）：助手技能故意放最后，不能抢 TIME 的既有说法。
        assertEquals(Intent.TIME, IntentRouter.route("现在几点？提醒我喝水", ClockSnapshot.at(10, 0), Random(0)).intent)
        assertEquals(Intent.DATE, IntentRouter.route("今天几号？定个闹钟", ClockSnapshot.at(10, 0), Random(0)).intent)
        assertEquals(Intent.WEATHER, IntentRouter.route("天气怎么样？还有多少电", ClockSnapshot.at(10, 0), Random(0)).intent)
    }

    @Test
    fun intentIdsMatchHarmony() {
        assertEquals("time", Intent.TIME.id)
        assertEquals("date", Intent.DATE.id)
        assertEquals("weather", Intent.WEATHER.id)
        assertEquals("battery", Intent.BATTERY.id)
        assertEquals("open_app", Intent.OPEN_APP.id)
        assertEquals("reminder", Intent.REMINDER.id)
        assertEquals("alarm", Intent.ALARM.id)
        assertEquals("none", Intent.NONE.id)
    }

    @Test
    fun clockSnapshotConvertsJavaDayOfWeekLikeJsGetDay() {
        val sunday = ClockSnapshot.of(java.time.ZonedDateTime.of(2026, 12, 13, 9, 30, 0, 0, java.time.ZoneId.of("Asia/Shanghai")))
        assertEquals(0, sunday.dayOfWeek)
        assertEquals(12, sunday.month)
        assertEquals(13, sunday.dayOfMonth)
        assertEquals(9, sunday.hour)
        assertEquals(30, sunday.minute)

        val saturday = ClockSnapshot.of(java.time.ZonedDateTime.of(2026, 12, 12, 23, 59, 0, 0, java.time.ZoneId.of("Asia/Shanghai")))
        assertEquals(6, saturday.dayOfWeek)
    }

    private fun assertOneOf(actual: String, vararg expected: String) {
        assertTrue("actual=[$actual] expected one of ${expected.toList()}", actual in expected)
    }
}
