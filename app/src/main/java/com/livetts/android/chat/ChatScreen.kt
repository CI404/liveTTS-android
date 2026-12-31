package com.livetts.android.chat

import android.os.Handler
import android.os.Looper
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.*
import com.livetts.android.core.Companion as Assistant
import com.livetts.android.persona.ReplyParser
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
fun ChatScreen(onToday:()->Unit, onBack: () -> Unit, onModels: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val activeId = CardStore.activeId(context)
    val card = remember(activeId) { CardStore.active(context) }
    val name = card?.name ?: "HK416"
    val dialogue = remember(activeId) { Dialogue.forCard(card?.id) }
    val turns by dialogue.turns.collectAsState()
    val list = rememberLazyListState()
    val main = remember { Handler(Looper.getMainLooper()) }
    var status by remember { mutableStateOf(LlmSession.status) }
    var draft by rememberSaveable { mutableStateOf("") }
    var pending by remember { mutableStateOf("") }
    var streaming by remember { mutableStateOf("") }
    var notice by remember { mutableStateOf("") }
    val running = pending.isNotEmpty()
    DisposableEffect(Unit) {
        val off = LlmSession.addObserver { status = it }
        if (!CloudChat.enabled) LlmSession.ensureLoaded(context)
        onDispose { off() }
    }
    fun send() {
        val input = draft.trim()
        if (input.isEmpty() || pending.isNotEmpty()) return
        Assistant.local(context,card?.id,input)?.let {
            Assistant.diary(context,card?.id,input)
            dialogue.record(input,"",it)
            draft = ""
            notice = ""
            return
        }
        val cloud = CloudChat.enabled
        if (!cloud && !status.isLoaded) { notice = "请先选择本地模型"; return }
        if (ConversationController.busy) { notice = "角色还在回复，请稍候"; return }
        val prompt = if(cloud) input else ConversationController.buildUserText(Assistant.prompt(context,card?.id,dialogue.prompt(input)), ConversationController.buildUserContext())
        val listener = object : LlmSession.GenerateListener {
                override fun onPartial(text: String) {
                    val reply = ReplyParser.parse(text, done = false)
                    val (jp, zh) = ConversationController.normalizeBilingual(reply.jp, reply.zh)
                    main.post { if (pending.isNotEmpty()) streaming = zh.ifBlank { jp } }
                }
                override fun onDone(result: LlmSession.GenerateResult) {
                    main.post {
                        pending = ""
                        streaming = ""
                        val reply = ReplyParser.parse(result.raw, done = true)
                        if (result.error != null || reply.isEmpty) {
                            notice = result.error ?: "没有收到回复，请重试"
                            draft = draft.ifBlank { input }
                        } else {
                            val (jp, zh) = ConversationController.normalizeBilingual(reply.jp, reply.zh)
                            Assistant.diary(context,card?.id,input)
                            dialogue.record(input, jp, zh)
                        }
                    }
                }
            }
        val accepted = if (cloud) CloudChat.generate(ConversationController.systemPrompt,input,listener)
            else LlmSession.generate(ConversationController.systemPrompt,prompt,listener=listener)
        if (accepted) {
            notice = ""
            pending = input
            draft = ""
        } else notice = "模型正忙，请稍后再试"
    }
    Column(Modifier.fillMaxSize().background(colors.surface).safeDrawingPadding().imePadding()
        .padding(horizontal = 16.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Row(Modifier.widthIn(max = 740.dp).fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(text = "返回", onClick = onBack)
            Column(Modifier.weight(1f)) {
                Text(name, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (CloudChat.enabled) "云端 · 仅发送本轮" else if (status.isLoaded) "本地 · 文字对话" else if (status.state == LlmSession.State.LOADING) "正在加载…" else "尚未加载模型",
                    fontSize = 12.sp, color = colors.onSurfaceSecondary)
            }
            TextButton(text = "今日", onClick = onToday)
            TextButton(text = "模型", onClick = onModels)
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
        if (notice.isNotBlank()) Text(notice, color = colors.error, fontSize = 13.sp)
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
            }
        }
    }
}
