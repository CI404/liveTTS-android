package com.livetts.android.core.live2d

import com.livetts.android.core.live2d.Live2DTestFixtures.model
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class Live2DMatchTest {

    private fun match(
        cardId: String = "card_x",
        cardName: String = "Card X",
        hint: Live2dHint = Live2dHint.EMPTY,
        model: Live2DLibrary.Live2DModelInfo,
    ): Live2DLibrary.Live2DMatch? =
        Live2DLibrary.matchModel(cardId, cardName, hint, model)

    @Test
    fun normalizeTagUsesNfkcLowercaseAndDropsSeparators() {
        assertEquals("hk416full", Live2DLibrary.normalizeTag(" HK416_Full "))
        assertEquals("hk416full", Live2DLibrary.normalizeTag("ＨＫ４１６・Ｆｕｌｌ"))
        assertEquals("hk416full", Live2DLibrary.normalizeTag("hk-416.full"))
        assertEquals("abcdefghijklmn", Live2DLibrary.normalizeTag("a b-c_d.e/f\\g·h・i:j：k(l)（m）[n]"))
        assertEquals("", Live2DLibrary.normalizeTag("  _-·  "))
    }

    @Test
    fun entryBaseStripsDirectoryAndModel3Suffix() {
        assertEquals("hk416", Live2DLibrary.entryBase("live2d/hk416_full/hk416.model3.json"))
        assertEquals("hk416", Live2DLibrary.entryBase("hk416.MODEL3.JSON"))
        assertEquals("plain", Live2DLibrary.entryBase("plain"))
        assertEquals("x", Live2DLibrary.entryBase("a/b/x.model3.json"))
    }

    @Test
    fun explicitForCardAndModelIdScore100High() {
        val a = match(model = model("m_other", name = "Unrelated", forCard = "card_x"))
        assertNotNull(a)
        assertEquals(100, a!!.score)
        assertEquals("high", a.confidence)
        assertEquals(listOf("explicit"), a.basis)

        // modelId == cardId 时同时命中 explicit 与 name（卡 id 与模型目录名归一化后相等）
        val b = match(model = model("card_x", name = "Unrelated"))
        assertNotNull(b)
        assertEquals(100, b!!.score)
        assertEquals(listOf("explicit", "name"), b.basis)
        assertEquals("high", b.confidence)

        assertNull(match(model = model("m_other", name = "Unrelated", forCard = "another")))
    }

    @Test
    fun preferredModelIdScores96HighAndAddsWithName() {
        val alone = match(
            hint = Live2dHint(preferredModelId = "m1"),
            model = model("m1", name = "Unrelated"),
        )!!
        assertEquals(96, alone.score)
        assertEquals("high", alone.confidence)
        assertEquals(listOf("preferredModelId"), alone.basis)

        val plusName = match(
            cardId = "c", cardName = "Other", hint = Live2dHint(preferredModelId = "m1", names = listOf("Unrelated")),
            model = model("m1", name = "Unrelated"),
        )!!
        assertEquals(listOf("preferredModelId", "name"), plusName.basis)
        assertEquals(100, plusName.score)
        assertEquals("high", plusName.confidence)
    }

    @Test
    fun paramSigEqualIgnoringCaseScores100High() {
        val m = match(
            hint = Live2dHint(paramSig = "SHA1:ABC"),
            model = model("m1", name = "Unrelated", paramSig = "sha1:abc"),
        )!!
        assertEquals(100, m.score)
        assertEquals("high", m.confidence)
        assertEquals(listOf("paramSig"), m.basis)
        assertNull(match(hint = Live2dHint(paramSig = "sha1:abc"), model = model("m1", paramSig = "sha1:def")))
        assertNull(match(hint = Live2dHint(paramSig = "sha1:abc"), model = model("m1", paramSig = null)))
        assertNull(match(hint = Live2dHint(paramSig = ""), model = model("m1", paramSig = "")))
    }

    @Test
    fun nameEqualPrefixAndContainsScores() {
        val equal = match(cardId = "c1", cardName = "HK416", model = model("m1", name = "hk-416"))!!
        assertEquals(90, equal.score)
        assertEquals("high", equal.confidence)
        assertEquals(listOf("name"), equal.basis)

        val prefix = match(cardId = "c1", cardName = "HK416", model = model("m1", name = "HK416_Extra"))!!
        assertEquals(84, prefix.score)
        assertEquals("high", prefix.confidence)

        val contained = match(cardId = "c1", cardName = "HK416", model = model("m1", name = "MyHK416Model"))!!
        assertEquals(68, contained.score)
        assertEquals("medium", contained.confidence)

        // 仅包含但较短（<3）不算；前缀至少 2 个字符
        assertNull(match(cardId = "c1", cardName = "ab", model = model("m1", name = "xxabxx")))
        val twoCharPrefix = match(cardId = "c1", cardName = "ab", model = model("m1", name = "abcdef"))!!
        assertEquals(84, twoCharPrefix.score)
    }

    @Test
    fun nameUsesHintAliasesNormalizedAgainstModelName() {
        val byAlias = match(
            cardId = "c1", cardName = "C1", hint = Live2dHint(names = listOf("Ａｌｉａｓ")),
            model = model("m1", name = "alias"),
        )!!
        assertEquals(90, byAlias.score)
        assertEquals("high", byAlias.confidence)
    }

    @Test
    fun nameByModelIdOrEntryBase() {
        val byId = match(cardId = "c1", cardName = "HK416", model = model("hk416_full", name = "X"))!!
        assertEquals(84, byId.score) // HK416 是 hk416_full 的前缀
        val byEntry = match(
            cardId = "c1", cardName = "Unknown", hint = Live2dHint(names = listOf("Xya")),
            model = model("m1", name = "Nope", entry = "xya.model3.json"),
        )!!
        assertEquals(90, byEntry.score)
    }

    @Test
    fun motionGroupsNeedSixtyPercentAndScoreInSixtyToEighty() {
        val hint5 = Live2dHint(motionGroups = listOf("A", "B", "C", "D", "E"))
        // 3/5 = 0.6 → 60，medium
        val threshold = match(hint = hint5, model = model("m1", name = "Unrelated", motionGroups = listOf("A", "B", "C")))!!
        assertEquals(60, threshold.score)
        assertEquals("medium", threshold.confidence)
        assertEquals(listOf("motionGroups"), threshold.basis)
        // 2/5 = 0.4 → 不命中
        assertNull(match(hint = hint5, model = model("m1", name = "Unrelated", motionGroups = listOf("A", "B"))))
        // 2/3 → 60 + round(3.333) = 63
        val twoOfThree = match(
            hint = Live2dHint(motionGroups = listOf("TapHead", "TapBody", "Idle")),
            model = model("m1", name = "Unrelated", motionGroups = listOf("TapHead", "TapBody", "Other")),
        )!!
        assertEquals(63, twoOfThree.score)
        assertEquals("medium", twoOfThree.confidence)
        // 1.0 → 80，但单独依据不算 high
        val all = match(
            hint = Live2dHint(motionGroups = listOf("TapHead", "TapBody", "Idle")),
            model = model("m1", name = "Unrelated", motionGroups = listOf("tap_head", "tapbody", "IDLE")),
        )!!
        assertEquals(80, all.score)
        assertEquals("medium", all.confidence)
    }

    @Test
    fun motionGroupsPlusTexturesBecomesHigh() {
        val m = match(
            hint = Live2dHint(motionGroups = listOf("A", "B", "C"), textureCount = 2),
            model = model("m1", name = "Unrelated", motionGroups = listOf("A", "B", "C", "D"), textures = 2),
        )!!
        assertEquals(listOf("motionGroups", "textures"), m.basis)
        assertEquals(85, m.score) // best=80 + (2-1)*5
        assertEquals("high", m.confidence)
    }

    @Test
    fun texturesAloneIsLowThirty() {
        val m = match(hint = Live2dHint(textureCount = 2), model = model("m1", name = "Unrelated", textures = 2))!!
        assertEquals(30, m.score)
        assertEquals("low", m.confidence)
        assertEquals(listOf("textures"), m.basis)
        assertNull(match(hint = Live2dHint(textureCount = 2), model = model("m1", name = "Unrelated", textures = 3)))
        assertNull(match(hint = Live2dHint(textureCount = 0), model = model("m1", name = "Unrelated", textures = 0)))
    }

    @Test
    fun multipleBasesAddFiveEachAndCapAt100() {
        val m = match(
            hint = Live2dHint(preferredModelId = "m1", paramSig = "sha1:a", textureCount = 2),
            model = model("m1", name = "Unrelated", paramSig = "sha1:a", textures = 2),
        )!!
        assertEquals(listOf("preferredModelId", "paramSig", "textures"), m.basis)
        assertEquals(100, m.score)
        assertEquals("high", m.confidence)

        val explicitPlus = match(
            cardId = "card_x",
            hint = Live2dHint(paramSig = "sha1:a", names = listOf("M1")),
            model = model("m1", name = "M1", paramSig = "sha1:a", forCard = "card_x"),
        )!!
        assertEquals(listOf("explicit", "paramSig", "name"), explicitPlus.basis)
        assertEquals(100, explicitPlus.score)
        assertEquals("high", explicitPlus.confidence)
    }

    @Test
    fun matchCardSortsByScoreThenConfidenceThenModelId() {
        val hint = Live2dHint(names = listOf("Dup"))
        val models = listOf(
            model("b", name = "xDupx"), // 68 medium
            model("a", name = "yDupx"), // 68 medium
            model("d", name = "Dup"), // 90 high
            model("c", name = "Dup", forCard = "card_x"), // 100 high
        )
        val matches = Live2DLibrary.matchCard("card_x", "ZZZ", hint, models)
        assertEquals(listOf("c", "d", "a", "b"), matches.map { it.modelId })
        assertEquals(listOf(100, 90, 68, 68), matches.map { it.score })
        // 空 hint 时仍能靠显式线索（forCard / 目录名）命中模型 c
        assertEquals(listOf("c"), Live2DLibrary.matchCard("card_x", "ZZZ", Live2dHint.EMPTY, models).map { it.modelId })
    }

    @Test
    fun bestAutoBindRequiresHighScore80AndUniqueLeadOf10() {
        assertNull(Live2DLibrary.bestAutoBind(emptyList()))

        // 唯一 high 候选：显式 100
        val unique = Live2DLibrary.matchCard("card_x", "ZZZ", Live2dHint.EMPTY, listOf(model("m", forCard = "card_x")))
        assertEquals("m", Live2DLibrary.bestAutoBind(unique)!!.modelId)

        // 并列：两个同名 90 high → 不绑定
        val tie = Live2DLibrary.matchCard(
            "card_x", "ZZZ", Live2dHint(names = listOf("Same")),
            listOf(model("a", name = "Same"), model("b", name = "Same")),
        )
        assertEquals(2, tie.size)
        assertNull(Live2DLibrary.bestAutoBind(tie))

        // 领先 4 分：显式 100 vs preferred 96 → 不绑定
        val close = Live2DLibrary.matchCard(
            "card_x", "ZZZ", Live2dHint(preferredModelId = "b"),
            listOf(model("a", forCard = "card_x"), model("b", name = "Unrelated")),
        )
        assertEquals(100, close[0].score)
        assertEquals(96, close[1].score)
        assertNull(Live2DLibrary.bestAutoBind(close))

        // 领先正好 10 分：显式 100 vs 同名 90 → 可绑定
        val gap10 = Live2DLibrary.matchCard(
            "card_x", "ZZZ", Live2dHint(names = listOf("Top")),
            listOf(model("a", name = "Top"), model("b", name = "Other", forCard = "card_x")),
        )
        assertEquals(100, gap10[0].score)
        assertEquals(90, gap10[1].score)
        assertEquals("b", Live2DLibrary.bestAutoBind(gap10)!!.modelId)

        // 唯一 high（名字相等 90）→ 可绑定；唯一 medium（仅动作组 80）→ 不绑定；low → 不绑定
        val singleHigh = Live2DLibrary.matchCard("card_x", "ZZZ", Live2dHint(names = listOf("Solo")), listOf(model("m", name = "Solo")))
        assertEquals("m", Live2DLibrary.bestAutoBind(singleHigh)!!.modelId)
        val singleMedium = Live2DLibrary.matchCard(
            "card_x", "ZZZ", Live2dHint(motionGroups = listOf("A", "B", "C")),
            listOf(model("m", name = "Unrelated", motionGroups = listOf("A", "B", "C"))),
        )
        assertEquals("medium", singleMedium[0].confidence)
        assertNull(Live2DLibrary.bestAutoBind(singleMedium))
        val singleLow = Live2DLibrary.matchCard(
            "card_x", "ZZZ", Live2dHint(textureCount = 2),
            listOf(model("m", name = "Unrelated", textures = 2)),
        )
        assertEquals("low", singleLow[0].confidence)
        assertNull(Live2DLibrary.bestAutoBind(singleLow))
    }

    @Test
    fun cardsOverloadUsesParsedHint() {
        val card = Live2DTestFixtures.card(
            id = "hk416", name = "HK416",
            live2dHint = """{"preferredModelId":"hk416_full","names":["HK416"]}""",
        )
        val matches = Live2DLibrary.matchCard(card, listOf(model("hk416_full", name = "HK416"), model("other", name = "Other")))
        assertEquals(1, matches.size)
        assertEquals("hk416_full", matches[0].modelId)
        assertEquals(100, matches[0].score) // preferred 96 + name 90 → best 96 + 5 = 101 → 100
        assertTrue(matches[0].basis.containsAll(listOf("preferredModelId", "name")))
    }

    @Test
    fun basisTextAndSourceLabels() {
        assertEquals("显式绑定（forCard/目录名） + 参数指纹 · 高置信", Live2DLibrary.basisText(listOf("explicit", "paramSig"), "high"))
        assertEquals("名字 · 中置信", Live2DLibrary.basisText(listOf("name"), "medium"))
        assertEquals("用户选择", Live2DLibrary.basisText(listOf("user"), null))
        assertEquals("custom · weird", Live2DLibrary.basisText(listOf("custom"), "weird"))
        assertEquals("用户选择", Live2DLibrary.sourceLabel("user"))
        assertEquals("bindings.json", Live2DLibrary.sourceLabel("packager"))
        assertEquals("自动匹配", Live2DLibrary.sourceLabel("auto"))
    }
}
