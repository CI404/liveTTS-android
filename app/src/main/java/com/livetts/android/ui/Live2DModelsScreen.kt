package com.livetts.android.ui

import android.os.Handler
import android.os.Looper
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.CardStore
import com.livetts.android.core.live2d.AvatarBinding
import com.livetts.android.core.live2d.BindingState
import com.livetts.android.core.live2d.Live2DImporter
import com.livetts.android.core.live2d.Live2DLibrary
import com.livetts.android.core.live2d.Live2dHint
import com.livetts.android.core.live2d.Live2DLibrary.SkippedModel
import com.livetts.android.live2d.AvatarLibrary
import com.livetts.android.live2d.AvatarLog
import com.livetts.android.live2d.SafImportReader
import java.util.Locale
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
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

/**
 * 「Live2D 模型库」三级页（设置 → 角色形象 → Live2D 模型库）。
 *
 * 对齐鸿蒙 2.0.1 的 `Live2DLibrary` / 外观绑定能力，但按 Android 存储与 UI 现实落地：
 *  - 模型库根 = `getExternalFilesDir(null)/live2d`（回落 `filesDir/live2d`）；顶部显示真实绝对路径；
 *  - 「导入模型文件夹…」走 SAF `OpenDocumentTree`，复制进库根（不留 SAF 依赖；规则见 Live2DImporter）；
 *  - 「重新扫描」与导入都在工作线程执行，主线程只更新 Compose 状态；
 *  - 当前角色卡区：卡内嵌 live2d → 只说明「卡内模型优先，外部绑定不覆盖」，禁用外部选择；
 *    否则列出推荐（来自 live2dHint 的匹配，分数/依据/置信度）与模型库全部模型（点「绑定」即写 user）；
 *    未确认的 auto / packager 绑定标「待确认」，给「确认使用」「解除 / 暂不绑定」；
 *    「不绑定（无外观）」/「解除绑定」= 删除绑定 + 记入 dismissed（之后不再自动匹配，手动重选可恢复）；
 *  - 每次绑定变更先落盘（失败红字且不重载），成功后通过 [onAvatarChanged] 交给
 *    `AvatarLoader.applyForActive` 即时重载当前外观（boot / 切卡 / debug.card 也走同一 helper）；
 *  - 模型列表展示 name/modelId/入口/贴图数/动作组/moc 版本/大小/参数签名/forCard/被哪些卡绑定；
 *    坏目录（skipped）带原因列出；空库有明确空态和导入指引。
 */
@Composable
fun Live2DModelsScreen(
    onBack: () -> Unit,
    onAvatarChanged: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    val main = remember { Handler(Looper.getMainLooper()) }
    val root = remember { AvatarLibrary.root(context) }
    val rootPath = remember { root.absolutePath }
    val externalOk = remember { AvatarLibrary.usesExternalStorage(context) }

    var models by remember { mutableStateOf<List<Live2DLibrary.Live2DModelInfo>>(emptyList()) }
    var skipped by remember { mutableStateOf<List<SkippedModel>>(emptyList()) }
    var state by remember { mutableStateOf(BindingState()) }
    var activeCard by remember { mutableStateOf<CardStore.Card?>(CardStore.active(context)) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    fun adopt(result: AvatarLibrary.SyncResult) {
        models = result.models
        skipped = result.skipped
        state = result.state
        activeCard = CardStore.active(context)
    }

    fun scan() {
        if (busy) return
        busy = true
        status = "正在扫描模型库…"
        statusIsError = false
        val app = context.applicationContext
        Thread({
            val result = runCatching { AvatarLibrary.sync(app) }.getOrNull()
            main.post {
                busy = false
                if (result == null) {
                    status = "扫描失败：无法读取模型库"
                    statusIsError = true
                    AvatarLog.e("ui scan: failed (unexpected exception)")
                } else {
                    adopt(result)
                    val parts = ArrayList<String>()
                    parts += "扫描完成：${result.models.size} 个模型"
                    if (result.skipped.isNotEmpty()) parts += "跳过 ${result.skipped.size} 个目录"
                    if (result.mergedCount > 0) parts += "合并 bindings.json ${result.mergedCount} 条"
                    if (result.autoBound.isNotEmpty()) parts += "自动匹配 ${result.autoBound.size} 张卡（待确认）"
                    val warnings = ArrayList<String>()
                    if (!result.saved) warnings += (result.error ?: "绑定文件写入失败")
                    if (!result.modelsWritten) warnings += "models.json 写入失败（不影响模型与绑定）"
                    status = parts.joinToString("；") +
                        if (warnings.isNotEmpty()) "；注意：${warnings.joinToString("；")}" else ""
                    statusIsError = warnings.isNotEmpty()
                    // 扫描发现的新模型/被删除的模型/合并的新绑定都可能改变当前卡的有效外观 → 统一重载
                    onAvatarChanged()
                }
            }
        }, "livetts-live2d-scan").start()
    }

    LaunchedEffect(Unit) { scan() }

    /** 在后台写绑定；成功才更新 UI 并触发当前外观重载，失败红字且不重载。 */
    fun mutate(work: () -> Boolean, okMessage: String) {
        if (busy) return
        busy = true
        val app = context.applicationContext
        Thread({
            val ok = runCatching { work() }.getOrDefault(false)
            val fresh = if (ok) runCatching { AvatarLibrary.readBindings(app) }.getOrNull() else null
            main.post {
                busy = false
                if (ok && fresh != null) {
                    state = fresh
                    activeCard = CardStore.active(app)
                    status = okMessage
                    statusIsError = false
                    onAvatarChanged()
                } else {
                    status = "操作失败：无法保存绑定（模型可能不在库中，或绑定文件写入失败）。设置未改变，请检查存储空间后重试。"
                    statusIsError = true
                }
            }
        }, "livetts-live2d-bind").start()
    }

    fun selectModel(card: CardStore.Card, modelId: String, modelName: String) {
        mutate(
            work = { AvatarLibrary.setUserBinding(context, card.id, modelId) },
            okMessage = "已绑定 ${modelName}（${modelId}，用户选择）。正在应用外观…",
        )
    }

    fun confirmBinding(card: CardStore.Card, modelId: String) {
        mutate(
            work = { AvatarLibrary.confirmBinding(context, card.id) },
            okMessage = "已确认绑定 ${modelId}（用户选择，已确认）。正在应用外观…",
        )
    }

    fun declineBinding(card: CardStore.Card) {
        val hadBinding = state.bindings.containsKey(card.id)
        mutate(
            work = { AvatarLibrary.declineBinding(context, card.id) },
            okMessage = if (hadBinding) {
                "已解除外部绑定；之后不再自动匹配，可随时手动重选。正在应用外观…"
            } else {
                "已选择不绑定（无外观）；之后不再自动匹配，可随时手动重选。"
            },
        )
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree(),
    ) { uri ->
        if (uri == null) {
            status = "已取消导入（未选择文件夹）"
            statusIsError = false
        } else if (!busy) {
            busy = true
            status = "正在读取所选文件夹…"
            statusIsError = false
            val app = context.applicationContext
            Thread({
                val outcome = runCatching {
                    val reader = SafImportReader(app, uri)
                    Live2DImporter.import(reader, AvatarLibrary.root(app), System.currentTimeMillis()) { done, total, label ->
                        main.post {
                            status = "正在导入 $done/$total：$label…"
                            statusIsError = false
                        }
                    }
                }.getOrNull()
                if (outcome == null) {
                    AvatarLog.e("ui import: cannot open selected SAF tree")
                    main.post {
                        busy = false
                        status = "导入失败：无法读取所选文件夹（请重新授权后重试）"
                        statusIsError = true
                    }
                } else {
                    AvatarLog.i(
                        "ui import: imported=${outcome.imported.map { "${it.modelId}(${it.files}f,${it.bytes}B)" }} " +
                            "failed=${outcome.failed} errors=${outcome.errors}",
                    )
                    if (outcome.failed.isNotEmpty() || outcome.errors.isNotEmpty()) {
                        AvatarLog.w("ui import failed: ${outcome.failed + outcome.errors}")
                    }
                    val synced = runCatching { AvatarLibrary.sync(app) }.getOrNull()
                    main.post {
                        busy = false
                        if (synced != null) adopt(synced)
                        val parts = ArrayList<String>()
                        if (outcome.imported.isNotEmpty()) {
                            parts += "导入成功：" + outcome.imported.joinToString("、") {
                                "${it.modelId}（${it.files} 个文件，${formatBytes(it.bytes)}）"
                            }
                        }
                        if (outcome.failed.isNotEmpty()) parts += "失败：${outcome.failed.joinToString("；")}"
                        if (outcome.errors.isNotEmpty()) parts += outcome.errors.joinToString("；")
                        status = parts.joinToString("；").ifEmpty { "导入完成，但没有导入任何模型" }
                        statusIsError = outcome.imported.isEmpty() || outcome.failed.isNotEmpty() || outcome.errors.isNotEmpty()
                        if (synced == null) {
                            status = "$status；模型库同步失败（请点「重新扫描」重试）"
                            statusIsError = true
                        } else {
                            if (!synced.saved) {
                                status = "$status；注意：${synced.error ?: "绑定文件写入失败"}"
                                statusIsError = true
                            }
                            // 新导入的模型可能触发自动匹配 / 让既有绑定恢复可用 → 立即重载当前外观
                            onAvatarChanged()
                        }
                    }
                }
            }, "livetts-live2d-import").start()
        }
    }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = "Live2D 模型库",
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
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            status?.let { line ->
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Text(
                        text = line,
                        fontSize = 12.sp,
                        color = if (statusIsError) colors.error else colors.primary,
                    )
                }
            }

            // ---------------- 模型库位置与说明 ----------------
            Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "模型库位置（" + (if (externalOk) "App 专属外部目录" else "App 私有目录回落") + "）",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = rootPath,
                        fontSize = 11.sp,
                        color = colors.onSurface,
                        fontFamily = FontFamily.Monospace,
                    )
                    Text(
                        text = "把含 *.model3.json 的模型目录（整个文件夹）放到上面的 live2d/ 下，或点下方「导入模型文件夹…」。",
                        fontSize = 12.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "模型可经 USB / 文件管理放入（Android 11+ 部分文件管理器不能直接访问 Android/data，此时请用「导入模型文件夹…」或 adb）。App 不内置角色模型。",
                        fontSize = 10.sp,
                        color = colors.onSurfaceVariantSummary,
                    )
                    Text(
                        text = "外观优先级：卡内嵌 Live2D ＞ 绑定模型（存在且在库）＞ 无（默认内置/空白）。卡内模型优先，外部绑定不会覆盖卡自带外观。",
                        fontSize = 11.sp,
                        color = colors.primary,
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Button(
                    onClick = { if (!busy) importLauncher.launch(null) },
                    modifier = Modifier.weight(1.3f),
                    colors = ButtonDefaults.buttonColorsPrimary(),
                ) {
                    Text(if (busy) "处理中…" else "导入模型文件夹…", fontSize = 14.sp)
                }
                Button(
                    onClick = { scan() },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (busy) "处理中…" else "重新扫描", fontSize = 14.sp)
                }
            }

            // ---------------- 当前角色卡绑定 ----------------
            SmallTitle("当前角色卡绑定")
            val card = activeCard
            if (card == null) {
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                    Text(
                        text = "未选择角色卡：外部绑定只对角色卡生效。请先在「设置 → 角色卡」里切换一张卡；下方仍可导入和管理模型。",
                        fontSize = 13.sp,
                        color = colors.onSurface,
                    )
                }
            } else {
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "当前角色卡：${card.name}（${card.id}）",
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        val embedded = card.live2dEntry
                        if (embedded != null) {
                            Text(
                                text = "此卡自带 Live2D 外观（$embedded），优先使用卡内模型；外部绑定不会覆盖。",
                                fontSize = 12.sp,
                                color = colors.primary,
                            )
                            state.bindings[card.id]?.let { b ->
                                Text(
                                    text = "已保存的外部绑定：${b.modelId}（不生效，仅保留记录；卡内模型始终优先）。",
                                    fontSize = 11.sp,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                        } else {
                            val hint = card.live2dHintParsed
                            val binding = state.bindings[card.id]
                            val boundModel = binding?.let { b -> models.firstOrNull { it.modelId == b.modelId } }
                            val hintMatches = if (hint.present) {
                                Live2DLibrary.matchCard(card.id, card.name, hint, models)
                            } else {
                                emptyList()
                            }

                            when {
                                !hint.present -> Text(
                                    text = "这张卡没有 Live2D 线索（live2dHint）；仍可从下方模型列表手动绑定。",
                                    fontSize = 12.sp,
                                    color = colors.onSurfaceVariantSummary,
                                )
                                else -> Text(
                                    text = "卡内 Live2D 线索：" + hintSummary(hint),
                                    fontSize = 11.sp,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }

                            when {
                                binding == null -> Text(
                                    text = "当前外观：未绑定外部模型（无外观）。",
                                    fontSize = 12.sp,
                                    color = colors.onSurface,
                                )
                                boundModel == null -> Text(
                                    text = "当前绑定：${binding.modelId}（${Live2DLibrary.sourceLabel(binding.source)}）—— 模型不在模型库中，暂不生效。请重新导入该模型，或解除绑定后重选。",
                                    fontSize = 12.sp,
                                    color = colors.error,
                                )
                                else -> Text(
                                    text = "当前绑定：${boundModel.name}（${binding.modelId} · ${Live2DLibrary.sourceLabel(binding.source)} · " +
                                        (if (binding.confirmed) "已确认" else "待确认") +
                                        (if (binding.basis.isNotEmpty()) " · ${Live2DLibrary.basisText(binding.basis, binding.confidence)}" else "") + "）",
                                    fontSize = 12.sp,
                                    color = colors.onSurface,
                                )
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (binding != null && !binding.confirmed && boundModel != null) {
                                    Button(
                                        onClick = { if (!busy) confirmBinding(card, binding.modelId) },
                                        modifier = Modifier.weight(1f),
                                        colors = ButtonDefaults.buttonColorsPrimary(),
                                    ) {
                                        Text("确认使用", fontSize = 13.sp)
                                    }
                                    TextButton(
                                        text = "解除 / 暂不绑定",
                                        onClick = { if (!busy) declineBinding(card) },
                                    )
                                } else if (binding != null) {
                                    TextButton(
                                        text = "解除绑定",
                                        onClick = { if (!busy) declineBinding(card) },
                                    )
                                } else {
                                    TextButton(
                                        text = "不绑定（无外观）",
                                        onClick = { if (!busy) declineBinding(card) },
                                    )
                                }
                            }

                            if (hintMatches.isNotEmpty()) {
                                HorizontalDivider()
                                Text(
                                    text = "推荐（来自卡内 Live2D 线索）",
                                    fontSize = 12.sp,
                                    color = colors.primary,
                                )
                                hintMatches.take(5).forEach { m ->
                                    val alreadyUser = binding?.modelId == m.modelId &&
                                        binding.source == AvatarBinding.SOURCE_USER && binding.confirmed
                                    val pendingSame = binding?.modelId == m.modelId && !binding.confirmed
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Column(
                                            modifier = Modifier.weight(1f),
                                            verticalArrangement = Arrangement.spacedBy(2.dp),
                                        ) {
                                            Text(
                                                text = "${m.modelName}（${m.modelId}） · ${m.score} 分 · ${confidenceLabel(m.confidence)}",
                                                fontSize = 12.sp,
                                                color = colors.onSurface,
                                            )
                                            Text(
                                                text = Live2DLibrary.basisText(m.basis, m.confidence),
                                                fontSize = 10.sp,
                                                color = colors.onSurfaceVariantSummary,
                                            )
                                        }
                                        TextButton(
                                            text = if (alreadyUser) "已绑定" else if (pendingSame) "确认" else "绑定",
                                            onClick = {
                                                if (!busy && !alreadyUser) {
                                                    if (pendingSame) {
                                                        confirmBinding(card, m.modelId)
                                                    } else {
                                                        selectModel(card, m.modelId, m.modelName)
                                                    }
                                                }
                                            },
                                            minWidth = 0.dp,
                                            minHeight = 28.dp,
                                            insideMargin = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                                        )
                                    }
                                }
                                Text(
                                    text = "自动匹配只在「高置信且唯一领先 ≥10 分（或唯一候选）」时生成待确认绑定；并列 / 低置信只列为推荐，不自动绑定。",
                                    fontSize = 10.sp,
                                    color = colors.onSurfaceVariantSummary,
                                )
                            }
                        }
                    }
                }
            }

            // ---------------- 模型库列表 ----------------
            SmallTitle("模型库（${models.size}）")
            if (models.isEmpty()) {
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 12.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("空库：还没有扫描到 Live2D 模型。", fontSize = 13.sp, color = colors.onSurface)
                        Text(
                            text = "请准备一个含 *.model3.json 的模型目录（同目录内通常还有 .moc3、贴图、动作/物理等文件），用上方「导入模型文件夹…」导入；或把整个目录放到上面的 live2d/ 路径下后点「重新扫描」。可选择单个模型目录，也可选择包含多个模型子目录的上一级文件夹。",
                            fontSize = 12.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }
            models.forEach { model ->
                val bindingCards = state.bindings.filterValues { it.modelId == model.modelId }.keys.sorted()
                val selectable = card != null && card.live2dEntry == null
                val boundToActive = selectable && state.bindings[card.id]?.modelId == model.modelId
                Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (selectable) {
                                Text(
                                    text = if (boundToActive) "●" else "○",
                                    fontSize = 14.sp,
                                    color = if (boundToActive) colors.primary else colors.onSurfaceVariantSummary,
                                )
                            }
                            Text(
                                text = "${model.name}（${model.modelId}）",
                                fontSize = 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                                modifier = Modifier.weight(1f),
                            )
                            if (selectable) {
                                TextButton(
                                    text = if (boundToActive) "已绑定" else "绑定",
                                    onClick = {
                                        if (!busy && !boundToActive) {
                                            selectModel(card, model.modelId, model.name)
                                        }
                                    },
                                    minWidth = 0.dp,
                                    minHeight = 28.dp,
                                    insideMargin = PaddingValues(horizontal = 10.dp, vertical = 0.dp),
                                )
                            }
                        }
                        Text(
                            text = "入口：${model.entry}",
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                            fontFamily = FontFamily.Monospace,
                        )
                        Text(
                            text = "贴图 ${model.textures} 张 · 动作组：" +
                                (if (model.motionGroups.isEmpty()) "无" else model.motionGroups.joinToString("、")) +
                                " · moc 版本：" + (if (model.mocVersion > 0) model.mocVersion.toString() else "未知") +
                                " · 大小：" + formatBytes(model.sizeBytes),
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                        model.paramSig?.let { sig ->
                            Text(
                                text = "参数签名：$sig",
                                fontSize = 10.sp,
                                color = colors.onSurfaceVariantSummary,
                                fontFamily = FontFamily.Monospace,
                            )
                        }
                        model.forCard?.let { fc ->
                            Text(
                                text = "显式线索 forCard.txt：$fc",
                                fontSize = 11.sp,
                                color = colors.onSurfaceVariantSummary,
                            )
                        }
                        Text(
                            text = if (bindingCards.isEmpty()) {
                                "尚未被任何角色卡绑定"
                            } else {
                                "已被角色卡绑定：${bindingCards.joinToString("、")}"
                            },
                            fontSize = 11.sp,
                            color = colors.onSurfaceVariantSummary,
                        )
                    }
                }
            }

            // ---------------- 跳过的坏目录 ----------------
            if (skipped.isNotEmpty()) {
                SmallTitle("已跳过的目录（${skipped.size}）")
                skipped.forEach { s ->
                    Card(insideMargin = PaddingValues(horizontal = 14.dp, vertical = 10.dp)) {
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(s.dirName, fontSize = 12.sp, color = colors.onSurface)
                            Text(s.reason, fontSize = 11.sp, color = colors.error)
                        }
                    }
                }
            }

            Text(
                text = "绑定保存在 App 私有目录 live2d_bindings.json（库里 bindings.json 只作只读输入）；模型文件与绑定都只存在本机。",
                fontSize = 10.sp,
                color = colors.onSurfaceVariantSummary,
            )
        }
    }
}

private fun hintSummary(hint: Live2dHint): String {
    val parts = ArrayList<String>()
    if (hint.names.isNotEmpty()) parts += "别名 ${hint.names.joinToString("/")}"
    if (hint.motionGroups.isNotEmpty()) parts += "动作组 ${hint.motionGroups.joinToString("/")}"
    if (hint.paramSig.isNotEmpty()) {
        parts += "参数指纹 ${hint.paramSig.take(18)}" + (if (hint.paramSig.length > 18) "…" else "")
    }
    if (hint.textureCount > 0) parts += "贴图 ${hint.textureCount} 张"
    if (hint.preferredModelId.isNotEmpty()) parts += "推荐模型 ${hint.preferredModelId}"
    return parts.joinToString(" · ")
}

private fun confidenceLabel(confidence: String): String = when (confidence) {
    "high" -> "高置信"
    "medium" -> "中置信"
    "low" -> "低置信"
    else -> confidence
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
