package com.livetts.android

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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.CloudChat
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
    val id = card?.id
    var greet by remember { mutableStateOf(Assistant.greetings(ctx,id)) }
    var turnMood by remember { mutableStateOf(ConversationController.turnMoodEnabled) }
    var authCount by remember { mutableIntStateOf(0) }
    var showAuths by remember { mutableStateOf(false) }
    var authRows by remember { mutableStateOf(emptyList<FollowUp.Authorization>()) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(Unit) {
        authCount = withContext(Dispatchers.IO) { FollowUpCoordinator.authorizations(ctx).size }
    }
    LaunchedEffect(showAuths) {
        if (showAuths) authRows = withContext(Dispatchers.IO) { FollowUpCoordinator.authorizations(ctx) }
    }
    var edit by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(Assistant.memory(ctx,id)) }
    SmallTitle("陪伴 · " + (card?.name ?: "HK416"))
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicComponent(title = "主动问候 · " + if (greet) "已开启" else "已关闭",
                summary = "回到前台时，早、午、晚各一次。22 点至次日 7 点静音。",
                onClick = { greet = !greet; Assistant.enable(ctx,id,greet) })
            BasicComponent(title = "对话情绪跟随 · " + if (turnMood) "已开启" else "已关闭",
                summary = "默认关闭。开启后按整轮完整回复匹配表情，朗读结束后平滑恢复；" +
                    "支持 Live2D 与 PMX（不支持表情时安全跳过）。",
                onClick = {
                    turnMood = !turnMood
                    ConversationController.setTurnMoodEnabled(ctx, turnMood)
                })
            BasicComponent(title = "任务跟进授权 · $authCount 条",
                summary = "在「今日」任务行点「请角色跟进」授权；仅保存在本机，可集中撤销",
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
        val info = if (authRows.isEmpty()) "当前没有任务跟进授权。" else
            authRows.joinToString("\n") { "• ${it.title}（角色 ${it.cardId}）" }
        com.livetts.android.space.Confirm("任务跟进授权", info + "\n\n可随时撤销；撤销后不再触发，且不随导入导出迁移。",
            { showAuths = false }) {
            showAuths = false
            scope.launch(Dispatchers.IO) {
                FollowUpCoordinator.revokeAll(ctx)
                authCount = 0
            }
        }
    }
}

@Composable private fun CloudSettings() {
    val ctx=LocalContext.current.applicationContext
    val c=MiuixTheme.colorScheme
    val scope=rememberCoroutineScope()
    var online by remember {mutableStateOf(CloudChat.enabled)}
    var stored by remember {mutableStateOf(CloudChat.saved)}
    var failed by remember {mutableStateOf(CloudChat.failed)}
    var open by remember {mutableStateOf(failed)}
    var address by remember {mutableStateOf(CloudChat.address)}
    var model by remember {mutableStateOf(CloudChat.modelName)}
    var token by remember {mutableStateOf("")}
    var busy by remember {mutableStateOf(false)}
    var error by remember {mutableStateOf("")}
    var remove by remember {mutableStateOf(false)}
    var replace by remember {mutableStateOf(false)}
    fun reset() {
        address=CloudChat.address
        model=CloudChat.modelName
        token=""
        replace=false
        error=""
        online=CloudChat.enabled
        stored=CloudChat.saved
        failed=CloudChat.failed
    }
    fun applyProfile(keep:Boolean,clear:Boolean=false) {
        if(busy) return
        val url=address
        val engine=model
        val secret=token
        val reuse=CloudChat.hasKey && !replace
        busy=true
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    if(clear) CloudChat.disconnect(ctx)
                    else CloudChat.connect(ctx,url,engine,secret,keep,reuse)
                }
                reset()
                open=false
                if(clear) LlmSession.ensureLoaded(ctx)
            } catch(e:CancellationException) { throw e }
            catch(e:Exception) {
                online=CloudChat.enabled
                error=when {
                    clear -> "未能确认已清除，请重试。"
                    e is IllegalArgumentException || e is java.net.URISyntaxException -> "请检查 HTTPS 地址、模型名称和密钥。"
                    e is IllegalStateException -> "请等待当前回复结束后重试。"
                    else -> "无法保存本机配置，请检查设备密钥库或选择仅本次使用。"
                }
            } finally {busy=false}
        }
    }
    SmallTitle("对话服务")
    Card(insideMargin=PaddingValues(14.dp)) {
        Column(verticalArrangement=Arrangement.spacedBy(12.dp)) {
            BasicComponent(title=if(online) "云端 · "+CloudChat.modelName else "本地对话",
                summary=when {
                    failed -> "读取失败，已停用联网"
                    stored -> "本机加密保存 · 重启自动启用"
                    online -> "仅本次使用 · 进程退出后失效"
                    else -> "配置 OpenAI 兼容服务 ›"
                },onClick={ if(!busy) {reset();open=!open} })
            // AND-V3-006：多模型配置快速切换（数据层 v2 Profiles；仅本机加密保存）
            val savedProfiles = remember(online, stored, failed, open) {
                runCatching { com.livetts.android.core.CloudProfile(ctx).readPayload()?.profiles.orEmpty() }
                    .getOrDefault(emptyList())
            }
            if(!open && savedProfiles.size>1) {
                Text("快速切换已保存的配置", fontSize=13.sp, color=c.onSurfaceSecondary)
                Row(horizontalArrangement=Arrangement.spacedBy(8.dp)) {
                    savedProfiles.forEach { p ->
                        TextButton(text=(if(p.id==CloudChat.profiles?.activeId) "● " else "")+p.model,onClick={
                            scope.launch {
                                withContext(Dispatchers.IO) {
                                    val entries=CloudChat.profiles?.entries ?: savedProfiles
                                    if(CloudChat.useProfile(p.id)) CloudChat.saveProfiles(ctx,entries,p.id)
                                }
                                reset()
                            }
                        })
                    }
                }
            }
            if(error.isNotBlank()) Text(error,color=c.error)
            if(busy) Text("正在更新配置…",color=c.primary)
            else if(open) {
                Field("HTTPS 接口地址，含 /v1",address) {
                    if(it!=address) {replace=true;token=""}
                    address=it
                }
                Field("模型名称",model) {model=it}
                if(CloudChat.hasKey && !replace) {
                    TextButton(text="已配置密钥 · 点此更换",onClick={replace=true})
                } else Field("API Key（按服务要求填写）",token,secret=true) {token=it}
                Text("启用后，本轮问题和角色人格会发送到指定服务。保存后将自动恢复云端模式，密钥仅在本机加密保存。",
                    fontSize=14.sp,color=c.onSurfaceSecondary)
                Button(onClick={applyProfile(true)},modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColorsPrimary()) {
                    Text("同意，保存并启用")
                }
                TextButton(text=if(stored)"移除已存配置，仅本次使用" else "仅本次使用",onClick={applyProfile(false)})
            }
            if(!busy && (online || failed || stored)) TextButton(text="切回本地并清除配置",onClick={remove=true})
        }
    }
    if(remove) androidx.compose.material3.MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme()) {
        com.livetts.android.space.Confirm("清除云端配置？","将删除本机保存的接口、模型名称和密钥。",{remove=false}) {
            remove=false
            applyProfile(false,true)
        }
    }
}
