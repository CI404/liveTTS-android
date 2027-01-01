package com.livetts.android

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.OpenDocument
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import com.livetts.android.core.*
import java.io.File
import kotlinx.coroutines.*
import top.yukonga.miuix.kmp.basic.*
import top.yukonga.miuix.kmp.theme.MiuixTheme

@Composable
internal fun ModelImport(refresh: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("选择手机里的 .gguf 文件，导入后自动尝试加载。") }
    val picker = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        if (uri != null && !busy) scope.launch {
            busy = true
            status = "正在读取文件…"
            try {
                val file = withContext(Dispatchers.IO) {
                    val resolver = context.contentResolver
                    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: "model.gguf"
                    val job = currentCoroutineContext()
                    resolver.openInputStream(uri)?.use { source ->
                        LocalImports.model(File(context.filesDir, "models"), name, source) { bytes ->
                            job.ensureActive()
                            scope.launch { status = "已复制 ${bytes shr 20} MB" }
                        }
                    } ?: error("无法打开所选文件")
                }
                refresh()
                status = if (LlmSession.switchModel(context, file.absolutePath)) "已导入 ${file.name}"
                    else "已保存，空闲后请点选模型加载"
            } catch (e: Exception) {
                status = "未能导入：${e.message}"
            } finally { busy = false }
        }
    }
    Card(insideMargin = PaddingValues(18.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(status, fontSize = 14.sp)
            Button(onClick = { if (!busy) runCatching { picker.launch(arrayOf("*/*")) }
                .onFailure { status = "无法打开文件选择器" } }, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColorsPrimary()) { Text(if (busy) "正在导入…" else "导入 GGUF 模型") }
        }
    }
}

@Composable
internal fun CardLibrary(cards: List<CardStore.Card>, importing: Boolean, status: String?,
    select: (CardStore.Card?) -> Unit, refresh: () -> Unit, pick: () -> Unit, scan: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MiuixTheme.colorScheme
    var pending by remember { mutableStateOf<CardStore.Card?>(null) }
    var binding by remember { mutableStateOf<CardStore.Card?>(null) }
    var message by remember { mutableStateOf("") }
    var working by remember { mutableStateOf(false) }
    val active = CardStore.activeId(ctx)
    val busy = working || importing
    fun update(action: () -> Unit) {
        if (busy) return
        working = true
        message = "正在处理…"
        scope.launch {
            message = try {
                withContext(Dispatchers.IO) { action() }
                refresh()
                "已更新角色库"
            } catch (e: Exception) { e.message ?: "操作失败" }
            working = false
        }
    }
    val zip = rememberLauncherForActivityResult(OpenDocument()) { uri ->
        val card = binding
        if (uri != null && card != null) update {
            ctx.contentResolver.openInputStream(uri)?.use { LocalImports.bind(card.dir, it) }
                ?: error("无法读取模型包")
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Button(onClick = { if (!busy) { message = ""; runCatching(pick).onFailure { message = "无法打开文件选择器" } } },
            modifier = Modifier.weight(1f), colors = ButtonDefaults.buttonColorsPrimary()) { Text("导入角色卡") }
        Button(onClick = { if (!busy) { message = ""; scan() } }, modifier = Modifier.weight(1f)) { Text("扫描导入") }
    }
    Text(message.ifBlank { status ?: "支持 .lcard v1–v3，支持 PMX、glTF、Spine 和独立 Live2D ZIP。兼容的双阶段语音优先使用卡内模型。" },
        color = colors.onSurfaceSecondary, fontSize = 14.sp)
    val entries = listOf<CardStore.Card?>(null) + cards
    val columns = if (androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 680) 2 else 1
    entries.chunked(columns).forEach { row ->
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            row.forEach { card ->
                val current = active == card?.id
                val bound = card?.live2dEntry?.startsWith(".bound/") == true
                val shape = RoundedCornerShape(20.dp)
                Column(Modifier.weight(1f).background(colors.surfaceVariant, shape)
                    .then(if (current) Modifier.border(1.dp, colors.primary, shape) else Modifier)
                    .padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(card?.name ?: "HK416", Modifier.weight(1f), fontSize = 19.sp, fontWeight = FontWeight.Bold)
                        if (current) Text("使用中", color = colors.primary, fontSize = 13.sp)
                        else TextButton(text = "切换", onClick = { if (!busy) { message = ""; select(card) } })
                    }
                    Text(when {
                        card == null -> "内置角色 · Live2D"
                        bound -> "已绑定 Live2D"
                        card.live2dEntry != null -> "卡内 Live2D"
                        card.avatarType != null -> card.avatarType.uppercase()
                        else -> "使用内置形象"
                    }, color = colors.onSurfaceVariantSummary, fontSize = 13.sp)
                    if (card?.voice != null) Text("卡内语音 · 不兼容时使用内置声音", fontSize = 12.sp, color = colors.onSurfaceSecondary)
                    if (card != null && !current) {
                        Row {
                            TextButton(text = if (bound) "解除绑定" else "绑定外观", onClick = {
                                if (!busy) {
                                    if (bound) update { check(File(card.dir, ".bound").deleteRecursively()) }
                                    else { binding = card; runCatching { zip.launch(arrayOf("*/*")) }
                                        .onFailure { message = "无法打开文件选择器" } }
                                }
                            })
                            Spacer(Modifier.weight(1f))
                            TextButton(text = "删除", onClick = { if (!busy) pending = card })
                        }
                    }
                    if (card != null && current) Text("切换到其他角色后可管理外观或删除", fontSize = 12.sp, color = colors.onSurfaceVariantSummary)
                }
            }
            if (row.size < columns) Spacer(Modifier.weight(1f))
        }
    }
    pending?.let { card ->
        Dialog(onDismissRequest = { pending = null }) {
            Card(insideMargin = PaddingValues(20.dp)) {
                Column(verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    Text("删除「${card.name}」及已绑定的外观？原始文件会保留。")
                    // 320dp / 大字号下两个按钮自动换行，不挤出弹窗。
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        TextButton(text = "取消", onClick = { pending = null })
                        TextButton(text = "确认删除", onClick = {
                            pending = null
                            update {
                                check(CardStore.activeId(ctx) != card.id)
                                check(card.dir.deleteRecursively()) { "删除未完成" }
                                Dialogue.remove(card.id)
                                com.livetts.android.core.Companion.clear(ctx,card.id)
                            }
                        })
                    }
                }
            }
        }
    }
}
