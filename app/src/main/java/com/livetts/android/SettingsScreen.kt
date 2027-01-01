package com.livetts.android

import android.util.Log
import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.ConversationController
import com.livetts.android.core.AiDisclosure
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import com.livetts.android.core.CardStore
import com.livetts.android.core.LlmSession
import com.livetts.android.core.SpeechInput
import com.livetts.android.live2d.Live2DSmoothnessRow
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
import top.yukonga.miuix.kmp.basic.TextButtonColors
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.Colors
import top.yukonga.miuix.kmp.theme.MiuixTheme

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.*
@Composable
internal fun SettingsScreen(
    page: Screen,
    navigate: (Screen) -> Unit,
    report: List<String>,
    onBack: () -> Unit,
    onOpenReminder: () -> Unit,
    onOpenLegal: () -> Unit,
    onOpenMode: () -> Unit,
    onReplayOnboarding: () -> Unit,
    selfTestLines: List<String>,
    selfTestRunning: Boolean,
    onRunSelfTest: () -> Unit,
    /** Parent recreates the stage only when the selected character changes. */
    onSelected: (CardStore.Card?) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    var status by remember { mutableStateOf(LlmSession.status) }

    // ---------------- 本地模型：可重扫（用户/推送在 App 运行期间放进去的模型） ----------------
    var models by remember { mutableStateOf(emptyList<LlmSession.ModelChoice>()) }
    var modelMsg by remember { mutableStateOf<String?>(null) }
    var revision by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(page, revision) {
        if (page == Screen.Models) models = withContext(Dispatchers.IO) { LlmSession.listModels(context) }
    }

    // ---------------- 角色卡 ----------------
    var cards by remember { mutableStateOf(emptyList<CardStore.Card>()) }
    var catalogVersion by remember { androidx.compose.runtime.mutableIntStateOf(0) }
    LaunchedEffect(page, catalogVersion) {
        if (page == Screen.Cards) cards = withContext(Dispatchers.IO) { CardStore.list(context) }
    }
    var cardStatus by remember { mutableStateOf<String?>(null) }
    var importing by remember { mutableStateOf(false) }
    val cardHandler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }

    fun refreshCards() {
        catalogVersion++
    }

    fun finishImport(result: CardStore.ImportResult) {
        when (result) {
            is CardStore.ImportResult.Ok -> {
                refreshCards()
                cardStatus = "导入成功：${result.card.name}（${result.entries} 个条目，" +
                    "${result.bytes / (1024 * 1024)} MB）。请点「切换」使用。"
                Log.i(TAG, "card imported: id=${result.card.id} entries=${result.entries}")
            }
            is CardStore.ImportResult.Failed -> {
                cardStatus = "导入失败：${result.message}"
                Log.w(TAG, "card import failed: ${result.message}")
            }
        }
    }

    /** 后台解压（进度回调切主线程），导入完刷新列表。 */
    fun importFromAppDir() {
        if (importing) return
        importing = true
        cardStatus = "正在扫描 .lcard…"
        Thread({
            // 目录扫描放后台线程，避免主线程 IO
            val found = CardStore.scanImportSources(context)
            if (found.isEmpty()) {
                cardHandler.post {
                    importing = false
                    cardStatus = "没找到 .lcard。把卡放进：" + CardStore.importDir(context).absolutePath
                }
                return@Thread
            }
            cardHandler.post { cardStatus = "发现 ${found.size} 张卡，开始导入…" }
            var ok = 0
            val fails = ArrayList<String>()
            found.forEachIndexed { index, file ->
                cardHandler.post { cardStatus = "导入 ${index + 1}/${found.size}：${file.name}…" }
                val result = CardStore.import(context, file) { done, total ->
                    if (done == total || done % 16 == 0) cardHandler.post {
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
                    "导入完成：${ok}/${found.size} 张卡。请点「切换」使用。"
                } else {
                    "导入 ${ok}/${found.size} 张成功；失败：" + fails.joinToString("；")
                }
            }
        }, "livetts-card-import-all").start()
    }

    fun switchCard(card: CardStore.Card?) {
        if (ConversationController.busy || com.livetts.android.core.CloudChat.generating || LlmSession.generating || importing) {
            cardStatus = "请等当前操作完成后再切换角色"
            return
        }
        ConversationController.switchingCard = true
        val applied = try {
            if (card == null) {
                CardStore.switchToBuiltin(context); null
            } else {
                CardStore.switchTo(context, card)
            }
        } finally { ConversationController.switchingCard = false }
        // 切卡：清除上一轮对话情绪与待恢复任务
        ConversationController.onCardChanged()
        onSelected(applied)
        cardStatus = "已切换到 " + (applied?.name ?: "内置 HK416")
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
                title = when(page) { Screen.Cards -> "角色卡"; Screen.Models -> "本地模型"; else -> "设置" },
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
        // 宽屏/横屏下内容最宽 760dp 并居中，与陪伴空间、提醒页同一版心。
        Box(Modifier.padding(innerPadding).fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        Column(
            modifier = Modifier
                .widthIn(max = 760.dp)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (page == Screen.Settings) {
            SmallTitle("角色与对话")
            Card {
                BasicComponent(title = "角色卡", summary = "导入、切换与管理外观", onClick = { navigate(Screen.Cards) })
                BasicComponent(title = "本地模型", summary = modelLine(status), onClick = { navigate(Screen.Models) })
            }
            CompanionPanel()
            // DS-14：人设编辑面板（自带 SmallTitle("角色人设") + Card，无参数）
            PersonaEditPanel()
            // DS-12：联网工具面板（自带 SmallTitle("联网智能") + Card，隐私门已接入 PrivacyConsent）
            CloudToolsPanel()
            // RC04 DS-15：主动关怀面板（自带 SmallTitle("主动关怀") + Card，数据存本机 proactive_v1）
            ProactiveSettingsPanel()
            SmallTitle("隐私与模式")
            Card {
                BasicComponent(
                    title = "隐私与协议",
                    summary = privacySummary(context),
                    onClick = onOpenLegal,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
                BasicComponent(
                    title = "模式设置",
                    summary = ModeSettings.summary(context),
                    onClick = onOpenMode,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
                BasicComponent(
                    title = "首次引导",
                    summary = "重新查看欢迎页、隐私提示与运行方式选择",
                    onClick = onReplayOnboarding,
                    endActions = {
                        Icon(
                            imageVector = MiuixIcons.Basic.ArrowRight,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                    },
                )
                // RC04 DS-18：首次朗读前的 AI 语音提示开关（界面「AI 生成」标识始终显示、不可关闭）
                var voiceNoticeOn by remember { mutableStateOf(AiDisclosure.isVoiceNoticeEnabled(context)) }
                BasicComponent(
                    title = "首次播放 AI 语音提示",
                    summary = if (voiceNoticeOn) {
                        "首次朗读前播一次「以下内容由人工智能生成」（当前开启）"
                    } else {
                        "已关闭（界面「AI 生成」标识始终显示，不可关闭）"
                    },
                    onClick = {
                        voiceNoticeOn = !voiceNoticeOn
                        AiDisclosure.setVoiceNoticeEnabled(context, voiceNoticeOn)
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

            SmallTitle("角色形象")
            Card {
                // 整张卡统一 16dp 左右内边距：标题、说明、按钮与其它卡片里的 BasicComponent 对齐。
                Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // A10 的"动画流畅度"（60/45/30fps，写 SharedPreferences，立刻生效不重建页面）
                    Live2DSmoothnessRow(horizontalPadding = 0.dp)
                    val genPrefs = remember(context) {
                        context.getSharedPreferences("live2d_render", android.content.Context.MODE_PRIVATE)
                    }
                    var keepGenAnim by remember(genPrefs) {
                        mutableStateOf(genPrefs.getBoolean("gen_keep_anim", true))
                    }
                    Text("生成回复时", fontSize = 13.sp)
                    // 以前两个按钮外观完全一样、看不出当前选中项；现在选中项用主色高亮，
                    // 且用 FlowRow 让 320dp / 大字号下自动换行而不是溢出。
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            text = "保持动画（跟随设置）",
                            colors = choiceColors(keepGenAnim, colors),
                            onClick = {
                                keepGenAnim = true
                                genPrefs.edit().putBoolean("gen_keep_anim", true).apply()
                                ConversationController.setKeepAnimatingDuringGeneration(true)
                            },
                        )
                        TextButton(
                            text = "暂停动画（最快）",
                            colors = choiceColors(!keepGenAnim, colors),
                            onClick = {
                                keepGenAnim = false
                                genPrefs.edit().putBoolean("gen_keep_anim", false).apply()
                                ConversationController.setKeepAnimatingDuringGeneration(false)
                            },
                        )
                    }
                    Text(
                        text = if (keepGenAnim) {
                            "当前：保持动画 —— 生成期间跟随「动画流畅度」设置，不额外限制帧率"
                        } else {
                            "当前：暂停动画 —— 生成期间画面定住，省 CPU、decode 更快"
                        },
                        fontSize = 13.sp,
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
                            fontSize = 13.sp,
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
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            text = "中文（简体）",
                            colors = choiceColors(asrLang == "zh", colors),
                            onClick = {
                                asrLang = "zh"
                                SpeechInput.setLanguageMode(context, "zh")
                            },
                        )
                        TextButton(
                            text = "日本語",
                            colors = choiceColors(asrLang == "ja", colors),
                            onClick = {
                                asrLang = "ja"
                                SpeechInput.setLanguageMode(context, "ja")
                            },
                        )
                        TextButton(
                            text = "自动",
                            colors = choiceColors(asrLang == "auto", colors),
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
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(
                            text = "自动",
                            colors = choiceColors(!offlineOnly, colors),
                            onClick = {
                                offlineOnly = false
                                SpeechInput.setOfflineOnly(context, false)
                            },
                        )
                        TextButton(
                            text = "仅离线",
                            colors = choiceColors(offlineOnly, colors),
                            onClick = {
                                offlineOnly = true
                                SpeechInput.setOfflineOnly(context, true)
                            },
                        )
                    }
                    Text(
                        text = "在线识别会把你的语音发送到 Google 的语音服务；" +
                            "选「仅离线」则永不走云端识别。不点麦克风时不发起任何网络请求。",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
            }

            var advanced by rememberSaveable { mutableStateOf(false) }
            Card { BasicComponent(title = if (advanced) "收起诊断" else "设备诊断", summary = "语音自检与运行环境", onClick = { advanced = !advanced }) }
            if (advanced) {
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
                                fontSize = 13.sp,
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
            }
            }
            if (page == Screen.Cards) {
                CardLibrary(cards, importing, cardStatus, ::switchCard, ::refreshCards,
                    { importLauncher.launch(arrayOf("*/*")) }, ::importFromAppDir)
            }
            if (page == Screen.Models) {
                ModelImport { revision++ }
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
                    if (status.hint.isNotEmpty() && status.state != LlmSession.State.NO_MODEL) {
                        Text(status.hint, fontSize = 13.sp, color = colors.error)
                    }
                    if (status.isLoaded) {
                        Text("加载用时 ${status.loadMs} ms · 内存 ${status.rssMb} MB",
                            color = colors.onSurfaceVariantSummary, fontSize = 13.sp)
                    }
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
                                    revision++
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
                            val selected = status.isLoaded && model.path == status.modelPath
                            val isFastest = model.path == fastestPath
                            val summary = buildString {
                                append("${model.sizeMb} MB")
                                when {
                                    selected -> append(" · 使用中")
                                    else -> append(" · 点击加载")
                                }
                                if (isFastest) append(" · 占用空间最小")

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
                            text = "请选择本机上的 GGUF 文件，或" +
                                "将它放入应用的 models 目录。",
                            fontSize = 13.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                    if (modelMsg != null) {
                        Text(
                            text = modelMsg!!,
                            fontSize = 13.sp,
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
            }
        }
        }
    }
}
private const val TAG = "LiveSettings"
/** 设置页「隐私与协议」入口的摘要行（只读小文件，主线程安全）。 */
private fun privacySummary(context: Context): String =
    if (PrivacyConsent.isAgreed(context)) {
        "已同意隐私政策（版本 v${PrivacyConsent.POLICY_VERSION}）· 查看全文 / 撤回同意"
    } else {
        val v = PrivacyConsent.agreedVersion(context)
        if (v.isNotEmpty()) {
            "隐私政策已更新（已同意 v$v，当前 v${PrivacyConsent.POLICY_VERSION}）· 需重新同意，云端能力已停用"
        } else {
            "尚未同意 · 仅本地模式（云端对话 / 联网工具 / 在线语音识别已停用）"
        }
    }
/** 二选一/多选一按钮的选中态配色：选中 = 主色底 + onPrimary，未选中 = pill 底 + 正文色。 */
@Composable
private fun choiceColors(selected: Boolean, colors: Colors): TextButtonColors =
    ButtonDefaults.textButtonColors(
        color = if (selected) colors.primary else colors.secondaryVariant,
        textColor = if (selected) colors.onPrimary else colors.onSecondaryVariant,
    )
private fun modelLine(status: LlmSession.Status): String = when (status.state) {
    LlmSession.State.NEW -> "模型：还没检查"
    LlmSession.State.NO_MODEL -> "模型：尚未导入 GGUF"
    LlmSession.State.LOADING -> "模型：加载中…"
    LlmSession.State.READY ->
        "模型：已加载 ${status.modelName} ${status.modelMb} MB · 常驻（切页不卸载）"
    LlmSession.State.FAILED -> "模型加载失败：${status.error}"
}
