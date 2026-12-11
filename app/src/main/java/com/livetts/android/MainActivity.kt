package com.livetts.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.chat.ChatScreen
import com.livetts.android.core.ConversationController
import com.livetts.android.core.Live2DSink
import com.livetts.android.core.LlmSession
import com.livetts.android.live2d.Live2DController
import com.livetts.android.live2d.Live2DPhase
import com.livetts.android.live2d.Live2DView
import com.livetts.android.nativellama.LlamaNative
import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import com.livetts.android.reminder.ReminderConfig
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
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 界面的四个层级（A12 按用户意见重排）。
 *
 * ---------------------------------------------------------------------------
 * 信息架构（用户原话：角色界面才是一级，其它设置才该放到 2 到 3 级）
 * ---------------------------------------------------------------------------
 * ```
 * 一级  角色页 Character   全屏 Live2D + 底部输入 + 轻点说话 / 长按进对话
 *   ├─ 二级 对话页 Chat     完整聊天记录（只有字，不出声）
 *   └─ 二级 设置页 Settings  ← 齿轮进入；原来首页那一堆设置卡片全在这
 *            └─ 三级 提醒页 Reminder
 * ```
 *
 * [parent] 是返回目标：`BackHandler` 在二三级把返回键变成"回上一层"，
 * **一级不拦截**，保持系统的"退出 App"语义。这条是 lead 真机实测修过的 bug
 * （侧滑一下直接退出 App），别改回去。
 *
 * 为什么提醒页的父级是设置页：它的唯一入口在设置页（与旧首页一致）。
 * 但"点提醒通知进来"这条路径是例外 —— 那种情况返回应该回角色页，
 * 所以 [reminderParent] 是变量，不是常量。
 */
enum class Screen(val parent: Screen?) {
    /** 一级：角色页（首页） */
    Character(null),

    /** 二级：完整对话 */
    Chat(Character),

    /** 二级：设置（齿轮进入） */
    Settings(Character),

    /** 三级：提醒（从设置页进入） */
    Reminder(Settings),
}

/**
 * 应用壳层：**首页就是角色**。
 *
 * 刻意保留的历史约束（踩过的坑）：
 *  1. 二级/三级界面必须自己接管返回键 —— 之前这些"页面"只是同 Activity 里的条件
 *     渲染，没人消费返回事件，系统就 `finish()` 了，用户看到的是"侧滑直接退出 App"。
 *  2. 原生探针、提醒 intent、TTS 自检一条都没删，只是从首页搬进了设置页。
 *  3. 模型/语音/口型全部走进程级单例（[LlmSession] / [ConversationController]），
 *     界面只读状态、只发命令 —— 切页不该有任何重载（门禁 A）。
 */
class MainActivity : ComponentActivity() {

    /** 当前界面（一级默认角色页） */
    private val screen = mutableStateOf(Screen.Character)

    /** 提醒页的返回目标：设置页进入 → 回设置；点通知进入 → 回角色页 */
    private var reminderParent: Screen = Screen.Settings

    /**
     * 外部注入的一句话（调试通道）。
     *
     * 为什么需要：中文没法用 `adb shell input text` 打进 Compose 输入框（`input text`
     * 只支持 ASCII），而门禁要验「现在几点」「你好」这类中文输入。这里读一个
     * intent extra，走**和用户手打完全相同的链路**（[ConversationController.submit]）。
     * 只在 debuggable 构建里生效，release 包这段是死代码。
     */
    private val pendingChatText = mutableStateOf<String?>(null)

    /** TTS 自检的输出行；由后台线程追加，主线程重组 */
    private val selfTestLines = mutableStateOf<List<String>>(emptyList())
    private val selfTestRunning = mutableStateOf(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleReminderIntent(intent)
        handleDebugIntent(intent)
        installReminderSayProvider()
        val report = probeBackend()
        report.forEach { Log.i(TAG, it) }
        setContent {
            LivettsTheme {
                val current = screen.value
                BackHandler(enabled = current != Screen.Character) {
                    val target = if (current == Screen.Reminder) reminderParent else current.parent
                    Log.i(TAG, "back: $current -> ${target ?: "system"}")
                    if (target != null) screen.value = target
                }
                when (current) {
                    Screen.Character -> CharacterScreen(
                        onOpenChat = { screen.value = Screen.Chat },
                        onOpenSettings = { screen.value = Screen.Settings },
                        pendingText = pendingChatText.value,
                        onPendingTextConsumed = { pendingChatText.value = null },
                    )

                    Screen.Chat -> ChatScreen(onBack = { screen.value = Screen.Character })

                    Screen.Reminder -> ReminderScreen(onBack = { screen.value = reminderParent })

                    Screen.Settings -> SettingsScreen(
                        report = report,
                        onBack = { screen.value = Screen.Character },
                        onOpenReminder = {
                            reminderParent = Screen.Settings
                            screen.value = Screen.Reminder
                        },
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
        handleDebugIntent(intent)
    }

    /**
     * 点通知进来时读槽位 key（INTEGRATION.md S7）。
     * key 的取值是 "morning"/"evening"/"custom"；from_reminder=true 表示
     * "用户是点了提醒通知进来的"。这里只做两件事：记一行日志、打开提醒页。
     */
    private fun handleReminderIntent(intent: Intent?) {
        val key = intent?.getStringExtra(ReminderScheduler.EXTRA_SLOT_KEY) ?: return
        val fromReminder = intent.getBooleanExtra("livetts.from_reminder", false)
        Log.i("LivettsReminder", "open from reminder: slot=$key fromReminder=$fromReminder")
        // 点通知进来的返回目标是角色页（不是设置页）
        reminderParent = Screen.Character
        screen.value = Screen.Reminder
    }

    /**
     * 调试通道（仅 debuggable 构建）。用法（模拟器/真机都行）：
     *
     * ```
     * # 打开某个页面：chat / settings / reminder / character
     * adb shell am start -n com.livetts.android/.MainActivity --es livetts.debug.screen chat
     * # 用一句话驱动端到端链路（等价于在角色页输入框里打字后点发送）
     * adb shell am start -n com.livetts.android/.MainActivity --es livetts.debug.chat 现在几点
     * ```
     *
     * 为什么值得存在：`adb shell input text` 不进中文，而门禁 B/C 的输入是中文；
     * 让它走同一个 [ConversationController.submit]，验的就是真实链路，不是另一个分支。
     */
    private fun handleDebugIntent(intent: Intent?) {
        if (!isDebuggable()) return
        val page = intent?.getStringExtra(EXTRA_DEBUG_SCREEN)
        if (!page.isNullOrBlank()) {
            val target = when (page.trim().lowercase()) {
                "character", "home" -> Screen.Character
                "chat" -> Screen.Chat
                "settings" -> Screen.Settings
                "reminder" -> {
                    reminderParent = Screen.Settings
                    Screen.Reminder
                }
                else -> null
            }
            if (target != null) {
                Log.i(TAG, "debug: open screen=$target")
                screen.value = target
            }
        }
        val text = intent?.getStringExtra(EXTRA_DEBUG_CHAT)
        if (!text.isNullOrBlank()) {
            Log.i(TAG, "debug: submit text=\"$text\"")
            screen.value = Screen.Character
            pendingChatText.value = text
        }
        val reminderKind = intent?.getStringExtra(EXTRA_DEBUG_REMINDER_LINE)
        if (!reminderKind.isNullOrBlank()) {
            Log.i(TAG, "debug: reminder line probe kind=$reminderKind")
            probeReminderLine(reminderKind.trim())
        }
    }

    private fun isDebuggable(): Boolean =
        (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

    // ------------------------------------------------------------------
    // 提醒台词（"生成内容"路径）
    // ------------------------------------------------------------------

    /**
     * 把提醒模块的"人格引擎"接上 [LlmSession]（A12）。
     *
     * **铁律 3：只在用户点「生成内容」时生成一次**。这个 lambda 唯一可能被调用的地方是
     * `ReminderUi.generateContent()`（用户点按钮），保存/响铃路径一行都不会碰它 ——
     * 响铃时进程可能刚被系统拉起，那时连模型都不在内存里，生成是物理上不可能的事。
     *
     * 为什么要在这里注入而不是 `LivettsApp`：`LivettsApp` 在 Application.onCreate 里把它
     * 显式置成 `{ null }`（那是 A4 的占位写法，`reminder/` 只读不能改）。这里在
     * Activity onCreate 覆盖它，注入点仍然是 [ReminderConfig] 这个设计好的位置。
     *
     * 同步/异步：`ReminderConfig.sayProvider` 的类型是 `(String) -> String?`（同步），
     * 但一次生成要几秒，**调用方必须在工作线程上调用**（`ReminderUi.generateContent`
     * 自己的注释也是这个要求）。所以这里对主线程调用做防御：直接返回 null 并打日志，
     * 绝不让 UI 线程阻塞到 ANR。
     */
    private fun installReminderSayProvider() {
        ReminderConfig.sayProvider = { kind ->
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                Log.w(TAG, "sayProvider called on MAIN thread; refusing (would ANR): kind=$kind")
                null
            } else {
                generateReminderLine(kind)
            }
        }
        Log.i(TAG, "reminder sayProvider installed (model=${LlmSession.describe()})")
    }

    /**
     * 生成一句提醒台词，返回 `日本語|||中国語`（提醒槽位的 content 格式）。
     *
     * 台词卡在 30 token 内（与对话同一份 system prompt，所以 A9 的 warm 快照不会被
     * 这次调用作废 —— 两个入口共用一份 system 是刻意的）。
     *
     * @return null = 模型没加载 / 正忙 / 超时 / 生成失败（`ReminderUi` 会回落到内置默认台词）
     */
    private fun generateReminderLine(kind: String): String? {
        val status = LlmSession.status
        if (!status.isLoaded) {
            Log.i(TAG, "reminder line: model not loaded (${LlmSession.describe()})")
            return null
        }
        // 意图型 prompt 用日语短句（与 few-shot 同一分布），要它只说这一句
        val ask = when (kind) {
            "morning" -> "朝の挨拶をひとこと。"
            "evening" -> "寝る前の挨拶をひとこと。"
            else -> "時間になったときのひとこと。"
        }
        val system = PersonaPrompts.buildSystem(PersonaPrompts.DEFAULT_PROMPT)
        val calendar = java.util.Calendar.getInstance()
        val user = PersonaPrompts.buildUser(
            ask,
            PersonaPrompts.buildContext(
                calendar.get(java.util.Calendar.HOUR_OF_DAY),
                calendar.get(java.util.Calendar.MINUTE),
            ),
        )
        val latch = java.util.concurrent.CountDownLatch(1)
        val out = java.util.concurrent.atomic.AtomicReference<String?>(null)
        val t0 = android.os.SystemClock.elapsedRealtime()
        val accepted = LlmSession.generate(system, user, listener = object : LlmSession.GenerateListener {
            override fun onPartial(text: String) = Unit

            override fun onDone(result: LlmSession.GenerateResult) {
                val parsed = ReplyParser.parse(result.raw, done = true)
                if (parsed.jp.isNotEmpty()) {
                    out.set(
                        if (parsed.zh.isNotEmpty()) "${parsed.jp}|||${parsed.zh}" else parsed.jp,
                    )
                }
                latch.countDown()
            }
        })
        if (!accepted) {
            Log.i(TAG, "reminder line: generate refused (${LlmSession.describe()})")
            return null
        }
        val ok = latch.await(REMINDER_LINE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS)
        val ms = android.os.SystemClock.elapsedRealtime() - t0
        if (!ok) {
            Log.w(TAG, "reminder line: timeout after $ms ms, stopping")
            LlmSession.stop()
            return null
        }
        val text = out.get()
        Log.i(TAG, "reminder line kind=$kind ms=$ms content=<<<$text>>>")
        return text
    }

    /**
     * 调试探针：走 `reminder/` 自己的入口 `ReminderUi.generateContent()` 取一句台词。
     * 用来在没有按钮的情况下证明"台词生成这条线是通的"（而不是只在代码里写着）。
     */
    private fun probeReminderLine(kind: String) {
        Thread({
            val slot = com.livetts.android.reminder.ReminderSlot.defaults()
                .firstOrNull { it.key == kind }
                ?: com.livetts.android.reminder.ReminderSlot.defaults().first()
            val pair = com.livetts.android.reminder.ReminderUi.generateContent(
                slot,
                ReminderConfig.sayProvider,
            )
            Log.i(
                TAG,
                "reminder-line probe: kind=${slot.key} content=<<<${pair.first}>>> source=${pair.second}",
            )
        }, "livetts-reminder-line").start()
    }

    /**
     * TTS 设备自检（A7）：在后台线程按 INTEGRATION.md §3 的顺序跑
     * onnx-only -> g2p -> end-to-end(no audio) -> say(文本)。
     * `say()` 会阻塞到播放结束，不能放主线程；每行结果都追加到界面（现在在设置页），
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
        const val EXTRA_DEBUG_SCREEN = "livetts.debug.screen"
        const val EXTRA_DEBUG_CHAT = "livetts.debug.chat"
        const val EXTRA_DEBUG_REMINDER_LINE = "livetts.debug.reminderline"

        /**
         * 提醒台词最多等 120 s。
         *
         * 真机 4B 一轮 30 token 是 3~10 s；这里给到 120 s 是因为**模拟器**上
         * 2B + 软件 WebGL 的 Live2D 同机会把 decode 拖到 ~5 s/token（实测），
         * 30 token 就可能逼近一分钟。调用方本来就必须在工作线程调用（见上方注释），
         * 所以放大超时只是"最坏情况下多等一会儿"，不会阻塞 UI。
         */
        const val REMINDER_LINE_TIMEOUT_MS = 120_000L
    }
}

// =====================================================================
// 一级：角色页
// =====================================================================

/**
 * 角色页 = 应用首页：**全屏 Live2D + 底部一行矮输入**。
 *
 * 为什么把对话输入放在角色页而不是只跳对话页：用户玩的是"角色伴侣"，
 * 边说边看她动嘴才是主场景；对话页只是"完整记录/复制文本"的辅助视图。
 *
 * 轻点角色 = 从台词库随机说一句（气泡 + 动作 + TTS + 口型）；
 * 长按角色 = 进完整对话页（长按已在 JS 侧区分了头/身体两个 zone）。
 */
@Composable
private fun CharacterScreen(
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
    pendingText: String?,
    onPendingTextConsumed: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val controller = remember { mutableStateOf<Live2DController?>(null) }
    var phase by remember { mutableStateOf(Live2DPhase.INIT) }
    var phaseText by remember { mutableStateOf("正在准备 WebView…") }
    var stageText by remember { mutableStateOf("") }
    var modelText by remember { mutableStateOf(modelLine(LlmSession.status)) }
    var draft by remember { mutableStateOf("") }

    // 界面回调的唯一入口：气泡/状态/动作/口型都从这里落到 Live2D
    val sink = remember {
        Live2DSink(controller = { controller.value }) { text -> stageText = text }
    }

    DisposableEffect(Unit) {
        ConversationController.sink = sink
        // 进页面就把两件重活排到后台（幂等）：
        //  - 模型：用户随时可能打字，越早加载越好（切页不会重载，见 LlmSession）
        //  - TTS ：115 MB ORT 会话，第一次说话前打开好，避免首句等 2 s
        LlmSession.ensureLoaded(context)
        ConversationController.warmVoice(context)
        Log.i(TAG, "character page opened: ${LlmSession.describe()} / ${ConversationController.describeVoice()}")
        onDispose {
            if (ConversationController.sink === sink) {
                ConversationController.sink = null
            }
        }
    }

    // 模型状态（跨页共享的进程级状态）
    DisposableEffect(Unit) {
        val off = LlmSession.addObserver { modelText = modelLine(it) }
        onDispose { off() }
    }

    // 调试（仅 debuggable）：每 2 s 把口型轨迹打一行 logcat。
    // 门禁 C/D 要证明「startLipSync 之后 ParamMouthOpenY 真的有变化」，而
    // `window.vits` 只写不读（见 assets/live2d/probe.js 文件头），唯一通道就是
    // probe.js 的 drain()：它返回 lip.min/max/samples + calls.startLipSync 计数。
    DisposableEffect(Unit) {
        val debuggable =
            (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        if (!debuggable) {
            return@DisposableEffect onDispose { }
        }
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                controller.value?.drainLipTrace { json -> Log.i(TAG, "LIPTRACE $json") }
                handler.postDelayed(this, 2_000)
            }
        }
        handler.postDelayed(tick, 2_000)
        onDispose { handler.removeCallbacks(tick) }
    }

    // 调试通道注入的一句话：与手打输入走同一条链路
    LaunchedEffect(pendingText) {
        val text = pendingText ?: return@LaunchedEffect
        onPendingTextConsumed()
        Log.i(TAG, "submit from debug channel: $text")
        ConversationController.submit(context, text)
    }

    /**
     * 发送：清空输入框 → 交给 [ConversationController]。
     *
     * 输入框与"她正在说话"解耦：这里不等待、不阻塞。忙的时候 controller 自己会
     * 说「上一条还没说完」（走到 [Live2DSink.status]），输入框立刻可再次输入。
     */
    fun sendText() {
        val text = draft.trim()
        if (text.isEmpty()) {
            stageText = "先打一句…"
            return
        }
        draft = ""
        Log.i(TAG, "send: $text")
        ConversationController.submit(context, text)
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Live2DView(
            modifier = Modifier.fillMaxSize(),
            hint = "full",
            onController = { controller.value = it },
            onPhase = { p, text ->
                phase = p
                phaseText = text
            },
            onTapZone = { zone ->
                Log.i(TAG, "tap zone=$zone")
                // head / body 两个 zone 用不同的台词池与动作组（LineBank 契约）
                ConversationController.tapSpeak(context, head = zone != "body")
            },
            onLongPressZone = { zone ->
                Log.i(TAG, "long-press zone=$zone -> chat")
                onOpenChat()
            },
        )

        // 右上角入口：对话（二级）+ 设置（二级）。角色页是一级，没有返回键。
        Row(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 40.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            TextButton(
                text = "对话",
                onClick = onOpenChat,
                minWidth = 0.dp,
                minHeight = 32.dp,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
            )
            TextButton(
                text = "设置",
                onClick = onOpenSettings,
                minWidth = 0.dp,
                minHeight = 32.dp,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
            )
        }

        // 底部：两行小字（模型 / 这一轮的阶段）+ 一行矮输入
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = modelText,
                fontSize = 11.sp,
                color = colors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (phase != Live2DPhase.READY) {
                Text(
                    text = phaseText,
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (stageText.isNotEmpty()) {
                Text(
                    text = stageText,
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth().height(INPUT_HEIGHT),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    modifier = Modifier
                        .weight(1f)
                        .height(INPUT_HEIGHT)
                        .background(colors.surfaceVariant, RoundedCornerShape(22.dp))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f).height(INPUT_HEIGHT),
                        textStyle = TextStyle(fontSize = 15.sp, color = colors.onSurface),
                        singleLine = true,
                        cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { sendText() }),
                        decorationBox = { inner ->
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (draft.isEmpty()) {
                                    Text(
                                        text = "和她说点什么…",
                                        fontSize = 15.sp,
                                        color = colors.onSurfaceVariantSummary,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                }
                Spacer(Modifier.width(8.dp))
                Button(
                    onClick = { sendText() },
                    modifier = Modifier.width(64.dp).height(INPUT_HEIGHT),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("发送", fontSize = 14.sp)
                }
            }
        }
    }
}

// =====================================================================
// 二级：设置页（原首页的卡片全部搬到这里）
// =====================================================================

/**
 * 设置页：提醒入口、本地模型、TTS 自检、运行环境。
 *
 * 这四张卡是原来首页 [ShellScreen] 的全部内容，一张没丢，只是不再挡在角色前面。
 * 模型相关操作（加载/卸载/重新扫描）也放在这里 —— 普通用户不需要碰，出问题时才来。
 */
@Composable
private fun SettingsScreen(
    report: List<String>,
    onBack: () -> Unit,
    onOpenReminder: () -> Unit,
    selfTestLines: List<String>,
    selfTestRunning: Boolean,
    onRunSelfTest: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    var status by remember { mutableStateOf(LlmSession.status) }

    DisposableEffect(Unit) {
        val off = LlmSession.addObserver { status = it }
        onDispose { off() }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "设置",
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = "返回",
                            modifier = Modifier.rotate(180f).size(14.dp),
                        )
                    }
                },
            )
        },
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

            SmallTitle("本地模型")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(modelLine(status), fontSize = 13.sp)
                    val path = status.modelPath
                    if (path != null) {
                        Text(
                            text = path,
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (status.info.isNotEmpty()) {
                        Text(
                            text = status.info,
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (status.hint.isNotEmpty()) {
                        Text(text = status.hint, fontSize = 11.sp, color = colors.error)
                    }
                    Text(
                        text = "加载耗时 ${status.loadMs} ms · 本进程加载 ${status.loadCount} 次 · " +
                            "RSS ${status.rssMb} MB" +
                            if (status.generating) " · 生成中" else "",
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = ConversationController.describeVoice(),
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { LlmSession.ensureLoaded(context, force = true) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColorsPrimary(),
                        ) {
                            Text(if (status.state == LlmSession.State.LOADING) "加载中…" else "重新加载", fontSize = 13.sp)
                        }
                        Button(
                            onClick = { LlmSession.free() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("卸载模型", fontSize = 13.sp)
                        }
                    }
                }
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
                onClick = onBack,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary(),
            ) {
                Text("回到角色页")
            }
        }
    }
}

// =====================================================================
// 共用
// =====================================================================

private fun modelLine(status: LlmSession.Status): String = when (status.state) {
    LlmSession.State.NEW -> "模型：还没检查"
    LlmSession.State.NO_MODEL -> "模型：没找到 .gguf（去设置页看该放哪）"
    LlmSession.State.LOADING -> "模型：加载中…（2B 在模拟器上十几秒）"
    LlmSession.State.READY ->
        "模型：已加载 ${status.modelName} ${status.modelMb} MB · 常驻（切页不卸载）"
    LlmSession.State.FAILED -> "模型加载失败：${status.error}"
}

/** 单行输入高度：44 dp = Android 触摸目标下限，明显比之前的 56+ dp 输入区矮。 */
private val INPUT_HEIGHT = 44.dp

private const val TAG = "LivettsShell"
