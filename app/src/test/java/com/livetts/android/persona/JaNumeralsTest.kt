package com.livetts.android.persona

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 日语数字读法的全量单测（0~59）。
 *
 * 规格依据：PORT §9.8（`jaNum` / `jaMinute` / `jaHour` 的映射表与进位逻辑，必须逐字）。
 * 为什么必须假名：端侧 G2P 会**整段丢掉阿拉伯数字**（A2 的 G2P 里数字落到 else 分支被
 * 静默丢弃），症状是「文字对但话说不全」。
 *
 * 期望值不是从实现里抄出来的，而是按 `IntentRouter.ets:51-106` 的规则逐条手写：
 *  - `jaNum` 0..99：个位查表；10..19 十位读 `じゅう`；20..99 十位 + `じゅう`。
 *  - `jaMinute`：特殊读 1/6/8/10；个位 3 是 `ぷん`，其余 `ふん`；整十是 `じゅっぷん`；
 *    11~19 十位读单独的 `じゅう`。
 *  - `jaHour`：0/4/7/9 不规则，其余 `jaNum + じ`。
 */
class JaNumeralsTest {

    private val num0to59 = listOf(
        "ゼロ", "いち", "に", "さん", "よん", "ご", "ろく", "なな", "はち", "きゅう", // 0-9
        "じゅう", "じゅういち", "じゅうに", "じゅうさん", "じゅうよん", // 10-14
        "じゅうご", "じゅうろく", "じゅうなな", "じゅうはち", "じゅうきゅう", // 15-19
        "にじゅう", "にじゅういち", "にじゅうに", "にじゅうさん", "にじゅうよん", // 20-24
        "にじゅうご", "にじゅうろく", "にじゅうなな", "にじゅうはち", "にじゅうきゅう", // 25-29
        "さんじゅう", "さんじゅういち", "さんじゅうに", "さんじゅうさん", "さんじゅうよん", // 30-34
        "さんじゅうご", "さんじゅうろく", "さんじゅうなな", "さんじゅうはち", "さんじゅうきゅう", // 35-39
        "よんじゅう", "よんじゅういち", "よんじゅうに", "よんじゅうさん", "よんじゅうよん", // 40-44
        "よんじゅうご", "よんじゅうろく", "よんじゅうなな", "よんじゅうはち", "よんじゅうきゅう", // 45-49
        "ごじゅう", "ごじゅういち", "ごじゅうに", "ごじゅうさん", "ごじゅうよん", // 50-54
        "ごじゅうご", "ごじゅうろく", "ごじゅうなな", "ごじゅうはち", "ごじゅうきゅう", // 55-59
    )

    private val minute0to59 = listOf(
        "ゼロふん", "いっぷん", "にふん", "さんぷん", "よんふん", "ごふん", // 0-5
        "ろっぷん", "ななふん", "はっぷん", "きゅうふん", "じゅっぷん", // 6-10
        "じゅういっぷん", "じゅうにふん", "じゅうさんぷん", "じゅうよんふん", "じゅうごふん", // 11-15
        "じゅうろっぷん", "じゅうななふん", "じゅうはっぷん", "じゅうきゅうふん", // 16-19
        "にじゅっぷん", "にじゅういっぷん", "にじゅうにふん", "にじゅうさんぷん", // 20-23
        "にじゅうよんふん", "にじゅうごふん", "にじゅうろっぷん", "にじゅうななふん", // 24-27
        "にじゅうはっぷん", "にじゅうきゅうふん", // 28-29
        "さんじゅっぷん", "さんじゅういっぷん", "さんじゅうにふん", "さんじゅうさんぷん", // 30-33
        "さんじゅうよんふん", "さんじゅうごふん", "さんじゅうろっぷん", "さんじゅうななふん", // 34-37
        "さんじゅうはっぷん", "さんじゅうきゅうふん", // 38-39
        "よんじゅっぷん", "よんじゅういっぷん", "よんじゅうにふん", "よんじゅうさんぷん", // 40-43
        "よんじゅうよんふん", "よんじゅうごふん", "よんじゅうろっぷん", "よんじゅうななふん", // 44-47
        "よんじゅうはっぷん", "よんじゅうきゅうふん", // 48-49
        "ごじゅっぷん", "ごじゅういっぷん", "ごじゅうにふん", "ごじゅうさんぷん", // 50-53
        "ごじゅうよんふん", "ごじゅうごふん", "ごじゅうろっぷん", "ごじゅうななふん", // 54-57
        "ごじゅうはっぷん", "ごじゅうきゅうふん", // 58-59
    )

    private val hour0to23 = listOf(
        "れいじ", "いちじ", "にじ", "さんじ", "よじ", "ごじ", "ろくじ", "しちじ", // 0-7
        "はちじ", "くじ", "じゅうじ", "じゅういちじ", "じゅうにじ", "じゅうさんじ", // 8-13
        "じゅうよんじ", "じゅうごじ", "じゅうろくじ", "じゅうななじ", "じゅうはちじ", // 14-18
        "じゅうきゅうじ", "にじゅうじ", "にじゅういちじ", "にじゅうにじ", "にじゅうさんじ", // 19-23
    )

    @Test
    fun jaNumCoversZeroToFiftyNine() {
        assertEquals(60, num0to59.size)
        for (n in 0..59) {
            assertEquals("jaNum($n)", num0to59[n], jaNum(n))
        }
    }

    @Test
    fun jaNumSpotChecksFromSpec() {
        assertEquals("ゼロ", jaNum(0))
        assertEquals("じゅう", jaNum(10))
        assertEquals("にじゅう", jaNum(20))
        assertEquals("きゅうじゅうきゅう", jaNum(99))
    }

    @Test
    fun jaMinuteCoversZeroToFiftyNine() {
        assertEquals(60, minute0to59.size)
        for (n in 0..59) {
            assertEquals("jaMinute($n)", minute0to59[n], jaMinute(n))
        }
    }

    @Test
    fun jaMinuteIrregularsFromSpec() {
        assertEquals("いっぷん", jaMinute(1))
        assertEquals("ろっぷん", jaMinute(6))
        assertEquals("はっぷん", jaMinute(8))
        assertEquals("じゅっぷん", jaMinute(10))
        // 11~19 十位读单独的「じゅう」，不能拼成「いちじゅうごふん」：
        assertEquals("じゅうごふん", jaMinute(15))
        // 已知瑕疵（照抄，调用处用 IntentRouter.minutesJa 跳过 0 分）：
        assertEquals("ゼロふん", jaMinute(0))
        // 鸿蒙的个位规则：只有 3 用「ぷん」，所以 4 分是「よんふん」。
        // （AssistantExt 那份实现给的是「よんぷん」，两份在 4/14/24/34/44/54 与整十处不同；
        //  PORT §9.8 要求 TIME/DATE 的调用点统一用 IntentRouter 这一份。）
        assertEquals("よんふん", jaMinute(4))
        assertEquals("にじゅっぷん", jaMinute(20))
    }

    @Test
    fun jaHourCoversZeroToTwentyThree() {
        assertEquals(24, hour0to23.size)
        for (n in 0..23) {
            assertEquals("jaHour($n)", hour0to23[n], jaHour(n))
        }
    }

    @Test
    fun jaHourCoversTwentyFourToFiftyNineByFormula() {
        // 0..23 之外没有不规则读法，一律 jaNum + じ（任务要求 0~59 全量都有定义且不抛异常）。
        for (n in 24..59) {
            assertEquals("jaHour($n)", jaNum(n) + "じ", jaHour(n))
        }
    }

    @Test
    fun numeralsNeverEmitAsciiDigits() {
        for (n in 0..59) {
            assertTrue("jaNum($n)=${jaNum(n)}", jaNum(n).none { it in '0'..'9' })
            assertTrue("jaMinute($n)=${jaMinute(n)}", jaMinute(n).none { it in '0'..'9' })
            assertTrue("jaHour($n)=${jaHour(n)}", jaHour(n).none { it in '0'..'9' })
        }
    }

    @Test
    fun outOfRangeReturnsDigitsInsteadOfThrowing() {
        // 鸿蒙会拼出 `undefined…`；这里宁可读错也不在 TTS 路径上抛异常。
        assertEquals("100", jaNum(100))
        assertEquals("60", jaMinute(60))
        assertEquals("-1", jaNum(-1))
    }

    @Test
    fun minutesJaSkipsZeroMinute() {
        assertEquals("", IntentRouter.minutesJa(0))
        assertEquals("いっぷん", IntentRouter.minutesJa(1))
        assertEquals("じゅうごふん", IntentRouter.minutesJa(15))
    }

    @Test
    fun pad2IsTwoDigits() {
        assertEquals("00", pad2(0))
        assertEquals("05", pad2(5))
        assertEquals("09", pad2(9))
        assertEquals("10", pad2(10))
        assertEquals("59", pad2(59))
    }
}
