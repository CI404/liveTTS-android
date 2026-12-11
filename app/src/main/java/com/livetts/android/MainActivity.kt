package com.livetts.android

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.chat.ChatScreen
import com.livetts.android.live2d.Live2DController
import com.livetts.android.live2d.Live2DView
import com.livetts.android.nativellama.LlamaNative
import com.livetts.android.reminder.ReminderScreen
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.tts.TtsDeviceSelfTest
import com.livetts.android.ui.LivettsTheme
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 首页壳层：证明 Compose 能起、NDK 编出来的 `libllama_jni.so` 能加载并应答。
 *
 * 合并说明（2026-12-11）：
 *  - **A6**：视图层换成 Miuix（MIUI/HyperOS 视觉语言）。只换 composable，
 *    Native 探针、提醒 intent 处理与 [ReminderScheduler] 接线一行未改。
 *  - **A7**：加了「跑 TTS 设备自检（出声）」按钮，按
 *    `docs/tts/kotlin/INTEGRATION.md` §3 的顺序在设备上跑四步并逐行显示结果，
 *    使「算子覆盖 / 数值一致 / 音频非静音」三道门禁不接调试器也能观察。
 *  - **A8**：加了「对话」入口，进入 `chat/ChatScreen.kt`（llama.cpp 流式出词）。
 *    首页只多一个状态位和一个入口，原生探针 / 提醒 / TTS 三块一行未改。
 *
 * 两处刻意为之的写法：
 *  1. 自检按钮不用 `enabled=` 参数，而是在 `onRunSelfTest` 内部用
 *     `selfTestRunning` 早退 —— 少依赖 Miuix `Button` 的可选参数签名，
 *     升级 Miuix 时不易编译失败。
 *  2. 自检输出用普通 `Text` 逐行渲染（字体族不再指定 monospace），
 *     避免依赖 Miuix `Text` 的 `fontFamily` 支持情况。
 */
class MainActivity : ComponentActivity() {

    /** 提醒页是否可见。用 Compose 状态，这样点通知进来的 onNewIntent 也能直接切页 */
    private val showReminder = mutableStateOf(false)

    /** 对话页是否可见（A8：llama.cpp 流式出词） */
    private val showChat = mutableStateOf(false)

    /** 角色形象页是否可见（A10 的 Live2D WebView） */
    private val showLive2D = mutableStateOf(false)

    /** TTS 自检的输出行；由后台线程追加，主线程重组 */
    private val selfTestLines = mutableStateOf<List<String>>(emptyList())
    private val selfTestRunning = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleReminderIntent(intent)
        val report = probeBackend()
        report.forEach { Log.i(TAG, it) }
        setContent {
            LivettsTheme {
                // 二级界面必须自己接管返回键。
                // 用户实测 bug：进二级界面侧滑一下 App 直接退出 —— 因为之前这些"页面"
                // 只是同一 Activity 里的条件渲染，没有任何人消费返回事件，系统就 finish() 了。
                // 首页不拦截，保持系统默认的"退出应用"语义。
                val onSecondary = showChat.value || showReminder.value || showLive2D.value
                BackHandler(enabled = onSecondary) {
                    when {
                        showChat.value -> showChat.value = false
                        showReminder.value -> showReminder.value = false
                        else -> showLive2D.value = false
                    }
                }
                if (showChat.value) {
                    ChatScreen(onBack = { showChat.value = false })
                } else if (showReminder.value) {
                    ReminderScreen(onBack = { showReminder.value = false })
                } else if (showLive2D.value) {
                    Live2DScreen(onBack = { showLive2D.value = false })
                } else {
                    ShellScreen(
                        report = report,
                        onOpenReminder = { showReminder.value = true },
                        onOpenChat = { showChat.value = true },
                        onOpenLive2D = { showLive2D.value = true },
                        selfTestLines = selfTestLines.value,
                        selfTestRunning = selfTestRunning.value,
                        onRunSelfTest = { runTtsSelfTest() },
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleReminderIntent(intent)
    }

    /**
     * 点通知进来时读槽位 key（INTEGRATION.md S7）。
     * key 的取值是 "morning"/"evening"/"custom"；from_reminder=true 表示
     * "用户是点了提醒通知进来的"。这里只做两件事：记一行日志、打开提醒页。
     * TODO(a1): 把这两个值接到页面状态里（提醒页定位到对应槽位 / 首页用语音念出定稿台词）。
     */
    private fun handleReminderIntent(intent: Intent?) {
        val key = intent?.getStringExtra(ReminderScheduler.EXTRA_SLOT_KEY) ?: return
        val fromReminder = intent.getBooleanExtra("livetts.from_reminder", false)
        Log.i("LivettsReminder", "open from reminder: slot=$key fromReminder=$fromReminder")
        showReminder.value = true
    }

    /**
     * TTS 设备自检（A7）：在后台线程按 INTEGRATION.md §3 的顺序跑
     * onnx-only -> g2p -> end-to-end(no audio) -> say(文本)。
     * `say()` 会阻塞到播放结束，不能放主线程；每行结果都追加到界面，
     * 同时由 [TtsDeviceSelfTest] 写进 logcat（TAG=LivettsTts）。
     * 产物：filesDir/tts-selftest.wav（noise_scale=0 基线）与 tts-say.wav（实际播放）。
     */
    private fun runTtsSelfTest() {
        if (selfTestRunning.value) return
        selfTestRunning.value = true
        selfTestLines.value = emptyList()
        Thread({
            var ok = false
            try {
                ok = TtsDeviceSelfTest.run(this) { line ->
                    runOnUiThread { selfTestLines.value = selfTestLines.value + line }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "TTS self-test crashed", t)
                runOnUiThread {
                    selfTestLines.value = selfTestLines.value +
                        "FAIL self-test crashed: ${t.javaClass.simpleName}: ${t.message}"
                }
            } finally {
                val passed = ok
                runOnUiThread {
                    selfTestRunning.value = false
                    if (!passed) {
                        selfTestLines.value = selfTestLines.value + "selftest FAIL (see logcat)"
                    }
                }
            }
        }, "livetts-selftest").start()
    }

    private fun probeBackend(): List<String> {
        val version = runCatching { LlamaNative.version() }
            .getOrElse { unavailable("version", it) }
        val systemInfo = runCatching { LlamaNative.systemInfo() }
            .getOrElse { unavailable("systemInfo", it) }

        return listOf(
            "llama.cpp version = $version",
            "jni library = libllama_jni.so",
            "abi = ${Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"}",
            "device = ${Build.MANUFACTURER} ${Build.MODEL}",
            "android = ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            "backend = $systemInfo",
        )
    }

    private fun unavailable(what: String, error: Throwable): String {
        Log.e(TAG, "native $what failed", error)
        return "UNAVAILABLE (${error.javaClass.simpleName}: ${error.message})"
    }

    private companion object {
        const val TAG = "LivettsShell"
    }
}

@Composable
private fun ShellScreen(
    report: List<String>,
    onOpenReminder: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenLive2D: () -> Unit,
    selfTestLines: List<String>,
    selfTestRunning: Boolean,
    onRunSelfTest: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Scaffold(
        topBar = { SmallTopAppBar(title = "liveTTS") },
        containerColor = colors.surface,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Card(insideMargin = PaddingValues(horizontal = 20.dp, vertical = 18.dp)) {
                Text(
                    text = "liveTTS Android",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "端侧 llama.cpp + ONNX 语音：验证 JNI、TTS 与提醒能力",
                    fontSize = 14.sp,
                    color = colors.onSurfaceVariantSummary,
                    modifier = Modifier.padding(top = 6.dp),
                )
            }

            SmallTitle("提醒")
            Card {
                BasicComponent(
                    title = "角色提醒",
                    summary = "由系统闹钟拉起通知，进程被杀也不影响",
                    onClick = onOpenReminder,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
            }

            SmallTitle("角色形象")
            Card {
                BasicComponent(
                    title = "Live2D 角色",
                    summary = "点角色说话 · 长按进入对话 · 口型随语音驱动",
                    onClick = onOpenLive2D,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
            }

            SmallTitle("对话")
            Card {
                BasicComponent(
                    title = "本地对话（流式出词）",
                    summary = "llama.cpp 端侧推理，显示 prefill / decode / 首字 / RSS",
                    onClick = onOpenChat,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
            }

            SmallTitle("TTS 自检")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "两段式 VITS（text2dur -> mel2wav）/ ONNX Runtime 1.32.0",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Button(
                        onClick = onRunSelfTest,
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text(if (selfTestRunning) "TTS 自检中…" else "跑 TTS 设备自检（出声）")
                    }
                    if (selfTestLines.isNotEmpty()) {
                        HorizontalDivider()
                        selfTestLines.forEach { line ->
                            Text(
                                text = line,
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            }

            SmallTitle("运行环境")
            Card {
                val rows = report.map { line ->
                    val parts = line.split(" = ", limit = 2)
                    parts[0] to parts.getOrElse(1) { "" }
                }
                rows.forEachIndexed { index, (key, value) ->
                    if (index > 0) {
                        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
                    }
                    BasicComponent(title = key, summary = value)
                }
            }

            Button(
                onClick = onOpenReminder,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text("提醒设置")
            }
        }
    }
}

/**
 * 角色形象页：一个铺满屏幕的 Live2D WebView，加一层最薄的 Compose 覆盖层。
 *
 * 为什么这么薄：模型资产 10 MB（`model_data.js` base64 内联），WebView 加载期间
 * 浏览器不绘制页面里的 loading 文案，所以"正在准备"这类状态必须由 Compose 这层显示，
 * 否则用户看到的是白屏/黑屏，会以为 App 坏了。
 *
 * 轻点角色 = 说一句（气泡 + 动作）；长按 = 目前只记录分区，后续接 LLM。
 */
@Composable
private fun Live2DScreen(onBack: () -> Unit) {
    val colors = MiuixTheme.colorScheme
    val controller = remember { mutableStateOf<Live2DController?>(null) }
    val status = remember { mutableStateOf("正在准备 WebView…") }
    val lastTap = remember { mutableStateOf("") }

    Box(modifier = Modifier.fillMaxSize()) {
        Live2DView(
            modifier = Modifier.fillMaxSize(),
            onController = { controller.value = it },
            onPhase = { _, text -> status.value = text },
            onTapZone = { zone ->
                lastTap.value = "轻点 · $zone"
                controller.value?.let { c ->
                    c.playMotion("TapHead", 0)
                    c.say("おはよう、指揮官。", "早上好，指挥官。")
                }
            },
            onLongPressZone = { zone ->
                lastTap.value = "长按 · $zone（LLM 接入后走这里）"
            },
        )

        // 返回按钮：不能只靠手势（虽然 BackHandler 已接管），给一个可见出口
        Button(
            onClick = onBack,
            modifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 16.dp, top = 48.dp),
            colors = ButtonDefaults.buttonColorsPrimary(),
        ) {
            Text("返回")
        }

        // 状态行：加载阶段必须可见，否则用户看到黑屏会以为坏了
        Column(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .padding(start = 16.dp, end = 16.dp, bottom = 40.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(text = status.value, fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
            if (lastTap.value.isNotEmpty()) {
                Text(text = lastTap.value, fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
            }
        }
    }
}
