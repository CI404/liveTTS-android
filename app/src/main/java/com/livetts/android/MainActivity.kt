package com.livetts.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.livetts.android.chat.ChatScreen
import com.livetts.android.core.ConversationController
import java.io.File
import com.livetts.android.core.CloudChat
import com.livetts.android.core.CardStore
import com.livetts.android.core.FollowUp
import com.livetts.android.core.FollowUpCoordinator
import com.livetts.android.core.Live2DSink
import com.livetts.android.core.LlmSession
import com.livetts.android.core.SpeechInput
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

/** Character hosts a persistent Live2D view. Libraries return to their caller. */
enum class Screen(val parent: Screen?) {
    /** 一级：角色页（首页） */
    Character(null),

    /** 二级：完整对话 */
    Chat(Character), Space(Character),

    /** 二级：设置（齿轮进入） */
    Settings(Character), Cards(Character), Models(Character),

    /** 三级：隐私与协议（设置页入口） */
    Legal(Settings),

    /** 三级：模式设置（设置页入口） */
    ModeSettings(Settings),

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

/** 本机系统语音识别不可用时的引导（用户选"用键盘自带的语音输入"，零代码方案）。 */
internal const val KEYBOARD_MIC_HINT =
    "这台手机的系统语音识别用不了；点输入框，用键盘上的麦克风键说话。"
class MainActivity : ComponentActivity() {

    /** 当前界面（一级默认角色页） */
    private val screen = mutableStateOf(Screen.Character)

    /**
     * 首次引导（DS-13）：
     *  - [forceOnboarding]：强制显示引导（设置页「首次引导」/ 调试 intent）；为 true 时系统返回键只关闭引导。
     *  - [debugBypassGate]：仅 debuggable 调试 intent 使用 —— 本次运行跳过首启门（旧自动化脚本兼容）。
     *  - [gateEpoch]：调试 `livetts.debug.gate reset` 清掉同意/引导记录后递增，让组合重新读取首启状态。
     *  - [legalInitialDoc]：调试直接打开某份法律全文（privacy / agreement）。
     */
    private val forceOnboarding = mutableStateOf(false)
    private val debugBypassGate = mutableStateOf(false)
    private val gateEpoch = mutableStateOf(0)
    private val legalInitialDoc = mutableStateOf<String?>(null)

    /** 常驻 Live2D 的控制器（composition 的 onController 里写入；调试通道用） */
    @Volatile
    private var live2dController: Live2DController? = null

    /** 提醒页的返回目标：设置页进入 → 回设置；点通知进入 → 回角色页 */
    private var spaceParent=Screen.Character
    private val spaceEntry=mutableStateOf(com.livetts.android.space.Entry())
    private val spaceSession=mutableStateOf(0L)
    private fun openSpace(entry:com.livetts.android.space.Entry=com.livetts.android.space.Entry()) {
        spaceParent=if(screen.value==Screen.Chat) Screen.Chat else Screen.Character
        spaceEntry.value=entry
        spaceSession.value++
        screen.value=Screen.Space
    }
    @Suppress("DEPRECATION")
    private fun handleSpace(i:Intent?) {
        if(i==null) return
        when(i.action) {
            "com.livetts.android.PLAN" -> openSpace()
            "com.livetts.android.FOCUS" -> openSpace(com.livetts.android.space.Entry(1))
            Intent.ACTION_SEND -> when {
                i.type=="text/plain" -> i.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()?.take(1000)?.let {
                    openSpace(com.livetts.android.space.Entry(text=it))
                }
                i.type?.startsWith("image/")==true -> i.getParcelableExtra<android.net.Uri>(Intent.EXTRA_STREAM)
                    ?.takeIf { it.scheme=="content" }?.let {openSpace(com.livetts.android.space.Entry(3,image=it))}
            }
        }
    }
    private var libraryParent = Screen.Character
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
        // edge-to-edge：窗口尺寸不随键盘变化（否则 Live2D WebView 会被重排、画面跳动）。
        // 键盘让位靠底部输入条的 imePadding()，见 CharacterOverlay / ChatScreen。
        // The app uses a dark canvas even when Android is in light mode.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        handleReminderIntent(intent)
        handleDebugIntent(intent)
        handleSpace(intent)
        installReminderSayProvider()
        // 生成期间保持动画（用户反馈"思考中人物定住"）：默认 20fps 降帧，可在设置里改回暂停
        run {
            val keep = getSharedPreferences("live2d_render", MODE_PRIVATE)
                .getBoolean("gen_keep_anim", true)
            ConversationController.setKeepAnimatingDuringGeneration(keep)
            Log.i(TAG, "gen keep animating at boot: $keep")
        }
        // AND-V3-007：恢复「对话情绪跟随」本机开关（默认关闭）
        ConversationController.initTurnMood(this)
        // 启动时把上次选中的角色卡应用上（台词库 + 人格）；没有 active 卡就是内置
        val restoredCard = CardStore.applyActive(this)
        Log.i(TAG, "active card at boot: ${restoredCard?.id ?: "builtin"}")
        val report = probeBackend()
        report.forEach { Log.i(TAG, it) }
        setContent {
            LivettsTheme {
                var ready by remember { mutableStateOf(CloudChat.restored) }
                if(!ready) {
                    LaunchedEffect(Unit) {
                        // 启动恢复云端配置；**未同意隐私政策时**立即降级为本地：
                        // 云端对话不自动启用（已保存的配置仍加密保留），在线语音识别强制仅离线。
                        val degraded = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                            CloudChat.restore(applicationContext)
                            var cloudDegraded = false
                            if (!PrivacyConsent.isAgreed(applicationContext)) {
                                if (CloudChat.enabled) {
                                    runCatching { CloudChat.useLocal(applicationContext) }
                                        .onFailure { Log.w(TAG, "privacy gate: useLocal failed: ${it.message}") }
                                    cloudDegraded = !CloudChat.enabled
                                }
                                runCatching {
                                    SpeechInput.setOfflineOnly(applicationContext, true)
                                    SpeechInput.setAllowOnline(applicationContext, false)
                                }.onFailure { Log.w(TAG, "privacy gate: asr offline failed: ${it.message}") }
                            }
                            cloudDegraded
                        }
                        ready=true
                        if (degraded) android.widget.Toast.makeText(applicationContext,
                            "隐私政策尚未同意：已停用云端对话，仅使用本地模式。", android.widget.Toast.LENGTH_LONG).show()
                        if(CloudChat.failed) android.widget.Toast.makeText(applicationContext,
                            "云端设置无法读取，已切回本地。请在设置中重新配置。",android.widget.Toast.LENGTH_LONG).show()
                    }
                    return@LivettsTheme
                }
                // ---- 首启门（DS-13）：未完成首次引导 / 政策版本变更 / 设置页重看 ----
                val appCtx = applicationContext
                var onboarded by remember(gateEpoch.value) {
                    mutableStateOf(PrivacyConsent.isOnboardingDone(appCtx))
                }
                var staleConsent by remember(gateEpoch.value) {
                    mutableStateOf(onboarded && PrivacyConsent.needsReconsent(appCtx))
                }
                if (forceOnboarding.value || (!onboarded && !debugBypassGate.value) || staleConsent) {
                    if (forceOnboarding.value) {
                        BackHandler { forceOnboarding.value = false }
                    }
                    OnboardingFlow(
                        replay = onboarded,
                        staleConsent = staleConsent && !forceOnboarding.value,
                        onFinished = { notice ->
                            onboarded = true
                            staleConsent = false
                            forceOnboarding.value = false
                            if (!notice.isNullOrBlank()) {
                                android.widget.Toast.makeText(appCtx, notice, android.widget.Toast.LENGTH_LONG).show()
                            }
                        },
                    )
                    return@LivettsTheme
                }
                val current = screen.value
                var active by remember { mutableStateOf(restoredCard) }
                val stateHolder = androidx.compose.runtime.saveable.rememberSaveableStateHolder()
                val context = LocalContext.current
                val sessionKey=spaceSession.value
                LaunchedEffect(sessionKey) {
                    if(sessionKey>0) stateHolder.removeState("space-"+(sessionKey-1))
                }
                val parent = when (current) {
                    Screen.Space -> spaceParent
                    Screen.Reminder -> reminderParent
                    Screen.Cards, Screen.Models -> libraryParent
                    else -> current.parent
                }
                fun openLibrary(page: Screen) {
                    libraryParent = current
                    screen.value = page
                }
                val saveKey = remember(current,spaceSession.value) {
                    if (current == Screen.Character || current == Screen.Chat)
                        current.name + ":" + CardStore.activeId(context)
                    else if(current==Screen.Space) "space-"+spaceSession.value else current.name
                }

                // 二级/三级返回上一级；一级（角色页）不拦截，交给系统（退出 App 语义）。
                BackHandler(enabled = current != Screen.Character) {
                    val target = parent
                    Log.i(TAG, "back: $current -> ${target ?: "system"}")
                    if (target != null) screen.value = target
                }

                // ---- 常驻的 Live2D 层（A12 结构性修复）----
                // 它**不能**放进 CharacterScreen：页面切换会让 composable 离开组合树，
                // WebView 被销毁 → 回来重新解析 10 MB model_data.js，用户看到的是
                // "怎么又要加载模型"。所以这里是整个 Activity 唯一的一份，永久存在；
                // 各个页面都是盖在它上面的覆盖层。
                var live2d by remember { mutableStateOf<Live2DController?>(null) }
                var phase by remember { mutableStateOf(Live2DPhase.INIT) }
                var phaseText by remember { mutableStateOf("正在准备 WebView…") }
                var stageText by remember { mutableStateOf("") }

                // 模型状态（角色页常驻提示条用）：NO_MODEL 时提示"还差一个本地模型"，
                // 加载成功（READY/LOADING/FAILED 都不是 NO_MODEL）后自动消失。
                val llmState = remember { mutableStateOf(LlmSession.status.state) }
                DisposableEffect(Unit) {
                    val off = LlmSession.addObserver { s -> llmState.value = s.state }
                    onDispose { off() }
                }

                val sink = remember {
                    Live2DSink(controller = { live2d }) { text -> stageText = text }
                }

                DisposableEffect(Unit) {
                    ConversationController.sink = sink
                    // 两件重活只在这一层排一次（幂等）：模型与 TTS 都是进程级单例
                    if (!CloudChat.enabled) LlmSession.ensureLoaded(context)
                    ConversationController.warmVoice(context)
                    Log.i(
                        TAG,
                        "activity content up: ${LlmSession.describe()} / " +
                            ConversationController.describeVoice(),
                    )
                    onDispose {
                        if (ConversationController.sink === sink) {
                            ConversationController.sink = null
                        }
                    }
                }

                // 不在角色页时暂停 Live2D 渲染：否则对话页/设置页背后还在空转烧 CPU
                // （这正是 decode 变慢的元凶之一）。回到角色页恢复；生成中则由
                // ConversationController 自己的"生成暂停"继续压着。
                var resumed by remember { mutableStateOf(false) }
                DisposableEffect(Unit) {
                    val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                            resumed = true
                            ConversationController.setUiHidden(screen.value != Screen.Character)
                        }
                        if (event == androidx.lifecycle.Lifecycle.Event.ON_PAUSE) {
                            resumed = false
                            // 应用进入后台：暂停 WebView/渲染与跟进状态，释放语音监听
                            ConversationController.setUiHidden(true)
                            SpeechInput.destroy()
                        }
                    }
                    lifecycle.addObserver(observer)
                    onDispose { lifecycle.removeObserver(observer) }
                }
                LaunchedEffect(resumed, current, active?.id, phase) {
                    if (resumed && current == Screen.Character && phase == Live2DPhase.READY) {
                        kotlinx.coroutines.delay(1800)
                        // RC04 DS-15：主动关怀（ProactiveRuntime）默认开启时段问候时由 60s 循环统一负责；
                        // 旧 Companion.greetings 仅在 Proactive 问候关闭时保留，避免双问候。
                        if (!ProactiveRuntime.config(context).greetingEnabled) {
                            ConversationController.greet(context,active?.id)
                        }
                    }
                }
                LaunchedEffect(current) {
                    ConversationController.setUiHidden(current != Screen.Character)
                }

                // ---- AND-V3-008：B3 角色主动跟进任务（仅前台、60s 一次）----
                // sessionId 每次回到前台都变化，配合持久化的 lastTriggeredAt 防止重启/回前台重复提醒
                LaunchedEffect(resumed) {
                    if (!resumed) return@LaunchedEffect
                    val sessionId = android.os.SystemClock.elapsedRealtime()
                    kotlinx.coroutines.delay(3_000)
                    while (isActive && resumed) {
                        val appCtx = applicationContext
                        val (tasks, focusActive) = withContext(kotlinx.coroutines.Dispatchers.IO) {
                            val space = com.livetts.android.space.SpaceStore(appCtx)
                            val rows = space.items()
                            val list = rows.filter { !it.note && !it.done }.map {
                                FollowUp.Task(it.id, it.title, it.due, it.done, it.note)
                            }
                            list to space.focus().active
                        }
                        // 状态每次检查都实时重读（audit DS-03：切页后不得读过期快照）
                        val state = FollowUp.State(
                            // 内置角色（activeId==null）用稳定 id ".builtin"，B3 才可在内置角色上授权/触发
                            activeCardId = FollowUpCoordinator.activeCardKey(appCtx),
                            foreground = true,
                            busy = ConversationController.busy || ConversationController.voiceBusy,
                            speaking = ConversationController.voiceBusy,
                            recording = SpeechInput.listening,
                            focus = focusActive,
                            panel = screen.value != Screen.Character,
                            sessionId = sessionId,
                            drafting = ConversationController.composerDrafting,
                            modelLoading = LlmSession.status.state == LlmSession.State.LOADING,
                            switchingCard = ConversationController.switchingCard,
                        )
                        withContext(kotlinx.coroutines.Dispatchers.IO) {
                            FollowUpCoordinator.check(appCtx, state, tasks)
                            // RC04 DS-15：主动关怀与 B3 跟进共用同一 60s 前台循环/门集；
                            // 命中后 ProactiveRuntime 自己在主线程 sayProactive 上屏+朗读。
                            ProactiveRuntime.check(
                                appCtx,
                                com.livetts.android.core.Proactive.Input(
                                    foreground = true,
                                    busy = ConversationController.busy || ConversationController.voiceBusy,
                                    speaking = ConversationController.voiceBusy,
                                    recording = SpeechInput.listening,
                                    focus = focusActive,
                                    panel = screen.value != Screen.Character,
                                    drafting = ConversationController.composerDrafting,
                                    modelLoading = LlmSession.status.state == LlmSession.State.LOADING,
                                    switchingCard = ConversationController.switchingCard,
                                ),
                                lang = "zh",
                                cardId = FollowUpCoordinator.activeCardKey(appCtx),
                                trigger = com.livetts.android.core.Proactive.TRIGGER_TIMER,
                            )
                        }
                        kotlinx.coroutines.delay(60_000)
                    }
                }

                // 调试（仅 debuggable）：每 2 s 把口型轨迹打一行 logcat（门禁 D/C 取证用）
                DisposableEffect(Unit) {
                    val debuggable =
                        (context.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    if (!debuggable) return@DisposableEffect onDispose { }
                    val handler = android.os.Handler(android.os.Looper.getMainLooper())
                    val tick = object : Runnable {
                        override fun run() {
                            live2d?.drainLipTrace { json -> Log.i(TAG, "LIPTRACE $json") }
                            handler.postDelayed(this, 2_000)
                        }
                    }
                    handler.postDelayed(tick, 2_000)
                    onDispose { handler.removeCallbacks(tick) }
                }

                // 调试通道注入的一句话：与手打输入走同一条链路
                LaunchedEffect(pendingChatText.value) {
                    val text = pendingChatText.value ?: return@LaunchedEffect
                    pendingChatText.value = null
                    Log.i(TAG, "submit from debug channel: $text")
                    ConversationController.submit(context, text)
                }

                Box(modifier = Modifier.fillMaxSize()) {
                    val scene = active?.takeIf { it.live2dEntry == null && it.avatarType != null }
                    androidx.compose.runtime.key(active?.id, scene?.avatarType) {
                    Live2DView(
                        scene = scene,
                        modifier = Modifier.fillMaxSize().statusBarsPadding().padding(top = 54.dp),
                        hint = "full",
                        onController = { c ->
                            live2d = c
                            live2dController = c
                            // Phase 2：如果上次选的是角色卡，页面就绪后把卡内模型换上去
                            // （controller 内部有"就绪前排队"，这里调用不会丢）
                            val selected = active
                            if (selected != null && selected.live2dEntry != null) {
                                Log.i(TAG, "boot: reload card model ${selected.id}/${selected.live2dEntry}")
                                c.reloadModelFromCard(
                                    selected.id,
                                    selected.live2dEntry,
                                    hint = "full",
                                ) { ok -> Log.i(TAG, "boot card model reload: $ok") }
                            }
                        },
                        onPhase = { p, text ->
                            if (p == Live2DPhase.READY) ConversationController.applyRenderMode(force = true)
                            phase = p
                            phaseText = text
                        },
                        onTapZone = { zone ->
                            Log.i(TAG, "tap zone=$zone")
                            ConversationController.tapSpeak(context, head = zone != "body")
                        },
                        onLongPressZone = { zone ->
                            // 长按 = 和角色互动（不导航！）。
                            // 用户明确否掉了"长按进对话"：完整对话只走右上角「对话」按钮。
                            Log.i(TAG, "long-press zone=$zone (interaction, no navigation)")
                            ConversationController.longPressReaction(context, head = zone != "body")
                        },
                    )

                    }
                    stateHolder.SaveableStateProvider(saveKey) {
                    when (current) {
                        Screen.Character -> CharacterOverlay(
                            phase = phase,
                            phaseText = phaseText,
                            stageText = stageText,
                            noModel = !CloudChat.enabled && llmState.value == LlmSession.State.NO_MODEL,
                            onToday = {openSpace()}, resumed = resumed,
                            onOpenCards = { openLibrary(Screen.Cards) },
                            onOpenModels = { openLibrary(Screen.Models) },
                            onOpenChat = { screen.value = Screen.Chat },
                            onOpenSettings = { screen.value = Screen.Settings },
                            onSubmit = { text -> ConversationController.submit(context, text) },
                        )

                        // 下面三页都自带不透明 Scaffold 背景，正好盖住 Live2D 层
                        Screen.Space -> com.livetts.android.space.SpaceScreen(spaceEntry.value,{screen.value=spaceParent},{openLibrary(Screen.Cards)})
                        Screen.Chat -> ChatScreen(onToday={openSpace()},onBack = { screen.value = Screen.Character }, onModels = { openLibrary(Screen.Models) })

                        Screen.Reminder -> ReminderScreen(onBack = { screen.value = reminderParent })

                        Screen.Legal -> LegalCenterScreen(
                            initialDoc = legalInitialDoc.value,
                            onBack = {
                                legalInitialDoc.value = null
                                screen.value = Screen.Settings
                            },
                            onOpenMode = {
                                legalInitialDoc.value = null
                                screen.value = Screen.ModeSettings
                            },
                        )

                        Screen.ModeSettings -> ModeSettingsScreen(
                            onBack = { screen.value = Screen.Settings },
                            onOpenCloudSettings = { screen.value = Screen.Settings },
                            onOpenPrivacy = {
                                legalInitialDoc.value = null
                                screen.value = Screen.Legal
                            },
                        )

                        Screen.Settings, Screen.Cards, Screen.Models -> androidx.compose.runtime.key(current) { SettingsScreen(
                            page = current,
                            navigate = ::openLibrary,
                            report = report,
                            onBack = { screen.value = parent ?: Screen.Character },
                            onSelected = { active = it },
                            onOpenReminder = {
                                reminderParent = Screen.Settings
                                screen.value = Screen.Reminder
                            },
                            onOpenLegal = {
                                legalInitialDoc.value = null
                                screen.value = Screen.Legal
                            },
                            onOpenMode = { screen.value = Screen.ModeSettings },
                            onReplayOnboarding = { forceOnboarding.value = true },
                            selfTestLines = selfTestLines.value,
                            selfTestRunning = selfTestRunning.value,
                            onRunSelfTest = { runTtsSelfTest() },
                        ) }
                    }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleReminderIntent(intent)
        handleDebugIntent(intent)
        handleSpace(intent)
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
        // 首启门调试通道（仅 debuggable）：
        //   --es livetts.debug.gate reset  清掉同意/引导/运行方式记录，模拟全新安装后的首启
        //   --es livetts.debug.gate bypass 本次运行跳过首启门（旧自动化脚本兼容；重启失效）
        //   --es livetts.debug.gate show   强制显示首次引导（等同于设置页「首次引导」）
        //   --es livetts.debug.gate off    关闭上述调试标记
        val gateCmd = intent?.getStringExtra(EXTRA_DEBUG_GATE)
        if (!gateCmd.isNullOrBlank()) {
            when (gateCmd.trim().lowercase()) {
                "reset" -> {
                    PrivacyConsent.resetForDebug(this)
                    debugBypassGate.value = false
                    forceOnboarding.value = false
                    gateEpoch.value += 1
                    Log.i(TAG, "debug: gate reset (consent/onboarding/mode cleared)")
                }
                "bypass" -> {
                    debugBypassGate.value = true
                    forceOnboarding.value = false
                    Log.i(TAG, "debug: gate bypass enabled for this session")
                }
                "show" -> {
                    forceOnboarding.value = true
                    Log.i(TAG, "debug: force onboarding")
                }
                "off" -> {
                    forceOnboarding.value = false
                    debugBypassGate.value = false
                    Log.i(TAG, "debug: gate debug flags cleared")
                }
            }
        }
        val page = intent?.getStringExtra(EXTRA_DEBUG_SCREEN)
        if (!page.isNullOrBlank()) {
            val wanted = page.trim().lowercase()
            if (wanted != "onboarding") {
                // 直接打开某页时本次运行绕过首启门（仅 debuggable；不写盘、重启后仍按真实状态走引导）
                debugBypassGate.value = true
                forceOnboarding.value = false
            }
            val target = when (wanted) {
                "character", "home" -> Screen.Character
                "chat" -> Screen.Chat
                "settings" -> Screen.Settings
                "legal" -> {
                    legalInitialDoc.value = null
                    Screen.Legal
                }
                "privacy" -> {
                    legalInitialDoc.value = "privacy"
                    Screen.Legal
                }
                "agreement" -> {
                    legalInitialDoc.value = "agreement"
                    Screen.Legal
                }
                "mode", "modesettings", "mode_settings" -> Screen.ModeSettings
                "onboarding" -> {
                    forceOnboarding.value = true
                    null
                }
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
            debugBypassGate.value = true
            forceOnboarding.value = false
            screen.value = Screen.Character
            pendingChatText.value = text
        }
        val reminderKind = intent?.getStringExtra(EXTRA_DEBUG_REMINDER_LINE)
        if (!reminderKind.isNullOrBlank()) {
            Log.i(TAG, "debug: reminder line probe kind=$reminderKind")
            probeReminderLine(reminderKind.trim())
        }
        // A/B 用：关掉"生成期间暂停渲染"。`--es livetts.debug.nopause true`
        val noPause = intent?.getStringExtra(EXTRA_DEBUG_NOPAUSE)
        if (!noPause.isNullOrBlank()) {
            val enabled = !noPause.trim().equals("true", ignoreCase = true)
            Log.i(TAG, "debug: renderPauseEnabled=$enabled")
            ConversationController.setRenderPauseEnabled(enabled)
        }
        // A/B 用：去掉 user 段末尾的 `/no_think`。`--es livetts.debug.nothink true`
        // 调试通道：强制"端侧不可用"（验收在线同意框 / 仅离线提示）
        if (intent?.getBooleanExtra(EXTRA_DEBUG_NOONDEV, false) == true) {
            com.livetts.android.core.SpeechInput.debugForceCloud = true
            Log.i(TAG, "debug: SpeechInput.debugForceCloud=true")
        }
        // 调试通道：强制语音识别语言（验收端侧/云端支持的语言）
        intent?.getStringExtra(EXTRA_DEBUG_ASR_LOC)?.let { v ->
            val loc = if (v.startsWith("ja")) java.util.Locale.JAPANESE else java.util.Locale.SIMPLIFIED_CHINESE
            com.livetts.android.core.SpeechInput.debugLocale = loc
            Log.i(TAG, "debug: SpeechInput.debugLocale=$loc")
        }
        // 调试通道：切换模型。`--es livetts.debug.model 2b`（子串匹配文件名）
        val modelWant = intent?.getStringExtra(EXTRA_DEBUG_MODEL)
        if (!modelWant.isNullOrBlank()) {
            val want = modelWant.trim().lowercase()
            val hit = LlmSession.listModels(this).firstOrNull {
                it.name.lowercase().contains(want)
            }
            Log.i(TAG, "debug: switch model want=$want hit=${hit?.name}")
            if (hit != null) LlmSession.switchModel(this, hit.path)
        }
        // 调试通道：直接设嘴部开合（0/1），验收"换卡后口型仍然工作"（避免 JS 引号问题）
        val mouthWant = intent?.getStringExtra(EXTRA_DEBUG_MOUTH)
        if (!mouthWant.isNullOrBlank()) {
            val level = mouthWant.trim().toFloatOrNull() ?: 0f
            Log.i(TAG, "debug: mouth $level")
            live2dController?.setMouth(level)
        }        // 调试通道：在页面里 eval 一段 JS（验收口型等；仅 debuggable）
        val evalJs = intent?.getStringExtra(EXTRA_DEBUG_EVAL)
        if (!evalJs.isNullOrBlank()) {
            Log.i(TAG, "debug: eval ${evalJs.take(120)}")
            val c = live2dController
            if (c == null) {
                Log.w(TAG, "debug: eval skipped (Live2D not ready)")
            } else {
                c.evalRaw(evalJs) { raw -> Log.i(TAG, "debug: eval result -> $raw") }
            }
        }        // 调试通道：在页面里 fetch 一个 URL（验证虚拟域拦截器：路径穿越应 404）。
        //   --es livetts.debug.cardfetch https://livetts.card/xya/../../../../etc/hostname
        val cardFetch = intent?.getStringExtra(EXTRA_DEBUG_CARD_FETCH)
        if (!cardFetch.isNullOrBlank()) {
            Log.i(TAG, "debug: card fetch $cardFetch")
            val js = "(function(){return fetch(${org.json.JSONObject.quote(cardFetch)})" +
                ".then(function(r){return 'status='+r.status;})" +
                ".catch(function(e){return 'error='+e;});})()"
            // 拦截器在 WebView 内部执行；结果通过 console 日志回看
            val c = live2dController
            if (c == null) {
                Log.w(TAG, "debug: card fetch skipped (Live2D not ready)")
            } else {
                c.evalRaw(js) { raw -> Log.i(TAG, "debug: card fetch result -> $raw") }
            }
        }        // 调试通道：导入/切换角色卡（自动化验收用）。
        //   --es livetts.debug.cardimport hk416_full.lcard   （从 lcard-import/ 导入）
        //   --es livetts.debug.card hk416                    （切换到已导入的卡）
        //   --es livetts.debug.card builtin                  （切回内置）
        val cardImport = intent?.getStringExtra(EXTRA_DEBUG_CARD_IMPORT)
        if (!cardImport.isNullOrBlank()) {
            val raw = cardImport.trim()
            // 绝对路径直接导入（adb push 到 /data/local/tmp 的场景）；否则按 importDir 解析
            val f = if (raw.startsWith("/")) File(raw) else File(CardStore.importDir(this), raw)
            Log.i(TAG, "debug: card import ${f.absolutePath}")
            Thread({
                val r = CardStore.import(this, f)
                Log.i(TAG, "debug: card import result -> ${describeImport(r)}")
            }, "livetts-card-debug-import").start()
        }
        val cardWant = intent?.getStringExtra(EXTRA_DEBUG_CARD)
        if (!cardWant.isNullOrBlank()) {
            if (cardWant.trim().equals("builtin", ignoreCase = true)) {
                ConversationController.switchingCard = true
                try { CardStore.switchToBuiltin(this) } finally { ConversationController.switchingCard = false }
                ConversationController.onCardChanged()
                Log.i(TAG, "debug: card -> builtin, lines=${com.livetts.android.persona.LineBank.source()}")
                live2dController?.reloadBuiltinModel { ok ->
                    Log.i(TAG, "debug: builtin model restored ok=$ok")
                }
            } else {
                val hit = CardStore.list(this).firstOrNull { it.id == cardWant.trim() }
                if (hit == null) {
                    Log.w(TAG, "debug: card not found: ${cardWant.trim()}")
                } else {
                    ConversationController.switchingCard = true
                    try { CardStore.switchTo(this, hit) } finally { ConversationController.switchingCard = false }
                    ConversationController.onCardChanged()
                    Log.i(
                        TAG,
                        "debug: card -> ${hit.id}, lines=${com.livetts.android.persona.LineBank.source()}, " +
                            "persona=${ConversationController.personaSource()}, " +
                            "live2d=${hit.live2dEntry ?: "none"}",
                    )
                    val c = live2dController
                    if (c != null) {
                        if (hit.live2dEntry != null) {
                            c.reloadModelFromCard(hit.id, hit.live2dEntry, hint = "full") { ok ->
                                Log.i(TAG, "debug: card model reload ok=$ok")
                            }
                        } else {
                            c.reloadBuiltinModel { ok ->
                                Log.i(TAG, "debug: card has no live2d, builtin restored ok=$ok")
                            }
                        }
                    } else {
                        Log.w(TAG, "debug: live2d not ready, model not switched")
                    }
                }
            }
        }
        // A/B 用：`/no_think` 放哪。`--es livetts.debug.nothink both|user|system|none`
        val noThink = intent?.getStringExtra(EXTRA_DEBUG_NOTHINK)
        if (!noThink.isNullOrBlank()) {
            val v = noThink.trim().lowercase()
            val mode = when (v) {
                "user", "user_only" -> ConversationController.NoThinkMode.USER_ONLY
                "system", "system_only", "true" -> ConversationController.NoThinkMode.SYSTEM_ONLY
                "none", "off" -> ConversationController.NoThinkMode.NONE
                else -> ConversationController.NoThinkMode.BOTH
            }
            Log.i(TAG, "debug: noThinkMode=$mode")
            ConversationController.setNoThinkMode(mode)
        }
        // A/B 用：user 段带多少情境。`--es livetts.debug.context full|time|none`
        val ctxMode = intent?.getStringExtra(EXTRA_DEBUG_CONTEXT)
        if (!ctxMode.isNullOrBlank()) {
            val mode = when (ctxMode.trim().lowercase()) {
                "full" -> ConversationController.ContextMode.FULL
                "none" -> ConversationController.ContextMode.NONE
                else -> ConversationController.ContextMode.TIME
            }
            Log.i(TAG, "debug: contextMode=$mode")
            ConversationController.setContextMode(mode)
        }
    }

    /** 调试用：把导入结果压成一行。 */
    private fun describeImport(r: CardStore.ImportResult): String = when (r) {
        is CardStore.ImportResult.Ok -> "OK id=${r.card.id} name=${r.card.name} entries=${r.entries} bytes=${r.bytes}"
        is CardStore.ImportResult.Failed -> "FAILED ${r.message}"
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
        const val EXTRA_DEBUG_NOPAUSE = "livetts.debug.nopause"
        const val EXTRA_DEBUG_CONTEXT = "livetts.debug.context"
        const val EXTRA_DEBUG_NOTHINK = "livetts.debug.nothink"
        const val EXTRA_DEBUG_MODEL = "livetts.debug.model"
        const val EXTRA_DEBUG_CARD = "livetts.debug.card"
        const val EXTRA_DEBUG_CARD_IMPORT = "livetts.debug.cardimport"
        const val EXTRA_DEBUG_CARD_FETCH = "livetts.debug.cardfetch"
        const val EXTRA_DEBUG_EVAL = "livetts.debug.eval"
        const val EXTRA_DEBUG_MOUTH = "livetts.debug.mouth"
        const val EXTRA_DEBUG_NOONDEV = "livetts.debug.noondev"
        const val EXTRA_DEBUG_ASR_LOC = "livetts.debug.asr"
        const val EXTRA_DEBUG_ASR_LANG = "livetts.debug.asrlang"
        const val EXTRA_DEBUG_GATE = "livetts.debug.gate"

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

private const val TAG = "LivettsShell"
