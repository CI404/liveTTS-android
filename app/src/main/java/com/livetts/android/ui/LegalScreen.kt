package com.livetts.android.ui

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livetts.android.core.compliance.LegalDocument
import com.livetts.android.core.compliance.LegalDocuments
import top.yukonga.miuix.kmp.basic.BasicComponent
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.SmallTopAppBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.basic.ArrowRight
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 法律/说明页面的四种形态。 */
enum class LegalDoc(val title: String) {
    ABOUT("关于与法律条款"),
    PRIVACY("隐私政策"),
    AGREEMENT("用户协议"),
    AI_NOTICE("AI 生成内容说明"),
}

/**
 * 「关于与法律条款」+ 三篇全文（隐私政策 / 用户协议 / AI 生成内容说明）。
 *
 * 同一个页面两种入口：
 *  - 设置页 → 关于页（version / AI 说明摘要 / 两篇协议与 AI 说明全文入口）；
 *  - 隐私闸门 → 直接进入指定全文（返回时回到闸门，闸门状态由宿主保留）。
 *
 * 全文以 [LegalDocuments] 为唯一来源（纯 Kotlin 常量，单测可断言版本 / 关键句），
 * 不依赖网络或 rawfile。
 */
@Composable
fun LegalScreen(
    initialDoc: LegalDoc = LegalDoc.ABOUT,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val colors = MiuixTheme.colorScheme
    var current by remember { mutableStateOf(initialDoc) }
    val versionLine = remember { appVersionLine(context) }

    // 从关于页点进全文时，返回先回关于页；直接从闸门进入全文时，返回直接回闸门。
    fun goBack() {
        if (initialDoc == LegalDoc.ABOUT && current != LegalDoc.ABOUT) {
            current = LegalDoc.ABOUT
        } else {
            onBack()
        }
    }
    BackHandler { goBack() }

    Scaffold(
        topBar = {
            SmallTopAppBar(
                title = current.title,
                navigationIcon = {
                    IconButton(onClick = { goBack() }) {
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
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 28.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            when (current) {
                LegalDoc.ABOUT -> AboutBody(
                    versionLine = versionLine,
                    onOpen = { current = it },
                )

                LegalDoc.PRIVACY -> DocumentBody(LegalDocuments.privacy)
                LegalDoc.AGREEMENT -> DocumentBody(LegalDocuments.agreement)
                LegalDoc.AI_NOTICE -> DocumentBody(LegalDocuments.aiNotice)
            }
        }
    }
}

@Composable
private fun AboutBody(
    versionLine: String,
    onOpen: (LegalDoc) -> Unit,
) {
    val colors = MiuixTheme.colorScheme
    Text(
        text = LegalDocuments.APP_NAME,
        fontSize = 24.sp,
        fontWeight = FontWeight.Medium,
        color = colors.onSurface,
        modifier = Modifier.padding(top = 6.dp),
    )
    Text(
        text = versionLine,
        fontSize = 12.sp,
        color = colors.onSurfaceVariantSummary,
    )

    SmallTitle("AI 生成内容说明")
    Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                text = LegalDocuments.aiNoticeSummary(),
                fontSize = 12.sp,
                lineHeight = 20.sp,
                color = colors.onSurfaceSecondary,
            )
        }
    }

    SmallTitle("协议与说明全文")
    Card {
        BasicComponent(
            title = "《隐私政策》",
            summary = "数据怎么处理、权限逐条说明（v${LegalDocuments.VERSION_NAME}）",
            onClick = { onOpen(LegalDoc.PRIVACY) },
            endActions = {
                Icon(
                    imageVector = MiuixIcons.Basic.ArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            },
        )
        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
        BasicComponent(
            title = "《用户协议》",
            summary = "服务内容、AI 内容、第三方联网服务与责任边界",
            onClick = { onOpen(LegalDoc.AGREEMENT) },
            endActions = {
                Icon(
                    imageVector = MiuixIcons.Basic.ArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            },
        )
        HorizontalDivider(modifier = Modifier.padding(start = 16.dp))
        BasicComponent(
            title = "《AI 生成内容说明》",
            summary = "哪些内容由 AI 生成、如何标识、局限与提醒",
            onClick = { onOpen(LegalDoc.AI_NOTICE) },
            endActions = {
                Icon(
                    imageVector = MiuixIcons.Basic.ArrowRight,
                    contentDescription = null,
                    modifier = Modifier.size(14.dp),
                )
            },
        )
    }

    Text(
        text = "运行数据保存在应用私有目录或你主动提供的位置，清除应用数据或卸载即删除；" +
            "本应用不内置任何角色卡、人格模型或角色外观素材，均由你自行导入。" +
            "可选联网能力（云端对话、联网工具）默认未启用，只有你在设置中主动配置并同意相应隐私说明后才会发送数据，" +
            "可随时切回本地模式。",
        fontSize = 11.sp,
        lineHeight = 18.sp,
        color = colors.onSurfaceVariantSummary,
        modifier = Modifier.padding(top = 6.dp, start = 4.dp, end = 4.dp),
    )
    Text(
        text = "包名 ${LegalDocuments.PACKAGE_NAME} · 开发者 ${LegalDocuments.DEVELOPER}",
        fontSize = 11.sp,
        color = colors.onSurfaceVariantSummary,
        modifier = Modifier.padding(start = 4.dp, end = 4.dp),
    )
}

@Composable
private fun DocumentBody(doc: LegalDocument) {
    val colors = MiuixTheme.colorScheme
    Text(
        text = "${doc.title} · ${doc.version} · 更新日期 ${doc.updated}",
        fontSize = 12.sp,
        color = colors.onSurfaceVariantSummary,
        modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
    )
    doc.sections.forEach { section ->
        Card(insideMargin = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (section.title.isNotEmpty()) {
                    Text(
                        text = section.title,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = colors.onSurface,
                    )
                }
                Text(
                    text = section.body,
                    fontSize = 13.sp,
                    lineHeight = 22.sp,
                    color = colors.onSurfaceSecondary,
                )
            }
        }
    }
    Text(
        text = "全文完。本页为应用内展示的完整文本，与隐私政策版本 ${LegalDocuments.VERSION_NAME} 对应。",
        fontSize = 11.sp,
        color = colors.onSurfaceVariantSummary,
        modifier = Modifier.padding(top = 4.dp, start = 4.dp),
    )
}

/** 应用版本号：直接读已安装 APK 的 packageInfo（与构建配置保持同一来源）。 */
private fun appVersionLine(context: Context): String = try {
    val info = context.packageManager.getPackageInfo(context.packageName, 0)
    "${LegalDocuments.APP_NAME} v${info.versionName ?: "—"}"
} catch (_: Throwable) {
    LegalDocuments.APP_NAME
}
