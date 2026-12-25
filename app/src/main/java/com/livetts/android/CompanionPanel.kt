package com.livetts.android

import androidx.compose.foundation.layout.*
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.CloudChat
import com.livetts.android.core.Companion as Assistant
import com.livetts.android.core.LlmSession
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
private fun Field(label: String, value: String, secret: Boolean = false, lines: Int = 1, change: (String)->Unit) {
    val c = MiuixTheme.colorScheme
    OutlinedTextField(value,change,Modifier.fillMaxWidth(),label = { Text(label,fontSize = 13.sp) },
        singleLine = lines==1,maxLines = lines,
        visualTransformation = if(secret) PasswordVisualTransformation() else VisualTransformation.None,
        colors = OutlinedTextFieldDefaults.colors(focusedTextColor=c.onSurface,unfocusedTextColor=c.onSurface,
            focusedBorderColor=c.primary,unfocusedBorderColor=c.outline,cursorColor=c.primary))
}

@Composable
internal fun CompanionPanel() {
    val ctx = LocalContext.current
    val card = remember { CardStore.active(ctx) }
    val id = card?.id
    val c = MiuixTheme.colorScheme
    var greet by remember { mutableStateOf(Assistant.greetings(ctx,id)) }
    var edit by remember { mutableStateOf(false) }
    var notes by remember { mutableStateOf(Assistant.memory(ctx,id)) }
    var open by remember { mutableStateOf(false) }
    var online by remember { mutableStateOf(CloudChat.enabled) }
    var address by remember { mutableStateOf("") }
    var model by remember { mutableStateOf("") }
    var token by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    SmallTitle("陪伴 · " + (card?.name ?: "HK416"))
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicComponent(title = "主动问候 · " + if (greet) "已开启" else "已关闭",
                summary = "回到前台时，早、午、晚各一次。22 点至次日 7 点静音。",
                onClick = { greet = !greet; Assistant.enable(ctx,id,greet) })
            BasicComponent(title = "本地长期记忆", summary = "发送「记住：内容」或点此编辑，仅用于本地对话",
                onClick = { edit = !edit })
            if (edit) {
                Field("每行一条，最多 40 条，每条 60 字",notes,lines=6) { notes = it.take(2440) }
                Row {
                    TextButton(text="清空草稿",onClick={ notes = "" })
                    TextButton(text="保存",onClick={
                        Assistant.save(ctx,id,notes)
                        notes = Assistant.memory(ctx,id)
                        edit = false
                    })
                }
            }
        }
    }
    SmallTitle("对话服务")
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicComponent(title = if (online) "云端模型 · 已启用" else "本地优先 · 云端已关闭",
                summary = "OpenAI 兼容接口，重启后恢复本地模式", onClick = { open = !open })
            if (online) TextButton(text="关闭云端并清除密钥",onClick={
                CloudChat.disconnect()
                token = ""
                online = false
                open = false
                LlmSession.ensureLoaded(ctx)
            })
            if (open && !online) {
                Field("HTTPS 接口地址，含 /v1",address) { address = it }
                Field("模型名称",model) { model = it }
                Field("API Key（只保存在内存）",token,secret=true) { token = it }
                Text("启用后，当前问题和角色人格会发送到你指定的服务。不会附带本地记忆或过往对话。",fontSize=14.sp,color=c.onSurfaceSecondary)
                if (error.isNotEmpty()) Text(error,color=c.error)
                Button(onClick={
                    runCatching { CloudChat.connect(address,model,token) }.onSuccess {
                        token = ""; online = true; open = false; error = ""
                    }.onFailure { error = "请确认 HTTPS 地址和模型名，等待当前回复完成后重试" }
                }, colors=ButtonDefaults.buttonColorsPrimary()) { Text("同意并启用云端对话") }
            }
        }
    }
}
