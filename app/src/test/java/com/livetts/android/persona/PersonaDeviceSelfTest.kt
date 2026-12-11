package com.livetts.android.persona

import java.io.File

/**
 * 真机抽验入口（**只在测试源码里，不进 APK**）。
 *
 * 为什么要有它：人格层是纯 Kotlin（不 import 任何 `android.*`），所以可以在真机上
 * 脱离 UI 直接跑 —— 用 `app_process` 加一个 dex 就能在真实 ARM 设备上验证路由与解析，
 * 不用等接线、也不用抢 UI 操作。
 *
 * 运行方式（见 docs/persona/A11-NOTES.md 的"真机抽验"一节）：
 * ```
 * adb push a11-persona.jar /data/local/tmp/a11/
 * adb shell app_process -Djava.class.path=/data/local/tmp/a11/a11-persona.jar \
 *     /system/bin com.livetts.android.persona.PersonaDeviceSelfTestKt
 * ```
 *
 * 可选输入（存在就用，不存在就用内置样例）：
 *  - `/data/local/tmp/a11/persona-raw.txt`：一段**真实模型输出**（拿来验 [ReplyParser]）
 *  - `/data/local/tmp/a11/card/lines.json`：真卡的台词库（拿来验 [LineBank]）
 *
 * 刻意**不引用 JUnit**：这个 dex 里只带 persona 包和 kotlin-stdlib，
 * 少一层依赖就少一种在设备上跑不起来的原因。
 */
private var checks = 0
private var failures = 0

private fun check(ok: Boolean, what: String) {
    checks++
    if (!ok) {
        failures++
    }
    println("A11|  ${if (ok) "PASS" else "FAIL"}  $what")
}

private fun section(title: String) {
    println("A11|")
    println("A11|== $title ==")
}

private fun readInput(path: String): String? {
    val f = File(path)
    return if (f.isFile) runCatching { f.readText() }.getOrNull() else null
}

/** 真机抽验主流程。返回非 0 表示有断言失败（app_process 不传回退出码，看日志即可）。 */
fun main(args: Array<String>) {
    val t0 = System.nanoTime()
    println("A11|===== A11 人格层 真机自检 =====")
    println("A11| java=${System.getProperty("java.vm.name")} ${System.getProperty("java.vm.version")}")
    println("A11| os=${System.getProperty("os.name")} arch=${System.getProperty("os.arch")}")
    println("A11| android=${android.os.Build.VERSION.RELEASE} sdk=${android.os.Build.VERSION.SDK_INT} model=${android.os.Build.MODEL}")
    println("A11| args=${args.joinToString(" ")}")

    // ---------------------------------------------- ① 问时间（0 延迟路径）
    section("① 问时间 -> 不进 LLM，直接出日语台词")
    val clock = ClockSnapshot.at(15, 11)
    val time = IntentRouter.route("现在几点", clock, kotlin.random.Random(1))
    println("A11|  input=\"现在几点\" intent=${time.intent.id}")
    println("A11|  ja=\"${time.ja}\"")
    println("A11|  zh=\"${time.zh}\"")
    check(time.intent == Intent.TIME, "现在几点 -> TIME")
    check(!time.hit || time.ja.isNotEmpty(), "TIME 有现成台词")
    check(time.ja.none { it in '0'..'9' }, "TIME 日语侧不含阿拉伯数字（G2P 会丢掉数字）")

    val clockZero = ClockSnapshot.at(12, 0)
    val noon = IntentRouter.route("几点", clockZero, kotlin.random.Random(0))
    println("A11|  12:00 -> ja=\"${noon.ja}\"")
    check(!noon.ja.contains("ゼロ"), "0 分不念「ゼロふん」")

    // ------------------------------------------ ② 设提醒/闹钟意图（分类）
    section("② 设提醒意图 -> 分类命中，只回占位台词（执行交给接线）")
    val reminderTexts = listOf(
        "明天早上八点叫我",
        "明天早上八　点叫我", // 全角空格
        "定一个明天九点的",
        "提醒我喝水",
        "定个闹钟",
        "现在几点？提醒我喝水", // 优先级：TIME 先抢
        "你叫我什么", // 反例：没有时间词 -> 不该命中
    )
    for (text in reminderTexts) {
        val r = IntentRouter.route(text, clock, kotlin.random.Random(0))
        println("A11|  input=\"$text\" -> intent=${r.intent.id} ja=\"${r.ja}\"")
    }
    check(IntentRouter.classify("明天早上八点叫我") == Intent.ALARM, "明天早上八点叫我 -> ALARM")
    check(IntentRouter.classify("明天早上八　点叫我") == Intent.ALARM, "全角空格：明天早上八　点叫我 -> ALARM")
    check(IntentRouter.classify("定一个明天九点的") == Intent.ALARM, "定一个明天九点的 -> ALARM")
    check(IntentRouter.classify("提醒我喝水") == Intent.REMINDER, "提醒我喝水 -> REMINDER")
    check(IntentRouter.classify("定个闹钟") == Intent.ALARM, "定个闹钟 -> ALARM")
    check(IntentRouter.route("现在几点？提醒我喝水", clock, kotlin.random.Random(0)).intent == Intent.TIME, "TIME 优先于技能")
    check(IntentRouter.classify("你叫我什么") == Intent.NONE, "你叫我什么 -> NONE（不误判）")
    check(IntentRouter.hasTimeWord("半　小时"), "hasTimeWord 认得「半　小时」（全角空格）")

    // ------------------------------------------------------ ③ 普通寒暄
    section("③ 普通寒暄 -> 交给 LLM，再用 ReplyParser 解析真实输出")
    val chat = IntentRouter.route("你好呀，今天也要加油哦", clock, kotlin.random.Random(0))
    println("A11|  input=\"你好呀，今天也要加油哦\" intent=${chat.intent.id}（none = 正确，交 LLM）")
    check(chat.intent == Intent.NONE, "寒暄 -> NONE（才轮到 LLM）")

    val rawFromDevice = readInput("/data/local/tmp/a11/persona-raw.txt")
    val raws = ArrayList<String>()
    if (rawFromDevice != null) {
        raws.add(rawFromDevice)
        println("A11|  使用真实模型输出：${rawFromDevice.length} 字符")
    } else {
        println("A11|  没有 /data/local/tmp/a11/persona-raw.txt，用内置样例")
    }
    raws.add("ふん、遅いわよ。|||哼，好慢啊。")
    raws.add("おはよう。元気？|||早上好。你好吗？")
    raws.add("</tool_call> <think>べつに。</think>|||没什么。")
    raws.add("今日はどうでしたか？")
    for (raw in raws) {
        val p = ReplyParser.parse(raw, done = true)
        println("A11|  raw=\"${raw.take(60)}\"")
        println("A11|    -> jp=\"${p.jp}\" zh=\"${p.zh}\" done=${p.done}")
        check(p.jp.isNotEmpty(), "解析出日语台词（raw 前 12 字：${raw.take(12)}）")
        check(!p.jp.contains("|||"), "日语侧不含分隔符")
        check(!p.jp.contains("<"), "日语侧不含模板 token")
    }

    // 流式中途：半句不该被当成完整句
    val partial = ReplyParser.parse("ふん、遅", done = false)
    println("A11|  流式中途 \"ふん、遅\" -> jp=\"${partial.jp}\" 完整句=${ReplyParser.isSentenceComplete(partial.jp)}")
    check(!ReplyParser.isSentenceComplete(partial.jp), "半句不算完整句（不提前送 TTS）")
    check(ReplyParser.isSentenceComplete(ReplyParser.parse("ふん、遅いわ。", done = true).jp), "有句末标点才算完整句")

    // ---------------------------------------------------------- ④ 台词库
    section("④ 台词库（懒加载 + 内置兜底）")
    val cardDir = File("/data/local/tmp/a11/card")
    LineBank.logger = { line -> println("A11|  [lines] $line") }
    if (File(cardDir, "lines.json").isFile) {
        val lt0 = System.nanoTime()
        LineBank.configureCard(cardDir)
        val lines = LineBank.current()
        val ms = (System.nanoTime() - lt0) / 1_000_000
        println("A11|  卡片台词：${lines.size} 条（${ms}ms）source=${LineBank.source()}")
        println("A11|  第一条：key=${lines.first().key} text=${lines.first().text} zh=${lines.first().zh}")
        check(lines.size >= 5, "真卡读出 >=5 条台词")
        check(lines.first().text.isNotEmpty(), "第一条有日语文本")
        val head = LineBank.tapHead(kotlin.random.Random(3))
        val body = LineBank.tapBody(kotlin.random.Random(3))
        println("A11|  轻点头部 -> ${head.key}: ${head.text}")
        println("A11|  轻点身体 -> ${body.key}: ${body.text}")
    } else {
        val builtin = LineBank.current()
        println("A11|  没有 /data/local/tmp/a11/card/lines.json，用内置 ${builtin.size} 条")
        check(builtin.size in 5..10, "内置兜底台词 5~10 条")
    }
    for (line in LineBank.DEFAULT_LINES) {
        check(!TtsText.hasAsciiDigit(line.text), "内置台词无数字：${line.text}")
    }
    LineBank.configure(null)
    LineBank.clear()

    // ------------------------------------------------------ ⑤ TTS 切句
    section("⑤ 送 TTS 的文本切分（40/80）")
    val chunks = TtsText.split("おはよう。元気？早く準備しなさい。")
    println("A11|  chunks=$chunks")
    check(chunks.size == 3, "按句末标点切成 3 段")
    val normalized = TtsText.normalize("\u3000\u3000ふん、\u3000遅いわ。\u3000")
    println("A11|  normalize -> \"$normalized\"")
    check(normalized == "ふん、 遅いわ。", "全角空格/多余空白被压成半角单空格")

    val elapsed = (System.nanoTime() - t0) / 1_000_000
    println("A11|")
    println("A11|===== checks=$checks failures=$failures elapsed=${elapsed}ms =====")
    if (failures > 0) {
        println("A11|RESULT: FAIL")
    } else {
        println("A11|RESULT: OK")
    }
}
