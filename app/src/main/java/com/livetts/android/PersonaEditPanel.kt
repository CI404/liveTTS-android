package com.livetts.android

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.Companion as Memory
import com.livetts.android.core.ConversationController
import com.livetts.android.space.Confirm
import com.livetts.android.space.Facts
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 人设本机覆盖（DS-14，对齐鸿蒙 `pages/PersonaEdit.ets` 的 override 语义，Android 化为按角色隔离）。
 *
 * 存储：`companion_<card>` 偏好的 `persona_override` 键（card = 角色卡 id；内置角色 = `.builtin`）。
 * 与角色卡的关系：
 *  - 角色卡目录里的 `persona.txt` / `manifest.json` **只读、绝不改写**；
 *  - 有覆盖 → 运行期人设 = 覆盖文本；无覆盖 → 运行期人设 = 卡内 persona.txt（没有则内置 HK416 人设）；
 *  - 「恢复默认」= 删除覆盖键，运行期回到卡内 persona（内置角色回内置人设）；
 *  - 删卡时 `Companion.clear` 会清掉该卡全部 companion 偏好（覆盖随之清除）。
 * 生效路径：保存/恢复默认时立即 `ConversationController.setCardPersona(...)`；另外每轮对话前
 * `Companion.local` / `Companion.prompt` 会调用 [applyOnTurn] 重新应用覆盖，因此重启后也无需改
 * MainActivity / CardStore。`setCardPersona` 内部有「值相同直接返回」判断，重复调用不会清 system 缓存。
 */
internal object PersonaEdit {
    const val MAX_CHARS = 4000
    /** 内置角色默认人设本体（与 ConversationController 内置分支的 PERSONA_BODY 一致；测试守护不漂移）。 */
    const val BUILTIN_DEFAULT = "あなたはHK416。ツンデレ。"
    private val controlTokens = Regex("<\\|(?:im_start|im_end|endoftext|end_of_text)\\|>", RegexOption.IGNORE_CASE)
    private val controlChars = Regex("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F]")

    /** 校验：返回 null = 通过；否则返回给用户看的原因（空/过长/控制标记/不可用字符/敏感信息）。 */
    fun validate(text: String): String? {
        val t = text.trim()
        if (t.isEmpty()) return "人设不能为空"
        if (t.length > MAX_CHARS) return "人设过长（最多 $MAX_CHARS 字，当前 ${t.length} 字）"
        if (controlTokens.containsMatchIn(t)) return "人设不能包含模型控制标记（<|im_start|> 等）"
        if (controlChars.containsMatchIn(t)) return "人设包含不可用字符"
        if (Facts.privateText(t)) return "人设包含敏感信息（密码/证件/号码等），请移除后再保存"
        return null
    }

    /** 角色卡自带人设（persona.txt）；无卡/无文件/读失败返回 null。只读，不写卡目录。 */
    fun cardFile(ctx: android.content.Context, id: String?): String? {
        if (id == null) return null
        return runCatching {
            CardStore.list(ctx, id).firstOrNull()?.personaFile?.readText(Charsets.UTF_8)
                ?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** 默认人设（「恢复默认」的目标）：卡内 persona 文件优先，否则内置 HK416 人设。 */
    fun defaultText(ctx: android.content.Context, id: String?): String = cardFile(ctx, id) ?: BUILTIN_DEFAULT

    /** 当前生效人设（编辑器初值）：本机覆盖优先，否则默认。 */
    fun current(ctx: android.content.Context, id: String?): String = Memory.personaOverride(ctx, id) ?: defaultText(ctx, id)

    fun hasOverride(ctx: android.content.Context, id: String?): Boolean = Memory.personaOverride(ctx, id) != null

    fun statusLine(ctx: android.content.Context, id: String?): String {
        val ov = Memory.personaOverride(ctx, id)
        return when {
            ov != null -> "使用本机覆盖人设（${ov.length} 字）"
            cardFile(ctx, id) != null -> "使用角色卡自带人设（${defaultText(ctx, id).length} 字）"
            else -> "使用内置默认人设（${BUILTIN_DEFAULT.length} 字）"
        }
    }

    /** 保存本机覆盖并立即生效；返回 null = 成功，否则错误文案。绝不写角色卡目录。 */
    fun save(ctx: android.content.Context, id: String?, text: String): String? {
        validate(text)?.let { return it }
        Memory.savePersonaOverride(ctx, id, text.trim())
        applyRuntime(ctx, id)
        return null
    }

    /** 恢复默认：删除本机覆盖并立即生效（内置角色回内置人设，卡角色回卡内 persona.txt）。 */
    fun reset(ctx: android.content.Context, id: String?) {
        Memory.clearPersonaOverride(ctx, id)
        applyRuntime(ctx, id)
    }

    /**
     * 每轮对话前（Companion.local / Companion.prompt）调用：存在本机覆盖时确保运行期人设是覆盖值；
     * 无覆盖时不动（保持切卡/启动时 CardStore.applyActive 设置的卡内人设或内置人设）。
     */
    fun applyOnTurn(ctx: android.content.Context, id: String?) {
        val ov = Memory.personaOverride(ctx, id) ?: return
        runCatching { ConversationController.setCardPersona(ov) }
    }

    /**
     * 运行期应交给 `ConversationController.setCardPersona` 的人设：
     * 本机覆盖优先；否则卡内 persona.txt；内置角色或卡内没有 persona 文件 → null（内置 HK416 人设）。
     * 纯函数（只读偏好/卡文件），JVM 单测直接断言；`ConversationController` 因依赖 android.os.Looper
     * 无法在纯 JVM 单测里初始化，所以运行期调用一律包在 runCatching 里。
     */
    fun runtimePersona(ctx: android.content.Context, id: String?): String? {
        val ov = Memory.personaOverride(ctx, id)
        return if (ov != null) ov else cardFile(ctx, id)
    }

    private fun applyRuntime(ctx: android.content.Context, id: String?) {
        val runtime: String? = runtimePersona(ctx, id)
        // 卡内没有 persona.txt 且无覆盖 → null = 内置 HK416 人设（与 CardStore.applyActive 一致）
        runCatching { ConversationController.setCardPersona(runtime) }
    }

    /**
     * 结构化模板 → 人设文本（可选辅助：显示名/性格/口癖/示例对话 → 自由文本，仍由用户检查后保存）。
     * Android 卡的人设结构只有自由文本（persona.txt 全文即 system 人设本体），所以这里只做拼装。
     * 显示名为空返回 ""。
     */
    fun composeTemplate(displayName: String, personality: String, catchphrase: String, example: String): String {
        val name = displayName.trim()
        if (name.isEmpty()) return ""
        val lines = mutableListOf("あなたは${name}。")
        personality.trim().takeIf { it.isNotEmpty() }?.let { lines.add("性格：$it") }
        catchphrase.trim().takeIf { it.isNotEmpty() }?.let { lines.add("口癖：$it") }
        example.trim().takeIf { it.isNotEmpty() }?.let { lines.add("例：$it") }
        lines.add("/no_think")
        return lines.joinToString("\n")
    }
}

/**
 * 设置页「角色人设」面板（DS-14）。
 *
 * 无参数、自带 `SmallTitle("角色人设")` + `Card`（默认折叠为一行 BasicComponent，点开才是编辑区），
 * 由 SettingsScreen.kt 的 page == Screen.Settings 列里调用（DS-13 负责入口）。
 * 编辑当前角色的人设（自由文本；另附可选的显示名/性格/口癖/示例对话模板生成），
 * 保存为本机覆盖并立即生效；可恢复默认；不会修改角色卡文件。
 */
@Composable
internal fun PersonaEditPanel() {
    val ctx = LocalContext.current
    val activeId = CardStore.activeId(ctx)
    val card = remember(activeId) { CardStore.active(ctx) }
    val id = card?.id
    val name = card?.name ?: "HK416"
    val colors = MiuixTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    var text by remember(id) { mutableStateOf(PersonaEdit.current(ctx, id)) }
    var status by remember(id) { mutableStateOf("") }
    var statusError by remember(id) { mutableStateOf(false) }
    var reset by remember { mutableStateOf(false) }
    var tName by remember(id) { mutableStateOf("") }
    var tPersonality by remember(id) { mutableStateOf("") }
    var tCatch by remember(id) { mutableStateOf("") }
    var tExample by remember(id) { mutableStateOf("") }

    @Composable
    fun field(label: String, value: String, change: (String) -> Unit) {
        OutlinedTextField(
            value, change, Modifier.fillMaxWidth(),
            label = { Text(label, fontSize = 13.sp) },
            singleLine = true,
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = colors.onSurface, unfocusedTextColor = colors.onSurface,
                focusedBorderColor = colors.primary, unfocusedBorderColor = colors.onSurfaceVariantSummary,
                cursorColor = colors.primary, focusedLabelColor = colors.primary,
                unfocusedLabelColor = colors.onSurfaceSecondary,
            ),
        )
    }

    SmallTitle("角色人设")
    Card(insideMargin = PaddingValues(14.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            BasicComponent(
                title = "人设编辑 · $name",
                summary = "编辑当前角色的人设（本机覆盖，不改动角色卡文件；可恢复默认）",
                onClick = { open = !open },
            )
            if (open) {
                Text(
                    text = "人设决定对话伙伴说话的方式和性格。保存后立即生效，仅保存在本机；" +
                        "角色卡内的 persona 文件与 manifest 保持原样。",
                    fontSize = 13.sp, color = colors.onSurfaceSecondary,
                )
                Text(
                    text = "当前：" + PersonaEdit.statusLine(ctx, id),
                    fontSize = 13.sp, color = colors.onSurfaceSecondary,
                )
                OutlinedTextField(
                    text,
                    { if (it.length <= PersonaEdit.MAX_CHARS) { text = it; status = "" } },
                    Modifier.fillMaxWidth().heightIn(min = 140.dp),
                    label = { Text("人设文本（直接作为角色 system 提示词）", fontSize = 13.sp) },
                    maxLines = 10,
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedTextColor = colors.onSurface, unfocusedTextColor = colors.onSurface,
                        focusedBorderColor = colors.primary, unfocusedBorderColor = colors.onSurfaceVariantSummary,
                        cursorColor = colors.primary, focusedLabelColor = colors.primary,
                        unfocusedLabelColor = colors.onSurfaceSecondary,
                    ),
                )
                Text("${text.length} / ${PersonaEdit.MAX_CHARS}", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val err = PersonaEdit.save(ctx, id, text)
                            if (err != null) {
                                status = err; statusError = true
                            } else {
                                text = PersonaEdit.current(ctx, id)
                                status = "已保存（${text.length} 字），立即生效"; statusError = false
                                android.widget.Toast.makeText(ctx, "人设已保存", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        },
                        colors = ButtonDefaults.buttonColorsPrimary(),
                    ) { Text("保存人设", fontSize = 14.sp) }
                    TextButton(
                        text = "放弃修改",
                        onClick = { text = PersonaEdit.current(ctx, id); status = "已放弃未保存的修改"; statusError = false },
                    )
                    TextButton(text = "恢复默认", onClick = { reset = true })
                }
                if (status.isNotBlank()) {
                    Text(status, fontSize = 13.sp, color = if (statusError) colors.error else colors.primary)
                }
                HorizontalDivider()
                Text(
                    text = "可选：用模板生成人设（填写后点「生成到编辑框」，检查无误再点「保存人设」）",
                    fontSize = 13.sp, color = colors.onSurfaceSecondary,
                )
                field("显示名（必填，如：HK416）", tName) { tName = it }
                field("性格（如：傲娇、嘴硬心软）", tPersonality) { tPersonality = it }
                field("口癖（如：哼、真拿你没办法）", tCatch) { tCatch = it }
                field("示例对话（如：おはよう → おはよう。|||早上好。）", tExample) { tExample = it }
                TextButton(
                    text = "生成到编辑框",
                    onClick = {
                        val composed = PersonaEdit.composeTemplate(tName, tPersonality, tCatch, tExample)
                        if (composed.isEmpty()) {
                            status = "请先填写显示名"; statusError = true
                        } else {
                            text = composed; status = "已生成到编辑框，请检查后保存"; statusError = false
                        }
                    },
                )
            }
        }
    }
    if (reset) {
        Confirm(
            "恢复默认人设？",
            "将移除当前角色的本机人设覆盖，恢复为角色卡自带的默认人设（不会修改角色卡文件）。",
            { reset = false },
        ) {
            reset = false
            PersonaEdit.reset(ctx, id)
            text = PersonaEdit.current(ctx, id)
            status = "已恢复默认人设"; statusError = false
            android.widget.Toast.makeText(ctx, "已恢复默认", android.widget.Toast.LENGTH_SHORT).show()
        }
    }
}
