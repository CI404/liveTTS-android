package com.livetts.android.ui

import android.util.Log
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.ConversationController
import com.livetts.android.core.persona.PersonaOverrides
import com.livetts.android.persona.PersonaPrompts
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

private const val TAG = "LivettsPersonaEdit"

/**
 * 「人格编辑」三级页（设置 → 角色卡 → 人格编辑）。
 *
 * Android 对齐鸿蒙 PersonaEdit 的「override 文件」思路，但按 Android 的多卡结构做成**按卡作用域**：
 * `filesDir/persona_overrides/<卡片 id 或 .default>.txt`（见 [PersonaOverrides]）。
 *
 *  - 编辑框预填「当前生效文本」：override → 卡内 persona.txt → 内置中性人设正文
 *    （[PersonaPrompts.NEUTRAL_PERSONA_BODY]，即本地默认分支实际使用的那句）；
 *    框内显示什么，保存后生效的就是什么（保存的是 trim 后的同一段文本）。
 *    [PersonaPrompts.DEFAULT_PROMPT] 只作为底部明确标注的「参考模板」，点「填入框中」才会进草稿。
 *  - 保存人格：空/超长/写失败都红字报错且**不**显示成功；成功后立刻 `CardStore.applyActive()` →
 *    `ConversationController.setCardPersona()` 清 system 缓存，下一轮以新人格重建 warm 快照。
 *  - 恢复默认：只删除**当前作用域**的 override，再按「卡内人格 / 内置默认」重算并应用到当前会话；
 *    删除失败如实报错，其他卡和默认作用域完全不受影响。
 *  - 不包含「人格模型选择」：本地模型仍统一在 设置 → 本地模型 里选。
 */
@Composable
fun PersonaEditScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val filesDir = context.filesDir

    // 进入页面时解析一次当前作用域（卡片 id / 卡内人格 / 盘上 override）；本页内不会切卡。
    val activeCard = remember { CardStore.active(context) }
    val scope = remember { PersonaOverrides.scopeForCard(activeCard?.id) }
    val cardPersona = remember {
        activeCard?.personaFile
            ?.let { runCatching { it.readText(Charsets.UTF_8) }.getOrNull() }
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }
    val initialOverride = remember { PersonaOverrides.read(filesDir, scope) }
    // 无 override / 无卡人格时本地默认分支实际使用的人设正文（双语格式、/no_think、防幻觉规则由程序另加）。
    val defaultPersona = PersonaPrompts.NEUTRAL_PERSONA_BODY
    // 参考模板：内置中性人格常量（比正文多出双语格式说明与 /no_think）；只作参考/手动填入，不自动生效。
    val referenceTemplate = PersonaPrompts.DEFAULT_PROMPT

    var text by remember {
        mutableStateOf(PersonaOverrides.resolvedText(initialOverride, cardPersona, defaultPersona))
    }
    /** 盘上当前生效的 override（保存/恢复成功后更新；只用于「当前生效」一行，不影响编辑框草稿）。 */
    var activeOverride by remember { mutableStateOf(initialOverride) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    val trimmedLength = text.trim().length
    val overLimit = trimmedLength > PersonaOverrides.MAX_CHARS
    val currentSummary = PersonaOverrides.summary(activeOverride, cardPersona)
    val scopeLabel = activeCard?.let { "角色卡「${it.name}」" } ?: "默认（未使用角色卡）"
    val density = LocalDensity.current
    val imeVisible = WindowInsets.ime.getBottom(density) > 0

    fun savePersona() {
        when (val result = PersonaOverrides.save(filesDir, scope, text)) {
            is PersonaOverrides.SaveResult.Saved -> {
                // 立即生效：重新按 override > 卡人格 > 默认 计算并交给控制器（清 system 缓存 → 下一轮重建 warm 快照）。
                CardStore.applyActive(context)
                activeOverride = result.text
                text = result.text
                status = "已保存并立即生效（${result.text.length} 字）。下一轮会重建人格缓存，首次回复会稍慢。"
                statusIsError = false
                Log.i(
                    TAG,
                    "persona saved: scope=$scope chars=${result.text.length} " +
                        "active=${ConversationController.personaSource()}",
                )
            }
            PersonaOverrides.SaveResult.Empty -> {
                status = "保存失败：人格不能为空，请先输入人格正文。"
                statusIsError = true
            }
            is PersonaOverrides.SaveResult.TooLong -> {
                status = "保存失败：人格最多 ${PersonaOverrides.MAX_CHARS} 字，当前 ${result.length} 字，请删减后再保存。"
                statusIsError = true
            }
            PersonaOverrides.SaveResult.InvalidScope -> {
                status = "保存失败：当前角色卡标识不合法，无法定位人格文件。"
                statusIsError = true
            }
            is PersonaOverrides.SaveResult.WriteFailed -> {
                status = "保存失败：无法写入人格文件（${result.reason}）。请检查存储空间后重试。"
                statusIsError = true
            }
        }
    }

    fun resetToDefault() {
        when (val result = PersonaOverrides.delete(filesDir, scope)) {
            PersonaOverrides.DeleteResult.Deleted, PersonaOverrides.DeleteResult.Absent -> {
                CardStore.applyActive(context)
                activeOverride = null
                text = PersonaOverrides.resolvedText(null, cardPersona, defaultPersona)
                status = if (cardPersona != null) {
                    "已恢复默认人格（当前使用角色卡人格，${cardPersona.length} 字）"
                } else {
                    "已恢复默认人格（当前使用内置中性人格）"
                }
                statusIsError = false
                Log.i(
                    TAG,
                    "persona reset: scope=$scope result=$result active=${ConversationController.personaSource()}",
                )
            }
            PersonaOverrides.DeleteResult.InvalidScope -> {
                status = "恢复失败：当前角色卡标识不合法，无法定位人格文件。"
                statusIsError = true
            }
            is PersonaOverrides.DeleteResult.Failed -> {
                status = "恢复失败：无法删除自定义人格文件（${result.reason}）。自定义人格仍在使用。"
                statusIsError = true
            }
        }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "人格编辑",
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
                .imePadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "决定说话方式与性格。只覆盖当前作用范围：$scopeLabel，不会修改角色卡文件本身。",
                fontSize = 12.sp,
                color = colors.onSurfaceVariantSummary,
            )
            if (!imeVisible) {
                Text(
                    text = "直接写人格正文即可：「日本語|||中文」双语格式、/no_think 与防幻觉规则由程序自动追加，不需要写。" +
                        "保存后返回角色页立即生效；下一轮会重建人格缓存，首次回复会稍慢。",
                    fontSize = 12.sp,
                    color = colors.onSurfaceVariantSummary,
                )
            }
            Text(
                text = "$currentSummary · 作用范围：$scopeLabel",
                fontSize = 12.sp,
                color = colors.primary,
            )

            OutlinedTextField(
                value = text,
                onValueChange = {
                    text = it
                    // 编辑草稿变化后清掉上一次的保存/报错提示，避免「已保存」与框内新草稿不一致造成误解。
                    if (status != null) status = null
                },
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f),
                textStyle = TextStyle(fontSize = 14.sp, lineHeight = 21.sp, color = colors.onSurface),
                placeholder = {
                    Text(
                        text = "在这里写她的人格正文…",
                        fontSize = 14.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                },
                singleLine = false,
                colors = OutlinedTextFieldDefaults.colors(
                    focusedTextColor = colors.onSurface,
                    unfocusedTextColor = colors.onSurface,
                    cursorColor = colors.primary,
                    focusedBorderColor = colors.primary,
                    unfocusedBorderColor = colors.outline,
                    focusedContainerColor = colors.surfaceContainer,
                    unfocusedContainerColor = colors.surfaceContainer,
                    focusedPlaceholderColor = colors.onSurfaceVariantSummary,
                    unfocusedPlaceholderColor = colors.onSurfaceVariantSummary,
                ),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "字数（去首尾空白）：$trimmedLength / ${PersonaOverrides.MAX_CHARS}",
                    fontSize = 11.sp,
                    color = if (overLimit) colors.error else colors.onSurfaceVariantSummary,
                )
                Text(
                    text = if (overLimit) "超出上限，无法保存" else "UTF-8 · 只存本机",
                    fontSize = 11.sp,
                    color = if (overLimit) colors.error else colors.onSurfaceVariantSummary,
                )
            }

            status?.let { line ->
                Text(
                    text = line,
                    fontSize = 12.sp,
                    color = if (statusIsError) colors.error else colors.primary,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { resetToDefault() },
                    modifier = Modifier.weight(1f),
                ) {
                    Text("恢复默认", fontSize = 14.sp)
                }
                Button(
                    onClick = { savePersona() },
                    modifier = Modifier.weight(1.6f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text("保存人格", fontSize = 14.sp)
                }
            }

            if (!imeVisible) {
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "参考模板（内置中性人格）",
                                fontSize = 12.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(
                                text = "填入框中",
                                onClick = {
                                    text = referenceTemplate
                                    status = null
                                },
                                minWidth = 0.dp,
                                minHeight = 28.dp,
                                insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                            )
                        }
                        Text(
                            text = referenceTemplate,
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                        Text(
                            text = "参考模板只是参考，不会自动生效；「填入框中」只改编辑框、不保存，点「保存人格」后才生效。" +
                                "保存后的框内文本就是本地与云端实际使用的人格正文（格式、/no_think、防幻觉规则由程序另加）。" +
                                "「恢复默认」= 删除当前作用范围的自定义人格，改用角色卡自带人格（无卡时用内置中性人格）。",
                            fontSize = 10.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
        }
    }
}
