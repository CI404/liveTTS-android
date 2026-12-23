package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.binding
import com.livetts.android.core.live2d.Live2DTestFixtures.card
import com.livetts.android.core.live2d.Live2DTestFixtures.model
import com.livetts.android.core.live2d.Live2DTestFixtures.tempDir
import com.livetts.android.core.live2d.Live2DTestFixtures.write
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class Live2DBindingsTest {

    @Test
    fun readAppMissingFileIsEmpty() {
        val base = tempDir("bind-missing")
        assertEquals(BindingState(), Live2DBindings.readApp(base))
        assertEquals(BindingState(), Live2DBindings.readApp(File(base, "nope")))
    }

    @Test
    fun writeAppThenReadAppRoundTripsAndWritesSchema() {
        val base = tempDir("bind-roundtrip")
        val state = BindingState(
            bindings = linkedMapOf(
                "c1" to binding("m1", source = "user", confirmed = true, boundAt = "2026-01-01T00:00:00Z", basis = listOf("user"), confidence = "high"),
                "c2" to binding("m2", source = "auto", confirmed = false, boundAt = "t2", basis = listOf("name"), confidence = "medium"),
                "c3" to binding("m3", source = "packager", confirmed = false, boundAt = "", basis = listOf("bindings.json"), confidence = "high"),
            ),
            dismissed = linkedSetOf("c4", "c5"),
        )
        assertTrue(Live2DBindings.writeApp(base, state))
        val raw = JSONObject(Live2DBindings.appFile(base).readText())
        assertEquals(1, raw.getInt("version"))
        val c1 = raw.getJSONObject("bindings").getJSONObject("c1")
        assertEquals("m1", c1.getString("modelId"))
        assertEquals("m1", c1.getString("live2d"))
        assertEquals("user", c1.getString("source"))
        assertTrue(c1.getBoolean("confirmed"))
        assertEquals("2026-01-01T00:00:00Z", c1.getString("boundAt"))
        assertEquals("user", c1.getJSONArray("basis").getString(0))
        assertEquals("high", c1.getString("confidence"))
        assertEquals("false", raw.getJSONObject("bindings").getJSONObject("c2").get("confirmed").toString())
        assertEquals(listOf("c4", "c5"), raw.getJSONArray("dismissed").let { a -> (0 until a.length()).map { a.getString(it) } })
        assertEquals(state, Live2DBindings.readApp(base))
        // 无遗留临时文件
        assertTrue(base.listFiles()!!.none { it.name.contains(".tmp-") })
    }

    @Test
    fun readAppCorruptFileReturnsEmptyWithLog() {
        val base = tempDir("bind-corrupt")
        val logs = ArrayList<String>()
        write(Live2DBindings.appFile(base), "{broken")
        assertEquals(BindingState(), Live2DBindings.readApp(base) { logs += it })
        assertTrue(logs.joinToString("\n").contains("解析失败"))
        write(Live2DBindings.appFile(base), "")
        val logs2 = ArrayList<String>()
        assertEquals(BindingState(), Live2DBindings.readApp(base) { logs2 += it })
        assertTrue(logs2.joinToString("\n").contains("为空"))
        // 目标位置是目录 → 读失败按空
        val base2 = tempDir("bind-dir")
        Live2DBindings.appFile(base2).mkdirs()
        val logs3 = ArrayList<String>()
        assertEquals(BindingState(), Live2DBindings.readApp(base2) { logs3 += it })
        assertTrue(logs3.joinToString("\n").contains("读取失败"))
    }

    @Test
    fun readAppSkipsInvalidEntriesAndNormalizesFields() {
        val base = tempDir("bind-invalid")
        val json = """
            {"version":1,"bindings":{
              "c1":{"modelId":"../evil","source":"auto"},
              "c2":{"modelId":"ok"},
              "c3":"not-an-object",
              "":{"modelId":"ok2"},
              "c4":{"live2d":"alias_id","source":"user","confirmed":false},
              "c5":{"modelId":"m5","source":"weird","basis":["a","b"," a ",3,""],"confidence":"extreme"},
              "c6":{"modelId":"m6","confidence":"low","confirmed":true},
              "c7":{"modelId":"bad id"},
              "c8":{"modelId":"m8","source":"auto","confirmed":"yes"}
            },"dismissed":["d1",3,"d2",""]}
        """.trimIndent()
        write(Live2DBindings.appFile(base), json)
        val logs = ArrayList<String>()
        val state = Live2DBindings.readApp(base) { logs += it }
        assertEquals(setOf("c2", "c4", "c5", "c6", "c8"), state.bindings.keys)
        assertEquals(setOf("d1", "d2"), state.dismissed)
        val c2 = state.bindings["c2"]!!
        assertEquals("ok", c2.modelId)
        assertEquals("packager", c2.source)
        assertFalse(c2.confirmed)
        assertEquals(emptyList<String>(), c2.basis)
        assertNull(c2.confidence)
        val c4 = state.bindings["c4"]!!
        assertEquals("alias_id", c4.modelId)
        assertEquals("user", c4.source)
        assertTrue(c4.confirmed) // source=user 强制 confirmed
        val c5 = state.bindings["c5"]!!
        assertEquals("packager", c5.source) // 未知来源按未确认 packager
        assertFalse(c5.confirmed)
        assertEquals(listOf("a", "b"), c5.basis)
        assertNull(c5.confidence)
        val c6 = state.bindings["c6"]!!
        assertEquals("low", c6.confidence)
        assertTrue(c6.confirmed)
        val c8 = state.bindings["c8"]!!
        assertEquals("auto", c8.source)
        assertFalse(c8.confirmed) // 非布尔 confirmed 按 false
        val joined = logs.joinToString("\n")
        assertTrue(joined.contains("c1"))
        assertTrue(joined.contains("c3"))
        assertTrue(joined.contains("c7"))
    }

    @Test
    fun readAppReconcilesDismissedWithBindings() {
        val base = tempDir("bind-reconcile")
        write(
            Live2DBindings.appFile(base),
            """{"version":1,"bindings":{
                 "c1":{"modelId":"m1","source":"auto","confirmed":false},
                 "c2":{"modelId":"m2","source":"user","confirmed":true},
                 "c3":{"modelId":"m3","source":"packager","confirmed":false}
               },"dismissed":["c1","c2","c3","c4"]}""",
        )
        val state = Live2DBindings.readApp(base)
        assertFalse("dismissed 卡上的未确认绑定应清掉", state.bindings.containsKey("c1"))
        assertTrue("dismissed 卡上显式 user 绑定保留并清除 dismissed", state.bindings.containsKey("c2"))
        assertFalse(state.bindings.containsKey("c3"))
        assertEquals(setOf("c1", "c3", "c4"), state.dismissed)
    }

    @Test
    fun readPackagerParsesDefaultsAliasesAndSkipsInvalid() {
        val root = tempDir("bind-packager")
        val text = """
            {"version":1,"bindings":{
              "c1":{"modelId":"m1","confidence":"medium","basis":["paramSig"],"boundAt":"t","source":"packager"},
              "c2":{"live2d":"m2"},
              "c3":{"modelId":"m3","source":"user","confirmed":false,"confidence":"low"},
              "c4":{"modelId":"m4","source":"auto","confirmed":false},
              "c5":{"modelId":"../evil"},
              "c6":{"modelId":"m6","source":"packager","confirmed":true},
              "c7":{"modelId":"m7","confidence":"","basis":[]},
              "":{"modelId":"m8"},
              "c9":"bad"
            }}
        """.trimIndent()
        val file = File(root, "bindings.json")
        write(file, text)
        val logs = ArrayList<String>()
        val out = Live2DBindings.readPackager(root) { logs += it }
        assertEquals(setOf("c1", "c2", "c3", "c4", "c6", "c7"), out.keys)
        assertEquals("medium", out["c1"]!!.confidence)
        assertEquals(listOf("paramSig"), out["c1"]!!.basis)
        assertEquals("t", out["c1"]!!.boundAt)
        assertEquals("packager", out["c1"]!!.source)
        assertFalse(out["c1"]!!.confirmed)

        val c2 = out["c2"]!!
        assertEquals("m2", c2.modelId) // live2d 别名
        assertEquals("high", c2.confidence)
        assertEquals(listOf("bindings.json"), c2.basis)
        assertEquals("packager", c2.source)
        assertFalse(c2.confirmed)

        val c3 = out["c3"]!!
        assertEquals("user", c3.source)
        assertTrue(c3.confirmed) // source=user 视为已确认
        assertEquals("low", c3.confidence)

        assertEquals("packager", out["c4"]!!.source)
        assertFalse(out["c4"]!!.confirmed)
        assertTrue(out["c6"]!!.confirmed) // 原样保留 confirmed 标记（合并时再归一）
        assertEquals(emptyList<String>(), out["c7"]!!.basis) // 显式 [] 不被默认覆盖
        assertEquals("high", out["c7"]!!.confidence)
        assertTrue(logs.joinToString("\n").contains("c5"))
        // 只读：读取不改文件
        assertEquals(text, file.readText())
    }

    @Test
    fun readPackagerMissingOrCorruptReturnsEmptyWithLog() {
        val root = tempDir("bind-packager-bad")
        assertTrue(Live2DBindings.readPackager(root).isEmpty())
        write(File(root, "bindings.json"), "{broken")
        val logs = ArrayList<String>()
        assertTrue(Live2DBindings.readPackager(root) { logs += it }.isEmpty())
        assertTrue(logs.joinToString("\n").contains("解析失败"))
        write(File(root, "bindings.json"), """{"version":1}""")
        val logs2 = ArrayList<String>()
        assertTrue(Live2DBindings.readPackager(root) { logs2 += it }.isEmpty())
        assertTrue(logs2.joinToString("\n").contains("缺少 bindings"))
    }

    @Test
    fun mergeProtectsUserAndConfirmedAndNormalizesIncoming() {
        val existing = BindingState(
            bindings = linkedMapOf(
                "c1" to binding("m1", source = "user", confirmed = true, boundAt = "t1", basis = listOf("user"), confidence = "high"),
                "c2" to binding("m2", source = "packager", confirmed = true, boundAt = "t2"),
                "c3" to binding("m3", source = "auto", confirmed = false, boundAt = "t3", basis = listOf("name"), confidence = "medium"),
                "c4" to binding("m4", source = "packager", confirmed = false, boundAt = "t4", basis = listOf("bindings.json"), confidence = "high"),
            ),
        )
        val packager = mapOf(
            "c1" to binding("m9", source = "packager"),
            "c2" to binding("m9", source = "packager"),
            "c3" to binding("m3", source = "packager", basis = listOf("bindings.json"), confidence = "high"),
            "c4" to binding("m9", source = "user"),
        )
        val models = listOf("m1", "m2", "m3", "m4", "m9").map { model(it) }
        val r = Live2DBindings.mergeState(existing, packager, models, nowIso = "now")
        assertEquals(existing.bindings["c1"], r.state.bindings["c1"])
        assertEquals(existing.bindings["c2"], r.state.bindings["c2"])
        val c3 = r.state.bindings["c3"]!!
        assertEquals("m3", c3.modelId)
        assertEquals("packager", c3.source)
        assertFalse(c3.confirmed)
        assertEquals("now", c3.boundAt) // 外来 boundAt 为空 → 补 now
        assertEquals(listOf("bindings.json"), c3.basis)
        assertEquals("high", c3.confidence)
        val c4 = r.state.bindings["c4"]!!
        assertEquals("m9", c4.modelId)
        assertEquals("user", c4.source)
        assertTrue(c4.confirmed)
        assertEquals("now", c4.boundAt)
        assertEquals(2, r.mergedCount)
    }

    @Test
    fun mergeSkipsDismissedAndMissingModels() {
        val existing = BindingState(dismissed = setOf("c1"))
        val packager = mapOf(
            "c1" to binding("m1", source = "user"),
            "c2" to binding("m_missing", source = "packager"),
            "c3" to binding("m3", source = "packager", boundAt = "tb"),
            "c4" to binding("m3", source = "packager", confirmed = true),
        )
        val models = listOf(model("m1"), model("m3"))
        val r = Live2DBindings.mergeState(existing, packager, models, nowIso = "now")
        assertEquals(setOf("c3", "c4"), r.state.bindings.keys)
        assertEquals(setOf("c1"), r.state.dismissed)
        val c3 = r.state.bindings["c3"]!!
        assertEquals("tb", c3.boundAt)
        assertEquals("packager", c3.source)
        assertFalse(c3.confirmed)
        val c4 = r.state.bindings["c4"]!!
        assertEquals("packager", c4.source)
        assertFalse("外来 packager confirmed=true 归一为未确认", c4.confirmed)
        assertEquals(2, r.mergedCount)
    }

    @Test
    fun mergeDropsStaleUnconfirmedButKeepsProtectedBindings() {
        val existing = BindingState(
            bindings = mapOf(
                "c1" to binding("m_gone", source = "auto", confirmed = false),
                "c2" to binding("m_gone", source = "packager", confirmed = false),
                "c3" to binding("m_gone", source = "user", confirmed = true),
                "c4" to binding("m_gone", source = "packager", confirmed = true),
            ),
        )
        val r = Live2DBindings.mergeState(existing, emptyMap(), emptyList(), nowIso = "now")
        assertEquals(setOf("c3", "c4"), r.state.bindings.keys)
        assertEquals(0, r.mergedCount)
        assertEquals(existing.bindings["c3"], r.state.bindings["c3"])
        assertEquals(existing.bindings["c4"], r.state.bindings["c4"])
        assertTrue(r.state != existing)
    }

    @Test
    fun mergeIsIdempotent() {
        val existing = BindingState(bindings = mapOf("c3" to binding("m3", source = "auto", confirmed = false, boundAt = "t3")))
        val packager = mapOf("c3" to binding("m3", source = "packager", basis = listOf("bindings.json"), confidence = "high"))
        val models = listOf(model("m3"))
        val first = Live2DBindings.mergeState(existing, packager, models, nowIso = "now")
        assertEquals(1, first.mergedCount)
        val second = Live2DBindings.mergeState(first.state, packager, models, nowIso = "later")
        assertEquals(0, second.mergedCount)
        assertEquals(first.state, second.state)
    }

    @Test
    fun mergeReconcilesDismissedAndRespectsProtectedExisting() {
        val existing = BindingState(
            bindings = linkedMapOf(
                "c1" to binding("m1", source = "user", confirmed = true),
                "c2" to binding("m2", source = "auto", confirmed = false),
            ),
            dismissed = setOf("c1", "c2"),
        )
        val packager = mapOf(
            "c1" to binding("m9", source = "packager"),
            "c2" to binding("m2", source = "user"),
        )
        val models = listOf("m1", "m2", "m9").map { model(it) }
        val r = Live2DBindings.mergeState(existing, packager, models, nowIso = "now")
        assertEquals("m1", r.state.bindings["c1"]!!.modelId)
        assertTrue("c1" !in r.state.dismissed)
        assertFalse("dismissed 卡上的未确认旧绑定应清理", r.state.bindings.containsKey("c2"))
        assertTrue("c2" in r.state.dismissed)
        assertEquals(0, r.mergedCount)
    }

    @Test
    fun autoMatchOnlyWritesUniqueHighCandidatesForEligibleCards() {
        val models = listOf(
            model("m1", name = "M1"),
            model("m2", name = "Unrelated"),
            model("tieA", name = "Same"),
            model("tieB", name = "Same"),
            model("pre", name = "ZZZ"),
            model("closeName", name = "Close"),
            model("tex", name = "Unrelated", textures = 3),
            model("motionOnly", name = "Unrelated", motionGroups = listOf("A", "B", "C")),
            model("solo_m", name = "Solo"),
            model("top", name = "Top"),
            model("explicit", name = "Other", forCard = "cardQ"),
        )
        val cards = listOf(
            card("good", "Good", live2dHint = """{"preferredModelId":"m1"}"""),
            card("embedded", "Embedded", live2dEntry = "live2d/x.model3.json", live2dHint = """{"preferredModelId":"m1"}"""),
            card("dismissed", "Dismissed", live2dHint = """{"preferredModelId":"m1"}"""),
            card("bound", "Bound", live2dHint = """{"preferredModelId":"m1"}"""),
            card("nohint", "NoHint", live2dHint = null),
            card("nohint2", "NoHint2", live2dHint = "{}"),
            card("tie", "Tie", live2dHint = """{"names":["Same"]}"""),
            card("close", "Close", live2dHint = """{"preferredModelId":"pre"}"""),
            card("low", "Low", live2dHint = """{"textureCount":3}"""),
            card("medium", "Medium", live2dHint = """{"motionGroups":["A","B","C"]}"""),
            card("solo", "SoloCard", live2dHint = """{"names":["Solo"]}"""),
            card("cardQ", "QQQ", live2dHint = """{"names":["Top"]}"""),
        )
        val existingBound = binding("m2", source = "packager", confirmed = false)
        val state = BindingState(
            bindings = mapOf("bound" to existingBound),
            dismissed = setOf("dismissed"),
        )
        val r = Live2DBindings.autoMatchState(state, cards, models, nowIso = "now")
        assertEquals(setOf("bound", "cardQ", "good", "solo"), r.state.bindings.keys)
        assertEquals(listOf("cardQ→explicit", "good→m1", "solo→solo_m"), r.autoBound)
        assertEquals(existingBound, r.state.bindings["bound"])
        assertEquals(setOf("dismissed"), r.state.dismissed)

        val good = r.state.bindings["good"]!!
        assertEquals("m1", good.modelId)
        assertEquals("auto", good.source)
        assertFalse(good.confirmed)
        assertEquals("now", good.boundAt)
        assertEquals("high", good.confidence)
        assertEquals(listOf("preferredModelId"), good.basis)

        val q = r.state.bindings["cardQ"]!!
        assertEquals("explicit", q.modelId)
        assertEquals("high", q.confidence)
        assertEquals(listOf("explicit"), q.basis)
        val solo = r.state.bindings["solo"]!!
        assertEquals("solo_m", solo.modelId)
        assertEquals(listOf("name"), solo.basis)
        assertEquals("high", solo.confidence)
    }

    @Test
    fun autoMatchOnEmptyModelsIsNoOp() {
        val state = BindingState()
        val cards = listOf(card("c", "C", live2dHint = """{"preferredModelId":"m1"}"""))
        val r = Live2DBindings.autoMatchState(state, cards, emptyList(), nowIso = "now")
        assertEquals(state, r.state)
        assertTrue(r.autoBound.isEmpty())
    }

    @Test
    fun withUserBindingSetsUserConfirmedAndClearsDismissed() {
        val state = BindingState(
            bindings = mapOf("c1" to binding("m0", source = "auto")),
            dismissed = setOf("c1", "c2"),
        )
        val next = Live2DBindings.withUserBinding(
            state, "c1", "m1", nowIso = "t", confidence = "high", basis = listOf("user"),
        )
        val b = next.bindings["c1"]!!
        assertEquals("m1", b.modelId)
        assertEquals("user", b.source)
        assertTrue(b.confirmed)
        assertEquals("t", b.boundAt)
        assertEquals(listOf("user"), b.basis)
        assertEquals("high", b.confidence)
        assertEquals(setOf("c2"), next.dismissed)
        // 非法输入原样返回
        assertEquals(state, Live2DBindings.withUserBinding(state, "c1", "../evil", "t"))
        assertEquals(state, Live2DBindings.withUserBinding(state, "  ", "m1", "t"))
        assertEquals(state, Live2DBindings.withUserBinding(state, "c1", ".", "t"))
        // 空白 basis 回退 ["user"]；置信度留空 → null；自定义依据保留去重
        val custom = Live2DBindings.withUserBinding(state, " c9 ", " m9 ", nowIso = "t9", confidence = " ", basis = listOf(" x ", "x", ""))
        val c9 = custom.bindings["c9"]!!
        assertEquals("m9", c9.modelId)
        assertEquals(listOf("x"), c9.basis)
        assertNull(c9.confidence)
        assertEquals(listOf("user"), Live2DBindings.withUserBinding(state, "c9", "m9", "t", basis = emptyList()).bindings["c9"]!!.basis)
    }

    @Test
    fun withConfirmedBindingUpgradesPendingBinding() {
        val state = BindingState(
            bindings = mapOf(
                "c1" to binding("m1", source = "auto", confirmed = false, boundAt = "t1", basis = listOf("name"), confidence = "medium"),
                "c2" to binding("m2", source = "packager", confirmed = false, boundAt = "t2", basis = listOf("bindings.json"), confidence = "high"),
            ),
            dismissed = setOf("c1"),
        )
        val next = Live2DBindings.withConfirmedBinding(state, "c1", nowIso = "now")
        val c1 = next.bindings["c1"]!!
        assertEquals("user", c1.source)
        assertTrue(c1.confirmed)
        assertEquals("m1", c1.modelId)
        assertEquals("now", c1.boundAt)
        assertEquals(listOf("name", "user", "confirmed"), c1.basis)
        assertEquals("medium", c1.confidence)
        assertFalse("c1" in next.dismissed)
        assertEquals("m2", next.bindings["c2"]!!.modelId)
        // 已确认 → 原样返回（幂等）
        assertEquals(next, Live2DBindings.withConfirmedBinding(next, "c1", nowIso = "later"))
        // 没有绑定 / 空白 cardId → 原样返回
        assertEquals(next, Live2DBindings.withConfirmedBinding(next, "missing", "now"))
        assertEquals(next, Live2DBindings.withConfirmedBinding(next, "  ", "now"))
    }

    @Test
    fun withDeclinedBindingRemovesAndDismisses() {
        val state = BindingState(
            bindings = mapOf("c1" to binding("m1", source = "user", confirmed = true), "c2" to binding("m2", source = "auto")),
            dismissed = setOf("c2"),
        )
        val next = Live2DBindings.withDeclinedBinding(state, "c1")
        assertEquals(setOf("c2"), next.bindings.keys)
        assertEquals(setOf("c1", "c2"), next.dismissed)
        // 本来就没有绑定 → 仍记入 dismissed
        val next2 = Live2DBindings.withDeclinedBinding(next, "c3")
        assertEquals(setOf("c2"), next2.bindings.keys)
        assertEquals(setOf("c1", "c2", "c3"), next2.dismissed)
        assertEquals(next, Live2DBindings.withDeclinedBinding(next, "  "))
        // 解除后自动匹配不会再选它，但用户手动绑定会清除 dismissed
        val auto = Live2DBindings.autoMatchState(
            next, listOf(card("c1", "C1", live2dHint = """{"preferredModelId":"m1"}""")), listOf(model("m1")), "now",
        )
        assertFalse(auto.state.bindings.containsKey("c1"))
        val manual = Live2DBindings.withUserBinding(auto.state, "c1", "m1", "now")
        assertTrue(manual.bindings.containsKey("c1"))
        assertFalse("c1" in manual.dismissed)
    }

    @Test
    fun writeAppFailureReturnsFalseAndLeavesNoTempFiles() {
        val base = tempDir("bind-write-fail")
        val missing = File(base, "missing")
        val logs = ArrayList<String>()
        assertFalse(Live2DBindings.writeApp(missing, BindingState()) { logs += it })
        assertTrue(logs.joinToString("\n").contains("写入失败"))

        val targetDir = tempDir("bind-write-fail2")
        val appFile = Live2DBindings.appFile(targetDir)
        appFile.mkdirs()
        val logs2 = ArrayList<String>()
        assertFalse(Live2DBindings.writeApp(targetDir, BindingState(bindings = mapOf("c" to binding("m")))) { logs2 += it })
        assertTrue(logs2.joinToString("\n").contains("写入失败"))
        assertTrue(appFile.isDirectory)
        assertTrue(targetDir.listFiles()!!.none { it.name.contains(".tmp-") })
    }

    @Test
    fun appFileIsSeparateFromPackagerBindingsJson() {
        val filesDir = tempDir("bind-sep-files")
        val library = tempDir("bind-sep-lib")
        val packagerFile = File(library, "bindings.json")
        write(packagerFile, """{"version":1,"bindings":{"c1":{"modelId":"m1","source":"packager"}}}""")
        val packagerBefore = packagerFile.readText()
        val state = Live2DBindings.mergeState(Live2DBindings.readApp(filesDir), Live2DBindings.readPackager(library), listOf(model("m1")), "now")
        assertTrue(Live2DBindings.writeApp(filesDir, state.state))
        assertEquals(packagerBefore, packagerFile.readText()) // 只读文件不变
        val appFile = Live2DBindings.appFile(filesDir)
        assertTrue(appFile.isFile)
        assertTrue(File(library, Live2DBindings.APP_FILE).exists().not())
        assertNotNull(JSONObject(appFile.readText()).getJSONObject("bindings").getJSONObject("c1"))
    }

    @Test
    fun packagerArrayConstructorsAndJsonFormatAreStable() {
        // 防回归：JSONArray(collection) 生成的数组可用于 basis / params
        val arr = JSONArray(listOf("a", "b"))
        assertEquals(2, arr.length())
    }
}
