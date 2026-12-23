package com.livetts.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.livetts.android.core.cloud.InferenceMode
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 首次启动引导（隐私同意之后、主界面之前，全屏 Compose 页）。
 *
 * 对齐鸿蒙 2.0.1 的三屏 Onboarding + 本地 / 联网二选一（简化合并为一个流程）：
 *  - 屏 1：完全在本机运行；不内置人格模型与角色卡，模型要你自行准备（不承诺下载）；
 *  - 屏 2：需要准备的两样东西 —— 人格模型 .gguf（放到真实可用的模型目录）与
 *    角色卡 .lcard（放到真实导入目录或走系统文件选择器）；「去设置导入」直接复用现有设置页，
 *    不新造第二套导入；
 *  - 屏 3：准备就绪，进入运行方式选择；
 *  - 屏 4（运行方式）：本地模式（默认 / 推荐）或联网模式。选联网并继续时先弹隐私确认，
 *    确认才保存；取消不保存。模式写盘复用 [InferenceMode]（filesDir/inference_mode.txt），
 *    默认/非法 = local，不复制第二份模式存储。
 *
 * 跳过：每一屏右上角都有「跳过」——直接结束引导（不写模式文件，默认本地）；
 * 看完 / 跳过后由宿主写 onboarding_seen.txt（写失败也会用会话内内存标记放行本次，见 MainActivity）。
 *
 * 本页不请求权限、不发起网络、不下载任何东西、不朗读。
 */
@Composable
fun OnboardingScreen(
    modelDirs: List<String>,
    cardImportDir: String,
    onFinish: (mode: String?) -> Unit,
    onOpenSettings: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    var step by remember { mutableStateOf(0) }
    var selectedMode by remember { mutableStateOf(InferenceMode.LOCAL) }
    var showCloudConfirm by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf("") }

    fun skipAll() {
        onFinish(null)
    }
    BackHandler {
        if (step > 0) step -= 1 else skipAll()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(colors.surface)
            .statusBarsPadding()
            .navigationBarsPadding(),
    ) {
        // 顶栏：步骤提示 + 跳过（每屏都可跳过）
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 12.dp, top = 12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = if (step <= 2) "首次设置 · ${step + 1}/3" else "首次设置 · 运行方式",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            TextButton(
                text = "跳过",
                onClick = { skipAll() },
                minWidth = 0.dp,
                minHeight = 32.dp,
                insideMargin = PaddingValues(horizontal = 12.dp, vertical = 2.dp),
            )
        }

        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (step) {
                0 -> ScreenLocal()
                1 -> ScreenPrepare(
                    modelDirs = modelDirs,
                    cardImportDir = cardImportDir,
                    onOpenSettings = onOpenSettings,
                )
                2 -> ScreenReady()
                else -> ScreenMode(
                    selectedMode = selectedMode,
                    note = note,
                    onSelect = {
                        selectedMode = it
                        note = ""
                    },
                )
            }
        }

        // 底栏：主按钮随步骤变化；文案真实：不写「下载」「已内置」
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = 24.dp, end = 24.dp, top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            when (step) {
                0, 1 -> Button(
                    onClick = { step += 1 },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("下一步", fontSize = 15.sp)
                }
                2 -> {
                    Button(
                        onClick = { step = 3 },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text("选择运行方式", fontSize = 15.sp)
                    }
                    TextButton(
                        text = "进入应用（使用本地模式）",
                        onClick = { onFinish(InferenceMode.LOCAL) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                else -> {
                    Button(
                        onClick = {
                            if (selectedMode == InferenceMode.CLOUD) {
                                showCloudConfirm = true
                            } else {
                                onFinish(InferenceMode.LOCAL)
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) {
                        Text("继续", fontSize = 15.sp)
                    }
                    TextButton(
                        text = "跳过（保持默认本地模式）",
                        onClick = { skipAll() },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    if (showCloudConfirm) {
        Dialog(onDismissRequest = { showCloudConfirm = false }) {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "开启联网模式？",
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = "联网模式下，对话会发送给你自行填写的第三方端点。" +
                            "需要先在「设置 → 云端对话」填写 Base URL、模型与 API Key，并同意云端对话隐私说明；" +
                            "配置完成前主界面不会把对话当作已走云端，而会提示你先去配置。",
                        fontSize = 13.sp,
                        lineHeight = 21.sp,
                        color = colors.onSurfaceSecondary,
                    )
                    Text(
                        text = "你可以随时在「设置 → 云端对话」切回本地模式；云端失败时可按设置回落本地。" +
                            "确认后才会保存为联网模式，取消不会保存。",
                        fontSize = 12.sp,
                        lineHeight = 19.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(
                            text = "取消",
                            onClick = {
                                showCloudConfirm = false
                                note = "已取消，未开启联网模式"
                            },
                        )
                        TextButton(
                            text = "同意并开启",
                            onClick = {
                                showCloudConfirm = false
                                onFinish(InferenceMode.CLOUD)
                            },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ScreenLocal() {
    val colors = MiuixTheme.colorScheme
    Text(
        text = "完全在本机运行",
        fontSize = 24.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
        modifier = Modifier.padding(top = 4.dp),
    )
    Text(
        text = "LiveTTS 默认在本机运行：对话由本机模型生成，语音在本机合成，对话与记忆只保存在你的设备上。",
        fontSize = 14.sp,
        lineHeight = 23.sp,
        color = colors.onSurfaceSecondary,
    )
    OnboardBullet("应用不内置人格模型与角色卡：模型文件较大，需要你自行准备并放到手机里；应用不会替你下载。")
    OnboardBullet("准备好人格模型后即可离线对话；不导入角色卡时使用中性的默认人格与内置通用短句。")
    OnboardBullet("联网模式是可选项：需要你在设置里自行填写第三方端点与 API Key，并单独同意隐私说明；默认关闭。")
    OnboardBullet("AI 生成内容会在界面持续标识，并在首次朗读前播放一次语音提示（可在设置关闭，默认开启）。")
}

@Composable
private fun ScreenPrepare(
    modelDirs: List<String>,
    cardImportDir: String,
    onOpenSettings: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Text(
        text = "需要准备两样东西",
        fontSize = 24.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
        modifier = Modifier.padding(top = 4.dp),
    )
    Text(
        text = "它们都不随应用内置，需要你自己从可信来源获取后导入。",
        fontSize = 13.sp,
        lineHeight = 21.sp,
        color = colors.onSurfaceSecondary,
    )

    Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "① 人格模型（.gguf）· 本地对话必需",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                text = "自行准备一个 GGUF 格式的语言模型文件，放到以下任一目录（应用会按这些位置扫描）：",
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
            modelDirs.forEach { dir ->
                Text(
                    text = dir,
                    fontSize = 11.sp,
                    lineHeight = 18.sp,
                    color = colors.primary,
                )
            }
            Text(
                text = "放好后进入「设置 → 本地模型」点「重新扫描」，再点模型名加载。",
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceVariantSummary,
            )
        }
    }

    Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = "② 角色卡（.lcard）· 可选",
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            Text(
                text = "角色卡可包含人格文本、台词与外观等；不导入则使用中性默认人格与内置通用台词。",
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
            Text(
                text = "把 .lcard 放进下面这个目录，然后在「设置 → 角色卡」点「扫描并导入」；" +
                    "也可以在设置页用文件选择器直接导入：",
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
            Text(
                text = cardImportDir,
                fontSize = 11.sp,
                lineHeight = 18.sp,
                color = colors.primary,
            )
        }
    }

    Text(
        text = "现在就可以去现有的设置页导入；也可以先进入应用，稍后在设置里随时导入或更换。",
        fontSize = 12.sp,
        lineHeight = 20.sp,
        color = colors.onSurfaceVariantSummary,
    )
    TextButton(
        text = "去「设置」导入角色卡 / 本地模型",
        onClick = onOpenSettings,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun ScreenReady() {
    val colors = MiuixTheme.colorScheme
    Text(
        text = "准备就绪",
        fontSize = 24.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
        modifier = Modifier.padding(top = 4.dp),
    )
    Text(
        text = "接下来选择运行方式（默认本地模式）。选完或跳过后即可进入角色页；" +
            "模型与角色卡可以随时在「设置」里导入、更换。",
        fontSize = 14.sp,
        lineHeight = 23.sp,
        color = colors.onSurfaceSecondary,
    )
    OnboardBullet("本地模式（推荐）：对话与语音都在本机运行，不把对话发送到网络。")
    OnboardBullet("联网模式：对话会发送给你自行配置的第三方端点；需要先在「设置 → 云端对话」完成配置并同意隐私说明。")
    OnboardBullet("如果还没放模型：进入应用后角色页会提示缺少本地模型；你可以在设置里随时导入。")
}

@Composable
private fun ScreenMode(
    selectedMode: String,
    note: String,
    onSelect: (String) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Text(
        text = "选择运行方式",
        fontSize = 24.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
        modifier = Modifier.padding(top = 4.dp),
    )
    Text(
        text = "之后可以在「设置 → 云端对话」中查看当前模式并随时切换。",
        fontSize = 12.sp,
        lineHeight = 20.sp,
        color = colors.onSurfaceSecondary,
    )

    ModeCard(
        title = "本地模式",
        badge = "推荐",
        selected = selectedMode == InferenceMode.LOCAL,
        lines = listOf(
            "对话由本机模型生成，语音在本机合成；不把对话发送到网络。",
            "需要你自行准备人格模型（.gguf）；角色卡可选。",
            "隐私最好：默认不需要账号，也不填写任何第三方 Key。",
        ),
        onClick = { onSelect(InferenceMode.LOCAL) },
    )
    ModeCard(
        title = "联网模式",
        badge = "会发送对话",
        selected = selectedMode == InferenceMode.CLOUD,
        lines = listOf(
            "使用你自行填写的兼容 OpenAI 的第三方端点（Base URL、模型、API Key）。",
            "对话内容会发送给该第三方服务商；需要先在「设置 → 云端对话」填写配置并同意隐私说明。",
            "未配置完成时对话不会发送，主界面会提示你先去配置；可随时切回本地模式，失败可按设置回落本地。",
        ),
        onClick = { onSelect(InferenceMode.CLOUD) },
    )
    if (note.isNotEmpty()) {
        Text(
            text = note,
            fontSize = 12.sp,
            lineHeight = 20.sp,
            color = colors.error,
        )
    }
    Spacer(Modifier.padding(top = 2.dp))
}

@Composable
private fun ModeCard(
    title: String,
    badge: String,
    selected: Boolean,
    lines: List<String>,
    onClick: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surfaceVariant, RoundedCornerShape(16.dp))
            .border(
                width = 1.5.dp,
                color = if (selected) colors.primary else colors.outline,
                shape = RoundedCornerShape(16.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = title,
                fontSize = 17.sp,
                fontWeight = FontWeight.Medium,
                color = colors.onSurface,
            )
            if (selected) {
                Text(
                    text = "已选择",
                    fontSize = 11.sp,
                    color = colors.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Spacer(Modifier.weight(1f))
            Text(
                text = badge,
                fontSize = 11.sp,
                color = if (badge == "推荐") colors.primary else colors.error,
                modifier = Modifier.padding(top = 4.dp),
            )
        }
        lines.forEach { line ->
            Text(
                text = "· $line",
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
        }
    }
}

@Composable
private fun OnboardBullet(text: String) {
    val colors = MiuixTheme.colorScheme
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            text = "·",
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = colors.primary,
        )
        Text(
            text = text,
            fontSize = 13.sp,
            lineHeight = 21.sp,
            color = colors.onSurfaceSecondary,
            modifier = Modifier.weight(1f),
        )
    }
}
