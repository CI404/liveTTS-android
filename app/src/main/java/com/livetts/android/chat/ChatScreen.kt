package com.livetts.android.chat

import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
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
import com.livetts.android.core.ConversationController
import com.livetts.android.core.LlmSession
import com.livetts.android.core.memory.MemoryEvents
import com.livetts.android.core.memory.MemoryPrompt
import com.livetts.android.core.memory.MemoryRecorder
import com.livetts.android.core.memory.MemoryScope
import com.livetts.android.persona.PersonaPrompts
import com.livetts.android.persona.ReplyParser
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 完整对话页（二级界面，A12 重写）。
 *
 * ---------------------------------------------------------------------------
 * 这一版与旧版的三处区别（都是实测出来的）
 * ---------------------------------------------------------------------------
 * 1. **模型不再存在 composable 里**：旧版 `remember { mutableStateOf(false) }`，
 *    离开页面就卸载 → 回来要重载 2.4 GB + 重建 6.4 s 快照。现在全部走
 *    [LlmSession]（进程级单例），切页只影响 UI，不影响模型。
 * 2. **输入框改成单行 44 dp**（用户原话"文本框太高了"）：旧版是 `heightIn(min = 40.dp)`
 *    的多行 BasicTextField，长按换行会越撑越高；现在 `singleLine = true` + 固定高度 +
 *    空内容时显示占位提示，发送后清空。
 * 3. **用真人格 prompt**：[PersonaPrompts.buildSystem] + [PersonaPrompts.buildUser]，
 *    与角色页共用同一份 system 字符串 —— A9 的 warm KV 快照边界就是它，两个页面
 *    用同一份才不会被来回重建（切一次页多花 6.4 s 是最贵的隐藏成本）。
 *
 * 这一页**只出文字**，不念、不驱动口型：声音与口型属于角色页（[ConversationController]），
 * 这里保持"读字"的用法，也方便对照原始输出与性能数字。
 */
@Composable
fun ChatScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val scroll = rememberScrollState()
    val main = remember { Handler(Looper.getMainLooper()) }

    var status by remember { mutableStateOf(LlmSession.status) }
    var turns by remember { mutableStateOf<List<ChatTurn>>(emptyList()) }
    var draft by remember { mutableStateOf("") }
    var streaming by remember { mutableStateOf("") }
    var running by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf<String?>(null) }
    var lastStats by remember { mutableStateOf("") }

    // 模型状态跨页共享：注册一次观察者，页面销毁时注销
    DisposableEffect(Unit) {
        val off = LlmSession.addObserver { status = it }
        onDispose { off() }
    }

    // 进页面确保模型就绪（幂等：角色页已经加载过就什么都不做，不会出现第二次 init:）
    LaunchedEffect(Unit) {
        LlmSession.ensureLoaded(context)
        Log.i(TAG, "chat page opened: ${LlmSession.describe()}")
    }

    // 页面退出时收掉可能还在跑的生成（nativeStop 只翻原子标志，安全）
    DisposableEffect(Unit) {
        onDispose { if (running) runCatching { LlmSession.stop() } }
    }

    fun send() {
        val text = draft.trim()
        if (text.isEmpty() || running) return
        if (!status.isLoaded) {
            notice = "模型还没加载好，先在设置页点「加载模型」"
            return
        }
        notice = null
        turns = turns + ChatTurn("你", text, "")
        draft = ""
        streaming = ""
        running = true
        Log.i(TAG, "send: $text (${LlmSession.describe()})")
        // 一轮开始时捕获当前卡：落盘写回这张卡；与角色页共用同一份记忆 / 历史注入。
        val turnCardId = MemoryScope.cardId(context)
        // 与角色页共用同一份 system 实例（A9 快照按 system 建块，两个入口必须逐字节一致）
        val system = ConversationController.systemPrompt
        val calendar = java.util.Calendar.getInstance()
        val (memoryBlock, historyBlock) = MemoryPrompt.blocksOf(context.filesDir, turnCardId)
        val user = PersonaPrompts.buildUser(
            text,
            PersonaPrompts.buildContext(
                calendar.get(java.util.Calendar.HOUR_OF_DAY),
                calendar.get(java.util.Calendar.MINUTE),
            ),
            memoryBlock,
            historyBlock,
        )
        Log.i(
            TAG,
            "chat prompt: card=$turnCardId memoryChars=${memoryBlock.length} " +
                "historyChars=${historyBlock.length}",
        )
        val accepted = LlmSession.generate(system, user, listener = object : LlmSession.GenerateListener {
            override fun onPartial(text2: String) {
                val parsed = ReplyParser.parse(text2, done = false)
                if (parsed.isEmpty) return
                // 与角色页同一套兜底：日语槽没有假名时不要把它当中文副行显示
                val (jp, zh) = ConversationController.normalizeBilingual(parsed.jp, parsed.zh)
                main.post { streaming = if (zh.isNotEmpty()) zh + "\n" + jp else jp }
            }

            override fun onDone(result: LlmSession.GenerateResult) {
                val parsed = ReplyParser.parse(result.raw, done = true)
                val (showJp, showZh) = ConversationController.normalizeBilingual(parsed.jp, parsed.zh)
                Log.i(TAG, "done: jp=\"$showJp\" zh=\"$showZh\" raw=<<<${result.raw}>>> stats=${result.stats}")
                // 对话页只出字，但同样是一轮完成的用户对话：写最近对话 / 记忆 / 日记 / 状态。
                // 这里在 LlmSession 的轮询线程上，落盘不占主线程；失败不影响气泡。
                if (showJp.isNotEmpty() || showZh.isNotEmpty()) {
                    val saved = MemoryRecorder.recordTurn(
                        context.filesDir, turnCardId, text, showJp, showZh,
                    )
                    if (saved && turnCardId == MemoryScope.cardId(context)) {
                        MemoryEvents.notifyChanged(turnCardId)
                    }
                    // 对话页只走本地 LlmSession：告知 ConversationController 最近回复来自本机，
                    // 角色页常驻 AI 标识据此显示「内容由本机模型输出」（联网模式下也不误标为云端）。
                    ConversationController.noteLocalReplyFromChat()
                }
                main.post {
                    // 记录名用中性「AI 角色」（2.0 起默认人格去角色化，不再写死内置角色名）
                    turns = turns + ChatTurn("AI 角色", showZh.ifEmpty { showJp }, showJp)
                    streaming = ""
                    lastStats = result.stats
                    running = false
                    if (result.error != null) notice = result.error
                }
            }
        })
        if (!accepted) {
            running = false
            notice = "模型正忙或未加载：${LlmSession.describe()}"
        }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "对话",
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
                .padding(start = 16.dp, end = 16.dp, bottom = 8.dp)
                // 键盘让位：整列上移，输入条始终在键盘正上方（窗口本身不缩，见 enableEdgeToEdge）
                .imePadding()
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // ---- 模型状态（一行，不再占一整张卡）----
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = modelLine(status),
                    fontSize = 12.sp,
                    color = if (status.error != null) colors.error else colors.onSurfaceVariantSummary,
                    modifier = Modifier.weight(1f),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!status.isLoaded) {
                    TextButton(
                        text = if (status.state == LlmSession.State.LOADING) "加载中…" else "加载模型",
                        onClick = { LlmSession.ensureLoaded(context, force = status.error != null) },
                        minWidth = 0.dp,
                        minHeight = 32.dp,
                        insideMargin = PaddingValues(horizontal = 10.dp, vertical = 2.dp),
                    )
                }
            }

            // ---- 对话记录 ----
            Column(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(scroll),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (turns.isEmpty() && streaming.isEmpty()) {
                    Text(
                        text = "完整对话页：只有文字，不出声。\n想听她说话、看口型请回角色页。",
                        fontSize = 13.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                }
                turns.forEach { turn -> ChatBubble(turn, colors.onSurfaceVariantSummary) }
                if (streaming.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("AI 角色（生成中）", fontSize = 11.sp, color = colors.onSurfaceVariantSummary)
                        Text(streaming, fontSize = 14.sp)
                    }
                }
                notice?.let { Text(it, fontSize = 12.sp, color = colors.error) }
            }

            // ---- 输入：单行、44 dp、占位提示 ----
            Card(insideMargin = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicTextField(
                        value = draft,
                        onValueChange = { draft = it },
                        modifier = Modifier.weight(1f).height(INPUT_HEIGHT),
                        textStyle = TextStyle(fontSize = 15.sp, color = colors.onSurface),
                        singleLine = true,
                        cursorBrush = SolidColor(colors.primary),
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(onSend = { send() }),
                        decorationBox = { inner ->
                            Box(
                                modifier = Modifier.fillMaxSize(),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                if (draft.isEmpty()) {
                                    Text(
                                        text = "说点什么…",
                                        fontSize = 15.sp,
                                        color = colors.onSurfaceVariantSummary,
                                    )
                                }
                                inner()
                            }
                        },
                    )
                    Button(
                        onClick = { if (running) LlmSession.stop() else send() },
                        modifier = Modifier.width(SEND_WIDTH).height(INPUT_HEIGHT),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text(if (running) "停止" else "发送", fontSize = 14.sp)
                    }
                }
            }

            // ---- 性能（一行，小字；详细数字在设置页）----
            Text(
                text = lastStats.ifEmpty { "prefill / decode / 首字 会在这一轮结束后出现在这里" },
                fontSize = 11.sp,
                color = colors.onSurfaceVariantSummary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ChatBubble(turn: ChatTurn, secondary: androidx.compose.ui.graphics.Color) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(turn.role, fontSize = 11.sp, color = secondary)
        Text(turn.text, fontSize = 14.sp, fontWeight = FontWeight.Normal)
        if (turn.jp.isNotEmpty() && turn.jp != turn.text) {
            Text("日：${turn.jp}", fontSize = 12.sp, color = secondary)
        }
    }
}

private fun modelLine(status: LlmSession.Status): String = when (status.state) {
    LlmSession.State.NEW -> "模型：还没检查"
    LlmSession.State.NO_MODEL -> "模型：没找到 .gguf（去设置页看该放哪）"
    LlmSession.State.LOADING -> "模型：加载中…（2B 在模拟器上十几秒）"
    LlmSession.State.READY ->
        "模型：已加载 ${status.modelName} ${status.modelMb} MB" +
            "（进程内常驻，切页不卸载 · 加载 ${status.loadMs} ms）"
    LlmSession.State.FAILED -> "模型加载失败：${status.error}"
}

private data class ChatTurn(val role: String, val text: String, val jp: String)

/** 单行输入框高度：用户要求"明显比现在矮"，44 dp 是 Android 触摸目标的下限。 */
private val INPUT_HEIGHT = 44.dp
private val SEND_WIDTH = 64.dp

private const val TAG = "LivettsChat"
