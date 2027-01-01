package com.livetts.android

import org.junit.Assert.assertEquals
import org.junit.Test
import java.util.TimeZone

/**
 * RC03 时区矩阵自证：报告测试 JVM 实际生效的时区，并在 `-PlivettsTestTz=<ZoneId>`
 * 注入时断言它确实生效（防止"以为切了时区、实际没切"的假证据）。
 */
class Rc03RuntimeTzTest {
    @Test fun reportsActualJvmTimezone() {
        val actual = TimeZone.getDefault().id
        // 打印到测试 stdout（Gradle 写入 test-results XML 的 system-out）
        println("RC03_TEST_JVM_TZ=$actual")
        val expected = System.getProperty("livetts.expectedTz").orEmpty()
        if (expected.isNotEmpty()) {
            assertEquals("测试 JVM 必须真正运行在注入的时区", expected, actual)
        }
    }
}
