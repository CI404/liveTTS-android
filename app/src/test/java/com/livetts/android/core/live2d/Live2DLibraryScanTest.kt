package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.createModel
import com.livetts.android.core.live2d.Live2DTestFixtures.model3Json
import com.livetts.android.core.live2d.Live2DTestFixtures.tempDir
import com.livetts.android.core.live2d.Live2DTestFixtures.write
import com.livetts.android.core.live2d.Live2DTestFixtures.writeBytes
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

class Live2DLibraryScanTest {

    private fun sha1(text: String): String =
        MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }

    @Test
    fun scanMissingOrFileRootIsEmpty() {
        val base = tempDir("scan-missing")
        assertEquals(Live2DLibrary.ScanResult(), Live2DLibrary.scan(File(base, "nope")))
        val file = File(base, "a.txt").apply { writeText("x") }
        assertEquals(Live2DLibrary.ScanResult(), Live2DLibrary.scan(file))
    }

    @Test
    fun scanFindsMultipleModelsSortedAndIgnoresRootFiles() {
        val root = tempDir("scan-multi")
        createModel(root, "zeta")
        createModel(root, "alpha")
        createModel(root, "mid")
        write(File(root, "notes.txt"), "ignore me")
        write(File(root, "models.json.bak"), "{}")
        val res = Live2DLibrary.scan(root)
        assertEquals(listOf("alpha", "mid", "zeta"), res.models.map { it.modelId })
        assertTrue(res.skipped.isEmpty())
    }

    @Test
    fun scanReadsMetadataMotionsTexturesMocForCardAndSize() {
        val root = tempDir("scan-meta")
        val dir = File(root, "hk416").apply { mkdirs() }
        val model3 = model3Json(
            name = "HK416",
            moc = "hk416.moc3",
            textures = listOf("textures/t0.png", "textures/t1.png"),
            motionGroups = listOf("TapHead", "Idle", "TapBody"),
        )
        write(File(dir, "z.model3.json"), model3Json(name = "Zzz"))
        write(File(dir, "a.model3.json"), model3)
        writeBytes(File(dir, "hk416.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 5))
        write(File(dir, "forCard.txt"), "\uFEFF cardA \r\nsecond line")
        write(File(dir, "textures/t0.png"), "12345")
        val res = Live2DLibrary.scan(root)
        assertEquals(1, res.models.size)
        assertTrue(res.skipped.isEmpty())
        val m = res.models[0]
        assertEquals("hk416", m.modelId)
        assertEquals("HK416", m.name)
        assertEquals("a.model3.json", m.entry)
        assertEquals(2, m.textures)
        assertEquals(listOf("Idle", "TapBody", "TapHead"), m.motionGroups)
        assertEquals(5, m.mocVersion)
        assertEquals("cardA", m.forCard)
        assertEquals("live2d/hk416", m.dir)
        assertEquals("user", m.source)
        assertTrue(m.sizeBytes > 10)
    }

    @Test
    fun scanNameFallsBackToModelIdAndForCardEmptyIsNull() {
        val root = tempDir("scan-name")
        val dir = File(root, "m1").apply { mkdirs() }
        write(File(dir, "m1.model3.json"), model3Json(name = "  ", moc = null, motionGroups = emptyList(), textures = emptyList()))
        write(File(dir, "forCard.txt"), " \n  \n")
        val m = Live2DLibrary.scan(root).models.single()
        assertEquals("m1", m.name)
        assertNull(m.forCard)
        assertEquals(0, m.textures)
        assertTrue(m.motionGroups.isEmpty())
        assertEquals(0, m.mocVersion)
    }

    @Test
    fun scanMocVersionFromReferencedOrFirstMoc3AndBadHeadersAreZero() {
        val root = tempDir("scan-moc")
        // Moc 缺失 → 第一个排序的 .moc3（a.moc3 版本 3）
        val d1 = File(root, "m1").apply { mkdirs() }
        write(File(d1, "z.model3.json"), model3Json(name = "M1", moc = null, motionGroups = emptyList(), textures = emptyList()))
        writeBytes(File(d1, "b.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 5))
        writeBytes(File(d1, "a.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 3))
        // Moc 指向不存在的文件 → 回落扫描到的 .moc3
        val d2 = File(root, "m2").apply { mkdirs() }
        write(File(d2, "m2.model3.json"), model3Json(name = "", moc = "missing.moc3", motionGroups = emptyList(), textures = emptyList()))
        writeBytes(File(d2, "z.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 2))
        // Moc 指向坏头文件 → 0（不回落）
        val d3 = File(root, "m3").apply { mkdirs() }
        write(File(d3, "m3.model3.json"), model3Json(name = "M3", moc = "bad.moc3", motionGroups = emptyList(), textures = emptyList()))
        writeBytes(File(d3, "bad.moc3"), byteArrayOf(0x4E, 0x4F, 0x50, 0x45, 5))
        writeBytes(File(d3, "good.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 4))
        // 没有 moc 文件 → 0；过短 → 0
        val d4 = File(root, "m4").apply { mkdirs() }
        write(File(d4, "m4.model3.json"), model3Json(name = "M4", moc = "missing.moc3", motionGroups = emptyList(), textures = emptyList()))
        val d5 = File(root, "m5").apply { mkdirs() }
        write(File(d5, "m5.model3.json"), model3Json(name = "M5", moc = null, motionGroups = emptyList(), textures = emptyList()))
        writeBytes(File(d5, "short.moc3"), byteArrayOf(0x4D, 0x4F, 0x43))
        val byId = Live2DLibrary.scan(root).models.associateBy { it.modelId }
        assertEquals(3, byId["m1"]!!.mocVersion)
        assertEquals(2, byId["m2"]!!.mocVersion)
        assertEquals("m2", byId["m2"]!!.name)
        assertEquals(0, byId["m3"]!!.mocVersion)
        assertEquals(0, byId["m4"]!!.mocVersion)
        assertEquals(0, byId["m5"]!!.mocVersion)
    }

    @Test
    fun scanComputesParamSignatureFromModel3AndCdi3() {
        val root = tempDir("scan-params")
        val dir = File(root, "m1").apply { mkdirs() }
        val model3 = model3Json(
            name = "M1",
            parameters = listOf("ParamB", """{"Id":"ParamA"}""", "ParamB", "  "),
        )
        write(File(dir, "m1.model3.json"), model3)
        write(File(dir, "params.cdi3.json"), """{"Parameters":[{"Id":"ParamA"},{"Id":"ParamC"},{"Id":"ParamD"},{"Nope":1}]}""")
        write(File(dir, "b.cdi3.json"), """{"Parameters":[{"Id":"ParamE"},{"Id":"ParamB"}]}""")
        write(File(dir, "broken.cdi3.json"), "{oops")
        val expected = listOf("ParamA", "ParamB", "ParamC", "ParamD", "ParamE")
        val m = Live2DLibrary.scan(root).models.single()
        assertEquals(expected, m.params)
        assertEquals("sha1:" + sha1(expected.joinToString(",")), m.paramSig)
        assertEquals(Live2DLibrary.paramSigOf(expected), m.paramSig)
        assertEquals("sha1:" + sha1("A,B"), Live2DLibrary.paramSigOf(listOf(" B ", "A", "B", "")))
        assertNull(Live2DLibrary.paramSigOf(emptyList()))
        assertNull(Live2DLibrary.paramSigOf(listOf("", " ")))
    }

    @Test
    fun scanWithoutAnyParamsHasNullSignature() {
        val root = tempDir("scan-noparams")
        createModel(root, "m1", model3Json(name = "M1", motionGroups = emptyList(), textures = emptyList()))
        val m = Live2DLibrary.scan(root).models.single()
        assertTrue(m.params.isEmpty())
        assertNull(m.paramSig)
    }

    @Test
    fun scanPrefersExistingModelsManifestValuesWithMotionFallback() {
        val root = tempDir("scan-existing")
        val d1 = File(root, "m1").apply { mkdirs() }
        write(File(d1, "m1.model3.json"), model3Json(name = "M1", textures = listOf("a.png"), motionGroups = listOf("NewGroup")))
        writeBytes(File(d1, "model.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 4))
        write(File(d1, "a.cdi3.json"), """{"Parameters":[{"Id":"P3"}]}""")
        val d2 = File(root, "m2").apply { mkdirs() }
        write(File(d2, "m2.model3.json"), model3Json(name = null, textures = listOf("a.png", "b.png"), motionGroups = emptyList()))
        writeBytes(File(d2, "model.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 2))
        val manifest = JSONObject().put("version", 1).put(
            "models",
            JSONArray()
                .put(
                    JSONObject().put("modelId", "m1").put("name", "Packager Name")
                        .put("params", JSONArray(listOf("P1", "P2")))
                        .put("paramSig", "sha1:preset")
                        .put("motionGroups", JSONArray(listOf("OldGroup")))
                        .put("textures", 9).put("mocVersion", 7).put("source", "packager"),
                )
                .put(
                    JSONObject().put("modelId", "m2").put("motionGroups", JSONArray(listOf("Legacy")))
                        .put("name", " ").put("textures", -3),
                )
                .put(JSONObject().put("modelId", "ghost").put("name", "Ghost")),
        )
        write(File(root, "models.json"), manifest.toString())
        val byId = Live2DLibrary.scan(root).models.associateBy { it.modelId }
        assertEquals(setOf("m1", "m2"), byId.keys)
        val m1 = byId["m1"]!!
        assertEquals("Packager Name", m1.name)
        assertEquals(listOf("P1", "P2"), m1.params)
        assertEquals("sha1:preset", m1.paramSig)
        assertEquals(listOf("NewGroup"), m1.motionGroups) // 动作组以本次扫描为准
        assertEquals(9, m1.textures)
        assertEquals(7, m1.mocVersion)
        assertEquals("packager", m1.source)
        val m2 = byId["m2"]!!
        assertEquals("m2", m2.name) // 清单 name 为空白 → 回退 model3 / modelId
        assertEquals(listOf("Legacy"), m2.motionGroups) // 扫不到动作组时回退已有值
        assertEquals(2, m2.textures) // 清单 textures 非法 → 用扫描值
        assertEquals(2, m2.mocVersion)
        assertEquals("user", m2.source)
    }

    @Test
    fun scanBadDirsAreSkippedWithReasonsAndLogged() {
        val root = tempDir("scan-bad")
        createModel(root, "badjson", model3 = "{not json")
        createModel(root, "norefs", model3 = "{}")
        createModel(root, "noentry", model3 = null, mocBytes = null, extra = mapOf("readme.txt" to "hi"))
        File(root, "empty").mkdirs()
        createModel(root, "bad name!")
        createModel(root, "a".repeat(65))
        createModel(root, ".tmp-hidden")
        val nested = File(root, "nested/inner").apply { mkdirs() }
        write(File(nested, "x.model3.json"), model3Json(name = "X"))
        createModel(root, "good", model3 = model3Json(name = "Good"))

        val logs = ArrayList<String>()
        val res = Live2DLibrary.scan(root) { logs += it }
        assertEquals(listOf("good"), res.models.map { it.modelId })
        val reasons = res.skipped.associate { it.dirName to it.reason }
        assertEquals(
            setOf("badjson", "norefs", "noentry", "empty", "bad name!", "a".repeat(65), "nested"),
            reasons.keys,
        )
        assertTrue(reasons["badjson"]!!.contains("解析失败"))
        assertTrue(reasons["norefs"]!!.contains("FileReferences"))
        assertTrue(reasons["noentry"]!!.contains("没有 *.model3.json"))
        assertTrue(reasons["empty"]!!.contains("空目录"))
        assertTrue(reasons["bad name!"]!!.contains("目录名不合法"))
        assertTrue(reasons["a".repeat(65)]!!.contains("目录名不合法"))
        assertTrue(reasons["nested"]!!.contains("没有 *.model3.json"))
        assertEquals(7, res.skipped.size)
        val joined = logs.joinToString("\n")
        for (name in reasons.keys) assertTrue("log should mention $name:\n$joined", joined.contains(name))
        assertTrue(joined.contains("models.json") .not()) // 没有 models.json 时不应产生清单错误日志
    }

    @Test
    fun scanCorruptOrIncompleteModelsJsonFallsBackAndLogs() {
        val root = tempDir("scan-badmanifest")
        createModel(root, "m1", model3Json(name = "X"))
        write(File(root, "models.json"), "{broken")
        val logs1 = ArrayList<String>()
        val res1 = Live2DLibrary.scan(root) { logs1 += it }
        assertEquals("X", res1.models.single().name)
        assertTrue(logs1.joinToString("\n").contains("models.json 解析失败"))

        write(File(root, "models.json"), "{}")
        val logs2 = ArrayList<String>()
        val res2 = Live2DLibrary.scan(root) { logs2 += it }
        assertEquals("X", res2.models.single().name)
        assertTrue(logs2.joinToString("\n").contains("缺少 models 数组"))

        write(File(root, "models.json"), "")
        val logs3 = ArrayList<String>()
        Live2DLibrary.scan(root) { logs3 += it }
        assertTrue(logs3.joinToString("\n").contains("models.json 为空"))

        write(File(root, "models.json"), """{"models":"not-array"}""")
        val logs4 = ArrayList<String>()
        Live2DLibrary.scan(root) { logs4 += it }
        assertTrue(logs4.joinToString("\n").contains("缺少 models 数组"))
    }

    @Test
    fun writeModelsManifestWritesSchemaAndRoundTrips() {
        val root = tempDir("scan-write")
        val dir = File(root, "m1").apply { mkdirs() }
        write(File(dir, "m1.model3.json"), model3Json(name = "M1", textures = listOf("a.png", "b.png"), motionGroups = listOf("Idle", "TapHead")))
        writeBytes(File(dir, "model.moc3"), byteArrayOf(0x4D, 0x4F, 0x43, 0x33, 4))
        write(File(dir, "a.cdi3.json"), """{"Parameters":[{"Id":"P2"},{"Id":"P1"}]}""")
        write(File(dir, "forCard.txt"), "cardA")
        val first = Live2DLibrary.scan(root).models.single()
        val logs = ArrayList<String>()
        assertTrue(Live2DLibrary.writeModelsManifest(root, listOf(first)) { logs += it })

        val file = JSONObject(File(root, "models.json").readText())
        assertEquals(1, file.getInt("version"))
        assertTrue(file.getString("updated").isNotBlank())
        val arr = file.getJSONArray("models")
        assertEquals(1, arr.length())
        val e = arr.getJSONObject(0)
        assertEquals("m1", e.getString("modelId"))
        assertEquals("M1", e.getString("name"))
        assertEquals("live2d/m1", e.getString("dir"))
        assertEquals("m1.model3.json", e.getString("entry"))
        assertEquals(listOf("P1", "P2"), e.getJSONArray("params").let { a -> (0 until a.length()).map { a.getString(it) } })
        assertEquals(listOf("Idle", "TapHead"), e.getJSONArray("motionGroups").let { a -> (0 until a.length()).map { a.getString(it) } })
        assertEquals(first.paramSig, e.getString("paramSig"))
        assertEquals(2, e.getInt("textures"))
        assertEquals(4, e.getInt("mocVersion"))
        assertEquals("user", e.getString("source"))
        assertFalse(e.has("forCard"))
        assertFalse(e.has("sizeBytes"))

        // 写后重扫：字段稳定（forCard 来自模型目录，不写清单）
        val second = Live2DLibrary.scan(root).models.single()
        assertEquals(first, second)

        // 手改清单里的保留字段：name/params/paramSig/textures/mocVersion/source 优先；动作组仍以扫描为准
        e.put("name", "Edited").put("params", JSONArray(listOf("P9"))).put("paramSig", "sha1:edited")
            .put("textures", 12).put("mocVersion", 9).put("source", "packager")
            .put("motionGroups", JSONArray(listOf("Legacy")))
        write(File(root, "models.json"), file.toString())
        val third = Live2DLibrary.scan(root).models.single()
        assertEquals("Edited", third.name)
        assertEquals(listOf("P9"), third.params)
        assertEquals("sha1:edited", third.paramSig)
        assertEquals(12, third.textures)
        assertEquals(9, third.mocVersion)
        assertEquals("packager", third.source)
        assertEquals(listOf("Idle", "TapHead"), third.motionGroups)
        assertEquals("cardA", third.forCard)
        assertTrue(Live2DLibrary.writeModelsManifest(root, listOf(third)))
        assertEquals(third, Live2DLibrary.scan(root).models.single())
    }

    @Test
    fun writeModelsManifestFailsCleanlyWithoutTouchingOtherFiles() {
        val base = tempDir("scan-write-fail")
        val logs = ArrayList<String>()
        assertFalse(Live2DLibrary.writeModelsManifest(File(base, "missing"), emptyList()) { logs += it })
        assertTrue(logs.joinToString("\n").contains("写入失败"))

        val root = tempDir("scan-write-fail2")
        File(root, "models.json").mkdirs() // 目标被目录占住
        createModel(root, "m1")
        val m = Live2DLibrary.scan(root).models.single()
        val logs2 = ArrayList<String>()
        assertFalse(Live2DLibrary.writeModelsManifest(root, listOf(m)) { logs2 += it })
        assertTrue(logs2.joinToString("\n").contains("写入失败"))
        assertTrue(File(root, "models.json").isDirectory)
        assertTrue(
            "失败后不应残留临时文件：" + root.list()!!.toList(),
            root.listFiles()!!.none { it.name.startsWith(".models.json.tmp") },
        )
        // 扫描本身不依赖 models.json 可写
        assertEquals(listOf("m1"), Live2DLibrary.scan(root).models.map { it.modelId })
    }

    @Test
    fun paramSigIsStableForKnownVector() {
        // 固定向量：参数 ["ParamAngleX","ParamMouthOpenY"] 排序后逗号拼接的 SHA-1
        val expected = "sha1:" + sha1("ParamAngleX,ParamMouthOpenY")
        assertEquals(expected, Live2DLibrary.paramSigOf(listOf("ParamMouthOpenY", "ParamAngleX")))
        assertNotNull(expected)
        assertEquals(40 + "sha1:".length, expected.length)
    }
}
