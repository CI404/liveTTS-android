package com.livetts.android

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.*
import kotlinx.coroutines.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.CloudChat
import com.livetts.android.core.CloudProfile
import com.livetts.android.core.CloudProfileException
import com.livetts.android.core.ConversationController
import com.livetts.android.core.FollowUp
import com.livetts.android.core.FollowUpCoordinator
import com.livetts.android.core.Companion as Assistant
import com.livetts.android.core.LlmSession
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, lines: Int = 1, change: (String)->Unit) {
    val c = MiuixTheme.colorScheme
    OutlinedTextField(value,change,Modifier.fillMaxWidth(),label = { Text(label,fontSize = 13.sp) },
        keyboardOptions=if(secret) KeyboardOptions(keyboardType=KeyboardType.Password,autoCorrectEnabled=false) else KeyboardOptions.Default,
        singleLine = lines==1,maxLines = lines,
        visualTransformation = if(secret) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor=c.onSurface,unfocusedTextColor=c.onSurface,
            focusedBorderColor=c.primary,unfocusedBorderColor=c.onSurfaceVariantSummary,cursorColor=c.primary,
            focusedLabelColor=c.primary,unfocusedLabelColor=c.onSurfaceSecondary))
}

@Composable
internal fun CompanionPanel() {
    val ctx = LocalContext.current
    val activeId = CardStore.activeId(ctx)
    val card = remember(activeId) { CardStore.active(ctx) }
    // 跟进授权绑定稳定角色 id：内置角色（activeId==null）用 .builtin（与 FollowUpCoordinator 一致）
    val authCardId = activeId ?: FollowUpCoordinator.BUILTIN_CARD_ID
    val id = card?.id
    // RC04：主动问候统一由 ProactiveRuntime 管理（与下方「主动关怀」面板同一数据源，
    // 旧 Companion.greetings 仅在 Proactive 问候关闭时作为兼容回退，避免两个开关状态不一致）。
    var greet by remember { mutableStateOf(ProactiveRuntime.config(ctx).greetingEnabled) }
    var turnMood by remember { mutableStateOf(ConversationController.turnMoodEnabled) }
    var authCount by remember { mutableIntStateOf(0) }
    var showAuths by remember { mutableStateOf(false) }
    var authRows by remember { mutableStateOf(emptyList<FollowUp.Authorization>()) }
    val scope = rememberCoroutineScope()
    // DS-01：只统计当前角色的有效授权——已消耗（dismissed / lastTriggeredAt > 0）与失效的不再计入
    LaunchedEffect(activeId) {
        authCount = withContext(Dispatchers.IO) {
            FollowUpCoordinator.authorizations(ctx)
                .count { it.cardId == authCardId && !it.dismissed && it.lastTriggeredAt <= 0L }
        }
    }
    LaunchedEffect(showAuths, activeId) {
        if (showAuths) authRows = withContext(Dispatchers.IO) {
            FollowUpCoordinator.authorizations(ctx)
                .filter { it.cardId == authCardId && !it.dismissed && it.lastTriggeredAt <= 0L }
        }
    }
    var edit by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(Assistant.memory(ctx,id)) }
    SmallTitle("陪伴 · " + (card?.name ?: "HK416"))
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicComponent(title = "主动问候 · " + if (greet) "已开启" else "已关闭",
                summary = "按早、午、晚、深夜时段主动问候（同「主动关怀」面板，安静时段不开口）。",
                onClick = {
                    greet = !greet
                    ProactiveRuntime.setGreetingEnabled(ctx, greet)
                    // 兼容旧链路：Proactive 问候关闭时 MainActivity 会回退到 Companion.greetings
                    Assistant.enable(ctx, id, greet)
                })
            BasicComponent(title = "对话情绪跟随 · " + if (turnMood) "已开启" else "已关闭",
                summary = "默认关闭。开启后按整轮完整回复匹配表情，朗读结束后平滑恢复；" +
                    "支持 Live2D 与 PMX（不支持表情时安全跳过）。",
                onClick = {
                    turnMood = !turnMood
                    ConversationController.setTurnMoodEnabled(ctx, turnMood)
                })
            BasicComponent(title = "任务跟进授权 · $authCount 条",
                summary = "当前角色的有效授权（已消耗/已失效的不显示）；仅保存在本机，可集中撤销",
                onClick = { showAuths = true })
            BasicComponent(title = "本地长期记忆", summary = "发送「记住：内容」或点此编辑，仅用于本地对话",
                onClick = { edit = !edit })
            if (edit) {
                Field("每行一条，最多 40 条，每条 60 字",notes,lines=6) { notes = it.take(2440) }
                Row {
                    TextButton(text="清空草稿",onClick={ notes = "" })
                    TextButton(text="保存",onClick={
                        val prior=Assistant.memory(ctx,id).lines()
                        val list=notes.lines().filter {it.isNotBlank()}
                        if(list.size>40 || list.any { it !in prior && !com.livetts.android.space.Facts.valid(it) }) {
                            android.widget.Toast.makeText(ctx,"请检查记忆长度、数量及敏感内容",android.widget.Toast.LENGTH_SHORT).show()
                        } else {
                            Assistant.save(ctx,id,notes)
                            notes = Assistant.memory(ctx,id)
                            edit = false
                        }
                    })
                }
            }
        }
    }
    CloudSettings()
    if (showAuths) {
        val info = if (authRows.isEmpty()) "当前角色没有有效的任务跟进授权（已消耗或已失效的授权不显示）。" else
            authRows.joinToString("\n") { "• ${it.title}（角色 ${it.cardId}）" }
        com.livetts.android.space.Confirm("任务跟进授权", info + "\n\n确认撤销会清除全部角色的任务跟进授权；撤销后不再触发，且不随导入导出迁移。",
            { showAuths = false }) {
            showAuths = false
            scope.launch(Dispatchers.IO) {
                FollowUpCoordinator.revokeAll(ctx)
                authCount = 0
            }
        }
    }
}

/**
 * 云端多模型管理（DS-03 / v3）。
 *
 * - 完整管理：新增 / 编辑 / 复制 / 删除 / 重命名（编辑里改名）/ 连接测试 / 快速切换 / 当前使用标记。
 * - 每个配置独立保存接口地址、模型名称、API Key 与自定义名称；密钥只进加密存储，**从不进入 UI 状态/日志/导出**。
 * - 所有读盘（Keystore 解密）、写盘与网络测试都在 Dispatchers.IO；主线程只读 CloudChat 的内存展示态。
 * - 保留：仅本次使用（不写盘）、切回本地（保留已保存配置并持久化本地选择）、切回本地并清除。
 */
@Composable private fun CloudSettings() {
    val ctx = LocalContext.current.applicationContext
    val c = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()

    // 只读内存展示态（主线程安全）
    var online by remember { mutableStateOf(CloudChat.enabled) }
    var stored by remember { mutableStateOf(CloudChat.saved) }
    var failed by remember { mutableStateOf(CloudChat.failed) }
    var activeId by remember { mutableStateOf(CloudChat.currentProfileId) }
    var activeName by remember { mutableStateOf(CloudChat.currentProfileName) }
    var activeModel by remember { mutableStateOf(CloudChat.modelName) }
    var open by remember { mutableStateOf(CloudChat.failed) }

    // 已保存配置列表：只在 IO 线程解密读取
    var rows by remember { mutableStateOf(emptyList<CloudChat.Profile>()) }
    var loading by remember { mutableStateOf(false) }
    var loadError by remember { mutableStateOf("") }

    // 操作态
    var actionBusy by remember { mutableStateOf(false) }
    var actionLabel by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    var noticeIsError by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf("") }        // "" / "draft" / "row:<id>"
    var testTarget by remember { mutableStateOf("") }
    var testMessage by remember { mutableStateOf("") }
    var testOk by remember { mutableStateOf(true) }

    // 表单（新增 / 编辑）
    var formMode by remember { mutableStateOf("") }       // "" / "add" / "edit"
    var editId by remember { mutableStateOf("") }
    var originalEndpoint by remember { mutableStateOf("") }
    var name by remember { mutableStateOf("") }
    var address by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var replaceKey by remember { mutableStateOf(false) }

    var removeAll by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<Pair<String, String>?>(null) }

    fun refreshMemory() {
        online = CloudChat.enabled
        stored = CloudChat.saved
        failed = CloudChat.failed
        activeId = CloudChat.currentProfileId
        activeName = CloudChat.currentProfileName
        activeModel = CloudChat.modelName
    }

    fun friendly(e: Exception): String = when (e) {
        is CloudProfileException -> e.message ?: "请检查配置内容"
        is IllegalStateException -> e.message ?: "当前正在回复或播放，请稍后再切换配置"
        else -> "无法保存本机配置，请检查设备密钥库或稍后重试"
    }

    /**
     * 全局隐私门（DS-13 PrivacyConsent，fail-closed）：未同意隐私政策时不得启用云端会话
     * （新增并启用 / 仅本次使用 / 切换配置）；切回本地、编辑、复制、删除等不启用云端的操作不受限。
     */
    fun privacyGate(): Boolean {
        val agreed = runCatching { PrivacyConsent.isAgreed(ctx) }.getOrDefault(false)
        if (agreed) return true
        notice = "需先同意隐私政策（设置 → 隐私与协议）后才能启用云端对话"
        noticeIsError = true
        open = true
        return false
    }

    fun resetForm() {
        formMode = ""
        editId = ""
        originalEndpoint = ""
        name = ""
        address = ""
        model = ""
        token = ""
        replaceKey = false
        testTarget = ""
        testMessage = ""
    }

    fun loadRows() {
        scope.launch {
            loading = true
            val result = withContext(Dispatchers.IO) {
                runCatching { CloudChat.readSavedProfiles(ctx)?.entries.orEmpty() }
            }
            loading = false
            result.onSuccess { rows = it; loadError = "" }.onFailure { loadError = "读取已保存配置失败，请重试" }
        }
    }

    fun runAction(label: String, onSuccess: () -> Unit = {}, block: suspend () -> String) {
        if (actionBusy) return
        actionBusy = true
        actionLabel = label
        notice = ""
        noticeIsError = false
        scope.launch {
            try {
                val message = withContext(Dispatchers.IO) { block() }
                onSuccess()
                notice = message
                noticeIsError = false
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                notice = friendly(e)
                noticeIsError = true
            } finally {
                refreshMemory()
                actionBusy = false
                actionLabel = ""
                loadRows()
            }
        }
    }

    fun beginAdd() {
        formMode = "add"; editId = ""; originalEndpoint = ""
        name = ""; address = ""; model = ""; token = ""; replaceKey = false
        testTarget = ""; testMessage = ""; notice = ""
    }

    fun beginEdit(p: CloudChat.Profile) {
        formMode = "edit"; editId = p.id; originalEndpoint = p.endpoint
        name = p.displayName; address = p.endpoint; model = p.model
        token = ""; replaceKey = false
        testTarget = ""; testMessage = ""; notice = ""
    }

    fun endpointChanged(): Boolean {
        if (formMode != "edit") return false
        val normalized = runCatching { CloudChat.endpoint(address) }.getOrNull()
        return if (normalized != null) normalized != originalEndpoint else address.trim() != originalEndpoint
    }

    fun saveForm() {
        if (actionBusy || testing.isNotEmpty()) return
        if (!privacyGate()) return
        val mode = formMode
        if (mode == "add") {
            runAction("正在保存配置…", onSuccess = { resetForm() }) {
                val p = CloudChat.addProfile(CloudProfile(ctx).backend, name, address, model, token, activate = true)
                "已保存并启用「${p.displayName}」· 当前模型 ${p.model}"
            }
            return
        }
        if (mode != "edit") return
        val changed = endpointChanged()
        if (replaceKey && token.isBlank()) {
            notice = "请填写新的 API Key，或取消更换以保留原密钥"
            noticeIsError = true
            return
        }
        if (changed && token.isBlank()) {
            notice = "接口地址已变更，请重新填写该接口的 API Key（不会沿用旧密钥）"
            noticeIsError = true
            return
        }
        val id = editId
        val newKey: String? = if (changed || replaceKey || token.isNotEmpty()) token else null
        runAction("正在保存修改…", onSuccess = { resetForm() }) {
            val p = CloudChat.updateProfile(CloudProfile(ctx).backend, id, name, address, model, newKey)
            "已保存「${p.displayName}」· 当前模型 ${p.model}"
        }
    }

    fun saveOnce() {
        if (actionBusy || testing.isNotEmpty()) return
        if (!privacyGate()) return
        runAction("正在启用（仅本次）…", onSuccess = { resetForm() }) {
            val s = CloudChat.useOnce(address, model, token)
            "已启用仅本次使用 · 当前模型 ${s.model}（不写盘，进程退出后失效）"
        }
    }

    fun testForm() {
        if (actionBusy || testing.isNotEmpty()) return
        val mode = formMode
        val id = editId
        val keyForDraft: String? = if (mode == "edit" && !replaceKey && token.isEmpty()) null else token
        testing = "draft"; testTarget = "draft"; testMessage = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                if (mode == "edit") CloudChat.testEdit(ctx, id, address, model, keyForDraft)
                else CloudChat.testDraft(address, model, token)
            }
            testing = ""
            testMessage = result.message
            testOk = result.ok
        }
    }

    fun testRow(p: CloudChat.Profile) {
        if (actionBusy || testing.isNotEmpty()) return
        val tag = "row:" + p.id
        testing = tag; testTarget = tag; testMessage = ""
        scope.launch {
            val result = withContext(Dispatchers.IO) { CloudChat.testProfile(ctx, p.id) }
            testing = ""
            testMessage = result.message
            testOk = result.ok
        }
    }

    DisposableEffect(Unit) {
        val off = CloudChat.addObserver { scope.launch { refreshMemory() } }
        onDispose { off() }
    }
    LaunchedEffect(Unit) { loadRows() }

    val summaryTitle = when {
        online -> "云端 · " + (activeName.ifBlank { activeModel })
        else -> "本地对话"
    }
    val summaryBody = when {
        failed -> "读取失败，已停用联网；可在下方重新保存或测试配置"
        stored -> "当前模型 " + activeModel + " · 本机加密保存 · 重启自动启用"
        online -> "当前模型 " + activeModel + " · 仅本次使用 · 进程退出后失效"
        else -> "未启用云端 · 当前为本地模型模式；已保存的云端配置可随时切换"
    }

    SmallTitle("对话服务")
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            BasicComponent(
                title = summaryTitle,
                summary = summaryBody,
                onClick = {
                    if (!actionBusy && testing.isEmpty()) {
                        open = !open
                        if (open) loadRows()
                    }
                },
            )
            if (notice.isNotBlank()) {
                Text(notice, fontSize = 13.sp, color = if (noticeIsError) c.error else c.primary)
            }
            if (actionBusy) {
                Text(actionLabel.ifBlank { "正在更新配置…" }, fontSize = 13.sp, color = c.onSurfaceSecondary)
            }
            if (!open) {
                if (rows.isNotEmpty()) {
                    Text("已保存 ${rows.size} 个云端配置 · 点上方卡片管理或切换", fontSize = 13.sp, color = c.onSurfaceSecondary)
                }
            } else if (!actionBusy || rows.isNotEmpty()) {
                Text("已保存配置（${rows.size}）", fontSize = 14.sp, color = c.onSurface)
                if (loading && rows.isEmpty()) {
                    Text("正在读取已保存配置…", fontSize = 13.sp, color = c.onSurfaceSecondary)
                }
                if (loadError.isNotBlank()) Text(loadError, fontSize = 13.sp, color = c.error)
                if (rows.isEmpty() && !loading) {
                    Text("还没有保存的云端配置。点「新增配置」填写自定义名称、接口地址、模型名称与 API Key。",
                        fontSize = 13.sp, color = c.onSurfaceSecondary)
                }
                rows.forEach { p ->
                    val isActive = stored && activeId == p.id
                    val rowTesting = testing == "row:" + p.id
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            (if (isActive) "● " else "") + p.displayName + (if (isActive) " · 当前使用" else ""),
                            fontSize = 15.sp, color = c.onSurface, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                        Text("模型：" + p.model, fontSize = 13.sp, color = c.onSurfaceSecondary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(p.endpoint, fontSize = 12.sp, color = c.onSurfaceVariantSummary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                            if (isActive) {
                                Text("使用中", fontSize = 12.sp, color = c.primary)
                            } else {
                                TextButton(text = "切换", onClick = {
                                    if (!actionBusy && testing.isEmpty()) {
                                        if (!privacyGate()) return@TextButton
                                        runAction("正在切换…") {
                                            val s = CloudChat.switchProfile(CloudProfile(ctx).backend, p.id)
                                            "已切换到「${p.displayName}」· 当前模型 ${s.model}"
                                        }
                                    }
                                })
                            }
                            TextButton(text = if (rowTesting) "测试中…" else "测试连接", onClick = {
                                if (!rowTesting) testRow(p)
                            })
                            TextButton(text = "编辑", onClick = {
                                if (!actionBusy && testing.isEmpty()) beginEdit(p)
                            })
                            TextButton(text = "复制", onClick = {
                                if (!actionBusy && testing.isEmpty()) {
                                    runAction("正在复制…") {
                                        val copy = CloudChat.duplicateProfile(CloudProfile(ctx).backend, p.id)
                                        "已复制为「${copy.displayName}」（新 id，仅同接口复制密钥）"
                                    }
                                }
                            })
                            TextButton(text = "删除", onClick = {
                                if (!actionBusy && testing.isEmpty()) deleteTarget = p.id to p.displayName
                            })
                        }
                        if (testTarget == "row:" + p.id && testMessage.isNotBlank()) {
                            Text(testMessage, fontSize = 13.sp, color = if (testOk) c.primary else c.error)
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(c.onSurfaceVariantSummary.copy(alpha = 0.25f)))
                    }
                }
                if (formMode.isNotEmpty()) {
                    val editing = formMode == "edit"
                    val changed = endpointChanged()
                    Text(if (editing) "编辑配置" else "新增配置", fontSize = 15.sp, color = c.onSurface)
                    Field("配置名称（自定义，最多 ${CloudChat.PROFILE_NAME_MAX} 字）", name) { name = it.take(80) }
                    Field("HTTPS 接口地址（含 /v1）", address) { address = it.trim().take(600) }
                    Field("模型名称", model) { model = it.take(300) }
                    if (editing) {
                        if (!changed && !replaceKey && token.isEmpty()) {
                            Text("该配置的密钥已在本机加密保存（不会显示原文）", fontSize = 12.sp, color = c.onSurfaceSecondary)
                            TextButton(text = "更换 API Key", onClick = { replaceKey = true; token = "" })
                        }
                        Text(
                            if (changed) "接口地址已变更：必须重新填写该接口的 API Key，不会沿用旧密钥。"
                            else "密钥留空表示沿用原密钥（仅同接口可用）；更换接口地址时必须重新填写。",
                            fontSize = 12.sp, color = if (changed) c.error else c.onSurfaceSecondary,
                        )
                    }
                    if (!editing || replaceKey || changed || token.isNotEmpty()) {
                        Field("API Key（按服务要求填写）", token, secret = true) { token = it.take(CloudChat.TOKEN_MAX + 100) }
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(text = if (testing == "draft") "测试中…" else "测试连接", onClick = {
                            if (testing != "draft") testForm()
                        })
                        if (!editing) {
                            TextButton(text = "仅本次使用（不保存）", onClick = { saveOnce() })
                        }
                    }
                    if (testTarget == "draft" && testMessage.isNotBlank()) {
                        Text(testMessage, fontSize = 13.sp, color = if (testOk) c.primary else c.error)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = { saveForm() }, colors = ButtonDefaults.buttonColorsPrimary()) {
                            Text(if (editing) "保存修改" else "保存并启用")
                        }
                        TextButton(text = "取消", onClick = { resetForm() })
                    }
                } else {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(text = "＋ 新增配置", onClick = {
                            if (!actionBusy && testing.isEmpty()) beginAdd()
                        })
                        if (online) {
                            TextButton(text = "切回本地（保留配置）", onClick = {
                                if (!actionBusy && testing.isEmpty()) {
                                    runAction("正在切回本地…", onSuccess = { LlmSession.ensureLoaded(ctx) }) {
                                        CloudChat.useLocal(CloudProfile(ctx).backend)
                                        "已切回本地模型；已保存的云端配置仍保留，可随时切回"
                                    }
                                }
                            })
                        }
                        if (online || stored || failed || rows.isNotEmpty()) {
                            TextButton(text = "切回本地并清除配置", onClick = {
                                if (!actionBusy && testing.isEmpty()) removeAll = true
                            })
                        }
                    }
                }
            }
        }
    }

    if (removeAll) {
        // 根主题 LivettsTheme 已提供 Material3 livettsMaterialColors（与 Miuix 同一套色值），
        // 这里不再套默认 darkColorScheme()（否则弹窗色板回到 Material 默认紫）。
        com.livetts.android.space.Confirm(
            "清除云端配置？",
            "将删除本机加密保存的全部云端接口地址、模型名称和密钥，并切回本地模型模式。",
            { removeAll = false },
        ) {
            removeAll = false
            runAction(
                "正在清除…",
                onSuccess = { resetForm(); LlmSession.ensureLoaded(ctx) },
            ) {
                CloudChat.disconnect(CloudProfile(ctx).backend)
                "已切回本地并清除本机保存的云端配置"
            }
        }
    }

    deleteTarget?.let { target ->
        val targetId = target.first
        val display = target.second
        com.livetts.android.space.Confirm(
            "删除配置？",
            "将删除「$display」的接口地址、模型名称与密钥（仅本机）。若它正在使用，会自动切换到另一条已保存配置或本地模式。",
            { deleteTarget = null },
        ) {
            deleteTarget = null
            runAction(
                "正在删除…",
                onSuccess = { if (editId == targetId) resetForm() },
            ) {
                CloudChat.deleteProfile(CloudProfile(ctx).backend, targetId)
                "已删除「$display」"
            }
        }
    }
}
