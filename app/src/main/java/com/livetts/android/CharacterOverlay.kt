package com.livetts.android

import android.util.Log
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.ConversationController
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.compose.rememberLauncherForActivityResult
import com.livetts.android.core.CardStore
import com.livetts.android.core.SpeechInput
import com.livetts.android.live2d.Live2DPhase
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.imePadding
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.border
import androidx.compose.runtime.saveable.rememberSaveable
import kotlinx.coroutines.*
@Composable
internal fun CharacterOverlay(
    phase: Live2DPhase,
    phaseText: String,
    stageText: String,
    noModel: Boolean = false,
    onToday: () -> Unit,
    resumed:Boolean,
    onOpenCards: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenChat: () -> Unit,
    onOpenSettings: () -> Unit,
    onSubmit: (String) -> Boolean,
) {
    val colors = MiuixTheme.colorScheme
    val context = LocalContext.current
    var draft by rememberSaveable { mutableStateOf("") }
    // B3 canOffer 门：输入框有未发送草稿时角色不插话（由 onValueChange / sendText / listening 恢复路径维护）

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
    var continuous by remember {mutableStateOf(false)}
    var rearm by remember {mutableStateOf(false)}
    var askContinuous by remember {mutableStateOf(false)}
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

    LaunchedEffect(speechHint, listening) {
        if (!listening && speechHint != null) { delay(4500); speechHint = null }
    }
    var originalDraft by remember { mutableStateOf("") }
    val speechCb = remember {
        object : SpeechInput.Callbacks {
            override fun onPartial(text: String) {
                if (!listening) listening = true
                draft = originalDraft + text
            }

            override fun onResult(text: String) {
                listening = false
                draft = originalDraft + text
                speechHint = "已识别：$text"
                // 说完即发：用户点一次麦克风、说一句、再点一下结束，最自然的交互
                if (originalDraft.isBlank() && onSubmit(text)) {
                    draft = ""
                    rearm=continuous
                } else continuous=false
            }

            override fun onError(human: String, code: Int) {
                continuous=false
                draft = originalDraft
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
                continuous=false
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
        originalDraft = draft
        if (!SpeechInput.hasMicPermission(context)) {
            speechHint = "正在申请麦克风权限…"
            continuous=false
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

    fun endLoop() {
        rearm=false
        continuous=false
        if(listening) draft=originalDraft
        listening=false
        SpeechInput.destroy()
        speechHint=null
    }
    LaunchedEffect(resumed,continuous,listening) {
        if(!resumed && (continuous || listening)) endLoop()
    }
    LaunchedEffect(continuous,listening) {
        if(continuous && listening) {
            delay(60000)
            endLoop()
            speechHint="本轮已超时，连续对话已停止"
        }
    }
    LaunchedEffect(continuous,rearm,resumed) {
        if(continuous && rearm && resumed) {
            if(withTimeoutOrNull(120000) {while(ConversationController.voiceBusy) delay(300);true}!=true) {
                endLoop()
                return@LaunchedEffect
            }
            delay(1000)
            if(draft.isBlank() && !ConversationController.voiceBusy) {
                rearm=false
                onMicTap()
            } else endLoop()
        }
    }
    if(askContinuous) androidx.compose.material3.MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme()) {
        com.livetts.android.space.Confirm("开启连续对话？","每次识别成功后自动发送，回复结束后重新收听。沿用当前语音与对话服务，切页或离开应用即停止。",{askContinuous=false}) {
            askContinuous=false
            if(draft.isNotBlank() || listening || ConversationController.voiceBusy) speechHint="请先结束当前输入或回复"
            else if(asrUnusable) speechHint=KEYBOARD_MIC_HINT
            else {continuous=true;onMicTap()}
        }
    }
    // 发送：清空输入框 → 交给 ConversationController（不等待、不阻塞）
    fun sendText() {
        val text = draft.trim()
        if (text.isEmpty()) return
        if (!listening && onSubmit(text)) { draft = ""; com.livetts.android.core.ConversationController.composerDrafting = false }
    }

    // 切卡后顶栏角色名必须刷新；按 activeId 精准记忆，避免无效重组
    val activeId = CardStore.activeId(context)
    val name = remember(activeId) { CardStore.active(context)?.name ?: "HK416" }
    Box(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 12.dp)) {
        Row(
            Modifier.align(Alignment.TopCenter).widthIn(max = 760.dp).fillMaxWidth()
                .padding(top = 8.dp).clip(RoundedCornerShape(26.dp))
                .background(Color(0xED191E2A)).border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(26.dp))
                .padding(horizontal = 6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(Modifier.weight(1f).heightIn(min = 52.dp).clip(CircleShape).clickable(onClick = onOpenCards)
                .padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(9.dp).background(colors.primary, CircleShape))
                Spacer(Modifier.width(8.dp))
                Text(name, Modifier.weight(1f), fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(" ▾", color = colors.primary)
            }
            StageAction("模型", R.drawable.icon_model, onOpenModels)
            StageAction("对话", R.drawable.icon_chat, onOpenChat)
            StageAction("设置", null, onOpenSettings)
        }
        val space=remember {com.livetts.android.space.SpaceStore(context)}
        var timer by remember { mutableStateOf(space.focus()) }
        var clock by remember { mutableStateOf(System.currentTimeMillis()) }
        LaunchedEffect(resumed) {
            while(resumed) {
                clock=System.currentTimeMillis()
                timer=space.focus(clock)
                if(timer.end==0L) break
                delay(15000)
            }
        }
        Row(Modifier.align(Alignment.TopCenter).padding(top=70.dp).widthIn(max=760.dp).fillMaxWidth(),
            horizontalArrangement=Arrangement.SpaceBetween) {
            androidx.compose.material3.MaterialTheme(colorScheme=androidx.compose.material3.darkColorScheme()) {
                com.livetts.android.space.Pill(when {
                    timer.end>0 -> "专注 "+((timer.left(clock)+59999)/60000)+" 分"
                    timer.active -> "专注已暂停"
                    else -> "今日  ›"
                },timer.active,onToday)
                com.livetts.android.space.Pill(if(continuous)"停止连聊" else "连续对话",continuous) {
                    if(continuous) endLoop() else askContinuous=true
                }
            }
        }
        Column(
            Modifier.align(Alignment.BottomCenter).widthIn(max = 660.dp).fillMaxWidth()
                // 键盘弹出时让底部输入栏整体上移，不被软键盘遮挡
                .imePadding()
                .padding(bottom = 10.dp).background(Color(0xF2191E2A), RoundedCornerShape(28.dp))
                .border(1.dp, Color(0x22FFFFFF), RoundedCornerShape(28.dp)).padding(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            if (noModel && !listening && draft.isEmpty()) {
                Row(Modifier.fillMaxWidth().clip(CircleShape).clickable(onClick = onOpenModels)
                    .heightIn(min = 48.dp).padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("导入本地模型，开启自由对话", Modifier.weight(1f), fontSize = 13.sp)
                    Text("去导入 ›", color = colors.primary, fontSize = 14.sp)
                }
            }
            if (phase != Live2DPhase.READY) {
                Text(
                    text = phaseText,
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (stageText.isNotEmpty() && !stageText.startsWith("意图：") && !noModel) {
                Text(
                    text = stageText,
                    fontSize = 13.sp,
                    color = colors.onSurfaceVariantSummary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (speechHint != null) {
                Text(
                    text = speechHint!!,
                    fontSize = 13.sp,
                    color = if (listening) colors.primary else colors.error,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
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
                        .clickable { if(continuous) endLoop() else onMicTap() },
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
                        readOnly = listening,
                        onValueChange = { draft = it; com.livetts.android.core.ConversationController.composerDrafting = it.isNotBlank() },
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
                                        text = "说点什么…",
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
                    modifier = Modifier.width(72.dp).height(INPUT_HEIGHT),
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

@Composable
private fun StageAction(label: String, icon: Int?, action: () -> Unit) {
    Row(Modifier.clip(CircleShape).clickable(onClick = action).sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .padding(horizontal = 7.dp), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        if (icon != null && androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 370) {
            androidx.compose.foundation.Image(painterResource(icon), null, Modifier.size(17.dp),
                colorFilter = androidx.compose.ui.graphics.ColorFilter.tint(MiuixTheme.colorScheme.primary))
            Spacer(Modifier.width(4.dp))
        }
        Text(label, fontSize = 14.sp, maxLines = 1)
    }
}
private val INPUT_HEIGHT = 48.dp
private const val TAG = "LiveStage"
