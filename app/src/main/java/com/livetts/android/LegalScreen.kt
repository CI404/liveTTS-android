package com.livetts.android

import android.content.Context
import android.util.Log
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.TextButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.io.InputStream

/**
 * 法律文本：设置 → 隐私与协议 → 《隐私政策》/《用户协议》。
 *
 * 正文唯一来源是随 APK 分发的 `assets/legal/privacy.md` 与 `assets/legal/user-agreement.md`
 * （Android 适配版，与鸿蒙 rawfile/legal 下的 privacy.md、user-agreement.md 同源；平台权限、存储位置、入口名称按 Android
 * 实际实现改写，见报告）。应用内不另维护一份「应用内版本」。
 *
 * Markdown 渲染只做极轻量分块（与鸿蒙 `Legal.ets` 的 parseDoc 同一算法）：
 *  - `#` / `##` / `###` 起新小节（去掉 # 号）；
 *  - `---` 与表格分隔行 `|---|` 丢弃；
 *  - `| a | b |` 表格行压成 `a · b`；
 *  - `> ` 引用保留为普通段落；`- ` 列表加 `· ` 前缀；
 *  - `**粗体**` 与反引号直接去掉（**文字一个不少**，只是不再有格式）。
 */
internal enum class LegalDoc(val key: String, val title: String, val asset: String) {
    PRIVACY("privacy", "隐私政策", "privacy.md"),
    AGREEMENT("agreement", "用户协议", "user-agreement.md");

    companion object {
        fun fromKey(key: String?): LegalDoc? {
            if (key.isNullOrBlank()) return null
            return values().firstOrNull { it.key == key.trim().lowercase() || it.name.equals(key.trim(), ignoreCase = true) }
        }
    }
}

internal data class LegalBlock(val title: String, val body: String)

internal data class LegalMeta(
    val docVersion: String = "",
    val effectiveDate: String = "",
    val updatedDate: String = "",
)

internal object LegalText {
    private const val TAG = "LivettsLegal"

    /** 纯 JVM 单测里 android.util.Log 是未实现的桩；日志失败绝不能影响业务逻辑。 */
    private fun plog(msg: String) {
        runCatching { Log.i(TAG, msg) }
    }

    /** 从 APK assets 读取全文（`legal/<asset>`）；失败返回 null（UI 如实提示，不假装有内容）。 */
    fun load(ctx: Context, doc: LegalDoc): String? = try {
        ctx.assets.open("legal/" + doc.asset).use { input -> readAll(input) }
    } catch (e: Exception) {
        plog("load legal/${doc.asset} failed: ${e.message}")
        null
    }

    /** 纯函数读取入口（JVM 单测用）：`open` 收到 `legal/xxx.md` 相对路径，返回输入流或 null。 */
    fun loadText(doc: LegalDoc, open: (String) -> InputStream?): String? = try {
        open("legal/" + doc.asset)?.use { input -> readAll(input) }
    } catch (e: Exception) {
        plog("loadText legal/${doc.asset} failed: ${e.message}")
        null
    }

    private fun readAll(input: InputStream): String = input.readBytes().toString(Charsets.UTF_8)

    /** 去掉内联装饰符号（粗体/反引号不渲染，但**文字一个不少**）。 */
    fun cleanInline(s: String): String = s.replace("**", "").replace("`", "").trim()

    /** 把 .md 切成「小节 = 标题 + 正文」（与鸿蒙 Legal.ets parseDoc 同一算法）。 */
    fun parse(raw: String): List<LegalBlock> {
        val out = ArrayList<LegalBlock>()
        var title = ""
        var body = StringBuilder()

        fun flush() {
            val b = body.toString().trim()
            if (title.isNotEmpty() || b.isNotEmpty()) out.add(LegalBlock(title, b))
            title = ""
            body = StringBuilder()
        }

        for (rawLine in raw.split('\n')) {
            val ln = rawLine.trim()
            if (ln.isEmpty()) {
                // 连续空行压成一次换行（Text 自己会折行，空行只做段落间距）
                if (body.isNotEmpty() && !body.endsWith("\n")) body.append('\n')
                continue
            }
            if (ln == "---") continue
            if (ln.startsWith("|")) {
                // 表格分隔行 |---|---|
                if (ln.contains("---")) continue
                val cells = ArrayList<String>()
                for (part in ln.split('|')) {
                    val c = cleanInline(part)
                    if (c.isNotEmpty()) cells.add(c)
                }
                body.append(cells.joinToString(" · ")).append('\n')
                continue
            }
            if (ln.startsWith("### ")) {
                flush(); title = cleanInline(ln.substring(4)); continue
            }
            if (ln.startsWith("## ")) {
                flush(); title = cleanInline(ln.substring(3)); continue
            }
            if (ln.startsWith("# ")) {
                flush(); title = cleanInline(ln.substring(2)); continue
            }
            if (ln.startsWith("> ")) {
                body.append(cleanInline(ln.substring(2))).append('\n'); continue
            }
            if (ln.startsWith("- ")) {
                body.append("· ").append(cleanInline(ln.substring(2))).append('\n'); continue
            }
            body.append(cleanInline(ln)).append('\n')
        }
        flush()
        return out
    }

    /** 解析文首的 `文档版本 / 生效日期 / 最近更新`（与正文同一来源，不另写常量）。 */
    fun meta(raw: String): LegalMeta {
        var ver = ""
        var eff = ""
        var upd = ""
        for (line in raw.split('\n')) {
            val t = cleanInline(line.trim().removePrefix(">").trim())
            if (!t.contains("文档版本") && !t.contains("生效日期") && !t.contains("最近更新")) continue
            for (token in t.split('\u3000', '　', '|')) {
                val s = token.trim()
                if (s.startsWith("文档版本")) ver = afterColon(s)
                else if (s.startsWith("生效日期")) eff = afterColon(s)
                else if (s.startsWith("最近更新")) upd = afterColon(s)
            }
        }
        return LegalMeta(ver, eff, upd)
    }

    private fun afterColon(token: String): String =
        token.substringAfter('：', "").ifEmpty { token.substringAfter(':', "") }.trim()

    /** 版本/生效日期行（页面展示用）。 */
    fun metaLine(doc: LegalDoc, meta: LegalMeta): String =
        "《" + doc.title + "》文档版本 " + meta.docVersion.ifBlank { "—" } +
            " · 生效日期 " + meta.effectiveDate.ifBlank { "—" } +
            " · 最近更新 " + meta.updatedDate.ifBlank { "—" }
}

// ============================================================================
// 设置 → 隐私与协议（中心页）
// ============================================================================

@Composable
internal fun LegalCenterScreen(
    initialDoc: String?,
    onBack: () -> Unit,
    onOpenMode: () -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    var docKey by remember(initialDoc) { mutableStateOf(initialDoc?.let { LegalDoc.fromKey(it)?.key }) }
    val doc = LegalDoc.fromKey(docKey)
    if (doc != null) {
        LegalDocScreen(doc = doc, onBack = { docKey = null })
        return
    }
    LegalCenter(ctx = ctx, onBack = onBack, onOpenDoc = { docKey = it.key }, onOpenMode = onOpenMode)
}

@Composable
private fun LegalCenter(
    ctx: Context,
    onBack: () -> Unit,
    onOpenDoc: (LegalDoc) -> Unit,
    onOpenMode: () -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    val scope = rememberCoroutineScope()
    var agreed by remember { mutableStateOf(PrivacyConsent.isAgreed(ctx)) }
    var version by remember { mutableStateOf(PrivacyConsent.agreedVersion(ctx)) }
    var note by remember { mutableStateOf("") }
    var noteIsError by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(false) }
    var confirmWithdraw by remember { mutableStateOf(false) }

    fun refresh() {
        agreed = PrivacyConsent.isAgreed(ctx)
        version = PrivacyConsent.agreedVersion(ctx)
    }

    val metas = remember {
        LegalDoc.values().map { d ->
            val raw = LegalText.load(ctx, d).orEmpty()
            d to LegalText.meta(raw)
        }
    }
    val appVersion = remember {
        runCatching { "LiveTTS Android v" + BuildConfig.VERSION_NAME + " (" + BuildConfig.VERSION_CODE + ")" }
            .getOrDefault("LiveTTS Android")
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "隐私与协议",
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
        Box(
            Modifier.padding(innerPadding).fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                SmallTitle("隐私同意")
                Card(insideMargin = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "当前状态",
                                fontSize = 13.sp,
                                color = colors.onSurfaceVariantSummary,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                if (agreed) "已同意 · 版本 v$version" else "未同意 · 仅本地模式",
                                fontSize = 13.sp,
                                color = if (agreed) colors.primary else colors.error,
                            )
                        }
                        Text(
                            if (agreed) {
                                "你已同意当前版本的隐私政策（政策版本 v${PrivacyConsent.POLICY_VERSION}）。" +
                                    "云端对话、联网工具与在线语音识别可在你主动开启后使用；你可以随时撤回同意。"
                            } else {
                                "你尚未同意隐私政策：云端对话、联网工具与在线语音识别已停用，仅可使用本地功能" +
                                    "（本地对话、语音合成、角色提醒等）。同意后才能开启云端等联网能力。"
                            },
                            fontSize = 14.sp,
                            lineHeight = 21.sp,
                            color = colors.onSurface,
                        )
                        Text(
                            "同意记录保存在应用私有目录（filesDir/${PrivacyConsent.AGREED_FILE}）；" +
                                "隐私政策版本变更后会重新征求你的同意。",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                        if (!agreed) {
                            TextButton(
                                text = "同意当前版本（v${PrivacyConsent.POLICY_VERSION}）",
                                onClick = {
                                    val ok = PrivacyConsent.agree(ctx)
                                    refresh()
                                    note = if (ok) {
                                        "已同意隐私政策（版本 v${PrivacyConsent.POLICY_VERSION}）。" +
                                            "现在可以在「模式设置」开启云端模式，或在「联网工具」中开启对应工具；" +
                                            "在线语音识别如需使用，请在「设置 → 语音输入」中把识别方式改为「自动」。"
                                    } else {
                                        "保存同意状态失败，请重试"
                                    }
                                    noteIsError = !ok
                                },
                            )
                        } else {
                            TextButton(
                                text = if (busy) "正在撤回…" else "撤回同意",
                                onClick = { if (!busy) confirmWithdraw = true },
                            )
                        }
                    }
                }

                if (note.isNotBlank()) {
                    Text(
                        note,
                        fontSize = 13.sp,
                        lineHeight = 20.sp,
                        color = if (noteIsError) colors.error else colors.primary,
                    )
                }

                SmallTitle("协议全文")
                Card {
                    BasicComponent(
                        title = "《隐私政策》",
                        summary = "数据怎么处理、权限逐条说明",
                        onClick = { onOpenDoc(LegalDoc.PRIVACY) },
                        endActions = {
                            Icon(
                                imageVector = MiuixIcons.Basic.ArrowRight,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        },
                    )
                    BasicComponent(
                        title = "《用户协议》",
                        summary = "服务内容、AI 内容与责任边界",
                        onClick = { onOpenDoc(LegalDoc.AGREEMENT) },
                        endActions = {
                            Icon(
                                imageVector = MiuixIcons.Basic.ArrowRight,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                        },
                    )
                }

                SmallTitle("版本与生效日期")
                Card(insideMargin = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        metas.forEach { (d, m) ->
                            Text(
                                LegalText.metaLine(d, m),
                                fontSize = 13.sp,
                                lineHeight = 20.sp,
                                color = colors.onSurfaceSecondary,
                            )
                        }
                        Text(
                            "同意记录：隐私政策版本 v${PrivacyConsent.POLICY_VERSION}（与鸿蒙版一致）；" +
                                "正文与随包分发的 assets/legal/*.md 一致。",
                            fontSize = 12.sp,
                            lineHeight = 18.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }

                SmallTitle("关于 LiveTTS")
                Card(insideMargin = PaddingValues(16.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            "LiveTTS",
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                        )
                        Text(appVersion, fontSize = 13.sp, color = colors.onSurfaceVariantSummary)
                        Text(
                            "AI 生成内容说明",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = colors.onSurface,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        Text(
                            "· 对话回复、主动问候与朗读语音由人工智能模型生成" +
                                "（本地模式下由本机运行的模型生成；云端模式下由你配置的第三方模型生成），" +
                                "都属于 AI 生成合成内容。\n" +
                                "· 生成内容可能不准确、不完整或与你预期不符，不构成任何专业建议；请自行判断。\n" +
                                "· 本应用不提供 AI 生成内容的导出或分享入口。",
                            fontSize = 13.sp,
                            lineHeight = 21.sp,
                            color = colors.onSurfaceSecondary,
                        )
                        Text(
                            "运行数据保存在应用私有目录（应用沙箱 SharedPreferences / filesDir / noBackupFilesDir），" +
                                "卸载即删除；角色卡与模型由你自行导入，应用内置示例角色 HK416（Live2D）与本地语音合成模型。" +
                                "云端配置与 API Key 使用 Android Keystore（AES-GCM）加密保存在 noBackupFilesDir，不进入备份。",
                            fontSize = 12.sp,
                            lineHeight = 19.sp,
                            color = colors.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 6.dp),
                        )
                        Text(
                            "联网功能默认关闭：只有你同意隐私政策，并在「模式设置」中主动开启云端模式、" +
                                "在「联网工具」中开启对应工具后，才会向你配置的云端 LLM 端点或联网工具数据源发送必要数据；" +
                                "可随时在「模式设置」切回本地模式或撤回同意。",
                            fontSize = 12.sp,
                            lineHeight = 19.sp,
                            color = colors.onSurfaceVariantSummary,
                            modifier = Modifier.padding(top = 4.dp),
                        )
                    }
                }

                TextButton(text = "查看「模式设置」", onClick = onOpenMode)
            }
        }
    }

    if (confirmWithdraw) {
        Dialog(onDismissRequest = { if (!busy) confirmWithdraw = false }) {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        "撤回隐私同意？",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                    Text(
                        "撤回后将立即：\n" +
                            "· 停用云端对话并切回本地模式（已保存的云端配置仍加密保留，重新同意后可再次启用）；\n" +
                            "· 停用联网工具（需重新同意后才能开启）；\n" +
                            "· 在线语音识别切到「仅离线」并清除在线识别授权。\n\n" +
                            "本地对话、语音合成、角色形象与提醒不受影响。重新同意后可再次开启上述联网能力。",
                        fontSize = 13.sp,
                        lineHeight = 21.sp,
                        color = colors.onSurfaceSecondary,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(text = "取消", onClick = { if (!busy) confirmWithdraw = false })
                        TextButton(text = "确认撤回", onClick = {
                            if (busy) return@TextButton
                            confirmWithdraw = false
                            busy = true
                            note = "正在撤回…"
                            noteIsError = false
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { PrivacyConsent.withdraw(ctx) }
                                busy = false
                                refresh()
                                note = if (r.consentCleared) {
                                    buildString {
                                        append("已撤回同意：")
                                        append(if (r.cloudDisabled) "云端对话已停用并切回本地模式" else "云端对话正在停止（当前操作结束后生效）")
                                        append("；")
                                        append(if (r.onlineAsrDisabled) "在线语音识别已切到仅离线" else "在线语音识别未能切换，请在「语音输入」中手动设为仅离线")
                                        append("。已保存的云端配置仍加密保留，重新同意后可再次启用。")
                                    }
                                } else {
                                    "撤回失败：无法删除同意记录，请重试"
                                }
                                noteIsError = !r.consentCleared
                            }
                        })
                    }
                }
            }
        }
    }
}

// ============================================================================
// 单份协议全文
// ============================================================================

@Composable
internal fun LegalDocScreen(doc: LegalDoc, onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val colors = MiuixTheme.colorScheme
    BackHandler(onBack = onBack)
    val raw = remember(doc) { LegalText.load(ctx, doc) }
    val blocks = remember(raw) { raw?.let { LegalText.parse(it) }.orEmpty() }
    val meta = remember(raw) { LegalText.meta(raw.orEmpty()) }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = doc.title,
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
        Box(
            Modifier.padding(innerPadding).fillMaxSize(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .widthIn(max = 760.dp)
                    .fillMaxSize()
                    .verticalScroll(rememberScrollState())
                    .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 32.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (raw == null) {
                    Card(insideMargin = PaddingValues(16.dp)) {
                        Text(
                            "无法读取法律文本（assets/legal/" + doc.asset + "）。请重新安装应用后再试。",
                            fontSize = 14.sp,
                            lineHeight = 21.sp,
                            color = colors.error,
                        )
                    }
                } else {
                    Text(
                        LegalText.metaLine(doc, meta) + " · 全文与随包分发的 assets/legal/" + doc.asset + " 一致",
                        fontSize = 12.sp,
                        lineHeight = 18.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    blocks.forEach { b ->
                        Card(insideMargin = PaddingValues(16.dp)) {
                            Column(Modifier.fillMaxWidth()) {
                                if (b.title.isNotEmpty()) {
                                    Text(
                                        b.title,
                                        fontSize = 15.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = colors.onSurface,
                                    )
                                }
                                if (b.body.isNotEmpty()) {
                                    Text(
                                        b.body,
                                        fontSize = 13.sp,
                                        lineHeight = 23.sp,
                                        color = colors.onSurfaceSecondary,
                                        modifier = Modifier.padding(top = if (b.title.isNotEmpty()) 8.dp else 0.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
