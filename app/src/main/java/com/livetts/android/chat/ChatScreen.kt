package com.livetts.android.chat

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.PrivacyConsent
import com.livetts.android.core.*
import com.livetts.android.core.Companion as Assistant
import com.livetts.android.persona.ReplyParser
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 文字对话页（独立于角色页 ConversationController）。
 *
 * DS-03 新增：
 * - 顶部固定显示「当前模型」（云端：模型名 + 配置名 + 主机；本地：本地模型状态）。
 * - 对话页内「切换」可展开已保存配置列表（名称/模型/当前标记），一键切换并持久化 activeId；
 *   切换成功/失败、本地模型模式、仅本次使用均有明确文字提示。
 * - 网络请求进行中切换配置：本页请求序号立即作废旧回调（CloudChat 内部同时作废旧 generation 并断开），
 *   旧配置的回复不会写进新会话；旧 worker 结束前发送会被拒绝并提示。
 * - 新增 / 编辑 / 复制 / 删除 / 测试连接在 设置 → 陪伴 → 对话服务（CompanionPanel）里完成。
 */
@Composable
fun ChatScreen(onToday:()->Unit, onBack: () -> Unit, onModels: () -> Unit) {
    val context = LocalContext.current
    val app = context.applicationContext
    val colors = MiuixTheme.colorScheme
    val activeId = CardStore.activeId(context)
    val card = remember(activeId) { CardStore.active(context) }
    val name = card?.name ?: "HK416"
    val dialogue = remember(activeId) { Dialogue.forCard(card?.id) }
    val turns by dialogue.turns.collectAsState()
    val list = rememberLazyListState()
    val main = remember { Handler(Looper.getMainLooper()) }
    val scope = rememberCoroutineScope()
    var status by remember { mutableStateOf(LlmSession.status) }
    var draft by rememberSaveable { mutableStateOf("") }
    var pending by remember { mutableStateOf("") }
    var streaming by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var noticeIsError by remember { mutableStateOf(true) }
    val running = pending.isNotEmpty()

    // ---- 云端配置展示态（只读内存态；密钥从不进入 UI；读盘/网络全部在 IO）----
    var cloudOn by remember { mutableStateOf(CloudChat.enabled) }
    var cloudSaved by remember { mutableStateOf(CloudChat.saved) }
    var cloudProfile by remember { mutableStateOf(CloudChat.currentProfileName) }
    var cloudModel by remember { mutableStateOf(CloudChat.modelName) }
    var cloudHost by remember { mutableStateOf(CloudChat.currentEndpointHost) }
    fun refreshCloud() {
        cloudOn = CloudChat.enabled
        cloudSaved = CloudChat.saved
        cloudProfile = CloudChat.currentProfileName
        cloudModel = CloudChat.modelName
        cloudHost = CloudChat.currentEndpointHost
    }

    // ---- 快速切换面板 ----
    var switcher by remember { mutableStateOf(false) }
    var savedRows by remember { mutableStateOf(emptyList<CloudChat.Profile>()) }
    var rowsLoading by remember { mutableStateOf(false) }
    var switchBusy by remember { mutableStateOf(false) }
    // 本页请求序号：切换 / 停止时递增，旧监听器的回调据此丢弃（CloudChat 内部 generation 是第二道/第一道防线）
    var seq by remember { mutableStateOf(0) }

    fun refreshRows() {
        scope.launch {
            rowsLoading = true
            val result = withContext(Dispatchers.IO) {
                runCatching { CloudChat.readSavedProfiles(app)?.entries.orEmpty() }
            }
            rowsLoading = false
            result.onSuccess { savedRows = it }.onFailure { savedRows = emptyList() }
        }
    }

    fun switchTo(p: CloudChat.Profile) {
        if (switchBusy) return
        // 全局隐私门（DS-13 PrivacyConsent，fail-closed）：未同意隐私政策时不得从对话页启用云端会话
        if (!runCatching { PrivacyConsent.isAgreed(app) }.getOrDefault(false)) {
            notice = "需先同意隐私政策（设置 → 隐私与协议）后才能切换到云端对话"
            noticeIsError = true
            return
        }
        switchBusy = true
        val wasCloudRunning = CloudChat.generating
        if (wasCloudRunning) {
            // 立即作废本页旧请求的 UI 回调：旧配置的回复绝不能写进新会话
            seq += 1
            pending = ""
            streaming = ""
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { CloudChat.switchProfile(CloudProfile(app).backend, p.id) }
                refreshCloud()
                switcher = false
                notice = if (wasCloudRunning) "已切换到「${p.displayName}」· 当前模型 ${p.model}；上一条云端回复已停止"
                else "已切换到「${p.displayName}」· 当前模型 ${p.model}"
                noticeIsError = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refreshCloud()
                notice = when (e) {
                    is CloudProfileException -> e.message ?: "切换失败，请检查该配置"
                    is IllegalStateException -> e.message ?: "当前正在回复或播放，请稍后再切换"
                    else -> "切换失败，请稍后重试"
                }
                noticeIsError = true
            } finally {
                switchBusy = false
                refreshRows()
            }
        }
    }

    fun switchToLocal() {
        if (switchBusy) return
        switchBusy = true
        val wasCloudRunning = CloudChat.generating
        if (wasCloudRunning) {
            seq += 1
            pending = ""
            streaming = ""
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) { CloudChat.useLocal(CloudProfile(app).backend) }
                refreshCloud()
                LlmSession.ensureLoaded(context)
                switcher = false
                notice = if (wasCloudRunning) "已切回本地模型（已保存的云端配置仍保留）；上一条云端回复已停止"
                else "已切回本地模型（已保存的云端配置仍保留）"
                noticeIsError = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                refreshCloud()
                notice = when (e) {
                    is CloudProfileException -> e.message ?: "切换失败，请检查该配置"
                    is IllegalStateException -> e.message ?: "当前正在回复或播放，请稍后再切换"
                    else -> "切换失败，请稍后重试"
                }
                noticeIsError = true
            } finally {
                switchBusy = false
                refreshRows()
            }
        }
    }

    fun send() {
        val input = draft.trim()
        if (input.isEmpty() || pending.isNotEmpty()) return
        Assistant.local(context, card?.id, input)?.let {
            Assistant.diary(context, card?.id, input)
            dialogue.record(input, "", it)
            draft = ""
            notice = ""
            return
        }
        // 纵深防御：即便 CloudChat.enabled 因故仍为 true，全局隐私未同意时也不走云端
        val cloud = CloudChat.enabled && runCatching { PrivacyConsent.isAgreed(app) }.getOrDefault(false)
        if (!cloud && !status.isLoaded) { notice = "请先选择本地模型"; noticeIsError = true; return }
        if (ConversationController.busy) { notice = "角色还在回复，请稍候"; noticeIsError = true; return }
        if (cloud && CloudChat.generating) { notice = "云端正在处理上一条请求，请稍候"; noticeIsError = true; return }
        val prompt = if (cloud) input else ConversationController.buildUserText(Assistant.prompt(context, card?.id, dialogue.prompt(input)), ConversationController.buildUserContext())
        seq += 1
        val mySeq = seq
        val listener = object : LlmSession.GenerateListener {
                override fun onPartial(text: String) {
                    val reply = ReplyParser.parse(text, done = false)
                    val (jp, zh) = ConversationController.normalizeBilingual(reply.jp, reply.zh)
                    main.post { if (mySeq == seq && pending.isNotEmpty()) streaming = zh.ifBlank { jp } }
                }
                override fun onDone(result: LlmSession.GenerateResult) {
                    main.post {
                        if (mySeq != seq) return@post
                        pending = ""
                        streaming = ""
                        val reply = ReplyParser.parse(result.raw, done = true)
                        if (result.error != null || reply.isEmpty) {
                            notice = result.error ?: "没有收到回复，请重试"
                            noticeIsError = true
                            draft = draft.ifBlank { input }
                        } else {
                            val (jp, zh) = ConversationController.normalizeBilingual(reply.jp, reply.zh)
                            Assistant.diary(context, card?.id, input)
                            dialogue.record(input, jp, zh)
                            notice = ""
                            noticeIsError = false
                        }
                    }
                }
            }
        val accepted = if (cloud) CloudChat.generate(ConversationController.systemPrompt, input, listener)
            else LlmSession.generate(ConversationController.systemPrompt, prompt, listener = listener)
        if (accepted) {
            notice = ""
            noticeIsError = false
            pending = input
            draft = ""
        } else {
            notice = if (cloud) "云端会话已关闭或仍在处理上一条，请稍后再试" else "模型正忙，请稍后再试"
            noticeIsError = true
        }
    }

    DisposableEffect(Unit) {
        val offCloud = CloudChat.addObserver { main.post { refreshCloud() } }
        val offLlm = LlmSession.addObserver { newStatus -> main.post { status = newStatus } }
        if (!CloudChat.enabled) LlmSession.ensureLoaded(context)
        onDispose { offCloud(); offLlm() }
    }

    LaunchedEffect(switcher) {
        if (switcher) {
            refreshCloud()
            refreshRows()
        }
    }

    val activeSaving = cloudSaved && cloudProfile.isNotBlank()

    Column(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding().imePadding()
        .padding(horizontal = 16.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 740.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(text = "返回", onClick = onBack)
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = colors.onSurface)
                Text(if (cloudOn) "云端 · 仅发送本轮" else if (status.isLoaded) "本地 · 文字对话" else if (status.state == LlmSession.State.LOADING) "正在加载…" else "尚未加载模型",
                    fontSize = 12.sp, color = colors.onSurfaceSecondary)
            }
            TextButton(text = "今日", onClick = onToday)
            TextButton(text = "模型", onClick = onModels)
        }

        // 当前模型（清晰显示）+ 快速切换入口
        Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(top = 4.dp)
            .background(colors.surfaceVariant, RoundedCornerShape(16.dp)).padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(
                    if (cloudOn) "当前模型 · $cloudModel"
                    else if (status.isLoaded) "当前模型 · 本地模型"
                    else "当前模型 · 本地（未加载）",
                    fontSize = 14.sp, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when {
                        cloudOn && activeSaving -> "云端配置「$cloudProfile」" + (if (cloudHost.isNotBlank()) " · $cloudHost" else "") + " · 已加密保存"
                        cloudOn -> "云端 · 仅本次使用（重启后失效）" + (if (cloudHost.isNotBlank()) " · $cloudHost" else "")
                        else -> "本地模型模式 · 已保存的云端配置仍保留"
                    },
                    fontSize = 12.sp, color = colors.onSurfaceSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            TextButton(text = if (switcher) "收起" else "切换", onClick = { if (!switchBusy) switcher = !switcher })
        }

        if (switcher) {
            Column(
                Modifier.widthIn(max = 740.dp).fillMaxWidth().padding(top = 6.dp)
                    .background(colors.surfaceVariant, RoundedCornerShape(16.dp))
                    .heightIn(max = 320.dp).verticalScroll(rememberScrollState()).padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (rowsLoading && savedRows.isEmpty()) {
                    Text("正在读取已保存的配置…", fontSize = 13.sp, color = colors.onSurfaceSecondary)
                } else if (savedRows.isEmpty()) {
                    Text("还没有保存的云端配置。到 设置 → 陪伴 → 对话服务 中新增。", fontSize = 13.sp, color = colors.onSurfaceSecondary)
                }
                savedRows.forEach { p ->
                    val isCurrent = cloudOn && cloudSaved && p.id == CloudChat.currentProfileId
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                (if (isCurrent) "● " else "") + p.displayName + (if (isCurrent) " · 当前" else ""),
                                fontSize = 14.sp, color = colors.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text("模型：" + p.model, fontSize = 12.sp, color = colors.onSurfaceSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        TextButton(text = if (isCurrent) "使用中" else "切换", onClick = {
                            if (!isCurrent && !switchBusy) switchTo(p)
                        })
                    }
                }
                if (cloudOn) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("本地模型", fontSize = 14.sp, color = colors.onSurface)
                            Text("切回本地对话（保留已保存配置）", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                        }
                        TextButton(text = if (switchBusy) "请稍候" else "切回本地", onClick = {
                            if (!switchBusy && cloudOn) switchToLocal()
                        })
                    }
                } else if (savedRows.isNotEmpty()) {
                    Text("当前为本地模型模式；点上方任一已保存配置即可切回云端对话。", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                }
                if (switchBusy) Text("正在切换配置…", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                Text("新增 / 编辑 / 复制 / 删除 / 测试连接：设置 → 陪伴 → 对话服务", fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
            }
        }

        LaunchedEffect(turns, running) { list.scrollToItem(0) }
        LazyColumn(Modifier.weight(1f).widthIn(max = 740.dp).fillMaxWidth(), state = list,
            reverseLayout = true, contentPadding = PaddingValues(vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp)) {
            if (running) item { Exchange(pending, streaming.ifBlank { "思考中…" }, "") }
            items(turns.asReversed()) { Exchange(it.user, it.zh.ifBlank { it.jp }, it.jp) }
            if (!running && turns.isEmpty()) item {
                Text("和 $name 聊聊吧。回到角色页可以听到语音。", color = colors.onSurfaceSecondary)
            }
        }
        if (notice.isNotBlank()) Text(notice, color = if (noticeIsError) colors.error else colors.primary, fontSize = 13.sp)
        // RC04 DS-18：对话页常驻 AI 生成标识（对齐鸿蒙 HomeDock 常驻标识；与角色页同一文案）。
        Text(
            AiDisclosure.AI_LABEL,
            Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 2.dp),
            fontSize = 11.sp,
            lineHeight = 15.sp,
            color = colors.onSurfaceVariantSummary,
            textAlign = TextAlign.Center,
        )
        Row(Modifier.widthIn(max = 740.dp).fillMaxWidth().background(colors.surfaceVariant, RoundedCornerShape(28.dp))
            .padding(6.dp), verticalAlignment = Alignment.CenterVertically) {
            BasicTextField(value = draft, onValueChange = { draft = it }, modifier = Modifier.weight(1f).padding(horizontal = 12.dp),
                textStyle = TextStyle(fontSize = 16.sp, color = colors.onSurface), singleLine = true,
                cursorBrush = SolidColor(colors.primary), keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { send() }), decorationBox = { field ->
                    Box(Modifier.heightIn(min = 48.dp), contentAlignment = Alignment.CenterStart) {
                        if (draft.isEmpty()) Text("说点什么…", color = colors.onSurfaceVariantSummary)
                        field()
                    }
                })
            Button(onClick = { if (running) ConversationController.stop() else send() }, colors = ButtonDefaults.buttonColorsPrimary()) {
                Text(if (running) "停止" else "发送")
            }
        }
        Text("仅在内存中保留最近 50 轮", Modifier.padding(top = 6.dp), fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
    }
}

@Composable
private fun Exchange(user: String, answer: String, jp: String) {
    val colors = MiuixTheme.colorScheme
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val cap = maxWidth * 0.86f
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(user, Modifier.align(Alignment.End).widthIn(max = cap)
                .background(colors.primary, RoundedCornerShape(20.dp, 20.dp, 4.dp, 20.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp), color = colors.onPrimary, fontSize = 16.sp)
            Column(Modifier.widthIn(max = cap).background(colors.surfaceVariant, RoundedCornerShape(20.dp, 20.dp, 20.dp, 4.dp))
                .padding(horizontal = 16.dp, vertical = 12.dp)) {
                Text(answer, fontSize = 16.sp)
                if (jp.isNotEmpty() && jp != answer) Text(jp, Modifier.padding(top = 6.dp), color = colors.onSurfaceSecondary, fontSize = 13.sp)
                // RC04 DS-18：每条 AI 回复气泡内显式标注（独立一行小字，不改正文样式/对比度）。
                Text(
                    AiDisclosure.AI_BUBBLE_TAG,
                    Modifier.padding(top = 4.dp),
                    fontSize = 11.sp,
                    color = colors.onSurfaceVariantSummary,
                )
            }
        }
    }
}
