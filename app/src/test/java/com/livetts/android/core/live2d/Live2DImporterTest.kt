package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.model3Json
import com.livetts.android.core.live2d.Live2DTestFixtures.tempDir
import com.livetts.android.core.live2d.Live2DTestFixtures.write
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream

/** 内存里的 SAF 目录树 fake：路径以 `/` 分隔（相对用户所选文件夹根）。 */
private class FakeReader(
    override val treeName: String,
    files: Map<String, String>,
    private val reportSizeOverride: Long? = null,
    private val failOpen: Set<String> = emptySet(),
    private val failChildren: Set<String> = emptySet(),
) : ImportTreeReader {

    private class Node(val name: String, val isDir: Boolean, val bytes: ByteArray? = null) {
        val children = LinkedHashMap<String, Node>()
    }

    private val root = Node("", true)

    init {
        for ((path, text) in files) {
            val parts = path.split('/')
            var cur = root
            for ((i, part) in parts.withIndex()) {
                val leaf = i == parts.lastIndex
                cur = cur.children.getOrPut(part) { Node(part, !leaf, if (leaf) text.toByteArray(Charsets.UTF_8) else null) }
            }
        }
    }

    private fun findDir(relativeDir: String): Node? {
        var cur = root
        if (relativeDir.isEmpty()) return cur
        for (seg in relativeDir.split('/')) {
            cur = cur.children[seg]?.takeIf { it.isDir } ?: return null
        }
        return cur
    }

    private fun findFile(relativePath: String): Node? {
        var cur = root
        val parts = relativePath.split('/')
        for ((i, part) in parts.withIndex()) {
            val next = cur.children[part] ?: return null
            if (i == parts.lastIndex) return next.takeIf { !it.isDir }
            if (!next.isDir) return null
            cur = next
        }
        return null
    }

    override fun children(relativeDir: String): List<ImportChild> {
        if (relativeDir in failChildren) throw IOException("fake read failure: $relativeDir")
        val dir = findDir(relativeDir) ?: throw IOException("missing dir: $relativeDir")
        return dir.children.values.map { n ->
            ImportChild(
                name = n.name,
                isDirectory = n.isDir,
                size = if (n.isDir) 0L else (reportSizeOverride ?: (n.bytes?.size?.toLong() ?: 0L)),
            )
        }
    }

    override fun open(relativePath: String): InputStream? {
        if (relativePath in failOpen) return null
        val bytes = findFile(relativePath)?.bytes ?: return null
        return ByteArrayInputStream(bytes)
    }
}

class Live2DImporterTest {

    private fun rootModelFiles(prefix: String = "", modelName: String = "model.model3.json"): Map<String, String> = mapOf(
        "$prefix$modelName" to model3Json(name = "Imported"),
        "${prefix}model.moc3" to "MOC3\u0004binary-ish",
        "${prefix}textures/tex.png" to "PNGDATA",
        "${prefix}motions/idle.motion3.json" to "{\"Meta\":{}}",
        "${prefix}sub/deep/file.bin" to "deep",
    )

    @Test
    fun rootWithModel3ImportsWholeTreeAsOneModel() {
        val files = rootModelFiles()
        val reader = FakeReader("My Model", files)
        val plan = Live2DImporter.plan(reader)
        assertTrue(plan.errors.isEmpty())
        val p = plan.models.single()
        assertEquals("MyModel", p.modelId)
        assertEquals("", p.sourceDir)
        assertNull(p.error)
        assertEquals(5, p.files.size)
        assertEquals(files.values.sumOf { it.toByteArray(Charsets.UTF_8).size.toLong() }, p.totalBytes)
        assertTrue(p.files.any { it.relativePath == "sub/deep/file.bin" })

        val lib = tempDir("import-root")
        val progress = ArrayList<Triple<Int, Int, String>>()
        val outcome = Live2DImporter.import(reader, lib, nowMs = 1234L) { done, total, label ->
            progress += Triple(done, total, label)
        }
        assertTrue(outcome.failed.toString(), outcome.failed.isEmpty())
        assertTrue(outcome.errors.isEmpty())
        assertEquals(1, outcome.imported.size)
        val imported = outcome.imported.single()
        assertEquals("MyModel", imported.modelId)
        assertEquals(5, imported.files)
        assertEquals(p.totalBytes, imported.bytes)
        assertEquals(5, progress.last().first)
        assertEquals(5, progress.last().second)
        assertEquals("My Model", progress.last().third)
        // 模型开始时先报一次 (0,total)，之后每复制完一个文件 +1
        assertEquals(listOf(0, 1, 2, 3, 4, 5), progress.map { it.first })
        for ((path, text) in files) {
            val target = File(File(lib, "MyModel"), path)
            assertTrue("missing $path", target.isFile)
            assertEquals(text, target.readText())
        }
        assertTrue(lib.listFiles()!!.none { it.name.startsWith(".tmp-") })
        // 导入后的库能被扫描器识别
        val scanned = Live2DLibrary.scan(lib).models.single()
        assertEquals("MyModel", scanned.modelId)
        assertEquals("Imported", scanned.name)
        assertEquals("model.model3.json", scanned.entry)
        assertEquals(1, scanned.textures)
        assertEquals(listOf("Idle"), scanned.motionGroups)
        assertEquals(4, scanned.mocVersion)
    }

    @Test
    fun parentFolderWithSeveralModelsImportsEachChildModel() {
        val files = LinkedHashMap<String, String>()
        files.putAll(rootModelFiles(prefix = "A/", modelName = "a.model3.json"))
        files.putAll(rootModelFiles(prefix = "B/", modelName = "b.model3.json"))
        files["NoModel/readme.txt"] = "not a model"
        files["loose.txt"] = "root file, ignored because no root model3"
        val reader = FakeReader("Models", files)
        val plan = Live2DImporter.plan(reader)
        assertTrue(plan.errors.isEmpty())
        assertEquals(listOf("A", "B"), plan.models.map { it.modelId })
        assertEquals(listOf("A", "B"), plan.models.map { it.sourceDir })
        assertTrue(plan.models.all { it.files.size == 5 && it.error == null })

        val lib = tempDir("import-parent")
        val outcome = Live2DImporter.import(reader, lib, nowMs = 77L)
        assertTrue(outcome.failed.toString(), outcome.failed.isEmpty())
        assertEquals(listOf("A", "B"), outcome.imported.map { it.modelId })
        assertTrue(File(lib, "A/a.model3.json").isFile)
        assertTrue(File(lib, "B/sub/deep/file.bin").isFile)
        assertTrue(File(lib, "B/b.model3.json").isFile)
        assertFalse(File(lib, "NoModel").exists())
        assertFalse(File(lib, "Models").exists())
        assertEquals(setOf("A", "B"), Live2DLibrary.scan(lib).models.map { it.modelId }.toSet())
        assertTrue(lib.listFiles()!!.none { it.name.startsWith(".tmp-") })
    }

    @Test
    fun noModel3ReportsClearErrorAndCopiesNothing() {
        val reader = FakeReader("Stuff", mapOf("folder/readme.txt" to "hello", "other/pic.png" to "x"))
        val plan = Live2DImporter.plan(reader)
        assertTrue(plan.models.isEmpty())
        assertEquals(listOf("这个文件夹里没有 .model3.json 模型"), plan.errors)
        val lib = tempDir("import-none")
        val outcome = Live2DImporter.import(reader, lib, nowMs = 1L)
        assertTrue(outcome.imported.isEmpty())
        assertTrue(outcome.failed.isEmpty())
        assertTrue(outcome.errors.single().contains("这个文件夹里没有 .model3.json 模型"))
        assertEquals(0, lib.listFiles()?.size ?: 0)
    }

    @Test
    fun rootModel3WinsOverChildModelDirectories() {
        val files = LinkedHashMap<String, String>()
        files.putAll(rootModelFiles(modelName = "root.model3.json"))
        files["Sub/b.model3.json"] = model3Json(name = "B")
        val reader = FakeReader("RootPkg", files)
        val plan = Live2DImporter.plan(reader)
        val p = plan.models.single()
        assertEquals("RootPkg", p.modelId)
        assertEquals("", p.sourceDir)
        assertTrue(p.files.any { it.relativePath == "Sub/b.model3.json" })
    }

    @Test
    fun sanitizeModelIdRules() {
        assertEquals("hk416_full", Live2DImporter.sanitizeModelId("hk416_full"))
        assertEquals("MyModel", Live2DImporter.sanitizeModelId("My Model!"))
        assertEquals("ab-c_d.e", Live2DImporter.sanitizeModelId(" a b-c_d.e "))
        assertEquals("hidden", Live2DImporter.sanitizeModelId(".hidden"))
        assertEquals("model", Live2DImporter.sanitizeModelId("..model"))
        assertEquals("x", Live2DImporter.sanitizeModelId("./../x"))
        assertEquals("a".repeat(64), Live2DImporter.sanitizeModelId("a".repeat(80)))
        val empty = Live2DImporter.sanitizeModelId("!!!")
        assertTrue(empty.matches(Regex("^model_[0-9a-f]{8}$")))
        assertTrue(VirtualLive2D.isSafeModelId(empty))
        assertEquals(empty, Live2DImporter.sanitizeModelId("!!!")) // 稳定
        val chinese = Live2DImporter.sanitizeModelId("中文模型")
        assertTrue(chinese.matches(Regex("^model_[0-9a-f]{8}$")))
        assertTrue(Live2DImporter.sanitizeModelId("中文模型") != Live2DImporter.sanitizeModelId("另一个"))
        assertTrue(VirtualLive2D.isSafeModelId(Live2DImporter.sanitizeModelId("...")))
        assertTrue(VirtualLive2D.isSafeModelId(Live2DImporter.sanitizeModelId("模型 with space!")))
    }

    @Test
    fun unsafeNamesFailOnlyTheAffectedModel() {
        // 根目录含 model3 → 整个文件夹一个模型；子目录名 `..` 不安全 → 整个模型失败，不复制
        val unsafeFiles = LinkedHashMap(rootModelFiles())
        unsafeFiles["sub/../escape.txt"] = "evil"
        val reader = FakeReader("UnsafeRoot", unsafeFiles)
        val plan = Live2DImporter.plan(reader)
        val p = plan.models.single()
        assertNotNull(p.error)
        assertTrue(p.error!!.contains("不安全的文件名"))
        val lib = tempDir("import-unsafe")
        val outcome = Live2DImporter.import(reader, lib, nowMs = 1L)
        assertTrue(outcome.imported.isEmpty())
        assertTrue(outcome.failed.single().contains("不安全的文件名"))
        assertFalse(File(lib, "UnsafeRoot").exists())
        assertTrue(lib.listFiles()!!.isEmpty())

        // 模型目录里含反斜杠文件名 → 同样失败
        val backslashFiles = LinkedHashMap(rootModelFiles())
        backslashFiles["a\\..\\evil.txt"] = "evil"
        val plan2 = Live2DImporter.plan(FakeReader("Backslash", backslashFiles))
        assertTrue(plan2.models.single().error!!.contains("不安全的文件名"))
    }

    @Test
    fun limitsOnFilesBytesDepthAndModelCount() {
        val manyFiles = LinkedHashMap(rootModelFiles())
        manyFiles["extra.txt"] = "x"
        val countPlan = Live2DImporter.plan(FakeReader("Many", manyFiles), ImportLimits(maxFilesPerModel = 3))
        assertTrue(countPlan.models.single().error!!.contains("文件数超过上限"))

        val big = mapOf("a.model3.json" to "x", "big.bin" to "1234567890")
        val bytesPlan = Live2DImporter.plan(FakeReader("Big", big), ImportLimits(maxBytesPerModel = 5))
        assertTrue(bytesPlan.models.single().error!!.contains("大小超过上限"))

        val deep = LinkedHashMap(rootModelFiles())
        val deepPlan = Live2DImporter.plan(FakeReader("Deep", deep), ImportLimits(maxDepth = 1))
        assertTrue(deepPlan.models.single().error!!.contains("目录层级超过上限"))

        val files = LinkedHashMap<String, String>()
        files.putAll(rootModelFiles(prefix = "A/", modelName = "a.model3.json"))
        files.putAll(rootModelFiles(prefix = "B/", modelName = "b.model3.json"))
        val limitPlan = Live2DImporter.plan(FakeReader("P", files), ImportLimits(maxModels = 1))
        assertEquals(2, limitPlan.models.size)
        assertNull(limitPlan.models[0].error)
        assertTrue(limitPlan.models[1].error!!.contains("一次最多导入 1 个模型"))
        val lib = tempDir("import-maxmodels")
        val outcome = Live2DImporter.import(FakeReader("P", files), lib, nowMs = 9L, limits = ImportLimits(maxModels = 1))
        assertEquals(listOf("A"), outcome.imported.map { it.modelId })
        assertTrue(outcome.failed.single().contains("一次最多导入 1 个模型"))
        assertFalse(File(lib, "B").exists())
    }

    @Test
    fun duplicateSanitizedIdsFailTheLaterCandidate() {
        // 两个不同的子目录清洗后同名： "A B" 与 "AB" 都 → "AB"
        val dup = LinkedHashMap<String, String>()
        dup.putAll(rootModelFiles(prefix = "A B/", modelName = "a.model3.json"))
        dup.putAll(rootModelFiles(prefix = "AB/", modelName = "b.model3.json"))
        val plan = Live2DImporter.plan(FakeReader("Parent", dup))
        assertEquals(listOf("AB", "AB"), plan.models.map { it.modelId })
        assertNull(plan.models[0].error)
        assertTrue(plan.models[1].error!!.contains("模型目录名重复"))
        val lib = tempDir("import-dup")
        val outcome = Live2DImporter.import(FakeReader("Parent", dup), lib, nowMs = 5L)
        assertEquals(listOf("AB"), outcome.imported.map { it.modelId })
        assertEquals(1, outcome.failed.size)
        assertTrue(File(lib, "AB/a.model3.json").isFile)
        assertFalse(File(lib, "AB/b.model3.json").exists())
    }

    @Test
    fun existingTargetIsNotOverwrittenAndOtherModelsContinue() {
        val files = LinkedHashMap<String, String>()
        files.putAll(rootModelFiles(prefix = "A/", modelName = "a.model3.json"))
        files.putAll(rootModelFiles(prefix = "B/", modelName = "b.model3.json"))
        val lib = tempDir("import-existing")
        val oldDir = File(lib, "A").apply { mkdirs() }
        write(File(oldDir, "old.txt"), "keep me")
        val reader = FakeReader("P", files)
        val outcome = Live2DImporter.import(reader, lib, nowMs = 10L)
        assertEquals(listOf("B"), outcome.imported.map { it.modelId })
        assertEquals(1, outcome.failed.size)
        assertTrue(outcome.failed.single().contains("已存在，未覆盖"))
        assertEquals("keep me", File(lib, "A/old.txt").readText())
        assertFalse(File(lib, "A/a.model3.json").exists())
        assertTrue(File(lib, "B/b.model3.json").isFile)
        assertTrue(lib.listFiles()!!.none { it.name.startsWith(".tmp-") })
    }

    @Test
    fun nullOpenMidwayLeavesNoPartialModelOrTempDir() {
        val files = LinkedHashMap<String, String>()
        files.putAll(rootModelFiles(prefix = "Good/", modelName = "good.model3.json"))
        files.putAll(rootModelFiles(prefix = "Bad/", modelName = "bad.model3.json"))
        val reader = FakeReader("P", files, failOpen = setOf("Bad/textures/tex.png"))
        val lib = tempDir("import-null-open")
        val outcome = Live2DImporter.import(reader, lib, nowMs = 42L)
        assertEquals(listOf("Good"), outcome.imported.map { it.modelId })
        assertEquals(1, outcome.failed.size)
        assertTrue(outcome.failed.single().contains("Bad"))
        assertTrue(outcome.failed.single().contains("无法读取文件"))
        assertFalse(File(lib, "Bad").exists())
        assertTrue(File(lib, "Good/good.model3.json").isFile)
        assertTrue("不应残留临时目录：" + lib.list()!!.toList(), lib.listFiles()!!.none { it.name.startsWith(".tmp-") })
    }

    @Test
    fun actualBytesOverLimitAbortsCopyAndCleansTempDir() {
        val files = mapOf("A/a.model3.json" to "{}", "A/big.bin" to "12345678901234567890")
        // fake 上报每个文件仅 1 字节 → 计划通过；实际复制时按真实字节数触发上限
        val reader = FakeReader("P", files, reportSizeOverride = 1L)
        val limits = ImportLimits(maxBytesPerModel = 8)
        val plan = Live2DImporter.plan(reader, limits)
        assertNull(plan.models.single().error)
        val lib = tempDir("import-actual-limit")
        val outcome = Live2DImporter.import(reader, lib, nowMs = 3L, limits = limits)
        assertTrue(outcome.imported.isEmpty())
        assertTrue(outcome.failed.single().contains("实际大小超过上限"))
        assertFalse(File(lib, "A").exists())
        assertTrue(lib.listFiles()!!.none { it.name.startsWith(".tmp-") })
    }

    @Test
    fun readFailuresAreReportedNotThrown() {
        val missingRoot = FakeReader("X", mapOf("a.txt" to "a"), failChildren = setOf(""))
        val p0 = Live2DImporter.plan(missingRoot)
        assertTrue(p0.models.isEmpty())
        assertTrue(p0.errors.single().contains("无法读取所选文件夹"))
        val out0 = Live2DImporter.import(missingRoot, tempDir("import-unreadable"), nowMs = 1L)
        assertTrue(out0.imported.isEmpty())
        assertTrue(out0.errors.single().contains("无法读取所选文件夹"))

        val files = mapOf("A/a.model3.json" to "{}", "B/b.model3.json" to model3Json(name = "B"))
        val reader = FakeReader("P", files, failChildren = setOf("A"))
        val plan = Live2DImporter.plan(reader)
        assertTrue(plan.errors.any { it.contains("无法读取子目录 A") })
        assertEquals(listOf("B"), plan.models.map { it.modelId })
        assertNull(plan.models.single().error)
    }

    @Test
    fun fallbackModelIdFromUnsafeTreeNameImportsSuccessfully() {
        val files = mapOf<String, String>().toMutableMap().apply {
            putAll(rootModelFiles(modelName = "x.model3.json"))
        }
        val reader = FakeReader("!!!", files)
        val lib = tempDir("import-fallback")
        val outcome = Live2DImporter.import(reader, lib, nowMs = 7L)
        val expectedId = Live2DImporter.sanitizeModelId("!!!", "!!!")
        assertEquals(listOf(expectedId), outcome.imported.map { it.modelId })
        assertTrue(outcome.failed.isEmpty() && outcome.errors.isEmpty())
        assertTrue(File(lib, "$expectedId/x.model3.json").isFile)
        assertEquals(listOf(expectedId), Live2DLibrary.scan(lib).models.map { it.modelId })
    }

    @Test
    fun emptySelectedFolderReportsNoModel() {
        val reader = FakeReader("Empty", emptyMap())
        val plan = Live2DImporter.plan(reader)
        assertTrue(plan.models.isEmpty())
        assertTrue(plan.errors.single().contains("这个文件夹里没有 .model3.json 模型"))
        val out = Live2DImporter.import(reader, tempDir("import-empty"), nowMs = 1L)
        assertTrue(out.imported.isEmpty())
        assertTrue(out.errors.single().contains("这个文件夹里没有 .model3.json 模型"))
    }

    @Test
    fun importIntoUnwritableRootFailsCleanly() {
        val base = tempDir("import-badroot")
        val rootIsFile = File(base, "not-a-dir").apply { writeText("x") }
        val reader = FakeReader("M", rootModelFiles())
        val outcome = Live2DImporter.import(reader, rootIsFile, nowMs = 1L)
        assertTrue(outcome.imported.isEmpty())
        assertTrue(outcome.errors.any { it.contains("无法创建模型库目录") || it.contains("无法把临时目录") })
        assertEquals("x", rootIsFile.readText())
    }
}
