package com.livetts.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream

/**
 * DS-13 纯 JVM 回归：法律文本资源存在性 / Android 化事实 / Markdown 分块与元信息解析。
 *
 * 直接读仓库里的 `app/src/main/assets/legal/` 下的 privacy.md / user-agreement.md（与 APK 内 assets 同一份文件），
 * 不依赖 Android AssetManager。
 */
class LegalTextTest {

    private fun assetDir(): File {
        val cwd = File("").absoluteFile
        val candidates = listOf(
            File(cwd, "src/main/assets/legal"),
            File(cwd, "app/src/main/assets/legal"),
        )
        candidates.firstOrNull { it.isDirectory }?.let { return it }
        var dir: File? = cwd
        while (dir != null) {
            val a = File(dir, "app/src/main/assets/legal")
            if (a.isDirectory) return a
            val b = File(dir, "src/main/assets/legal")
            if (b.isDirectory) return b
            dir = dir.parentFile
        }
        error("assets/legal not found from ${cwd.absolutePath}")
    }

    private fun load(doc: LegalDoc): String? = LegalText.loadText(doc) { rel ->
        // rel = "legal/privacy.md"；assetDir() = .../assets/legal
        val f = File(assetDir().parentFile, rel)
        if (f.isFile) FileInputStream(f) else null
    }

    @Test fun bothDocsExistAndLoad() {
        for (doc in LegalDoc.values()) {
            val raw = load(doc)
            assertNotNull("assets/legal/${doc.asset} 应存在且可读", raw)
            assertTrue("${doc.asset} 不应为空", raw!!.trim().length > 500)
            assertTrue("${doc.asset} 标题应包含 ${doc.title}", raw.contains(doc.title))
            assertTrue("${doc.asset} 应包含 LiveTTS", raw.contains("LiveTTS"))
            val meta = LegalText.meta(raw)
            assertTrue("${doc.asset} 应解析出文档版本：${meta.docVersion}", meta.docVersion.contains("v2.1"))
            assertEquals("2026-12-25", meta.effectiveDate)
            assertEquals("2027-01-01", meta.updatedDate)
            val blocks = LegalText.parse(raw)
            assertTrue("${doc.asset} 应解析出多个小节", blocks.size >= 5)
            assertTrue("首块标题应是文档标题：${blocks.first().title}", blocks.first().title.contains(doc.title))
            assertTrue("${doc.asset} 应包含联系/联系方式小节", blocks.any { it.title.contains("联系") })
        }
    }

    @Test fun docsAreAndroidisedNotHarmonyVerbatim() {
        val privacy = load(LegalDoc.PRIVACY)!!
        val agreement = load(LegalDoc.AGREEMENT)!!

        // Android 事实
        assertTrue(privacy.contains("com.livetts.android"))
        assertTrue(agreement.contains("com.livetts.android"))
        assertTrue(privacy.contains("android.permission.INTERNET"))
        assertTrue(privacy.contains("android.permission.RECORD_AUDIO"))
        assertTrue(privacy.contains("android.permission.POST_NOTIFICATIONS"))
        assertTrue(privacy.contains("Android Keystore"))
        assertTrue(privacy.contains("设置 → 隐私与协议"))
        assertTrue(privacy.contains("设置 → 模式设置"))
        assertTrue(privacy.contains("撤回同意"))
        assertTrue(agreement.contains("liveTTS-android/issues"))

        // 不能残留鸿蒙专属事实（包名 / 权限 / 加密库 / 资源路径 / 入口）
        for (raw in listOf(privacy, agreement)) {
            assertFalse("不应出现鸿蒙包名 com.livetts.app", raw.contains("com.livetts.app"))
            assertFalse("不应出现 ohos.permission", raw.contains("ohos.permission"))
            assertFalse("不应出现 HUKS", raw.contains("HUKS"))
            assertFalse("不应出现 rawfile/", raw.contains("rawfile/"))
            assertFalse("不应出现鸿蒙仓库 Issues 链接", raw.contains("liveTTS-harmony/issues"))
            assertFalse("不应出现「推理方式」旧入口名", raw.contains("推理方式"))
        }
        // 鸿蒙版声称「不附带任何内置角色」；Android 内置示例角色 HK416，必须如实描述
        assertTrue(agreement.contains("HK416"))
        assertTrue(privacy.contains("HK416"))
    }

    @Test fun privacyClaimsImplementedAiLabels() {
        // RC04 DS-18 已实现：界面常驻「AI 生成」标识、气泡内「AI 生成」标注、首次朗读语音提示（可关）。
        // 法律文本据此同步声明（此前 DS-13 因未实现而断言不含，现按实际实现更新）。
        val privacy = load(LegalDoc.PRIVACY)!!
        val agreement = load(LegalDoc.AGREEMENT)!!
        assertTrue(privacy.contains("首次朗读前"))
        assertTrue(privacy.contains("界面底部持续显示"))
        assertTrue(privacy.contains("对话气泡内也标注"))
        assertTrue(privacy.contains("可在设置中关闭"))
        assertTrue(agreement.contains("首次朗读前"))
        assertTrue(agreement.contains("界面底部持续显示"))
        assertTrue(privacy.contains("AI 生成合成内容"))
        assertTrue(agreement.contains("AI 生成合成内容"))
    }

    @Test fun parseSplitsSectionsAndDropsMarkdownMarkers() {
        val md = listOf(
            "# 标题",
            "> 文档版本：v1.0　生效日期：2026-01-02　最近更新：2026-03-04",
            "",
            "## 一、小节",
            "**加粗**与`代码`保留文字",
            "| a | b |",
            "|---|---|",
            "| 甲 | 乙 |",
            "- 列表项",
            "---",
            "### 子节",
            "最后一段",
        ).joinToString("\n")

        val blocks = LegalText.parse(md)
        assertEquals(listOf("标题", "一、小节", "子节"), blocks.map { it.title })
        assertTrue(blocks[0].body.contains("文档版本：v1.0"))
        val body = blocks[1].body
        assertTrue("粗体/反引号只去符号不丢字", body.contains("加粗与代码保留文字"))
        assertTrue("表格行压成 a · b", body.contains("a · b"))
        assertTrue("表格行压成 甲 · 乙", body.contains("甲 · 乙"))
        assertTrue("列表加 · 前缀", body.contains("· 列表项"))
        assertFalse("分割线丢弃", body.contains("---"))
        assertFalse("表格竖线丢弃", body.contains("|"))
        assertFalse("粗体记号丢弃", body.contains("**"))
        assertFalse("反引号丢弃", body.contains("`"))
        assertEquals("最后一段", blocks[2].body)

        val meta = LegalText.meta(md)
        assertEquals("v1.0", meta.docVersion)
        assertEquals("2026-01-02", meta.effectiveDate)
        assertEquals("2026-03-04", meta.updatedDate)
    }

    @Test fun parseRealPrivacyKeepsKeySectionsAndText() {
        val raw = load(LegalDoc.PRIVACY)!!
        val blocks = LegalText.parse(raw)
        val titles = blocks.map { it.title }
        assertTrue(titles.any { it.contains("一句话说明") })
        assertTrue(titles.any { it.contains("权限清单与用途") })
        assertTrue(titles.any { it.contains("你的权利") })
        assertTrue(titles.any { it.contains("联系我们") })
        val all = blocks.joinToString("\n") { it.title + "\n" + it.body }
        assertTrue(all.contains("Android Keystore"))
        assertTrue(all.contains("com.livetts.android"))
        assertTrue(all.contains("android.permission.INTERNET"))
        assertTrue("不应丢字（关键句仍在）", all.contains("我们会在 15 个工作日内答复你的隐私相关问题"))
        assertFalse("Markdown 记号已清理", all.contains("**"))
        assertFalse("Markdown 反引号已清理", all.contains("`"))
        // 表格行被压成一行（单元格之间用 · 连接）
        assertTrue(all.contains(" · "))
    }

    @Test fun parseRealAgreementKeepsKeySections() {
        val raw = load(LegalDoc.AGREEMENT)!!
        val blocks = LegalText.parse(raw)
        val titles = blocks.map { it.title }
        assertTrue(titles.any { it.contains("协议范围") })
        assertTrue(titles.any { it.contains("关于 AI 生成内容") })
        assertTrue(titles.any { it.contains("法律适用与争议解决") })
        val all = blocks.joinToString("\n") { it.title + "\n" + it.body }
        assertTrue(all.contains("HK416"))
        assertTrue(all.contains("com.livetts.android"))
    }

    @Test fun fromKeyMapsKnownDocsAndRejectsUnknown() {
        assertEquals(LegalDoc.PRIVACY, LegalDoc.fromKey("privacy"))
        assertEquals(LegalDoc.AGREEMENT, LegalDoc.fromKey("agreement"))
        assertEquals(LegalDoc.PRIVACY, LegalDoc.fromKey("PRIVACY"))
        assertEquals(LegalDoc.AGREEMENT, LegalDoc.fromKey(" Agreement "))
        assertNull(LegalDoc.fromKey(""))
        assertNull(LegalDoc.fromKey(null))
        assertNull(LegalDoc.fromKey("terms"))
        assertEquals("privacy.md", LegalDoc.PRIVACY.asset)
        assertEquals("user-agreement.md", LegalDoc.AGREEMENT.asset)
    }

    @Test fun loadFailureReturnsNullInsteadOfThrowing() {
        assertNull(LegalText.loadText(LegalDoc.PRIVACY) { null })
        assertNull(LegalText.loadText(LegalDoc.PRIVACY) { throw RuntimeException("asset missing") })
        // FakeContext 的 getAssets() 抛 UnsupportedOperationException：load 必须安全返回 null
        val tmp = File(System.getProperty("java.io.tmpdir"), "livetts-legal-" + System.nanoTime())
        tmp.mkdirs()
        assertNull(LegalText.load(FakeContext(tmp), LegalDoc.PRIVACY))
    }

    @Test fun metaLineFormatsVersionAndDates() {
        val meta = LegalMeta(docVersion = "v2.1（Android 适配版）", effectiveDate = "2026-12-25", updatedDate = "2027-01-01")
        val line = LegalText.metaLine(LegalDoc.PRIVACY, meta)
        assertTrue(line.contains("《隐私政策》"))
        assertTrue(line.contains("v2.1（Android 适配版）"))
        assertTrue(line.contains("2026-12-25"))
        assertTrue(line.contains("2027-01-01"))
        val empty = LegalText.metaLine(LegalDoc.AGREEMENT, LegalMeta())
        assertTrue(empty.contains("《用户协议》"))
        assertTrue(empty.contains("—"))
    }
}
