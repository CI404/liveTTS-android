package com.livetts.android

import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import java.util.Locale
import androidx.compose.ui.res.painterResource
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import android.Manifest
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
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
import androidx.compose.runtime.key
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
import java.io.File
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import com.livetts.android.core.CardStore
import com.livetts.android.core.controls.ControlsStore
import com.livetts.android.core.controls.RestorePolicy
import com.livetts.android.core.controls.UserControlsState
import com.livetts.android.core.Live2DSink
import com.livetts.android.core.LlmSession
import com.livetts.android.core.persona.PersonaOverrides
import com.livetts.android.core.SpeechInput
import com.livetts.android.core.proactive.ProactiveController
import com.livetts.android.live2d.AvatarLibrary
import com.livetts.android.live2d.AvatarLoader
import com.livetts.android.live2d.AvatarLog
import com.livetts.android.live2d.Live2DController
import com.livetts.android.live2d.Live2DPhase
import com.livetts.android.live2d.Live2DSmoothnessRow
import com.livetts.android.live2d.Live2DView
import com.livetts.android.nativellama.LlamaNative
import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import com.livetts.android.reminder.ReminderConfig
import com.livetts.android.reminder.ReminderScreen
import com.livetts.android.reminder.ReminderScheduler
import com.livetts.android.tts.TtsDeviceSelfTest
import com.livetts.android.ui.LivettsTheme
import com.livetts.android.ui.MemoryScreen
import com.livetts.android.ui.ProactiveSettingsScreen
import com.livetts.android.ui.CloudLlmSettingsScreen
import com.livetts.android.ui.CloudToolsSettingsScreen
import com.livetts.android.core.cloud.CloudLlm
import com.livetts.android.core.cloud.InferenceMode
import com.livetts.android.core.compliance.ComplianceGate
import com.livetts.android.core.compliance.ComplianceSession
import com.livetts.android.core.compliance.GateStage
import com.livetts.android.core.compliance.LegalDocuments
import com.livetts.android.core.compliance.PrivacyConsent
import com.livetts.android.core.compliance.ReplyEngine
import com.livetts.android.reminder.ReminderResync
import com.livetts.android.ui.LegalDoc
import com.livetts.android.ui.LegalScreen
import com.livetts.android.ui.Live2DModelsScreen
import com.livetts.android.ui.OnboardingScreen
import com.livetts.android.ui.CapabilityOverviewScreen
import com.livetts.android.ui.PersonaEditScreen
import com.livetts.android.ui.PrivacyGateScreen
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
import top.yukonga.miuix.kmp.basic.Switch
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
 *            ├─ 三级 提醒页 Reminder
 *            └─ 三级 记忆与日记 Memory  ← 当前卡的事实 / 摘要 / 状态 / 最近 7 天日记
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

    /** 三级：记忆与日记（从设置页进入；当前卡的状态 / 事实 / 摘要 / 最近 7 天日记） */
    Memory(Settings),

    /** 三级：主动关怀（从设置页进入；问候/安静时段/随机小事件；对齐鸿蒙 2.0.1） */
    Proactive(Settings),

    /** 三级：云端对话（OpenAI 兼容端点 / API Key / 隐私同意 / 工具调用模式；从设置页进入） */
    CloudLlm(Settings),

    /** 三级：联网智能（联网工具总开关 / 地区与数据源 / 我的城市 / 数据源 Key；从设置页进入） */
    CloudToolsSettings(Settings),

    /** 三级：关于与法律条款（隐私政策 / 用户协议 / AI 生成内容说明全文；从设置页进入） */
    Legal(Settings),

    /** 三级：人格编辑（按当前卡作用域的自定义人格 override；从设置页 → 角色卡 进入） */
    PersonaEdit(Settings),

    /** 三级：能力总览（有哪些能力、现在开/关了什么、在哪里改；从设置页进入） */
    CapabilityOverview(Settings),

    /** 三级：Live2D 模型库（外置模型扫描/导入 + 当前角色卡的外观绑定；从设置页「角色形象」进入） */
    Live2DModels(Settings),
}

/**
 * 应用根路由（由隐私闸门与首次引导驱动）：
 *  - [GATE]：隐私同意全屏页（同意前不创建主界面/WebView、不申请权限、不排闹钟、不联网、不发声）；
 *  - [ONBOARDING]：同意后、onboarding_seen.txt 不存在时的首次引导；
 *  - [MAIN]：角色页主界面（原 Shell）。
 */
private enum class AppPhase { GATE, ONBOARDING, MAIN }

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
private const val KEYBOARD_MIC_HINT =
    "这台手机的系统语音识别用不了；点输入框，用键盘上的麦克风键说话。"
class MainActivity : ComponentActivity() {

    /** 当前界面（一级默认角色页） */
    private val screen = mutableStateOf(Screen.Character)

    /** Activity 重建时是否从 savedInstanceState 恢复了 MAIN 页面（有则以它为准，不重读盘上的「上次页面」） */
    private var hadSavedInstanceState = false

    /** 常驻 Live2D 的控制器（composition 的 onController 里写入；调试通道用） */
    @Volatile
    private var live2dController: Live2DController? = null

    /**
     * 当前生效的角色卡（boot 恢复 / 设置页切卡 / debug.card 更新）。
     * MainShell 按 `id + avatarType` 决定渲染页：普通 Live2D 页，或场景卡（PMX/glTF/Spine）的
     * `assets/character` 下的场景页（pmx.html / scene.html）；切换时用 `key(...)` 重建 WebView。
     * null = 内置（无卡）。
     * 只保存 [CardStore.applyActive]/[CardStore.switchTo] 返回的卡对象（字段来自磁盘 manifest）。
     */
    private val activeCardState = mutableStateOf<CardStore.Card?>(null)

    /** 提醒页的返回目标：设置页进入 → 回设置；点通知进入 → 回角色页 */
    private var reminderParent: Screen = Screen.Settings

    /** 主动关怀：冷启问候只做一次，之后每次 onResume 走「回前台」 */
    @Volatile
    private var coldStartGreetDone = false
    @Volatile
    private var activityResumed = false

    /** 根路由：GATE / ONBOARDING / MAIN（只在主线程读写） */
    private val phase = mutableStateOf(AppPhase.GATE)

    /** 闸门两态（提同意 / 已拒绝）；由 MainActivity 持有，进全文页再返回也不丢 */
    private val gateStage = mutableStateOf(GateStage.PROMPT)

    /** 闸门 / 设置进入的全文页；null = 不显示全文 */
    private val legalOverlay = mutableStateOf<LegalDoc?>(null)

    /** 同意之后才探测的运行环境信息（设置页「运行环境」用） */
    private val bootReport = mutableStateOf<List<String>>(emptyList())

    /**
     * 同意（或首次引导）完成前到达的提醒/调试 intent。
     * 先缓存、同意并走完首次引导进入 MAIN 后再按原顺序处理——同意前绝不当场排提醒/发声/加载模型。
     */
    private val pendingIntents = java.util.ArrayDeque<Intent>()

    /** startAfterConsent 只跑一次（进程内幂等） */
    private val consentBootStarted = java.util.concurrent.atomic.AtomicBoolean(false)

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
        enableEdgeToEdge()
        // 合规闸门（对齐鸿蒙 2.0.1 Index.aboutToAppear + EntryAbility）：
        // onCreate 这里**不再**碰提醒 intent / 调试通道 / 提醒 sayProvider / Proactive /
        // 模型预载 / TTS 预热 / WebView——它们全部挪到同意之后的 startAfterConsent() 与 MAIN 组合里。
        // 这里只读本地标记（纯读盘），决定先显示闸门、首次引导还是主界面。
        PrivacyConsent.logger = { msg -> Log.w("LivettsPrivacy", msg) }
        PersonaOverrides.logger = { msg -> Log.w("LivettsPersona", msg) }
        ControlsStore.logger = { msg -> Log.w("LivettsControls", msg) }
        // 三开关 + 上次页面：启动读盘进进程缓存（缺省/坏文件按默认值并记日志）；不涉及联网/模型/发声。
        UserControlsState.load(filesDir)
        // Activity 重建（旋转/深色已在 manifest 的 configChanges 里，不会重建）：优先恢复它保存的 MAIN 页面。
        val savedScreen = savedInstanceState?.getString(STATE_SCREEN)
        if (savedScreen != null) {
            hadSavedInstanceState = true
            screen.value = Screen.entries.firstOrNull { it.name == savedScreen } ?: Screen.Character
            reminderParent = Screen.entries.firstOrNull {
                it.name == savedInstanceState.getString(STATE_REMINDER_PARENT)
            } ?: Screen.Settings
        }
        phase.value = when (ComplianceSession.route(filesDir)) {
            com.livetts.android.core.compliance.AppRoute.GATE -> AppPhase.GATE
            com.livetts.android.core.compliance.AppRoute.ONBOARDING -> AppPhase.ONBOARDING
            com.livetts.android.core.compliance.AppRoute.MAIN -> AppPhase.MAIN
        }
        if (intent != null) pendingIntents.addLast(Intent(intent))
        if (phase.value != AppPhase.GATE) {
            startAfterConsent()
            if (phase.value == AppPhase.MAIN) enterMain()
        }
        setContent {
            LivettsTheme {
                when (phase.value) {
                    AppPhase.GATE -> GateRoot()
                    AppPhase.ONBOARDING -> OnboardingRoot()
                    AppPhase.MAIN -> MainShell()
                }
            }
        }
    }

    // ------------------------------------------------------------------
    // 隐私闸门 / 首次引导：根路由与同意后的启动副作用
    // ------------------------------------------------------------------

    /** 闸门分支：全屏同意页 / 第二态，或从闸门打开的全文页（返回仍回闸门，stage 由本类保留）。 */
    @Composable
    private fun GateRoot() {
        val doc = legalOverlay.value
        if (doc != null) {
            LegalScreen(initialDoc = doc, onBack = { legalOverlay.value = null })
            return
        }
        // 未同意时按返回键 = 退出应用（绝不能绕过闸门进主界面）
        BackHandler { finish() }
        PrivacyGateScreen(
            stage = gateStage.value,
            onAgree = { onPrivacyAgreed() },
            onDecline = { gateStage.value = ComplianceGate.onDecline(gateStage.value) },
            onReopen = { gateStage.value = ComplianceGate.onReopen(gateStage.value) },
            onExit = { finish() },
            onOpenLegal = { legalOverlay.value = it },
        )
    }

    /** 首次引导分支：模型目录 / 角色卡导入目录都是现有实现的真实路径，不另造导入流程。 */
    @Composable
    private fun OnboardingRoot() {
        val ctx = LocalContext.current
        val modelDirs = remember {
            val all = LlmSession.candidates(ctx)
            listOfNotNull(
                all.firstOrNull(),
                all.firstOrNull { it.absolutePath.contains("Download") },
            ).map { it.absolutePath }.distinct()
        }
        val cardImportDir = remember { CardStore.importDir(ctx).absolutePath }
        OnboardingScreen(
            modelDirs = modelDirs,
            cardImportDir = cardImportDir,
            onFinish = { mode -> finishOnboarding(mode, openSettings = false) },
            onOpenSettings = { finishOnboarding(null, openSettings = true) },
        )
    }

    /** 用户点了「同意并继续」：写同意标记；写失败也放行本次（会话内内存标记），下次启动若仍未同意会再弹。 */
    private fun onPrivacyAgreed() {
        val writeOk = ComplianceSession.onUserAgreed(filesDir)
        Log.i(TAG, "privacy agreed: writeOk=$writeOk (session continues regardless)")
        startAfterConsent()
        when (ComplianceSession.route(filesDir)) {
            com.livetts.android.core.compliance.AppRoute.GATE -> Unit
            com.livetts.android.core.compliance.AppRoute.ONBOARDING -> phase.value = AppPhase.ONBOARDING
            com.livetts.android.core.compliance.AppRoute.MAIN -> enterMain()
        }
    }

    /**
     * 首次引导结束（选完 / 跳过 / 去设置导入）。
     * @param mode 非 null 时写 `inference_mode.txt`（复用 InferenceMode.write，local/cloud 与设置页同一份存储）；
     *   null = 跳过，不改已有模式（没有文件时默认本地）。
     */
    private fun finishOnboarding(mode: String?, openSettings: Boolean) {
        if (mode != null) {
            val saved = InferenceMode.write(filesDir, mode)
            if (!saved) {
                Log.w(TAG, "onboarding mode save failed: $mode")
                Toast.makeText(
                    applicationContext,
                    "模式保存失败（下次启动会再询问）；本次仍按已选方式进入",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        val seenOk = ComplianceSession.onUserFinishedOnboarding(filesDir)
        Log.i(TAG, "onboarding finished: mode=$mode seenWrite=$seenOk openSettings=$openSettings")
        screen.value = if (openSettings) Screen.Settings else Screen.Character
        // 首次引导的落点是显式的（角色页 / 去设置导入），绝不拿盘上的「上次页面」覆盖它；
        // 引导页本身也从不写入「上次页面」。
        enterMain(allowRestore = false)
    }

    /**
     * 同意之后才允许的启动副作用（幂等）：
     *  - 提醒 sayProvider、主动关怀初始化（空闲门要求已进入 MAIN 且当前在角色页）；
     *  - 动画偏好、上次选中的角色卡恢复（台词库 + 人格 + 记忆卡 id）；
     *  - 运行环境探测、云端配置/Keystore 初始化（只读配置，不联网）；
     *  - 按已有 reminders.json / nl_reminders.json 重排未来提醒（升级用户不丢提醒）。
     */
    private fun startAfterConsent() {
        if (!ComplianceSession.isAgreed(filesDir)) return
        if (!consentBootStarted.compareAndSet(false, true)) return
        installReminderSayProvider()
        ProactiveController.init(filesDir)
        // 空闲门：已进入主界面且角色页可见 + 对话/播报空闲 + 有气泡接收方；任一不满足就不产出（不占坑）
        ProactiveController.idleCheck = {
            phase.value == AppPhase.MAIN && screen.value == Screen.Character &&
                ConversationController.isProactiveIdle()
        }
        // 生成期间保持动画（用户反馈"思考中人物定住"）：默认 20fps 降帧，可在设置里改回暂停
        run {
            val keep = getSharedPreferences("live2d_render", MODE_PRIVATE)
                .getBoolean("gen_keep_anim", true)
            ConversationController.setKeepAnimatingDuringGeneration(keep)
            Log.i(TAG, "gen keep animating at boot: $keep")
        }
        // 把上次选中的角色卡应用上（台词库 + 人格 + 记忆目录）；没有 active 卡就是中性默认人格
        val restoredCard = CardStore.applyActive(this)
        activeCardState.value = restoredCard
        Log.i(TAG, "active card at boot: ${restoredCard?.id ?: "builtin"}")
        // 外置 Live2D 模型库根目录（getExternalFilesDir(null)/live2d 或 filesDir/live2d）：启动即 mkdirs，
        // 实际扫描/合并/自动匹配在 AvatarLoader 的工作线程里做（不占主线程）。
        val live2dRoot = AvatarLibrary.root(applicationContext)
        Log.i(AvatarLog.TAG, "library root ready: ${live2dRoot.absolutePath}")
        val report = probeBackend()
        report.forEach { Log.i(TAG, it) }
        bootReport.value = report
        // 云端对话 / 联网工具：读配置 + Keystore 解密 + 判定地区（不联网；门控仍要求联网模式 + 隐私同意）
        runCatching { CloudLlm.init(applicationContext) }
            .onFailure { Log.w(TAG, "cloud init after consent failed: ${it.javaClass.simpleName}") }
        // 升级用户：同意后恢复已有提醒（槽位 + 未来一次性 + 自然语言重复规则）
        val appCtx = applicationContext
        Thread({
            try {
                ReminderResync.resync(appCtx)
            } catch (t: Throwable) {
                Log.w(TAG, "reminder resync after consent failed: ${t.message}")
            }
        }, "livetts-reminder-resync").start()
    }

    /**
     * 进入主界面：先按「启动恢复」规则决定初始页面，再处理同意前缓存的提醒/调试 intent
     * （intent 的显式目标优先于恢复结果），最后在可见时启动主动关怀。
     *
     * 启动恢复只在**本进程首次进入 MAIN** 时判定一次（[restoreConsumedInProcess]）；
     * Activity 重建走 savedInstanceState（[hadSavedInstanceState]），不会重读盘覆盖用户当前页面。
     * 隐私闸门 / 首次引导 / 闸门里的法律全文从不写入「上次页面」，所以永远先于恢复。
     *
     * @param allowRestore false = 本次进入 MAIN 有显式目标（首次引导完成后的角色页 / 去设置导入）
     */
    private fun enterMain(allowRestore: Boolean = true) {
        phase.value = AppPhase.MAIN
        if (!restoreConsumedInProcess) {
            val enabled = UserControlsState.restoreLastScreen
            val shouldRestore = RestorePolicy.shouldRestoreFromDisk(
                enabled = enabled,
                hasSavedInstanceState = hadSavedInstanceState,
                restoreConsumedInProcess = restoreConsumedInProcess,
                explicitTarget = !allowRestore,
            )
            if (shouldRestore) {
                val stored = UserControlsState.lastScreenForRestore(filesDir)
                val restoredName = RestorePolicy.targetName(stored, enabled = true)
                val target = restoredName?.let { name -> Screen.entries.firstOrNull { it.name == name } }
                if (target != null) {
                    Log.i(TAG, "restore last screen: \"${stored ?: ""}\" -> ${target.name}")
                    reminderParent = Screen.Settings
                    screen.value = target
                } else {
                    Log.i(TAG, "restore last screen: none/invalid (\"${stored ?: ""}\") -> Character")
                }
            } else {
                Log.i(
                    TAG,
                    "restore last screen skipped: enabled=$enabled savedState=$hadSavedInstanceState " +
                        "consumed=$restoreConsumedInProcess explicitTarget=${!allowRestore}",
                )
            }
            restoreConsumedInProcess = true
        }
        while (pendingIntents.isNotEmpty()) {
            val i = pendingIntents.removeFirst()
            handleReminderIntent(i)
            handleDebugIntent(i)
        }
        if (activityResumed) activateProactive()
    }

    /** 启动主动关怀（冷启/回前台问候 + 前台定时器）；只在 MAIN 且已同意时生效。 */
    private fun activateProactive() {
        if (phase.value != AppPhase.MAIN) return
        if (!ComplianceSession.isAgreed(filesDir)) return
        if (!ProactiveController.isInitialized()) ProactiveController.init(filesDir)
        val appCtx = applicationContext
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        // 立即试一次；Compose 的 sink 可能还没就绪（空闲门返回 false 不占坑），400ms 后再补一次
        attemptProactiveGreet()
        mainHandler.postDelayed({
            if (activityResumed && phase.value == AppPhase.MAIN) attemptProactiveGreet()
        }, 400L)
        ProactiveController.startForegroundTimer(
            getLang = { "ja" },
            onUtterance = { u ->
                mainHandler.post {
                    if (phase.value == AppPhase.MAIN) ConversationController.sayProactive(appCtx, u)
                }
            },
        )
    }

    /**
     * 主界面壳层（原 onCreate 的 setContent 内容）：只在 phase == MAIN 时进入组合，
     * 所以常驻 Live2D WebView、模型预载与 TTS 预热都发生在同意（且看完首次引导）之后。
     */
    @Composable
    private fun MainShell() {
                val current = screen.value
                val context = LocalContext.current

                // 二级/三级返回上一级；一级（角色页）不拦截，交给系统（退出 App 语义）。
                BackHandler(enabled = current != Screen.Character) {
                    val target = if (current == Screen.Reminder) reminderParent else current.parent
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
                    LlmSession.ensureLoaded(context)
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
                LaunchedEffect(current) {
                    ConversationController.setUiHidden(current != Screen.Character)
                    // 「上次停留的页面」随页面切换落盘（只在 MAIN 的 MainShell 里跑；闸门/引导不在其中）。
                    // 与「启动时恢复上次页面」开关无关：关闭时保留但忽略，重新开启后按最近一次停留页面恢复。
                    if (RestorePolicy.isRestorable(current.name)) {
                        val recorded = UserControlsState.recordLastScreen(context.filesDir, current.name)
                        if (!recorded) Log.w(TAG, "record last screen failed: ${current.name}")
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
                    // 场景卡（GPT 多引擎后端）：没有卡内 Live2D 入口但声明了 pmx/gltf/glb/spine 外观
                    // （且模型文件真实存在）→ 用 assets/character/*.html 渲染；否则走 Live2D 页。
                    // 卡内嵌 Live2D 始终优先（两者都声明时 live2dEntry != null → scene = null）。
                    val activeCard = activeCardState.value
                    val scene = activeCard?.takeIf { it.live2dEntry == null && it.avatarType != null }
                    // 按角色 + 渲染类型重建渲染页：切卡/换后端时旧的 Live2DController 被 detach，
                    // onController 会把新控制器写回 live2d / live2dController；新页面就绪后
                    // （onPhase READY）强制重发一次当前渲染模式（非角色页暂停 / 生成中降帧）。
                    key(activeCard?.id, scene?.avatarType) {
                        Live2DView(
                            scene = scene,
                            modifier = Modifier.fillMaxSize(),
                            hint = "full",
                            onController = { c ->
                                live2d = c
                                live2dController = c
                                if (scene == null) {
                                    // 统一外观入口（boot）：后台线程同步模型库/合并绑定/自动匹配 → 解析有效外观
                                    // （卡内嵌 > 绑定模型 > 无）→ 调对应 reload。controller 内部有就绪前排队，不会丢。
                                    AvatarLoader.applyForActive(context, c, "boot")
                                } else {
                                    // 场景页由 URL（?card=<id>）与 scene.js 自己加载 PMX/glTF/Spine；
                                    // 绝不能调 Live2D 的 reloadModel* / reloadBuiltinModel 打进场景页。
                                    AvatarLog.i(
                                        "scene card: skip live2d loader (boot) card=${scene.id} " +
                                            "type=${scene.avatarType}",
                                    )
                                }
                            },
                            onPhase = { p, text ->
                                // 新 WebView 就绪后把当前渲染模式重新下发（旧控制器上的模式不会自动继承）。
                                if (p == Live2DPhase.READY) ConversationController.applyRenderMode(force = true)
                                phase = p
                                phaseText = text
                            },
                            onTapZone = { zone ->
                                if (!UserControlsState.touchInteraction) {
                                    Log.i(TAG, "tap zone=$zone ignored (touch interaction disabled)")
                                } else {
                                    Log.i(TAG, "tap zone=$zone")
                                    ConversationController.tapSpeak(context, head = zone != "body")
                                }
                            },
                            onLongPressZone = { zone ->
                                // 长按 = 和角色互动（不导航！）。
                                // 用户明确否掉了"长按进对话"：完整对话只走右上角「对话」按钮。
                                if (!UserControlsState.touchInteraction) {
                                    Log.i(TAG, "long-press zone=$zone ignored (touch interaction disabled)")
                                } else {
                                    Log.i(TAG, "long-press zone=$zone (interaction, no navigation)")
                                    ConversationController.longPressReaction(context, head = zone != "body")
                                }
                            },
                        )
                    }

                    when (current) {
                        Screen.Character -> CharacterOverlay(
                            phase = phase,
                            phaseText = phaseText,
                            stageText = stageText,
                            noModel = llmState.value == LlmSession.State.NO_MODEL,
                            onOpenChat = { screen.value = Screen.Chat },
                            onOpenSettings = { screen.value = Screen.Settings },
                            onSubmit = { text -> ConversationController.submit(context, text) },
                        )

                        // 下面三页都自带不透明 Scaffold 背景，正好盖住 Live2D 层
                        Screen.Chat -> ChatScreen(onBack = { screen.value = Screen.Character })

                        Screen.Reminder -> ReminderScreen(onBack = { screen.value = reminderParent })

                        Screen.Memory -> MemoryScreen(onBack = { screen.value = Screen.Settings })

                        Screen.Proactive -> ProactiveSettingsScreen(onBack = { screen.value = Screen.Settings })

                        Screen.CloudLlm -> CloudLlmSettingsScreen(onBack = { screen.value = Screen.Settings })

                        Screen.CloudToolsSettings -> CloudToolsSettingsScreen(onBack = { screen.value = Screen.Settings })

                        Screen.Legal -> LegalScreen(
                            initialDoc = LegalDoc.ABOUT,
                            onBack = { screen.value = Screen.Settings },
                        )

                        Screen.PersonaEdit -> PersonaEditScreen(onBack = { screen.value = Screen.Settings })

                        Screen.Live2DModels -> Live2DModelsScreen(
                            onBack = { screen.value = Screen.Settings },
                            onAvatarChanged = {
                                val c = live2d
                                if (c != null && scene == null) {
                                    AvatarLoader.applyForActive(context, c, "binding changed")
                                } else if (scene != null) {
                                    AvatarLog.i("scene card: skip live2d loader (binding changed) card=${scene.id}")
                                } else {
                                    AvatarLog.w("binding changed but Live2D controller not ready; will apply at next boot")
                                }
                            },
                        )

                        Screen.CapabilityOverview -> CapabilityOverviewScreen(
                            onBack = { screen.value = Screen.Settings },
                            onOpenCloudLlm = { screen.value = Screen.CloudLlm },
                            onOpenCloudTools = { screen.value = Screen.CloudToolsSettings },
                            onOpenProactive = { screen.value = Screen.Proactive },
                            onOpenReminder = {
                                reminderParent = Screen.Settings
                                screen.value = Screen.Reminder
                            },
                            onOpenMemory = { screen.value = Screen.Memory },
                            onOpenLegal = { screen.value = Screen.Legal },
                            onOpenLive2DModels = { screen.value = Screen.Live2DModels },
                        )

                        Screen.Settings -> SettingsScreen(
                            report = bootReport.value,
                            onBack = { screen.value = Screen.Character },
                            live2d = live2d,
                            onOpenMemory = { screen.value = Screen.Memory },
                            onOpenReminder = {
                                reminderParent = Screen.Settings
                                screen.value = Screen.Reminder
                            },
                            onOpenProactive = { screen.value = Screen.Proactive },
                            onOpenCloudLlm = { screen.value = Screen.CloudLlm },
                            onOpenCloudTools = { screen.value = Screen.CloudToolsSettings },
                            onOpenLegal = { screen.value = Screen.Legal },
                            onOpenPersonaEdit = { screen.value = Screen.PersonaEdit },
                            onOpenCapabilities = { screen.value = Screen.CapabilityOverview },
                            onOpenLive2DModels = { screen.value = Screen.Live2DModels },
                            selfTestLines = selfTestLines.value,
                            selfTestRunning = selfTestRunning.value,
                            onRunSelfTest = { runTtsSelfTest() },
                            onActiveCardChanged = { activeCardState.value = it },
                        )
                    }
                }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (phase.value == AppPhase.MAIN) {
            handleReminderIntent(intent)
            handleDebugIntent(intent)
        } else {
            // 同意前（或首次引导未完成）：先缓存，进入 MAIN 时再处理（同意前不排提醒/不发声/不加载模型）
            pendingIntents.addLast(Intent(intent))
            Log.i(TAG, "intent deferred until consent + onboarding: phase=${phase.value}")
        }
    }

    /**
     * 主动关怀（对齐鸿蒙 `Index.onPageShow/onPageHide/startForegroundTimer/stopForegroundTimer`）：
     *  - 首次 onResume → 冷启问候；之后每次 onResume → 回前台问候（同一时段由 Proactive 去重）；
     *  - 启动前台定时器（60 秒 tick）；onPause 立即停止 —— 只有 App 可见时才可能开口。
     * 问候产物在后台线程算出，回到主线程交给 ConversationController.sayProactive（气泡 + 朗读；
     * 对话/播放中或不在角色页会被丢弃，不打断、不占坑）。
     */
    override fun onResume() {
        super.onResume()
        activityResumed = true
        // 未同意 / 首次引导未完成：不启动主动关怀、不朗读、不初始化任何东西
        if (phase.value != AppPhase.MAIN) return
        activateProactive()
    }

    override fun onPause() {
        activityResumed = false
        ProactiveController.stopForegroundTimer()
        super.onPause()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        // 只在 MAIN 记录当前页面：Activity 在同进程被重建 / 进程被回收后带 savedInstanceState 回来时，
        // 以用户当时正在看的页为准（不重读盘上的「上次页面」，也不会把页面重置回存储值）。
        if (phase.value == AppPhase.MAIN) {
            outState.putString(STATE_SCREEN, screen.value.name)
            outState.putString(STATE_REMINDER_PARENT, reminderParent.name)
        }
        super.onSaveInstanceState(outState)
    }

    /**
     * 尝试一次主动问候：冷启（首次成功前每次都按冷启语义重试）/ 回前台（onResume 之后）。
     * 产物在后台线程算出，回到主线程交给 [ConversationController.sayProactive]；空闲门/去重都在服务里。
     */
    private fun attemptProactiveGreet() {
        if (phase.value != AppPhase.MAIN || !ComplianceSession.isAgreed(filesDir)) return
        val appCtx = applicationContext
        val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
        val cold = !coldStartGreetDone
        Thread({
            val u = try {
                if (cold) ProactiveController.onColdStart("ja") else ProactiveController.onForeground("ja")
            } catch (t: Throwable) {
                Log.w(TAG, "proactive greet failed: ${t.message}")
                null
            }
            if (u != null) {
                coldStartGreetDone = true
                mainHandler.post {
                    if (phase.value == AppPhase.MAIN) ConversationController.sayProactive(appCtx, u)
                }
            }
        }, "livetts-proactive-greet").start()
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
                "memory" -> Screen.Memory
                "proactive" -> Screen.Proactive
                "cloudllm", "cloud" -> Screen.CloudLlm
                "cloudtools", "cloudtoolssettings", "tools" -> Screen.CloudToolsSettings
                "legal" -> Screen.Legal
                "personaedit", "persona" -> Screen.PersonaEdit
                "capabilityoverview", "capabilities", "capability" -> Screen.CapabilityOverview
                "live2dmodels", "live2d", "avatar", "library" -> Screen.Live2DModels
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
            val c = live2dController
            if (cardWant.trim().equals("builtin", ignoreCase = true)) {
                CardStore.switchToBuiltin(this)
                // 渲染页按 activeCardState 重建：builtin → null → 回到普通 Live2D 页。
                activeCardState.value = null
                Log.i(TAG, "debug: card -> builtin, lines=${com.livetts.android.persona.LineBank.source()}")
                if (c != null) {
                    AvatarLoader.applyForActive(this, c, "debug.card=builtin") { r ->
                        Log.i(TAG, "debug: avatar apply -> ${r.summary()}")
                    }
                } else {
                    Log.w(TAG, "debug: live2d not ready, model not switched")
                }
            } else {
                val hit = CardStore.list(this).firstOrNull { it.id == cardWant.trim() }
                if (hit == null) {
                    Log.w(TAG, "debug: card not found: ${cardWant.trim()}")
                } else {
                    val applied = CardStore.switchTo(this, hit)
                    // 更新当前卡 → Live2DView 的 key(id, avatarType) 变化 → 重建渲染页
                    // （场景卡走 character/*.html，普通卡走 Live2D 页并 boot 加载外观）。
                    activeCardState.value = applied ?: hit
                    Log.i(
                        TAG,
                        "debug: card -> ${hit.id}, lines=${com.livetts.android.persona.LineBank.source()}, " +
                            "persona=${ConversationController.personaSource()}, " +
                            "live2d=${hit.live2dEntry ?: "none"}, avatarType=${hit.avatarType ?: "none"}",
                    )
                    if (c != null) {
                        // 与 boot / 设置页切卡 / 模型库绑定变更共用同一个外观解析入口
                        AvatarLoader.applyForActive(this, c, "debug.card=${hit.id}") { r ->
                            Log.i(TAG, "debug: avatar apply -> ${r.summary()}")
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
        // 与角色回复同一个人格来源（override > 卡人格 > 内置中性默认）：人格编辑立即影响提醒台词生成。
        val system = PersonaPrompts.buildSystem(ConversationController.cloudPersonaPrompt())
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

        /**
         * 提醒台词最多等 120 s。
         *
         * 真机 4B 一轮 30 token 是 3~10 s；这里给到 120 s 是因为**模拟器**上
         * 2B + 软件 WebGL 的 Live2D 同机会把 decode 拖到 ~5 s/token（实测），
         * 30 token 就可能逼近一分钟。调用方本来就必须在工作线程调用（见上方注释），
         * 所以放大超时只是"最坏情况下多等一会儿"，不会阻塞 UI。
         */
        const val REMINDER_LINE_TIMEOUT_MS = 120_000L

        /** Activity 重建时随 savedInstanceState 保存的当前页面 / 提醒页返回目标。 */
        const val STATE_SCREEN = "livetts.state.screen"
        const val STATE_REMINDER_PARENT = "livetts.state.reminder_parent"

        /**
         * 「启动时恢复上次页面」是否已在本进程做过一次判定。
         * 冷启动（新进程）= false；本进程首次进入 MAIN 时判定一次后置 true，同进程 Activity 重建不再重读盘。
         */
        @Volatile
        private var restoreConsumedInProcess = false
    }
}

// =====================================================================
// 一级：角色页
// =====================================================================

/**
 * 角色页的**覆盖层**（一级界面）：右上角两个入口 + 底部一行矮输入 + 一行状态小字。
 *
 * 它自己**不持有 Live2D**：模型那一层在 `MainActivity.setContent` 里常驻，
 * 这里只画透明的前景控件。所以从对话页/设置页回来时 WebView 不会被重建 ——
 * 用户不会再看到「正在准备 WebView… / 模型就绪」那一套加载过程。
 *
 * 手势分工（用户反馈后的定稿）：
 *  - **轻点** = 说一句（LineBank 台词 + TTS + 口型 + 动作）；
 *  - **长按** = 就地互动（动作 + 情绪 + 气泡，**不导航**）；
 *  - 完整对话只走右上角「对话」按钮这一条明确入口。
 */
@Composable
private fun CharacterOverlay(
    phase: Live2DPhase,
    phaseText: String,
    stageText: String,
    noModel: Boolean = false,
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onSubmit: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    var draft by remember { mutableStateOf("") }

    // ---------------- 常驻 AI 生成标识（Compose 覆盖层） ----------------
    // 文案来自 PrivacyConsent 常量，按「当前模式 + 最近一次实际产出回复的引擎」切换（见 ComplianceGate.aiLabelFor）：
    //  - 本地模式，或联网模式下最近一次由本机产出（本地直答 / 云端失败回落本地）→ AI_LABEL；
    //  - 联网模式且尚无回复，或最近一次来自云端模型 → AI_LABEL_CLOUD。
    // 模式在「设置 → 云端对话」切换后返回角色页会重新进入组合并重读；回复引擎变化由 observer 实时刷新。
    val cloudMode = remember { InferenceMode.isCloud(context) }
    val cloudReady = remember {
        if (cloudMode) runCatching { CloudLlm.ready(context) }.getOrDefault(false) else false
    }
    val cloudNotReady = cloudMode && !cloudReady
    var lastReplyEngine by remember { mutableStateOf(ConversationController.lastReplyEngine) }
    DisposableEffect(Unit) {
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val off = ConversationController.addReplyEngineObserver { engine ->
            handler.post { lastReplyEngine = engine }
        }
        onDispose { off() }
    }
    val aiLabel = ComplianceGate.aiLabelFor(cloudMode, lastReplyEngine)

    // ---------------- 语音输入（端侧识别，A12 最后一棒）----------------
    // 设计：**点按开始 / 再点结束**（不用长按）。角色页长按已经是"互动"，再用长按会冲突。
    val speechAvailable = remember { SpeechInput.isAvailable(context) }
    var speechProbed by remember { mutableStateOf(SpeechInput.cachedLanguages()) }
    var listening by remember { mutableStateOf(false) }
    var speechHint by remember { mutableStateOf<String?>(null) }
    var micDenied by remember { mutableStateOf(false) }
    // 当前设备（小米 HyperOS）没有第三方可用的识别服务 → 按钮置灰；引擎保留以便其它设备可用
    var asrUnusable by remember {
        mutableStateOf(SpeechInput.markedUnusable(context) || !speechAvailable)
    }
    var showConsent by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (speechAvailable) {
            SpeechInput.probeLanguages(context) { langs ->
                speechProbed = langs
                Log.i(TAG, "speech languages: ${langs.map { it.toLanguageTag() }}")
            }
        } else {
            Log.w(TAG, "speech: on-device recognition unavailable (isOnDeviceRecognitionAvailable=false)")
        }
    }
    DisposableEffect(Unit) { onDispose { SpeechInput.destroy() } }

    val speechCb = remember {
        object : SpeechInput.Callbacks {
            override fun onPartial(text: String) {
                if (!listening) listening = true
                draft = text
            }

            override fun onResult(text: String) {
                listening = false
                draft = ""
                speechHint = "已识别：$text"
                // 说完即发：用户点一次麦克风、说一句、再点一下结束，最自然的交互
                onSubmit(text)
            }

            override fun onError(human: String, code: Int) {
                listening = false
                if (code == android.speech.SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS) {
                    micDenied = true
                } else if (code == android.speech.SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED ||
                    code == android.speech.SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE ||
                    code == 11
                ) {
                    // 端侧与云端都拒绝这台机器 → 记住并改走键盘麦克风引导
                    SpeechInput.markUnusable(context)
                    asrUnusable = true
                    speechHint = KEYBOARD_MIC_HINT
                    Log.w(TAG, "mic: system ASR unusable (code=$code: $human) -> keyboard guidance")
                } else {
                    speechHint = human
                }
            }

            override fun onState(l: Boolean) {
                listening = l
            }

            override fun onNeedConsent() {
                listening = false
                // 端侧不可用且用户没同意过：弹同意框（语音会发送到 Google 的语音服务）
                showConsent = true
            }
        }
    }

    val micPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        micDenied = !granted
        if (granted) {
            speechHint = "正在听…（再点麦克风结束）"
            SpeechInput.start(
                context,
                SpeechInput.debugLocale ?: SpeechInput.preferredLocale(context),
                speechCb,
            )
        } else {
            speechHint = "需要麦克风权限：系统设置 → 应用 → 权限 → 麦克风"
        }
    }

    fun onMicTap() {
        // 本机系统语音识别已确认不可用（真机 code=11/12/13）→ 不再尝试、不弹同意框，直接引导
        if (SpeechInput.markedUnusable(context) || !speechAvailable) {
            listening = false
            speechHint = KEYBOARD_MIC_HINT
            Log.i(TAG, "mic: guidance (system ASR unavailable on this device)")
            return
        }
        if (listening) {
            speechHint = "正在整理…"
            SpeechInput.stop()
            return
        }
        if (!speechAvailable) {
            // 用户决策：本机系统语音识别用不了 → 引导用户用键盘自带的麦克风键（零代码方案）
            speechHint = KEYBOARD_MIC_HINT
            return
        }
        if (!SpeechInput.hasMicPermission(context)) {
            speechHint = "正在申请麦克风权限…"
            micPermission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        speechHint = "正在听…（再点麦克风结束）"
        SpeechInput.start(
            context,
            SpeechInput.debugLocale ?: SpeechInput.preferredLocale(context),
            speechCb,
        )
    }

    // 发送：清空输入框 → 交给 ConversationController（不等待、不阻塞）
    fun sendText() {
        val text = draft.trim()
        if (text.isEmpty()) return
        draft = ""
        Log.i(TAG, "send: $text")
        onSubmit(text)
    }

    // 覆盖层本身**没有背景色**（否则会把下面的 Live2D 挡住）：
    // 只有按钮/输入框这些子节点参与命中测试，其余区域的点击会落到 WebView 上。
    Box(modifier = Modifier.fillMaxSize()) {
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

        // 底部：只有 Live2D 还没就绪时才提示加载；阶段小字只在有话说时出现
        // 键盘让位：imePadding() 加在这一列上，键盘弹起时整块（含输入条）上移，
        // 键盘收起时 insets=0，不残留空白。
        // 顺序：imePadding() 在 navigationBarsPadding() **之前**（反了会在键盘收起后多一条空白）；
        // navigationBarsPadding 是给 3 按钮导航栏（模拟器）留位置，否则输入条被导航栏压住。
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .padding(start = 12.dp, end = 12.dp, bottom = 14.dp)
                .imePadding()
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            if (cloudNotReady) {
                // 选了联网模式但云端还没配置完整（端点/模型/Key/隐私同意任一缺失）：主界面明确引导去设置，
                // 不静默失败也不假装云端可用。配置完成后返回角色页会重新计算并消失。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surfaceVariant, RoundedCornerShape(14.dp))
                        .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "联网模式未就绪",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.primary,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            text = "去设置",
                            onClick = onOpenSettings,
                            minWidth = 0.dp,
                            minHeight = 28.dp,
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        )
                    }
                    Text(
                        text = "请到「设置 → 云端对话」填写 Base URL、模型与 API Key，并同意隐私说明；" +
                            "也可以在那里切回本地模式。",
                        fontSize = 10.sp,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            // 联网模式就绪时不需要本地模型；本地模式下没有模型才提示（云端的 NO_MODEL 提示由云端逻辑负责）
            if (noModel && !cloudMode) {
                // 首次体验的硬伤修复（lead）：没有本地模型时**不能静默**。
                // 一条紧凑的常驻提示：状态 + 可操作路径 + 去设置；模型就绪后随 state 重组消失。
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(colors.surfaceVariant, RoundedCornerShape(14.dp))
                        .padding(start = 12.dp, end = 6.dp, top = 4.dp, bottom = 8.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = "本地模型未就绪",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.primary,
                        )
                        Spacer(Modifier.weight(1f))
                        TextButton(
                            text = "去设置",
                            onClick = onOpenSettings,
                            minWidth = 0.dp,
                            minHeight = 28.dp,
                            insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                        )
                    }
                    Text(
                        text = "把 qwen3.5-4b-….gguf 放到 " +
                            "Android/data/com.livetts.android/files/models/",
                        fontSize = 10.sp,
                        color = colors.onSurfaceVariantSummary,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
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
            if (speechHint != null) {
                Text(
                    text = speechHint!!,
                    fontSize = 11.sp,
                    color = if (listening) colors.primary else colors.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            // 常驻一行小字 AI 标识：放在输入条正上方，不遮气泡 / 顶部按钮 / 输入条。
            // 气泡内 WebView 的「AI 生成」小字（app.js）保持不动。
            Text(
                text = aiLabel,
                fontSize = 10.sp,
                color = colors.onSurfaceVariantSummary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 4.dp),
            )
            Row(
                modifier = Modifier.fillMaxWidth().height(INPUT_HEIGHT),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 语音输入：三态 —— 空闲 / 正在听（高亮 + 文字提示）/ 不可用（置灰）
                Box(
                    modifier = Modifier
                        .size(INPUT_HEIGHT)
                        .clip(CircleShape)
                        .background(
                            if (listening) {
                                colors.primary.copy(alpha = 0.18f)
                            } else {
                                colors.surfaceVariant
                            },
                        )
                        .clickable(enabled = !asrUnusable) { onMicTap() },
                    contentAlignment = Alignment.Center,
                ) {
                    androidx.compose.foundation.Image(
                        painter = painterResource(android.R.drawable.ic_btn_speak_now),
                        contentDescription = if (listening) "正在听" else "语音输入",
                        colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(
                            when {
                                asrUnusable -> colors.onSurfaceVariantSummary.copy(alpha = 0.3f)
                                listening -> colors.primary
                                micDenied -> colors.error.copy(alpha = 0.7f)
                                else -> colors.onSurfaceVariantSummary
                            },
                        ),
                        modifier = Modifier.size(22.dp),
                    )
                }
                Spacer(Modifier.width(8.dp))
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

        // 在线识别同意框（端侧不可用时才出现；文案必须明写"发送到 Google"）
        if (showConsent) {
            androidx.compose.ui.window.Dialog(onDismissRequest = { showConsent = false }) {
                Card(insideMargin = PaddingValues(20.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "使用在线语音识别？",
                            fontSize = 16.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "本机不支持离线中文/日语识别。要使用在线识别吗？" +
                                "你的语音会被发送到 Google 的语音服务。",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            TextButton(
                                text = "取消",
                                onClick = {
                                    showConsent = false
                                    speechHint = null
                                },
                            )
                            TextButton(
                                text = "使用在线识别",
                                onClick = {
                                    showConsent = false
                                    // 记住同意（SharedPreferences: asr.allowOnline）
                                    SpeechInput.setAllowOnline(context, true)
                                    onMicTap()
                                },
                            )
                        }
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
    onOpenMemory: () -> Unit,
    onOpenProactive: () -> Unit,
    onOpenCloudLlm: () -> Unit,
    onOpenCloudTools: () -> Unit,
    onOpenLegal: () -> Unit,
    onOpenPersonaEdit: () -> Unit,
    onOpenCapabilities: () -> Unit,
    onOpenLive2DModels: () -> Unit,
    selfTestLines: List<String>,
    selfTestRunning: Boolean,
    onRunSelfTest: () -> Unit,
    /** 角色页那份常驻 Live2D 的控制器（切卡后换模型用；null = WebView 还没就绪） */
    live2d: Live2DController? = null,
    /** 切卡后把新的生效卡回传给 MainShell（按 id/avatarType 重建渲染页：Live2D / 场景后端）。 */
    onActiveCardChanged: (CardStore.Card?) -> Unit = {},
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    var status by remember { mutableStateOf(LlmSession.status) }

    // ---------------- AI 首次语音提示开关（读盘为准；写失败必须如实提示、不能假装成功） ----------------
    var voiceNoticeEnabled by remember {
        mutableStateOf(PrivacyConsent.isVoiceNoticeEnabled(context.filesDir))
    }
    var voiceNoticeMsg by remember { mutableStateOf<String?>(null) }

    // ---------------- 本地模型：可重扫（用户/推送在 App 运行期间放进去的模型） ----------------
    var models by remember { mutableStateOf(LlmSession.listModels(context)) }
    var modelMsg by remember { mutableStateOf<String?>(null) }
    // 进设置页自动重扫一次：成本极低（只读目录），但能立刻发现"刚 push 进去的模型"
    LaunchedEffect(Unit) {
        models = LlmSession.listModels(context)
        if (models.isNotEmpty()) Log.i(TAG, "settings: rescan found ${models.size} model(s)")
    }


    // ---------------- 角色卡 ----------------
    var cards by remember { mutableStateOf(CardStore.list(context)) }
    var cardStatus by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    val cardHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun refreshCards() {
        cards = CardStore.list(context)
    }

    fun finishImport(result: CardStore.ImportResult) {
        when (result) {
            is CardStore.ImportResult.Ok -> {
                refreshCards()
                cardStatus = "导入成功：${result.card.name}（${result.entries} 个条目，" +
                    "${result.bytes / (1024 * 1024)} MB）。点卡片名字即可切换。"
                Log.i(TAG, "card imported: id=${result.card.id} entries=${result.entries}")
            }
            is CardStore.ImportResult.Failed -> {
                cardStatus = "导入失败：${result.message}"
                Log.w(TAG, "card import failed: ${result.message}")
            }
        }
    }

    /** 后台解压（进度回调切主线程），导入完刷新列表。 */
    fun startImport(file: File) {
        if (importing) return
        importing = true
        cardStatus = "正在导入 ${file.name}…"
        Thread({
            val result = CardStore.import(context, file) { done, total ->
                cardHandler.post { cardStatus = "解压中… $done/$total" }
            }
            cardHandler.post {
                importing = false
                finishImport(result)
            }
        }, "livetts-card-import").start()
    }

    /**
     * 「扫描并导入」：**逐个**导入 importDir 下所有 `.lcard`（不是只导最后一张）。
     * 真机上用户一次放两张卡（小卡 + 完整卡），必须都进列表；进度按 (第几张/总数) 显示。
     */
    fun importFromAppDir() {
        val found = CardStore.scanImportSources(context)
        if (found.isEmpty()) {
            cardStatus = "没找到 .lcard。把卡放进：" + CardStore.importDir(context).absolutePath
            return
        }
        if (importing) return
        importing = true
        cardStatus = "发现 ${found.size} 张卡，开始导入…"
        Thread({
            var ok = 0
            val fails = ArrayList<String>()
            found.forEachIndexed { index, file ->
                cardHandler.post { cardStatus = "导入 ${index + 1}/${found.size}：${file.name}…" }
                val result = CardStore.import(context, file) { done, total ->
                    cardHandler.post {
                        cardStatus = "导入 ${index + 1}/${found.size}：${file.name} ${done}/${total}"
                    }
                }
                when (result) {
                    is CardStore.ImportResult.Ok -> ok++
                    is CardStore.ImportResult.Failed -> fails += "${file.name}: ${result.message}"
                }
            }
            cardHandler.post {
                importing = false
                refreshCards()
                cardStatus = if (fails.isEmpty()) {
                    "导入完成：${ok}/${found.size} 张卡。点卡片名字即可切换。"
                } else {
                    "导入 ${ok}/${found.size} 张成功；失败：" + fails.joinToString("；")
                }
            }
        }, "livetts-card-import-all").start()
    }

    fun switchCard(card: CardStore.Card?) {
        val applied = if (card == null) {
            CardStore.switchToBuiltin(context); null
        } else {
            CardStore.switchTo(context, card)
        }
        // 声音：CardStore.applyActive 已把新卡的卡内语音（或内置）排给 ConversationController.setVoice。
        // 顺手预热新声音（静音时内部自动跳过）：新引擎在下次朗读时按需创建，语气词缓存重新合成。
        ConversationController.warmVoice(context)
        refreshCards()
        // ---- 形象：更新当前卡 → MainShell 的 key(id, avatarType) 变化 → 重建渲染页 ----
        // 新的 Live2D 页在自己的 onController 里走 AvatarLoader "boot"（卡内嵌 > 绑定外置 > 无）；
        // 场景卡（PMX/glTF/Spine）由 character/*.html + scene.js 自己加载，不经过 AvatarLoader。
        // 这里不再对旧控制器调 AvatarLoader：那个 WebView 马上会被销毁。
        onActiveCardChanged(applied)
        val targetName = applied?.name ?: "默认人格"
        val personaNote = "下一轮回答会先重建 warm 快照（真机约 30 s，模拟器约 10 s）。"
        val sceneType = applied?.takeIf { it.live2dEntry == null && it.avatarType != null }?.avatarType
        cardStatus = when {
            sceneType != null ->
                "已切到 $targetName：台词/人格/声音已换，形象由场景渲染（$sceneType）加载中…$personaNote"
            applied == null -> "已切回默认：使用默认台词与人格，形象已清空。$personaNote"
            applied.live2dEntry != null ->
                "已切到 $targetName：台词/人格/声音已换，形象加载中（卡内 Live2D）。$personaNote"
            else ->
                "已切到 $targetName：台词/人格/声音已换，形象加载中（绑定的外置 Live2D，若无绑定则内置）。$personaNote"
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri != null && !importing) {
            importing = true
            cardStatus = "正在读取所选文件…"
            Thread({
                val result = CardStore.importUri(
                    context,
                    open = { u -> context.contentResolver.openInputStream(u) },
                    uri = uri,
                )
                cardHandler.post {
                    importing = false
                    finishImport(result)
                }
            }, "livetts-card-import-uri").start()
        }
    }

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
            // ---------------- 能力总览（靠上：用户一定要知道自己能开什么、能关什么、在哪里改） ----------------
            SmallTitle("能力")
            Card {
                BasicComponent(
                    title = "能力总览",
                    summary = "有哪些能力、现在开/关了什么、在哪里改 —— 都在这里",
                    onClick = onOpenCapabilities,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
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
            Card {
                BasicComponent(
                    title = "主动关怀",
                    summary = "时段问候 · 随机小事件 · 安静时段；只在 App 可见时开口",
                    onClick = onOpenProactive,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
            }

            SmallTitle("对话与联网")
            Card {
                BasicComponent(
                    title = "云端对话",
                    summary = "OpenAI 兼容端点 · 模式/模型/超时 · API Key 存 Keystore · 隐私确认 · 工具调用",
                    onClick = onOpenCloudLlm,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
            }
            Card {
                BasicComponent(
                    title = "联网智能（工具）",
                    summary = "天气/时间/百科/汇率/算式/单位 · 仅国内或自动按地区 · 我的城市 · 数据源 Key",
                    onClick = onOpenCloudTools,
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
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // 外置 Live2D 模型库 + 当前角色卡绑定（导入/扫描/绑定/解除，三级页）
                    BasicComponent(
                        title = "Live2D 模型库",
                        summary = "外置 Live2D 模型：导入模型文件夹、重新扫描、为当前角色卡绑定或解除外观",
                        onClick = onOpenLive2DModels,
                        endActions = {
                            Icon(
                                imageVector = MiuixIcons.Basic.ArrowRight,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        },
                    )
                    HorizontalDivider()
                    // A10 的"动画流畅度"（60/45/30fps，写 SharedPreferences，立刻生效不重建页面）
                    Live2DSmoothnessRow()
                    val genPrefs = context.getSharedPreferences("live2d_render", android.content.Context.MODE_PRIVATE)
                    var keepGenAnim by remember { mutableStateOf(genPrefs.getBoolean("gen_keep_anim", true)) }
                    Text("生成回复时", fontSize = 13.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "保持动画（20fps）",
                            onClick = {
                                keepGenAnim = true
                                genPrefs.edit().putBoolean("gen_keep_anim", true).apply()
                                ConversationController.setKeepAnimatingDuringGeneration(true)
                            },
                        )
                        TextButton(
                            text = "暂停动画（最快）",
                            onClick = {
                                keepGenAnim = false
                                genPrefs.edit().putBoolean("gen_keep_anim", false).apply()
                                ConversationController.setKeepAnimatingDuringGeneration(false)
                            },
                        )
                    }
                    Text(
                        text = if (keepGenAnim) {
                            "当前：保持动画 —— 生成期间角色降到约 20fps，人物一直在动"
                        } else {
                            "当前：暂停动画 —— 生成期间画面定住，省 CPU、decode 更快"
                        },
                        fontSize = 10.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }


            // ---------------- 语音输入（在线/离线策略，可选）----------------
            var offlineOnly by remember { mutableStateOf(SpeechInput.offlineOnly(context)) }
            SmallTitle("语音输入")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (!SpeechInput.isAvailable(context) || SpeechInput.markedUnusable(context)) {
                        Text(
                            text = "本机不支持系统语音识别；可用键盘上的麦克风键输入。" +
                                "下面的选项是为有可用识别服务的设备准备的。",
                            fontSize = 11.sp,
                            color = colors.error,
                        )
                    }
                    // 识别语言：中文（默认）/ 日本語 / 自动
                    var asrLang by remember { mutableStateOf(SpeechInput.languageMode(context)) }
                    Text(
                        text = "识别语言：" + when (asrLang) {
                            "ja" -> "日本語"
                            "auto" -> "自动（探测到的第一个）"
                            else -> "中文（简体）"
                        },
                        fontSize = 13.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "中文（简体）",
                            onClick = {
                                asrLang = "zh"
                                SpeechInput.setLanguageMode(context, "zh")
                            },
                        )
                        TextButton(
                            text = "日本語",
                            onClick = {
                                asrLang = "ja"
                                SpeechInput.setLanguageMode(context, "ja")
                            },
                        )
                        TextButton(
                            text = "自动",
                            onClick = {
                                asrLang = "auto"
                                SpeechInput.setLanguageMode(context, "auto")
                            },
                        )
                    }
                    Text(
                        text = if (offlineOnly) {
                            "识别方式：仅离线（端侧不可用时直接提示，永不联网）"
                        } else {
                            "识别方式：自动（端侧优先，云端需要你同意）"
                        },
                        fontSize = 13.sp,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "自动",
                            onClick = {
                                offlineOnly = false
                                SpeechInput.setOfflineOnly(context, false)
                            },
                        )
                        TextButton(
                            text = "仅离线",
                            onClick = {
                                offlineOnly = true
                                SpeechInput.setOfflineOnly(context, true)
                            },
                        )
                    }
                    Text(
                        text = "在线识别会把你的语音发送到 Google 的语音服务；" +
                            "选「仅离线」则永不走云端识别。不点麦克风时不发起任何网络请求。",
                        fontSize = 10.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }
            // ---------------- 角色卡 .lcard ----------------
            // 导入即切换：Live2D 形象 + 台词库 + 人格（卡内 .ms 语音暂不支持）
            SmallTitle("角色卡")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    val activeId = CardStore.activeId(context)
                    val activeName = cards.firstOrNull { it.id == activeId }?.name ?: activeId
                    Text(
                        text = "当前：" + (activeName ?: "未选择角色卡（默认台词/人格）"),
                        fontSize = 13.sp,
                    )
                    Text(
                        text = ConversationController.personaSource(),
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    // 当前作用域的自定义人格（override）与当前卡人格；从编辑页返回本页会重新组合并重读。
                    run {
                        val editCard = cards.firstOrNull { it.id == activeId }
                        val editCardPersona = editCard?.personaFile
                            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
                            ?.trim()
                            ?.takeIf { it.isNotEmpty() }
                        val personaEditSummary = PersonaOverrides.summary(
                            override = PersonaOverrides.read(
                                context.filesDir,
                                PersonaOverrides.scopeForCard(activeId),
                            ),
                            cardPersona = editCardPersona,
                        )
                        BasicComponent(
                            title = "人格编辑",
                            summary = "$personaEditSummary · 自定义人格只覆盖当前角色卡（无卡时覆盖默认人格），不改角色卡文件",
                            onClick = onOpenPersonaEdit,
                            endActions = {
                                Icon(
                                    imageVector = MiuixIcons.Basic.ArrowRight,
                                    contentDescription = null,
                                    modifier = Modifier.size(14.dp),
                                )
                            },
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    }
                    if (cardStatus != null) {
                        Text(
                            text = cardStatus!!,
                            fontSize = 12.sp,
                            color = if (importing) colors.onSurfaceVariantSummary else colors.primary,
                        )
                    }
                    if (cards.isEmpty()) {
                        Text(
                            text = "还没有导入角色卡。把 .lcard 放进\n" +
                                "${CardStore.importDir(context).absolutePath}\n" +
                                "后点下面「扫描并导入」，或用文件选择器导入。",
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    cards.forEach { card ->
                        val isActive = card.id == activeId
                        BasicComponent(
                            title = card.name + if (isActive) " · 使用中" else "",
                            summary = "id=${card.id}" +
                                (" · " + card.voiceNote + " · " + card.language) +
                                (card.subtitle.takeIf { it.isNotEmpty() }?.let { " · $it" } ?: ""),
                            onClick = { if (!isActive) switchCard(card) },
                        )
                    }
                    BasicComponent(
                        title = "默认（不使用角色卡）",
                        summary = if (activeId == null) "使用中（默认台词 + 默认人格 · 无形象）" else "切回默认台词/人格（清空形象）",
                        onClick = { if (activeId != null) switchCard(null) },
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (!importing) {
                                    runCatching {
                                        importLauncher.launch(arrayOf("application/zip", "*/*"))
                                    }.onFailure { cardStatus = "打不开文件选择器：${it.message}" }
                                }
                            },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColorsPrimary(),
                        ) {
                            Text(if (importing) "导入中…" else "导入 .lcard…", fontSize = 13.sp)
                        }
                        Button(
                            onClick = { if (!importing) importFromAppDir() },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text("扫描并导入", fontSize = 13.sp)
                        }
                    }
                    Text(
                        text = "导入后立即切换：角色形象（Live2D）+ 台词库 + 人格。" +
                            "卡内 MindSpore 语音（.ms，arm64）可用；不兼容时回退内置 ONNX 语音。",
                        fontSize = 10.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            // ---------------- 记忆与日记（当前卡；鸿蒙 2.0.1 对齐）----------------
            SmallTitle("记忆")
            Card {
                BasicComponent(
                    title = "记忆与日记",
                    summary = "查看她记住的事实、关系状态与最近 7 天日记；" +
                        "只存在本机，可在面板里逐条删除或清空",
                    onClick = onOpenMemory,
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
                    if (status.state == LlmSession.State.LOADING && status.modelName != null) {
                        // 切换/重载期间必须给用户一个明确的进度提示，否则像是卡死
                        Text(
                            text = "正在加载 ${status.modelName}…（会先释放旧模型）",
                            fontSize = 12.sp,
                            color = colors.primary,
                        )
                    }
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
                    // 上一轮的耗时分解（debug 信息放这里，不放角色首页）
                    Text(
                        text = "上一轮：" + ConversationController.lastTiming.ifEmpty { "—" },
                        fontSize = 11.sp,
                        color = colors.onSurfaceVariantSummary,
                    )

                    // ---- 模型选择（对标鸿蒙的 ModelPicker）----
                    // 为什么要有：以前是"自动挑最大的 gguf"，用户手机里同时有 2B/4B 时
                    // 没法选小的（省内存/更快）。列表来自 LlmSession.listModels()（四路径扫描），
                    // 点击切换走 LlmSession.switchModel()（先生成检查 → free → load → 失败回滚），
                    // 选择写进 SharedPreferences，下次启动沿用。
                    // 列表来自 LlmSession.listModels()（四路径扫描，任意时刻可重扫）：
                    // 进设置页自动扫一次 + 「重新扫描」按钮，用户/推送在 App 运行期间放进去的模型
                    // 不用重启就能看到（用户报过"模型找不到了"）。
                    if (models.isNotEmpty()) {
                        HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                        Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                            Text(
                                text = "可选模型（点击加载 / 切换）",
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "重新扫描",
                                onClick = {
                                    models = LlmSession.listModels(context)
                                    modelMsg = "扫描完成：${models.size} 个模型"
                                    Log.i(TAG, "model rescan: ${models.map { it.name }}")
                                },
                                minWidth = 0.dp,
                                minHeight = 28.dp,
                                insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            )
                        }
                        // 默认策略（用户决策"先快"）：无偏好时取最小的；最小的那个标「推荐：更快」
                        // 推荐标记只给"能用的"模型：坏文件不参与（否则 broken.gguf 会被推荐）
                        val fastestPath = models.filter { it.problem == null }
                            .minByOrNull { it.sizeMb }?.path
                        models.forEach { model ->
                            val selected = model.path == status.modelPath
                            val isFastest = model.path == fastestPath
                            val summary = buildString {
                                append("${model.sizeMb} MB")
                                when {
                                    selected -> append(" · 使用中")
                                    else -> append(" · 点击加载")
                                }
                                if (isFastest) append(" · 推荐：更快（默认）")
                                else if (!selected) append(" · 质量更好但更慢")
                                if (model.problem != null) append(" · ⚠ ${model.problem}")
                            }
                            BasicComponent(
                                title = model.name,
                                summary = summary,
                                onClick = {
                                    if (selected) return@BasicComponent
                                    val p = model.problem
                                    if (p != null) {
                                        // 坏文件必须说清楚是"文件不完整"，不能装作找不到
                                        modelMsg = "这个模型文件不完整（${model.sizeMb} MB）：$p"
                                        Log.w(TAG, "model rejected: ${model.name} $p")
                                        return@BasicComponent
                                    }
                                    val accepted = LlmSession.switchModel(context, model.path)
                                    modelMsg = if (accepted) {
                                        "正在加载 ${model.name}…"
                                    } else {
                                        "切换被拒绝（生成中或另一个加载在跑），稍后再试"
                                    }
                                    Log.i(
                                        TAG,
                                        "model switch requested: ${model.name} accepted=$accepted",
                                    )
                                },
                            )
                        }
                    } else {
                        Text(
                            text = "没有找到模型文件。点「重新扫描」可以重试；" +
                                "把 .gguf 放进 models/ 后不用重启。",
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (modelMsg != null) {
                        Text(
                            text = modelMsg!!,
                            fontSize = 11.sp,
                            color = colors.primary,
                        )
                    }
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

            // ---------------- AI 生成与合规（始终可见，不折叠、不隐藏） ----------------
            SmallTitle("AI 生成与语音提示")
            Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                BasicComponent(
                    title = "首次播放 AI 语音提示",
                    summary = "首次真正朗读前播一次「${PrivacyConsent.AI_VOICE_TEXT}」，默认开启。" +
                        "关闭期间不播放、也不记为已播；之后重新打开时若尚未播过，下次朗读前会补播一次。",
                    endActions = {
                        Switch(
                            checked = voiceNoticeEnabled,
                            onCheckedChange = { next ->
                                val ok = PrivacyConsent.setVoiceNoticeEnabled(context.filesDir, next)
                                if (ok) {
                                    voiceNoticeEnabled = next
                                    voiceNoticeMsg = if (next) {
                                        "开关已保存：若首次提示尚未播过，下次朗读前会补播一次"
                                    } else {
                                        "开关已保存：关闭期间不会播放提示，也不会记为已播"
                                    }
                                } else {
                                    // 写盘失败：保持原开关状态（不回显成功），明确报错
                                    voiceNoticeMsg = "保存失败：无法写入语音提示开关，请检查存储空间后重试"
                                }
                            },
                        )
                    },
                )
                if (voiceNoticeMsg != null) {
                    Text(
                        text = voiceNoticeMsg!!,
                        fontSize = 11.sp,
                        color = if (voiceNoticeMsg!!.startsWith("保存失败")) {
                            colors.error
                        } else {
                            colors.onSurfaceVariantSummary
                        },
                        modifier = Modifier.padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    )
                }
            }

            SmallTitle("关于与法律条款")
            Card {
                BasicComponent(
                    title = "关于与法律条款",
                    summary = "应用版本 · AI 生成内容说明 · 《隐私政策》《用户协议》全文（v${LegalDocuments.VERSION_NAME}）",
                    onClick = onOpenLegal,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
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
